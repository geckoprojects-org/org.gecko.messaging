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
package org.gecko.messaging.core.outgoing;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounds the bytes a server holds for all its receivers together. A bound of frames per receiver
 * does not: receivers times frames times the largest message exceeds any heap.
 * <p>
 * A message that goes to many receivers is held once and counts once, until the last of them has
 * it. When the sum exceeds the limit, the receiver with the most bytes waiting is dropped: it is
 * the one that does not read, and the others are not to pay for it.
 */
public final class OutgoingBytes {

	/** How long a dropped receiver may take to let go of its bytes before another one is dropped. */
	private static final long RELEASE_NANOS = TimeUnit.SECONDS.toNanos(1);

	private final long max;
	private final AtomicLong total = new AtomicLong();
	private final Set<Receiver> receivers = ConcurrentHashMap.newKeySet();
	/** Under this: the receiver dropped last, and when. */
	private Receiver dropped;
	private long droppedAt;

	/**
	 * Creates the account.
	 *
	 * @param max the most bytes waiting
	 */
	public OutgoingBytes(long max) {
		this.max = max;
	}

	/** Bytes held once, for one or more receivers. */
	public final class Message {

		private final long size;
		private final AtomicInteger holders = new AtomicInteger();

		private Message(long size) {
			this.size = size;
		}

	}

	/** The account of one receiver. */
	public final class Receiver {

		private final Runnable drop;
		private final AtomicLong waiting = new AtomicLong();

		private Receiver(Runnable drop) {
			this.drop = drop;
		}

		/**
		 * The message waits for this receiver. Followed by exactly one {@link #done}.
		 *
		 * @param message the message
		 */
		public void add(Message message) {
			waiting.addAndGet(message.size);
			if (message.holders.getAndIncrement() == 0) {
				total.addAndGet(message.size);
			}
		}

		/**
		 * The message was written to this receiver, or never will be.
		 *
		 * @param message the message
		 */
		public void done(Message message) {
			waiting.addAndGet(-message.size);
			if (message.holders.decrementAndGet() == 0) {
				total.addAndGet(-message.size);
			}
		}

		/** The receiver is gone. What still waits for it counts until it is {@link #done}. */
		public void close() {
			receivers.remove(this);
		}

	}

	/**
	 * Adds a receiver.
	 *
	 * @param drop ends the receiver, so that what waits for it is {@link Receiver#done}; called
	 *        without a lock
	 * @return its account
	 */
	public Receiver receiver(Runnable drop) {
		Receiver r = new Receiver(drop);
		receivers.add(r);
		return r;
	}

	/**
	 * @param size the bytes of a message
	 * @return the message, to add to its receivers
	 */
	public Message message(long size) {
		return new Message(size);
	}

	/** @return the bytes waiting */
	public long waiting() {
		return total.get();
	}

	/** Drops receivers while too much waits. Called after a message was added to its receivers. */
	public void check() {
		while (total.get() > max) {
			Receiver most = null;
			synchronized (this) {
				if (dropped != null && dropped.waiting.get() > 0 && System.nanoTime() - droppedAt < RELEASE_NANOS) {
					return; // its bytes are about to go
				}
				long bytes = 0;
				for (Receiver r : receivers) {
					long n = r.waiting.get();
					if (n > bytes) {
						bytes = n;
						most = r;
					}
				}
				if (most == null) {
					return;
				}
				receivers.remove(most);
				dropped = most;
				droppedAt = System.nanoTime();
			}
			most.drop.run();
		}
	}

}
