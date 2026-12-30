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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.gecko.messaging.api.MessagingException;
import org.junit.jupiter.api.Test;

class MessagingConfigurationTest {

	private static MessagingConfiguration config(Map<String, Object> props) {
		return new MessagingConfiguration(props);
	}

	@Test
	void byDefaultOnlyGeneratedReplyChannels() {
		MessagingConfiguration c = config(Map.of("osgi.messaging.name", "x"));
		assertThat(c.replyToAllowed("osgi/messaging/reply/other-client/123")).isTrue();
		assertThat(c.replyToAllowed("devices/x/cmd")).as("a channel the sender chose").isFalse();
		MessagingConfiguration own = config(Map.of("osgi.messaging.name", "x", "replyChannelPrefix", "app/replies"));
		assertThat(own.replyToAllowed("app/replies/1")).isTrue();
		assertThat(own.replyToAllowed("osgi/messaging/reply/c/1")).isTrue();
	}

	@Test
	void anyReplyChannelOnlyWhenConfigured() {
		assertThat(config(Map.of("osgi.messaging.name", "x", "replyToAllowed", "*")).replyToAllowed("devices/x/cmd")).isTrue();
	}

	@Test
	void replyToChannelsMustStartWithAnAllowedPrefix() {
		for (Object prefixes : List.of(new String[] { "reply/", "rpc/" }, List.of("reply/", "rpc/"))) {
			MessagingConfiguration c = config(Map.of("osgi.messaging.name", "x", "replyToAllowed", prefixes));
			assertThat(c.replyToAllowed("reply/abc")).isTrue();
			assertThat(c.replyToAllowed("rpc/1")).isTrue();
			assertThat(c.replyToAllowed("devices/x/cmd")).as("a channel the sender chose").isFalse();
		}
		assertThat(config(Map.of("osgi.messaging.name", "x", "replyToAllowed", "reply/")).replyToAllowed("other")).isFalse();
	}

	@Test
	void sessionChannelsByDefaultOnlyGeneratedOnes() {
		MessagingConfiguration c = config(Map.of("osgi.messaging.name", "x"));
		assertThat(MessagingConfiguration.allowed(c.sessionChannelAllowed(), "osgi/messaging/reply/responder/1")).isTrue();
		assertThat(MessagingConfiguration.allowed(c.sessionChannelAllowed(), "devices/x/cmd")).as("a channel the responder chose")
				.isFalse();
		MessagingConfiguration own = config(Map.of("osgi.messaging.name", "x", "replyChannelPrefix", "app/replies"));
		assertThat(MessagingConfiguration.allowed(own.sessionChannelAllowed(), "app/replies/1")).isTrue();
		assertThat(MessagingConfiguration.allowed(own.sessionChannelAllowed(), "app/replies-admin")).isFalse();
		MessagingConfiguration listed = config(Map.of("osgi.messaging.name", "x", "sessionChannelAllowed", "providers/, *x"));
		assertThat(MessagingConfiguration.allowed(listed.sessionChannelAllowed(), "providers/p1/abc")).isTrue();
		assertThat(MessagingConfiguration.allowed(listed.sessionChannelAllowed(), "osgi/messaging/reply/r/1"))
				.as("configured replaces the default").isFalse();
		assertThat(config(Map.of("osgi.messaging.name", "x", "replyToAllowed", "*")).sessionChannelAllowed())
				.as("independent of replyToAllowed").doesNotContain("*");
	}

	@Test
	void displayUriHidesTheQuery() {
		assertThat(config(Map.of("osgi.messaging.name", "x", "uri", "wss://u:p@host/ws?token=t&a=b@c")).displayUri())
				.isEqualTo("wss://host/ws");
		assertThat(config(Map.of("osgi.messaging.name", "x", "uri", "wss://host?token=t")).displayUri()).isEqualTo("wss://host");
	}

	@Test
	void keysThatNameASecretAreNotShown() {
		for (String key : new String[] { "password", "tls.keystore.password", "db.passwd", "key-passphrase", "pwd", "apiKey" }) {
			assertThat(OsgiBinding.isSecret(key)).as(key).isTrue();
		}
		for (String key : new String[] { "username", "uri", "qos", "osgi.messaging.name", "keepAliveInterval" }) {
			assertThat(OsgiBinding.isSecret(key)).as(key).isFalse();
		}
	}

	@Test
	void displayUriHidesTheWholeUserInfo() {
		assertThat(config(Map.of("osgi.messaging.name", "x", "uri", "mqtt://u:p@ss@host:1883")).displayUri())
				.as("an @ in the password").isEqualTo("mqtt://host:1883");
		assertThat(config(Map.of("osgi.messaging.name", "x", "uri", "ws://host/a@b")).displayUri())
				.as("an @ in the path").isEqualTo("ws://host/a@b");
		assertThat(config(Map.of("osgi.messaging.name", "x", "uri", "amqp://u:p@host/vh")).displayUri()).isEqualTo("amqp://host/vh");
	}

	@Test
	void credentialKeysAreSecret() {
		for (String k : new String[] { "password", ".password", "apiKey", "api-key", "accessToken", "client_secret", "credentials" }) {
			assertThat(OsgiBinding.isSecret(k)).as(k).isTrue();
		}
		assertThat(OsgiBinding.isSecret("uri")).isFalse();
		assertThat(OsgiBinding.isSecret("keepAliveInterval")).isFalse();
	}

	@Test
	void prefixesFromOneStringAndTheOwnPrefixAsSubtree() {
		MessagingConfiguration list = config(Map.of("osgi.messaging.name", "x", "replyToAllowed", " a/ , b/ "));
		assertThat(list.replyToAllowed("a/1")).isTrue();
		assertThat(list.replyToAllowed("b/1")).isTrue();
		assertThat(list.replyToAllowed("c/1")).isFalse();
		MessagingConfiguration own = config(Map.of("osgi.messaging.name", "x", "replyChannelPrefix", "app/replies"));
		assertThat(own.replyToAllowed("app/replies/1")).isTrue();
		assertThat(own.replyToAllowed("app/replies-admin/1")).as("not a sibling of the prefix").isFalse();
	}

	@Test
	void wildcardSegmentsAreRecognized() {
		assertThat(Features.hasWildcard("a/+/b")).isTrue();
		assertThat(Features.hasWildcard("a.*.b")).isTrue();
		assertThat(Features.hasWildcard("a/#")).isTrue();
		assertThat(Features.hasWildcard("a/b+c/#d")).as("only whole segments").isFalse();
		assertThat(Features.hasWildcard("a/b")).isFalse();
	}

	@Test
	void valuesThatCannotBeMeantFailTheActivation() {
		Map<String, Object> wrong = new LinkedHashMap<>();
		wrong.put("replyTimeout", "abc");
		wrong.put("replyTimeout ", 0);
		wrong.put("maxSessions", "x");
		wrong.put("bufferSize", 3_000_000_000L);
		wrong.put("sessionLease", 0);
		wrong.put("cloudEvents.acceptPlain", "yes");
		wrong.put("queuePolicy", "LATEST");
		wrong.put("streamPublishFailures", "skip");
		wrong.put("replyManyChannel", "each");
		wrong.put("workerThreads", "many");
		wrong.forEach((key, value) -> assertThatThrownBy(() -> config(Map.of("osgi.messaging.name", "x", key.trim(), value)))
				.as("%s=%s", key, value).isInstanceOf(MessagingException.class).hasMessageContaining(key.trim()));
		// and what is meant passes
		config(Map.of("osgi.messaging.name", "x", "workerThreads", "virtual", "queuePolicy", "discard_oldest", "maxSessions", 0,
				"cloudEvents.acceptPlain", "TRUE"));
	}

	@Test
	void anEmptyPrefixAllowsNothing() {
		// every channel starts with "": it must not act as '*'
		for (Object empty : new Object[] { new String[] { "" }, List.of(" "), "", " , " }) {
			MessagingConfiguration c = config(Map.of("osgi.messaging.name", "x", "replyToAllowed", empty));
			assertThat(c.replyToAllowed("devices/x/cmd")).as("replyToAllowed %s", empty).isFalse();
			assertThat(c.replyToAllowed("osgi/messaging/reply/other/1")).as("the default applies").isTrue();
		}
		MessagingConfiguration blanks = config(Map.of("osgi.messaging.name", "x", "replyToAllowed", new String[] { " app/ " }));
		assertThat(blanks.replyToAllowed("app/1")).as("entries are trimmed").isTrue();
	}

	@Test
	void namesOfValuesDoNotDependOnTheLocale() {
		Locale before = Locale.getDefault();
		Locale.setDefault(Locale.forLanguageTag("tr-TR"));
		try {
			MessagingConfiguration c = config(Map.of("osgi.messaging.name", "x", "queuePolicy", "fail", "cloudEvents", "BINARY"));
			assertThat(c.queuePolicy("BLOCK")).isEqualTo("FAIL");
			assertThat(c.cloudEventsMode()).isEqualTo("binary");
		} finally {
			Locale.setDefault(before);
		}
	}

}
