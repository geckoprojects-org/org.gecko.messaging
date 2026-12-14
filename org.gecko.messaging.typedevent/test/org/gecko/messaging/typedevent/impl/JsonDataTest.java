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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class JsonDataTest {

	enum Phase {
		ACTIVE
	}

	@Test
	void roundTrip() {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("s", "a \"q\" \n\u0001");
		data.put("l", 42);
		data.put("d", 1.5);
		data.put("b", true);
		data.put("n", null);
		data.put("list", List.of(1, "x"));
		data.put("arr", new int[] { 1, 2 });
		data.put("map", Map.of("k", "v"));
		Map<String, Object> back = JsonData.parseObject(JsonData.write(data));
		assertThat(back).containsEntry("s", "a \"q\" \n\u0001").containsEntry("l", 42L).containsEntry("d", 1.5).containsEntry("b", true)
				.containsEntry("n", null).containsEntry("list", List.of(1L, "x")).containsEntry("arr", List.of(1L, 2L))
				.containsEntry("map", Map.of("k", "v"));
	}

	@Test
	void enumsByNameAndTimesAsText() {
		Instant t = Instant.parse("2026-12-14T10:00:00Z");
		String json = JsonData.write(Map.of("phase", Phase.ACTIVE, "at", t));
		Map<String, Object> back = JsonData.parseObject(json);
		assertThat(back).containsEntry("phase", "ACTIVE").containsEntry("at", "2026-12-14T10:00:00Z");
	}

	@Test
	void nonFiniteNumbersAreNull() {
		assertThat(JsonData.write(Map.of("x", Double.NaN))).isEqualTo("{\"x\":null}");
	}

	@Test
	void tooDeepIsRefusedBothWays() {
		StringBuilder deep = new StringBuilder();
		for (int i = 0; i < JsonData.MAX_DEPTH + 1; i++) {
			deep.append("{\"a\":");
		}
		deep.append("1");
		deep.append("}".repeat(JsonData.MAX_DEPTH + 1));
		assertThatThrownBy(() -> JsonData.parseObject(deep.toString())).isInstanceOf(IllegalArgumentException.class);
		Map<String, Object> m = new LinkedHashMap<>();
		Map<String, Object> cur = m;
		for (int i = 0; i < JsonData.MAX_DEPTH + 1; i++) {
			Map<String, Object> next = new LinkedHashMap<>();
			cur.put("a", next);
			cur = next;
		}
		assertThatThrownBy(() -> JsonData.write(m)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void longNumbersAndGarbageAreRefusedWithoutEchoingThem() {
		String secret = "9".repeat(100);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\":" + secret + "}")).isInstanceOf(IllegalArgumentException.class)
				.hasMessageNotContaining(secret);
		assertThatThrownBy(() -> JsonData.parseObject("[1]")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\":1} trailing")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\":tru}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\":\"\\q\"}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\":1-2}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JsonData.parseObject("{\"x\"")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void unicodeEscapes() {
		assertThat(JsonData.parseObject("{\"x\":\"\\u00e4\\ud83d\\ude00\"}")).containsEntry("x", "ä😀");
	}

}
