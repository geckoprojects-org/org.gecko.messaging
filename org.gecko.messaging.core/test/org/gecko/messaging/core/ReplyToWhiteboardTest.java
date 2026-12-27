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
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.util.promise.Deferred;
import org.osgi.util.pushstream.PushStreamProvider;

/**
 * Responses while a stream fills the send window (#53): the protocol refuses a message beyond it,
 * and the requester would learn of the lost response by its timeout only.
 */
class ReplyToWhiteboardTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<SimpleMessageContext> published = new CopyOnWriteArrayList<>();
	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private final AtomicInteger handled = new AtomicInteger();
	private ByHandInstance instance;
	private ReplyToWhiteboard whiteboard;

	@AfterEach
	void stop() {
		whiteboard.close();
		instance.stop();
	}

	@Test
	void aResponseWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			return response.buildMessage();
		});
		request("r1");
		awaitHandled(1);
		assertThat(published).as("the window is full: the response waits").hasSize(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getCorrelationId()).isEqualTo("r1");
	}

	@Test
	void theFailureOfAHandlerWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			throw new IllegalStateException("asked to fail");
		});
		request("r1");
		awaitHandled(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getHeaders()).containsKey(HEADER_REPLY_ERROR);
	}

	@Test
	void theEndOfAResponseStreamWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToManySubscriptionHandler) (request, responses) -> {
			handled.incrementAndGet();
			return new PushStreamProvider().streamOf(Stream.empty());
		});
		request("r1");
		awaitHandled(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getHeaders()).containsKey(HEADER_REPLY_COMPLETE);
	}

	@Test
	void theWaitingResponsesAreBounded() throws Exception {
		start(Map.of("publishAwaitMessages", 2), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			return response.buildMessage();
		});
		for (int i = 0; i < 5; i++) {
			request("r" + i);
		}
		awaitHandled(5);
		instance.window = Integer.MAX_VALUE;
		confirm();
		await(() -> published.size() == 3);
		Thread.sleep(100);
		assertThat(published).as("the stream's message and two responses").hasSize(3);
	}

	/** The check of maxSessions and the opening were two steps: requests handled at once opened more. */
	@Test
	void requestsArrivingTogetherOpenNoMoreSessionsThanAllowed() throws Exception {
		instance = new ByHandInstance(Map.of("maxSessions", 4), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		whiteboard = new ReplyToWhiteboard(instance, context((ReplyToSessionHandler) (request, messages, builders) -> messages));
		whiteboard.open();
		SubscriptionHandle requests = subscriptions.get(0);

		List<CompletableFuture<Void>> senders = new ArrayList<>();
		for (int i = 0; i < 64; i++) {
			String id = "s" + i;
			senders.add(CompletableFuture.runAsync(() -> {
				SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
				b.correlationId(id).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x").header(HEADER_SESSION, "open");
				requests.deliver(b.buildSimple(), new byte[0], null);
			}));
		}
		CompletableFuture.allOf(senders.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
		await(() -> published.size() == 64);

		assertThat(published).filteredOn(c -> "accept".equals(c.getHeaders().get(HEADER_SESSION))).as("sessions accepted").hasSize(4);
	}

	/** Starts an instance with the handler and a window of one, taken by the message of a stream. */
	private void start(Map<String, Object> config, Object handler) throws Exception {
		instance = new ByHandInstance(config, subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		whiteboard = new ReplyToWhiteboard(instance, context(handler));
		whiteboard.open();
		assertThat(subscriptions).hasSize(1);
		instance.window = 1;
		CompletableFuture.runAsync(() -> instance.publish(
				new PushStreamProvider().streamOf(Stream.of(instance.newBuilder().channel("stream").buildMessage())), null));
		await(() -> unconfirmed.size() == 1);
	}

	private void request(String id) {
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
		b.correlationId(id).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x");
		subscriptions.get(0).deliver(b.buildSimple(), new byte[0], null);
	}

	private void confirm() {
		unconfirmed.remove(0).resolve(null);
	}

	private void awaitHandled(int count) throws InterruptedException {
		await(() -> handled.get() == count);
		Thread.sleep(100); // what the handler gave is published after it returned
	}

	/** A bundle context with the handler as its only service. */
	private static BundleContext context(Object handler) {
		Map<String, Object> properties = Map.of(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, "requests", MESSAGING_TARGET_PROPERTY,
				"(" + MESSAGING_NAME_PROPERTY + "=byhand)");
		ClassLoader loader = ReplyToWhiteboardTest.class.getClassLoader();
		Object reference = Proxy.newProxyInstance(loader, new Class<?>[] { ServiceReference.class }, (p, m, args) -> switch (m.getName()) {
			case "getProperty" -> properties.get(args[0]);
			case "getPropertyKeys" -> properties.keySet().toArray(String[]::new);
			case "hashCode" -> System.identityHashCode(p);
			case "equals" -> p == args[0];
			case "toString" -> "handler";
			default -> null;
		});
		return (BundleContext) Proxy.newProxyInstance(loader, new Class<?>[] { BundleContext.class }, (p, m, args) -> switch (m.getName()) {
			case "getServiceReferences" -> new ServiceReference<?>[] { (ServiceReference<?>) reference };
			case "getService" -> handler;
			case "ungetService" -> true;
			default -> null;
		});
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
