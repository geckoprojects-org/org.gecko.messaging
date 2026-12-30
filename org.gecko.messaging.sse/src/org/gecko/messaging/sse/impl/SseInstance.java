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
package org.gecko.messaging.sse.impl;

import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.sse.SseConstants.*;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.cloudevents.CloudEvent;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContext;
import org.gecko.messaging.core.AbstractMessagingInstance;
import org.gecko.messaging.core.MessagingConfiguration;
import org.gecko.messaging.core.SimpleMessageContext;
import org.gecko.messaging.core.SubscriptionHandle;
import org.gecko.messaging.core.outgoing.OutgoingBytes;
import org.osgi.util.promise.Promise;

/**
 * A publish-only messaging instance: what is published to a channel goes to every client that
 * has the channel's path open, as a Server-Sent Event. The CloudEvent is the event's data (the
 * instance runs with structured CloudEvents only), its {@code id} and {@code type} are the event's
 * {@code id} and {@code event} fields. There is no buffer and no replay: a message reaches the
 * clients connected at that moment.
 * <p>
 * Subscribing on the instance fails: clients subscribe over HTTP.
 */
public final class SseInstance extends AbstractMessagingInstance {

	private static final Logger LOG = Logger.getLogger(SseInstance.class.getName());

	static final List<String> FEATURES = List.of(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_AUTO_CREATE);
	/** What the envelope would carry but a publish-only instance cannot use: it never receives a reply. */
	static final List<String> WITHHELD = List.of(FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SUBSCRIPTION,
			FEATURE_REPLY_TO_SESSION, FEATURE_GENERATE_REPLY_CHANNEL);

	private final Map<String, Set<SseClient>> clients = new ConcurrentHashMap<>();
	private final AtomicInteger open = new AtomicInteger();
	private final int maxConnections;
	private final int maxQueuedFrames;
	private final long heartbeatNanos;
	private final long maxMessageSize;
	private final OutgoingBytes outgoing;
	private ScheduledFuture<?> heartbeats;
	private volatile boolean stopped;

	/**
	 * Creates the instance.
	 *
	 * @param config the configuration, with {@code cloudEvents=structured}
	 */
	public SseInstance(MessagingConfiguration config) {
		super(PROTOCOL, config, FEATURES, WITHHELD);
		this.maxConnections = (int) Math.max(1, config.number(MAX_CONNECTIONS, 64));
		this.maxQueuedFrames = (int) Math.max(1, config.number(MAX_QUEUED_FRAMES, 64));
		this.heartbeatNanos = TimeUnit.SECONDS.toNanos(Math.max(1, config.number(HEARTBEAT, 20)));
		this.maxMessageSize = config.number(MAX_MESSAGE_SIZE, 1 << 20);
		// never less than one message: it would close whoever it is for
		this.outgoing = new OutgoingBytes(Math.max(maxMessageSize, config.number(MAX_QUEUED_BYTES, 64 << 20)));
	}

	// ------------------------------------------------------------------ clients

	/**
	 * Takes a client in, if there is room.
	 *
	 * @return {@code false} if {@code maxConnections} streams are open, or the instance stopped
	 */
	boolean reserve() {
		if (open.incrementAndGet() > maxConnections || stopped) {
			open.decrementAndGet();
			return false;
		}
		return true;
	}

	/** Gives back a reservation that did not become a client. */
	void release() {
		open.decrementAndGet();
	}

	void add(SseClient client) {
		// inside the compute: a set emptied and unmapped by a remove is never added to
		clients.compute(client.channel, (c, set) -> {
			Set<SseClient> s = set == null ? ConcurrentHashMap.newKeySet() : set;
			s.add(client);
			return s;
		});
		if (stopped) {
			// the request was under way when the instance ended its streams: nobody else ends this one
			client.close();
		}
	}

	void remove(SseClient client) {
		clients.computeIfPresent(client.channel, (c, set) -> {
			if (set.remove(client)) {
				open.decrementAndGet();
			}
			return set.isEmpty() ? null : set;
		});
	}

	int maxQueuedFrames() {
		return maxQueuedFrames;
	}

	/** @return the bytes queued for all clients */
	OutgoingBytes outgoing() {
		return outgoing;
	}

	/** @return the open streams */
	int openStreams() {
		return clients.values().stream().mapToInt(Set::size).sum();
	}

	/**
	 * Checks a channel: a relative path whose segments are neither empty nor {@code .} or
	 * {@code ..}, so no channel leaves the base path, and without control characters, which a
	 * request may bring in encoded and which would forge lines of a log.
	 *
	 * @param channel the channel
	 * @return {@code true} if valid
	 */
	static boolean isValidChannel(String channel) {
		if (channel == null || channel.isEmpty() || channel.chars().anyMatch(Character::isISOControl)) {
			return false;
		}
		for (String segment : channel.split("/", -1)) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
				return false;
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ protocol SPI

	@Override
	protected boolean doConnect(long timeoutMillis) {
		// nothing to connect to: the servlet is the server
		heartbeats = scheduler().scheduleWithFixedDelay(this::heartbeat, heartbeatNanos, heartbeatNanos / 2, TimeUnit.NANOSECONDS);
		return false;
	}

	private void heartbeat() {
		for (Set<SseClient> set : clients.values()) {
			for (SseClient c : set) {
				// a periodic task that throws once never runs again: one client must not end the
				// heartbeats of all
				try {
					c.heartbeat(heartbeatNanos);
				} catch (RuntimeException e) {
					LOG.log(Level.FINE, "SSE heartbeat failed", e);
				}
			}
		}
	}

	@Override
	protected void doDisconnect() {
		ScheduledFuture<?> h = heartbeats;
		if (h != null) {
			h.cancel(false);
		}
	}

	@Override
	protected void doClose() {
		stopped = true;
		closeStreams();
	}

	/**
	 * Ends every open stream. A client that still wants its stream asks again, as an
	 * {@code EventSource} does by itself, and is authorized anew.
	 */
	void closeStreams() {
		for (Set<SseClient> set : clients.values()) {
			for (SseClient c : List.copyOf(set)) {
				try {
					c.close();
				} catch (RuntimeException e) {
					// the container's; the others end as well
					LOG.log(Level.FINE, "Closing an SSE client failed", e);
				}
			}
		}
	}

	@Override
	protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) {
		Set<SseClient> set = clients.get(context.getChannel());
		if (set == null || set.isEmpty()) {
			return promises.resolved(null);
		}
		// the event the core made the envelope from
		CloudEvent ce = context instanceof CloudEventMessageContext cem ? cem.getCloudEvent() : null;
		byte[] frame = SseFrames.event(ce == null ? null : ce.getId(), ce == null ? null : ce.getType(), payload);
		OutgoingBytes.Message counted = outgoing.message(frame.length);
		for (SseClient c : set) {
			c.offer(frame, counted);
		}
		outgoing.check();
		return promises.resolved(null);
	}

	@Override
	protected void doSubscribe(SubscriptionHandle handle) {
		throw new FeatureNotSupportedException(FEATURE_PUBLISH_SUBSCRIBE, "An sse instance is publish-only");
	}

	@Override
	protected void doUnsubscribe(SubscriptionHandle handle) {
		// never subscribed
	}

	@Override
	protected void checkContext(MessageContext context, boolean publish) {
		if (!publish) {
			throw new FeatureNotSupportedException(FEATURE_PUBLISH_SUBSCRIBE,
					"An sse instance is publish-only: clients subscribe over HTTP");
		}
		if (!isValidChannel(context.getChannel())) {
			throw new MessagingException("An sse channel is a relative path without empty, . or .. segments");
		}
	}

	@Override
	protected boolean createsChannelsImplicitly() {
		return true;
	}

	@Override
	protected boolean isLinkUp() {
		return true;
	}

	@Override
	protected long maxMessageSize() {
		return maxMessageSize;
	}

}
