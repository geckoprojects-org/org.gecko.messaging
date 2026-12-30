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

import java.nio.ByteBuffer;

/**
 * The text of Server-Sent Events.
 */
final class SseFrames {

	/** The comment a silent stream gets. */
	static final byte[] HEARTBEAT = ":\n\n".getBytes(UTF_8);

	private static final byte[] DATA = "data: ".getBytes(UTF_8);

	private SseFrames() {
	}

	/**
	 * Builds one event.
	 *
	 * @param id the {@code id} field, {@code null} for none
	 * @param event the {@code event} field, {@code null} for none
	 * @param data the data, UTF-8, left as it is; one {@code data:} line per line of it
	 * @return the event, ended by an empty line
	 */
	static byte[] event(String id, String event, ByteBuffer data) {
		StringBuilder b = new StringBuilder(128);
		if (id != null) {
			b.append("id: ").append(field(id)).append('\n');
		}
		if (event != null) {
			b.append("event: ").append(field(event)).append('\n');
		}
		byte[] head = b.toString().getBytes(UTF_8);
		// line breaks are single bytes in UTF-8 and part of no other character: measured first, then
		// copied once, straight into the frame
		int start = data.position();
		int end = data.limit();
		long size = head.length + 1L;
		for (int from = start; from <= end;) {
			int to = lineEnd(data, from, end);
			size += DATA.length + (to - from) + 1L;
			from = next(data, to, end);
		}
		byte[] frame = new byte[Math.toIntExact(size)];
		System.arraycopy(head, 0, frame, 0, head.length);
		int at = head.length;
		for (int from = start; from <= end;) {
			int to = lineEnd(data, from, end);
			System.arraycopy(DATA, 0, frame, at, DATA.length);
			at += DATA.length;
			data.get(from, frame, at, to - from);
			at += to - from;
			frame[at++] = '\n';
			from = next(data, to, end);
		}
		frame[at] = '\n';
		return frame;
	}

	private static int lineEnd(ByteBuffer data, int from, int end) {
		int i = from;
		while (i < end && data.get(i) != '\n' && data.get(i) != '\r') {
			i++;
		}
		return i;
	}

	/** The start of the line after a line end; CR LF, CR and LF all end a line in the SSE format. */
	private static int next(ByteBuffer data, int lineEnd, int end) {
		if (lineEnd < end && data.get(lineEnd) == '\r' && lineEnd + 1 < end && data.get(lineEnd + 1) == '\n') {
			return lineEnd + 2;
		}
		return lineEnd + 1;
	}

	/** A field value on one line: line breaks would end the field and start forged ones. */
	private static String field(String value) {
		return value.replace("\r", "").replace("\n", "").replace("\0", "");
	}

}
