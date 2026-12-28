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
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;

import org.gecko.messaging.api.MessagingException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.memory.InMemoryInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStreamProvider;

/**
 * The send window of an instance: every message handed to the protocol counts in it, so that the
 * protocol never refuses a message for being one too many, whoever published it.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SendWindowTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<SimpleMessageContext> published = new CopyOnWriteArrayList<>();
	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private AbstractMessagingInstance instance;

	@AfterEach
	void stop() {
		if (instance != null) {
			instance.stop();
		}
	}

	/** Four requesters and the streams of their responses on one MQTT instance did this. */
	@Test
	void singlePublishesAndAStreamShareTheWindowOfTheProtocol() throws Exception {
		ByHandInstance byHand = start(Map.of(), 2);
		Promise<Void> single = byHand.publish(message("single"), null);
		await(() -> unconfirmed.size() == 1);
		CompletableFuture<Promise<Long>> stream = CompletableFuture.supplyAsync(() -> byHand.publish(
				new PushStreamProvider().streamOf(IntStream.range(0, 5).mapToObj(i -> message("stream"))), null));
		await(() -> unconfirmed.size() == 2);
		Thread.sleep(300); // the stream would hand over a third message now

		assertThat(published).as("the protocol has as many as its window takes").hasSize(2);
		while (published.size() < 6 || !unconfirmed.isEmpty()) {
			confirmOne();
		}
		assertThat(stream.get(5, TimeUnit.SECONDS).getValue()).as("the messages of the stream handed over").isEqualTo(5);
		assertThat(single.getFailure()).isNull();
	}

	/** It waited for room that only its own thread gives back, and with it every callback of the instance. */
	@Test
	void aStreamPublishInAPromiseCallbackThatWouldWaitIsRefused() throws Exception {
		ByHandInstance byHand = start(Map.of(), 2);
		CompletableFuture<Promise<Long>> stream = new CompletableFuture<>();
		byHand.publish(message("first"), null).onResolve(() -> stream.complete(byHand.publish(
				new PushStreamProvider().streamOf(IntStream.range(0, 5).mapToObj(i -> message("stream"))), null)));
		await(() -> unconfirmed.size() == 1);
		confirmOne();

		Promise<Long> sent = stream.get(5, TimeUnit.SECONDS);
		assertThat(sent.getFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("promise callback");
		// the callbacks of the instance go on
		while (!unconfirmed.isEmpty()) {
			confirmOne();
		}
		Promise<Void> next = byHand.publish(message("next"), null);
		await(() -> unconfirmed.size() == 1);
		confirmOne();
		CompletableFuture<Void> told = new CompletableFuture<>();
		next.onResolve(() -> told.complete(null));
		told.get(5, TimeUnit.SECONDS);
	}

	@Test
	void singlePublishesBeyondTheWindowWaitAndKeepTheirOrder() throws Exception {
		ByHandInstance byHand = start(Map.of(), 1);
		List<Promise<Void>> promises = new ArrayList<>();
		for (String channel : List.of("a", "b", "c", "d")) {
			promises.add(byHand.publish(message(channel), null));
		}
		assertThat(published).as("one is with the protocol, three wait").hasSize(1);
		assertThat(promises).noneMatch(Promise::isDone);
		for (int confirmed = 1; confirmed <= 4; confirmed++) {
			int expected = Math.min(4, confirmed + 1);
			confirmOne();
			await(() -> published.size() == expected);
		}
		assertThat(published).extracting(SimpleMessageContext::getChannel).containsExactly("a", "b", "c", "d");
		for (Promise<Void> p : promises) {
			assertThat(p.getFailure()).isNull();
		}
	}

	@Test
	void aSinglePublishFailsAtOnceWhenTooManyWait() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitMessages", 2), 1);
		byHand.publish(message("out"), null);
		Promise<Void> first = byHand.publish(message("waits"), null);
		Promise<Void> second = byHand.publish(message("waits"), null);
		Promise<Void> third = byHand.publish(message("refused"), null);

		assertThat(third.getFailure()).as("beyond publishAwaitMessages").hasMessageContaining("send window").hasMessageContaining("is full");
		assertThat(first.isDone() || second.isDone()).isFalse();
		assertThat(published).hasSize(1);
	}

	@Test
	void aProtocolWithoutAWindowTakesSinglePublishesAsBefore() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitMessages", 2), Integer.MAX_VALUE);
		for (int i = 0; i < 500; i++) {
			assertThat(byHand.publish(message("m"), null).getFailure()).isNull();
		}
		assertThat(published).hasSize(500);
	}

	@Test
	void whatWaitsForRoomFailsWhenTheInstanceStops() throws Exception {
		ByHandInstance byHand = start(Map.of(), 1);
		byHand.publish(message("out"), null);
		Promise<Void> waits = byHand.publish(message("waits"), null);
		Promise<Void> control = byHand.publishControl(message("control"), null);

		byHand.stop();

		assertThat(waits.getFailure()).hasMessageContaining("is stopped");
		assertThat(control.getFailure()).hasMessageContaining("is stopped");
	}

	/** With a full window at a connection loss the control messages went out as c3, c2, c1. */
	@Test
	void controlMessagesKeepTheirOrderAcrossAConnectionLoss() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitConnection", 5000L, "publishWindow", 2), 2);
		byHand.publish(message("s1"), null);
		byHand.publish(message("s2"), null);
		await(() -> unconfirmed.size() == 2);
		for (String channel : List.of("c1", "c2", "c3")) {
			byHand.publishControl(message(channel), null);
		}
		assertThat(published).as("the window is full: the control messages wait").hasSize(2);

		byHand.lose();
		// the publishes the protocol held fail with the connection
		while (!unconfirmed.isEmpty()) {
			unconfirmed.remove(0).fail(new IllegalStateException("connection lost"));
		}
		byHand.up = true;
		await(() -> published.size() >= 5 || !unconfirmed.isEmpty());
		while (published.size() < 5) {
			confirmOne();
		}

		assertThat(published.subList(2, 5)).extracting(SimpleMessageContext::getChannel).containsExactly("c1", "c2", "c3");
	}

	/** Each message held room while it waited for the connection and needed room again to go out. */
	@Test
	void aStreamAcrossAReconnectDoesNotJamTheWindow() throws Exception {
		Map<String, Object> props = properties(Map.of("publishAwaitConnection", 3000L, "publishWindow", 5, "publishAwaitMessages", 5));
		props.put(MESSAGING_NAME_PROPERTY, "jam");
		props.put("uri", "memory://jam" + UUID.randomUUID());
		InMemoryInstance memory = new InMemoryInstance(new MessagingConfiguration(props));
		instance = memory;
		memory.startStandalone();
		await(() -> memory.getConnectionState() == ConnectionState.CONNECTED);
		AtomicLong received = new AtomicLong();
		memory.subscribe("c").forEach(m -> received.incrementAndGet());
		memory.broker().setAvailable(false);
		await(() -> memory.getConnectionState() != ConnectionState.CONNECTED);

		CompletableFuture<Promise<Long>> stream = CompletableFuture.supplyAsync(() -> memory.publish(
				new PushStreamProvider().streamOf(IntStream.range(0, 20).mapToObj(i -> memory.newBuilder().channel("c").buildMessage())), null));
		Thread.sleep(300); // the stream waits for the connection
		long start = System.nanoTime();
		memory.broker().setAvailable(true);

		assertThat(stream.get(10, TimeUnit.SECONDS).getValue()).as("handed over").isEqualTo(20);
		await(() -> received.get() == 20);
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("ms, well below publishAwaitConnection").isLessThan(2000);
	}

	@Test
	void aStreamFailsItsMessageWhenTheInstanceDoesNotConnectInTime() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitConnection", 300L), 5);
		byHand.lose();
		await(() -> byHand.getConnectionState() != ConnectionState.CONNECTED);

		Promise<Long> stream = CompletableFuture.supplyAsync(() -> byHand.publish(
				new PushStreamProvider().streamOf(IntStream.range(0, 3).mapToObj(i -> message("stream"))), null)).get(5, TimeUnit.SECONDS);

		assertThat(stream.getFailure()).hasMessageContaining("did not connect within");
		assertThat(published).isEmpty();
	}

	/** A request went out after its requester had given up on it, and was carried out all the same. */
	@Test
	void aMessageNobodyWantsAnyMoreDoesNotGoOutWhenItsTurnComes() throws Exception {
		ByHandInstance byHand = start(Map.of(), 1);
		AtomicBoolean wanted = new AtomicBoolean(true);
		byHand.publish(message("out"), null);
		Promise<Void> request = byHand.publishWhile(message("request"), null, wanted::get);
		Promise<Void> behind = byHand.publish(message("behind"), null);

		wanted.set(false);
		confirmOne();

		await(() -> published.size() == 2);
		assertThat(request.getFailure()).hasMessageContaining("withdrawn");
		assertThat(published).extracting(SimpleMessageContext::getChannel).containsExactly("out", "behind");
		confirmOne();
		assertThat(behind.getFailure()).isNull();
	}

	/**
	 * The event of a connection was told after the publishes that waited for it went out: lost
	 * meanwhile, the listeners heard DISCONNECTED and then CONNECTED, and took the instance for
	 * connected until the next reconnect.
	 */
	@Test
	void theLastConnectionEventToldIsTheStateOfTheInstance() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitConnection", 5000L, "reconnectStableAfter", 0L), Integer.MAX_VALUE);
		List<ConnectionState> heard = new CopyOnWriteArrayList<>();
		byHand.addConnectionListener(e -> heard.add(e.state()));
		byHand.lose();
		await(() -> byHand.getConnectionState() != ConnectionState.CONNECTED);
		byHand.publish(message("waiting"), null);
		AtomicBoolean lost = new AtomicBoolean();
		byHand.onPublish = () -> {
			// the connection breaks while what waited for it goes out
			if (lost.compareAndSet(false, true)) {
				byHand.lose();
			}
		};

		byHand.up = true;
		await(lost::get);
		Thread.sleep(300);

		assertThat(byHand.getConnectionState()).isNotEqualTo(ConnectionState.CONNECTED);
		assertThat(heard.get(heard.size() - 1)).as("heard: %s", heard).isNotEqualTo(ConnectionState.CONNECTED);
	}

	/**
	 * A protocol reports a loss once. One reported between the handshake and the state CONNECTED
	 * was ignored: an instance without subscriptions stayed CONNECTED on a dead link for good.
	 */
	@Test
	void aConnectionLostRightAfterTheHandshakeIsMadeAgain() throws Exception {
		ByHandInstance byHand = start(Map.of("reconnectStableAfter", 0L), Integer.MAX_VALUE);
		byHand.lose();
		await(() -> byHand.getConnectionState() != ConnectionState.CONNECTED);
		AtomicBoolean lost = new AtomicBoolean();
		byHand.onConnect = () -> {
			if (lost.compareAndSet(false, true)) {
				byHand.lose();
			}
		};

		byHand.up = true;
		await(lost::get);
		await(() -> byHand.getConnectionState() != ConnectionState.CONNECTED);
		byHand.up = true;

		await(() -> byHand.connects >= 3);
		await(() -> byHand.getConnectionState() == ConnectionState.CONNECTED);
	}

	/**
	 * The limit of the protocol was checked on the payload, before the structured envelope was
	 * built around it: the promise resolved for a message the receiver dropped as too large.
	 */
	@Test
	void aCloudEventLargerThanTheProtocolTakesFailsItsPublish() throws Exception {
		ByHandInstance byHand = start(Map.of("cloudEvents", "structured"), Integer.MAX_VALUE);
		byHand.maxSize = 1000;

		Promise<Void> fits = byHand.publish(byHand.newBuilder().channel("c").contentType("application/octet-stream")
				.content(ByteBuffer.wrap(new byte[300])).buildMessage(), null);
		Promise<Void> tooLarge = byHand.publish(byHand.newBuilder().channel("c").contentType("application/octet-stream")
				.content(ByteBuffer.wrap(new byte[900])).buildMessage(), null);

		assertThat(fits.getFailure()).isNull();
		assertThat(tooLarge.getFailure()).as("900 bytes are 1200 as base64").isInstanceOf(MessagingException.class)
				.hasMessageContaining("on the wire");
		assertThat(published).hasSize(1);
	}

	@Test
	void aMessageNobodyWantsAnyMoreDoesNotGoOutAfterTheReconnect() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitConnection", 5000L), Integer.MAX_VALUE);
		AtomicBoolean wanted = new AtomicBoolean(true);
		byHand.lose();
		await(() -> byHand.getConnectionState() != ConnectionState.CONNECTED);
		Promise<Void> request = byHand.publishWhile(message("request"), null, wanted::get);
		Promise<Void> behind = byHand.publish(message("behind"), null);

		wanted.set(false);
		byHand.up = true;

		await(() -> published.size() == 1);
		assertThat(request.getFailure()).hasMessageContaining("withdrawn");
		assertThat(behind.getFailure()).isNull();
		assertThat(published).extracting(SimpleMessageContext::getChannel).containsExactly("behind");
	}

	@Test
	void whatNobodyWantsMakesRoomForWhatWaitsNext() throws Exception {
		ByHandInstance byHand = start(Map.of("publishAwaitMessages", 1), 1);
		AtomicBoolean wanted = new AtomicBoolean(true);
		byHand.publish(message("out"), null);
		Promise<Void> request = byHand.publishWhile(message("request"), null, wanted::get);
		assertThat(byHand.publish(message("refused"), null).getFailure()).hasMessageContaining("is full");

		wanted.set(false);
		Promise<Void> next = byHand.publish(message("next"), null);

		assertThat(request.getFailure()).hasMessageContaining("withdrawn");
		assertThat(next.isDone()).as("waits in the place of the withdrawn message").isFalse();
	}

	private ByHandInstance start(Map<String, Object> config, int window) throws Exception {
		ByHandInstance byHand = new ByHandInstance(properties(config), subscriptions, published, unconfirmed);
		instance = byHand;
		byHand.startStandalone();
		await(() -> byHand.getConnectionState() == ConnectionState.CONNECTED);
		byHand.window = window;
		return byHand;
	}

	private static Map<String, Object> properties(Map<String, Object> config) {
		Map<String, Object> props = new HashMap<>(config);
		props.put("reconnectDelay", 20L);
		props.put("reconnectMaxDelay", 50L);
		return props;
	}

	private Message message(String channel) {
		return instance.newBuilder().channel(channel).buildMessage();
	}

	private void confirmOne() throws InterruptedException {
		await(() -> !unconfirmed.isEmpty());
		unconfirmed.remove(0).resolve(null);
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
