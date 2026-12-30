/**
 * Copyright (c) 2012 - 2026 Data In Motion and others.
 * All rights reserved.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Data In Motion - initial API and implementation
 */
package org.gecko.messaging.core;

import static org.gecko.messaging.api.MessagingConstants.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.replyto.MessagingSession;
import org.gecko.messaging.api.replyto.SessionEndedException;
import org.gecko.messaging.core.AbstractMessagingInstance.Intercept;
import org.gecko.messaging.core.cloudevents.CloudEventCodec;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;

/**
 * The requesting side of a duplex session. It subscribes a reply channel for the messages of the
 * responder and its control messages, opens the session with a request, and then sends to the
 * channel the responder named in its {@code accept}. The reply channel is the one the context
 * names ({@link MessageContext#getReplyToChannel()}), so that it can lie in a tree a broker ACL
 * grants, or else a generated one.
 * <p>
 * Two subscriptions share the reply channel: one for control (accept, ping, close, and the
 * lease, which every message renews), made before the request goes out, and the receive stream,
 * made when the application connects it — whereupon the responder is told {@code ready} and
 * starts sending.
 * <p>
 * A protocol may keep no order between the two (AMQP: a queue each). The responder's {@code close}
 * reaches both, and once the receive stream is connected it counts there, behind the last
 * message; on the control subscription it could overtake messages still on their way. The
 * {@code close} says how many messages there were: with all of them received the session ends at
 * once, with some missing it waits for them and then fails.
 */
final class SessionClient implements MessagingSession {

	private static final Logger LOG = Logger.getLogger(SessionClient.class.getName());

	/** Extensions of the session context that shape the receive stream. */
	private static final String[] RECEIVE_EXTENSIONS = { EXTENSION_BUFFER_SIZE, EXTENSION_BUFFER_BYTES, EXTENSION_QUEUE_POLICY,
			EXTENSION_GROUP_HEADER, EXTENSION_QOS };

	/** Extensions of the session context that stay with the requester. */
	private static final String[] LOCAL_EXTENSIONS = { EXTENSION_SESSION_LEASE, EXTENSION_REPLY_TIMEOUT, EXTENSION_SESSION_CREDIT,
			EXTENSION_SESSION_CHANNEL_ALLOWED };

	private final AbstractMessagingInstance instance;
	private final String id = UUID.randomUUID().toString();
	private final String replyChannel;
	private final Map<String, Object> receiveExtensions;
	/** The messages granted the responder in flight, {@code 0} for no credit. */
	private final int credit;
	/** Prefixes the channel the responder names must start with. */
	private final List<String> sessionChannelAllowed;
	/** What the requester grants the responder: the receive buffer, see {@link #credit}. */
	private final SessionCredit.Grant granting;
	/** The responder's credit for the messages sent to it; used once it granted any. */
	private final SessionCredit.Gate sendCredit = new SessionCredit.Gate();
	/** The streams the application sends, each with whether the session closed it. */
	private final Map<PushStream<? extends Message>, AtomicBoolean> sending = new ConcurrentHashMap<>();
	private final Deferred<MessagingSession> opened;
	private final Deferred<Void> closed;
	private final AtomicBoolean ended = new AtomicBoolean();
	private volatile long lease;
	private volatile String sendChannel;
	private volatile long lastSeen = System.nanoTime();
	private volatile long lastSent = System.nanoTime();
	/** When the receive stream last got a message of the session, or was busy with one. */
	private volatile long lastReceived = System.nanoTime();
	/** Messages the receive stream got, those its buffer dropped included. */
	private final AtomicLong received = new AtomicLong();
	/** Whether a missing message fails the session: not when the buffer drops some anyway. */
	private final boolean complete;
	/** The messages the responder says it sent, {@code -1} if it did not; set before closing. */
	private volatile long expected = -1;
	/** The responder closed, the receive stream has yet to see it or to get the last messages. */
	private volatile boolean closing;
	/** The failure the responder closed with, {@code null} for a normal end; set before closing. */
	private volatile Throwable closingFailure;
	private volatile SubscriptionHandle control;
	private volatile SubscriptionHandle receiving;
	private volatile ScheduledFuture<?> timer;
	private PushStream<Message> receive;

	private SessionClient(AbstractMessagingInstance instance, MessageContext context, long lease) {
		this.instance = instance;
		String named = context.getReplyToChannel();
		this.replyChannel = named != null && !named.isEmpty() ? named : instance.createReplyChannel();
		this.lease = lease;
		this.receiveExtensions = new HashMap<>();
		for (String key : RECEIVE_EXTENSIONS) {
			Object v = context.getExtensions().get(key);
			if (v != null) {
				receiveExtensions.put(key, v);
			}
		}
		SubscriptionBuffer buffer = receiveBuffer(instance, receiveExtensions);
		this.credit = credit(buffer, context);
		this.granting = new SessionCredit.Grant(credit);
		this.complete = !buffer.dropsWhenFull();
		List<String> more = MessagingConfiguration.prefixes(context.getExtensions().get(EXTENSION_SESSION_CHANNEL_ALLOWED));
		List<String> allowed = new ArrayList<>(instance.getConfiguration().sessionChannelAllowed());
		if (more != null) {
			allowed.addAll(more);
		}
		this.sessionChannelAllowed = List.copyOf(allowed);
		this.opened = instance.promises().deferred();
		this.closed = instance.promises().deferred();
	}

	/** A buffer with the settings of the receive stream, to read them from. */
	private static SubscriptionBuffer receiveBuffer(AbstractMessagingInstance instance, Map<String, Object> receiveExtensions) {
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder();
		receiveExtensions.forEach(b::extensionEntry);
		return instance.buffer(b.buildSimple());
	}

	/**
	 * The credit: as asked, kept to the receive buffer; by default the buffer when it waits, none
	 * when it drops.
	 */
	private static int credit(SubscriptionBuffer buffer, MessageContext context) {
		Long asked = Extensions.number(context.getExtensions().get(EXTENSION_SESSION_CREDIT));
		if (asked == null) {
			return buffer.dropsWhenFull() ? 0 : buffer.size();
		}
		return (int) Math.max(0, Math.min(asked, buffer.size()));
	}

	/**
	 * Opens a session.
	 *
	 * @param instance the instance
	 * @param request the request, its payload and headers reach the handler
	 * @param context the context with the responder's channel and optionally the reply channel,
	 *            {@code null} for the request's
	 * @return the promise of the session
	 */
	static Promise<MessagingSession> open(AbstractMessagingInstance instance, Message request, MessageContext context) {
		try {
			instance.getFeatures().require(FEATURE_REPLY_TO_SESSION, "A duplex session");
			if (request == null) {
				throw new IllegalArgumentException("openRequest");
			}
			MessageContext ctx = context != null ? context : request.getContext();
			if (ctx == null || ctx.getChannel() == null) {
				throw new MessagingException("A session request needs the channel of the responder");
			}
			Long asked = Extensions.number(ctx.getExtensions().get(EXTENSION_SESSION_LEASE));
			long lease = asked != null && asked > 0 ? asked : instance.getConfiguration().number("sessionLease", 10_000);
			SessionClient s = new SessionClient(instance, ctx, lease);
			ReplyToSupport.checkFeedback(instance, ctx, s.replyChannel);
			s.start(request, ctx);
			return s.opened.getPromise();
		} catch (Exception e) {
			return instance.promises().failed(e);
		}
	}

	private void start(Message request, MessageContext ctx) throws Exception {
		control = instance.addSubscription(instance.replySubscriptionContext(replyChannel), new SubscriptionHandle.Sink() {
			@Override
			public long accept(Message message) {
				control(message);
				return 0;
			}

			@Override
			public void closed(Throwable failure) {
				// Closed by the session itself this comes after its end. Otherwise the instance
				// stopped or gave up: the session is over, and its promises must say so.
				end(failure != null ? failure
						: new MessagingException("Messaging instance " + instance.getName() + " stopped: the session " + id + " ended"));
			}
		}, true);
		try {
			request(request, ctx);
		} catch (RuntimeException e) {
			// the control subscription is there already: it goes with the session that never began
			end(e);
		}
	}

	private void request(Message request, MessageContext ctx) {
		MessageContextBuilder b = instance.newBuilder().withContext(ctx).correlationId(id).replyTo(replyChannel)
				.header(HEADER_SESSION, "open").header(HEADER_SESSION_LEASE, lease)
				// no grant yet; tells the responder that this end reads totals and keeps to its credit
				.header(HEADER_SESSION_GRANTED, 0L);
		for (String key : RECEIVE_EXTENSIONS) {
			b.extensionEntry(key, null);
		}
		for (String key : LOCAL_EXTENSIONS) {
			b.extensionEntry(key, null);
		}
		Long asked = Extensions.number(ctx.getExtensions().get(EXTENSION_REPLY_TIMEOUT));
		long timeout = asked != null && asked > 0 ? asked : instance.getConfiguration().replyTimeout();
		synchronized (this) {
			if (ended.get()) {
				return;
			}
			timer = instance.scheduler().schedule(
					() -> end(new TimeoutException("The session " + id + " was not accepted within " + timeout + " ms")), timeout,
					TimeUnit.MILLISECONDS);
		}
		instance.publish(instance.newBuilder().content(request.payload()).buildMessage(), b.buildContext()).onFailure(this::end);
	}

	/** Every message on the channel renews the lease; control messages steer the session. */
	private void control(Message message) {
		if (!id.equals(message.getContext().getCorrelationId())) {
			return;
		}
		lastSeen = System.nanoTime();
		MessagingException failure = ReplyToSupport.responderFailure(message);
		if (failure != null) {
			closedByResponder(message, failure);
			return;
		}
		Object kind = message.getContext().getHeaders().get(HEADER_SESSION);
		if ("accept".equals(kind)) {
			Object channel = message.getContext().getHeaders().get(HEADER_SESSION_CHANNEL);
			Long granted = Extensions.received(message.getContext().getHeaders().get(HEADER_SESSION_LEASE));
			if (channel == null || sendChannel != null) {
				return;
			}
			sendCredit.granted(Extensions.received(message.getContext().getHeaders().get(HEADER_SESSION_GRANTED)));
			if (!MessagingConfiguration.allowed(sessionChannelAllowed, channel.toString())) {
				// nothing goes there, not even close: the responder chose the channel
				LOG.warning(() -> "Session " + id + ": the responder named a channel that is not allowed (sessionChannelAllowed)");
				end(new MessagingException("The responder of session " + id + " named a channel that is not allowed"));
				return;
			}
			if (granted != null && granted > 0) {
				// a responder may grant more than asked, but not decide alone how long a session
				// it no longer serves is kept here
				lease = Math.min(granted, Math.max(lease, instance.getConfiguration().number("maxSessionLease", 300_000)));
			}
			sendChannel = channel.toString();
			long period = Math.max(1, lease / 3);
			synchronized (this) {
				if (ended.get()) {
					// accepted too late: the end has cancelled the timer and would not cancel this one
					return;
				}
				ScheduledFuture<?> t = timer;
				if (t != null) {
					t.cancel(false);
				}
				timer = instance.scheduler().scheduleWithFixedDelay(this::keep, period, period, TimeUnit.MILLISECONDS);
			}
			try {
				opened.resolve(this);
			} catch (IllegalStateException e) {
				// ended meanwhile
			}
		} else if ("close".equals(kind)) {
			closedByResponder(message, null);
		} else if ("credit".equals(kind) || "ping".equals(kind)) {
			sendCredit.granted(Extensions.received(message.getContext().getHeaders().get(HEADER_SESSION_GRANTED)));
		}
	}

	/**
	 * The control subscription saw the end. A connected receive stream ends the session when it
	 * sees the end itself, after the messages before it, or has got as many as the responder sent;
	 * {@link #keep()} does should neither happen.
	 */
	private void closedByResponder(Message close, Throwable failure) {
		SubscriptionHandle h = receiving;
		if (h == null || h.isClosed()) {
			end(failure);
			return;
		}
		closing(close, failure);
	}

	/** Waits for the rest of the messages, unless the receive stream has them all. */
	private void closing(Message close, Throwable failure) {
		if (!closing) {
			lastReceived = System.nanoTime();
			closingFailure = failure;
			expected = count(close);
			closing = true;
		}
		endIfAllReceived();
	}

	/** Called after closing is set and after every message, so that one of the two sees both. */
	private void endIfAllReceived() {
		if (closing && expected >= 0 && received.get() >= expected) {
			end(closingFailure);
		}
	}

	/** @return the messages the responder says it sent, {@code -1} if it does not say */
	private static long count(Message close) {
		Long n = Extensions.received(close.getContext().getHeaders().get(HEADER_SESSION_COUNT));
		return n != null && n >= 0 ? n : -1;
	}

	/** @return the failure for messages lost on the way, {@code null} if none is known to be */
	private Throwable missing() {
		long got = received.get();
		return complete && got < expected
				? new MessagingException("Session " + id + ": " + got + " of " + expected + " messages received")
				: null;
	}

	/** Ends a closing session whose receive stream is gone, or got nothing for the lease. */
	private void keepClosing(long now) {
		SubscriptionHandle h = receiving;
		if (h != null && h.isClosed()) {
			end(closingFailure);
			return;
		}
		// not there yet if the close came while the subscription was being made
		SubscriptionBuffer buffer = h == null ? null : h.sink().buffer();
		if (h != null && h.deliveryLock.isLocked() || buffer != null && buffer.buffered() > 0) {
			// a slow application: the broker may hold back the rest until it took these
			lastReceived = now;
		} else if (now - lastReceived > TimeUnit.MILLISECONDS.toNanos(lease)) {
			LOG.fine(() -> "Session " + id + ": the receive stream did not see the end within the lease");
			end(closingFailure != null ? closingFailure : missing());
		}
	}

	/** Pings when silent, ends the session when the responder is. */
	private void keep() {
		long now = System.nanoTime();
		if (closing) {
			// the responder is gone: it neither pings nor listens any more
			keepClosing(now);
			return;
		}
		if (now - lastSeen > TimeUnit.MILLISECONDS.toNanos(lease)) {
			end(new TimeoutException("No message of the responder within the lease of " + lease + " ms"));
			return;
		}
		if (now - lastSent >= TimeUnit.MILLISECONDS.toNanos(lease / 3)) {
			sendControl("ping");
		}
	}

	@Override
	public String getSessionId() {
		return id;
	}

	@Override
	public synchronized PushStream<Message> receive() {
		if (receive == null) {
			SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel(replyChannel);
			receiveExtensions.forEach(b::extensionEntry);
			receive = instance.subscribe(b.buildSimple(), new Intercept() {
				@Override
				public boolean deliver(Message message, SubscriptionHandle h) {
					// the session's own messages, without control
					if (!id.equals(message.getContext().getCorrelationId())) {
						return false;
					}
					lastReceived = System.nanoTime();
					Object kind = message.getContext().getHeaders().get(HEADER_SESSION);
					MessagingException failure = ReplyToSupport.responderFailure(message);
					if (failure != null || "close".equals(kind)) {
						if (failure == null && complete && received.get() < count(message)) {
							// some are missing: they may still come, sent again after a reconnect
							closing(message, null);
						} else {
							// everything before it is in the buffer: the stream delivers that, then ends
							end(failure);
						}
						return false;
					}
					return kind == null;
				}

				@Override
				public Throwable endsAfter(Message message) {
					if (credit > 0) {
						// in the buffer, and the credit bounds what is there: taken as far as the broker is
						// concerned. Acknowledged only when the application takes it, unread messages of
						// one session filled the window of the broker for the whole connection.
						AcknowledgeSupport ack = AcknowledgeSupport.of(message);
						if (ack != null) {
							ack.taken();
						}
					}
					Object reason = message.getContext().getHeaders().get(HEADER_SESSION_REASON);
					if (reason == null) {
						// counted only now that it is in the buffer: the end goes behind it
						received.incrementAndGet();
						endIfAllReceived();
						return null;
					}
					// the reason is remote input: short and on one line
					SessionEndedException failure = new SessionEndedException(CloudEventCodec.printable(reason), message);
					if (!ended.get()) {
						// the responder ended already; tell it anyway, should it still listen
						sendControl("close");
					}
					end(failure);
					return failure;
				}
			}, h -> {
				receiving = h;
				if (ended.get()) {
					// as the session ended, or is about to
					closed.getPromise().onSuccess(v -> closeLater(h, null)).onFailure(t -> closeLater(h, t));
				} else {
					sendControl("ready");
				}
			});
			if (credit > 0) {
				// taken by the application: grant as much again, in batches of half the credit
				receive = receive.map(m -> {
					took();
					return m;
				});
			}
		}
		return receive;
	}

	private void took() {
		if (granting.took() >= 0 && !ended.get() && !closing) {
			sendControl("credit");
		}
	}

	@Override
	public Promise<Void> send(Message message) {
		String channel = sendChannel;
		if (channel == null || closing || ended.get()) {
			return instance.promises().failed(new MessagingException("The session " + id + " is not open"));
		}
		if (!sendCredit.tryTake()) {
			// a promise does not wait on the calling thread; a stream does, see send(PushStream)
			return instance.promises().failed(new MessagingException("The responder of session " + id
					+ " has not yet taken the messages sent before: no credit for another one"));
		}
		lastSent = System.nanoTime();
		return instance.publish(message, toResponder(message.getContext(), channel));
	}

	@Override
	public Promise<Long> send(PushStream<? extends Message> messages) {
		String channel = sendChannel;
		if (channel == null || closing || ended.get()) {
			messages.close();
			return instance.promises().failed(new MessagingException("The session " + id + " is not open"));
		}
		// the stream is the session's: it ends with it
		AtomicBoolean cut = new AtomicBoolean();
		sending.put(messages, cut);
		if (closing || ended.get()) {
			sending.remove(messages);
			messages.close();
			return instance.promises().failed(new MessagingException("The session " + id + " is not open"));
		}
		return instance.publish(messages.map(m -> {
			// the thread delivering the stream waits while the responder is behind
			if (closing || ended.get() || !sendCredit.take(lease / 3, () -> closing || ended.get())) {
				throw new MessagingException("The session " + id + " ended");
			}
			lastSent = System.nanoTime();
			return instance.newBuilder().withContext(toResponder(m.getContext(), channel)).content(m.payload()).buildMessage();
		}), null).onResolve(() -> sending.remove(messages)).flatMap(n -> cut.get()
				// closed here, the stream would end as if the application had sent all of it
				? instance.promises().failed(new MessagingException("The session " + id + " ended before the stream sent to it"))
				: instance.promises().resolved(n));
	}

	private MessageContext toResponder(MessageContext context, String channel) {
		MessageContextBuilder b = instance.newBuilder();
		if (context != null) {
			b.withContext(context);
		}
		return b.channel(channel).correlationId(id).replyTo(null).header(HEADER_REPLY_EXCHANGE, Boolean.TRUE).buildContext();
	}

	private void sendControl(String kind) {
		String channel = sendChannel;
		if (channel == null) {
			return;
		}
		lastSent = System.nanoTime();
		MessageContextBuilder b = instance.newBuilder().channel(channel).correlationId(id).header(HEADER_SESSION, kind)
				.header(HEADER_REPLY_EXCHANGE, Boolean.TRUE);
		if (granting.enabled() && receiving != null && !"close".equals(kind)) {
			// every control message repeats the grant: one lost on the way is made up by the next
			b.header(HEADER_SESSION_GRANTED, granting.total());
			if (!"ping".equals(kind)) {
				// not with a ping: a responder that knows no totals learns nothing from it, and must get
				// its credit message when half the window was taken since the last one
				granting.announced();
				// for a responder that knows no totals: what was granted since the last ready or credit
				long more = granting.increment();
				if (more > 0) {
					b.header(HEADER_SESSION_CREDIT, more);
				}
			}
		}
		instance.publishControl(instance.newBuilder().buildMessage(), b.buildContext())
				.onFailure(t -> LOG.log(Level.FINE, "Session " + id + ": could not send " + kind, t));
	}

	@Override
	public Promise<Void> closed() {
		return closed.getPromise();
	}

	@Override
	public void close() {
		if (!ended.get() && !closing) {
			sendControl("close");
		}
		end(null);
	}

	private void end(Throwable failure) {
		if (!ended.compareAndSet(false, true)) {
			return;
		}
		synchronized (this) {
			// with the lock of those that set a timer: none is set after this
			ScheduledFuture<?> t = timer;
			if (t != null) {
				t.cancel(false);
			}
		}
		sendCredit.end();
		sending.forEach((stream, cut) -> {
			// nobody listens any more: the source stops, the promise of the send fails
			cut.set(true);
			stream.close();
		});
		closeLater(control, null);
		closeLater(receiving, failure);
		if (failure == null) {
			closed.resolve(null);
			settle(opened, new MessagingException("The session " + id + " ended before it was accepted"));
		} else {
			closed.fail(failure);
			settle(opened, failure);
		}
	}

	/** Fails a promise that may be resolved already. */
	private static void settle(Deferred<?> deferred, Throwable failure) {
		if (!deferred.getPromise().isDone()) {
			try {
				deferred.fail(failure);
			} catch (IllegalStateException e) {
				// resolved meanwhile
			}
		}
	}

	/**
	 * Ends a subscription from another thread: it may be called on a thread of the protocol,
	 * which some clients do not allow to unsubscribe.
	 */
	private void closeLater(SubscriptionHandle h, Throwable failure) {
		if (h != null) {
			try {
				instance.scheduler().execute(() -> instance.closeSubscription(h, failure));
			} catch (RejectedExecutionException e) {
				// the instance stopped and closed its subscriptions itself
			}
		}
	}

}
