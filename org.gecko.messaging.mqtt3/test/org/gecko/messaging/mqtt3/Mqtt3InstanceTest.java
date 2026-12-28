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
package org.gecko.messaging.mqtt3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.core.MessagingConfiguration;
import org.junit.jupiter.api.Test;

/** What an MQTT 3.1.1 instance announces, without a broker. */
class Mqtt3InstanceTest {

	private static Mqtt3Instance instance(String cloudEvents) {
		return new Mqtt3Instance(new MessagingConfiguration(
				Map.of(MESSAGING_NAME_PROPERTY, "m3", "uri", "tcp://localhost:1", "cloudEvents", cloudEvents)));
	}

	@Test
	void binaryCloudEventsAreRefusedAtStartNotPerMessage() {
		Mqtt3Instance i = instance("binary");
		assertThatThrownBy(i::startStandalone).isInstanceOf(MessagingException.class).hasMessageContaining("structured");
		i.stop();
	}

	@Test
	void theStructuredEnvelopeAddsWhatMqtt3Lacks() {
		assertThat(instance("none").getFeatures().asSet()).doesNotContain(FEATURE_HEADERS, FEATURE_REPLY_TO);
		assertThat(instance("structured").getFeatures().asSet()).contains(FEATURE_CLOUD_EVENTS, FEATURE_CONTENT_TYPE,
				FEATURE_HEADERS, FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY, FEATURE_GENERATE_CORRELATION_ID);
	}

	/**
	 * The client refuses to close while it connects. A stop during a connect attempt left it
	 * behind: its socket and threads stayed, and it could still complete the connect.
	 */
	@Test
	void aStopWhileConnectingClosesTheClient() throws Exception {
		try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			Mqtt3Instance i = new Mqtt3Instance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "stop", "uri",
					"tcp://localhost:" + silent.getLocalPort(), "connectTimeout", 30_000L)));
			i.startStandalone();
			try (Socket accepted = silent.accept()) {
				// the CONNECT arrived: the client waits for an answer that never comes
				assertThat(accepted.getInputStream().read()).isEqualTo(0x10);

				i.stop();

				accepted.setSoTimeout(5000);
				InputStream in = accepted.getInputStream();
				int next;
				do {
					next = in.read();
				} while (next >= 0);
				assertThat(next).as("the client closed its socket").isEqualTo(-1);
			}
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (clientThreads() > 0 && System.nanoTime() < deadline) {
				Thread.sleep(20);
			}
			assertThat(clientThreads()).as("threads of the client").isZero();
		}
	}

	private static long clientThreads() {
		return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("MQTT ")).count();
	}

	/** What the client would refuse on every connect or publish is refused when the instance is made. */
	@Test
	void optionsTheClientWouldRefuseAreRefusedAtActivation() {
		String[][] bad = { { "uri", "mqtt://localhost:1" }, { "uri", "tls://localhost:1" }, { "qos", "3" }, { "qos", "-1" },
				{ "keepAliveInterval", "soon" }, { "keepAliveInterval", "70000" }, { "sharedGroup", "a/b" },
				{ "sharedGroup", "all#" }, { "maxInflight", "0" } };
		for (String[] option : bad) {
			Map<String, Object> props = new HashMap<>(Map.of(MESSAGING_NAME_PROPERTY, "m3", "uri", "tcp://localhost:1"));
			props.put(option[0], option[1]);
			assertThatThrownBy(() -> new Mqtt3Instance(new MessagingConfiguration(props))).as("%s=%s", option[0], option[1])
					.isInstanceOf(MessagingException.class).hasMessageContaining(option[0]);
		}
	}

}
