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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The fields of a route: the allow-list as a tree of paths, the required fields and the field
 * types.
 */
final class Fields {

	/** A node of the allow-list: {@code null} children for a field that passes whole. */
	private record Node(Map<String, Node> children) {
	}

	private static final Set<String> TYPES = Set.of("string", "long", "double", "number", "boolean", "map", "list");

	private final Map<String, Node> allowed;
	private final List<String> required;
	private final Map<String, String> types;

	/**
	 * @param allowed the allowed paths, dotted for nested maps
	 * @param required the required paths
	 * @param types path to type
	 * @throws IllegalArgumentException for an empty path, a required or typed path that is not
	 *             allowed, or an unknown type
	 */
	Fields(List<String> allowed, List<String> required, Map<String, String> types) {
		this.allowed = new LinkedHashMap<>();
		for (String path : allowed) {
			add(this.allowed, split(path), 0);
		}
		for (String path : required) {
			if (!isAllowed(path)) {
				throw new IllegalArgumentException("The required field " + path + " is not in the allow-list");
			}
		}
		for (Map.Entry<String, String> e : types.entrySet()) {
			if (!isAllowed(e.getKey())) {
				throw new IllegalArgumentException("The typed field " + e.getKey() + " is not in the allow-list");
			}
			if (!TYPES.contains(e.getValue())) {
				throw new IllegalArgumentException("Unknown field type " + e.getValue() + ", one of " + TYPES);
			}
		}
		this.required = List.copyOf(required);
		this.types = Map.copyOf(types);
	}

	private static String[] split(String path) {
		String[] parts = path.split("\\.", -1);
		for (String p : parts) {
			if (p.isEmpty()) {
				throw new IllegalArgumentException("Empty segment in the field path " + path);
			}
		}
		return parts;
	}

	private static void add(Map<String, Node> level, String[] path, int i) {
		String name = path[i];
		if (i == path.length - 1) {
			// the whole field passes, also what was allowed below it
			level.put(name, new Node(null));
			return;
		}
		Node n = level.get(name);
		if (n != null && n.children() == null) {
			return;
		}
		if (n == null) {
			n = new Node(new LinkedHashMap<>());
			level.put(name, n);
		}
		add(n.children(), path, i + 1);
	}

	private boolean isAllowed(String path) {
		Map<String, Node> level = allowed;
		for (String p : split(path)) {
			Node n = level.get(p);
			if (n == null) {
				return false;
			}
			if (n.children() == null) {
				return true;
			}
			level = n.children();
		}
		// a path to a map of which only parts are allowed
		return true;
	}

	/** @return {@code true} if nothing is allowed */
	boolean isEmpty() {
		return allowed.isEmpty();
	}

	/**
	 * @param data the event data
	 * @return a new map with the allowed fields only; nested maps are copied as far as they are
	 *         filtered
	 */
	Map<String, Object> filter(Map<String, ?> data) {
		return filter(allowed, data);
	}

	private static Map<String, Object> filter(Map<String, Node> level, Map<?, ?> data) {
		Map<String, Object> out = new LinkedHashMap<>();
		for (Map.Entry<String, Node> e : level.entrySet()) {
			if (!data.containsKey(e.getKey())) {
				continue;
			}
			Object v = data.get(e.getKey());
			if (e.getValue().children() == null) {
				out.put(e.getKey(), v);
			} else if (v instanceof Map<?, ?> m) {
				out.put(e.getKey(), filter(e.getValue().children(), m));
			}
			// a value that is no map where a map is filtered does not pass
		}
		return out;
	}

	/**
	 * @param data the event data
	 * @return {@code true} if the data has fields outside the allow-list
	 */
	boolean hasOthers(Map<String, ?> data) {
		return hasOthers(allowed, data);
	}

	private static boolean hasOthers(Map<String, Node> level, Map<?, ?> data) {
		for (Map.Entry<?, ?> e : data.entrySet()) {
			Node n = level.get(String.valueOf(e.getKey()));
			if (n == null) {
				return true;
			}
			if (n.children() != null && (!(e.getValue() instanceof Map<?, ?> m) || hasOthers(n.children(), m))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * @param data filtered data
	 * @return the first required field missing (absent or {@code null}), {@code null} if none
	 */
	String missing(Map<String, ?> data) {
		for (String path : required) {
			if (get(data, path) == null) {
				return path;
			}
		}
		return null;
	}

	/**
	 * @param data filtered data
	 * @return the first present field whose value has another type than configured, {@code null}
	 *         if none
	 */
	String mistyped(Map<String, ?> data) {
		for (Map.Entry<String, String> e : types.entrySet()) {
			Object v = get(data, e.getKey());
			if (v != null && !is(v, e.getValue())) {
				return e.getKey();
			}
		}
		return null;
	}

	private static boolean is(Object v, String type) {
		return switch (type) {
			case "string" -> v instanceof String;
			case "long" -> v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte;
			// a whole number is one too: JSON has one number type, and 21.0 is written as 21
			case "double" -> v instanceof Double || v instanceof Float || v instanceof Long || v instanceof Integer || v instanceof Short
					|| v instanceof Byte;
			case "number" -> v instanceof Number;
			case "boolean" -> v instanceof Boolean;
			case "map" -> v instanceof Map;
			case "list" -> v instanceof Collection || v.getClass().isArray();
			default -> false;
		};
	}

	private static Object get(Map<String, ?> data, String path) {
		Object v = data;
		for (String p : split(path)) {
			if (!(v instanceof Map<?, ?> m)) {
				return null;
			}
			v = m.get(p);
		}
		return v;
	}

}
