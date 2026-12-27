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
package org.gecko.messaging.tck;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;

import org.gecko.messaging.api.Message;
import org.osgi.util.promise.Promise;

/**
 * Accounts for every message of a test (#54): each payload carries its sender and a sequence
 * number, the ledger notes what was sent, which publish failed and what arrived. At the end
 * the books balance: a message that did not arrive was reported to its sender as failed, or the
 * instance counted it as dropped — otherwise it was lost silently.
 * <p>
 * Thread safe; a sender publishes from one thread at a time.
 */
public final class Ledger {

	/** The least size of a payload: sender, sequence number and time of sending. */
	public static final int MIN_SIZE = 3 * Long.BYTES;

	private final List<Sender> senders = new ArrayList<>();
	private long duplicates;
	private long outOfOrder;
	private long foreign;

	/** One source of messages with sequence numbers of its own. */
	public final class Sender {

		private final int id;
		private long sent;
		private final BitSet failed = new BitSet();
		private final BitSet received = new BitSet();
		private long highest = -1;

		private Sender(int id) {
			this.id = id;
		}

		/**
		 * The payload of the next message of this sender.
		 *
		 * @param size the size in bytes, at least {@link Ledger#MIN_SIZE}
		 * @return the payload, noted as sent
		 */
		public ByteBuffer next(int size) {
			ByteBuffer payload = ByteBuffer.allocate(Math.max(MIN_SIZE, size));
			synchronized (Ledger.this) {
				payload.putLong(0, id);
				payload.putLong(Long.BYTES, sent++);
			}
			payload.putLong(2 * Long.BYTES, System.nanoTime());
			return payload;
		}

		/**
		 * Notes the failure of a publish, if it fails.
		 *
		 * @param <T> the type of the promise
		 * @param payload the payload of the message, from {@link #next(int)}
		 * @param published the promise of the publish
		 * @return the promise
		 */
		public <T> Promise<T> published(ByteBuffer payload, Promise<T> published) {
			long seq = payload.getLong(Long.BYTES);
			return published.onFailure(f -> {
				synchronized (Ledger.this) {
					failed.set((int) seq);
				}
			});
		}
	}

	/** @return a new sender */
	public synchronized Sender sender() {
		Sender s = new Sender(senders.size());
		senders.add(s);
		return s;
	}

	/**
	 * Notes a received message.
	 *
	 * @param message the message
	 * @return the time from {@link Sender#next(int)} to now in nanoseconds, {@code -1} for a
	 *         message that is none of this ledger
	 */
	public long received(Message message) {
		long now = System.nanoTime();
		ByteBuffer payload = message.payload();
		synchronized (this) {
			if (payload.remaining() < MIN_SIZE || payload.getLong(0) < 0 || payload.getLong(0) >= senders.size()) {
				foreign++;
				return -1;
			}
			Sender s = senders.get((int) payload.getLong(0));
			long seq = payload.getLong(Long.BYTES);
			if (seq < 0 || seq >= s.sent) {
				foreign++;
				return -1;
			}
			if (s.received.get((int) seq)) {
				duplicates++;
			} else {
				s.received.set((int) seq);
				if (seq < s.highest) {
					outOfOrder++;
				}
				s.highest = Math.max(s.highest, seq);
			}
		}
		return now - payload.getLong(2 * Long.BYTES);
	}

	/** @return the messages handed out by all senders */
	public synchronized long sent() {
		return senders.stream().mapToLong(s -> s.sent).sum();
	}

	/** @return the messages whose publish failed */
	public synchronized long failed() {
		return senders.stream().mapToLong(s -> s.failed.cardinality()).sum();
	}

	/** @return the different messages that arrived */
	public synchronized long received() {
		return senders.stream().mapToLong(s -> s.received.cardinality()).sum();
	}

	/** @return the messages that arrived once more */
	public synchronized long duplicates() {
		return duplicates;
	}

	/** @return the messages that arrived after a later one of their sender */
	public synchronized long outOfOrder() {
		return outOfOrder;
	}

	/** @return the received messages that no sender of this ledger sent */
	public synchronized long foreign() {
		return foreign;
	}

	/**
	 * @return the messages that did not arrive although their publish did not fail: dropped and
	 *         counted by the instance, or lost
	 */
	public synchronized long missing() {
		long missing = 0;
		for (Sender s : senders) {
			for (int seq = 0; seq < s.sent; seq++) {
				if (!s.received.get(seq) && !s.failed.get(seq)) {
					missing++;
				}
			}
		}
		return missing;
	}

	/** @return the messages that arrived or whose publish failed: those accounted for without a count of drops */
	public synchronized long settled() {
		return sent() - missing();
	}

	@Override
	public synchronized String toString() {
		return String.format(Locale.ROOT, "sent %d, received %d, failed %d, missing %d, duplicates %d, out of order %d, foreign %d",
				sent(), received(), failed(), missing(), duplicates, outOfOrder, foreign);
	}

}
