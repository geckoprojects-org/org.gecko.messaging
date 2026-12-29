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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushEvent;
import org.osgi.util.pushstream.PushEventConsumer;

/**
 * Publishes the messages of a stream in its order, within the send window of the instance —
 * shared by all its stream publishes and derived from the protocol's own limit, so that the
 * protocol never refuses a message for being one too many: the thread delivering the stream
 * waits for room, never a thread of the protocol. Single publishes and control messages count in
 * the window too and go before the next message of a stream. With {@code publishAwaitConnection}
 * the delivering thread also waits for the connection, at most that long; a message for which the
 * instance did not connect in time fails. Room is made by the promise callbacks, which run
 * apart from the workers, so that a stream delivered by the workers (a subscription passed on)
 * cannot wait for itself.
 * <p>
 * A failed message ends the publishing ({@code streamPublishFailures=stop}, the default) or is
 * skipped and counted ({@code continue}). With {@code streamPublishAwaitConnection=true} the
 * stream waits while the instance is not connected instead of failing its messages; a message
 * already handed over when the connection breaks still fails as above.
 */
final class StreamPublish implements PushEventConsumer<Message> {

	private final AbstractMessagingInstance instance;
	private final MessageContext context;
	private final boolean skipFailures;
	private final boolean awaitConnection;
	private final Deferred<Long> result;
	private final AtomicLong handedOver = new AtomicLong();
	private final AtomicInteger outstanding = new AtomicInteger();
	private final AtomicReference<Throwable> failure = new AtomicReference<>();
	private final AtomicBoolean done = new AtomicBoolean();
	private volatile boolean ended;

	/**
	 * @param instance the instance publishing
	 * @param context the context of every message, {@code null} for the context of each message
	 * @param failures {@code stop} or {@code continue}
	 * @param awaitConnection whether the stream waits while the instance is not connected
	 * @param result resolved with the number of messages handed over
	 */
	StreamPublish(AbstractMessagingInstance instance, MessageContext context, String failures, boolean awaitConnection,
			Deferred<Long> result, Runnable closeSource) {
		this.closeSource = closeSource;
		this.instance = instance;
		this.context = context;
		this.skipFailures = "continue".equals(failures);
		this.awaitConnection = awaitConnection;
		this.result = result;
	}

	/** Closes the stream the messages come from. */
	private final Runnable closeSource;

	/** @return the promise of the whole stream */
	Promise<Long> promise() {
		return result.getPromise();
	}

	@Override
	public long accept(PushEvent<? extends Message> event) throws Exception {
		switch (event.getType()) {
			case DATA:
				return publish(event.getData());
			case ERROR:
				fail(event.getFailure());
				return ABORT;
			default:
				ended = true;
				if (outstanding.get() == 0) {
					finish();
				}
				return ABORT;
		}
	}

	private long publish(Message message) throws InterruptedException {
		if (failure.get() != null) {
			return ABORT;
		}
		// the delivering thread waits, as for room in the window: the source holds the messages
		if (awaitConnection && !instance.awaitConnected()) {
			fail(new MessagingException("Messaging instance " + instance.getName() + " is closed"));
			return ABORT;
		}
		int acquired = instance.acquireSend();
		if (acquired == AbstractMessagingInstance.STOPPED) {
			fail(new MessagingException("Messaging instance " + instance.getName() + " is stopped"));
			return ABORT;
		}
		if (acquired == AbstractMessagingInstance.ON_CALLBACKS) {
			fail(new MessagingException("A stream publish of " + instance.getName() + " that has to wait (for room in the send "
					+ "window or for the connection) cannot run in a promise callback or a connection listener of the instance: "
					+ "that thread makes the room. Publish the stream on another thread"));
			return ABORT;
		}
		outstanding.incrementAndGet();
		Promise<Void> p = acquired == AbstractMessagingInstance.ACQUIRED ? instance.publishAcquired(message, context)
				: instance.promises().failed(new MessagingException("Messaging instance " + instance.getName()
						+ " did not connect within publishAwaitConnection (" + instance.getConnectionState() + ")"));
		p.onResolve(() -> handedOver(p));
		return failure.get() != null ? ABORT : CONTINUE;
	}

	private void handedOver(Promise<Void> p) {
		Throwable f;
		try {
			f = p.getFailure();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			f = e;
		}
		if (f != null && skipFailures) {
			instance.streamPublishFailed();
		} else if (f != null) {
			fail(f);
			// the failure came after the message was taken: the source would learn of it only
			// with its next message, which then is taken and not published, and a source that
			// has none stays open
			try {
				closeSource.run();
			} catch (RuntimeException e) {
				// closed already
			}
		} else {
			handedOver.incrementAndGet();
		}
		if (outstanding.decrementAndGet() == 0 && ended) {
			finish();
		}
	}

	private void fail(Throwable f) {
		if (failure.compareAndSet(null, f) && done.compareAndSet(false, true)) {
			result.fail(f);
		}
	}

	private void finish() {
		if (failure.get() == null && done.compareAndSet(false, true)) {
			result.resolve(handedOver.get());
		}
	}

}
