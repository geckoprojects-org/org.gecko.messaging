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

import static org.gecko.messaging.api.MessagingConstants.FEATURE_CLOUD_EVENTS;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_FEATURE_PROPERTY;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;

/** What inbound and outbound routes share. */
final class Routes {

	/** Deepest nesting of event data, the event map counting as the first level. */
	static final int MAX_DEPTH = 32;

	private Routes() {
	}

	/**
	 * @param instance the service properties of the messaging instance
	 * @throws IllegalArgumentException if the instance does not announce {@code cloudEvents}
	 */
	static void requireCloudEvents(Map<String, ?> instance) {
		if (!features(instance).contains(FEATURE_CLOUD_EVENTS)) {
			throw new IllegalArgumentException("The messaging instance " + instance.get("osgi.messaging.name")
					+ " does not announce cloudEvents; configure it with cloudEvents=structured or binary");
		}
	}

	/** @return the features a messaging instance announces in its service properties */
	static Collection<?> features(Map<String, ?> instance) {
		Object features = instance.get(MESSAGING_FEATURE_PROPERTY);
		return features instanceof String[] a ? List.of(a) : features instanceof Collection<?> c ? c : List.of(String.valueOf(features));
	}

	/** @return the route's configuration as service properties, without the DS and CM keys */
	static Hashtable<String, Object> serviceProperties(Map<String, Object> properties) {
		Hashtable<String, Object> props = new Hashtable<>();
		properties.forEach((k, v) -> {
			if (v != null && !k.startsWith("component.") && !k.startsWith("service.") && !k.startsWith(".")
					&& !k.equals("objectClass") && !k.startsWith("event.")) {
				props.put(k, v);
			}
		});
		return props;
	}

	/**
	 * Gives decimals as {@code Double}, as the bridge documents its JSON types: {@code Long},
	 * {@code Double}, {@code String}, {@code Boolean}, maps and lists.
	 *
	 * @param data the data as read
	 * @return the same maps and lists, decimals replaced
	 */
	@SuppressWarnings("unchecked")
	static <T> T decimalsAsDouble(T data) {
		if (data instanceof BigDecimal d) {
			return (T) Double.valueOf(d.doubleValue());
		}
		if (data instanceof Map<?, ?> m) {
			((Map<Object, Object>) m).replaceAll((k, v) -> decimalsAsDouble(v));
		} else if (data instanceof List<?> l) {
			((List<Object>) l).replaceAll(Routes::decimalsAsDouble);
		}
		return data;
	}

}
