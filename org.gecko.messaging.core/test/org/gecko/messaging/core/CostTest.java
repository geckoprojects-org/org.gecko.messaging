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

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.memory.InMemoryBroker;
import org.gecko.messaging.core.memory.InMemoryInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.management.ThreadMXBean;

/**
 * What a message costs (#54, stage 1): counted, not timed, so the numbers are the same on every
 * machine and the test runs in every build. The instance is the in-memory one, so the cost is
 * that of the core and of the in-memory broker, without a network.
 * <p>
 * The bounds are the state of 2026-12-29 with some room, not a goal: they keep the cost from
 * growing unnoticed. Whoever lowers a cost lowers its bound. Every measured value is printed as
 * a line starting with {@code COST}.
 */
class CostTest {

	private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();
	private static final int SMALL = 64;
	private static final int LARGE = 64 * 1024;
	private static final int MESSAGES = 1000;
	private static final int RESPONSES = 10;

	private String broker;
	private InMemoryInstance instance;
	private InMemoryInstance spy;
	private final AtomicLong received = new AtomicLong();
	private final AtomicLong onTheWire = new AtomicLong();

	@BeforeEach
	void setUp() throws Exception {
		broker = "cost-" + UUID.randomUUID();
		instance = start("cost");
		instance.subscribe("plain").forEach(m -> received.incrementAndGet());
		// answers with the payload of the request
		instance.subscribe("one").forEach(request -> instance.publish(response(request).content(request.payload()).buildMessage(), null));
		// answers with RESPONSES messages and the end of the stream
		instance.subscribe("many").forEach(request -> {
			for (int n = 0; n < RESPONSES; n++) {
				instance.publish(response(request).content(request.payload()).buildMessage(), null);
			}
			instance.publish(response(request).header(HEADER_REPLY_COMPLETE, true).buildMessage(), null);
		});
		await(() -> instance.getRuntimeDTO().subscriptions.length == 3);
	}

	@AfterEach
	void tearDown() {
		instance.stop();
		if (spy != null) {
			spy.stop();
		}
		InMemoryBroker.remove(broker);
	}

	private InMemoryInstance start(String name) throws Exception {
		Map<String, Object> props = new HashMap<>();
		props.put(MESSAGING_NAME_PROPERTY, name);
		props.put("uri", "memory://" + broker);
		InMemoryInstance i = new InMemoryInstance(new MessagingConfiguration(props));
		i.startStandalone();
		await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
		return i;
	}

	private SimpleMessageContextBuilder response(Message request) {
		MessageContext rc = request.getContext();
		return (SimpleMessageContextBuilder) instance.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId());
	}

	@Test
	void allocationAndCopiesOfAPublishedAndReceivedMessage() throws Exception {
		long small = perOperation(SMALL, this::publishAndReceive);
		long large = perOperation(LARGE, this::publishAndReceive);
		double copies = (large - small) / (double) (LARGE - SMALL);
		print("publish and receive: %d B per message without payload, %.2f copies of the payload", small, copies);
		// building the message, the in-memory broker, the buffer of the subscription
		assertThat(copies).as("copies of the payload from publish to the subscriber").isLessThan(2.1);
		assertThat(small).as("bytes allocated for a message of %d B", SMALL).isLessThan(5_000);
	}

	@Test
	void allocationAndCopiesOfARequestWithOneResponse() throws Exception {
		long small = perOperation(SMALL, this::request);
		long large = perOperation(LARGE, this::request);
		double copies = (large - small) / (double) (LARGE - SMALL);
		print("request and response: %d B per request without payload, %.2f copies of the payload", small, copies);
		// a request and a response of the same size: two messages
		assertThat(copies).as("copies of the payload for a request and its response").isLessThan(4.2);
		assertThat(small).as("bytes allocated for a request of %d B and its response", SMALL).isLessThan(12_000);
	}

	@Test
	void allocationOfAResponseOfAStream() throws Exception {
		long stream = perOperation(SMALL, this::requestMany);
		long request = perOperation(SMALL, this::request);
		print("reply-many: %d B per stream of %d responses, %d B per response", stream, RESPONSES, stream / RESPONSES);
		assertThat(stream).as("a stream of %d responses against %d requests with one each", RESPONSES, RESPONSES)
				.isLessThan(request * RESPONSES);
	}

	@Test
	void messagesOnTheWire() throws Exception {
		spy = start("spy");
		spy.subscribe("#").forEach(m -> onTheWire.incrementAndGet());
		await(() -> spy.getRuntimeDTO().subscriptions.length == 1);
		ByteBuffer payload = ByteBuffer.allocate(SMALL);
		long plain = wire(() -> publishAndReceive(payload));
		long one = wire(() -> request(payload));
		long many = wire(() -> requestMany(payload));
		print("on the wire: %d per publish, %d per request, %d per stream of %d responses", plain, one, many, RESPONSES);
		assertThat(plain).isEqualTo(1);
		assertThat(one).as("request and response").isEqualTo(2);
		assertThat(many).as("request, responses and the end of the stream").isEqualTo(RESPONSES + 2);
	}

	@Test
	void tasksHandedToTheThreadsOfTheInstance() throws Exception {
		ByteBuffer payload = ByteBuffer.allocate(SMALL);
		double plain = tasks(() -> publishAndReceive(payload));
		double one = tasks(() -> request(payload));
		// the delivery to the subscriber; the response reaches the requester on the thread of the protocol
		print("tasks of workers and scheduler: %.2f per message, %.2f per request", plain, one);
		assertThat(plain).as("tasks per published and received message").isLessThan(1.1);
		assertThat(one).as("tasks per request with its response").isLessThan(1.1);
	}

	@Test
	void threadsOfAnInstance() throws Exception {
		ByteBuffer payload = ByteBuffer.allocate(SMALL);
		for (int n = 0; n < MESSAGES; n++) {
			publishAndReceive(payload);
			request(payload);
		}
		List<String> running = threads("msg-cost-");
		print("threads under load: %s", running);
		// 1 scheduler, workerThreads (4), 1 for callbacks
		assertThat(running).hasSizeLessThanOrEqualTo(6);
		instance.stop();
		InMemoryBroker.remove(broker);
		await(() -> threads("msg-cost-").isEmpty() && threads("memory-broker-" + broker).isEmpty());
	}

	private void publishAndReceive(ByteBuffer payload) throws Exception {
		long target = received.get() + 1;
		instance.publish(instance.newBuilder().channel("plain").content(payload.duplicate()).buildMessage(), null).getValue();
		while (received.get() < target) {
			Thread.onSpinWait();
		}
	}

	private void request(ByteBuffer payload) throws Exception {
		instance.replyToPublisher().publishWithReply(instance.newBuilder().channel("one").content(payload.duplicate()).buildMessage())
				.getValue();
	}

	private void requestMany(ByteBuffer payload) throws Exception {
		instance.replyToPublisher().publishWithReplyMany(instance.newBuilder().channel("many").content(payload.duplicate()).buildMessage())
				.count().getValue();
	}

	private interface Operation {
		void run(ByteBuffer payload) throws Exception;
	}

	private interface Action {
		void run() throws Exception;
	}

	/**
	 * @return the bytes all threads allocate for one operation: the least of five rounds after a
	 *         warm-up, as other threads of the JVM allocate too
	 */
	private static long perOperation(int size, Operation operation) throws Exception {
		// direct: the payload itself is no allocation on the heap
		ByteBuffer payload = ByteBuffer.allocateDirect(size);
		long least = Long.MAX_VALUE;
		for (int round = 0; round < 7; round++) {
			Map<Long, Long> before = allocated();
			for (int n = 0; n < MESSAGES; n++) {
				operation.run(payload);
			}
			// what the threads of the instance still do for the last operation
			Thread.sleep(20);
			long bytes = allocatedSince(before) / MESSAGES;
			if (round >= 2) {
				least = Math.min(least, bytes);
			}
		}
		return least;
	}

	/** @return by thread, the bytes it allocated so far */
	private static Map<Long, Long> allocated() {
		long[] ids = THREADS.getAllThreadIds();
		long[] bytes = THREADS.getThreadAllocatedBytes(ids);
		Map<Long, Long> byThread = new HashMap<>();
		for (int i = 0; i < ids.length; i++) {
			byThread.put(ids[i], Math.max(0, bytes[i]));
		}
		return byThread;
	}

	/**
	 * Thread by thread: in a sum over all of them, one of an earlier test that ends meanwhile takes
	 * with it what it ever allocated, and the difference became negative.
	 */
	private static long allocatedSince(Map<Long, Long> before) {
		long sum = 0;
		for (Map.Entry<Long, Long> now : allocated().entrySet()) {
			sum += Math.max(0, now.getValue() - before.getOrDefault(now.getKey(), 0L));
		}
		return sum;
	}

	private long wire(Action action) throws Exception {
		Thread.sleep(50);
		long before = onTheWire.get();
		for (int n = 0; n < 10; n++) {
			action.run();
		}
		Thread.sleep(100);
		long count = onTheWire.get() - before;
		assertThat(count % 10).as("the same number of messages for every operation: %d for ten", count).isZero();
		return count / 10;
	}

	private double tasks(Action action) throws Exception {
		for (int n = 0; n < MESSAGES; n++) {
			action.run();
		}
		Thread.sleep(50);
		long before = completed();
		for (int n = 0; n < MESSAGES; n++) {
			action.run();
		}
		Thread.sleep(50);
		return (completed() - before) / (double) MESSAGES;
	}

	private long completed() {
		return ((ThreadPoolExecutor) instance.workers()).getCompletedTaskCount() + instance.scheduler().getCompletedTaskCount();
	}

	private static List<String> threads(String prefix) {
		List<String> names = new ArrayList<>();
		for (Thread t : Thread.getAllStackTraces().keySet()) {
			if (t.getName().startsWith(prefix)) {
				names.add(t.getName());
			}
		}
		names.sort(null);
		return names;
	}

	private static void print(String format, Object... args) {
		System.out.println("COST " + String.format(Locale.ROOT, format, args));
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
