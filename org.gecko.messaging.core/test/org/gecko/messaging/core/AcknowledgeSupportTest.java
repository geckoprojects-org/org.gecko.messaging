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

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_BUFFER_SIZE;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_CHANNEL_TYPE;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_QUEUE_POLICY;
import static org.gecko.messaging.api.MessagingConstants.CHANNEL_TYPE_QUEUE;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContext;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContextBuilder;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The acknowledgement decision of a subscription. */
class AcknowledgeSupportTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	/**
	 * The acceptance is told the broker when the stream takes the message. A function that
	 * accepted and then failed kept the message from the stream: the broker was never told, and
	 * the message held its place in the window for the life of the subscription.
	 */
	@Test
	void aFunctionThatAcceptsAndThenFailsLeavesNoMessageOpen() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.startStandalone();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		MessageContext ctx = instance.newBuilder().channel("c").adapt(AcknowledgeMessageContextBuilder.class).acknowledgeFunction(m -> {
			((AcknowledgeMessageContext) m.getContext()).getAcknowledgeHandler().acknowledge();
			throw new IllegalStateException("fails after its decision");
		}).messageContextBuilder().buildContext();
		List<Message> received = new CopyOnWriteArrayList<>();
		instance.subscribe(ctx).forEach(received::add);
		SubscriptionHandle handle = subscriptions.get(0);
		AtomicInteger acknowledged = new AtomicInteger();
		AtomicInteger rejected = new AtomicInteger();

		for (int i = 0; i < 5; i++) {
			handle.deliver(new SimpleMessageContextBuilder().channel("c").buildSimple(), new byte[0], new Acknowledger() {
				@Override
				public void acknowledge() {
					acknowledged.incrementAndGet();
				}

				@Override
				public void reject(boolean requeue) {
					rejected.incrementAndGet();
				}
			});
		}

		assertThat(acknowledged.get() + rejected.get()).as("messages the broker was told about").isEqualTo(5);
		assertThat(acknowledged).as("accepted, as the function decided").hasValue(5);
		assertThat(handle.openAcknowledgements).isEmpty();
		assertThat(received).as("a failed decision keeps the message from the stream").isEmpty();
	}

	/** Kept as the last value, it held the consumer of its subscription, and with it a connection long gone. */
	@Test
	void aMessageKeptByTheApplicationKeepsNoConnection() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.startStandalone();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		List<Message> kept = new CopyOnWriteArrayList<>();
		instance.subscribe("k").forEach(kept::add);
		CountDownLatch told = new CountDownLatch(1);
		WeakReference<Acknowledger> protocol = deliver(subscriptions.get(0), told);
		assertThat(told.await(5, TimeUnit.SECONDS)).as("acknowledged").isTrue();

		while (protocol.get() != null && System.currentTimeMillis() < end + 5000) {
			System.gc();
			Thread.sleep(20);
		}
		assertThat(kept).hasSize(1);
		assertThat(protocol.get()).as("the side of the protocol").isNull();
	}

	/** In a method of its own: no variable of the test holds the acknowledger. */
	private static WeakReference<Acknowledger> deliver(SubscriptionHandle handle, CountDownLatch told) {
		Acknowledger acknowledger = new Acknowledger() {
			@Override
			public void acknowledge() {
				told.countDown();
			}

			@Override
			public void reject(boolean requeue) {
				// not here
			}
		};
		handle.deliver(new SimpleMessageContextBuilder().channel("k").buildSimple(), new byte[0], acknowledger);
		return new WeakReference<>(acknowledger);
	}

	/** Settling a discarded message is the client library's I/O: it holds neither the runtime nor the stream. */
	@Test
	void settlingADiscardedMessageHoldsNoOneElse() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.startStandalone();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		MessageContext ctx = instance.newBuilder().channel("d").extensionEntry(EXTENSION_BUFFER_SIZE, 1)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "discard_oldest").buildContext();
		CountDownLatch go = new CountDownLatch(1);
		CountDownLatch settling = new CountDownLatch(1);
		CountDownLatch settle = new CountDownLatch(1);
		instance.subscribe(ctx).forEach(m -> {
			try {
				go.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		SubscriptionHandle handle = subscriptions.get(0);
		Acknowledger slow = new Acknowledger() {
			@Override
			public void acknowledge() {
				held();
			}

			@Override
			public void reject(boolean requeue) {
				held();
			}

			private void held() {
				settling.countDown();
				try {
					settle.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		};
		Thread protocol = new Thread(() -> {
			for (int i = 0; i < 4; i++) {
				handle.deliver(new SimpleMessageContextBuilder().channel("d").buildSimple(), new byte[] { (byte) i }, slow);
			}
		});
		protocol.setDaemon(true);
		protocol.start();
		try {
			assertThat(settling.await(5, TimeUnit.SECONDS)).as("a message was discarded").isTrue();
			CompletableFuture<Integer> read = CompletableFuture.supplyAsync(() -> instance.getRuntimeDTO().subscriptions.length);
			assertThat(read.get(2, TimeUnit.SECONDS)).as("the runtime DTO, read while a message is settled").isEqualTo(1);
		} finally {
			settle.countDown();
			go.countDown();
		}
	}

	/** Handed back to the queue for another receiver and delivered here as well: processed twice. */
	@Test
	void whatAnEndedQueueSubscriptionHandsBackIsNotDeliveredToo() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.startStandalone();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		MessageContext ctx = instance.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.buildContext();
		List<Message> received = new CopyOnWriteArrayList<>();
		CountDownLatch go = new CountDownLatch(1);
		instance.subscribe(ctx).forEach(m -> {
			received.add(m);
			try {
				go.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		SubscriptionHandle handle = subscriptions.get(0);
		AtomicInteger handedBack = new AtomicInteger();
		for (int i = 0; i < 4; i++) {
			handle.deliver(new SimpleMessageContextBuilder().channel("q").buildSimple(), new byte[] { (byte) i }, new Acknowledger() {
				@Override
				public void acknowledge() {
					// the one the application has
				}

				@Override
				public void reject(boolean requeue) {
					if (requeue) {
						handedBack.incrementAndGet();
					}
				}
			});
		}
		while (received.isEmpty() && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		assertThat(received).hasSize(1);

		instance.closeSubscription(handle, null);
		go.countDown();
		Thread.sleep(300);

		assertThat(handedBack).as("handed back to the queue").hasValueGreaterThanOrEqualTo(3);
		assertThat(received).as("delivered here").hasSize(1);
	}

}
