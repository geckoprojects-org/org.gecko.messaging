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

import java.util.function.BooleanSupplier;

/**
 * Credit between the two ends of an exchange: the receiver says how many messages the sender may
 * have sent in all, counted from the start, and the sender keeps below that. A grant is a total,
 * not an increment: it can be repeated, and a grant lost on the way is made up by the next one.
 * <p>
 * The receiver ({@link Grant}) grants what it took plus its window, the buffer it has. The sender
 * ({@link Gate}) counts what it sent. Neither has a thread or a timer.
 */
final class SessionCredit {

	private SessionCredit() {
	}

	/** The receiving end: what it grants the sender. */
	static final class Grant {

		private final int window;
		/** Guarded by this. */
		private long taken;
		/** Guarded by this. */
		private long received;
		/** Guarded by this. */
		private long announced;

		/** @param window the messages the receiver holds at most, {@code 0} for no credit */
		Grant(int window) {
			this.window = Math.max(0, window);
			this.announced = this.window;
		}

		/** Guarded by this: what the increments told so far add up to. */
		private long credited;

		/**
		 * For a sender that adds up increments instead of reading totals.
		 *
		 * @return what was granted since this was asked last, at first the window
		 */
		synchronized long increment() {
			long n = taken + window - credited;
			credited = taken + window;
			return n;
		}

		/** @return whether the receiver grants credit at all */
		boolean enabled() {
			return window > 0;
		}

		/** @return the messages the sender may have sent in all: those taken and the window */
		synchronized long total() {
			return taken + window;
		}

		/** Notes that the total was told to the sender, in a message of another purpose. */
		synchronized void announced() {
			announced = taken + window;
		}

		/**
		 * The application took a message.
		 *
		 * @return the total to tell the sender now, {@code -1} while a grant is not due: grants go
		 *         in batches of half the window
		 */
		synchronized long took() {
			taken++;
			if (window == 0 || taken + window - announced < Math.max(1, window / 2)) {
				return -1;
			}
			announced = taken + window;
			return announced;
		}

		/**
		 * A message of the sender arrived.
		 *
		 * @return {@code false} if the sender sent more than it was granted
		 */
		synchronized boolean received() {
			received++;
			return window == 0 || received <= taken + window;
		}

	}

	/** The sending end: holds messages back while the receiver is behind. */
	static final class Gate {

		/** Guarded by this. */
		private boolean limited;
		/** Guarded by this. */
		private long granted;
		/** Guarded by this. */
		private long sent;
		/** Guarded by this. */
		private boolean ended;

		/**
		 * The receiver granted a total. Without any grant the sender sends without credit.
		 *
		 * @param total the messages the sender may have sent in all, {@code null} for none named
		 */
		synchronized void granted(Long total) {
			if (total == null || total <= 0) {
				return;
			}
			limited = true;
			if (total > granted) {
				granted = total;
				notifyAll();
			}
		}

		/**
		 * The receiver granted more, as an increment: a receiver that tells no totals.
		 *
		 * @param increment the messages the sender may send in addition, {@code null} for none named
		 */
		synchronized void add(Long increment) {
			if (increment == null || increment <= 0) {
				return;
			}
			limited = true;
			granted = granted > Long.MAX_VALUE - increment ? Long.MAX_VALUE : granted + increment;
			notifyAll();
		}

		/** @return whether the receiver granted credit */
		synchronized boolean limited() {
			return limited;
		}

		/**
		 * Takes credit for one message without waiting.
		 *
		 * @return {@code false} if the receiver is behind
		 */
		synchronized boolean tryTake() {
			if (limited && sent >= granted) {
				return false;
			}
			sent++;
			return true;
		}

		/**
		 * Takes credit for one message, waiting for it on the calling thread.
		 *
		 * @param pollMillis how often to ask whether to give up
		 * @param giveUp whether to stop waiting
		 * @return {@code false} if the gate ended or the caller gave up
		 * @throws InterruptedException if interrupted
		 */
		synchronized boolean take(long pollMillis, BooleanSupplier giveUp) throws InterruptedException {
			while (!ended && limited && sent >= granted) {
				if (giveUp.getAsBoolean()) {
					return false;
				}
				wait(Math.max(1, pollMillis));
			}
			if (ended) {
				return false;
			}
			sent++;
			return true;
		}

		/** Ends the gate: who waits for credit returns. */
		synchronized void end() {
			ended = true;
			notifyAll();
		}

	}

}
