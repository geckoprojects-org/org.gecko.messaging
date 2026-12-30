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

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.SessionEndedException;
import org.osgi.util.pushstream.PushStream;

/**
 * The responding side of one duplex session. It subscribes a channel of its own for the
 * requester's messages (generated, or under the handler's session channel prefix) (control and data in two subscriptions, as {@link SessionClient}), lets
 * the handler open the session, answers {@code accept}, and publishes the handler's stream to the
 * requester once it is {@code ready}.
 */
final class SessionResponder {

	private static final Logger LOG = Logger.getLogger(SessionResponder.class.getName());

	/** The {@code replyerror} of a session that gave way. */
	static final String NOT_CONFIRMED = "The session was not confirmed in time";

	private final AbstractMessagingInstance instance;
	private final String id;
	private final String replyChannel;
	private final String channel;
	private final long lease;
	private final Set<SessionResponder> open;
	private final AtomicBoolean started = new AtomicBoolean();
	private final AtomicBoolean ended = new AtomicBoolean();
	private volatile long lastSeen = System.nanoTime();
	/** Accepted, and nothing came from the requester since: it may not exist. */
	private volatile boolean unconfirmed;
	private volatile long lastSent = System.nanoTime();
	private volatile SubscriptionHandle control;
	/** The requester's messages: taken by the control subscription, held until the handler connects. */
	private final HeldSource messages;
	private volatile PushStream<Message> responses;
	private volatile Supplier<MessageContextBuilder> responseBuilders;
	private volatile ScheduledFuture<?> timer;
	/** The requester's credit for the handler's stream; used once it granted any. */
	private final SessionCredit.Gate credit = new SessionCredit.Gate();
	/** What the responder grants the requester: the buffer of the handler's stream of messages. */
	private final SessionCredit.Grant granting;
	/** Messages of the handler's stream sent, also when the publish failed and was skipped. */
	private final AtomicLong sent = new AtomicLong();

	private SessionResponder(AbstractMessagingInstance instance, String id, String replyChannel, String channelPrefix, long lease,
			Set<SessionResponder> open, boolean totals) {
		this.instance = instance;
		this.id = id;
		this.replyChannel = replyChannel;
		this.channel = channelPrefix != null && !channelPrefix.isEmpty() ? channelPrefix + "/" + UUID.randomUUID()
				: instance.createReplyChannel();
		this.lease = lease;
		this.open = open;
		this.messages = new HeldSource(instance.getConfiguration().bufferSize());
		// a buffer that drops when full needs no credit: nothing waits for room in it
		SubscriptionBuffer buffer = instance.buffer(new SimpleMessageContextBuilder().channel(channel).buildSimple());
		// nor does a requester that knows no totals get any: it would not keep to them
		this.granting = new SessionCredit.Grant(!totals || buffer.dropsWhenFull() ? 0 : buffer.size());
	}

	/**
	 * Opens a session on a request, or refuses it.
	 *
	 * @param instance the instance
	 * @param handler the handler
	 * @param request the {@code open} request, its reply-to channel allowed
	 * @param channelPrefix the prefix of the session's own channel, {@code null} for a generated one
	 * @param open the open sessions of the handler
	 * @param responseBuilders builders of messages to the requester
	 * @param refuse tells the requester a refusal
	 * @return {@code false} if the request was refused or is no session request: the handler was not called
	 */
	static boolean open(AbstractMessagingInstance instance, ReplyToSessionHandler handler, Message request, String channelPrefix,
			Set<SessionResponder> open,
			Supplier<MessageContextBuilder> responseBuilders, Runnable refuse) {
		String id = request.getContext().getCorrelationId();
		String reply = request.getContext().getReplyToChannel();
		if (id == null || reply == null || !"open".equals(request.getContext().getHeaders().get(HEADER_SESSION))) {
			return false; // not a session request: nothing to answer to
		}
		MessagingConfiguration config = instance.getConfiguration();
		long min = config.number("minSessionLease", 1_000);
		long max = config.number("maxSessionLease", 300_000);
		Long asked = Extensions.received(request.getContext().getHeaders().get(HEADER_SESSION_LEASE));
		long lease = Math.min(max, Math.max(min, asked != null ? asked : config.number("sessionLease", 10_000)));
		SessionResponder s = new SessionResponder(instance, id, reply, channelPrefix, lease, open,
				request.getContext().getHeaders().get(HEADER_SESSION_GRANTED) != null);
		boolean full;
		SessionResponder silent = null;
		// in one step: requests are handled by several workers at once
		synchronized (open) {
			long limit = config.number("maxSessions", 16);
			full = open.size() >= limit;
			if (full && limit > 0) {
				silent = silent(open, TimeUnit.MILLISECONDS.toNanos(config.number("sessionLease", 10_000)));
				if (silent != null) {
					open.remove(silent);
					full = false;
				}
			}
			if (!full) {
				open.add(s);
			}
		}
		if (silent != null) {
			silent.giveWay();
		}
		if (full) {
			LOG.fine(() -> "Refusing session " + id + ": too many open sessions");
			refuse.run();
			return false;
		}
		try {
			s.start(handler, request, responseBuilders);
		} catch (Exception e) {
			LOG.log(Level.WARNING, "Could not open session " + id, e);
			s.end(e, false);
			refuse.run();
		}
		return true;
	}

	/**
	 * Returns the session accepted longest ago whose requester never sent anything since, for longer
	 * than the given time. The requester chooses the lease, up to {@code maxSessionLease}: without
	 * this, a few {@code open} messages sent and forgotten kept everybody else out for as long.
	 */
	private static SessionResponder silent(Set<SessionResponder> open, long nanos) {
		long now = System.nanoTime();
		SessionResponder oldest = null;
		for (SessionResponder s : open) {
			if (s.unconfirmed && now - s.lastSeen > nanos && (oldest == null || s.lastSeen - oldest.lastSeen < 0)) {
				oldest = s;
			}
		}
		return oldest;
	}

	/** Ends the session for a new one; with an error, or its requester would take it for a complete stream. */
	private void giveWay() {
		LOG.fine(() -> "Session " + id + " gives way to a new one: its requester never answered the accept");
		sendControl("close", NOT_CONFIRMED);
		end(new TimeoutException("The requester did not answer the accept, and the session gave way to a new one"), false);
	}

	private void start(ReplyToSessionHandler handler, Message request, Supplier<MessageContextBuilder> responseBuilders) throws Exception {
		control = instance.addSubscription(instance.replySubscriptionContext(channel), new SubscriptionHandle.Sink() {
			@Override
			public long accept(Message message) {
				control(message);
				return 0;
			}

			@Override
			public void closed(Throwable failure) {
				if (failure != null) {
					end(failure, true);
				}
			}
		}, true);
		PushStream<Message> in = instance.stream(messages, new SimpleMessageContextBuilder().channel(channel).buildSimple());
		if (granting.enabled()) {
			// taken by the handler: grant the requester as much again
			in = in.map(m -> {
				long total = granting.took();
				if (total >= 0 && !ended.get()) {
					sendControl("credit", false);
				}
				return m;
			});
		}
		PushStream<Message> out = handler.handleSession(request, in, responseBuilders);
		if (out == null) {
			throw new IllegalStateException("The session handler returned no stream");
		}
		responses = out;
		this.responseBuilders = responseBuilders;
		long period = Math.max(1, lease / 3);
		timer = instance.scheduler().scheduleWithFixedDelay(this::keep, period, period, TimeUnit.MILLISECONDS);
		lastSent = System.nanoTime();
		// from now on the requester can answer, however long the handler took
		lastSeen = System.nanoTime();
		unconfirmed = true;
		instance.publishControl(instance.newBuilder().buildMessage(), instance.newBuilder().channel(replyChannel).correlationId(id)
				.header(HEADER_SESSION, "accept").header(HEADER_SESSION_CHANNEL, channel).header(HEADER_SESSION_LEASE, lease)
				.header(HEADER_SESSION_GRANTED, granting.enabled() ? granting.total() : null)
				.header(HEADER_REPLY_EXCHANGE, Boolean.TRUE)
				.buildContext()).onFailure(t -> end(t, false));
	}

	private void control(Message message) {
		if (!id.equals(message.getContext().getCorrelationId())) {
			return;
		}
		lastSeen = System.nanoTime();
		unconfirmed = false;
		Object kind = message.getContext().getHeaders().get(HEADER_SESSION);
		if (kind == null) {
			if (!granting.received()) {
				// never wait for room on the thread of the protocol: the credit of the requester
				// arrives on it, and the handler may wait for that credit before it takes more
				MessagingException overrun = new MessagingException("The requester of session " + id
						+ " sent more messages than it was granted (" + granting.total() + ")");
				LOG.warning(overrun::getMessage);
				sendControl("close", true);
				end(overrun, false);
				return;
			}
			messages.offer(message);
		} else if ("credit".equals(kind) || "ping".equals(kind)) {
			grant(message);
		} else if ("ready".equals(kind)) {
			// before the responses start: the first message already waits for credit
			grant(message);
			// never on the thread of the protocol: a synchronous source pushes all its messages in
			// the thread that connects it, and would hold up every delivery of the connection
			// Nor on a worker: there it waits for the credit of the requester, who may never grant any
			// more, and as many such sessions as there are workers would stop the instance.
			Thread.ofVirtual().name(instance.getName() + "-session").start(this::startResponses);
		} else if ("close".equals(kind)) {
			// the requester left: nothing more to tell it
			end(null, false);
		}
	}

	/** Takes the credit a control message names; a requester that never names any gets none. */
	private void grant(Message message) {
		Long total = Extensions.received(message.getContext().getHeaders().get(HEADER_SESSION_GRANTED));
		if (total != null) {
			credit.granted(total);
		} else {
			// a requester that knows no totals: its increments add up
			credit.add(Extensions.received(message.getContext().getHeaders().get(HEADER_SESSION_CREDIT)));
		}
	}

	/**
	 * Waits in the delivering thread for credit, as a stream publish waits for room in the send
	 * window: the handler's stream is held back while the requester is behind.
	 */
	private void awaitCredit() throws InterruptedException {
		if (!credit.take(lease / 3, ended::get)) {
			throw new MessagingException("The session " + id + " ended");
		}
	}

	/** Publishes the handler's stream to the requester, then ends the session. */
	private void startResponses() {
		PushStream<Message> out = responses;
		if (out == null || !started.compareAndSet(false, true)) {
			return;
		}
		instance.publish(out.map(m -> {
			awaitCredit();
			lastSent = System.nanoTime();
			Message marked = ReplyToWhiteboard.marked(instance, m);
			sent.incrementAndGet();
			return marked;
		}), null).onSuccess(n -> {
			// onSuccess, not onResolve: a failed stream must not end the session as completed
			if (!ended.get()) {
				end(null, true);
			}
		}).onFailure(t -> {
			if (ended.get()) {
				return;
			}
			SessionEndedException reason = reason(t);
			if (reason != null) {
				LOG.fine(() -> "Session " + id + " ended by its handler: " + reason.getReason());
				sendLast(reason);
				end(t, false);
				return;
			}
			LOG.log(Level.WARNING, "The stream of session " + id + " failed", t);
			sendControl("close", true);
			end(t, false);
		});
	}

	/** @return the end with a reason of the application in a failure's causes, or {@code null} */
	private static SessionEndedException reason(Throwable t) {
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof SessionEndedException e) {
				return e;
			}
		}
		return null;
	}

	/**
	 * Sends the application's last message with its reason. It goes on the channel of the
	 * session's messages, after them, so that the requester delivers it last and then ends; a
	 * {@code close} on the control path could overtake it.
	 */
	private void sendLast(SessionEndedException reason) {
		lastSent = System.nanoTime();
		Message last = reason.getLastMessage();
		MessageContextBuilder b = responseBuilders.get();
		if (last != null) {
			if (last.getContext() != null) {
				b.withContext(last.getContext());
			}
			b.content(last.payload());
		}
		// the session's addressing wins over what the application's message carries
		b.channel(replyChannel).correlationId(id).header(HEADER_SESSION, null).header(HEADER_REPLY_ERROR, null)
				.header(HEADER_SESSION_REASON, reason.getReason()).header(HEADER_REPLY_EXCHANGE, Boolean.TRUE);
		instance.publishControl(b.buildMessage(), null).onFailure(t -> LOG.log(Level.FINE, "Session " + id + ": could not send its end", t));
	}

	private void keep() {
		long now = System.nanoTime();
		if (now - lastSeen > TimeUnit.MILLISECONDS.toNanos(lease)) {
			end(new TimeoutException("No message of the requester within the lease of " + lease + " ms"), false);
			return;
		}
		if (now - lastSent >= TimeUnit.MILLISECONDS.toNanos(lease / 3)) {
			sendControl("ping", false);
		}
	}

	private void sendControl(String kind, boolean failed) {
		sendControl(kind, failed ? ReplyToWhiteboard.RESPONDER_FAILED : null);
	}

	private void sendControl(String kind, String error) {
		lastSent = System.nanoTime();
		MessageContextBuilder b = instance.newBuilder().channel(replyChannel).correlationId(id).header(HEADER_SESSION, kind)
				.header(HEADER_REPLY_EXCHANGE, Boolean.TRUE);
		if (error != null) {
			b.header(HEADER_REPLY_ERROR, error);
		}
		if ("close".equals(kind)) {
			b.header(HEADER_SESSION_COUNT, sent.get());
		} else if (granting.enabled()) {
			// every control message repeats the grant: one lost on the way is made up by the next
			b.header(HEADER_SESSION_GRANTED, granting.total());
			granting.announced();
		}
		instance.publishControl(instance.newBuilder().buildMessage(), b.buildContext())
				.onFailure(t -> LOG.log(Level.FINE, "Session " + id + ": could not send " + kind, t));
	}

	/**
	 * Ends the session.
	 *
	 * @param failure why, {@code null} for a normal end
	 * @param tell whether to tell the requester {@code close}
	 */
	void end(Throwable failure, boolean tell) {
		if (!ended.compareAndSet(false, true)) {
			return;
		}
		open.remove(this);
		ScheduledFuture<?> t = timer;
		if (t != null) {
			t.cancel(false);
		}
		if (tell) {
			sendControl("close", false);
		}
		messages.end(failure);
		// a delivering thread waiting for credit sees the end
		credit.end();
		PushStream<Message> out = responses;
		if (out != null) {
			out.close();
		}
		closeLater(control, null);
	}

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
