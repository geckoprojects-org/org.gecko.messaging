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

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.grack.nanojson.JsonParserException;
import com.grack.nanojson.JsonReader;
import com.grack.nanojson.JsonWriter;

/**
 * The JSON of messaging: the CloudEvents envelope and the data of events, as maps, lists and
 * scalars. Built on nanojson, bounded against hostile input: nesting and the length of numbers are
 * limited and control characters in strings refused before anything is parsed, a member that
 * appears twice is refused (last-wins would let
 * a second member hide what a first one said), and no error message repeats the input.
 * <p>
 * Read values are {@code Map<String, Object>} (in document order), {@code List<Object>},
 * {@code String}, {@code Boolean}, {@code null} and numbers: {@code Long} for integers that fit,
 * {@code BigDecimal} otherwise, so a number written back keeps its value exactly.
 */
public final class Json {

	/**
	 * Default deepest nesting of arrays and objects, the outermost value counting as the first
	 * level. Keeps hostile input from exhausting the stack of the receiving thread.
	 */
	public static final int MAX_DEPTH = 64;

	/** Longest number token: a long has 20 characters, a decimal of an event is short too. */
	public static final int MAX_NUMBER_LENGTH = 64;

	private Json() {
	}

	// ------------------------------------------------------------------ reading

	/**
	 * Parses a JSON object, nested at most {@link #MAX_DEPTH} deep.
	 *
	 * @param text the JSON text
	 * @return the members
	 * @throws IllegalArgumentException if the text is no JSON object or exceeds a limit
	 */
	public static Map<String, Object> parseObject(String text) {
		return parseObject(text, MAX_DEPTH);
	}

	/**
	 * Parses a JSON object.
	 *
	 * @param text the JSON text
	 * @param maxDepth the deepest nesting, the object counting as the first level
	 * @return the members
	 * @throws IllegalArgumentException if the text is no JSON object or exceeds a limit
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> parseObject(String text, int maxDepth) {
		Object value = parse(text, maxDepth);
		if (!(value instanceof Map)) {
			throw new IllegalArgumentException("Not a JSON object");
		}
		return (Map<String, Object>) value;
	}

	/**
	 * Parses one JSON value, nested at most {@link #MAX_DEPTH} deep.
	 *
	 * @param text the JSON text
	 * @return the value
	 * @throws IllegalArgumentException if the text is no JSON value or exceeds a limit
	 */
	public static Object parse(String text) {
		return parse(text, MAX_DEPTH);
	}

	/**
	 * Parses one JSON value.
	 *
	 * @param text the JSON text
	 * @param maxDepth the deepest nesting, the outermost value counting as the first level
	 * @return the value
	 * @throws IllegalArgumentException if the text is no JSON value or exceeds a limit
	 */
	public static Object parse(String text, int maxDepth) {
		check(text, maxDepth);
		try {
			return read(JsonReader.from(text));
		} catch (JsonParserException e) {
			// nanojson's message quotes the offending token: only the position goes out
			throw new IllegalArgumentException("Invalid JSON at line " + e.getLinePosition() + ", char " + e.getCharPosition());
		}
	}

	/**
	 * Returns whether the text is one valid JSON value within the limits.
	 *
	 * @param text the text
	 * @return {@code true} if valid
	 */
	public static boolean isValue(String text) {
		try {
			parse(text);
			return true;
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * Returns the text of a member's value as it stands in an object: numbers, escapes and space
	 * inside it as its sender wrote them, which a value read and written again is not.
	 *
	 * @param object the text of a JSON object that {@link #parseObject(String)} takes
	 * @param name the name of the member, as it is written in the text
	 * @return the text of the value, {@code null} if no member is written with that name
	 */
	static String memberText(String object, String name) {
		int i = object.indexOf('{') + 1;
		while (true) {
			i = skip(object, i, " \t\r\n,");
			if (i >= object.length() || object.charAt(i) != '"') {
				return null;
			}
			int key = i + 1;
			i = valueEnd(object, i);
			boolean found = i - 1 - key == name.length() && object.startsWith(name, key);
			i = skip(object, i, " \t\r\n:");
			int value = i;
			i = valueEnd(object, i);
			if (found) {
				return object.substring(value, i);
			}
		}
	}

	private static int skip(String text, int from, String chars) {
		int i = from;
		while (i < text.length() && chars.indexOf(text.charAt(i)) >= 0) {
			i++;
		}
		return i;
	}

	/** @return the index after the value that starts at {@code from}, in valid JSON */
	private static int valueEnd(String text, int from) {
		int depth = 0;
		boolean inString = false;
		for (int i = from; i < text.length(); i++) {
			char c = text.charAt(i);
			if (inString) {
				if (c == '\\') {
					i++;
				} else if (c == '"') {
					inString = false;
					if (depth == 0) {
						return i + 1;
					}
				}
				continue;
			}
			switch (c) {
				case '"' -> inString = true;
				case '{', '[' -> depth++;
				case '}', ']' -> {
					if (depth == 0) {
						return i; // of the object around a number or a literal
					}
					if (--depth == 0) {
						return i + 1;
					}
				}
				case ',', ' ', '\t', '\r', '\n' -> {
					if (depth == 0) {
						return i;
					}
				}
				default -> {
					// part of a number or a literal
				}
			}
		}
		return text.length();
	}

	/**
	 * Checks the limits and that the text holds one value, without recursion: the reader below
	 * then never goes deeper than allowed and never stops before trailing content.
	 */
	private static void check(String text, int maxDepth) {
		int depth = 0;
		int number = 0;
		boolean inString = false;
		boolean escaped = false;
		boolean inToken = false;
		boolean seenRoot = false;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (inString) {
				if (escaped) {
					escaped = false;
				} else if (c == '\\') {
					escaped = true;
				} else if (c == '"') {
					inString = false;
				} else if (c < 0x20) {
					throw new IllegalArgumentException("Control character in a JSON string");
				}
				continue;
			}
			if (c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' || (c >= '0' && c <= '9')) {
				if (++number > MAX_NUMBER_LENGTH) {
					throw new IllegalArgumentException("Number longer than " + MAX_NUMBER_LENGTH + " characters");
				}
			} else {
				number = 0;
			}
			boolean ws = c == ' ' || c == '\t' || c == '\n' || c == '\r';
			if (depth == 0) {
				if (ws) {
					inToken = false;
					continue;
				}
				if (c == '}' || c == ']' || (seenRoot && (!inToken || c == '"' || c == '{' || c == '['))) {
					throw new IllegalArgumentException("Trailing content after the JSON value");
				}
				seenRoot = true;
				inToken = c != '"' && c != '{' && c != '[';
			}
			switch (c) {
				case '"' -> inString = true;
				case '{', '[' -> {
					if (++depth > maxDepth) {
						throw new IllegalArgumentException("Nested deeper than " + maxDepth);
					}
				}
				case '}', ']' -> depth--;
				default -> {
					// part of a token
				}
			}
		}
	}

	private static Object read(JsonReader r) throws JsonParserException {
		switch (r.current()) {
			case OBJECT -> {
				r.object();
				Map<String, Object> members = new LinkedHashMap<>();
				while (r.next()) {
					String key = r.key();
					if (members.containsKey(key)) {
						throw new IllegalArgumentException("Duplicate member in JSON object");
					}
					members.put(key, read(r));
				}
				return members;
			}
			case ARRAY -> {
				r.array();
				List<Object> items = new ArrayList<>();
				while (r.next()) {
					items.add(read(r));
				}
				return items;
			}
			case STRING -> {
				return r.string();
			}
			case NUMBER -> {
				return number(r.number().toString());
			}
			case BOOLEAN -> {
				return r.bool();
			}
			default -> {
				r.nul();
				return null;
			}
		}
	}

	private static Number number(String text) {
		if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
			try {
				return Long.valueOf(text);
			} catch (NumberFormatException e) {
				// beyond a long: exact as decimal
			}
		}
		return new BigDecimal(text);
	}

	// ------------------------------------------------------------------ writing

	/**
	 * Writes a value, nested at most {@link #MAX_DEPTH} deep.
	 *
	 * @param value the value
	 * @return the JSON text
	 * @throws IllegalArgumentException if the value is nested too deep
	 * @see #write(Object, int)
	 */
	public static String write(Object value) {
		return write(value, MAX_DEPTH);
	}

	/**
	 * Writes a value: maps (keys as text), collections and arrays, strings, numbers and booleans as
	 * JSON; enums by name, dates and times as ISO text, other objects as their text; non-finite
	 * numbers as {@code null}.
	 *
	 * @param value the value
	 * @param maxDepth the deepest nesting, the outermost value counting as the first level
	 * @return the JSON text
	 * @throws IllegalArgumentException if the value is nested deeper than {@code maxDepth}
	 */
	public static String write(Object value, int maxDepth) {
		return JsonWriter.string(plain(value, 1, maxDepth));
	}

	/** The value in the types nanojson writes. */
	private static Object plain(Object v, int depth, int maxDepth) {
		if (v == null || v instanceof String || v instanceof Boolean) {
			return v;
		}
		if (v instanceof Double d) {
			return d.isNaN() || d.isInfinite() ? null : d;
		}
		if (v instanceof Float f) {
			return f.isNaN() || f.isInfinite() ? null : f;
		}
		if (v instanceof Number) {
			return v;
		}
		if (v instanceof Enum<?> e) {
			return e.name();
		}
		if (v instanceof Date d) {
			return d.toInstant().toString();
		}
		if (v instanceof TemporalAccessor) {
			return v.toString();
		}
		if (v instanceof Map<?, ?> m) {
			nest(depth, maxDepth);
			Map<String, Object> out = new LinkedHashMap<>();
			for (Map.Entry<?, ?> e : m.entrySet()) {
				out.put(String.valueOf(e.getKey()), plain(e.getValue(), depth + 1, maxDepth));
			}
			return out;
		}
		if (v instanceof Collection<?> c) {
			nest(depth, maxDepth);
			List<Object> out = new ArrayList<>(c.size());
			for (Object o : c) {
				out.add(plain(o, depth + 1, maxDepth));
			}
			return out;
		}
		if (v.getClass().isArray()) {
			nest(depth, maxDepth);
			int n = Array.getLength(v);
			List<Object> out = new ArrayList<>(n);
			for (int i = 0; i < n; i++) {
				out.add(plain(Array.get(v, i), depth + 1, maxDepth));
			}
			return out;
		}
		return v.toString();
	}

	private static void nest(int depth, int maxDepth) {
		if (depth > maxDepth) {
			throw new IllegalArgumentException("Nested deeper than " + maxDepth);
		}
	}

	/**
	 * Appends a quoted JSON string.
	 *
	 * @param b the target
	 * @param value the string
	 */
	public static void quote(StringBuilder b, String value) {
		b.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> b.append("\\\"");
				case '\\' -> b.append("\\\\");
				case '\n' -> b.append("\\n");
				case '\r' -> b.append("\\r");
				case '\t' -> b.append("\\t");
				case '\b' -> b.append("\\b");
				case '\f' -> b.append("\\f");
				default -> {
					if (c < 0x20) {
						b.append(String.format("\\u%04x", (int) c));
					} else {
						b.append(c);
					}
				}
			}
		}
		b.append('"');
	}

}
