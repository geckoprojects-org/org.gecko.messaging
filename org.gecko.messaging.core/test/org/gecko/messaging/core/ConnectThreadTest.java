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
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.api.MessagingException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.util.promise.Promise;

/** The timers of an instance while it connects. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ConnectThreadTest {

	private ByHandInstance instance;

	@AfterEach
	void stop() {
		instance.stop();
	}

	/** The attempt ran on the thread of the timers: nothing ran out before it was over. */
	@Test
	void aPublishWaitingForTheConnectionRunsOutWhileTheInstanceConnects() throws Exception {
		instance = new ByHandInstance(Map.of("publishAwaitConnection", 300L), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
				new CopyOnWriteArrayList<>());
		instance.connectMillis = 4000;
		instance.startStandalone();
		Thread.sleep(200); // the attempt has begun
		long start = System.nanoTime();
		Promise<Void> sent = instance
				.publish(instance.newBuilder().channel("c").content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(), null);

		assertThat(sent.getFailure()).isInstanceOf(MessagingException.class);
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("millis until the publish gave up").isLessThan(2000);
	}

	@Test
	void stopEndsAnAttemptThatIsUnderWay() throws Exception {
		instance = new ByHandInstance(Map.of(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
		instance.connectMillis = 20_000;
		instance.startStandalone();
		Thread.sleep(200);
		long start = System.nanoTime();
		instance.stop();
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("millis of the stop").isLessThan(5000);
		long end = System.currentTimeMillis() + 5000;
		while (connecting() && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		assertThat(connecting()).as("a thread still connects").isFalse();
	}

	private static boolean connecting() {
		return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().startsWith("msg-byhand-connect"));
	}

}
