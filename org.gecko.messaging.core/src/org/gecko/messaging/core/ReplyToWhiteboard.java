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

import static org.gecko.messaging.api.MessagingConstants.EXTENSION_CHANNEL_TYPE;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_REPLY_TO_MANY;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_REPLY_TO_SESSION;
import static org.gecko.messaging.api.MessagingConstants.HEADER_REPLY_COMPLETE;
import static org.gecko.messaging.api.MessagingConstants.HEADER_REPLY_ERROR;
import static org.gecko.messaging.api.MessagingConstants.HEADER_REPLY_EXCHANGE;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_TARGET_PROPERTY;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.dto.ReplyToSubscriptionDTO;
import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.Filter;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.dto.ServiceReferenceDTO;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.tracker.ServiceTracker;

/**
 * The reply-to whiteboard of one instance: binds the handlers whose target selects the instance,
 * subscribes to their request channels and publishes their responses.
 */
final class ReplyToWhiteboard {

	private static final Logger LOG = Logger.getLogger(ReplyToWhiteboard.class.getName());

	/** The reason a failed handler gives the requester: nothing of the responder's internals. */
	static final String RESPONDER_FAILED = "The responder failed";

	private final AbstractMessagingInstance instance;
	/** Most requests of one handler waiting for a worker; beyond, the receiving thread handles them. */
	private final int limit;
	/** Most payload bytes of requests queued for or with one handler; beyond, the receiving thread handles. */
	private final long byteLimit;
	private final ServiceTracker<Object, Binding> tracker;
	private final Map<ServiceReference<Object>, Binding> bindings = new ConcurrentHashMap<>();

	private final class Binding {

		final ServiceReference<Object> reference;
		final Object handler;
		final String channel;
		final String channelExtension;
		final String replyChannel;
		/** The prefix of the channels a session handler's sessions listen on, {@code null} for generated ones. */
		final String sessionChannelPrefix;
		final boolean many;
		final boolean session;
		/** The open sessions of a session handler. */
		final Set<SessionResponder> sessions = ConcurrentHashMap.newKeySet();
		final AtomicLong handled = new AtomicLong();
		final AtomicLong refused = new AtomicLong();
		/** Requests accepted and not handled yet. */
		/** Set when the handler is unbound: requests still queued are dropped. */
		volatile boolean unbound;
		final AtomicInteger inFlight = new AtomicInteger();
		final AtomicLong inFlightBytes = new AtomicLong();
		volatile SubscriptionHandle handle;

		Binding(ServiceReference<Object> reference, Object handler, String channel, String channelExtension, String replyChannel,
				String sessionChannelPrefix) {
			this.reference = reference;
			this.handler = handler;
			this.channel = channel;
			this.channelExtension = channelExtension;
			this.replyChannel = replyChannel;
			this.sessionChannelPrefix = sessionChannelPrefix;
			this.many = handler instanceof ReplyToManySubscriptionHandler;
			this.session = handler instanceof ReplyToSessionHandler;
		}

	}

	ReplyToWhiteboard(AbstractMessagingInstance instance, BundleContext context) {
		this.instance = instance;
		this.limit = instance.getConfiguration().bufferSize();
		this.byteLimit = instance.getConfiguration().bufferBytes();
		Filter filter;
		try {
			filter = FrameworkUtil.createFilter("(&(|(" + Constants.OBJECTCLASS + "=" + ReplyToSingleSubscriptionHandler.class.getName()
					+ ")(" + Constants.OBJECTCLASS + "=" + ReplyToManySubscriptionHandler.class.getName() + ")(" + Constants.OBJECTCLASS
					+ "=" + ReplyToSessionHandler.class.getName() + "))("
					+ REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY + "=*)(" + MESSAGING_TARGET_PROPERTY + "=*))");
		} catch (InvalidSyntaxException e) {
			throw new IllegalStateException(e);
		}
		this.tracker = new ServiceTracker<>(context, filter, null) {
			@Override
			public Binding addingService(ServiceReference<Object> reference) {
				if (!instance.targets(reference)) {
					return null;
				}
				Object handler = context.getService(reference);
				if (handler == null) {
					return null;
				}
				Binding b = bind(reference, handler);
				if (b == null) {
					context.ungetService(reference);
				}
				return b;
			}

			@Override
			public void modifiedService(ServiceReference<Object> reference, Binding binding) {
				// The tracker keeps the object it tracked first. What the reference is bound to now
				// is in the map: bound again here, it is another object than the tracked one.
				unbind(reference);
				if (instance.targets(reference)) {
					bind(reference, binding.handler);
				}
			}

			@Override
			public void removedService(ServiceReference<Object> reference, Binding binding) {
				unbind(reference);
				context.ungetService(reference);
			}
		};
	}

	void open() {
		tracker.open();
	}

	void close() {
		tracker.close();
	}

	private Binding bind(ServiceReference<Object> reference, Object handler) {
		String channel = string(reference, REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY);
		Binding b = new Binding(reference, handler, channel, string(reference, REPLY_TO_SUBSCRIPTION_CHANNEL_EXTENSION_PROPERTY),
				string(reference, REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY),
				string(reference, REPLY_TO_SUBSCRIPTION_SESSION_CHANNEL_PREFIX_PROPERTY));
		if (b.many && !instance.getFeatures().has(FEATURE_REPLY_TO_MANY)) {
			LOG.warning(() -> "Messaging instance " + instance.getName() + " (" + instance.protocol() + ") cannot stream responses"
					+ instance.getFeatures().whyNot(FEATURE_REPLY_TO_MANY) + "; handler " + reference + " not bound");
			return null;
		}
		if (b.session && !instance.getFeatures().has(FEATURE_REPLY_TO_SESSION)) {
			LOG.warning(() -> "Messaging instance " + instance.getName() + " (" + instance.protocol() + ") has no duplex sessions"
					+ instance.getFeatures().whyNot(FEATURE_REPLY_TO_SESSION) + "; handler " + reference + " not bound");
			return null;
		}
		String feedback = feedback(b);
		if (feedback != null) {
			LOG.warning(() -> "Reply-to handler " + reference + " not bound on " + instance.getName() + ": its request channel receives "
					+ feedback + ", its responses would come back as requests");
			return null;
		}
		SimpleMessageContextBuilder ctx = new SimpleMessageContextBuilder().channel(channel, b.channelExtension);
		String type = string(reference, REPLY_TO_SUBSCRIPTION_CHANNEL_TYPE_PROPERTY);
		if (type != null) {
			ctx.extensionEntry(EXTENSION_CHANNEL_TYPE, type);
		}
		try {
			SimpleMessageContext sub = ctx.buildSimple();
			instance.getFeatures().checkSubscribe(sub);
			instance.checkProtocol(sub, false);
			b.handle = instance.addSubscription(sub, new SubscriptionHandle.Sink() {
				@Override
				public long accept(Message message) {
					if (refused(b, message)) {
						// before it is queued: what will not be handled takes no room
						return 0;
					}
					long size = message.payload().remaining();
					boolean full = b.inFlight.incrementAndGet() > limit;
					// by bytes too: a few large requests weigh as much as many small ones. One is
					// always taken, whatever its size.
					full |= b.inFlightBytes.addAndGet(size) > byteLimit && b.inFlight.get() > 1;
					if (full) {
						// caller runs: the receiving thread slows down, so broker flow control and
						// TCP hold back further requests instead of the heap
						try {
							handle(b, message);
						} finally {
							b.inFlight.decrementAndGet();
							b.inFlightBytes.addAndGet(-size);
						}
						return 0;
					}
					instance.workers().execute(() -> {
						try {
							handle(b, message);
						} finally {
							b.inFlight.decrementAndGet();
							b.inFlightBytes.addAndGet(-size);
						}
					});
					return 0;
				}

				@Override
				public void closed(Throwable failure) {
					if (failure != null) {
						LOG.log(Level.WARNING, "The request subscription of handler " + reference + " ended", failure);
					}
				}
			}, true);
		} catch (Exception e) {
			LOG.log(Level.WARNING, "Could not bind reply-to handler " + reference + " on " + instance.getName(), e);
			return null;
		}
		bindings.put(reference, b);
		return b;
	}

	/**
	 * A handler whose request channel receives what the instance sends in its exchanges would take
	 * its own responses, or those of others, as requests.
	 *
	 * @return what the request channel would receive, {@code null} if nothing
	 */
	private String feedback(Binding b) {
		if (b.channelExtension != null) {
			// an exchange and routing key of its own: responses go to the topic exchange
			return null;
		}
		if (b.replyChannel != null && instance.channelMatches(b.channel, b.replyChannel)) {
			return "its reply channel " + b.replyChannel;
		}
		if (b.session && b.sessionChannelPrefix != null && instance.channelMatches(b.channel, b.sessionChannelPrefix + "/" + UUID.randomUUID())) {
			return "the channels of its sessions";
		}
		if (instance.channelMatches(b.channel, instance.createReplyChannel())) {
			return "the generated reply channels";
		}
		return null;
	}

	/**
	 * @return the message, marked as part of an exchange ({@code replyexchange=true}); itself if
	 *         it is already
	 */
	static Message marked(AbstractMessagingInstance instance, Message message) {
		MessageContext context = message.getContext();
		if (context != null && isExchange(context)) {
			return message;
		}
		MessageContextBuilder b = instance.newBuilder();
		if (context != null) {
			b.withContext(context);
		}
		return b.header(HEADER_REPLY_EXCHANGE, Boolean.TRUE).content(message.payload()).buildMessage();
	}

	/** @return {@code true} if the message belongs to an exchange and is no request */
	static boolean isExchange(MessageContext context) {
		return Boolean.TRUE.equals(Extensions.bool(context.getHeaders().get(HEADER_REPLY_EXCHANGE)));
	}

	/** Ends what the reference is bound to now, if anything. */
	private void unbind(ServiceReference<Object> reference) {
		Binding b = bindings.remove(reference);
		if (b != null) {
			unbind(b);
		}
	}

	private void unbind(Binding b) {
		bindings.remove(b.reference, b);
		// first: a request still queued on a worker finds the handler gone, and a session it opens
		// after the copy below is ended by the one that opened it
		b.unbound = true;
		for (SessionResponder s : List.copyOf(b.sessions)) {
			s.end(null, true);
		}
		SubscriptionHandle h = b.handle;
		if (h != null) {
			instance.closeSubscription(h, null);
		}
	}

	/** @return whether the request is not for the handler: an exchange, or a reply-to channel not to answer on */
	private boolean refused(Binding b, Message request) {
		if (isExchange(request.getContext())) {
			// a response or a session message that reached the request channel: never a request
			b.refused.incrementAndGet();
			LOG.fine(() -> "Ignoring a message of an exchange on the request channel of " + b.reference);
			return true;
		}
		String requested = request.getContext().getReplyToChannel();
		if (requested != null && !instance.getConfiguration().replyToAllowed(requested)) {
			// not handled at all: the handler's side effects belong to an answered request
			b.refused.incrementAndGet();
			LOG.fine(() -> "Refusing a request on " + b.reference + ": its reply-to channel is not allowed");
			return true;
		}
		if (requested != null && b.channelExtension == null && instance.channelMatches(b.channel, requested)) {
			// the response would come back as a request
			b.refused.incrementAndGet();
			LOG.fine(() -> "Refusing a request on " + b.reference + ": its reply-to channel is the request channel");
			return true;
		}
		return false;
	}

	private void handle(Binding b, Message request) {
		if (b.unbound) {
			// queued before the handler went: its service is given back, it is not called any more
			b.refused.incrementAndGet();
			LOG.fine(() -> "Dropping a request for " + b.reference + ": the handler is gone");
			return;
		}
		String requested = request.getContext().getReplyToChannel();
		String reply = requested != null ? requested : b.replyChannel;
		if (!b.session) {
			b.handled.incrementAndGet();
		}
		try {
			if (b.session) {
				boolean opened = SessionResponder.open(instance, (ReplyToSessionHandler) b.handler, request, b.sessionChannelPrefix, b.sessions,
						() -> responseBuilder(request, reply), () -> instance.publishControl(
								responseBuilder(request, reply).header(HEADER_REPLY_ERROR, RESPONDER_FAILED).buildMessage(), null));
				(opened ? b.handled : b.refused).incrementAndGet();
				if (b.unbound) {
					// the handler went while the session opened: nobody else ends it
					for (SessionResponder s : List.copyOf(b.sessions)) {
						s.end(null, true);
					}
				}
				return;
			}
			if (b.many) {
				PushStream<Message> responses = ((ReplyToManySubscriptionHandler) b.handler).handleResponses(request,
						() -> responseBuilder(request, reply));
				if (responses == null) {
					return;
				}
				if (reply == null) {
					responses.close();
					return;
				}
				// a stream publish: the handler's stream is pulled only while the send window has
				// room, and a response that fails ends the stream. Never on the thread of the
				// protocol: a synchronous stream pushes in the thread that connects it and would
				// wait there for the window, which that very thread frees.
				instance.workers().execute(() -> instance.publish(responses.map(m -> marked(instance, m)), null).onSuccess(n -> {
					MessageContextBuilder end = responseBuilder(request, reply).header(HEADER_REPLY_COMPLETE, Boolean.TRUE);
					instance.publishControl(end.buildMessage(), null);
				}).onFailure(t -> {
					LOG.log(Level.WARNING, "The responses of reply-to handler " + b.reference + " failed", t);
					MessageContextBuilder end = responseBuilder(request, reply).header(HEADER_REPLY_COMPLETE, Boolean.TRUE)
							.header(HEADER_REPLY_ERROR, RESPONDER_FAILED);
					instance.publishControl(end.buildMessage(), null);
				}));
			} else {
				Message response;
				try {
					response = ((ReplyToSingleSubscriptionHandler) b.handler).handleResponse(request, responseBuilder(request, reply));
				} catch (RuntimeException | LinkageError | StackOverflowError e) {
					// also what a handler fails with after its bundle was refreshed, or in a recursion
					LOG.log(Level.WARNING, "Reply-to handler " + b.reference + " failed", e);
					if (reply != null) {
						// the requester learns of the failure now, not when its timeout ends
						instance.publishResponse(responseBuilder(request, reply).header(HEADER_REPLY_ERROR, RESPONDER_FAILED).buildMessage(),
								null).onFailure(t -> LOG.log(Level.WARNING, "Could not tell the requester of the failure of " + b.reference, t));
					}
					return;
				}
				if (response != null && reply != null) {
					instance.publishResponse(marked(instance, response), null).onFailure(
							t -> LOG.log(Level.WARNING, "Could not publish the response of " + b.reference, t));
				}
			}
		} catch (RuntimeException | LinkageError | StackOverflowError e) {
			LOG.log(Level.WARNING, "Reply-to handler " + b.reference + " failed", e);
			if (b.many && reply != null) {
				// the requester of many responses learns of it as well: the end, with the failure
				try {
					instance.publishControl(responseBuilder(request, reply).header(HEADER_REPLY_COMPLETE, Boolean.TRUE)
							.header(HEADER_REPLY_ERROR, RESPONDER_FAILED).buildMessage(), null);
				} catch (RuntimeException t) {
					LOG.log(Level.WARNING, "Could not tell the requester of the failure of " + b.reference, t);
				}
			}
		}
	}

	private MessageContextBuilder responseBuilder(Message request, String reply) {
		MessageContextBuilder builder = instance.newBuilder().header(HEADER_REPLY_EXCHANGE, Boolean.TRUE);
		if (reply != null) {
			instance.configureResponse(builder, request.getContext(), reply);
		}
		return builder;
	}

	ReplyToSubscriptionDTO[] toDTOs() {
		return bindings.values().stream().map(b -> {
			ReplyToSubscriptionDTO dto = new ReplyToSubscriptionDTO();
			try {
				dto.handlerService = b.reference.adapt(ServiceReferenceDTO.class);
			} catch (IllegalStateException e) {
				// unregistered meanwhile
			}
			SubscriptionHandle h = b.handle;
			dto.requestChannel = SubscriptionHandle.channelDTO(b.channel, b.channelExtension, h != null && !h.isClosed());
			dto.replyChannel = b.replyChannel == null ? null : SubscriptionHandle.channelDTO(b.replyChannel, null, false);
			dto.many = b.many;
			dto.session = b.session;
			dto.openSessions = b.sessions.size();
			dto.handledRequests = b.handled.get();
			dto.refusedRequests = b.refused.get();
			return dto;
		}).toArray(ReplyToSubscriptionDTO[]::new);
	}

	private static String string(ServiceReference<?> reference, String key) {
		Object v = reference.getProperty(key);
		if (v instanceof String[] a) {
			v = a.length == 0 ? null : a[0];
		}
		return v == null || v.toString().isEmpty() ? null : v.toString();
	}

}
