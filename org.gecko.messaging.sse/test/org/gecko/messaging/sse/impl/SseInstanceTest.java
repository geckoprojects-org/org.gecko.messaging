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
package org.gecko.messaging.sse.impl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;

import java.lang.reflect.Proxy;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.MessagingConfiguration;
import org.junit.jupiter.api.Test;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;

import com.sun.management.ThreadMXBean;

/** The books of the open streams. */
class SseInstanceTest {

	private static final int MAX = 64;

	@Test
	void streamsThatComeAndGoAtOnceOnOneChannelLeaveNoPlaceTaken() throws Exception {
		SseInstance instance = new SseInstance(new MessagingConfiguration(
				Map.of(MESSAGING_NAME_PROPERTY, "sse", "cloudEvents", "structured", "maxConnections", (long) MAX)));
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Future<?>> all = new ArrayList<>();
			for (int t = 0; t < 8; t++) {
				all.add(pool.submit(() -> {
					for (int i = 0; i < 20_000; i++) {
						if (!instance.reserve()) {
							continue;
						}
						SseClient client = new SseClient("one", context(), 4, instance.outgoing(), c -> { });
						instance.add(client);
						instance.remove(client);
					}
					return null;
				}));
			}
			for (Future<?> f : all) {
				f.get(60, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}
		assertThat(instance.openStreams()).isZero();
		// every place is free again
		for (int i = 0; i < MAX; i++) {
			assertThat(instance.reserve()).as("place %d", i).isTrue();
		}
	}

	@Test
	void theStreamsEndWhenToldSo() throws Exception {
		SseInstance instance = new SseInstance(new MessagingConfiguration(
				Map.of(MESSAGING_NAME_PROPERTY, "sse", "cloudEvents", "structured", "maxConnections", (long) MAX)));
		for (int i = 0; i < 3; i++) {
			assertThat(instance.reserve()).isTrue();
			instance.add(new SseClient("c" + i, context(), 4, instance.outgoing(), instance::remove));
		}
		assertThat(instance.openStreams()).isEqualTo(3);
		instance.closeStreams();
		assertThat(instance.openStreams()).isZero();
	}

	/** Clients that take nothing, each on a channel of its own: together they are bounded in bytes. */
	@Test
	void whatIsQueuedForAllClientsIsBounded() throws Exception {
		long max = 100_000;
		SseInstance instance = new SseInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "sse", "cloudEvents",
				"structured", "maxQueuedBytes", max, "maxMessageSize", 10_000L)));
		instance.startStandalone();
		try {
			long end = System.currentTimeMillis() + 5000;
			while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
				Thread.sleep(5);
			}
			int clients = 10;
			for (int i = 0; i < clients; i++) {
				assertThat(instance.reserve()).isTrue();
				// never started: the container did not call onWritePossible, frames wait
				instance.add(new SseClient("c" + i, context(), 64, instance.outgoing(), instance::remove));
			}
			for (int round = 0; round < 30; round++) {
				for (int i = 0; i < clients; i++) {
					instance.publish(instance.newBuilder().channel("c" + i).content(ByteBuffer.wrap(new byte[5_000])).buildMessage(), null)
							.getValue();
					assertThat(instance.outgoing().waiting()).as("bytes queued").isLessThanOrEqualTo(max);
				}
			}
			assertThat(instance.openStreams()).as("streams left").isLessThan(clients);
			instance.closeStreams();
			assertThat(instance.outgoing().waiting()).isZero();
		} finally {
			instance.stop();
		}
	}

	/** Its request was past the check when the instance stopped: the stream stayed, without data or heartbeat. */
	@Test
	void aStreamThatArrivesWhileTheInstanceStopsEnds() throws Exception {
		SseInstance instance = new SseInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "sse", "cloudEvents",
				"structured")));
		instance.startStandalone();
		assertThat(instance.reserve()).isTrue();
		SseClient late = new SseClient("c", context(), 64, instance.outgoing(), instance::remove);
		instance.stop();
		instance.add(late);
		assertThat(late.isClosed()).isTrue();
		assertThat(instance.openStreams()).isZero();
		assertThat(instance.reserve()).as("a new request").isFalse();
	}

	/** The envelope was parsed again for its id and type, and copied four times on its way into the frame. */
	@Test
	void whatAPublishAllocates() throws Exception {
		SseInstance instance = new SseInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "sse", "cloudEvents",
				"structured")));
		instance.startStandalone();
		try {
			long end = System.currentTimeMillis() + 5000;
			while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
				Thread.sleep(5);
			}
			assertThat(instance.reserve()).isTrue();
			instance.add(new SseClient("c", context(), 64, instance.outgoing(), instance::remove));
			int size = 64 * 1024;
			byte[] json = ("{\"a\":\"" + "x".repeat(size - 8) + "\"}").getBytes(UTF_8);
			double text = allocated(instance, "text/plain", json) / (double) size;
			double data = allocated(instance, "application/json", json) / (double) size;
			System.out.printf(Locale.ROOT, "COST sse publish of 64 KiB: %.1f times the size as text, %.1f as JSON%n", text, data);
			assertThat(text).as("times the size, as text").isLessThan(9);
			assertThat(data).as("times the size, as JSON").isLessThan(9);
		} finally {
			instance.stop();
		}
	}

	private static long allocated(SseInstance instance, String contentType, byte[] payload) throws Exception {
		ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
		long start = 0;
		int rounds = 40;
		for (int i = 0; i < 2 * rounds; i++) {
			if (i == rounds) {
				start = threads.getThreadAllocatedBytes(Thread.currentThread().threadId());
			}
			instance.publish(instance.newBuilder().channel("c").contentType(contentType).content(ByteBuffer.wrap(payload)).buildMessage(),
					null).getValue();
		}
		return (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - start) / rounds;
	}

	private static AsyncContext context() {
		ServletOutputStream out = new ServletOutputStream() {
			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setWriteListener(WriteListener listener) {
				// never written to
			}

			@Override
			public void write(int b) {
				// never written to
			}
		};
		ServletResponse response = (ServletResponse) Proxy.newProxyInstance(SseInstanceTest.class.getClassLoader(),
				new Class<?>[] { ServletResponse.class }, (p, m, a) -> m.getName().equals("getOutputStream") ? out : null);
		return (AsyncContext) Proxy.newProxyInstance(SseInstanceTest.class.getClassLoader(), new Class<?>[] { AsyncContext.class },
				(p, m, a) -> m.getName().equals("getResponse") ? response : null);
	}

}
