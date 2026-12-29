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

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.gecko.messaging.core.outgoing.OutgoingBytes;
import org.junit.jupiter.api.Test;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;

/** Writing and closing one stream. */
class SseClientTest {

	private final AtomicInteger completed = new AtomicInteger();
	private final OutgoingBytes outgoing = new OutgoingBytes(Long.MAX_VALUE);

	/** A container that holds a lock of its own while it calls the listener must not meet a writer that waits for it. */
	@Test
	void aWriteInTheContainerHoldsNoListenerCall() throws Exception {
		CountDownLatch writing = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger closed = new AtomicInteger();
		SseClient client = new SseClient("c", context(new Out() {
			@Override
			public void write(byte[] b) throws IOException {
				writing.countDown();
				await(release);
			}
		}), 4, outgoing, c -> closed.incrementAndGet());
		client.onWritePossible();
		CompletableFuture<Void> publisher = CompletableFuture.runAsync(() -> client.offer(new byte[] { 1 }, outgoing.message(1)));
		try {
			assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();
			CompletableFuture.runAsync(client::onWritePossible).get(2, TimeUnit.SECONDS);
			CompletableFuture.runAsync(() -> client.offer(new byte[] { 2 }, outgoing.message(1))).get(2, TimeUnit.SECONDS);
			CompletableFuture.runAsync(() -> client.onError(new IOException("gone"))).get(2, TimeUnit.SECONDS);
			assertThat(closed).hasValue(1);
			assertThat(completed).as("completed while a write is under way").hasValue(0);
		} finally {
			release.countDown();
		}
		publisher.get(5, TimeUnit.SECONDS);
		assertThat(completed).hasValue(1);
	}

	/** Publishers and a container that is ready by turns: every frame is written once, in order, by one thread at a time. */
	@Test
	void everyFrameIsWrittenOnceAndInOrder() throws Exception {
		int publishers = 4;
		int each = 5_000;
		List<String> written = new ArrayList<>();
		AtomicInteger inside = new AtomicInteger();
		AtomicInteger overlaps = new AtomicInteger();
		AtomicInteger flushedAt = new AtomicInteger();
		SseClient[] client = new SseClient[1];
		CountDownLatch end = new CountDownLatch(1);
		Out out = new Out() {
			private int calls;
			private boolean pending;

			@Override
			public synchronized boolean isReady() {
				if (pending) {
					return false;
				}
				if (++calls % 7 == 0) {
					// as the container: not ready once, then told so on another thread
					pending = true;
					CompletableFuture.runAsync(() -> {
						synchronized (this) {
							pending = false;
						}
						client[0].onWritePossible();
					});
					return false;
				}
				return true;
			}

			@Override
			public void write(byte[] b) {
				if (inside.incrementAndGet() != 1) {
					overlaps.incrementAndGet();
				}
				synchronized (written) {
					written.add(new String(b, UTF_8));
				}
				inside.decrementAndGet();
			}

			@Override
			public void flush() {
				synchronized (written) {
					flushedAt.set(written.size());
				}
				if (flushedAt.get() == publishers * each) {
					end.countDown();
				}
			}
		};
		client[0] = new SseClient("c", context(out), Integer.MAX_VALUE, outgoing, c -> { });
		client[0].onWritePossible();
		List<CompletableFuture<Void>> all = new CopyOnWriteArrayList<>();
		for (int p = 0; p < publishers; p++) {
			int id = p;
			all.add(CompletableFuture.runAsync(() -> {
				for (int i = 0; i < each; i++) {
					client[0].offer((id + ":" + i).getBytes(UTF_8), outgoing.message(1));
				}
			}));
		}
		for (CompletableFuture<Void> f : all) {
			f.get(30, TimeUnit.SECONDS);
		}

		assertThat(end.await(10, TimeUnit.SECONDS)).as("all written and flushed").isTrue();
		assertThat(overlaps).hasValue(0);
		assertThat(written).hasSize(publishers * each);
		for (int p = 0; p < publishers; p++) {
			String prefix = p + ":";
			List<Integer> own = written.stream().filter(w -> w.startsWith(prefix)).map(w -> Integer.valueOf(w.substring(2))).toList();
			assertThat(own).hasSize(each).isSorted();
		}
		assertThat(completed).hasValue(0);
		assertThat(outgoing.waiting()).isZero();
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static class Out extends ServletOutputStream {
		@Override
		public boolean isReady() {
			return true;
		}

		@Override
		public void setWriteListener(WriteListener listener) {
			// the test calls the client itself
		}

		@Override
		public void write(int b) throws IOException {
			throw new IOException("frames are written whole");
		}
	}

	private AsyncContext context(ServletOutputStream out) {
		ClassLoader loader = SseClientTest.class.getClassLoader();
		ServletResponse response = (ServletResponse) Proxy.newProxyInstance(loader, new Class<?>[] { ServletResponse.class },
				(p, m, a) -> m.getName().equals("getOutputStream") ? out : null);
		return (AsyncContext) Proxy.newProxyInstance(loader, new Class<?>[] { AsyncContext.class }, (p, m, a) -> {
			if (m.getName().equals("complete")) {
				completed.incrementAndGet();
			}
			return m.getName().equals("getResponse") ? response : null;
		});
	}

}
