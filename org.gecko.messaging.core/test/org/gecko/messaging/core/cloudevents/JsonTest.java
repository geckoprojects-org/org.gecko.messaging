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
package org.gecko.messaging.core.cloudevents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The JSON of messaging: values, and the limits against hostile input. */
class JsonTest {

	@Test
	void deepNestingIsRejectedNotAStackOverflow() {
		String deep = "{\"data\":" + "[".repeat(20_000) + "]".repeat(20_000) + "}";
		assertThatThrownBy(() -> Json.parseObject(deep)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Nested deeper");
		assertThat(Json.isValue("[".repeat(20_000) + "]".repeat(20_000))).isFalse();
	}

	@Test
	void nestingUpToTheLimitIsAccepted() {
		// the envelope object is the first level
		int n = Json.MAX_DEPTH - 1;
		assertThat(Json.parseObject("{\"data\":" + "[".repeat(n) + "]".repeat(n) + "}").get("data")).isInstanceOf(List.class);
		assertThatThrownBy(() -> Json.parseObject("{\"data\":" + "[".repeat(n + 1) + "]".repeat(n + 1) + "}"))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void longNumbersAreRejectedWithoutEchoingThem() {
		String digits = "9".repeat(100_000);
		assertThatThrownBy(() -> Json.parseObject("{\"n\":" + digits + "}")).isInstanceOf(IllegalArgumentException.class)
				.hasMessageNotContaining("999");
	}

	@Test
	void duplicateMembersAreRejected() {
		assertThatThrownBy(() -> Json.parseObject("{\"type\":\"a\",\"type\":\"b\"}")).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Duplicate");
	}

	@Test
	void unicodeEscapesNeedFourHexDigits() {
		assertThat(Json.parseObject("{\"s\":\"\\u0041\"}").get("s")).isEqualTo("A");
		assertThatThrownBy(() -> Json.parseObject("{\"s\":\"\\u+041\"}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"s\":\"\\u00\"}")).isInstanceOf(IllegalArgumentException.class);
	}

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
		Map<String, Object> back = Json.parseObject(Json.write(data));
		assertThat(back).containsEntry("s", "a \"q\" \n\u0001").containsEntry("l", 42L).containsEntry("d", new BigDecimal("1.5"))
				.containsEntry("b", true).containsEntry("n", null).containsEntry("list", List.of(1L, "x"))
				.containsEntry("arr", List.of(1L, 2L)).containsEntry("map", Map.of("k", "v"));
		assertThat(back.keySet()).containsExactly("s", "l", "d", "b", "n", "list", "arr", "map");
	}

	@Test
	void numbersKeepTheirValueExactly() {
		String json = "{\"a\":1.10,\"b\":12345678901234567890,\"c\":1e400,\"d\":-7}";
		Map<String, Object> m = Json.parseObject(json);
		assertThat(m).containsEntry("a", new BigDecimal("1.10")).containsEntry("b", new BigDecimal("12345678901234567890"))
				.containsEntry("c", new BigDecimal("1e400")).containsEntry("d", -7L);
		assertThat(Json.parseObject(Json.write(m))).isEqualTo(m);
	}

	@Test
	void enumsByNameAndTimesAsText() {
		Instant t = Instant.parse("2026-12-14T10:00:00Z");
		String json = Json.write(Map.of("phase", Phase.ACTIVE, "at", t));
		assertThat(Json.parseObject(json)).containsEntry("phase", "ACTIVE").containsEntry("at", "2026-12-14T10:00:00Z");
	}

	@Test
	void nonFiniteNumbersAreNull() {
		assertThat(Json.write(Map.of("x", Double.NaN))).isEqualTo("{\"x\":null}");
		assertThat(Json.write(Map.of("x", Float.POSITIVE_INFINITY))).isEqualTo("{\"x\":null}");
	}

	@Test
	void aLowerLimitIsKeptBothWays() {
		int limit = 32;
		String deep = "{\"a\":".repeat(limit + 1) + "1" + "}".repeat(limit + 1);
		assertThatThrownBy(() -> Json.parseObject(deep, limit)).isInstanceOf(IllegalArgumentException.class);
		assertThat(Json.parseObject(deep)).isNotNull();
		Map<String, Object> m = new LinkedHashMap<>();
		Map<String, Object> cur = m;
		for (int i = 0; i < limit; i++) {
			Map<String, Object> next = new LinkedHashMap<>();
			cur.put("a", next);
			cur = next;
		}
		assertThatThrownBy(() -> Json.write(m, limit)).isInstanceOf(IllegalArgumentException.class);
		assertThat(Json.write(m)).startsWith("{\"a\":");
	}

	@Test
	void garbageIsRefusedWithoutEchoingIt() {
		assertThatThrownBy(() -> Json.parseObject("[1]")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":1} trailing")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":1}{}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":tru}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":\"\\q\"}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":1-2}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\"")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":\"secretpassword\" garbage}")).isInstanceOf(IllegalArgumentException.class)
				.hasMessageNotContaining("garbage").hasMessageNotContaining("secret");
	}

	@Test
	void controlCharactersInStringsAreRefused() {
		assertThatThrownBy(() -> Json.parseObject("{\"x\":\"a\u0001b\"}")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Json.parseObject("{\"x\":\"a\nb\"}")).isInstanceOf(IllegalArgumentException.class);
		assertThat(Json.parseObject("{\"x\":\"a\\nb\"}")).containsEntry("x", "a\nb");
	}

	@Test
	void oneValueOnly() {
		assertThat(Json.isValue("5")).isTrue();
		assertThat(Json.isValue(" \"x\" ")).isTrue();
		assertThat(Json.isValue("[1,{\"a\":[]}]")).isTrue();
		assertThat(Json.isValue("5 6")).isFalse();
		assertThat(Json.isValue("5\"x\"")).isFalse();
		assertThat(Json.isValue("[1]]")).isFalse();
		assertThat(Json.isValue("")).isFalse();
	}

	@Test
	void unicodeEscapesAndSurrogates() {
		assertThat(Json.parseObject("{\"x\":\"\\u00e4\\ud83d\\ude00\"}")).containsEntry("x", "ä😀");
	}

}
