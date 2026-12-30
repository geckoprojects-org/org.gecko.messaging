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
package org.gecko.messaging.core.memory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.gecko.messaging.api.MessagingConstants;
import org.gecko.messaging.core.Acknowledger;
import org.gecko.messaging.core.Extensions;
import org.gecko.messaging.core.SimpleMessageContext;
import org.gecko.messaging.core.SimpleMessageContextBuilder;
import org.gecko.messaging.core.SubscriptionHandle;

/**
 * A broker in the JVM. Topics follow MQTT wildcard rules ({@code +}, {@code #}); queues deliver
 * each message to one subscriber, round robin, and re-queue a rejected message once on request.
 * One thread per broker routes the messages and one per connection delivers them, like a network
 * would decouple them: a subscriber that holds up its connection holds up nobody else. A message to
 * a queue nobody receives from waits there for the first receiver.
 * <p>
 * What waits is bounded: a publish fails while {@value #MAX_WAITING} messages or
 * {@value #MAX_WAITING_BYTES} bytes wait for the routing thread, in the queue it goes to, or for a
 * connection that subscribes its channel.
 * <p>
 * As the reference of every feature: QoS 1 and 2 are met by an in-process delivery that does not
 * lose messages; a time-to-live applies to the kept message, the retained one (others are
 * delivered at once); durable channels last as long as the broker, there is nothing to persist.
 */
public final class InMemoryBroker {

	private static final Map<String, InMemoryBroker> BROKERS = new ConcurrentHashMap<>();
	/** How long the threads of an idle broker and its connections stay. */
	private static final long IDLE_MILLIS = 2_000;

	/** Messages that may wait for the routing thread, for each connection and in each queue. */
	static final int MAX_WAITING = 100_000;
	/** Bytes that may wait for the routing thread, for each connection and in each queue. */
	static final long MAX_WAITING_BYTES = 64L * 1024 * 1024;

	private final String name;
	private final Backlog undelivered = new Backlog();
	/** By channel, the queues that were used; filled and emptied by the routing thread only. */
	private final Map<String, Queue> queues = new ConcurrentHashMap<>();
	private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
	private final Map<String, Envelope> retained = new ConcurrentHashMap<>();
	private final AtomicInteger roundRobin = new AtomicInteger();
	private final ExecutorService delivery;
	private volatile boolean available = true;
	private final AtomicBoolean dropOnSubscribe = new AtomicBoolean();

	/**
	 * A published message.
	 *
	 * @param expires {@link System#nanoTime()} after which a kept (retained) message is gone,
	 *            {@code Long.MAX_VALUE} without time-to-live
	 */
	private record Envelope(SimpleMessageContext context, byte[] payload, long expires) {

		boolean expired() {
			return expires != Long.MAX_VALUE && System.nanoTime() - expires > 0;
		}
	}

	/** Counts what waits somewhere. */
	private static final class Backlog {

		private final AtomicInteger messages = new AtomicInteger();
		private final AtomicLong bytes = new AtomicLong();

		void add(Envelope e) {
			messages.incrementAndGet();
			bytes.addAndGet(e.payload().length);
		}

		void remove(Envelope e) {
			messages.decrementAndGet();
			bytes.addAndGet(-e.payload().length);
		}

		/** One message of any size may always wait. */
		boolean hasRoom(int length) {
			int n = messages.get();
			return n == 0 || n < MAX_WAITING && bytes.get() + length <= MAX_WAITING_BYTES;
		}
	}

	/** A message that waits in a queue. */
	private record Waiting(Envelope envelope, int redelivery) {
	}

	/** What waits in a queue because nobody received from it. */
	private static final class Queue {

		private final Deque<Waiting> waiting = new ArrayDeque<>();
		private final Backlog backlog = new Backlog();
	}

	/** A client connection. */
	final class Connection {

		private final InMemoryInstance owner;
		private final Map<Long, SubscriptionHandle> subscriptions = new ConcurrentHashMap<>();
		/** The messages routed to this connection, in their order; a full buffer blocks here. */
		private final ExecutorService deliveries;
		private final Backlog backlog = new Backlog();
		private volatile boolean open = true;

		Connection(InMemoryInstance owner) {
			this.owner = owner;
			this.deliveries = oneThread("memory-broker-" + name + "-" + owner.getName());
		}

		private void deliver(SubscriptionHandle handle, Envelope e, int redelivery) {
			backlog.add(e);
			deliveries.execute(() -> {
				try {
					if (subscriptions.containsKey(handle.id())) {
						InMemoryBroker.this.deliver(handle, e, redelivery);
					} else if (isQueue(handle.context())) {
						// the receiver left meanwhile: for another one
						delivery.execute(() -> route(e, redelivery));
					}
				} finally {
					backlog.remove(e);
				}
			});
		}

		private boolean subscribes(SimpleMessageContext published) {
			return subscriptions.values().stream().anyMatch(h -> receives(h, published));
		}

		void subscribe(SubscriptionHandle handle) {
			if (!open) {
				throw new IllegalStateException("Connection closed");
			}
			if (dropOnSubscribe.compareAndSet(true, false)) {
				close();
				// a network reports the loss later, on another thread
				delivery.execute(() -> owner.lost(new IllegalStateException("Broker " + name + " dropped the connection")));
				throw new IllegalStateException("Connection dropped on subscribe");
			}
			subscriptions.put(handle.id(), handle);
			if (!isQueue(handle.context())) {
				// an expired retained message is gone for every later subscriber
				retained.values().removeIf(Envelope::expired);
				for (Map.Entry<String, Envelope> e : retained.entrySet()) {
					if (matches(handle.channel(), e.getKey())) {
						delivery.execute(() -> deliver(handle, e.getValue(), 0));
					}
				}
			} else if (queues.containsKey(handle.channel())) {
				delivery.execute(() -> drain(handle.channel()));
			}
		}

		void unsubscribe(SubscriptionHandle handle) {
			subscriptions.remove(handle.id());
		}

		void publish(SimpleMessageContext context, byte[] payload) {
			if (!open) {
				throw new IllegalStateException("Connection closed");
			}
			Queue q = isQueue(context) ? queues.get(context.getChannel()) : null;
			if (!undelivered.hasRoom(payload.length) || q != null && !q.backlog.hasRoom(payload.length)) {
				throw new IllegalStateException("Too much waits for delivery on broker " + name + ", channel " + context.getChannel());
			}
			for (Connection c : connections) {
				if (!c.backlog.hasRoom(payload.length) && c.subscribes(context)) {
					throw new IllegalStateException("Too much waits for a subscriber of channel " + context.getChannel() + " on broker " + name);
				}
			}
			Long ttl = Extensions.number(context.getExtensions().get(MessagingConstants.EXTENSION_TIME_TO_LIVE));
			// the time-to-live counts for what is kept: the retained message, and what waits in a queue
			long expires = ttl == null ? Long.MAX_VALUE : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, ttl));
			Envelope e = new Envelope(context, payload, expires);
			if (!isQueue(context) && Boolean.TRUE.equals(Extensions.bool(context.getExtensions().get(MessagingConstants.EXTENSION_RETAIN)))) {
				if (payload.length == 0) {
					retained.remove(context.getChannel());
				} else {
					retained.put(context.getChannel(), e);
				}
			}
			undelivered.add(e);
			delivery.execute(() -> {
				try {
					route(e, 0);
				} finally {
					undelivered.remove(e);
				}
			});
		}

		boolean isOpen() {
			return open;
		}

		void close() {
			open = false;
			subscriptions.clear();
			connections.remove(this);
		}

	}

	private InMemoryBroker(String name) {
		this.name = name;
		this.delivery = oneThread("memory-broker-" + name);
	}

	/**
	 * One thread, for the order; it ends when idle, so that a broker nobody uses any more keeps no
	 * thread, and with it no class loader of a bundle that was stopped.
	 */
	private static ExecutorService oneThread(String threadName) {
		ThreadPoolExecutor one = new ThreadPoolExecutor(1, 1, IDLE_MILLIS, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
			Thread t = new Thread(r, threadName);
			t.setDaemon(true);
			return t;
		});
		one.allowCoreThreadTimeOut(true);
		return one;
	}

	/**
	 * Returns the broker of the given name, creating it on first use.
	 *
	 * @param name the broker name
	 * @return the broker
	 */
	public static InMemoryBroker get(String name) {
		return BROKERS.computeIfAbsent(name, InMemoryBroker::new);
	}

	/**
	 * Removes a broker, dropping its connections and retained messages.
	 *
	 * @param name the broker name
	 */
	public static void remove(String name) {
		InMemoryBroker b = BROKERS.remove(name);
		if (b != null) {
			b.dropConnections();
			b.delivery.shutdownNow();
		}
	}

	/** @return the broker name */
	public String name() {
		return name;
	}

	/**
	 * Makes the broker reachable or not. When not, all connections drop and connects fail.
	 *
	 * @param available whether the broker is reachable
	 */
	public void setAvailable(boolean available) {
		this.available = available;
		if (!available) {
			dropConnections();
		}
	}

	/** Drops all connections, as a broker restart would. */
	public void dropConnections() {
		for (Connection c : new ArrayList<>(connections)) {
			c.close();
			c.owner.lost(new IllegalStateException("Broker " + name + " dropped the connection"));
		}
	}

	/**
	 * Drops the connection that makes the next subscription, the subscription failing — as when
	 * a connection breaks while an instance restores its subscriptions after a reconnect.
	 */
	public void dropOnNextSubscribe() {
		dropOnSubscribe.set(true);
	}

	/** @return the number of open connections */
	public int connectionCount() {
		return connections.size();
	}

	Connection connect(InMemoryInstance owner) {
		if (!available) {
			throw new IllegalStateException("Broker " + name + " is not available");
		}
		Connection c = new Connection(owner);
		connections.add(c);
		return c;
	}

	private void route(Envelope e, int redelivery) {
		String channel = e.context().getChannel();
		if (isQueue(e.context())) {
			// what waits longer goes first
			drain(channel);
			Receiver receiver = receiver(channel);
			if (receiver != null) {
				receiver.connection().deliver(receiver.handle(), e, redelivery);
			} else {
				Queue q = queues.computeIfAbsent(channel, k -> new Queue());
				q.waiting.add(new Waiting(e, redelivery));
				q.backlog.add(e);
			}
			return;
		}
		for (Connection c : connections) {
			for (SubscriptionHandle h : c.subscriptions.values()) {
				if (receives(h, e.context())) {
					c.deliver(h, e, redelivery);
				}
			}
		}
	}

	/** Whether a subscription takes a message: of the topics that match, or of its queue. */
	private static boolean receives(SubscriptionHandle h, SimpleMessageContext published) {
		boolean queue = isQueue(published);
		if (queue != isQueue(h.context())) {
			return false;
		}
		return queue ? published.getChannel().equals(h.channel())
				: matches(h.channel(), published.getChannel())
						&& (h.channelExtension() == null || h.channelExtension().equals(published.getChannelExtension()));
	}

	private record Receiver(Connection connection, SubscriptionHandle handle) {
	}

	/** The next receiver of a queue, {@code null} if it has none. */
	private Receiver receiver(String channel) {
		List<Receiver> candidates = new ArrayList<>();
		for (Connection c : connections) {
			for (SubscriptionHandle h : c.subscriptions.values()) {
				if (isQueue(h.context()) && channel.equals(h.channel())) {
					candidates.add(new Receiver(c, h));
				}
			}
		}
		return candidates.isEmpty() ? null : candidates.get(Math.floorMod(roundRobin.getAndIncrement(), candidates.size()));
	}

	/** Delivers what waits in a queue as long as it has a receiver; on the routing thread. */
	private void drain(String channel) {
		Queue q = queues.get(channel);
		if (q == null) {
			return;
		}
		while (!q.waiting.isEmpty()) {
			if (q.waiting.peek().envelope().expired()) {
				q.backlog.remove(q.waiting.poll().envelope());
				continue;
			}
			Receiver receiver = receiver(channel);
			if (receiver == null) {
				return;
			}
			Waiting next = q.waiting.poll();
			q.backlog.remove(next.envelope());
			receiver.connection().deliver(receiver.handle(), next.envelope(), next.redelivery());
		}
		queues.remove(channel);
	}

	private void deliver(SubscriptionHandle h, Envelope e, int redelivery) {
		SimpleMessageContext ctx = new SimpleMessageContextBuilder().withContext(e.context())
				.extensionEntry(MessagingConstants.EXTENSION_RETAIN, null).buildSimple();
		// always, so that a message still in the buffer when the subscription ends goes back to a queue
		Acknowledger ack = new Acknowledger() {
			@Override
			public void acknowledge() {
				// nothing to forget
			}

			@Override
			public void reject(boolean requeue) {
				if (requeue && redelivery < Acknowledger.MAX_REQUEUES) {
					delivery.execute(() -> route(e, redelivery + 1));
				}
			}

			@Override
			public void handBack() {
				delivery.execute(() -> route(e, redelivery));
			}
		};
		// not copied: a message gives its payload out read-only
		h.deliver(ctx, e.payload(), ack);
	}

	private static boolean isQueue(SimpleMessageContext ctx) {
		return MessagingConstants.CHANNEL_TYPE_QUEUE.equals(ctx.getExtensions().get(MessagingConstants.EXTENSION_CHANNEL_TYPE));
	}

	/**
	 * MQTT topic matching.
	 *
	 * @param filter the subscription filter, may contain {@code +} and {@code #}
	 * @param topic the topic of the message
	 * @return {@code true} if the filter matches
	 */
	public static boolean matches(String filter, String topic) {
		// level by level without splitting: this runs for every message and subscription
		int f = 0;
		int t = 0;
		while (true) {
			int fEnd = levelEnd(filter, f);
			int length = fEnd - f;
			if (length == 1 && filter.charAt(f) == '#') {
				return true;
			}
			if (t > topic.length()) {
				return false; // the topic has no more levels
			}
			int tEnd = levelEnd(topic, t);
			if (!(length == 1 && filter.charAt(f) == '+')
					&& !(length == tEnd - t && filter.regionMatches(f, topic, t, length))) {
				return false;
			}
			f = fEnd + 1;
			t = tEnd + 1;
			if (f > filter.length()) {
				return t > topic.length();
			}
		}
	}

	private static int levelEnd(String s, int from) {
		int end = s.indexOf('/', from);
		return end < 0 ? s.length() : end;
	}

}
