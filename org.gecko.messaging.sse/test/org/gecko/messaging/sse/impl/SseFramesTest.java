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

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

class SseFramesTest {

	private static String frame(String id, String event, String data) {
		return new String(SseFrames.event(id, event, ByteBuffer.wrap(data.getBytes(UTF_8))), UTF_8);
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
	void linesAtTheEdgesAndOtherCharacters() {
		assertThat(frame(null, null, "")).isEqualTo("data: \n\n");
		assertThat(frame(null, null, "\n")).isEqualTo("data: \ndata: \n\n");
		assertThat(frame(null, null, "a\r")).isEqualTo("data: a\ndata: \n\n");
		assertThat(frame(null, null, "\r\n\r\n\n\r")).isEqualTo("data: \ndata: \ndata: \ndata: \ndata: \n\n");
		assertThat(frame("ü", "ß", "äöü €\n😀")).isEqualTo("id: ü\nevent: ß\ndata: äöü €\ndata: 😀\n\n");
	}

	/** The payload may be a part of a buffer, and stays as it is for the next one. */
	@Test
	void theDataIsReadWhereItIs() {
		ByteBuffer part = ByteBuffer.wrap("xxa\nbxx".getBytes(UTF_8), 2, 3).asReadOnlyBuffer();
		assertThat(new String(SseFrames.event(null, null, part), UTF_8)).isEqualTo("data: a\ndata: b\n\n");
		assertThat(part.remaining()).isEqualTo(3);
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
		// a request brings them in as %0A
		assertThat(SseInstance.isValidChannel("a\nWARNING forged")).isFalse();
		assertThat(SseInstance.isValidChannel("a\u0000b")).isFalse();
	}

}
