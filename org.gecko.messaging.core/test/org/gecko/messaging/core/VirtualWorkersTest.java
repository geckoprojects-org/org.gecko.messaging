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

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.promise.Deferred;

/** Delivery on virtual threads ({@code workerThreads=virtual}) while subscribers do not keep up. */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class VirtualWorkersTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	/** More relays waiting for the send window than the machine has cores. */
	@Test
	void relaysWaitingForTheWindowBeyondTheCoresLeaveTheOthersTheirDelivery() throws Exception {
		relaysWaitingForTheWindowLeaveTheOthersTheirDelivery(Runtime.getRuntime().availableProcessors() + 8);
	}

	/** More than the carriers the scheduler adds for threads that wait on a monitor (256). */
	@Test
	void relaysWaitingForTheWindowBeyondTheCarriersLeaveTheOthersTheirDelivery() throws Exception {
		relaysWaitingForTheWindowLeaveTheOthersTheirDelivery(300);
	}

	private void relaysWaitingForTheWindowLeaveTheOthersTheirDelivery(int relays) throws Exception {
		// one publish may be unconfirmed, and the test confirms none: every relay but one waits
		instance = new ByHandInstance(Map.of("workerThreads", "virtual"), subscriptions, new CopyOnWriteArrayList<>(), unconfirmed);
		instance.window = 1;
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED, "connected");
		for (int i = 0; i < relays; i++) {
			instance.publish(instance.subscribe("in/" + i), instance.newBuilder().channel("out").buildContext());
		}
		List<String> received = new CopyOnWriteArrayList<>();
		instance.subscribe("free").forEach(m -> received.add(new String(SimpleMessage.bytes(m), UTF_8)));
		await(() -> subscriptions.size() == relays + 1, "subscribed");
		for (int i = 0; i < relays; i++) {
			deliver(i, "m");
		}
		await(() -> unconfirmed.size() == 1, "one relay holds the window");
		Thread.sleep(1000);
		long start = System.nanoTime();
		for (int n = 0; n < 20; n++) {
			deliver(relays, "f" + n);
		}
		await(() -> received.size() == 20, "the free subscriber received " + received.size() + " of 20 with " + relays + " relays waiting");
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("millis for 20 messages").isLessThan(2000);
	}

	private void deliver(int subscription, String text) {
		SubscriptionHandle h = subscriptions.get(subscription);
		h.deliver(new SimpleMessageContextBuilder().channel(h.channel()).buildSimple(), text.getBytes(UTF_8), null);
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long end = System.currentTimeMillis() + 10_000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Not in time: " + what);
			}
			Thread.sleep(5);
		}
	}

}
