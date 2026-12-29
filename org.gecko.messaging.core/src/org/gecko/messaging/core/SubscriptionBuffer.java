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
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.dto.SubscriptionDTO;
import org.osgi.util.pushstream.PushEvent;
import org.osgi.util.pushstream.PushEvent.EventType;
import org.osgi.util.pushstream.QueuePolicy;

/**
 * The buffer of a subscription stream: bounded in messages and in payload bytes, with the queue
 * policy of the subscription, and settling what it discards. Messages count from entering the
 * buffer until the stream takes them ({@link #taken}).
 * <p>
 * {@code DISCARD_OLDEST} counts what it discards as dropped and rejects it without re-queue, so
 * that it does not hold a place of the broker's flow control for ever. With a group header it
 * discards whole groups, so that what stays starts with a group start (a key frame).
 * <p>
 * When its stream is closed the buffer is {@link #release() released}: a delivery waiting for
 * room returns, and what is buffered or still arrives is settled as abandoned. Otherwise a
 * delivery blocked on a full buffer would hold the protocol's thread for ever, as nothing takes
 * from the queue of a closed stream.
 */
final class SubscriptionBuffer implements QueuePolicy<Message, BlockingQueue<PushEvent<? extends Message>>> {

	private enum Policy {
		BLOCK, DISCARD_OLDEST, FAIL
	}

	private final int size;
	private final long maxBytes;
	private final Policy policy;
	private final String groupHeader;
	private final AtomicReference<SubscriptionHandle> handle = new AtomicReference<>();
	/** Guarded by this. */
	private int messages;
	/** Guarded by this. */
	private long bytes;
	/** Guarded by this. */
	private long blockedNanos;
	/** Room was made, or the buffer ended or was released. */
	private final Signal room = new Signal();
	/** The messages the buffer dropped. Guarded by this. */
	private long dropped;
	/** The stream is closed: nothing takes from the queue any more. Guarded by this. */
	/** Messages dropped and abandoned under the monitor that are not settled yet. */
	private List<Message> toDrop;
	private List<Message> toAbandon;
	private boolean released;
	/** The end of the stream is in the queue: nothing goes in behind it. Guarded by this. */
	private boolean ended;
	/** The queue of the stream, once made. */
	private volatile BlockingQueue<PushEvent<? extends Message>> queue;
	/**
	 * A group lost messages: the rest of it is discarded as it arrives, up to the next group
	 * start. Guarded by this.
	 */
	private boolean skipping;
	/**
	 * Messages were discarded from the queue: what the stream takes next is dropped up to the next
	 * group start. The stream takes from the queue without this lock, so it may get hold of a
	 * message of a group while the messages before it are discarded. Guarded by this.
	 */
	private boolean gap;
	/** Messages that start a group, in the queue or taken from it and not yet reported; guarded by this. */
	private int groupStarts;

	private SubscriptionBuffer(int size, long maxBytes, Policy policy, String groupHeader) {
		this.size = size;
		this.maxBytes = maxBytes;
		this.policy = policy;
		this.groupHeader = groupHeader;
	}

	/**
	 * Returns the buffer of a subscription: its own settings, bounded by the instance's.
	 *
	 * @param config the instance configuration
	 * @param defaultPolicy the protocol's default queue policy
	 * @param context the subscription context
	 * @return the buffer
	 * @throws MessagingException if a setting is invalid or above the instance's
	 */
	static SubscriptionBuffer of(MessagingConfiguration config, String defaultPolicy, MessageContext context) {
		Object sizeValue = context.getExtensions().get(EXTENSION_BUFFER_SIZE);
		Object bytesValue = context.getExtensions().get(EXTENSION_BUFFER_BYTES);
		Object policyValue = context.getExtensions().get(EXTENSION_QUEUE_POLICY);
		Object groupValue = context.getExtensions().get(EXTENSION_GROUP_HEADER);
		int size = config.bufferSize();
		long maxBytes = config.bufferBytes();
		if (sizeValue != null) {
			size = (int) bounded(EXTENSION_BUFFER_SIZE, Extensions.number(sizeValue), size);
		}
		if (bytesValue != null) {
			maxBytes = bounded(EXTENSION_BUFFER_BYTES, Extensions.number(bytesValue), maxBytes);
		}
		String name = policyValue != null ? policyValue.toString() : config.queuePolicy(defaultPolicy);
		Policy policy;
		try {
			policy = Policy.valueOf(name.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			throw new MessagingException("Unknown queue policy '" + name + "'", e);
		}
		return new SubscriptionBuffer(size, maxBytes, policy, groupValue == null ? null : groupValue.toString());
	}

	private static long bounded(String key, Long value, long max) {
		if (value == null || value < 1 || value > max) {
			throw new MessagingException(key + " must be between 1 and " + max + " (the instance's limit), not " + value);
		}
		return value;
	}

	/**
	 * @return a new, empty queue of the buffer's size and one place more, kept for the end of the
	 *         stream: the end never waits for room; it takes memory as it fills
	 */
	BlockingQueue<PushEvent<? extends Message>> newQueue() {
		BlockingQueue<PushEvent<? extends Message>> q = new LinkedBlockingQueue<>(size + 1);
		queue = q;
		return q;
	}

	/** @param h the subscription, once the stream is connected */
	void attach(SubscriptionHandle h) {
		handle.set(h);
	}

	@Override
	public void doOffer(BlockingQueue<PushEvent<? extends Message>> queue, PushEvent<? extends Message> event) throws Exception {
		if (event.getType() != EventType.DATA) {
			synchronized (this) {
				// The end has a place of its own in the queue and does not wait for room: who
				// closes a subscription (stop, a timer, a thread of the protocol) is never held
				// by an application that does not take its messages. What is buffered stays for
				// the stream; a delivery waiting for room returns.
				ended = true;
				// a second end finds the place taken and is of no use
				queue.offer(event);
			}
			room.signal();
			return;
		}
		try {
			offerData(queue, event);
		} finally {
			settle();
		}
	}

	private void offerData(BlockingQueue<PushEvent<? extends Message>> queue, PushEvent<? extends Message> event) throws Exception {
		long n = bytes(event.getData());
		boolean first = true;
		long waited = 0;
		while (true) {
			long seen = room.seen();
			long wait = 0;
			synchronized (this) {
				blockedNanos += waited;
				if (released || ended) {
					abandonLater(event.getData());
					return;
				}
				if (first && groupHeader != null) {
					if (startsGroup(event)) {
						skipping = false;
					} else if (skipping) {
						dropLater(event.getData());
						return;
					}
				}
				first = false;
				full: while (!fits(n) || !queue.offer(event)) {
					switch (policy) {
						case FAIL:
							throw new MessagingException("The buffer of the subscription is full (" + messages + " messages, " + bytes
									+ " bytes)");
						case DISCARD_OLDEST:
							if (!discardOldest(queue)) {
								// nothing to discard: the stream took the message that counts but
								// has not said so yet, and needs this lock to say it
								wait = 10;
								break full;
							}
							if (groupHeader != null && groupStarts == 0 && !startsGroup(event)) {
								// no start of a group is left behind what was discarded, so it was
								// of the group of this message: the message and the rest of its
								// group are of no use. An empty queue does not tell: the stream may
								// hold the start of the group, taken from the queue and not yet
								// reported
								skipping = true;
								dropLater(event.getData());
								return;
							}
							break;
						default:
							wait = 100;
							break full;
					}
				}
				if (wait == 0) {
					messages++;
					bytes += n;
					if (groupHeader != null && startsGroup(event.getData())) {
						groupStarts++;
					}
					return;
				}
			}
			// for room, not on the monitor: a virtual thread would keep its carrier while it waits
			long start = System.nanoTime();
			room.await(seen, wait);
			waited = policy == Policy.BLOCK ? System.nanoTime() - start : 0;
		}
	}

	/**
	 * @param n the size of a message
	 * @return {@code false} if offering a message of that size now would wait for room
	 */
	synchronized boolean hasRoom(long n) {
		return policy != Policy.BLOCK || released || ended || fits(n);
	}

	/** A message larger than the byte limit is taken into an empty buffer, alone. */
	private boolean fits(long n) {
		return messages == 0 || messages < size && bytes + n <= maxBytes;
	}

	/** @return {@code false} if the queue had nothing to discard */
	private boolean discardOldest(BlockingQueue<PushEvent<? extends Message>> queue) {
		PushEvent<? extends Message> oldest = queue.poll();
		if (oldest == null) {
			return false;
		}
		discarded(oldest);
		if (groupHeader != null) {
			gap = true;
			// the rest of the group is of no use without its start
			PushEvent<? extends Message> next;
			while ((next = queue.peek()) != null && !startsGroup(next) && queue.remove(next)) {
				discarded(next);
			}
		}
		return true;
	}

	private boolean startsGroup(PushEvent<? extends Message> event) {
		return event.getType() != EventType.DATA || startsGroup(event.getData());
	}

	private boolean startsGroup(Message message) {
		Object v = message.getContext() == null ? null : message.getContext().getHeaders().get(groupHeader);
		return Boolean.TRUE.equals(Extensions.bool(v));
	}

	private void discarded(PushEvent<? extends Message> event) {
		if (event.getType() != EventType.DATA) {
			return;
		}
		Message message = event.getData();
		messages--;
		bytes -= bytes(message);
		if (groupHeader != null && startsGroup(message)) {
			groupStarts--;
		}
		dropLater(message);
	}

	/**
	 * The stream of the buffer is closed: a delivery waiting for room returns, what is buffered
	 * and what still arrives is settled as abandoned.
	 */
	void release() {
		BlockingQueue<PushEvent<? extends Message>> q = queue;
		synchronized (this) {
			if (released) {
				return;
			}
			released = true;
			PushEvent<? extends Message> event;
			while (q != null && (event = q.poll()) != null) {
				if (event.getType() == EventType.DATA) {
					messages--;
					bytes -= bytes(event.getData());
					abandonLater(event.getData());
				}
			}
		}
		room.signal();
		settle();
	}

	/**
	 * The queue subscription of the buffer ended, and the messages the stream has not taken were
	 * handed back to the broker: they leave the buffer. Messages without acknowledgement stay,
	 * nobody else gets them.
	 */
	void dropHandedBack() {
		BlockingQueue<PushEvent<? extends Message>> q = queue;
		if (q == null) {
			return;
		}
		synchronized (this) {
			for (Iterator<PushEvent<? extends Message>> it = q.iterator(); it.hasNext();) {
				PushEvent<? extends Message> event = it.next();
				if (event.getType() != EventType.DATA || AcknowledgeSupport.of(event.getData()) == null) {
					continue;
				}
				it.remove();
				messages--;
				bytes -= bytes(event.getData());
				if (groupHeader != null && startsGroup(event.getData())) {
					groupStarts--;
				}
			}
		}
		room.signal();
	}

	/** A message the closed stream will not take. */
	private static void abandon(Message message) {
		AcknowledgeSupport ack = AcknowledgeSupport.of(message);
		if (ack != null) {
			ack.abandoned();
		}
	}

	/** @return the messages the buffer takes at most */
	int size() {
		return size;
	}

	/** @return {@code true} if a full buffer drops messages instead of blocking or failing */
	boolean dropsWhenFull() {
		return policy == Policy.DISCARD_OLDEST;
	}

	/** @return {@code true} if a delivery into the full buffer waits for room */
	boolean blocksWhenFull() {
		return policy == Policy.BLOCK;
	}

	/** @return the messages in the buffer, not yet taken by the stream */
	synchronized int buffered() {
		return Math.max(0, messages);
	}

	/** Under the monitor: a message that does not reach the stream, settled by {@link #settle()}. */
	private void dropLater(Message message) {
		dropped++;
		if (toDrop == null) {
			toDrop = new ArrayList<>();
		}
		toDrop.add(message);
	}

	/** Under the monitor: a message the closed stream will not take, settled by {@link #settle()}. */
	private void abandonLater(Message message) {
		if (AcknowledgeSupport.of(message) == null) {
			return;
		}
		if (toAbandon == null) {
			toAbandon = new ArrayList<>();
		}
		toAbandon.add(message);
	}

	/**
	 * Settles what was dropped and abandoned under the monitor, outside it: settling calls the
	 * client library (a reject is network I/O) and callbacks of the application, and neither may
	 * hold the stream, the runtime DTO or a close of the stream meanwhile — or deadlock with a
	 * lock of the application.
	 */
	private void settle() {
		List<Message> drop;
		List<Message> abandon;
		synchronized (this) {
			drop = toDrop;
			abandon = toAbandon;
			toDrop = null;
			toAbandon = null;
		}
		if (drop != null) {
			drop.forEach(this::settleDropped);
		}
		if (abandon != null) {
			abandon.forEach(SubscriptionBuffer::abandon);
		}
	}

	/** Counts and settles a message that does not reach the stream. Not under the monitor. */
	private void dropped(Message message) {
		synchronized (this) {
			dropped++;
		}
		settleDropped(message);
	}

	private void settleDropped(Message message) {
		SubscriptionHandle h = handle.get();
		if (h != null) {
			h.dropped();
		}
		AcknowledgeSupport ack = AcknowledgeSupport.of(message);
		if (ack != null) {
			// an overload is no reason to hand the message to another receiver
			ack.discarded();
		}
	}

	/**
	 * The stream took a message from the buffer.
	 *
	 * @param message the message
	 * @return {@code true} to deliver it; {@code false} if it is dropped, as a message of a group
	 *         that lost messages before it
	 */
	boolean taken(Message message) {
		boolean drop;
		synchronized (this) {
			messages--;
			bytes -= bytes(message);
			if (groupHeader != null && startsGroup(message)) {
				groupStarts--;
				gap = false;
			}
			drop = gap;
		}
		room.signal();
		if (drop) {
			dropped(message);
			return false;
		}
		AcknowledgeSupport ack = AcknowledgeSupport.of(message);
		if (ack != null) {
			ack.taken();
		}
		return true;
	}

	/**
	 * The size a message counts with: its payload and its headers. A message can be all headers,
	 * such as MQTT user properties under an empty payload.
	 */
	private static long bytes(Message message) {
		long n = message.payload().remaining();
		Map<String, Object> headers = message.getContext().getHeaders();
		if (headers != null && !headers.isEmpty()) {
			for (Map.Entry<String, Object> e : headers.entrySet()) {
				n += e.getKey().length() + (e.getValue() instanceof CharSequence c ? c.length() : 8);
			}
		}
		return n;
	}

	/** Fills in the buffer part of a subscription DTO. */
	synchronized void fill(SubscriptionDTO dto) {
		dto.bufferSize = size;
		dto.bufferBytes = maxBytes;
		dto.bufferedMessages = Math.max(0, messages);
		dto.bufferedBytes = Math.max(0, bytes);
		dto.blockedMillis = TimeUnit.NANOSECONDS.toMillis(blockedNanos);
		if (handle.get() == null) {
			// not attached to a subscription of its own: the buffer's drops are all there are
			dto.droppedMessages = dropped;
		}
	}

}
