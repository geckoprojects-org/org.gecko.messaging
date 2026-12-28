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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.promise.Promise;

/** Subscribing and closing while the instance connects, restores its subscriptions or stops. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SubscribeRaceTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	/** As one made while not connected: it is made on the next connect. */
	@Test
	void aSubscribeAtTheMomentTheConnectionBreaksStays() throws Exception {
		start();
		instance.onSubscribe = () -> {
			instance.onSubscribe = null;
			// the link goes down under the subscribe, and the protocol does not report it
			instance.up = false;
			throw new IllegalStateException("broken pipe");
		};
		List<Message> received = new CopyOnWriteArrayList<>();
		instance.subscribe("late").forEach(received::add).onFailure(f -> received.add(null));
		await(() -> instance.getConnectionState() != ConnectionState.CONNECTED);
		assertThat(received).as("the stream did not fail").isEmpty();
		instance.up = true;
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED && instance.onBroker.size() == 1);
		assertThat(instance.onBroker.iterator().next().context().getChannel()).isEqualTo("late");
	}

	/** Refused on a standing connection: the broker would refuse it again. */
	@Test
	void aSubscribeRefusedOnAStandingConnectionFails() throws Exception {
		start();
		instance.onSubscribe = () -> {
			throw new IllegalStateException("not allowed");
		};
		assertThatThrownBy(() -> instance.subscribe("refused").forEach(m -> { })).hasStackTraceContaining("not allowed");
		assertThat(instance.getConnectionState()).isEqualTo(ConnectionState.CONNECTED);
	}

	/** The state was CONNECTED before the subscriptions were in place, and went back without an event. */
	@Test
	void aConnectionLostWhileRestoringWasNeverAnnounced() throws Exception {
		start();
		instance.subscribe("a").forEach(m -> { });
		await(() -> instance.onBroker.size() == 1);
		List<String> told = new CopyOnWriteArrayList<>();
		List<ConnectionState> seen = new CopyOnWriteArrayList<>();
		instance.onSubscribe = () -> {
			instance.onSubscribe = null;
			// in the restore of the reconnect
			ConnectionState state = instance.getConnectionState();
			instance.addConnectionListener(e -> told.add(e.previousState() + ">" + e.state()));
			instance.up = false;
			seen.add(state);
			throw new IllegalStateException("broken pipe");
		};
		instance.lose();
		instance.up = true;
		await(() -> !seen.isEmpty());
		Thread.sleep(100); // the restore has failed and the state is back
		instance.up = true;
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED && told.size() >= 2);

		assertThat(seen).containsExactly(ConnectionState.DISCONNECTED);
		assertThat(told).containsExactly("null>DISCONNECTED", "DISCONNECTED>CONNECTED");
	}

	private void start() throws Exception {
		Map<String, Object> props = new HashMap<>();
		props.put("reconnectDelay", 1L);
		props.put("reconnectMaxDelay", 2L);
		// every connection counts as one that held: the instance never gives up
		props.put("reconnectStableAfter", 0L);
		instance = new ByHandInstance(props, subscriptions, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
	}

	/**
	 * A subscription added just as the instance connected was made twice on that connection, by
	 * the subscriber and by the restore; one closed just then stayed on the broker.
	 */
	@Test
	void subscribingAndClosingAtAReconnectLeavesEachSubscriptionOnceOrNotAtAll() throws Exception {
		start();
		AtomicBoolean done = new AtomicBoolean();
		Set<SubscriptionHandle> open = ConcurrentHashMap.newKeySet();
		List<CompletableFuture<Void>> workers = new ArrayList<>();
		for (int w = 0; w < 4; w++) {
			workers.add(CompletableFuture.runAsync(() -> {
				List<SubscriptionHandle> mine = new ArrayList<>();
				while (!done.get()) {
					try {
						mine.add(instance.addSubscription(new SimpleMessageContextBuilder().channel("c").buildSimple(), sink(), false));
					} catch (Exception e) {
						throw new IllegalStateException(e);
					}
					if (mine.size() > 3) {
						instance.closeSubscription(mine.remove(0), null);
					}
				}
				open.addAll(mine);
			}));
		}
		for (int i = 0; i < 300; i++) {
			instance.lose();
			instance.up = true;
			await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		}
		done.set(true);
		CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);
		// a last connection that nothing races with
		instance.lose();
		instance.up = true;
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);

		assertThat(instance.made).as("subscriptions made more than once on one connection").allSatisfy((k, n) -> assertThat(n).isEqualTo(1));
		assertThat(instance.onBroker).as("on the broker: the open subscriptions and no closed one").containsExactlyInAnyOrderElementsOf(open);
	}

	/** A subscription added while stop() ended the others was never ended. */
	@Test
	void aSubscriptionMadeWhileTheInstanceStopsEndsOrIsRefused() throws Exception {
		for (int round = 0; round < 30; round++) {
			start();
			List<Promise<Void>> streams = new CopyOnWriteArrayList<>();
			AtomicBoolean done = new AtomicBoolean();
			List<CompletableFuture<Void>> workers = new ArrayList<>();
			for (int w = 0; w < 4; w++) {
				workers.add(CompletableFuture.runAsync(() -> {
					while (!done.get()) {
						try {
							streams.add(instance.subscribe("c").forEach(m -> {
							}));
						} catch (RuntimeException e) {
							return; // refused: stopped
						}
					}
				}));
			}
			Thread.sleep(5);
			instance.stop();
			done.set(true);
			CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);
			await(() -> streams.stream().allMatch(Promise::isDone));
		}
	}

	private static SubscriptionHandle.Sink sink() {
		return new SubscriptionHandle.Sink() {
			@Override
			public long accept(Message message) {
				return 0;
			}

			@Override
			public void closed(Throwable failure) {
				// nothing to end
			}
		};
	}

	private void await(BooleanSupplier condition) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Condition not met in time" + (instance == null ? "" : ": " + instance.getConnectionState()
						+ ", up " + instance.up + ", link " + instance.isLinkUp()));
			}
			Thread.sleep(1);
		}
	}

}
