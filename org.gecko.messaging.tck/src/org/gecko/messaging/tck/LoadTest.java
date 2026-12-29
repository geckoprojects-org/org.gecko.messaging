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
package org.gecko.messaging.tck;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.dto.SubscriptionDTO;
import org.gecko.messaging.api.replyto.MessagingSession;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStreamProvider;

/**
 * Load profiles (#17): the subscription streams must not become the blocker. Runs only when the
 * framework property {@code org.gecko.messaging.tck.load} is set (the {@code load.bndrun} of a
 * run project), against an instance with a short keep-alive, so that a protocol thread held up
 * by a full buffer shows as a reconnect.
 * <p>
 * Asserted is robustness only — loss, order, reconnects. Throughput and latency are reported
 * (JUnit report entries and standard output), not asserted: CI machines vary.
 * <p>
 * Properties: {@code load.scale} (factor of the durations and counts, default 1),
 * {@code load.payload} (bytes per message, default 1024), {@code load.window} (publishes
 * outstanding at once, default 50; until the streaming publish of #18 the test throttles itself),
 * {@code load.results} (a file every profile appends its numbers to, one JSON object per line,
 * to compare runs: #54), {@code load.skip} (profiles to leave out, by name, comma separated).
 * <p>
 * The first profile of a JVM waits for a warm-up of two seconds of publishing and receiving, so
 * that the numbers of the profiles do not depend on their order.
 */
@Timeout(300)
public class LoadTest extends AbstractMessagingTest {

	private static final AtomicBoolean WARM = new AtomicBoolean();

	private double scale;
	private int payloadSize;
	private int window;
	private TestReporter reporter;
	private String profile;

	@BeforeEach
	void needsLoad(TestReporter reporter, TestInfo info) {
		assumeTrue(property("load", null) != null, "load profiles run from load.bndrun only");
		this.scale = Double.parseDouble(property("load.scale", "1"));
		this.payloadSize = Math.max(16, Integer.parseInt(property("load.payload", "1024")));
		this.window = Integer.parseInt(property("load.window", "50"));
		this.reporter = reporter;
		this.profile = info.getDisplayName().replace("()", "");
		assumeTrue(!List.of(property("load.skip", "").split(",")).contains(profile), "skipped by load.skip");
		if (WARM.compareAndSet(false, true)) {
			warmUp();
		}
	}

	private void warmUp() {
		String channel = tck.channel("load", "warmup");
		AtomicLong received = new AtomicLong();
		track(subscription.subscribe(channel)).forEach(m -> received.incrementAndGet());
		tck.settle();
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		long sent = 0;
		try {
			while (System.nanoTime() < end) {
				publisher.publish(builder().channel(channel).content(ByteBuffer.allocate(payloadSize)).buildMessage()).getValue();
				sent++;
			}
		} catch (Exception e) {
			throw new AssertionError("warm-up", e);
		}
		long all = sent;
		tck.await("warm-up received", () -> received.get() >= all);
	}

	/**
	 * Reports a profile: a line on standard output, a JUnit report entry and, with
	 * {@code load.results}, a line of the result file.
	 *
	 * @param text the numbers for a reader
	 * @param numbers name and value in turn, for the result file
	 */
	private void report(String text, Object... numbers) {
		String line = tck.filter() + " " + profile + ": " + text;
		System.out.println("LOAD " + line);
		reporter.publishEntry("load", line);
		String file = property("load.results", "");
		if (file.isEmpty()) {
			return;
		}
		StringBuilder json = new StringBuilder("{\"time\":\"").append(Instant.now()).append("\",\"instance\":\"")
				.append(tck.filter().replaceAll("[^A-Za-z0-9.=_-]", "")).append("\",\"profile\":\"").append(profile)
				.append("\",\"scale\":").append(scale).append(",\"payload\":").append(payloadSize);
		for (int i = 0; i < numbers.length; i += 2) {
			json.append(",\"").append(numbers[i]).append("\":").append(String.format(Locale.ROOT, "%s", numbers[i + 1]));
		}
		json.append("}\n");
		try {
			Files.writeString(Path.of(file), json, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			throw new AssertionError("result file " + file, e);
		}
	}

	private static double perSecond(long count, long nanos) {
		return Math.round(count * 1e10 / Math.max(1, nanos)) / 10.0;
	}

	private static double millis(long nanos) {
		return Math.round(nanos / 1e4) / 100.0;
	}

	/**
	 * Requests with one response each (#54), eight requesters at once: every request is answered,
	 * by its own response.
	 */
	@Test
	void requestsWithOneResponse() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SUBSCRIPTION), "needs the reply-to whiteboard");
		int requesters = 8;
		int each = (int) (1000 * scale);
		String channel = tck.channel("load", "request");
		ReplyToSingleSubscriptionHandler echo = (request, response) -> response.content(request.payload()).buildMessage();
		register(ReplyToSingleSubscriptionHandler.class, echo, handlerProperties(channel));
		awaitBound(channel);
		long reconnectsBefore = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects;
		ReplyToPublisher replyTo = tck.service(ReplyToPublisher.class);
		List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
		List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
		long took = inParallel(requesters, r -> {
			for (int n = 0; n < each; n++) {
				ByteBuffer payload = ByteBuffer.allocate(payloadSize);
				payload.putLong(0, r);
				payload.putLong(8, n);
				long start = System.nanoTime();
				try {
					ByteBuffer answer = replyTo.publishWithReply(builder().channel(channel).content(payload).buildMessage()).getValue()
							.payload();
					latencies.add(System.nanoTime() - start);
					if (answer.getLong(0) != r || answer.getLong(8) != n) {
						errors.add(new AssertionError("the response of another request"));
					}
				} catch (Exception e) {
					errors.add(e);
				}
			}
		});
		List<Long> sorted = new ArrayList<>(latencies);
		Collections.sort(sorted);
		int count = requesters * each;
		long reconnects = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects - reconnectsBefore;
		report(String.format(Locale.ROOT, "%d/%d answered by %d requesters in %d ms (%.0f/s), latency p50 %.2f ms, p99 %.2f ms, max %.2f ms, reconnects %d",
				sorted.size(), count, requesters, ms(took), perSecond(count, took), millis(percentile(sorted, 50)),
				millis(percentile(sorted, 99)), millis(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)), reconnects),
				"count", count, "perSecond", perSecond(count, took), "p50Millis", millis(percentile(sorted, 50)), "p99Millis",
				millis(percentile(sorted, 99)), "maxMillis", millis(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)));
		assertThat(errors).as("failed requests").isEmpty();
		assertThat(sorted).hasSize(count);
		assertThat(reconnects).isZero();
	}

	/**
	 * One small request after the other from an instance of its own, nothing else on the
	 * connections: the time is that of the way, and shows what waits on it, such as small packets
	 * held back by the system. On one connection for both sides that would be left to chance.
	 */
	@Test
	void requestsOneAfterTheOther() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SUBSCRIPTION), "needs the reply-to whiteboard");
		int count = (int) (200 * scale);
		String channel = tck.channel("load", "idle");
		ReplyToSingleSubscriptionHandler echo = (request, response) -> response.content(request.payload()).buildMessage();
		register(ReplyToSingleSubscriptionHandler.class, echo, handlerProperties(channel));
		awaitBound(channel);
		List<Long> sorted = new ArrayList<>();
		try (Sibling requester = new Sibling(tck, "requester", Map.of())) {
			requester.awaitConnected();
			ReplyToPublisher replyTo = requester.service(ReplyToPublisher.class);
			for (int n = 0; n < count; n++) {
				ByteBuffer payload = ByteBuffer.allocate(8).putLong(0, n);
				long start = System.nanoTime();
				ByteBuffer answer = replyTo.publishWithReply(builder().channel(channel).content(payload).buildMessage()).getValue()
						.payload();
				sorted.add(System.nanoTime() - start);
				assertThat(answer.getLong(0)).isEqualTo(n);
			}
		}
		Collections.sort(sorted);
		report(String.format(Locale.ROOT, "%d requests one after the other, latency p50 %.2f ms, p99 %.2f ms, max %.2f ms", count,
				millis(percentile(sorted, 50)), millis(percentile(sorted, 99)), millis(sorted.get(count - 1))), "count", count,
				"p50Millis", millis(percentile(sorted, 50)), "p99Millis", millis(percentile(sorted, 99)), "maxMillis",
				millis(sorted.get(count - 1)));
	}

	/**
	 * Streams of responses (#54): four requesters, each request answered by a hundred responses
	 * at full speed — every stream complete and in order, the send window of the responder holds.
	 */
	@Test
	void requestsWithAStreamOfResponses() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SUBSCRIPTION) && tck.has(FEATURE_REPLY_TO_MANY), "needs reply-to-many handlers");
		int requesters = 4;
		int each = (int) (50 * scale);
		int responses = 100;
		String channel = tck.channel("load", "many");
		PushStreamProvider psp = new PushStreamProvider();
		ReplyToManySubscriptionHandler handler = (request, builders) -> psp.streamOf(IntStream.range(0, responses).mapToObj(i -> {
			ByteBuffer payload = ByteBuffer.allocate(payloadSize);
			payload.putLong(0, i);
			return builders.get().content(payload).buildMessage();
		}));
		register(ReplyToManySubscriptionHandler.class, handler, handlerProperties(channel));
		awaitBound(channel);
		long reconnectsBefore = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects;
		ReplyToPublisher replyTo = tck.service(ReplyToPublisher.class);
		List<Long> durations = Collections.synchronizedList(new ArrayList<>());
		List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
		long took = inParallel(requesters, r -> {
			for (int n = 0; n < each; n++) {
				long start = System.nanoTime();
				List<Long> got = Collections.synchronizedList(new ArrayList<>());
				try {
					replyTo.publishWithReplyMany(builder().channel(channel).content(Tck.bytes("go")).buildMessage())
							.forEach(m -> got.add(m.payload().getLong(0))).getValue();
					durations.add(System.nanoTime() - start);
					for (int i = 0; i < responses; i++) {
						if (got.size() != responses || got.get(i) != i) {
							errors.add(new AssertionError("a stream incomplete or out of order: " + got));
							break;
						}
					}
				} catch (Exception e) {
					errors.add(e);
				}
			}
		});
		List<Long> sorted = new ArrayList<>(durations);
		Collections.sort(sorted);
		int streams = requesters * each;
		long reconnects = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects - reconnectsBefore;
		report(String.format(Locale.ROOT, "%d/%d streams of %d responses by %d requesters in %d ms (%.0f responses/s), stream p50 %.2f ms, max %.2f ms, reconnects %d",
				sorted.size(), streams, responses, requesters, ms(took), perSecond((long) streams * responses, took),
				millis(percentile(sorted, 50)), millis(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)), reconnects),
				"count", streams * responses, "perSecond", perSecond((long) streams * responses, took), "p50Millis",
				millis(percentile(sorted, 50)), "maxMillis", millis(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)));
		assertThat(errors).as("failed streams").isEmpty();
		assertThat(sorted).hasSize(streams);
		assertThat(reconnects).isZero();
	}

	/**
	 * A session used in both directions at full speed (#54): the requester sends a stream of
	 * messages, the responder answers each — all come back, in order.
	 */
	@Test
	void aSessionThatEchoes() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SESSION), "needs duplex sessions");
		int count = (int) (5000 * scale);
		String channel = tck.channel("load", "echo");
		ReplyToSessionHandler echo = (request, in, builders) -> in.map(m -> builders.get().content(m.payload()).buildMessage());
		register(ReplyToSessionHandler.class, echo, handlerProperties(channel));
		tck.settle();
		long reconnectsBefore = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects;
		ReplyToPublisher replyTo = tck.service(ReplyToPublisher.class);
		MessagingSession session = replyTo.openSession(builder().channel(channel).content(Tck.bytes("open")).buildMessage()).getValue();
		try {
			List<Long> order = Collections.synchronizedList(new ArrayList<>());
			List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
			track(session.receive()).forEach(m -> {
				ByteBuffer b = m.payload();
				latencies.add(System.nanoTime() - b.getLong(8));
				order.add(b.getLong(0));
			});
			long start = System.nanoTime();
			Stream<Message> messages = IntStream.range(0, count).mapToObj(i -> {
				ByteBuffer payload = ByteBuffer.allocate(payloadSize);
				payload.putLong(0, i);
				payload.putLong(8, System.nanoTime());
				return builder().content(payload).buildMessage();
			});
			assertThat(session.send(new PushStreamProvider().streamOf(messages)).getValue()).isEqualTo(count);
			tck.await("every echo", 60_000, () -> order.size() >= count);
			long took = System.nanoTime() - start;
			List<Long> sorted = new ArrayList<>(latencies);
			Collections.sort(sorted);
			long reconnects = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects - reconnectsBefore;
			report(String.format(Locale.ROOT, "%d/%d echoed in %d ms (%.0f/s), latency p50 %.2f ms, p99 %.2f ms, max %.2f ms, reconnects %d",
					order.size(), count, ms(took), perSecond(count, took), millis(percentile(sorted, 50)), millis(percentile(sorted, 99)),
					millis(sorted.get(sorted.size() - 1)), reconnects),
					"count", count, "perSecond", perSecond(count, took), "p50Millis", millis(percentile(sorted, 50)), "p99Millis",
					millis(percentile(sorted, 99)), "maxMillis", millis(sorted.get(sorted.size() - 1)));
			assertThat(order).as("every message once").hasSize(count);
			for (int i = 0; i < count; i++) {
				if (order.get(i) != i) {
					throw new AssertionError("echo out of order or missing at " + i + ": " + order.get(i));
				}
			}
			assertThat(reconnects).isZero();
		} finally {
			session.close();
		}
	}

	private Hashtable<String, Object> handlerProperties(String channel) {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		return props;
	}

	private void awaitBound(String channel) {
		tck.await("handler bound on " + channel, () -> Stream.of(tck.service(MessageServiceRuntime.class).getRuntimeDTO().replyToSubscriptions)
				.anyMatch(d -> channel.equals(d.requestChannel.name) && d.requestChannel.connected));
	}

	private interface Worker {
		void run(int index) throws Exception;
	}

	/** @return the time all workers took together, ns */
	private long inParallel(int workers, Worker worker) throws Exception {
		List<Thread> threads = new ArrayList<>();
		List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
		long start = System.nanoTime();
		for (int w = 0; w < workers; w++) {
			int index = w;
			Thread t = new Thread(() -> {
				try {
					worker.run(index);
				} catch (Throwable e) {
					errors.add(e);
				}
			}, "tck-load-" + w);
			threads.add(t);
			t.start();
		}
		for (Thread t : threads) {
			t.join(240_000);
		}
		long took = System.nanoTime() - start;
		assertThat(errors).as("errors of the workers").isEmpty();
		return took;
	}

	private String property(String key, String defaultValue) {
		String v = bundleContext.getProperty(Tck.PREFIX + key);
		return v == null ? defaultValue : v;
	}

	/**
	 * A burst of about half a buffer at full speed to a subscriber slower than the burst: the
	 * buffer and the broker absorb it.
	 */
	@Test
	void burstIsAbsorbed() throws Exception {
		int count = (int) (500 * scale);
		Run run = new Run("burst", 2_000_000L);
		long published = run.publish(count, 0);
		run.awaitAll(count, count * 2L + 10_000);
		run.report(count, published);
		run.assertComplete(count);
		assertThat(published).as("the publisher is not held back by the slow subscriber (ns)").isLessThan(run.consumed());
	}

	/** A sustained rate the subscriber keeps up with: everything arrives, nothing piles up. */
	@Test
	void sustainedLoadTheSubscriberKeepsUpWith() throws Exception {
		int rate = 500;
		int count = (int) (rate * 5 * scale);
		Run run = new Run("sustained", 0);
		long published = run.publish(count, rate);
		run.awaitAll(count, 10_000);
		run.report(count, published);
		run.assertComplete(count);
	}

	/**
	 * A sustained rate above what the subscriber takes, over several keep-alive intervals: the
	 * broker is throttled through its flow control, the connection stays up, nothing is lost.
	 */
	@Test
	void sustainedLoadAboveTheSubscriberIsThrottled() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS), "needs QoS 1: without broker flow control a slow subscriber loses messages");
		int rate = 200;
		int count = (int) (rate * 6 * scale);
		// takes 125 messages per second: the backlog grows for the whole run
		Run run = new Run("slow", 8_000_000L);
		long published = run.publish(count, rate);
		run.awaitAll(count, count * 8L + 10_000);
		run.report(count, published);
		run.assertComplete(count);
		run.assertPublisherKeptItsRate(count, rate, published);
	}

	/**
	 * A subscriber that stalls for five keep-alive intervals while messages keep coming:
	 * its buffer fills, but no thread of the protocol may wait for it — the connection stays up
	 * and the publisher of the same instance keeps its rate.
	 */
	@Test
	void aStalledSubscriberDoesNotBlockTheConnection() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS), "needs QoS 1: without broker flow control a stalled subscriber loses messages");
		int rate = 100;
		int count = (int) (rate * 8 * scale);
		Run run = new Run("stalled", 2_000_000L);
		run.stallAt(50, TimeUnit.SECONDS.toNanos(10));
		long published = run.publish(count, rate);
		run.awaitAll(count, count * 4L + 15_000);
		run.report(count, published);
		run.assertComplete(count);
		run.assertPublisherKeptItsRate(count, rate, published);
	}

	/**
	 * A stream published at full speed (#18): the send window of the instance, not the caller,
	 * keeps it within the protocol's limits — no failed publish, nothing lost.
	 */
	@Test
	void aStreamPublishedAtFullSpeedStaysWithinTheWindow() throws Exception {
		int count = (int) (3000 * scale);
		Run run = new Run("stream", 0);
		long start = System.nanoTime();
		Stream<Message> messages = IntStream.range(0, count).mapToObj(i -> {
			ByteBuffer payload = ByteBuffer.allocate(payloadSize);
			payload.putLong(0, i);
			payload.putLong(8, System.nanoTime());
			return builder().content(payload).buildMessage();
		});
		assertThat(publisher.publish(new PushStreamProvider().streamOf(messages), run.context).getValue()).isEqualTo(count);
		long published = System.nanoTime() - start;
		run.awaitAll(count, 30_000);
		run.report(count, published);
		run.assertComplete(count);
	}

	/**
	 * A subscriber slower than the sender at QoS 0, with a small latest-wins buffer (#16): no
	 * broker flow control, so the buffer discards — every message either arrives or is counted as
	 * dropped, the newest arrives, and neither the connection nor the publisher suffers.
	 */
	@Test
	void aSlowSubscriberAtQos0KeepsTheLatest() throws Exception {
		int rate = 400;
		int count = (int) (rate * 5 * scale);
		Object qos = tck.has(FEATURE_QOS) ? QOS_AT_MOST_ONCE : null;
		Run run = new Run("latest", 10_000_000L, b -> b.extensionEntry(EXTENSION_QOS, qos).extensionEntry(EXTENSION_BUFFER_SIZE, 16)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "DISCARD_OLDEST"));
		long published = run.publish(count, rate);
		tck.await("received or dropped", () -> run.received.size() + run.dropped() >= count);
		run.report(count, published);
		assertThat(run.received.size() + run.dropped()).as("every message received or counted as dropped").isEqualTo(count);
		assertThat(run.dropped()).as("a subscriber at 100/s drops at 400/s").isPositive();
		assertThat(run.reconnects() - run.reconnectsBefore).isZero();
		run.assertPublisherKeptItsRate(count, rate, published);
		tck.await("the newest message", () -> {
			synchronized (run.received) {
				return !run.received.isEmpty() && run.received.get(run.received.size() - 1)[0] == count - 1;
			}
		});
	}

	/**
	 * The video case of duplex sessions (#19): large frames at QoS 0 to a viewer slower than the
	 * camera, with a small latest-wins buffer that discards whole groups, while the viewer sends
	 * commands at QoS 1. No command is lost or held up behind the frames, frames are discarded
	 * only in whole groups, the connection stays up.
	 */
	@Test
	void aVideoStreamWithCommands() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SESSION), "needs duplex sessions");
		int frames = (int) (250 * scale);
		int commands = (int) (100 * scale);
		String channel = tck.channel("load", "camera");
		List<long[]> commandLatency = new CopyOnWriteArrayList<>();
		Object frameQos = tck.has(FEATURE_QOS) ? QOS_AT_MOST_ONCE : null;
		Object commandQos = tck.has(FEATURE_QOS) ? QOS_AT_LEAST_ONCE : null;
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		register(ReplyToSessionHandler.class, (request, in, builders) -> {
			in.forEach(c -> {
				ByteBuffer b = c.payload();
				commandLatency.add(new long[] { b.getLong(0), System.nanoTime() - b.getLong(8) });
			});
			// 50 frames per second, a key frame every ten
			return new PushStreamProvider().streamOf(IntStream.range(0, frames).mapToObj(i -> {
				LockSupport.parkNanos(20_000_000L);
				ByteBuffer frame = ByteBuffer.allocate(32 * 1024);
				frame.putLong(0, i);
				return builders.get().header("keyframe", i % 10 == 0).extensionEntry(EXTENSION_QOS, frameQos).content(frame)
						.buildMessage();
			}));
		}, props);
		tck.settle();
		long reconnectsBefore = tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects;
		ReplyToPublisher replyTo = tck.service(ReplyToPublisher.class);
		MessagingSession session = replyTo.openSession(builder().content(Tck.bytes("open")).buildMessage(),
				builder().channel(channel).extensionEntry(EXTENSION_BUFFER_SIZE, 4).extensionEntry(EXTENSION_QUEUE_POLICY, "DISCARD_OLDEST")
						.extensionEntry(EXTENSION_GROUP_HEADER, "keyframe").extensionEntry(EXTENSION_QOS, frameQos).buildContext())
				.getValue();
		try {
			List<Long> received = new CopyOnWriteArrayList<>();
			CountDownLatch ended = new CountDownLatch(1);
			// the viewer shows 25 frames per second
			track(session.receive()).onClose(ended::countDown).forEach(m -> {
				received.add(m.payload().getLong(0));
				LockSupport.parkNanos(40_000_000L);
			});
			// the commands end well before the camera does: its end ends the session
			Stream<Message> sent = IntStream.range(0, commands).mapToObj(i -> {
				LockSupport.parkNanos(20_000_000L);
				ByteBuffer c = ByteBuffer.allocate(64);
				c.putLong(0, i);
				c.putLong(8, System.nanoTime());
				return builder().extensionEntry(EXTENSION_QOS, commandQos).content(c).buildMessage();
			});
			assertThat(session.send(new PushStreamProvider().streamOf(sent)).getValue()).isEqualTo(commands);
			tck.await("every command at the camera", () -> commandLatency.size() >= commands);
			assertThat(ended.await(frames * 60L + 10_000, TimeUnit.MILLISECONDS)).as("the stream of frames ends").isTrue();
			List<Long> latencies = new ArrayList<>();
			for (int i = 0; i < commandLatency.size(); i++) {
				assertThat(commandLatency.get(i)[0]).as("commands in order").isEqualTo(i);
				latencies.add(commandLatency.get(i)[1]);
			}
			Collections.sort(latencies);
			for (int n = 1; n < received.size(); n++) {
				if (received.get(n) != received.get(n - 1) + 1) {
					assertThat(received.get(n) % 10).as("a gap ends at a key frame: %s", received).isZero();
				}
			}
			String line = String.format("%d/%d frames shown, %d commands, command latency p50 %d ms, p99 %d ms, max %d ms",
					received.size(), frames, commandLatency.size(), ms(percentile(latencies, 50)),
					ms(percentile(latencies, 99)), ms(latencies.get(latencies.size() - 1)));
			report(line, "frames", received.size(), "commands", commandLatency.size(), "p50Millis", millis(percentile(latencies, 50)),
					"p99Millis", millis(percentile(latencies, 99)), "maxMillis", millis(latencies.get(latencies.size() - 1)));
			assertThat(received.size()).as("the viewer is slower: frames are discarded").isLessThan(frames);
			assertThat(received.get(received.size() - 1)).as("the viewer keeps up with the newest group: %s", received)
					.isGreaterThanOrEqualTo((frames - 1) / 10 * 10L);
			assertThat(ms(percentile(latencies, 99))).as("commands are not held up behind the frames (ms)").isLessThan(2000);
			assertThat(tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects - reconnectsBefore).isZero();
		} finally {
			session.close();
		}
	}

	/** One profile run: a subscription with a given processing time per message. */
	private final class Run {

		private final String channel;
		private final MessageContext context;
		private final List<long[]> received = Collections.synchronizedList(new ArrayList<>());
		private final List<Long> latencies = new CopyOnWriteArrayList<>();
		private final long reconnectsBefore;
		private final AtomicLong first = new AtomicLong();
		private final AtomicLong last = new AtomicLong();
		private volatile long stallAt = -1;
		private volatile long stallNanos;

		Run(String name, long processingNanos) throws Exception {
			this(name, processingNanos, b -> b.extensionEntry(EXTENSION_QOS, tck.has(FEATURE_QOS) ? QOS_AT_LEAST_ONCE : null));
		}

		Run(String name, long processingNanos, UnaryOperator<MessageContextBuilder> options) throws Exception {
			this.channel = tck.channel("load", name);
			this.context = options.apply(builder().channel(channel)).buildContext();
			this.reconnectsBefore = reconnects();
			track(subscription.subscribe(context)).forEach(m -> {
				ByteBuffer b = m.payload();
				long seq = b.getLong(0);
				long sent = b.getLong(8);
				long now = System.nanoTime();
				first.compareAndSet(0, now);
				latencies.add(now - sent);
				long pause = processingNanos + (seq == stallAt ? stallNanos : 0);
				if (pause > 0) {
					long until = now + pause;
					while (System.nanoTime() < until) {
						LockSupport.parkNanos(Math.max(1, until - System.nanoTime()));
					}
				}
				received.add(new long[] { seq });
				last.set(System.nanoTime());
			});
			// a subscription is made on the broker asynchronously on some protocols
			tck.settle();
		}

		/** The subscriber stalls once, at a message. */
		void stallAt(long seq, long nanos) {
			stallNanos = nanos;
			stallAt = seq;
		}

		/** A subscriber, slow or stalled, must not hold back the publisher of the instance. */
		void assertPublisherKeptItsRate(int count, int rate, long published) {
			long nominal = count * 1_000_000_000L / rate;
			assertThat(ms(published)).as("publishing %d messages at %d/s (ms): the subscriber held the publisher back", count, rate)
					.isLessThan(ms(nominal + nominal / 5));
		}

		/**
		 * Publishes count messages, at most {@link #window} outstanding.
		 *
		 * @param rate messages per second, 0 for full speed
		 * @return the time the publishing took, ns
		 */
		long publish(int count, int rate) throws Exception {
			Semaphore outstanding = new Semaphore(window);
			List<Promise<Void>> failures = new CopyOnWriteArrayList<>();
			long start = System.nanoTime();
			for (int i = 0; i < count; i++) {
				if (rate > 0) {
					long due = start + i * 1_000_000_000L / rate;
					long wait = due - System.nanoTime();
					if (wait > 0) {
						TimeUnit.NANOSECONDS.sleep(wait);
					}
				}
				ByteBuffer payload = ByteBuffer.allocate(payloadSize);
				payload.putLong(0, i);
				payload.putLong(8, System.nanoTime());
				outstanding.acquire();
				Promise<Void> p = publisher.publish(builder().content(payload).buildMessage(), context);
				p.onResolve(outstanding::release);
				p.onFailure(f -> failures.add(p));
			}
			outstanding.acquire(window);
			long took = System.nanoTime() - start;
			assertThat(failures).as("failed publishes").isEmpty();
			return took;
		}

		void awaitAll(int count, long millis) throws InterruptedException {
			long end = System.currentTimeMillis() + millis;
			while (received.size() < count && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
		}

		/** @return from the first message received to the last one processed, ns */
		long consumed() {
			return last.get() - first.get();
		}

		void report(int count, long published) throws Exception {
			List<Long> sorted = new ArrayList<>(latencies);
			Collections.sort(sorted);
			long reconnects = reconnects() - reconnectsBefore;
			String line = String.format(
					"%d/%d received, published in %d ms (%.0f/s), consumed in %d ms (%.0f/s), latency p50 %d ms, p99 %d ms, max %d ms, reconnects %d",
					received.size(), count, ms(published), count * 1e9 / Math.max(1, published),
					ms(consumed()), received.size() * 1e9 / Math.max(1, consumed()), ms(percentile(sorted, 50)),
					ms(percentile(sorted, 99)), ms(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)), reconnects);
			LoadTest.this.report(line, "count", count, "received", received.size(), "publishedPerSecond", perSecond(count, published),
					"consumedPerSecond", perSecond(received.size(), consumed()), "p50Millis", millis(percentile(sorted, 50)), "p99Millis",
					millis(percentile(sorted, 99)), "maxMillis", millis(sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1)), "reconnects",
					reconnects);
		}

		void assertComplete(int count) throws Exception {
			assertThat(reconnects() - reconnectsBefore).as("reconnects: a blocked protocol thread loses the connection")
					.isZero();
			List<Long> seqs = new ArrayList<>();
			synchronized (received) {
				received.forEach(r -> seqs.add(r[0]));
			}
			assertThat(seqs).as("every message once, in order").hasSize(count);
			for (int i = 0; i < seqs.size(); i++) {
				if (seqs.get(i) != i) {
					throw new AssertionError("out of order or missing at " + i + ": " + seqs.get(i));
				}
			}
		}

		/** @return the messages the subscription's buffer dropped */
		long dropped() {
			for (SubscriptionDTO s : tck.service(MessageServiceRuntime.class).getRuntimeDTO().subscriptions) {
				if (channel.equals(s.channel.name)) {
					return s.droppedMessages;
				}
			}
			return 0;
		}

		private long reconnects() {
			return tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects;
		}

	}

	private static long ms(long nanos) {
		return TimeUnit.NANOSECONDS.toMillis(nanos);
	}

	private static long percentile(List<Long> sorted, int p) {
		if (sorted.isEmpty()) {
			return 0;
		}
		return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
	}

}
