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

import java.util.List;

/**
 * The text of Server-Sent Events.
 */
final class SseFrames {

	/** The comment a silent stream gets. */
	static final byte[] HEARTBEAT = ":\n\n".getBytes(UTF_8);

	private SseFrames() {
	}

	/**
	 * Builds one event.
	 *
	 * @param id the {@code id} field, {@code null} for none
	 * @param event the {@code event} field, {@code null} for none
	 * @param data the data; one {@code data:} line per line of it
	 * @return the event, ended by an empty line
	 */
	static byte[] event(String id, String event, String data) {
		StringBuilder b = new StringBuilder(data.length() + 64);
		if (id != null) {
			b.append("id: ").append(field(id)).append('\n');
		}
		if (event != null) {
			b.append("event: ").append(field(event)).append('\n');
		}
		for (String line : lines(data)) {
			b.append("data: ").append(line).append('\n');
		}
		b.append('\n');
		return b.toString().getBytes(UTF_8);
	}

	/** A field value on one line: line breaks would end the field and start forged ones. */
	private static String field(String value) {
		return value.replace("\r", "").replace("\n", "").replace("\0", "");
	}

	private static List<String> lines(String data) {
		// CR LF, CR and LF all end a line in the SSE format
		return List.of(data.split("\r\n|\r|\n", -1));
	}

}
