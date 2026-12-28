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
package org.gecko.messaging.typedevent.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageSubscription;
import org.junit.jupiter.api.Test;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.SimplePushEventSource;

/** The subscription of an inbound route outlives its streams. */
class InboundStreamTest {

	private final PushStreamProvider provider = new PushStreamProvider();
	private final List<SimplePushEventSource<Message>> sources = new CopyOnWriteArrayList<>();
	private final MessageSubscription subscription = new MessageSubscription() {
		@Override
		public PushStream<Message> subscribe(String channel) {
			SimplePushEventSource<Message> source = provider.createSimpleEventSource(Message.class);
			PushStream<Message> stream = provider.createStream(source);
			sources.add(source);
			return stream;
		}

		@Override
		public PushStream<Message> subscribe(MessageContext context) {
			return subscribe(context.getChannel());
		}
	};
	private final Message message = (Message) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Message.class },
			(p, m, a) -> null);

	@Test
	void aStreamThatFailsIsCountedAndSubscribedAgain() throws Exception {
		AtomicInteger received = new AtomicInteger();
		Drops drops = new Drops("test");
		InboundStream stream = new InboundStream(subscription, "c", m -> received.incrementAndGet(), drops, 20);
		stream.open();
		try {
			publish(0, received, 1);
			sources.get(0).error(new IllegalStateException("buffer full"));
			await(() -> sources.size() == 2);
			assertThat(drops.counts()).isEqualTo(Map.of("subscription ended (IllegalStateException)", 1L));
			publish(1, received, 2);
			// and one that just ends
			sources.get(1).endOfStream();
			await(() -> sources.size() == 3);
			publish(2, received, 3);
			assertThat(drops.total()).isEqualTo(2);
		} finally {
			stream.close();
		}
		// closed by the route: no drop, no further subscription
		Thread.sleep(200);
		assertThat(sources).hasSize(3);
		assertThat(drops.total()).isEqualTo(2);
	}

	private void publish(int index, AtomicInteger received, int expected) throws InterruptedException {
		SimplePushEventSource<Message> source = sources.get(index);
		await(source::isConnected);
		source.publish(message);
		await(() -> received.get() == expected);
	}

	private interface Check {
		boolean ok();
	}

	private static void await(Check check) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (!check.ok() && System.currentTimeMillis() < end) {
			Thread.sleep(10);
		}
		assertThat(check.ok()).isTrue();
	}

}
