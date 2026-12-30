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

import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The configuration of a route, checked: what is missing or malformed fails the route.
 */
final class RouteSettings {

	final String topic;
	final String channel;
	final String type;
	final Fields fields;
	final long maxSize;
	/** Attribute to field, inbound. */
	final Map<String, String> attributes;
	final boolean strict;

	RouteSettings(Map<String, ?> props) {
		this.topic = required(props, TOPIC);
		this.channel = required(props, CHANNEL);
		this.type = required(props, CLOUDEVENT_TYPE);
		// without it the route would bind to any instance, a public broker included
		required(props, MESSAGING_TARGET);
		if (!topic.matches("[\\w-]+(/[\\w-]+)*")) {
			// the token grammar of typed event topics, and no wildcard
			throw new IllegalArgumentException("Invalid typed event topic " + topic + ", wildcards are not allowed");
		}
		for (String segment : channel.split("[/.]", -1)) {
			if (segment.equals("+") || segment.equals("#") || segment.equals("*") || segment.isEmpty()) {
				throw new IllegalArgumentException("Invalid channel " + channel + ": empty segment or wildcard");
			}
		}
		if (!props.containsKey(FIELDS)) {
			throw new IllegalArgumentException("A route needs an allow-list (" + FIELDS + ")");
		}
		this.fields = new Fields(list(props.get(FIELDS)), list(props.get(FIELDS_REQUIRED)), pairs(props.get(FIELDS_TYPES), ":"));
		if (fields.isEmpty()) {
			// an allow-list without an entry would pass every event on, emptied
			throw new IllegalArgumentException("The allow-list of a route (" + FIELDS + ") names no field");
		}
		Object size = props.get(MAX_SIZE);
		this.maxSize = size == null ? DEFAULT_MAX_SIZE : Long.parseLong(size.toString().trim());
		if (maxSize <= 0) {
			throw new IllegalArgumentException(MAX_SIZE + " must be positive");
		}
		this.attributes = pairs(props.get(CLOUDEVENT_ATTRIBUTES), "->");
		for (String field : attributes.values()) {
			if (field.indexOf('.') >= 0) {
				// elsewhere a dot leads into a nested map, and its type would be looked for there
				throw new IllegalArgumentException("An attribute goes into a field of the event itself, not into " + field);
			}
		}
		List<String> named = new ArrayList<>(list(props.get(FIELDS)));
		named.addAll(attributes.values());
		for (String field : named) {
			if (field.equals(IMPORTED_ID_FIELD) || field.equals(RELAYED_FIELD)) {
				throw new IllegalArgumentException(field + " is reserved");
			}
		}
		this.strict = bool(props, STRICT);
	}

	/** {@code yes} or a typing error must not switch a protection off unnoticed. */
	static boolean bool(Map<String, ?> props, String key) {
		Object v = props.get(key);
		String s = v == null ? "" : v.toString().trim();
		if (s.isEmpty() || s.equalsIgnoreCase("false")) {
			return false;
		}
		if (s.equalsIgnoreCase("true")) {
			return true;
		}
		throw new IllegalArgumentException(key + " must be true or false, not '" + s + "'");
	}

	private static String required(Map<String, ?> props, String key) {
		Object v = props.get(key);
		if (v instanceof String[] a) {
			v = a.length == 0 ? null : a[0];
		}
		if (v == null || v.toString().isBlank()) {
			throw new IllegalArgumentException("A route needs " + key);
		}
		return v.toString().trim();
	}

	/** @return the entries of a comma-separated string, a String array or a collection */
	static List<String> list(Object v) {
		List<String> out = new ArrayList<>();
		if (v == null) {
			return out;
		}
		Collection<?> items = v instanceof String[] a ? List.of(a) : v instanceof Collection<?> c ? c : List.of(v.toString().split(","));
		for (Object item : items) {
			for (String part : String.valueOf(item).split(",")) {
				String t = part.trim();
				if (!t.isEmpty()) {
					out.add(t);
				}
			}
		}
		return out;
	}

	private static Map<String, String> pairs(Object v, String separator) {
		Map<String, String> out = new LinkedHashMap<>();
		for (String entry : list(v)) {
			int i = entry.indexOf(separator);
			if (i <= 0 || i + separator.length() >= entry.length()) {
				throw new IllegalArgumentException("Expected key" + separator + "value, not " + entry);
			}
			out.put(entry.substring(0, i).trim(), entry.substring(i + separator.length()).trim());
		}
		return out;
	}

}
