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
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class FieldsTest {

	private static Fields fields(String allowed, String required, String types) {
		Map<String, Object> props = new HashMap<>(Map.of(TOPIC, "a/b", CHANNEL, "c", CLOUDEVENT_TYPE, "t", MESSAGING_TARGET, "(osgi.messaging.name=main)", FIELDS,
				allowed));
		if (required != null) {
			props.put(FIELDS_REQUIRED, required);
		}
		if (types != null) {
			props.put(FIELDS_TYPES, types);
		}
		return new RouteSettings(props).fields;
	}

	@Test
	void onlyAllowedFieldsPass() {
		Fields f = fields("a, meta.owner", null, null);
		Map<String, Object> out = f.filter(Map.of("a", 1, "secret", "x", "meta", Map.of("owner", "o", "token", "t")));
		assertThat(out).containsOnlyKeys("a", "meta");
		assertThat(out.get("meta")).isEqualTo(Map.of("owner", "o"));
	}

	@Test
	void aFilteredPathOverAScalarDoesNotPass() {
		assertThat(fields("meta.owner", null, null).filter(Map.of("meta", "plain"))).isEmpty();
	}

	@Test
	void aWholeFieldWinsOverItsParts() {
		assertThat(fields("meta.owner, meta", null, null).filter(Map.of("meta", Map.of("owner", "o", "x", 1))).get("meta"))
				.isEqualTo(Map.of("owner", "o", "x", 1));
	}

	@Test
	void othersAreDetected() {
		Fields f = fields("a, meta.owner", null, null);
		assertThat(f.hasOthers(Map.of("a", 1))).isFalse();
		assertThat(f.hasOthers(Map.of("a", 1, "b", 2))).isTrue();
		assertThat(f.hasOthers(Map.of("meta", Map.of("token", "t")))).isTrue();
	}

	@Test
	void aWholeNumberIsADoubleToo() {
		// JSON has one number type: a sender writes 21 for 21.0
		Fields f = fields("t", null, "t:double");
		assertThat(f.mistyped(Map.of("t", 21L))).isNull();
		assertThat(f.mistyped(Map.of("t", 21.5))).isNull();
		assertThat(f.mistyped(Map.of("t", "21"))).isEqualTo("t");
	}

	@Test
	void requiredAndTypes() {
		Fields f = fields("id, n, meta.owner", "id, meta.owner", "n:long, id:string");
		assertThat(f.missing(Map.of("id", "1", "meta", Map.of("owner", "o")))).isNull();
		assertThat(f.missing(Map.of("id", "1"))).isEqualTo("meta.owner");
		assertThat(f.mistyped(Map.of("id", "1", "n", 2L))).isNull();
		assertThat(f.mistyped(Map.of("id", "1", "n", "two"))).isEqualTo("n");
	}

	@Test
	void misconfigurationsFailTheRoute() {
		assertThatThrownBy(() -> fields("a", "b", null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> fields("a", null, "a:text")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> fields("a..b", null, null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void routeSettingsAreChecked() {
		Map<String, Object> ok = Map.of(TOPIC, "org/example/apps/installation", CHANNEL, "events/apps", CLOUDEVENT_TYPE, "t",
				MESSAGING_TARGET, "(osgi.messaging.name=main)", FIELDS,
				new String[] { "a", "b" });
		RouteSettings s = new RouteSettings(ok);
		assertThat(s.maxSize).isEqualTo(DEFAULT_MAX_SIZE);
		assertThat(RouteSettings.list(new String[] { "a, b", "c" })).isEqualTo(List.of("a", "b", "c"));
		assertThatThrownBy(() -> new RouteSettings(with(ok, TOPIC, "org/*"))).hasMessageContaining("wildcards");
		assertThatThrownBy(() -> new RouteSettings(with(ok, CHANNEL, "events/#"))).hasMessageContaining("wildcard");
		assertThatThrownBy(() -> new RouteSettings(with(ok, CHANNEL, "events.*"))).hasMessageContaining("wildcard");
		assertThatThrownBy(() -> new RouteSettings(with(ok, MAX_SIZE, "0"))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new RouteSettings(with(ok, CLOUDEVENT_ATTRIBUTES, "id->" + IMPORTED_ID_FIELD)))
				.hasMessageContaining("reserved");
		Map<String, Object> noFields = new HashMap<>(ok);
		noFields.remove(FIELDS);
		assertThatThrownBy(() -> new RouteSettings(noFields)).hasMessageContaining("allow-list");
	}

	private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
		Map<String, Object> m = new HashMap<>(base);
		m.put(key, value);
		return m;
	}

	@Test
	void eventIdsAreUniqueAndOwnOnesRecognised() {
		String a = EventIds.next();
		String b = EventIds.next();
		assertThat(a).isNotEqualTo(b).startsWith(EventIds.BRIDGE_ID + "~");
		assertThat(EventIds.isOwn(a)).isTrue();
		assertThat(EventIds.isOwn("other~1")).isFalse();
		assertThat(EventIds.isOwn(null)).isFalse();
	}

	@Test
	void theBridgeFieldsAreReserved() {
		for (String reserved : List.of(IMPORTED_ID_FIELD, RELAYED_FIELD)) {
			assertThatThrownBy(() -> fields("a, " + reserved, null, null)).hasMessageContaining(reserved);
			Map<String, Object> props = new HashMap<>(
					Map.of(TOPIC, "a/b", CHANNEL, "c", CLOUDEVENT_TYPE, "t", MESSAGING_TARGET, "(osgi.messaging.name=main)", FIELDS, "a",
							CLOUDEVENT_ATTRIBUTES, "id->" + reserved));
			assertThatThrownBy(() -> new RouteSettings(props)).hasMessageContaining(reserved);
		}
	}

}
