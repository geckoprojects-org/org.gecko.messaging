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

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.core.MessagingConfiguration;
import org.junit.jupiter.api.Test;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;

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
						SseClient client = new SseClient("one", context(), 4, c -> { });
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
			instance.add(new SseClient("c" + i, context(), 4, instance::remove));
		}
		assertThat(instance.openStreams()).isEqualTo(3);
		instance.closeStreams();
		assertThat(instance.openStreams()).isZero();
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
