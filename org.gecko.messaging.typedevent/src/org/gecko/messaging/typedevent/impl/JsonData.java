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

import java.lang.reflect.Array;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON of event data: maps, lists and scalars. No dependency, no reflection beyond arrays; the
 * nesting and the length of numbers are bounded, so hostile data cannot exhaust the stack of the
 * receiving thread.
 */
final class JsonData {

	/** Deepest nesting of maps and lists, the event map counting as the first level. */
	static final int MAX_DEPTH = 32;

	/** Longest number token. */
	static final int MAX_NUMBER_LENGTH = 64;

	private final String s;
	private int pos;

	private JsonData(String s) {
		this.s = s;
	}

	// ------------------------------------------------------------------ writing

	/**
	 * Writes event data. Enums are written by name, dates and times as ISO text, other objects as
	 * their text; non-finite numbers as {@code null}.
	 *
	 * @param data the data
	 * @return the JSON object
	 * @throws IllegalArgumentException if the data is nested deeper than {@link #MAX_DEPTH}
	 */
	static String write(Map<String, ?> data) {
		StringBuilder b = new StringBuilder();
		value(b, data, 1);
		return b.toString();
	}

	private static void value(StringBuilder b, Object v, int depth) {
		if (v == null) {
			b.append("null");
		} else if (v instanceof Map<?, ?> m) {
			nest(depth);
			b.append('{');
			boolean first = true;
			for (Map.Entry<?, ?> e : m.entrySet()) {
				if (!first) {
					b.append(',');
				}
				first = false;
				quote(b, String.valueOf(e.getKey()));
				b.append(':');
				value(b, e.getValue(), depth + 1);
			}
			b.append('}');
		} else if (v instanceof Collection<?> c) {
			nest(depth);
			b.append('[');
			boolean first = true;
			for (Object o : c) {
				if (!first) {
					b.append(',');
				}
				first = false;
				value(b, o, depth + 1);
			}
			b.append(']');
		} else if (v.getClass().isArray()) {
			nest(depth);
			b.append('[');
			for (int i = 0, n = Array.getLength(v); i < n; i++) {
				if (i > 0) {
					b.append(',');
				}
				value(b, Array.get(v, i), depth + 1);
			}
			b.append(']');
		} else if (v instanceof Boolean) {
			b.append(v);
		} else if (v instanceof Double d && (d.isNaN() || d.isInfinite()) || v instanceof Float f && (f.isNaN() || f.isInfinite())) {
			b.append("null");
		} else if (v instanceof Number) {
			b.append(v);
		} else if (v instanceof Enum<?> e) {
			quote(b, e.name());
		} else if (v instanceof Date d) {
			quote(b, d.toInstant().toString());
		} else if (v instanceof TemporalAccessor) {
			quote(b, v.toString());
		} else {
			quote(b, v.toString());
		}
	}

	private static void nest(int depth) {
		if (depth > MAX_DEPTH) {
			throw new IllegalArgumentException("Event data nested deeper than " + MAX_DEPTH);
		}
	}

	static void quote(StringBuilder b, String value) {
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
					if (c < 0x20 || c == 0x2028 || c == 0x2029) {
						b.append(String.format("\\u%04x", (int) c));
					} else {
						b.append(c);
					}
				}
			}
		}
		b.append('"');
	}

	// ------------------------------------------------------------------ reading

	/**
	 * Parses a JSON object.
	 *
	 * @param text the JSON text
	 * @return the members: {@code String}, {@code Long}, {@code Double}, {@code Boolean},
	 *         {@code null}, {@code Map} and {@code List}
	 * @throws IllegalArgumentException if the text is no JSON object, or nested too deep
	 */
	static Map<String, Object> parseObject(String text) {
		JsonData p = new JsonData(text);
		p.ws();
		if (p.peek() != '{') {
			throw p.error("Not a JSON object");
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> result = (Map<String, Object>) p.value(1);
		p.ws();
		if (p.pos != p.s.length()) {
			throw p.error("Trailing content");
		}
		return result;
	}

	private Object value(int depth) {
		ws();
		char c = peek();
		switch (c) {
			case '{':
				return object(depth);
			case '[':
				return array(depth);
			case '"':
				return string();
			case 't':
				literal("true");
				return Boolean.TRUE;
			case 'f':
				literal("false");
				return Boolean.FALSE;
			case 'n':
				literal("null");
				return null;
			default:
				if (c == '-' || c >= '0' && c <= '9') {
					return number();
				}
				throw error("Unexpected character");
		}
	}

	private Map<String, Object> object(int depth) {
		nestRead(depth);
		pos++;
		Map<String, Object> m = new LinkedHashMap<>();
		ws();
		if (peek() == '}') {
			pos++;
			return m;
		}
		while (true) {
			ws();
			if (peek() != '"') {
				throw error("Expected a member name");
			}
			String key = string();
			ws();
			expect(':');
			m.put(key, value(depth + 1));
			ws();
			char c = next();
			if (c == '}') {
				return m;
			}
			if (c != ',') {
				throw error("Expected , or }");
			}
		}
	}

	private List<Object> array(int depth) {
		nestRead(depth);
		pos++;
		List<Object> l = new ArrayList<>();
		ws();
		if (peek() == ']') {
			pos++;
			return l;
		}
		while (true) {
			l.add(value(depth + 1));
			ws();
			char c = next();
			if (c == ']') {
				return l;
			}
			if (c != ',') {
				throw error("Expected , or ]");
			}
		}
	}

	private void nestRead(int depth) {
		if (depth > MAX_DEPTH) {
			throw error("Nested deeper than " + MAX_DEPTH);
		}
	}

	private String string() {
		pos++;
		StringBuilder b = new StringBuilder();
		while (true) {
			char c = next();
			if (c == '"') {
				return b.toString();
			}
			if (c < 0x20) {
				throw error("Control character in string");
			}
			if (c != '\\') {
				b.append(c);
				continue;
			}
			char e = next();
			switch (e) {
				case '"', '\\', '/' -> b.append(e);
				case 'b' -> b.append('\b');
				case 'f' -> b.append('\f');
				case 'n' -> b.append('\n');
				case 'r' -> b.append('\r');
				case 't' -> b.append('\t');
				case 'u' -> {
					if (pos + 4 > s.length()) {
						throw error("Short unicode escape");
					}
					try {
						b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
					} catch (NumberFormatException x) {
						throw error("Invalid unicode escape");
					}
					pos += 4;
				}
				default -> throw error("Invalid escape");
			}
		}
	}

	private Object number() {
		int start = pos;
		if (peek() == '-') {
			pos++;
		}
		boolean decimal = false;
		while (pos < s.length()) {
			char c = s.charAt(pos);
			if (c >= '0' && c <= '9') {
				pos++;
			} else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
				decimal = true;
				pos++;
			} else {
				break;
			}
			if (pos - start > MAX_NUMBER_LENGTH) {
				throw error("Number longer than " + MAX_NUMBER_LENGTH + " characters");
			}
		}
		String t = s.substring(start, pos);
		try {
			if (!decimal) {
				try {
					return Long.valueOf(t);
				} catch (NumberFormatException tooLarge) {
					return Double.valueOf(t);
				}
			}
			return Double.valueOf(t);
		} catch (NumberFormatException e) {
			throw error("Invalid number");
		}
	}

	private void literal(String word) {
		if (!s.startsWith(word, pos)) {
			throw error("Unexpected literal");
		}
		pos += word.length();
	}

	private void expect(char c) {
		if (next() != c) {
			throw error("Expected " + c);
		}
	}

	private char peek() {
		if (pos >= s.length()) {
			throw error("Unexpected end");
		}
		return s.charAt(pos);
	}

	private char next() {
		char c = peek();
		pos++;
		return c;
	}

	private void ws() {
		while (pos < s.length()) {
			char c = s.charAt(pos);
			if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
				return;
			}
			pos++;
		}
	}

	private IllegalArgumentException error(String what) {
		// no part of the input in the message: it is remote data
		return new IllegalArgumentException(what + " at position " + pos);
	}

}
