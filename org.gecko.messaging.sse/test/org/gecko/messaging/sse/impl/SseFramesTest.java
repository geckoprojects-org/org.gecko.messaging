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
package org.gecko.messaging.sse.impl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SseFramesTest {

	private static String frame(String id, String event, String data) {
		return new String(SseFrames.event(id, event, data), UTF_8);
	}

	@Test
	void anEventHasIdEventAndOneDataLine() {
		assertThat(frame("a~1", "org.x.status", "{\"a\":1}")).isEqualTo("id: a~1\nevent: org.x.status\ndata: {\"a\":1}\n\n");
	}

	@Test
	void eachLineOfTheDataIsADataLine() {
		assertThat(frame(null, null, "a\nb\r\nc\rd")).isEqualTo("data: a\ndata: b\ndata: c\ndata: d\n\n");
	}

	@Test
	void lineBreaksInIdAndEventCannotForgeFields() {
		assertThat(frame("1\ndata: forged", "t\r\nid: 2", "x")).isEqualTo("id: 1data: forged\nevent: tid: 2\ndata: x\n\n");
	}

	@Test
	void theHeartbeatIsAComment() {
		assertThat(new String(SseFrames.HEARTBEAT, UTF_8)).isEqualTo(":\n\n");
	}

	@Test
	void aChannelStaysBelowTheBasePath() {
		assertThat(SseInstance.isValidChannel("a")).isTrue();
		assertThat(SseInstance.isValidChannel("a/b-c/d_e")).isTrue();
		assertThat(SseInstance.isValidChannel(null)).isFalse();
		assertThat(SseInstance.isValidChannel("")).isFalse();
		assertThat(SseInstance.isValidChannel("/a")).isFalse();
		assertThat(SseInstance.isValidChannel("a/")).isFalse();
		assertThat(SseInstance.isValidChannel("a//b")).isFalse();
		assertThat(SseInstance.isValidChannel("a/../b")).isFalse();
		assertThat(SseInstance.isValidChannel("./a")).isFalse();
	}

}
