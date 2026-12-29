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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Promise;

/** The exchanges of an instance and the subscriptions their responses come over. */
class ReplyToSupportTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<SimpleMessageContext> published = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	@Test
	void theEndOfTheSharedReplySubscriptionLeavesExchangesWithTheirOwnAlone() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, published, new CopyOnWriteArrayList<>());
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		Promise<Message> shared = instance.replyToPublisher()
				.publishWithReply(instance.newBuilder().channel("service").content(ByteBuffer.wrap("a".getBytes(UTF_8))).buildMessage());
		await(() -> published.size() == 1 && subscriptions.size() == 1);
		Promise<Message> own = instance.replyToPublisher().publishWithReply(
				instance.newBuilder().channel("service").replyTo("mine").content(ByteBuffer.wrap("b".getBytes(UTF_8))).buildMessage());
		await(() -> published.size() == 2 && subscriptions.size() == 2);
		assertThat(subscriptions.get(1).channel()).isEqualTo("mine");

		// the shared subscription ends with a failure, as when it is refused on a restore
		instance.closeSubscription(subscriptions.get(0), new MessagingException("refused"));
		assertThat(shared.getFailure()).hasMessageContaining("refused");
		assertThat(own.isDone()).as("the exchange with its own reply channel still waits").isFalse();

		SubscriptionHandle h = subscriptions.get(1);
		h.deliver(new SimpleMessageContextBuilder().channel("mine").correlationId(published.get(1).getCorrelationId()).buildSimple(),
				"pong".getBytes(UTF_8), null);
		assertThat(new String(SimpleMessage.bytes(own.getValue()), UTF_8)).isEqualTo("pong");
	}

	/** A session the broker keeps would collect one generated reply channel with each restart. */
	@Test
	void stopTakesTheReplySubscriptionOffTheBroker() throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, published, new CopyOnWriteArrayList<>());
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		instance.subscribe("app").forEach(m -> { });
		Promise<Message> pending = instance.replyToPublisher()
				.publishWithReply(instance.newBuilder().channel("service").content(ByteBuffer.wrap("a".getBytes(UTF_8))).buildMessage());
		await(() -> instance.onBroker.size() == 2);

		instance.stop();

		assertThat(pending.getFailure()).isInstanceOf(MessagingException.class);
		// the subscription of the application is what a kept session is for
		assertThat(instance.onBroker).extracting(SubscriptionHandle::channel).containsExactly("app");
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Condition not met in time");
			}
			Thread.sleep(5);
		}
	}

}
