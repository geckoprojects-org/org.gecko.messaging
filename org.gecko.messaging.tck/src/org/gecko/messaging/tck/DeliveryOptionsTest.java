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

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Promise;

/**
 * Quality of service, time-to-live and retained messages (MSG140, MSG150, MSG230).
 */
public class DeliveryOptionsTest extends AbstractMessagingTest {

	@Test
	void atLeastOnceIsConfirmed() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS));
		String channel = tck.channel("qos1");
		List<Message> received = collect(builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
		MessageContext ctx = builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext();
		publisher.publish(builder().content(Tck.bytes("forward")).buildMessage(), ctx).getValue();
		tck.awaitSize(received, 1);
	}

	/**
	 * A publish the protocol refuses fails alone: the confirmation of the next one is its own.
	 */
	@Test
	void aPublishTheProtocolRefusesLeavesTheNextOneAlone() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS) && tck.has(FEATURE_CONTENT_TYPE));
		String channel = tck.channel("refused");
		List<Message> received = collect(builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
		// longer than a short string of AMQP; a protocol that takes it delivers it
		Promise<Void> odd = publisher.publish(builder().content(Tck.bytes("odd")).buildMessage(), builder().channel(channel)
				.contentType("application/x-" + "long".repeat(80)).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
		boolean refused = odd.getFailure() != null;
		Promise<Void> next = publisher.publish(builder().content(Tck.bytes("next")).buildMessage(),
				builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
		assertThat(next.timeout(tck.timeout()).getFailure()).as("the publish after the refused one").isNull();
		tck.awaitSize(received, refused ? 1 : 2);
		tck.await("connected", () -> tck.service(MessageServiceRuntime.class).getConnectionState() == ConnectionState.CONNECTED);
	}

	/**
	 * A publish the broker refuses for its destination, such as an exchange that does not exist,
	 * is the failure of that publish: those in flight beside it are confirmed.
	 */
	@Test
	void aPublishToADestinationThatDoesNotExistLeavesThoseInFlightAlone() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS) && tck.has(FEATURE_CHANNEL_EXTENSION));
		String channel = tck.channel("beside");
		MessageContext confirmed = builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext();
		List<Message> received = collect(confirmed);
		List<Promise<Void>> sent = new ArrayList<>();
		for (int i = 0; i < 60; i++) {
			if (i == 30) {
				// may fail or, where every channel exists on use, arrive nowhere
				publisher.publish(builder().content(Tck.bytes("odd")).buildMessage(), builder()
						.channel(tck.channel("no-such-exchange"), "key").extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
			}
			sent.add(publisher.publish(builder().content(Tck.bytes(Integer.toString(i))).buildMessage(), confirmed));
		}
		for (Promise<Void> p : sent) {
			assertThat(p.timeout(tck.timeout()).getFailure()).as("a publish beside the refused one").isNull();
		}
		tck.awaitSize(received, 60);
	}

	/** A message for a queue that does not exist reaches nobody: its publish is not a success. */
	@Test
	void aConfirmedPublishToAQueueThatDoesNotExistFails() throws Exception {
		assumeTrue(tck.has(FEATURE_POINT_TO_POINT) && tck.has(FEATURE_QOS));
		MessageContext missing = builder().channel(tck.channel("nowhere")).extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.extensionEntry(EXTENSION_AUTO_CREATE, false).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext();
		Throwable failure = publisher.publish(builder().content(Tck.bytes("lost")).buildMessage(), missing).timeout(tck.timeout())
				.getFailure();
		// a protocol that creates every channel on use refuses the context instead (MSG180)
		assertThat(failure).as("the publish to a queue that does not exist").isNotNull().isNotInstanceOf(TimeoutException.class);
		// and the instance takes the next message
		String channel = tck.channel("after-nowhere");
		List<Message> received = collect(channel);
		publisher.publish(text(channel, "next")).getValue();
		tck.awaitSize(received, 1);
	}

	@Test
	void subscriptionsOfOneChannelWithDifferentQosAllReceive() throws Exception {
		assumeTrue(tck.has(FEATURE_QOS));
		String channel = tck.channel("qosmix");
		// a protocol subscribing a channel once for all local subscriptions must serve the later,
		// higher one as well (subscribing the broker again with it), not deliver at the lower one
		List<Message> low = collect(builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_MOST_ONCE).buildContext());
		List<Message> high = collect(builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext());
		MessageContext ctx = builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_LEAST_ONCE).buildContext();
		publisher.publish(builder().content(Tck.bytes("both")).buildMessage(), ctx).getValue();
		tck.awaitSize(low, 1);
		tck.awaitSize(high, 1);
		tck.settle();
		assertThat(low).as("once each, also after the broker subscription changed").hasSize(1);
		assertThat(high).hasSize(1);
	}

	@Test
	void atMostOnceIsAlwaysAccepted() throws Exception {
		String channel = tck.channel("qos0");
		List<Message> received = collect(channel);
		MessageContext ctx = builder().channel(channel).extensionEntry(EXTENSION_QOS, QOS_AT_MOST_ONCE).buildContext();
		publisher.publish(builder().content(Tck.bytes("forget")).buildMessage(), ctx).getValue();
		tck.awaitSize(received, 1);
	}

	@Test
	void invalidQosFails() throws Exception {
		MessageContext ctx = builder().channel(tck.channel("qos9")).extensionEntry(EXTENSION_QOS, 9).buildContext();
		assertThat(publisher.publish(builder().content(Tck.bytes("x")).buildMessage(), ctx).getFailure()).isNotNull();
	}

	@Test
	void timeToLiveIsAccepted() throws Exception {
		assumeTrue(tck.has(FEATURE_TIME_TO_LIVE));
		String channel = tck.channel("ttl");
		List<Message> received = collect(channel);
		MessageContext ctx = builder().channel(channel).extensionEntry(EXTENSION_TIME_TO_LIVE, 60_000L).buildContext();
		publisher.publish(builder().content(Tck.bytes("t")).buildMessage(), ctx).getValue();
		tck.awaitSize(received, 1);
	}

	@Test
	void retainedMessageReachesLateSubscribers() throws Exception {
		assumeTrue(tck.has(FEATURE_RETAIN));
		String channel = tck.channel("retained");
		MessageContext ctx = builder().channel(channel).extensionEntry(EXTENSION_RETAIN, true)
				.extensionEntry(EXTENSION_QOS, tck.has(FEATURE_QOS) ? QOS_AT_LEAST_ONCE : QOS_AT_MOST_ONCE).buildContext();
		publisher.publish(builder().content(Tck.bytes("kept")).buildMessage(), ctx).getValue();
		List<Message> late = collect(channel);
		tck.awaitSize(late, 1);
		assertThat(Tck.text(late.get(0))).isEqualTo("kept");
		// clear the retained message again
		publisher.publish(builder().buildMessage(), ctx).getValue();
	}

	@Test
	void aMessageAboveTheAnnouncedLimitFails() throws Exception {
		Object limit = tck.reference(MessageServiceRuntime.class).getProperty(MESSAGING_MAX_MESSAGE_SIZE_PROPERTY);
		assumeTrue(limit instanceof Number, "the instance announces no size limit");
		int max = ((Number) limit).intValue();
		Throwable failure = publisher.publish(builder().content(ByteBuffer.allocate(max + 1)).buildMessage(),
				builder().channel(tck.channel("big")).buildContext()).getFailure();
		assertThat(failure).as("MSG205: a message above " + max + " bytes").isInstanceOf(MessagingException.class);
	}

	@Test
	void durableQueueDelivers() throws Exception {
		assumeTrue(tck.has(FEATURE_DURABLE) && tck.has(FEATURE_POINT_TO_POINT));
		MessageContext ctx = builder().channel(tck.channel("durable")).extensionEntry(EXTENSION_CHANNEL_TYPE, CHANNEL_TYPE_QUEUE)
				.extensionEntry(EXTENSION_DURABLE, true)
				.extensionEntry(EXTENSION_AUTO_CREATE, tck.has(FEATURE_AUTO_CREATE) ? Boolean.TRUE : null).buildContext();
		List<Message> received = collect(ctx);
		publisher.publish(builder().content(Tck.bytes("kept")).buildMessage(), ctx).getValue();
		tck.awaitSize(received, 1);
		assertThat(Tck.text(received.get(0))).isEqualTo("kept");
	}

}
