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
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.CHANNEL;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.STRICT;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.CLOUDEVENT_ATTRIBUTES;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.CLOUDEVENT_TYPE;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.FIELDS;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.MESSAGING_TARGET;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.TOPIC;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** What a route must be told. */
class RouteSettingsTest {

	private static Map<String, Object> route() {
		Map<String, Object> props = new HashMap<>();
		props.put(TOPIC, "a/b");
		props.put(CHANNEL, "a/b");
		props.put(CLOUDEVENT_TYPE, "t");
		props.put(FIELDS, "x");
		props.put(MESSAGING_TARGET, "(osgi.messaging.name=main)");
		return props;
	}

	@Test
	void aRouteNamesItsInstance() {
		assertThat(new RouteSettings(route()).channel).isEqualTo("a/b");
		for (Object none : new Object[] { null, "", " " }) {
			Map<String, Object> props = route();
			props.put(MESSAGING_TARGET, none);
			assertThatThrownBy(() -> new RouteSettings(props)).as("target '%s'", none).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining(MESSAGING_TARGET);
		}
	}

	/** Anything but "true" meant "not strict", the unsafe side. */
	@Test
	void strictIsTrueOrFalse() {
		Map<String, Object> props = route();
		assertThat(new RouteSettings(props).strict).isFalse();
		for (Object yes : new Object[] { true, "true", " TRUE " }) {
			props.put(STRICT, yes);
			assertThat(new RouteSettings(props).strict).as("'%s'", yes).isTrue();
		}
		props.put(STRICT, "false");
		assertThat(new RouteSettings(props).strict).isFalse();
		for (Object unclear : new Object[] { "yes", "1", "ture" }) {
			props.put(STRICT, unclear);
			assertThatThrownBy(() -> new RouteSettings(props)).as("'%s'", unclear).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining(STRICT);
		}
	}

	/** The name became a key with a dot, which the types of the fields, read as paths, did not check. */
	@Test
	void anAttributeGoesIntoAFieldOfTheEventItself() {
		Map<String, Object> props = route();
		props.put(CLOUDEVENT_ATTRIBUTES, "subject->node");
		assertThat(new RouteSettings(props).attributes).containsEntry("subject", "node");
		props.put(CLOUDEVENT_ATTRIBUTES, "subject->node.id");
		assertThatThrownBy(() -> new RouteSettings(props)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("node.id");
	}

	@Test
	void anAllowListNamesAField() {
		for (Object none : new Object[] { "", " ", " , " }) {
			Map<String, Object> props = route();
			props.put(FIELDS, none);
			assertThatThrownBy(() -> new RouteSettings(props)).as("fields '%s'", none).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining(FIELDS);
		}
	}

}
