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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContext;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContextBuilder;
import org.gecko.messaging.api.acknowledge.AcknowledgeType;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContext;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContextBuilder;
import org.gecko.messaging.api.runtime.ConnectionEvent;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.memory.InMemoryBroker;
import org.gecko.messaging.core.memory.InMemoryInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.pushstream.PushStreamProvider;

class InMemoryInstanceTest {

	private final List<InMemoryInstance> instances = new ArrayList<>();
	private String broker;

	@BeforeEach
	void setUp() {
		broker = "test-" + UUID.randomUUID();
	}

	@AfterEach
	void tearDown() {
		instances.forEach(InMemoryInstance::stop);
		InMemoryBroker.remove(broker);
	}

	private InMemoryInstance start(Map<String, Object> extra) throws Exception {
		Map<String, Object> props = new HashMap<>();
		props.put(MESSAGING_NAME_PROPERTY, "i" + instances.size());
		props.put("uri", "memory://" + broker);
		props.put("reconnectDelay", 20L);
		props.put("reconnectMaxDelay", 50L);
		props.put("replyTimeout", 2000L);
		props.putAll(extra);
		InMemoryInstance i = new InMemoryInstance(new MessagingConfiguration(props));
		instances.add(i);
		i.startStandalone();
		await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
		return i;
	}

	private InMemoryInstance start() throws Exception {
		return start(Map.of());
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

	private static Message text(InMemoryInstance i, String channel, String text) {
		return i.newBuilder().channel(channel).content(ByteBuffer.wrap(text.getBytes(UTF_8))).buildMessage();
	}

	private static String text(Message m) {
		return new String(SimpleMessage.bytes(m), UTF_8);
	}

	private static List<Message> collect(PushStream<Message> stream) {
		List<Message> received = new CopyOnWriteArrayList<>();
		stream.forEach(received::add);
		return received;
	}

	@Test
	void publishAndSubscribe() throws Exception {
		InMemoryInstance i = start();
		List<Message> received = collect(i.subscribe("a/b"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(i.newBuilder().channel("a/b").contentType("text/plain").header("h", 1).content(ByteBuffer.wrap("x".getBytes()))
				.buildMessage(), null).getValue();
		await(() -> received.size() == 1);
		Message m = received.get(0);
		assertThat(text(m)).isEqualTo("x");
		assertThat(m.getContext().getChannel()).isEqualTo("a/b");
		assertThat(m.getContext().getContentType()).isEqualTo("text/plain");
		assertThat(m.getContext().getHeaders()).containsEntry("h", 1);
		assertThat(m.payload().isReadOnly()).isTrue();
	}

	@Test
	void payloadIsCopiedAndIndependent() {
		ByteBuffer source = ByteBuffer.wrap("abc".getBytes(UTF_8));
		Message m = new SimpleMessageContextBuilder().channel("c").content(source).buildMessage();
		source.put(0, (byte) 'z');
		ByteBuffer first = m.payload();
		first.get();
		assertThat(text(m)).isEqualTo("abc");
		assertThat(m.payload().position()).isZero();
	}

	@Test
	void wildcardsAndClosingUnsubscribes() throws Exception {
		InMemoryInstance i = start();
		PushStream<Message> stream = i.subscribe("s/+/t");
		List<Message> received = collect(stream);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(text(i, "s/1/t", "1"), null).getValue();
		i.publish(text(i, "s/1/x", "no"), null).getValue();
		await(() -> received.size() == 1);
		stream.close();
		await(() -> i.getRuntimeDTO().subscriptions.length == 0);
		i.publish(text(i, "s/2/t", "2"), null).getValue();
		Thread.sleep(50);
		assertThat(received).hasSize(1);
	}

	@Test
	void subscriptionsSurviveReconnectAndAreRestoredBeforeTheEvent() throws Exception {
		InMemoryInstance i = start();
		List<Message> received = collect(i.subscribe("r"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		List<ConnectionEvent> events = new CopyOnWriteArrayList<>();
		List<Integer> subscriptionsAtReconnect = new CopyOnWriteArrayList<>();
		i.addConnectionListener(e -> {
			events.add(e);
			if (e.reconnect()) {
				subscriptionsAtReconnect.add(i.getRuntimeDTO().subscriptions[0].channel.connected ? 1 : 0);
			}
		});
		i.broker().dropConnections();
		await(() -> events.stream().anyMatch(ConnectionEvent::reconnect));
		assertThat(events).extracting(ConnectionEvent::state).containsSubsequence(ConnectionState.DISCONNECTED,
				ConnectionState.CONNECTED);
		assertThat(subscriptionsAtReconnect).containsExactly(1);
		assertThat(i.getRuntimeDTO().reconnects).isEqualTo(1);
		i.publish(text(i, "r", "after"), null).getValue();
		await(() -> received.size() == 1);
	}

	@Test
	void reconnectRetriesUntilTheBrokerIsBack() throws Exception {
		InMemoryInstance i = start();
		i.broker().setAvailable(false);
		await(() -> i.getConnectionState() == ConnectionState.DISCONNECTED);
		Thread.sleep(150); // several failed attempts
		assertThat(i.getConnectionState()).isEqualTo(ConnectionState.DISCONNECTED);
		Promise<Void> p = i.publish(text(i, "x", "y"), null);
		assertThat(p.getFailure()).isInstanceOf(MessagingException.class);
		i.broker().setAvailable(true);
		await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
	}

	@Test
	void aConnectionLostWhileRestoringKeepsTheSubscriptions() throws Exception {
		InMemoryInstance i = start();
		List<Message> first = collect(i.subscribe("restore/a"));
		List<Message> second = collect(i.subscribe("restore/b"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 2);
		List<ConnectionEvent> events = new CopyOnWriteArrayList<>();
		i.addConnectionListener(e -> {
			if (e.previousState() != null) {
				events.add(e);
			}
		});
		// the reconnect breaks at its first subscription, the protocol reports the loss later
		i.broker().dropOnNextSubscribe();
		i.broker().dropConnections();
		await(() -> events.stream().anyMatch(ConnectionEvent::reconnect));
		assertThat(i.getRuntimeDTO().subscriptions).as("no subscription ended").hasSize(2)
				.allSatisfy(d -> assertThat(d.channel.connected).isTrue());
		Thread.sleep(100); // a late loss report of the broken attempt changes nothing
		assertThat(events).as("the broken attempt was never announced").extracting(ConnectionEvent::state)
				.containsExactly(ConnectionState.DISCONNECTED, ConnectionState.CONNECTED);
		assertThat(i.getConnectionState()).isEqualTo(ConnectionState.CONNECTED);
		i.publish(text(i, "restore/a", "a"), null).getValue();
		i.publish(text(i, "restore/b", "b"), null).getValue();
		await(() -> first.size() == 1 && second.size() == 1);
	}

	@Test
	void givesUpAfterReconnectMaxAttempts() throws Exception {
		InMemoryInstance i = start(Map.of("reconnectMaxAttempts", 3, "reconnectDelay", 10L, "reconnectMaxDelay", 10L));
		CountDownLatch ended = new CountDownLatch(1);
		AtomicInteger failures = new AtomicInteger();
		i.subscribe("gone").onError(t -> failures.incrementAndGet()).onClose(ended::countDown).forEach(m -> {
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.broker().setAvailable(false);
		await(() -> i.getConnectionState() == ConnectionState.CLOSED);
		assertThat(ended.await(5, TimeUnit.SECONDS)).as("the subscription ended").isTrue();
		// a stream runs its close callback before its error callback
		await(() -> failures.get() == 1);
		assertThat(failures).hasValue(1);
		assertThat(i.getRuntimeDTO().subscriptions).isEmpty();
		i.broker().setAvailable(true);
		Thread.sleep(100);
		assertThat(i.getConnectionState()).as("no attempt after giving up").isEqualTo(ConnectionState.CLOSED);
		// a stream opened later cannot connect, as on a stopped instance
		assertThatThrownBy(() -> i.subscribe("late").forEach(m -> {
		})).rootCause().isInstanceOf(MessagingException.class).hasMessageContaining("closed");
	}

	@Test
	void stableAfterDecidesWhenTheBackoffStartsOver() throws Exception {
		// a connection that drops at once keeps backing off: the third drop of a just-made connection gives up
		InMemoryInstance i = start(Map.of("reconnectMaxAttempts", 3, "reconnectDelay", 10L, "reconnectMaxDelay", 10L,
				"reconnectStableAfter", 60_000L));
		for (int n = 0; n < 2; n++) {
			long before = i.getRuntimeDTO().reconnects;
			i.broker().dropConnections();
			await(() -> i.getRuntimeDTO().reconnects > before);
		}
		i.broker().dropConnections();
		await(() -> i.getConnectionState() == ConnectionState.CLOSED);
	}

	@Test
	void unsupportedFeaturesFail() throws Exception {
		Map<String, Object> props = new HashMap<>();
		props.put(MESSAGING_NAME_PROPERTY, "limited");
		props.put("uri", "memory://" + broker);
		AbstractMessagingInstance limited = new AbstractMessagingInstance("memory", new MessagingConfiguration(props),
				List.of(FEATURE_PUBLISH_SUBSCRIBE)) {
			@Override
			protected boolean doConnect(long timeoutMillis) {
				return false;
			}

			@Override
			protected void doDisconnect() {
			}

			@Override
			protected boolean isLinkUp() {
				return true;
			}

			@Override
			protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) {
				return promises.resolved(null);
			}

			@Override
			protected void doSubscribe(SubscriptionHandle handle) {
			}

			@Override
			protected void doUnsubscribe(SubscriptionHandle handle) {
			}
		};
		try {
			limited.startStandalone();
			await(() -> limited.getConnectionState() == ConnectionState.CONNECTED);
			MessageContext qos = limited.newBuilder().channel("c").extensionEntry(EXTENSION_QOS, 1).buildContext();
			assertThat(limited.publish(plain("c", "x"), qos).getFailure()).isInstanceOf(FeatureNotSupportedException.class);
			assertThatThrownBy(() -> limited.subscribe(qos)).isInstanceOf(FeatureNotSupportedException.class);
			MessageContext headers = limited.newBuilder().channel("c").header("h", "v").buildContext();
			assertThat(((FeatureNotSupportedException) limited.publish(plain("c", "x"), headers).getFailure())
					.getFeature()).isEqualTo(FEATURE_HEADERS);
			assertThat(limited.newBuilder().isAdaptable(AcknowledgeMessageContextBuilder.class)).isFalse();
			assertThatThrownBy(() -> limited.newBuilder().adapt(AcknowledgeMessageContextBuilder.class))
					.isInstanceOf(FeatureNotSupportedException.class);
			assertThat(limited.publish(plain("c", "plain"), null).getFailure()).isNull();
		} finally {
			limited.stop();
		}
	}

	/**
	 * A stream of responses and a session are their order. A protocol that keeps none does not
	 * offer them, whatever else it has, and the use is refused at once.
	 */
	@Test
	void withoutTheOrderOfTheProtocolNeitherStreamsOfResponsesNorSessionsAreOffered() {
		List<String> all = new ArrayList<>(InMemoryInstance.FEATURES);
		assertThat(features(all)).contains(FEATURE_ORDERED, FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SESSION);
		all.remove(FEATURE_ORDERED);
		assertThat(features(all)).contains(FEATURE_REPLY_TO, FEATURE_REPLY_TO_SUBSCRIPTION).doesNotContain(FEATURE_ORDERED,
				FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SESSION);
	}

	private Set<String> features(List<String> announced) {
		Map<String, Object> props = new HashMap<>();
		props.put(MESSAGING_NAME_PROPERTY, "features");
		props.put("uri", "memory://" + broker);
		AbstractMessagingInstance bare = new AbstractMessagingInstance("memory", new MessagingConfiguration(props), announced) {
			@Override
			protected boolean doConnect(long timeoutMillis) {
				return false;
			}

			@Override
			protected boolean isLinkUp() {
				return false;
			}

			@Override
			protected void doDisconnect() {
				// never connected
			}

			@Override
			protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) {
				return null;
			}

			@Override
			protected void doSubscribe(SubscriptionHandle handle) {
				// never connected
			}

			@Override
			protected void doUnsubscribe(SubscriptionHandle handle) {
				// never connected
			}
		};
		try {
			return bare.getFeatures().asSet();
		} finally {
			bare.stop();
		}
	}

	/** An instance with a window per subscription, as AMQP's prefetch, and nothing behind it. */
	private AbstractMessagingInstance windowed(Map<String, Object> extra, boolean perSubscription) {
		Map<String, Object> props = new HashMap<>();
		props.put(MESSAGING_NAME_PROPERTY, "windowed");
		props.put("uri", "memory://" + broker);
		props.putAll(extra);
		return new AbstractMessagingInstance("memory", new MessagingConfiguration(props), List.of(FEATURE_PUBLISH_SUBSCRIBE)) {
			private final int window = receiveWindow("prefetch", 100);

			@Override
			protected int receiveWindow() {
				return window;
			}

			@Override
			protected boolean receiveWindowPerSubscription() {
				return perSubscription;
			}

			@Override
			protected long maxMessageSize() {
				return 1 << 20;
			}

			@Override
			protected boolean doConnect(long timeoutMillis) {
				return false;
			}

			@Override
			protected void doDisconnect() {
			}

			@Override
			protected boolean isLinkUp() {
				return true;
			}

			@Override
			protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) {
				return promises.resolved(null);
			}

			@Override
			protected void doSubscribe(SubscriptionHandle handle) {
			}

			@Override
			protected void doUnsubscribe(SubscriptionHandle handle) {
			}
		};
	}

	@Test
	void theReceiveWindowFollowsTheBuffer() throws Exception {
		AbstractMessagingInstance i = windowed(Map.of("bufferSize", 40L, "prefetch", 100L), true);
		try {
			i.startStandalone();
			await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
			assertThat(i.getRuntimeDTO().receiveWindow).as("lowered to bufferSize").isEqualTo(40);
			i.subscribe(i.newBuilder().channel("small").extensionEntry(EXTENSION_BUFFER_SIZE, 5).buildContext()).forEach(m -> {
			});
			i.subscribe("default").forEach(m -> {
			});
			await(() -> i.getRuntimeDTO().subscriptions.length == 2);
			assertThat(i.getRuntimeDTO().subscriptions).extracting(d -> d.channel.name + "=" + d.receiveWindow)
					.containsExactlyInAnyOrder("small=5", "default=40");
		} finally {
			i.stop();
		}
	}

	/** Bytes that are bounded without a window: the broker stops before a buffer is full by its bytes. */
	@Test
	void aWindowThatIsNotConfiguredFollowsConfiguredBufferBytes() throws Exception {
		// messages of up to 1 MiB (the protocol of this instance)
		Map<Map<String, Object>, Integer> expected = new LinkedHashMap<>();
		expected.put(Map.of("bufferBytes", 4L << 20), 4);
		expected.put(Map.of("bufferBytes", 100L), 1);
		expected.put(Map.of("bufferBytes", 4L << 20, "prefetch", 30L), 30);
		// an upper bound for messages alone lowers nothing
		expected.put(Map.of("maxMessageSize", 1L << 20), 100);
		expected.put(Map.of(), 100);
		for (Map.Entry<Map<String, Object>, Integer> e : expected.entrySet()) {
			AbstractMessagingInstance i = windowed(e.getKey(), false);
			try {
				i.startStandalone();
				await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
				assertThat(i.getRuntimeDTO().receiveWindow).as("%s", e.getKey()).isEqualTo(e.getValue());
			} finally {
				i.stop();
			}
		}
	}

	@Test
	void aWindowPerConnectionIsNotLoweredBySubscriptions() throws Exception {
		AbstractMessagingInstance i = windowed(Map.of("prefetch", 30L), false);
		try {
			i.startStandalone();
			await(() -> i.getConnectionState() == ConnectionState.CONNECTED);
			assertThat(i.getRuntimeDTO().receiveWindow).as("below bufferSize, unchanged").isEqualTo(30);
			i.subscribe(i.newBuilder().channel("small").extensionEntry(EXTENSION_BUFFER_SIZE, 5).buildContext()).forEach(m -> {
			});
			await(() -> i.getRuntimeDTO().subscriptions.length == 1);
			assertThat(i.getRuntimeDTO().subscriptions[0].receiveWindow).as("the connection's, warned about").isEqualTo(30);
		} finally {
			i.stop();
		}
	}

	@Test
	void noWindowWithoutFlowControl() throws Exception {
		InMemoryInstance i = start();
		i.subscribe("c").forEach(m -> {
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		assertThat(i.getRuntimeDTO().receiveWindow).isZero();
		assertThat(i.getRuntimeDTO().subscriptions[0].receiveWindow).isZero();
	}

	private static Message plain(String channel, String text) {
		return new SimpleMessageContextBuilder().channel(channel).content(ByteBuffer.wrap(text.getBytes(UTF_8))).buildMessage();
	}

	@Test
	void acknowledgeFilterRejectsBeforeTheStream() throws Exception {
		InMemoryInstance i = start();
		List<Message> rejected = new CopyOnWriteArrayList<>();
		List<Message> acked = new CopyOnWriteArrayList<>();
		MessageContext ctx = i.newBuilder().channel("ack").adapt(AcknowledgeMessageContextBuilder.class)
				.acknowledgeFilter(m -> text(m).startsWith("ok")).postAcknowledge(acked::add).postReject(rejected::add)
				.messageContextBuilder().buildContext();
		List<Message> received = collect(i.subscribe(ctx));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(text(i, "ack", "ok-1"), null).getValue();
		i.publish(text(i, "ack", "bad"), null).getValue();
		i.publish(text(i, "ack", "ok-2"), null).getValue();
		await(() -> received.size() == 2 && rejected.size() == 1);
		assertThat(received).extracting(InMemoryInstanceTest::text).containsExactly("ok-1", "ok-2");
		assertThat(acked).hasSize(2);
		assertThat(((AcknowledgeMessageContext) received.get(0).getContext()).getAcknowledgeState())
				.isEqualTo(AcknowledgeType.ACKNOWLEDGED);
	}

	@Test
	void anInstanceWithCloudEventsTakesCloudEventsOnlyByDefault() throws Exception {
		InMemoryInstance plainSender = start();
		for (String mode : new String[] { "structured", "binary" }) {
			InMemoryInstance strict = start(Map.of("cloudEvents", mode));
			List<Message> received = collect(strict.subscribe("ce/" + mode));
			await(() -> strict.getRuntimeDTO().subscriptions.length == 1);
			plainSender.publish(text(plainSender, "ce/" + mode, "{\"temp\": 21}"), null).getValue();
			await(() -> strict.getRuntimeDTO().subscriptions[0].droppedMessages == 1);
			// a CloudEvent on the same channel still arrives, so the plain one was dropped, not late
			strict.publish(text(strict, "ce/" + mode, "event"), null).getValue();
			await(() -> received.size() == 1);
			assertThat(received.get(0).getContext()).as(mode).isInstanceOf(CloudEventMessageContext.class);
			assertThat(text(received.get(0))).isEqualTo("event");
		}
	}

	@Test
	void acceptPlainDeliversPlainMessagesUnchanged() throws Exception {
		InMemoryInstance plainSender = start();
		InMemoryInstance tolerant = start(Map.of("cloudEvents", "structured", "cloudEvents.acceptPlain", true));
		List<Message> received = collect(tolerant.subscribe("ce/tolerant"));
		await(() -> tolerant.getRuntimeDTO().subscriptions.length == 1);
		plainSender.publish(text(plainSender, "ce/tolerant", "{\"temp\": 21}"), null).getValue();
		await(() -> received.size() == 1);
		assertThat(received.get(0).getContext()).as("nothing made up for it").isNotInstanceOf(CloudEventMessageContext.class);
		assertThat(text(received.get(0))).isEqualTo("{\"temp\": 21}");
		assertThat(tolerant.getRuntimeDTO().subscriptions[0].droppedMessages).isZero();
	}

	@Test
	void anExpiredRetainedMessageReachesNoLateSubscriber() throws Exception {
		InMemoryInstance i = start();
		MessageContext shortLived = i.newBuilder().channel("kept/short").extensionEntry(EXTENSION_RETAIN, true)
				.extensionEntry(EXTENSION_TIME_TO_LIVE, 50L).buildContext();
		MessageContext lasting = i.newBuilder().channel("kept/long").extensionEntry(EXTENSION_RETAIN, true).buildContext();
		i.publish(text(i, "kept/short", "gone"), shortLived).getValue();
		i.publish(text(i, "kept/long", "here"), lasting).getValue();
		Thread.sleep(150);
		List<Message> late = collect(i.subscribe("kept/#"));
		await(() -> late.size() >= 1);
		Thread.sleep(200);
		assertThat(late).extracting(InMemoryInstanceTest::text).containsExactly("here");
	}

	@Test
	void aFailingDecisionRejectsWithoutRequeue() throws Exception {
		InMemoryInstance i = start();
		AtomicInteger calls = new AtomicInteger();
		MessageContext ctx = i.newBuilder().channel("poison").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.adapt(AcknowledgeMessageContextBuilder.class).requeueOnReject(true).acknowledgeFilter(m -> {
					calls.incrementAndGet();
					throw new IllegalStateException("cannot decide");
				}).messageContextBuilder().buildContext();
		i.subscribe(ctx).forEach(m -> {
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(i.newBuilder().channel("poison").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.content(ByteBuffer.wrap("x".getBytes(UTF_8))).buildMessage(), null).getValue();
		await(() -> calls.get() >= 1);
		Thread.sleep(300);
		assertThat(calls.get()).as("not re-queued into a loop").isEqualTo(1);
	}

	@Test
	void manualAcknowledgeWithRequeue() throws Exception {
		InMemoryInstance i = start();
		MessageContext ctx = i.newBuilder().channel("jobs").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.adapt(AcknowledgeMessageContextBuilder.class).manualAcknowledge().requeueOnReject(true).messageContextBuilder()
				.buildContext();
		List<String> seen = new CopyOnWriteArrayList<>();
		CountDownLatch done = new CountDownLatch(1);
		i.subscribe(ctx).forEach(m -> {
			AcknowledgeMessageContext ack = (AcknowledgeMessageContext) m.getContext();
			seen.add(text(m));
			if (seen.size() == 1) {
				assertThat(ack.getAcknowledgeHandler().reject()).isTrue();
				assertThat(ack.getAcknowledgeHandler().acknowledge()).isFalse();
			} else {
				ack.getAcknowledgeHandler().acknowledge();
				done.countDown();
			}
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(i.newBuilder().channel("jobs").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.content(ByteBuffer.wrap("job".getBytes(UTF_8))).buildMessage(), null).getValue();
		assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(seen).containsExactly("job", "job");
	}

	@Test
	void queueDeliversToOneSubscriber() throws Exception {
		InMemoryInstance i = start();
		MessageContext q = i.newBuilder().channel("work").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext();
		List<Message> a = collect(i.subscribe(q));
		List<Message> b = collect(i.subscribe(q));
		await(() -> i.getRuntimeDTO().subscriptions.length == 2);
		for (int n = 0; n < 10; n++) {
			i.publish(i.newBuilder().withContext(q).content(ByteBuffer.wrap(("" + n).getBytes())).buildMessage(), null).getValue();
		}
		await(() -> a.size() + b.size() == 10);
		assertThat(a).isNotEmpty();
		assertThat(b).isNotEmpty();
	}

	/** As on AMQP: it was dropped, although the publish had succeeded. */
	@Test
	void aQueueKeepsWhatNobodyReceivesYet() throws Exception {
		InMemoryInstance i = start();
		MessageContext q = i.newBuilder().channel("later").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext();
		for (int n = 0; n < 5; n++) {
			i.publish(i.newBuilder().withContext(q).content(ByteBuffer.wrap(("" + n).getBytes(UTF_8))).buildMessage(), null).getValue();
		}
		MessageContext brief = i.newBuilder().withContext(q).extensionEntry(EXTENSION_TIME_TO_LIVE, 1L).buildContext();
		i.publish(i.newBuilder().withContext(brief).content(ByteBuffer.wrap("expired".getBytes(UTF_8))).buildMessage(), null).getValue();
		Thread.sleep(50);

		List<Message> late = collect(i.subscribe(q));
		await(() -> late.size() == 5);
		i.publish(i.newBuilder().withContext(q).content(ByteBuffer.wrap("5".getBytes(UTF_8))).buildMessage(), null).getValue();
		await(() -> late.size() >= 6);

		assertThat(late).extracting(InMemoryInstanceTest::text).containsExactly("0", "1", "2", "3", "4", "5");
	}

	/** A queue nobody receives from, and a subscriber that stalls the broker, held messages without end. */
	/** The one thread of the broker waited in the full buffer of one subscriber, and nobody got anything. */
	@Test
	void aStalledSubscriberHoldsUpNoOtherInstance() throws Exception {
		InMemoryInstance stalled = start(Map.of("bufferSize", 1, "queuePolicy", "BLOCK"));
		InMemoryInstance bystander = start();
		CountDownLatch release = new CountDownLatch(1);
		List<String> slow = new CopyOnWriteArrayList<>();
		stalled.subscribe("t/#").forEach(m -> {
			awaitQuietly(release);
			slow.add(text(m));
		});
		List<Message> all = collect(bystander.subscribe("t/#"));
		List<Message> work = collect(bystander.subscribe(bystander.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext()));
		List<String> sent = IntStream.range(0, 50).mapToObj(n -> "m" + n).toList();
		for (String m : sent) {
			bystander.publish(text(bystander, "t/a", m), null).getValue();
		}
		bystander.publish(bystander.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildMessage(), null)
				.getValue();

		await(() -> all.size() == 50 && work.size() == 1);
		assertThat(all).extracting(InMemoryInstanceTest::text).containsExactlyElementsOf(sent);
		assertThat(slow).isEmpty();

		release.countDown();
		await(() -> slow.size() == 50);
		assertThat(slow).as("late, but all and in order").containsExactlyElementsOf(sent);
	}

	/** What the broker has for a queue receiver that goes is delivered to another one. */
	@Test
	void whatWaitsForAStalledQueueReceiverGoesToAnotherWhenItLeaves() throws Exception {
		InMemoryInstance stalled = start(Map.of("bufferSize", 1, "queuePolicy", "BLOCK"));
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger taken = new AtomicInteger();
		stalled.subscribe(stalled.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext()).forEach(m -> {
			taken.incrementAndGet();
			awaitQuietly(release);
		});
		InMemoryInstance other = start();
		for (int n = 0; n < 20; n++) {
			other.publish(other.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
					.content(ByteBuffer.wrap(("m" + n).getBytes(UTF_8))).buildMessage(), null).getValue();
		}
		await(() -> taken.get() == 1);
		List<Message> rest = collect(other.subscribe(other.newBuilder().channel("q").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext()));
		stalled.stop();
		release.countDown();
		// the one in the handler of the instance that stopped may count as taken or come again
		await(() -> rest.stream().map(InMemoryInstanceTest::text).distinct().count() >= 19);
	}

	@Test
	void whatWaitsInTheBrokerIsBounded() throws Exception {
		InMemoryInstance i = start(Map.of("bufferSize", 1, "queuePolicy", "BLOCK"));
		ByteBuffer mib = ByteBuffer.allocate(1024 * 1024);
		MessageContext q = i.newBuilder().channel("nobody").extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE).buildContext();
		assertThat(publishesUntilRefused(i, () -> i.newBuilder().withContext(q).content(mib.duplicate()).buildMessage()))
				.as("MiB in the queue").isBetween(60, 130);

		CountDownLatch release = new CountDownLatch(1);
		i.subscribe("stalled").forEach(m -> {
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		try {
			assertThat(publishesUntilRefused(i, () -> i.newBuilder().channel("stalled").content(mib.duplicate()).buildMessage()))
					.as("MiB waiting for the subscriber").isBetween(60, 70);
		} finally {
			release.countDown();
		}
		// and goes on afterwards
		List<Message> after = collect(i.subscribe("after"));
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (after.isEmpty() && System.nanoTime() < end) {
			i.publish(text(i, "after", "x"), null).getFailure();
			Thread.sleep(10);
		}
		assertThat(after).as("delivered again").isNotEmpty();
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static int publishesUntilRefused(InMemoryInstance i, Supplier<Message> message) throws Exception {
		for (int n = 0; n < 300; n++) {
			if (i.publish(message.get(), null).getFailure() != null) {
				return n;
			}
		}
		return 300;
	}

	@Test
	void topicsMatchLevelByLevel() {
		for (String s : new String[] { "a|a", "a/b|a/b", "+|a", "+/b|a/b", "a/+|a/b", "a/+|a/", "#|a/b", "a/#|a/b/c", "a/#|a", "+/+|/a", "/|/",
				"a//b|a//b", "+/#|a" }) {
			assertThat(InMemoryBroker.matches(s.split("\\|")[0], s.split("\\|")[1])).as(s).isTrue();
		}
		for (String s : new String[] { "a|b", "a|ab", "ab|a", "a|a/b", "a/b|a", "+|a/b", "a/+|a", "a/+|a/b/c", "a/#|b/c", "a/|a", "a|a/", "a+|ab" }) {
			assertThat(InMemoryBroker.matches(s.split("\\|")[0], s.split("\\|")[1])).as(s).isFalse();
		}
	}

	@Test
	void replyToWithGeneratedCorrelationAndChannel() throws Exception {
		InMemoryInstance i = start();
		i.subscribe("service").forEach(request -> {
			MessageContext rc = request.getContext();
			Message response = i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
					.content(ByteBuffer.wrap((text(request) + "-pong").getBytes(UTF_8))).buildMessage();
			i.publish(response, null);
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		Message response = i.replyToPublisher().publishWithReply(text(i, "service", "ping")).getValue();
		assertThat(text(response)).isEqualTo("ping-pong");
		// the shared reply channel is internal and not listed
		assertThat(i.getRuntimeDTO().subscriptions).hasSize(1);
		Message second = i.replyToPublisher().publishWithReply(text(i, "service", "again")).getValue();
		assertThat(text(second)).isEqualTo("again-pong");
	}

	@Test
	void stopRightAfterAReplyDoesNotFail() throws Exception {
		// stop() fails the exchanges still pending; one whose response just arrived must not be
		// failed a second time (the dispatcher resolves before it removes the exchange)
		for (int n = 0; n < 200; n++) {
			InMemoryInstance i = start();
			i.subscribe("service").forEach(request -> {
				MessageContext rc = request.getContext();
				i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
						.content(ByteBuffer.wrap("pong".getBytes(UTF_8))).buildMessage(), null);
			});
			await(() -> i.getRuntimeDTO().subscriptions.length == 1);
			assertThat(text(i.replyToPublisher().publishWithReply(text(i, "service", "ping")).getValue())).isEqualTo("pong");
			i.stop();
			instances.remove(i);
		}
	}

	@Test
	void duplicateResponseIsIgnored() throws Exception {
		InMemoryInstance i = start();
		i.subscribe("service").forEach(request -> {
			MessageContext rc = request.getContext();
			for (String answer : List.of("first", "second")) {
				i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
						.content(ByteBuffer.wrap(answer.getBytes(UTF_8))).buildMessage(), null);
			}
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		assertThat(text(i.replyToPublisher().publishWithReply(text(i, "service", "ping")).getValue())).isEqualTo("first");
	}

	@Test
	void replyToTimesOut() throws Exception {
		InMemoryInstance i = start();
		MessageContext ctx = i.newBuilder().channel("nobody").extensionEntry(EXTENSION_REPLY_TIMEOUT, 100L).buildContext();
		Promise<Message> p = i.replyToPublisher().publishWithReply(text(i, "nobody", "hello"), ctx);
		assertThat(p.getFailure()).isInstanceOf(TimeoutException.class);
	}

	@Test
	void replyToWithOwnChannelUnsubscribesAfterwards() throws Exception {
		InMemoryInstance i = start();
		i.subscribe("svc").forEach(request -> i.publish(i.newBuilder().channel(request.getContext().getReplyToChannel())
				.correlationId(request.getContext().getCorrelationId()).content(ByteBuffer.wrap("r".getBytes())).buildMessage(), null));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		MessageContext ctx = i.newBuilder().channel("svc").replyTo("my/replies").correlationId("c-1").buildContext();
		assertThat(text(i.replyToPublisher().publishWithReply(text(i, "svc", "q"), ctx).getValue())).isEqualTo("r");
		assertThat(i.getRuntimeDTO().subscriptions).hasSize(1);
	}

	@Test
	void replyToManyEndsWithTheCompleteHeader() throws Exception {
		InMemoryInstance i = start();
		i.subscribe("count").forEach(request -> {
			MessageContext rc = request.getContext();
			for (int n = 1; n <= 3; n++) {
				i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
						.content(ByteBuffer.wrap(("" + n).getBytes())).buildMessage(), null);
			}
			i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
					.header(HEADER_REPLY_COMPLETE, true).buildMessage(), null);
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		List<String> responses = Collections.synchronizedList(new ArrayList<>());
		Promise<Void> done = i.replyToPublisher().publishWithReplyMany(text(i, "count", "go")).map(InMemoryInstanceTest::text)
				.forEach(responses::add);
		done.getValue();
		assertThat(responses).containsExactly("1", "2", "3");
	}

	@Test
	void cloudEventsStructured() throws Exception {
		InMemoryInstance i = start(Map.of("cloudEvents", "structured"));
		assertThat(i.getFeatures().has(FEATURE_CLOUD_EVENTS)).isTrue();
		List<Message> received = collect(i.subscribe("ce"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		Message m = i.newBuilder().channel("ce").contentType("application/json").header("tenant", "a").correlationId("c")
				.content(ByteBuffer.wrap("{\"v\":1}".getBytes(UTF_8))).adapt(CloudEventMessageContextBuilder.class).type("t.x")
				.source("/s").subject("sub").messageContextBuilder().buildMessage();
		i.publish(m, null).getValue();
		await(() -> received.size() == 1);
		Message r = received.get(0);
		assertThat(r.getContext()).isInstanceOf(CloudEventMessageContext.class);
		CloudEventMessageContext ce = (CloudEventMessageContext) r.getContext();
		assertThat(ce.getCloudEvent().getType()).isEqualTo("t.x");
		assertThat(ce.getCloudEvent().getSubject()).isEqualTo("sub");
		assertThat(ce.getContentType()).isEqualTo("application/json");
		assertThat(ce.getCorrelationId()).isEqualTo("c");
		assertThat(ce.getHeaders()).containsEntry("tenant", "a");
		assertThat(text(r)).isEqualTo("{\"v\":1}");
	}

	@Test
	void cloudEventsBinaryWrapsPlainMessages() throws Exception {
		InMemoryInstance i = start(Map.of("cloudEvents", "binary", "cloudEvents.source", "/me"));
		List<Message> received = collect(i.subscribe("ce"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(i.newBuilder().channel("ce").header("k", "v").content(ByteBuffer.wrap(new byte[] { 1, 2 })).buildMessage(), null)
				.getValue();
		await(() -> received.size() == 1);
		CloudEventMessageContext ce = (CloudEventMessageContext) received.get(0).getContext();
		assertThat(ce.getCloudEvent().getSource()).isEqualTo("/me");
		assertThat(ce.getCloudEvent().getExtensions()).containsEntry("k", "v");
		assertThat(SimpleMessage.bytes(received.get(0))).containsExactly(1, 2);
	}

	@Test
	void defaultContextFromConfiguration() throws Exception {
		InMemoryInstance i = start(Map.of("context.channel", "configured", "context.contentType", "text/plain"));
		List<Message> received = collect(i.subscribe((MessageContext) null));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.publish(new SimpleMessageContextBuilder().content(ByteBuffer.wrap("d".getBytes())).buildMessage(), null).getValue();
		await(() -> received.size() == 1);
		assertThat(received.get(0).getContext().getChannel()).isEqualTo("configured");
	}

	@Test
	void stopClosesStreamsAndThreads() throws Exception {
		InMemoryInstance i = start();
		PushStream<Message> stream = i.subscribe("x");
		Promise<Long> end = stream.count();
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		i.stop();
		assertThat(end.getValue()).isZero();
		assertThat(i.getConnectionState()).isEqualTo(ConnectionState.CLOSED);
		assertThat(i.broker().connectionCount()).isZero();
	}

	@Test
	void discardOldestRejectsAndCountsWhatItDiscards() throws Exception {
		InMemoryInstance i = start(Map.of("queuePolicy", "DISCARD_OLDEST", "bufferSize", 1L));
		List<Message> rejected = new CopyOnWriteArrayList<>();
		MessageContext ctx = i.newBuilder().channel("slow").adapt(AcknowledgeMessageContextBuilder.class).manualAcknowledge()
				.postReject(rejected::add).messageContextBuilder().buildContext();
		CountDownLatch release = new CountDownLatch(1);
		List<String> handled = new CopyOnWriteArrayList<>();
		i.subscribe(ctx).forEach(m -> {
			try {
				release.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			handled.add(text(m));
			((AcknowledgeMessageContext) m.getContext()).getAcknowledgeHandler().acknowledge();
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		for (int n = 0; n < 6; n++) {
			i.publish(text(i, "slow", "m" + n), null).getValue();
		}
		// at most one in the handler and one in the buffer of one place: the others are discarded
		await(() -> rejected.size() >= 4);
		assertThat(i.getRuntimeDTO().subscriptions[0].droppedMessages).isEqualTo(rejected.size());
		assertThat(rejected).allSatisfy(
				m -> assertThat(((AcknowledgeMessageContext) m.getContext()).getAcknowledgeState()).isEqualTo(AcknowledgeType.REJECTED));
		release.countDown();
		await(() -> handled.size() + rejected.size() == 6);
		assertThat(handled).as("the newest is kept").contains("m5");
	}

	@Test
	void aDeliveryBlockedOnAFullBufferEndsWhenTheStreamCloses() throws Exception {
		// the broker delivers on one thread, as a protocol does: a delivery left blocked would
		// hold up every other subscription of the instance
		InMemoryInstance i = start();
		MessageContext ctx = i.newBuilder().channel("slow").extensionEntry(EXTENSION_BUFFER_SIZE, 2)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "block").buildContext();
		CountDownLatch never = new CountDownLatch(1);
		PushStream<Message> slow = i.subscribe(ctx);
		slow.forEach(m -> {
			try {
				never.await(30, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		List<Message> other = collect(i.subscribe("other"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 2);
		for (int n = 0; n < 6; n++) {
			i.publish(text(i, "slow", "m" + n), null).getValue();
		}
		await(() -> i.getRuntimeDTO().subscriptions[0].bufferedMessages == 2
				|| i.getRuntimeDTO().subscriptions[1].bufferedMessages == 2);
		slow.close();
		i.publish(text(i, "other", "x"), null).getValue();
		await(() -> other.size() == 1);
		never.countDown();
	}

	/** Answers each request on "many" with the given number of responses, then the end marker. */
	private static void respondMany(InMemoryInstance i, int count, long pauseBeforeEnd) {
		i.subscribe("many").forEach(request -> {
			MessageContext rc = request.getContext();
			for (int n = 0; n < count; n++) {
				i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
						.content(ByteBuffer.wrap(("" + n).getBytes())).buildMessage(), null);
			}
			if (pauseBeforeEnd > 0) {
				sleep(pauseBeforeEnd);
			}
			i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
					.header(HEADER_REPLY_COMPLETE, true).buildMessage(), null);
		});
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Test
	void aSlowConsumerOfResponsesThrottlesInsteadOfFailing() throws Exception {
		InMemoryInstance i = start();
		respondMany(i, 200, 0);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		MessageContext ctx = i.newBuilder().channel("many").extensionEntry(EXTENSION_BUFFER_SIZE, 4)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "block").buildContext();
		List<String> responses = Collections.synchronizedList(new ArrayList<>());
		Promise<Void> done = i.replyToPublisher().publishWithReplyMany(text(i, "many", "go"), ctx).map(InMemoryInstanceTest::text)
				.forEach(r -> {
					sleep(1);
					responses.add(r);
				});
		done.getValue();
		assertThat(done.getFailure()).isNull();
		assertThat(responses).containsExactlyElementsOf(IntStream.range(0, 200).mapToObj(String::valueOf).toList());
		// the stream leaves the instance when it has closed, which its promise does not wait for
		await(() -> i.getRuntimeDTO().replyStreams.length == 0);
	}

	@Test
	void theReplyTimeoutDoesNotRunWhileTheConsumerIsBehind() throws Exception {
		// replyTimeout 2000: the end comes 2500 ms after the responses, while the consumer still
		// works through them
		InMemoryInstance i = start();
		respondMany(i, 10, 2500);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		List<String> responses = Collections.synchronizedList(new ArrayList<>());
		Promise<Void> done = i.replyToPublisher().publishWithReplyMany(text(i, "many", "go")).map(InMemoryInstanceTest::text)
				.forEach(r -> {
					sleep(300);
					responses.add(r);
				});
		done.getValue();
		assertThat(done.getFailure()).isNull();
		assertThat(responses).hasSize(10);
	}

	@Test
	void aStalledResponseStreamHoldsUpNoOtherRequest() throws Exception {
		// the buffer is larger than what arrives, as a buffer at least the broker window is
		InMemoryInstance i = start();
		respondMany(i, 20, 0);
		i.subscribe("single").forEach(request -> {
			MessageContext rc = request.getContext();
			i.publish(i.newBuilder().channel(rc.getReplyToChannel()).correlationId(rc.getCorrelationId())
					.content(ByteBuffer.wrap("pong".getBytes())).buildMessage(), null);
		});
		await(() -> i.getRuntimeDTO().subscriptions.length == 2);
		MessageContext ctx = i.newBuilder().channel("many").extensionEntry(EXTENSION_BUFFER_SIZE, 50).buildContext();
		CountDownLatch stalled = new CountDownLatch(1);
		PushStream<Message> slow = i.replyToPublisher().publishWithReplyMany(text(i, "many", "go"), ctx);
		slow.forEach(m -> {
			try {
				stalled.await(30, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		// one in the consumer, the rest buffered
		await(() -> i.getRuntimeDTO().replyStreams.length == 1 && i.getRuntimeDTO().replyStreams[0].bufferedMessages == 19);
		var dto = i.getRuntimeDTO().replyStreams[0];
		assertThat(dto.bufferSize).isEqualTo(50);
		assertThat(dto.receivedMessages).isEqualTo(20);
		assertThat(dto.channel.name).isNotNull();
		assertThat(text(i.replyToPublisher().publishWithReply(text(i, "single", "ping")).getValue())).isEqualTo("pong");
		slow.close();
		await(() -> i.getRuntimeDTO().replyStreams.length == 0);
		stalled.countDown();
	}

	@Test
	void stoppingFailsAResponseStreamBlockedOnItsBuffer() throws Exception {
		InMemoryInstance i = start();
		respondMany(i, 20, 0);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		MessageContext ctx = i.newBuilder().channel("many").extensionEntry(EXTENSION_BUFFER_SIZE, 2)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "block").buildContext();
		CountDownLatch stalled = new CountDownLatch(1);
		Promise<Void> done = i.replyToPublisher().publishWithReplyMany(text(i, "many", "go"), ctx).forEach(m -> {
			try {
				stalled.await(2, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		await(() -> i.getRuntimeDTO().replyStreams.length == 1 && i.getRuntimeDTO().replyStreams[0].bufferedMessages == 2);
		// the delivery blocked on the full buffer does not hold up the stop
		i.stop();
		stalled.countDown();
		await(done::isDone);
		assertThat(done.getFailure()).isInstanceOf(MessagingException.class);
	}

	@Test
	void invalidBufferSettingsOfAResponseStreamFailAtOnce() throws Exception {
		InMemoryInstance i = start();
		MessageContext ctx = i.newBuilder().channel("many").extensionEntry(EXTENSION_QUEUE_POLICY, "nonsense").buildContext();
		assertThatThrownBy(() -> i.replyToPublisher().publishWithReplyMany(text(i, "many", "go"), ctx))
				.isInstanceOf(MessagingException.class);
	}

	/** A subscriber blocked until released, recording what it handles. */
	private static final class Gate {
		final CountDownLatch release = new CountDownLatch(1);
		final List<String> handled = new CopyOnWriteArrayList<>();

		void handle(Message m) {
			try {
				release.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			handled.add(text(m));
		}
	}

	@Test
	void aSubscriptionHasItsOwnBufferAndQueuePolicy() throws Exception {
		// the instance blocks; this subscription keeps the latest two and counts the rest
		InMemoryInstance i = start(Map.of("bufferSize", 64L));
		MessageContext ctx = i.newBuilder().channel("own").extensionEntry(EXTENSION_BUFFER_SIZE, 2)
				.extensionEntry(EXTENSION_QUEUE_POLICY, "discard_oldest").buildContext();
		Gate gate = new Gate();
		i.subscribe(ctx).forEach(gate::handle);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		for (int n = 0; n < 10; n++) {
			i.publish(text(i, "own", "m" + n), null).getValue();
		}
		await(() -> i.getRuntimeDTO().subscriptions[0].droppedMessages >= 7);
		var dto = i.getRuntimeDTO().subscriptions[0];
		assertThat(dto.bufferSize).isEqualTo(2);
		assertThat(dto.bufferedMessages).isLessThanOrEqualTo(2);
		gate.release.countDown();
		await(() -> gate.handled.contains("m9"));
	}

	@Test
	void theBufferIsBoundedInBytes() throws Exception {
		InMemoryInstance i = start(Map.of("queuePolicy", "DISCARD_OLDEST"));
		MessageContext ctx = i.newBuilder().channel("bytes").extensionEntry(EXTENSION_BUFFER_BYTES, 3000L).buildContext();
		Gate gate = new Gate();
		i.subscribe(ctx).forEach(gate::handle);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		for (int n = 0; n < 10; n++) {
			byte[] payload = new byte[1000];
			payload[0] = (byte) n;
			i.publish(i.newBuilder().channel("bytes").content(ByteBuffer.wrap(payload)).buildMessage(), null).getValue();
		}
		// one in the handler, at most three of 1000 bytes in the buffer
		await(() -> i.getRuntimeDTO().subscriptions[0].droppedMessages >= 6);
		var dto = i.getRuntimeDTO().subscriptions[0];
		assertThat(dto.bufferBytes).isEqualTo(3000);
		assertThat(dto.bufferedBytes).isLessThanOrEqualTo(3000);
		gate.release.countDown();
	}

	@Test
	void theHeadersOfAMessageCountAgainstTheBytesOfTheBuffer() throws Exception {
		InMemoryInstance i = start(Map.of("queuePolicy", "DISCARD_OLDEST"));
		MessageContext ctx = i.newBuilder().channel("headers").extensionEntry(EXTENSION_BUFFER_BYTES, 3000L).buildContext();
		Gate gate = new Gate();
		i.subscribe(ctx).forEach(gate::handle);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		String large = "x".repeat(1000);
		for (int n = 0; n < 10; n++) {
			// no payload, all in a header
			i.publish(i.newBuilder().channel("headers").header("h", large).content(ByteBuffer.allocate(0)).buildMessage(), null)
					.getValue();
		}
		await(() -> i.getRuntimeDTO().subscriptions[0].droppedMessages >= 6);
		assertThat(i.getRuntimeDTO().subscriptions[0].bufferedBytes).isBetween(1L, 3000L);
		gate.release.countDown();
	}

	@Test
	void discardOldestDiscardsWholeGroups() throws Exception {
		InMemoryInstance i = start(Map.of("queuePolicy", "DISCARD_OLDEST"));
		MessageContext ctx = i.newBuilder().channel("video").extensionEntry(EXTENSION_BUFFER_SIZE, 4)
				.extensionEntry(EXTENSION_GROUP_HEADER, "keyframe").buildContext();
		Gate gate = new Gate();
		i.subscribe(ctx).forEach(gate::handle);
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		// frames: K0 P1 P2 | K3 P4 P5 | K6 P7 ...; the first one waits in the handler
		for (int n = 0; n < 9; n++) {
			boolean key = n % 3 == 0;
			i.publish(i.newBuilder().channel("video").header("keyframe", key).content(ByteBuffer.wrap(((key ? "K" : "P") + n).getBytes(UTF_8)))
					.buildMessage(), null).getValue();
		}
		await(() -> i.getRuntimeDTO().subscriptions[0].droppedMessages >= 3);
		gate.release.countDown();
		try {
			await(() -> gate.handled.contains("P8"));
		} catch (AssertionError e) {
			throw new AssertionError("handled " + gate.handled + " dropped " + i.getRuntimeDTO().subscriptions[0].droppedMessages, e);
		}
		// every gap in what arrives ends at a key frame: no frame without its group start
		List<String> handled = gate.handled;
		for (int n = 1; n < handled.size(); n++) {
			int previous = Integer.parseInt(handled.get(n - 1).substring(1));
			int current = Integer.parseInt(handled.get(n).substring(1));
			if (current != previous + 1) {
				assertThat(handled.get(n)).as("after a gap: %s", handled).startsWith("K");
			}
		}
	}

	@Test
	void subscriptionSettingsAboveTheInstanceAreRefused() throws Exception {
		InMemoryInstance i = start(Map.of("bufferSize", 8L));
		MessageContext tooLarge = i.newBuilder().channel("x").extensionEntry(EXTENSION_BUFFER_SIZE, 9).buildContext();
		assertThatThrownBy(() -> i.subscribe(tooLarge)).isInstanceOf(MessagingException.class);
		MessageContext unknown = i.newBuilder().channel("x").extensionEntry(EXTENSION_QUEUE_POLICY, "LATEST").buildContext();
		assertThatThrownBy(() -> i.subscribe(unknown)).isInstanceOf(MessagingException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "1", "virtual" })
	void aHandlerWaitingForAReplyDoesNotStarveItsInstance(String workerThreads) throws Exception {
		InMemoryInstance requester = start(Map.of("workerThreads", workerThreads));
		InMemoryInstance responder = start();
		responder.subscribe("svc").forEach(request -> responder.publish(text(responder, "unused", "answer"),
				responder.newBuilder().channel(request.getContext().getReplyToChannel())
						.correlationId(request.getContext().getCorrelationId()).buildContext()));
		List<String> answers = new CopyOnWriteArrayList<>();
		// the handler blocks its worker until the reply arrives: the promise must not need a worker
		requester.subscribe("trigger").forEach(m -> {
			try {
				// chained: the mapping runs as a promise callback, which needs a thread of its own
				answers.add(requester.replyToPublisher().publishWithReply(text(requester, "svc", "question"))
						.map(InMemoryInstanceTest::text).getValue());
			} catch (Exception e) {
				answers.add("failed: " + e);
			}
		});
		await(() -> requester.getRuntimeDTO().subscriptions.length == 1 && responder.getRuntimeDTO().subscriptions.length == 1);
		for (int n = 0; n < 3; n++) {
			requester.publish(text(requester, "trigger", "t" + n), null).getValue();
		}
		await(() -> answers.size() == 3);
		assertThat(answers).containsOnly("answer");
	}

	@Test
	void aStreamPublishCanSkipFailedMessages() throws Exception {
		InMemoryInstance i = start(Map.of("streamPublishFailures", "continue"));
		List<Message> received = collect(i.subscribe("skip"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		// the third message has an invalid quality of service and fails
		PushStream<Message> stream = new PushStreamProvider().streamOf(IntStream.range(0, 5)
				.mapToObj(n -> n == 2 ? i.newBuilder().channel("skip").extensionEntry(EXTENSION_QOS, 9).content(ByteBuffer.wrap(new byte[1])).buildMessage()
						: text(i, "skip", "m" + n)));
		assertThat(i.publish(stream, null).getValue()).isEqualTo(4);
		assertThat(i.getRuntimeDTO().streamPublishFailures).isEqualTo(1);
		await(() -> received.size() == 4);
	}

	@Test
	void anUnknownStreamFailureModeIsRefused() throws Exception {
		// at activation, not with the first stream
		assertThatThrownBy(() -> start(Map.of("streamPublishFailures", "ignore"))).isInstanceOf(MessagingException.class)
				.hasMessageContaining("streamPublishFailures");
	}


	private static InMemoryInstance disconnected(InMemoryInstance i) throws InterruptedException {
		i.broker().setAvailable(false);
		await(() -> i.getConnectionState() == ConnectionState.DISCONNECTED);
		return i;
	}

	@Test
	void aPublishWaitsForTheConnectionWhenConfigured() throws Exception {
		InMemoryInstance i = start(Map.of("publishAwaitConnection", 5000L));
		List<Message> received = collect(i.subscribe("wait"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		disconnected(i);
		List<Promise<Void>> sent = Stream.of("a", "b", "c").map(t -> i.publish(text(i, "wait", t), null)).toList();
		assertThat(sent).noneMatch(Promise::isDone);
		assertThat(i.getRuntimeDTO().awaitingPublishes).isEqualTo(3);
		i.broker().setAvailable(true);
		for (Promise<Void> p : sent) {
			assertThat(p.getFailure()).isNull();
		}
		await(() -> received.size() == 3);
		assertThat(received).extracting(InMemoryInstanceTest::text).containsExactly("a", "b", "c");
		assertThat(i.getRuntimeDTO().awaitingPublishes).isZero();
	}

	@Test
	void aWaitingPublishFailsAfterItsTimeout() throws Exception {
		InMemoryInstance i = disconnected(start(Map.of("publishAwaitConnection", 100L)));
		Promise<Void> p = i.publish(text(i, "late", "x"), null);
		assertThat(p.getFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("did not connect");
		assertThat(i.getRuntimeDTO().awaitingPublishes).isZero();
	}

	@Test
	void waitingPublishesAreBoundedInMessagesAndBytes() throws Exception {
		InMemoryInstance i = disconnected(start(Map.of("publishAwaitConnection", 5000L, "publishAwaitMessages", 2L,
				"publishAwaitBytes", 10L)));
		Promise<Void> first = i.publish(text(i, "bound", "1"), null);
		assertThat(i.publish(text(i, "bound", "too many bytes"), null).getFailure()).isInstanceOf(MessagingException.class);
		Promise<Void> second = i.publish(text(i, "bound", "2"), null);
		assertThat(i.publish(text(i, "bound", "3"), null).getFailure()).isInstanceOf(MessagingException.class)
				.hasMessageContaining("wait already");
		assertThat(i.getRuntimeDTO().awaitingPublishes).isEqualTo(2);
		i.broker().setAvailable(true);
		assertThat(first.getFailure()).isNull();
		assertThat(second.getFailure()).isNull();
	}

	@Test
	void stopFailsWaitingPublishes() throws Exception {
		InMemoryInstance i = disconnected(start(Map.of("publishAwaitConnection", 60_000L)));
		Promise<Void> p = i.publish(text(i, "stop", "x"), null);
		i.stop();
		assertThat(p.getFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("stopped");
	}

	@Test
	void withoutTheOptionAPublishWhileDisconnectedFailsAtOnce() throws Exception {
		InMemoryInstance i = disconnected(start());
		Promise<Void> p = i.publish(text(i, "now", "x"), null);
		assertThat(p.isDone()).isTrue();
		assertThat(p.getFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("not connected");
	}

	@Test
	void aStreamPublishWaitsForTheConnectionWhenConfigured() throws Exception {
		InMemoryInstance i = start(Map.of("streamPublishAwaitConnection", true));
		List<Message> received = collect(i.subscribe("swait"));
		await(() -> i.getRuntimeDTO().subscriptions.length == 1);
		disconnected(i);
		PushStream<Message> stream = new PushStreamProvider()
				.streamOf(IntStream.range(0, 5).mapToObj(n -> text(i, "swait", "m" + n)))
				.buffer(); // a source of its own thread: the thread delivering the stream waits
		Promise<Long> p = i.publish(stream, null);
		Thread.sleep(150);
		assertThat(p.isDone()).isFalse();
		i.broker().setAvailable(true);
		assertThat(p.getValue()).isEqualTo(5);
		await(() -> received.size() == 5);
		assertThat(received).extracting(InMemoryInstanceTest::text).containsExactly("m0", "m1", "m2", "m3", "m4");
		assertThat(i.getRuntimeDTO().streamPublishFailures).isZero();
	}

	@Test
	void aStreamWaitingForTheConnectionFailsOnStop() throws Exception {
		InMemoryInstance i = disconnected(start(Map.of("streamPublishAwaitConnection", true)));
		PushStream<Message> stream = new PushStreamProvider().streamOf(Stream.of(text(i, "sstop", "m"))).buffer();
		Promise<Long> p = i.publish(stream, null);
		Thread.sleep(50);
		i.stop();
		assertThat(p.getFailure()).isInstanceOf(MessagingException.class);
	}

	/** Every broker name left a thread for ever, and with it the class loader of a stopped bundle. */
	@Test
	void aBrokerNobodyUsesKeepsNoThread() throws Exception {
		String name = "idle-" + UUID.randomUUID();
		InMemoryInstance i = start(Map.of("uri", "memory://" + name));
		List<String> got = new CopyOnWriteArrayList<>();
		i.subscribe("c").forEach(m -> got.add("m"));
		i.publish(i.newBuilder().channel("c").buildMessage(), null).getValue();
		await(() -> got.size() == 1);
		assertThat(brokerThreads(name)).as("while in use: the broker's and one of the instance").isEqualTo(2);

		i.stop();

		await(() -> brokerThreads(name) == 0);
	}

	/** An Error of one listener (a class not found) silenced every listener of the instance for good. */
	@Test
	void anErrorOfAListenerDoesNotSilenceTheOthers() throws Exception {
		InMemoryInstance i = start(Map.of("uri", "memory://errors-" + UUID.randomUUID()));
		List<ConnectionState> heard = new CopyOnWriteArrayList<>();
		i.addConnectionListener(e -> {
			throw new NoClassDefFoundError("a class of the listener");
		});
		i.addConnectionListener(e -> heard.add(e.state()));

		i.broker().setAvailable(false);
		await(() -> heard.contains(ConnectionState.DISCONNECTED));
		i.broker().setAvailable(true);

		await(() -> heard.contains(ConnectionState.CONNECTED));
	}

	private static long brokerThreads(String name) {
		return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("memory-broker-" + name)).count();
	}

}
