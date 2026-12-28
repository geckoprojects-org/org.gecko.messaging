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
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_BUFFER_BYTES;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_BUFFER_SIZE;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_GROUP_HEADER;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.junit.jupiter.api.Test;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.pushstream.PushEvent;

class SubscriptionBufferTest {

	private static Message frame(int n, boolean key) {
		return new SimpleMessageContextBuilder().channel("video").header("keyframe", key)
				.content(ByteBuffer.wrap(((key ? "K" : "P") + n).getBytes(UTF_8))).buildMessage();
	}

	private static String text(Message m) {
		return UTF_8.decode(m.payload()).toString();
	}

	/**
	 * The stream takes from the queue without the lock of the buffer: it can get hold of a frame
	 * while the buffer discards the frames before it. That frame must not be delivered.
	 */
	@Test
	void aFrameTakenWhileItsGroupIsDiscardedIsDropped() throws Exception {
		MessageContext ctx = new SimpleMessageContextBuilder().channel("video").extensionEntry(EXTENSION_BUFFER_SIZE, 4)
				.extensionEntry(EXTENSION_GROUP_HEADER, "keyframe").buildContext();
		SubscriptionBuffer buffer = SubscriptionBuffer.of(new MessagingConfiguration(Map.of("osgi.messaging.name", "x")),
				"DISCARD_OLDEST", ctx);
		List<Message> raced = new ArrayList<>();
		// the stream wins the race for the element the buffer is about to remove
		LinkedBlockingQueue<PushEvent<? extends Message>> queue = new LinkedBlockingQueue<>(4) {
			private static final long serialVersionUID = 1L;

			@Override
			public boolean remove(Object o) {
				if (raced.isEmpty()) {
					raced.add(poll().getData());
					return false;
				}
				return super.remove(o);
			}
		};
		List<String> delivered = new ArrayList<>();
		buffer.doOffer(queue, PushEvent.data(frame(0, true)));
		buffer.doOffer(queue, PushEvent.data(frame(1, false)));
		for (int n = 0; n < 2; n++) {
			Message m = queue.poll().getData();
			if (buffer.taken(m)) {
				delivered.add(text(m));
			}
		}
		for (int n = 2; n < 6; n++) {
			buffer.doOffer(queue, PushEvent.data(frame(n, false)));
		}
		// full with P2..P5: P6 discards P2, and the stream takes P3 before the buffer removes it
		buffer.doOffer(queue, PushEvent.data(frame(6, false)));
		assertThat(raced).extracting(SubscriptionBufferTest::text).containsExactly("P3");
		buffer.doOffer(queue, PushEvent.data(frame(7, true)));
		buffer.doOffer(queue, PushEvent.data(frame(8, false)));
		List<Message> taken = new ArrayList<>(raced);
		for (PushEvent<? extends Message> e; (e = queue.poll()) != null;) {
			taken.add(e.getData());
		}
		for (Message m : taken) {
			if (buffer.taken(m)) {
				delivered.add(text(m));
			}
		}
		assertThat(delivered).as("no frame after a gap but a key frame").containsExactly("K0", "P1", "K7", "P8");
	}


	private static SubscriptionBuffer buffer(String policy, int size, long bytes) {
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("c").extensionEntry(EXTENSION_BUFFER_SIZE, size);
		if (bytes > 0) {
			b.extensionEntry(EXTENSION_BUFFER_BYTES, bytes);
		}
		return SubscriptionBuffer.of(new MessagingConfiguration(Map.of("osgi.messaging.name", "x")), policy, b.buildContext());
	}

	private static Message bytes(int n) {
		return new SimpleMessageContextBuilder().channel("c").content(ByteBuffer.wrap(new byte[n])).buildMessage();
	}

	/** stop() and the timers that end a subscription waited here while the application took nothing. */
	@Test
	@Timeout(10)
	void theEndDoesNotWaitForRoomInAFullBuffer() throws Exception {
		SubscriptionBuffer buffer = buffer("BLOCK", 2, 0);
		BlockingQueue<PushEvent<? extends Message>> queue = buffer.newQueue();
		buffer.doOffer(queue, PushEvent.data(bytes(1)));
		buffer.doOffer(queue, PushEvent.data(bytes(1)));

		long start = System.nanoTime();
		buffer.doOffer(queue, PushEvent.close());

		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("ms the end waited").isLessThan(50);
		assertThat(queue).as("what was buffered stays for the stream, the end behind it").hasSize(3);
		assertThat(buffer.buffered()).isEqualTo(2);
		// nothing goes in behind the end, and nothing waits for room there
		buffer.doOffer(queue, PushEvent.data(bytes(1)));
		assertThat(queue).hasSize(3);
	}

	/** A delivery of the protocol waiting for room kept its thread after the subscription was closed. */
	@Test
	@Timeout(10)
	void aDeliveryWaitingForRoomReturnsWhenTheStreamEnds() throws Exception {
		SubscriptionBuffer buffer = buffer("BLOCK", 1, 0);
		BlockingQueue<PushEvent<? extends Message>> queue = buffer.newQueue();
		buffer.doOffer(queue, PushEvent.data(bytes(1)));
		CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> offer(buffer, queue, bytes(1)));
		Thread.sleep(200);
		assertThat(waiting).as("waits for room").isNotDone();

		buffer.doOffer(queue, PushEvent.close());

		waiting.get(5, TimeUnit.SECONDS);
		assertThat(queue).as("the one message and the end").hasSize(2);
	}

	/**
	 * The stream has polled the only message but not yet said so, and the next one does not fit
	 * by its bytes: the buffer found nothing to discard and tried again for ever, holding the
	 * lock the stream needs to say that it took the message.
	 */
	@Test
	@Timeout(10)
	void discardOldestDoesNotSpinWhileTheStreamHoldsTheOnlyMessage() throws Exception {
		SubscriptionBuffer buffer = buffer("DISCARD_OLDEST", 10, 100);
		BlockingQueue<PushEvent<? extends Message>> queue = buffer.newQueue();
		Message first = bytes(60);
		buffer.doOffer(queue, PushEvent.data(first));
		assertThat(queue.poll().getData()).isSameAs(first);
		CompletableFuture<Void> second = CompletableFuture.runAsync(() -> offer(buffer, queue, bytes(60)));
		Thread.sleep(200);

		assertThat(buffer.taken(first)).as("the stream can say that it took the message").isTrue();

		second.get(5, TimeUnit.SECONDS);
		assertThat(queue).hasSize(1);
		assertThat(buffer.buffered()).isEqualTo(1);
	}

	/**
	 * On a monitor each waiting virtual thread kept its carrier, and the scheduler replaces 256 of
	 * them at most: beyond that no virtual thread of the JVM ran anymore.
	 */
	@Test
	@Timeout(60)
	void virtualThreadsWaitingForRoomLeaveTheOthersRunning() throws Exception {
		List<SubscriptionBuffer> buffers = new ArrayList<>();
		List<Thread> waiting = new ArrayList<>();
		for (int i = 0; i < 300; i++) {
			SubscriptionBuffer buffer = buffer("BLOCK", 1, 0);
			BlockingQueue<PushEvent<? extends Message>> queue = buffer.newQueue();
			buffer.doOffer(queue, PushEvent.data(bytes(1)));
			buffers.add(buffer);
			waiting.add(Thread.ofVirtual().start(() -> offer(buffer, queue, bytes(1))));
		}
		Thread.sleep(1000);
		CompletableFuture<Void> other = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> other.complete(null));
		try {
			other.get(5, TimeUnit.SECONDS);
		} finally {
			buffers.forEach(SubscriptionBuffer::release);
			for (Thread t : waiting) {
				t.join(5000);
			}
		}
	}

	private static void offer(SubscriptionBuffer buffer, BlockingQueue<PushEvent<? extends Message>> queue, Message message) {
		try {
			buffer.doOffer(queue, PushEvent.data(message));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

}
