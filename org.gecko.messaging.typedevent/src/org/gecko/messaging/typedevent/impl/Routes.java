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

import java.util.Collection;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;

/** What inbound and outbound routes share. */
final class Routes {

	private Routes() {
	}

	/**
	 * @param instance the service properties of the messaging instance
	 * @throws IllegalArgumentException if the instance does not announce {@code cloudEvents}
	 */
	static void requireCloudEvents(Map<String, ?> instance) {
		Object features = instance.get(MESSAGING_FEATURE_PROPERTY);
		Collection<?> all = features instanceof String[] a ? List.of(a) : features instanceof Collection<?> c ? c : List.of(String.valueOf(features));
		if (!all.contains(FEATURE_CLOUD_EVENTS)) {
			throw new IllegalArgumentException("The messaging instance " + instance.get("osgi.messaging.name")
					+ " does not announce cloudEvents; configure it with cloudEvents=structured or binary");
		}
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

}
