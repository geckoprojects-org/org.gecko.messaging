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
import static org.gecko.messaging.api.MessagingConstants.FEATURE_CLOUD_EVENTS;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_ORDERED;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_PUBLISH_SUBSCRIBE;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_MAX_MESSAGE_SIZE_PROPERTY;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.junit.jupiter.api.Test;
import org.osgi.util.pushstream.PushStream;

/**
 * Sending to and receiving from channels (MSG100, MSG130, MSG200, MSG260, MSG070).
 */
public class PublishSubscribeTest extends AbstractMessagingTest {

	@Test
	void roundTrip() throws Exception {
		String channel = tck.channel("roundtrip");
		List<Message> received = collect(channel);
		publisher.publish(text(channel, "hello")).getValue();
		tck.awaitSize(received, 1);
		assertThat(Tck.text(received.get(0))).isEqualTo("hello");
		assertThat(received.get(0).getContext().getChannel()).as("the channel the message was received on (MSG260)").isEqualTo(channel);
	}

	@Test
	void allByteValuesSurvive() throws Exception {
		String channel = tck.channel("bytes");
		byte[] all = new byte[256];
		for (int i = 0; i < all.length; i++) {
			all[i] = (byte) i;
		}
		List<Message> received = collect(channel);
		publisher.publish(builder().channel(channel).content(ByteBuffer.wrap(all)).buildMessage()).getValue();
		tck.awaitSize(received, 1);
		ByteBuffer payload = received.get(0).payload();
		byte[] got = new byte[payload.remaining()];
		payload.get(got);
		assertThat(got).containsExactly(all);
		assertThat(received.get(0).payload().isReadOnly()).as("received payload is read-only").isTrue();
	}

	/**
	 * The size an instance announces is the size of a payload it sends and receives: a message
	 * of exactly that size arrives at an instance with the same limit, and costs no connection.
	 */
	@Test
	void aPayloadOfTheLargestSizeAnnouncedArrives() throws Exception {
		assumeTrue(!tck.has(FEATURE_CLOUD_EVENTS), "the envelope adds to the payload");
		Object announced = tck.reference(MessageServiceRuntime.class).getProperty(MESSAGING_MAX_MESSAGE_SIZE_PROPERTY);
		assumeTrue(announced instanceof Number n && n.longValue() > 0 && n.longValue() <= 16 << 20, "no limit announced");
		int largest = ((Number) announced).intValue();
		MessageServiceRuntime runtime = tck.service(MessageServiceRuntime.class);
		long reconnects = runtime.getRuntimeDTO().reconnects;
		String channel = tck.channel("largest");
		List<Message> received = collect(channel);
		for (int size : new int[] { largest - 100, largest - 1, largest }) {
			publisher.publish(builder().channel(channel).content(ByteBuffer.wrap(new byte[size])).buildMessage()).getValue();
		}
		publisher.publish(text(channel, "after")).getValue();
		tck.awaitSize(received, 4);
		assertThat(received).extracting(m -> m.payload().remaining()).containsExactly(largest - 100, largest - 1, largest, 5);
		assertThat(runtime.getRuntimeDTO().reconnects).as("reconnects").isEqualTo(reconnects);
	}

	@Test
	void emptyPayload() throws Exception {
		String channel = tck.channel("empty");
		List<Message> received = collect(channel);
		publisher.publish(builder().channel(channel).buildMessage()).getValue();
		tck.awaitSize(received, 1);
		assertThat(received.get(0).payload().remaining()).isZero();
	}

	@Test
	void publishToGivenChannel() throws Exception {
		String channel = tck.channel("given");
		List<Message> received = collect(channel);
		publisher.publish(builder().content(Tck.bytes("x")).buildMessage(), channel).getValue();
		tck.awaitSize(received, 1);
	}

	@Test
	void publishWithBuilderFunction() throws Exception {
		String channel = tck.channel("function");
		List<Message> received = collect(channel);
		publisher.publish(b -> b.channel(channel).content(Tck.bytes("f")).buildMessage()).getValue();
		tck.awaitSize(received, 1);
		assertThat(Tck.text(received.get(0))).isEqualTo("f");
	}

	@Test
	void contextParameterReplacesTheMessageContext() throws Exception {
		String channel = tck.channel("override");
		String other = tck.channel("other");
		List<Message> received = collect(channel);
		List<Message> wrong = collect(other);
		Message m = text(other, "o");
		MessageContext ctx = builder().channel(channel).buildContext();
		publisher.publish(m, ctx).getValue();
		tck.awaitSize(received, 1);
		tck.settle();
		assertThat(wrong).isEmpty();
	}

	@Test
	void subscribeWithContext() throws Exception {
		String channel = tck.channel("context");
		List<Message> received = collect(builder().channel(channel).buildContext());
		publisher.publish(text(channel, "c")).getValue();
		tck.awaitSize(received, 1);
	}

	@Test
	void manyMessagesArriveInOrder() throws Exception {
		assumeTrue(tck.has(FEATURE_ORDERED), "the instance keeps no order");
		String channel = tck.channel("order");
		List<Message> received = collect(channel);
		int n = 100;
		for (int i = 0; i < n; i++) {
			publisher.publish(text(channel, Integer.toString(i))).getValue();
		}
		tck.awaitSize(received, n);
		for (int i = 0; i < n; i++) {
			assertThat(Tck.text(received.get(i))).isEqualTo(Integer.toString(i));
		}
	}

	@Test
	void everySubscriberOfATopicReceives() throws Exception {
		assumeTrue(tck.has(FEATURE_PUBLISH_SUBSCRIBE));
		String channel = tck.channel("fanout");
		List<Message> a = collect(channel);
		List<Message> b = collect(channel);
		publisher.publish(text(channel, "both")).getValue();
		tck.awaitSize(a, 1);
		tck.awaitSize(b, 1);
	}

	@Test
	void closingTheStreamEndsTheSubscription() throws Exception {
		String channel = tck.channel("close");
		PushStream<Message> stream = subscription.subscribe(channel);
		List<Message> received = collect(stream);
		publisher.publish(text(channel, "1")).getValue();
		tck.awaitSize(received, 1);
		stream.close();
		publisher.publish(text(channel, "2")).getValue();
		tck.settle();
		assertThat(received).hasSize(1);
	}

	/**
	 * A binding may serve the subscriptions of a channel with one subscription at the broker. The
	 * one that is made while the last other one closes must not lose it.
	 */
	@Test
	void aSubscriptionMadeWhileAnotherOfTheChannelClosesReceives() throws Exception {
		String channel = tck.channel("handover");
		ExecutorService closer = Executors.newSingleThreadExecutor();
		try {
			PushStream<Message> current = track(subscription.subscribe(channel));
			current.forEach(m -> {
			});
			for (int round = 0; round < 300; round++) {
				PushStream<Message> old = current;
				CyclicBarrier together = new CyclicBarrier(2);
				Future<?> closed = closer.submit(() -> {
					together.await(10, TimeUnit.SECONDS);
					old.close();
					return null;
				});
				together.await(10, TimeUnit.SECONDS);
				current = subscription.subscribe(channel);
				List<Message> received = collect(current);
				closed.get(30, TimeUnit.SECONDS);
				String text = Integer.toString(round);
				publisher.publish(text(channel, text)).getValue();
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
				while (received.stream().noneMatch(m -> text.equals(Tck.text(m)))) {
					if (System.nanoTime() > deadline) {
						// tells a subscription that is gone from a single message lost
						publisher.publish(text(channel, "probe")).getValue();
						tck.settle();
						assertThat(received).extracting(Tck::text)
								.as("round %d: the subscription made while the other closed receives", round).contains(text);
					}
					Thread.sleep(2);
				}
			}
		} finally {
			closer.shutdownNow();
		}
	}

	@Test
	void otherChannelsAreNotReceived() throws Exception {
		String channel = tck.channel("mine");
		List<Message> received = collect(channel);
		publisher.publish(text(tck.channel("theirs"), "no")).getValue();
		publisher.publish(text(channel, "yes")).getValue();
		tck.awaitSize(received, 1);
		tck.settle();
		assertThat(received).extracting(Tck::text).containsExactly("yes");
	}

}
