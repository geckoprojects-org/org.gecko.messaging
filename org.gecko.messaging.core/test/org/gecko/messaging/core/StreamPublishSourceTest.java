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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.SimplePushEventSource;

/** What a stream publish does to the stream it is given. */
class StreamPublishSourceTest {

	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	@Test
	void aPublishThatFailsLaterClosesItsSource() throws Exception {
		instance = new ByHandInstance(Map.of(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), unconfirmed);
		instance.window = 10;
		instance.startStandalone();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(10);
		}
		PushStreamProvider psp = new PushStreamProvider();
		CountDownLatch closed = new CountDownLatch(1);
		try (SimplePushEventSource<Message> source = psp.buildSimpleEventSource(Message.class).build()) {
			Promise<Long> sent = instance.publish(psp.createStream(source).onClose(closed::countDown),
					instance.newBuilder().channel("s").buildContext());
			while (!source.isConnected() && System.currentTimeMillis() < end) {
				Thread.sleep(10);
			}
			source.publish(instance.newBuilder().content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage());
			while (unconfirmed.isEmpty() && System.currentTimeMillis() < end) {
				Thread.sleep(10);
			}
			assertThat(unconfirmed).hasSize(1);
			// the broker refuses the message, after it was taken from the source
			unconfirmed.get(0).fail(new MessagingException("refused"));
			assertThat(sent.getFailure()).isInstanceOf(MessagingException.class);
			// the source hears of it without having to send another message
			assertThat(closed.await(2, TimeUnit.SECONDS)).as("the stream of the source is closed").isTrue();
		}
	}

}
