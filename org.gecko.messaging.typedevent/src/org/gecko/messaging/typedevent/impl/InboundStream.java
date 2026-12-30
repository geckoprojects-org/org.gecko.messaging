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
package org.gecko.messaging.typedevent.impl;

import java.util.function.Consumer;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageSubscription;
import org.osgi.util.promise.Promises;
import org.osgi.util.pushstream.PushStream;

/**
 * The subscription of an inbound route. A stream that ends without the route having closed it,
 * such as one whose buffer overflowed with {@code queuePolicy=FAIL} or one of an instance that
 * gave up, is counted as a drop and subscribed again, after a wait that doubles from
 * {@value #FIRST_WAIT_MILLIS} ms up to {@value #LONGEST_WAIT_MILLIS} ms and starts over with the
 * next message received.
 */
final class InboundStream {

	static final long FIRST_WAIT_MILLIS = 1_000;
	static final long LONGEST_WAIT_MILLIS = 30_000;

	private final MessageSubscription subscription;
	private final String channel;
	private final Consumer<Message> receiver;
	private final Drops drops;
	private final long firstWait;
	private volatile long wait;
	private volatile boolean closed;
	private volatile PushStream<Message> stream;

	InboundStream(MessageSubscription subscription, String channel, Consumer<Message> receiver, Drops drops) {
		this(subscription, channel, receiver, drops, FIRST_WAIT_MILLIS);
	}

	InboundStream(MessageSubscription subscription, String channel, Consumer<Message> receiver, Drops drops, long firstWait) {
		this.subscription = subscription;
		this.channel = channel;
		this.receiver = receiver;
		this.drops = drops;
		this.firstWait = firstWait;
		this.wait = firstWait;
	}

	/** Subscribes. A failure of the first subscription is that of the caller. */
	void open() {
		subscribe();
	}

	private void subscribe() {
		PushStream<Message> s = subscription.subscribe(channel);
		stream = s;
		if (closed) {
			s.close();
			return;
		}
		s.forEach(m -> {
			if (wait != firstWait) {
				wait = firstWait;
			}
			try {
				receiver.accept(m);
			} catch (RuntimeException e) {
				if (closed) {
					// the route went while this one was delivered, and its publisher with it
					return;
				}
				// remote input must not end the subscription
				drops.drop("not delivered (" + e.getClass().getSimpleName() + ")");
			}
		}).then(done -> {
			ended(null);
			return null;
		}, failed -> ended(failed.getFailure()));
	}

	private void ended(Throwable cause) {
		if (closed) {
			return;
		}
		drops.drop("subscription ended (" + (cause == null ? "closed" : cause.getClass().getSimpleName()) + ")");
		long w = wait;
		wait = Math.min(LONGEST_WAIT_MILLIS, w * 2);
		Promises.resolved(null).delay(w).onResolve(() -> {
			if (closed) {
				return;
			}
			try {
				subscribe();
			} catch (RuntimeException e) {
				ended(e);
			}
		});
	}

	void close() {
		closed = true;
		PushStream<Message> s = stream;
		if (s != null) {
			s.close();
		}
	}

}
