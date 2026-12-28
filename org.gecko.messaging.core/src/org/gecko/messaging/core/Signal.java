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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Something changed, for threads that wait for it. A lock and a condition, not a monitor: a
 * virtual thread that waits on a monitor keeps its carrier thread, and the scheduler replaces
 * only so many of them (256 by default), after which no virtual thread of the JVM runs anymore.
 * <p>
 * A waiting thread looks at {@link #seen()}, then at what it waits for, and then waits with what
 * it saw: a change between the two looks is not missed.
 * <p>
 * {@link #signal()} is never called under a monitor the waiting threads take: a woken virtual
 * thread owns the lock of the signal before it runs, and it gets no carrier while all of them
 * are held by threads that wait for that monitor.
 */
final class Signal {

	private final ReentrantLock lock = new ReentrantLock();
	private final Condition changed = lock.newCondition();
	private final AtomicLong changes = new AtomicLong();

	/** @return the changes so far, for {@link #await(long, long)} */
	long seen() {
		return changes.get();
	}

	/** Wakes every waiting thread. */
	void signal() {
		changes.incrementAndGet();
		lock.lock();
		try {
			changed.signalAll();
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Waits for a change after the given ones.
	 *
	 * @param seen the changes the caller saw before it looked
	 * @param millis how long to wait at most
	 * @throws InterruptedException if interrupted
	 */
	void await(long seen, long millis) throws InterruptedException {
		lock.lockInterruptibly();
		try {
			if (changes.get() == seen) {
				changed.await(millis, TimeUnit.MILLISECONDS);
			}
		} finally {
			lock.unlock();
		}
	}

}
