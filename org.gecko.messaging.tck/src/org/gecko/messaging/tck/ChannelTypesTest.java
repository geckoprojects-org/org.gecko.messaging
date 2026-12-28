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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.TimeoutException;

import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContext;
import org.gecko.messaging.api.acknowledge.AcknowledgeMessageContextBuilder;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;

/**
 * Point-to-point channels, wildcards and channel extensions (MSG120, MSG170, MSG180).
 */
public class ChannelTypesTest extends AbstractMessagingTest {

	@Test
	void queueDeliversEachMessageToOneReceiver() throws Exception {
		assumeTrue(tck.has(FEATURE_POINT_TO_POINT));
		MessageContext queue = builder().channel(tck.channel("queue")).extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.extensionEntry(EXTENSION_AUTO_CREATE, tck.has(FEATURE_AUTO_CREATE) ? Boolean.TRUE : null).buildContext();
		List<Message> a = collect(queue);
		List<Message> b = collect(queue);
		int n = 20;
		for (int i = 0; i < n; i++) {
			publisher.publish(builder().content(Tck.bytes(Integer.toString(i))).buildMessage(), queue).getValue();
		}
		tck.await("all queue messages", () -> a.size() + b.size() >= n);
		tck.settle();
		assertThat(a.size() + b.size()).as("each message exactly once").isEqualTo(n);
	}

	/**
	 * A receiver that leaves a queue hands back what it was sent and did not process: also what
	 * the broker sent before it learned of the end of the subscription (MSG120).
	 */
	@Test
	void noQueueMessageIsLostWhenOneOfTwoReceiversLeaves() throws Exception {
		oneOfTwoReceiversLeaves(Leaving.RECEIVER);
	}

	/**
	 * As above, the receiver leaving because its instance stops with messages in its buffer.
	 */
	@Test
	void noQueueMessageIsLostWhenTheInstanceOfAReceiverStops() throws Exception {
		oneOfTwoReceiversLeaves(Leaving.INSTANCE);
	}

	private enum Leaving {
		/** The stream of a receiver is closed. */
		RECEIVER,
		/** The stream of a slow receiver is closed, on the instance that publishes. */
		SENDER,
		/** The instance of a slow receiver stops. */
		INSTANCE
	}

	/**
	 * As above, the leaving receiver being the instance that publishes at the same time: what it
	 * hands back shares the way out with what it sends.
	 */
	@Test
	void noQueueMessageIsLostWhenTheReceiverThatLeavesAlsoSends() throws Exception {
		oneOfTwoReceiversLeaves(Leaving.SENDER);
	}

	private void oneOfTwoReceiversLeaves(Leaving how) throws Exception {
		boolean senderLeaves = how == Leaving.SENDER;
		boolean slow = how != Leaving.RECEIVER;
		assumeTrue(tck.has(FEATURE_POINT_TO_POINT));
		try (Sibling other = new Sibling(tck, "other", Map.of())) {
			other.awaitConnected();
			MessageSubscription stays = senderLeaves ? other.service(MessageSubscription.class) : subscription;
			MessageSubscription leaves = senderLeaves ? subscription : other.service(MessageSubscription.class);
			// half a send window: what the leaving receiver gives back to the queue goes through
			// the same window as the publishes of its instance
			int burst = 50;
			MessageContext queue = builder().channel(tck.channel("leaving")).extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
					.extensionEntry(EXTENSION_AUTO_CREATE, tck.has(FEATURE_AUTO_CREATE) ? Boolean.TRUE : null).buildContext();
			Set<String> received = ConcurrentHashMap.newKeySet();
			PushStream<Message> staying = track(stays.subscribe(queue));
			staying.forEach(m -> received.add(Tck.text(m)));
			// with automatic acknowledgement a message is settled when the stream takes it, also
			// one a closing stream then drops; here the receiver settles what it has processed
			MessageContext manual = builder().channel(queue.getChannel()).extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
					.extensionEntry(EXTENSION_AUTO_CREATE, tck.has(FEATURE_AUTO_CREATE) ? Boolean.TRUE : null)
					.adapt(AcknowledgeMessageContextBuilder.class).manualAcknowledge().requeueOnReject(true).messageContextBuilder()
					.buildContext();
			PushStream<Message> leaving = track(leaves.subscribe(manual));
			leaving.forEach(m -> {
				if (slow) {
					// slow: what the broker sent it is still in its buffer when it leaves
					LockSupport.parkNanos(2_000_000);
				}
				received.add(Tck.text(m));
				((AcknowledgeMessageContext) m.getContext()).getAcknowledgeHandler().acknowledge();
			});
			int n = 2000;
			boolean left = false;
			List<Promise<Void>> sent = new ArrayList<>();
			for (int i = 0; i < n; i++) {
				sent.add(publisher.publish(builder().content(Tck.bytes(Integer.toString(i))).buildMessage(), queue));
				if (sent.size() == burst || i == n - 1) {
					if (i >= n / 4 && !left) {
						// with a whole burst on its way
						left = true;
						if (how == Leaving.INSTANCE) {
							other.close();
						} else {
							leaving.close();
						}
					}
					// in bursts: single publishes are not held back by a send window
					for (Promise<Void> p : sent) {
						assertThat(p.getFailure()).isNull();
					}
					sent.clear();
				}
			}
			try {
				tck.await("all queue messages", () -> received.size() >= n);
			} catch (AssertionError e) {
				assertThat(received).as("the messages received by the two").hasSize(n);
			}
		}
	}

	/** Two subscriptions of one instance whose channels overlap: each receives a message once. */
	@Test
	void overlappingSubscriptionsOfOneInstanceEachReceiveAMessageOnce() throws Exception {
		assumeTrue(tck.has(FEATURE_WILDCARD) && tck.has(FEATURE_QOS));
		MessageContext wide = builder().channel(tck.channel("over", tck.multiWildcard())).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE)
				.buildContext();
		MessageContext narrow = builder().channel(tck.channel("over", "b")).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE)
				.buildContext();
		List<Message> all = collect(wide);
		List<Message> one = collect(narrow);
		for (int i = 0; i < 50; i++) {
			publisher.publish(builder().content(Tck.bytes(Integer.toString(i))).buildMessage(), narrow).getValue();
		}
		tck.awaitSize(all, 50);
		tck.awaitSize(one, 50);
		// and none comes again
		LockSupport.parkNanos(300_000_000L);
		assertThat(all).hasSize(50);
		assertThat(one).hasSize(50);
	}

	@Test
	void singleLevelWildcard() throws Exception {
		assumeTrue(tck.has(FEATURE_WILDCARD));
		List<Message> received = collect(tck.channel("w1", tck.singleWildcard()));
		publisher.publish(text(tck.channel("w1", "a"), "a")).getValue();
		publisher.publish(text(tck.channel("w1", "a", "deep"), "deep")).getValue();
		publisher.publish(text(tck.channel("w1", "b"), "b")).getValue();
		tck.awaitSize(received, 2);
		tck.settle();
		assertThat(received).extracting(Tck::text).containsExactlyInAnyOrder("a", "b");
		assertThat(received).extracting(m -> m.getContext().getChannel()).as("the concrete channel (MSG260)")
				.containsExactlyInAnyOrder(tck.channel("w1", "a"), tck.channel("w1", "b"));
	}

	@Test
	void multiLevelWildcard() throws Exception {
		assumeTrue(tck.has(FEATURE_WILDCARD));
		List<Message> received = collect(tck.channel("wn", tck.multiWildcard()));
		publisher.publish(text(tck.channel("wn", "a"), "a")).getValue();
		publisher.publish(text(tck.channel("wn", "a", "deep"), "deep")).getValue();
		tck.awaitSize(received, 2);
	}

	@Test
	void channelExtension() throws Exception {
		assumeTrue(tck.has(FEATURE_CHANNEL_EXTENSION));
		String channel = tck.channel("ext");
		Object autoCreate = tck.has(FEATURE_AUTO_CREATE) ? Boolean.TRUE : null;
		List<Message> red = collect(builder().channel(channel, "red").extensionEntry(EXTENSION_AUTO_CREATE, autoCreate).buildContext());
		List<Message> blue = collect(builder().channel(channel, "blue").extensionEntry(EXTENSION_AUTO_CREATE, autoCreate).buildContext());
		publisher.publish(builder().content(Tck.bytes("r")).buildMessage(),
				builder().channel(channel, "red").extensionEntry(EXTENSION_AUTO_CREATE, autoCreate).buildContext()).getValue();
		tck.awaitSize(red, 1);
		assertThat(red.get(0).getContext().getChannelExtension()).isEqualTo("red");
		tck.settle();
		assertThat(blue).as("routing by extension").isEmpty();
	}

	@Test
	void noAutoCreateIsKeptOrRefused() throws Exception {
		MessageContextBuilder b = builder().channel(tck.channel("missing")).extensionEntry(EXTENSION_AUTO_CREATE, false);
		if (tck.has(FEATURE_POINT_TO_POINT)) {
			b.extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE);
		}
		MessageContext ctx = b.buildContext();
		PushStream<Message> stream;
		try {
			stream = track(subscription.subscribe(ctx));
		} catch (FeatureNotSupportedException e) {
			// a protocol that creates every channel on use refuses instead of ignoring (MSG180)
			assertThat(e.getFeature()).isEqualTo(FEATURE_AUTO_CREATE);
			return;
		}
		assumeTrue(tck.has(FEATURE_POINT_TO_POINT), "a topic needs no creation");
		// the protocol keeps to it: subscribing to a queue that does not exist fails — when the
		// stream connects, or later through the stream
		Throwable failure;
		try {
			failure = stream.forEach(m -> {
			}).timeout(tck.timeout()).getFailure();
		} catch (RuntimeException e) {
			failure = e;
		}
		assertThat(failure).as("subscription to a missing queue without autoCreate").isNotNull()
				.isNotInstanceOf(TimeoutException.class);
	}

}
