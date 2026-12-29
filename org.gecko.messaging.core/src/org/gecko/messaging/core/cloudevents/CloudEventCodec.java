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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.gecko.messaging.api.cloudevents.CloudEventConstants.EXTENSION_CONTENT_ENCODING;
import static org.gecko.messaging.api.cloudevents.CloudEventConstants.EXTENSION_CORRELATION_ID;
import static org.gecko.messaging.api.cloudevents.CloudEventConstants.EXTENSION_REPLY_TO;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.cloudevents.CloudEvent;
import org.gecko.messaging.api.cloudevents.CloudEventConstants;
import org.gecko.messaging.core.SimpleCloudEvent;

/**
 * Encodes and decodes CloudEvents in the binary and structured content modes.
 */
public final class CloudEventCodec {

	/** The context attributes with their own place in a CloudEvent. */
	private static final Set<String> CORE = Set.of("specversion", "id", "source", "type", "subject", "dataschema", "time",
			"datacontenttype", "data", "data_base64");

	private CloudEventCodec() {
		// static only
	}

	/**
	 * The decoded content of a structured CloudEvent.
	 *
	 * @param cloudEvent the attributes
	 * @param contentType {@code datacontenttype}, or {@code null}
	 * @param correlationId the {@code correlationid} extension, or {@code null}
	 * @param replyTo the {@code replyto} extension, or {@code null}
	 * @param contentEncoding the {@code contentencoding} extension, or {@code null}
	 * @param data the data bytes
	 */
	public record Structured(CloudEvent cloudEvent, String contentType, String correlationId, String replyTo,
			String contentEncoding, byte[] data) {
	}

	/**
	 * The decoded binary CloudEvent: the attributes and the headers that are no attributes.
	 *
	 * @param cloudEvent the attributes, {@code null} if the headers carry no CloudEvent
	 * @param otherHeaders the remaining headers
	 */
	public record Binary(CloudEvent cloudEvent, Map<String, Object> otherHeaders) {
	}

	/**
	 * Returns a valid CloudEvents attribute name for a header name: lower case letters and digits.
	 *
	 * @param name the header name
	 * @return the attribute name
	 */
	public static String attributeName(String name) {
		StringBuilder b = new StringBuilder(name.length());
		for (char c : name.toLowerCase(Locale.ROOT).toCharArray()) {
			if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
				b.append(c);
			}
		}
		if (b.isEmpty()) {
			throw new MessagingException("'" + printable(name) + "' gives no valid CloudEvents attribute name");
		}
		return b.toString();
	}

	/** The extension attributes the message context fills in the structured mode. */
	private static final Set<String> CONTEXT = Set.of(EXTENSION_CORRELATION_ID, EXTENSION_REPLY_TO, EXTENSION_CONTENT_ENCODING);

	/**
	 * Returns the extensions of an event under their attribute names, and refuses what the receiver
	 * could not read or would read as something else: a name that is an attribute of the event
	 * itself (in the structured mode also one the message context fills), two names that give the
	 * same attribute name, and a number that JSON cannot carry. Refused here the publisher learns
	 * of it; sent, every receiver would drop the message or take the value for the event's own.
	 */
	private static Map<String, Object> extensions(CloudEvent ce, boolean structured) {
		Map<String, Object> checked = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : ce.getExtensions().entrySet()) {
			String name = attributeName(e.getKey());
			if (CORE.contains(name) || structured && CONTEXT.contains(name)) {
				throw new MessagingException("The header '" + printable(e.getKey()) + "' takes the name of the CloudEvents attribute '"
						+ name + "'");
			}
			Object v = e.getValue();
			if (v instanceof Double d && !Double.isFinite(d) || v instanceof Float f && !Float.isFinite(f)) {
				throw new MessagingException("The header '" + printable(e.getKey()) + "' is no finite number");
			}
			if (checked.containsKey(name)) {
				throw new MessagingException("The header '" + printable(e.getKey()) + "' and another one give the same CloudEvents"
						+ " attribute name '" + name + "'");
			}
			checked.put(name, v);
		}
		return checked;
	}

	/**
	 * Returns the attributes of a CloudEvent as protocol headers (binary mode). The
	 * {@code datacontenttype} is left out: it travels as the content type of the protocol.
	 *
	 * @param ce the CloudEvent
	 * @param prefix the header prefix of the protocol binding, e.g. {@code cloudEvents:}
	 * @return the headers
	 */
	public static Map<String, Object> toBinaryHeaders(CloudEvent ce, String prefix) {
		Map<String, Object> h = new LinkedHashMap<>();
		h.put(prefix + "specversion", ce.getSpecVersion());
		h.put(prefix + "id", ce.getId());
		h.put(prefix + "source", ce.getSource());
		h.put(prefix + "type", ce.getType());
		putIfSet(h, prefix + "subject", ce.getSubject());
		putIfSet(h, prefix + "dataschema", ce.getDataSchema());
		putIfSet(h, prefix + "time", timestamp(ce.getTime()));
		extensions(ce, false).forEach((k, v) -> h.put(prefix + k, v));
		return h;
	}

	/**
	 * Reads a CloudEvent from protocol headers (binary mode).
	 *
	 * @param headers the headers of the received message
	 * @param prefix the header prefix of the protocol binding
	 * @return the decoded event; its {@code cloudEvent} is {@code null} if there is none
	 */
	public static Binary fromBinaryHeaders(Map<String, Object> headers, String prefix) {
		Object specversion = headers.get(prefix + "specversion");
		if (specversion == null) {
			return new Binary(null, headers);
		}
		if (!CloudEventConstants.SPEC_VERSION.equals(specversion.toString())) {
			throw new MessagingException("Unsupported CloudEvents specversion " + printable(specversion));
		}
		Map<String, Object> ext = new LinkedHashMap<>();
		Map<String, Object> other = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : headers.entrySet()) {
			String k = e.getKey();
			if (k.startsWith(prefix)) {
				String attr = k.substring(prefix.length());
				if (!CORE.contains(attr)) {
					ext.put(attr, e.getValue());
				}
			} else {
				other.put(k, e.getValue());
			}
		}
		CloudEvent ce = new SimpleCloudEvent(str(headers.get(prefix + "id")), str(headers.get(prefix + "source")),
				str(headers.get(prefix + "type")), str(headers.get(prefix + "dataschema")), str(headers.get(prefix + "subject")),
				time(headers.get(prefix + "time")), ext);
		if (ce.getId() == null || ce.getSource() == null || ce.getType() == null) {
			throw new MessagingException("A binary CloudEvent misses id, source or type: " + printable(headers.keySet()));
		}
		return new Binary(ce, other);
	}

	/**
	 * Encodes a CloudEvent with its data as JSON envelope (structured mode).
	 *
	 * @param ce the CloudEvent
	 * @param context the message context: content type, correlation id, reply-to, encoding
	 * @param data the data
	 * @return the envelope, UTF-8
	 */
	public static byte[] toStructured(CloudEvent ce, MessageContext context, ByteBuffer data) {
		StringBuilder b = new StringBuilder(256);
		b.append('{');
		member(b, "specversion", ce.getSpecVersion());
		member(b, "id", ce.getId());
		member(b, "source", ce.getSource());
		member(b, "type", ce.getType());
		member(b, "subject", ce.getSubject());
		member(b, "dataschema", ce.getDataSchema());
		member(b, "time", timestamp(ce.getTime()));
		String contentType = context.getContentType();
		member(b, "datacontenttype", contentType);
		member(b, EXTENSION_CORRELATION_ID, context.getCorrelationId());
		member(b, EXTENSION_REPLY_TO, context.getReplyToChannel());
		member(b, EXTENSION_CONTENT_ENCODING, context.getContentEncoding());
		for (Map.Entry<String, Object> e : extensions(ce, true).entrySet()) {
			String name = e.getKey();
			Object v = e.getValue();
			if (v instanceof Number || v instanceof Boolean) {
				comma(b);
				Json.quote(b, name);
				b.append(':').append(v);
			} else {
				member(b, name, v == null ? null : v.toString());
			}
		}
		if (data.hasRemaining()) {
			byte[] bytes = new byte[data.remaining()];
			data.duplicate().get(bytes);
			String text = isJson(contentType) || isText(contentType) ? utf8(bytes) : null;
			comma(b);
			if (text != null && isJson(contentType) && isEmbeddable(text)) {
				b.append("\"data\":");
				// as it came: the bytes were read as text only to check them
				int from = 0;
				int to = bytes.length;
				while (isSpace(bytes[from])) {
					from++;
				}
				while (isSpace(bytes[to - 1])) {
					to--;
				}
				return envelope(b, bytes, from, to, "}");
			} else if (text != null && isText(contentType)) {
				Json.quote(b, "data");
				b.append(':');
				Json.quote(b, text);
			} else {
				b.append("\"data_base64\":\"");
				byte[] encoded = Base64.getEncoder().encode(bytes);
				return envelope(b, encoded, 0, encoded.length, "\"}");
			}
		}
		b.append('}');
		return b.toString().getBytes(UTF_8);
	}

	/**
	 * Decodes a JSON envelope (structured mode).
	 *
	 * @param envelope the envelope bytes
	 * @return the decoded event
	 * @throws MessagingException if the envelope is no valid CloudEvent
	 */
	public static Structured fromStructured(byte[] envelope) {
		Map<String, Object> m;
		try {
			m = Json.parseObject(new String(envelope, UTF_8));
		} catch (IllegalArgumentException e) {
			throw new MessagingException("No valid CloudEvents JSON envelope: " + e.getMessage(), e);
		}
		// a string, not the number 1.0
		if (!CloudEventConstants.SPEC_VERSION.equals(m.get("specversion"))) {
			throw new MessagingException("Unsupported CloudEvents specversion " + printable(m.get("specversion")));
		}
		Map<String, Object> ext = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : m.entrySet()) {
			String k = e.getKey();
			if (!CORE.contains(k) && !EXTENSION_CORRELATION_ID.equals(k) && !EXTENSION_REPLY_TO.equals(k)
					&& !EXTENSION_CONTENT_ENCODING.equals(k) && e.getValue() != null) {
				if (!isAttributeName(k)) {
					// no CloudEvents attribute: any JSON key would become the name of a header
					continue;
				}
				Object v = e.getValue();
				if (v instanceof String s) {
					line(k, s);
				}
				ext.put(k, v instanceof Map || v instanceof List ? Json.write(v) : v instanceof BigDecimal d ? d.doubleValue() : v);
			}
		}
		SimpleCloudEvent ce = new SimpleCloudEvent(text(m, "id"), text(m, "source"), text(m, "type"), text(m, "dataschema"),
				text(m, "subject"), time(text(m, "time")), ext);
		if (ce.getId() == null || ce.getSource() == null || ce.getType() == null) {
			throw new MessagingException("A CloudEvent misses id, source or type");
		}
		byte[] data;
		Object d = m.get("data");
		Object d64 = m.get("data_base64");
		if (d64 != null && d != null) {
			throw new MessagingException("A CloudEvent has data or data_base64, not both");
		}
		if (d64 != null) {
			if (!(d64 instanceof String s64)) {
				throw new MessagingException("The CloudEvents member 'data_base64' is no string");
			}
			try {
				data = Base64.getDecoder().decode(s64);
			} catch (IllegalArgumentException e) {
				throw new MessagingException("The CloudEvents member 'data_base64' is no base64", e);
			}
		} else if (d instanceof Map || d instanceof List) {
			data = Json.write(d).getBytes(UTF_8);
		} else if (d instanceof String s) {
			data = isJson(text(m, "datacontenttype")) ? quoted(s) : s.getBytes(UTF_8);
		} else if (d != null) {
			data = d.toString().getBytes(UTF_8);
		} else {
			data = new byte[0];
		}
		return new Structured(ce, text(m, "datacontenttype"), text(m, EXTENSION_CORRELATION_ID), text(m, EXTENSION_REPLY_TO),
				text(m, EXTENSION_CONTENT_ENCODING), data);
	}

	/**
	 * An attribute that is a string by its type. Taken with {@code toString()} an object as
	 * {@code replyto} became the reply channel {@code {a=b}}.
	 */
	private static String text(Map<String, Object> envelope, String name) {
		Object v = envelope.get(name);
		if (v == null) {
			return null;
		}
		if (!(v instanceof String s)) {
			throw new MessagingException("The CloudEvents attribute '" + name + "' is no string");
		}
		return line(name, s);
	}

	/** Ids, channels and header values: no control characters, however they were written in the JSON. */
	private static String line(String name, String value) {
		for (int i = 0; i < value.length(); i++) {
			if (Character.isISOControl(value.charAt(i))) {
				throw new MessagingException("The CloudEvents attribute '" + printable(name) + "' has a control character");
			}
		}
		return value;
	}

	/** Lower-case letters and digits, as the CloudEvents specification names attributes. */
	private static boolean isAttributeName(String name) {
		if (name.isEmpty()) {
			return false;
		}
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9')) {
				return false;
			}
		}
		return true;
	}

	/** JSON data that fits into the envelope, which is one level more. */
	private static boolean isEmbeddable(String text) {
		try {
			Json.parse(text, Json.MAX_DEPTH - 1);
			return true;
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	private static byte[] quoted(String s) {
		StringBuilder b = new StringBuilder();
		Json.quote(b, s);
		return b.toString().getBytes(UTF_8);
	}

	/**
	 * Returns whether a content type is JSON.
	 *
	 * @param contentType the content type
	 * @return {@code true} for {@code application/json} and {@code *+json}
	 */
	public static boolean isJson(String contentType) {
		if (contentType == null) {
			return false;
		}
		String ct = mime(contentType);
		return ct.equals("application/json") || ct.endsWith("+json");
	}

	private static boolean isText(String contentType) {
		return contentType != null && mime(contentType).startsWith("text/");
	}

	private static String mime(String contentType) {
		int semi = contentType.indexOf(';');
		return (semi < 0 ? contentType : contentType.substring(0, semi)).trim().toLowerCase(Locale.ROOT);
	}

	private static byte[] envelope(StringBuilder head, byte[] data, int from, int to, String tail) {
		byte[] h = head.toString().getBytes(UTF_8);
		byte[] all = new byte[h.length + (to - from) + tail.length()];
		System.arraycopy(h, 0, all, 0, h.length);
		System.arraycopy(data, from, all, h.length, to - from);
		for (int i = 0; i < tail.length(); i++) {
			all[all.length - tail.length() + i] = (byte) tail.charAt(i);
		}
		return all;
	}

	/** Around a valid JSON value, which is not empty. */
	private static boolean isSpace(byte b) {
		return b >= 0 && Character.isWhitespace(b);
	}

	private static String utf8(byte[] bytes) {
		String text = new String(bytes, UTF_8);
		if (text.indexOf('\uFFFD') < 0) {
			return text; // nothing was replaced, so nothing was malformed
		}
		try {
			return UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes)).toString();
		} catch (CharacterCodingException e) {
			return null;
		}
	}

	private static void member(StringBuilder b, String name, String value) {
		if (value == null) {
			return;
		}
		comma(b);
		Json.quote(b, name);
		b.append(':');
		Json.quote(b, value);
	}

	private static void comma(StringBuilder b) {
		if (b.charAt(b.length() - 1) != '{') {
			b.append(',');
		}
	}

	private static void putIfSet(Map<String, Object> m, String key, String value) {
		if (value != null) {
			m.put(key, value);
		}
	}

	/**
	 * Makes a received value fit for an exception message, which ends up in logs: at most 64
	 * characters, control characters replaced, so a sender can neither flood nor forge log lines.
	 */
	public static String printable(Object value) {
		String v = String.valueOf(value);
		StringBuilder b = new StringBuilder(Math.min(v.length(), 64) + 3);
		for (int i = 0; i < v.length() && i < 64; i++) {
			char c = v.charAt(i);
			b.append(Character.isISOControl(c) ? '?' : c);
		}
		if (v.length() > 64) {
			b.append("...");
		}
		return b.toString();
	}

	private static String str(Object o) {
		return o == null ? null : o.toString();
	}

	/**
	 * The {@code time} attribute as an RFC 3339 timestamp. {@link OffsetDateTime#toString()} leaves the seconds out
	 * on a whole minute, which RFC 3339 does not allow.
	 */
	private static String timestamp(OffsetDateTime time) {
		return time == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time);
	}

	private static OffsetDateTime time(Object o) {
		if (o == null) {
			return null;
		}
		try {
			return OffsetDateTime.parse(o.toString());
		} catch (DateTimeParseException e) {
			throw new MessagingException("Invalid CloudEvents time '" + printable(o) + "'", e);
		}
	}

}
