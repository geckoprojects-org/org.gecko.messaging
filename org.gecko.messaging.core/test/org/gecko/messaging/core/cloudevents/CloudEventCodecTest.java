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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.LinkedHashMap;
import java.nio.ByteBuffer;
import java.time.OffsetDateTime;
import java.util.Map;

import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.core.SimpleCloudEvent;
import org.gecko.messaging.core.SimpleMessageContextBuilder;
import org.junit.jupiter.api.Test;

class CloudEventCodecTest {

	private final SimpleCloudEvent ce = new SimpleCloudEvent("1", "/src", "type.a", null, "subj",
			OffsetDateTime.parse("2026-11-05T10:00:00Z"), Map.of("tenant", "x", "count", 3L));

	@Test
	void structuredJsonDataStaysJson() {
		MessageContext ctx = new SimpleMessageContextBuilder().contentType("application/json").correlationId("c").replyTo("r").buildContext();
		byte[] env = CloudEventCodec.toStructured(ce, ctx, ByteBuffer.wrap("{\"a\":[1,2,{\"b\":\"\\\"q\"}]}".getBytes(UTF_8)));
		String json = new String(env, UTF_8);
		assertThat(json).contains("\"data\":{\"a\":[1,2,{\"b\":\"\\\"q\"}]}").contains("\"correlationid\":\"c\"").contains("\"count\":3");
		CloudEventCodec.Structured s = CloudEventCodec.fromStructured(env);
		assertThat(s.cloudEvent().getId()).isEqualTo("1");
		assertThat(s.cloudEvent().getTime()).isEqualTo(OffsetDateTime.parse("2026-11-05T10:00:00Z"));
		assertThat(s.cloudEvent().getExtensions()).containsEntry("tenant", "x").containsEntry("count", 3L);
		assertThat(s.correlationId()).isEqualTo("c");
		assertThat(s.replyTo()).isEqualTo("r");
		assertThat(new String(s.data(), UTF_8)).isEqualTo("{\"a\":[1,2,{\"b\":\"\\\"q\"}]}");
	}

	/** The data goes into the envelope as bytes: with space around it, characters of several bytes, or none valid. */
	@Test
	void dataOfEveryKindComesBack() {
		MessageContext json = new SimpleMessageContextBuilder().contentType("application/json").buildContext();
		MessageContext text = new SimpleMessageContextBuilder().contentType("text/plain").buildContext();
		for (String data : new String[] { "{\"a\":\"äöü € 😀\"}", "[\"\uFFFD\"]", "\"x\"", "7", "null" }) {
			byte[] env = CloudEventCodec.toStructured(ce, json, ByteBuffer.wrap((" \r\n\t" + data + "\n ").getBytes(UTF_8)));
			assertThat(new String(env, UTF_8)).endsWith("\"data\":" + data + "}");
			assertThat(CloudEventCodec.fromStructured(env).cloudEvent().getId()).isEqualTo("1");
		}
		for (String data : new String[] { "ä \uFFFD 😀", " ", "a\"b\n" }) {
			byte[] env = CloudEventCodec.toStructured(ce, text, ByteBuffer.wrap(data.getBytes(UTF_8)));
			assertThat(new String(CloudEventCodec.fromStructured(env).data(), UTF_8)).isEqualTo(data);
		}
		byte[] malformed = { '"', (byte) 0xC3, '"' };
		for (MessageContext ctx : new MessageContext[] { json, text }) {
			byte[] env = CloudEventCodec.toStructured(ce, ctx, ByteBuffer.wrap(malformed));
			assertThat(new String(env, UTF_8)).contains("\"data_base64\":\"");
			assertThat(CloudEventCodec.fromStructured(env).data()).isEqualTo(malformed);
		}
		byte[] blank = CloudEventCodec.toStructured(ce, json, ByteBuffer.wrap("  ".getBytes(UTF_8)));
		assertThat(new String(CloudEventCodec.fromStructured(blank).data(), UTF_8)).isEqualTo("  ");
	}

	/** Read and written again, numbers and escapes came in another form than they were sent. */
	@Test
	void jsonDataArrivesAsItWasWritten() {
		MessageContext json = new SimpleMessageContextBuilder().contentType("application/json").buildContext();
		for (String data : new String[] { "{\"n\":1.0e3,\"z\":0.10,\"s\":\"\\u00e4\\/\\\"}]\"}", "{ \"a\" : [ 1 , { } ] ,\n\t\"data\":\"x\" }", "[]",
				"\"\\u0041,\\\\\"", "1.50", "-0", "true", "\"\"" }) {
			byte[] env = CloudEventCodec.toStructured(ce, json, ByteBuffer.wrap(data.getBytes(UTF_8)));
			assertThat(new String(CloudEventCodec.fromStructured(env).data(), UTF_8)).isEqualTo(data);
		}
		String head = "\"specversion\":\"1.0\",\"id\":\"data\",\"source\":\"/data\",\"type\":\"t\",\"datacontenttype\":\"application/json\"";
		// of another producer: the member first or last, space around it, a number at the end, its name escaped
		assertThat(data("{\"data\" : {\"a\":1.0} ," + head + "}")).isEqualTo("{\"a\":1.0}");
		assertThat(data(" { " + head + " , \"data\" : 1.0 } ")).isEqualTo("1.0");
		assertThat(data("{" + head + ",\"data\":2.0}")).isEqualTo("2.0");
		assertThat(data("{\"x\":{\"data\":3}," + head + ",\"data\":[4.0]}")).isEqualTo("[4.0]");
		assertThat(data("{" + head + ",\"d\\u0061ta\":{\"a\":5}}")).isEqualTo("{\"a\":5}");
	}

	private static String data(String envelope) {
		return new String(CloudEventCodec.fromStructured(envelope.getBytes(UTF_8)).data(), UTF_8);
	}

	@Test
	void timeIsWrittenAsRfc3339() {
		MessageContext ctx = new SimpleMessageContextBuilder().buildContext();
		Map<String, String> written = Map.of("2026-11-10T17:04:00Z", "2026-11-10T17:04:00Z", "2026-11-10T17:00:00+01:00",
				"2026-11-10T17:00:00+01:00", "2026-11-10T17:04:28Z", "2026-11-10T17:04:28Z", "2026-11-10T17:04:28.123Z",
				"2026-11-10T17:04:28.123Z");
		written.forEach((time, text) -> {
			SimpleCloudEvent event = new SimpleCloudEvent("id-1", "/source", "example.type", null, null,
					OffsetDateTime.parse(time), Map.of());
			byte[] env = CloudEventCodec.toStructured(event, ctx, ByteBuffer.allocate(0));
			assertThat(new String(env, UTF_8)).contains("\"time\":\"" + text + "\"");
			assertThat(CloudEventCodec.fromStructured(env).cloudEvent().getTime()).isEqualTo(event.getTime());
			Map<String, Object> headers = CloudEventCodec.toBinaryHeaders(event, "ce-");
			assertThat(headers).containsEntry("ce-time", text);
			assertThat(CloudEventCodec.fromBinaryHeaders(headers, "ce-").cloudEvent().getTime()).isEqualTo(event.getTime());
		});
	}

	@Test
	void structuredBinaryDataIsBase64AndTextIsString() {
		MessageContext bin = new SimpleMessageContextBuilder().contentType("application/octet-stream").buildContext();
		byte[] env = CloudEventCodec.toStructured(ce, bin, ByteBuffer.wrap(new byte[] { 0, -1, 7 }));
		assertThat(new String(env, UTF_8)).contains("data_base64");
		assertThat(CloudEventCodec.fromStructured(env).data()).containsExactly(0, -1, 7);
		MessageContext txt = new SimpleMessageContextBuilder().contentType("text/plain; charset=utf-8").buildContext();
		byte[] env2 = CloudEventCodec.toStructured(ce, txt, ByteBuffer.wrap("hä\n".getBytes(UTF_8)));
		assertThat(new String(env2, UTF_8)).contains("\"data\":\"hä\\n\"");
		assertThat(new String(CloudEventCodec.fromStructured(env2).data(), UTF_8)).isEqualTo("hä\n");
	}

	@Test
	void invalidJsonDataFallsBackToBase64() {
		MessageContext ctx = new SimpleMessageContextBuilder().contentType("application/json").buildContext();
		byte[] env = CloudEventCodec.toStructured(ce, ctx, ByteBuffer.wrap("{broken".getBytes(UTF_8)));
		assertThat(new String(CloudEventCodec.fromStructured(env).data(), UTF_8)).isEqualTo("{broken");
	}

	@Test
	void binaryHeadersRoundTrip() {
		Map<String, Object> headers = new java.util.LinkedHashMap<>(CloudEventCodec.toBinaryHeaders(ce, "cloudEvents:"));
		headers.put("other", "o");
		CloudEventCodec.Binary b = CloudEventCodec.fromBinaryHeaders(headers, "cloudEvents:");
		assertThat(b.cloudEvent().getType()).isEqualTo("type.a");
		assertThat(b.cloudEvent().getSubject()).isEqualTo("subj");
		assertThat(b.cloudEvent().getExtensions()).containsEntry("tenant", "x");
		assertThat(b.otherHeaders()).containsOnlyKeys("other");
		assertThat(CloudEventCodec.fromBinaryHeaders(Map.of("x", "y"), "ce-").cloudEvent()).isNull();
	}

	@Test
	void rejectsBrokenEnvelopes() {
		assertThatThrownBy(() -> CloudEventCodec.fromStructured("{\"specversion\":\"0.3\"}".getBytes(UTF_8)))
				.isInstanceOf(MessagingException.class);
		assertThatThrownBy(() -> CloudEventCodec.fromStructured("{\"specversion\":\"1.0\",\"id\":\"1\"".getBytes(UTF_8)))
				.isInstanceOf(MessagingException.class);
		assertThat(CloudEventCodec.attributeName("Content-Encoding_1")).isEqualTo("contentencoding1");
	}

	@Test
	void receivedValuesInMessagesAreShortAndOnOneLine() {
		assertThat(CloudEventCodec.printable("a\r\nFAKE log line")).isEqualTo("a??FAKE log line");
		assertThat(CloudEventCodec.printable("x".repeat(1000))).hasSize(67).endsWith("...");
		byte[] envelope = "{\"specversion\":\"9\\r\\nINJECTED\",\"id\":\"1\",\"source\":\"/s\",\"type\":\"t\"}".getBytes(UTF_8);
		assertThatThrownBy(() -> CloudEventCodec.fromStructured(envelope)).isInstanceOf(MessagingException.class)
				.hasMessageNotContaining("\n").hasMessageContaining("??INJECTED");
	}


	private static SimpleCloudEvent with(Map<String, Object> extensions) {
		return new SimpleCloudEvent("1", "/src", "type.a", null, null, null, extensions);
	}

	private static MessageContext plain() {
		return new SimpleMessageContextBuilder().channel("c").correlationId("c-1").buildContext();
	}

	/**
	 * Sent, such a message was dropped by every receiver (a member twice, a time that is none) or
	 * read with the header's value as the event's own type, while the publisher was told nothing.
	 */
	@Test
	void aHeaderThatTakesTheNameOfAnAttributeIsRefusedWhenPublishing() {
		for (String name : List.of("type", "Time", "id", "source", "data", "spec-version")) {
			assertThatThrownBy(() -> CloudEventCodec.toStructured(with(Map.of(name, "x")), plain(), ByteBuffer.allocate(0)))
					.as("structured, header " + name).isInstanceOf(MessagingException.class).hasMessageContaining("CloudEvents attribute");
			assertThatThrownBy(() -> CloudEventCodec.toBinaryHeaders(with(Map.of(name, "x")), "ce-")).as("binary, header " + name)
					.isInstanceOf(MessagingException.class).hasMessageContaining("CloudEvents attribute");
		}
	}

	@Test
	void aHeaderNamedAsWhatTheContextFillsIsRefusedInTheStructuredMode() {
		for (String name : List.of("correlationid", "Correlation-Id", "replyto", "content-encoding")) {
			assertThatThrownBy(() -> CloudEventCodec.toStructured(with(Map.of(name, "x")), plain(), ByteBuffer.allocate(0)))
					.as("header " + name).isInstanceOf(MessagingException.class);
		}
		// in the binary mode the context travels in the protocol, the name is free
		assertThat(CloudEventCodec.toBinaryHeaders(with(Map.of("correlationid", "x")), "ce-")).containsEntry("ce-correlationid", "x");
	}

	@Test
	void twoHeadersThatGiveOneAttributeNameAreRefused() {
		Map<String, Object> headers = new LinkedHashMap<>();
		headers.put("trace-id", "a");
		headers.put("traceid", "b");
		assertThatThrownBy(() -> CloudEventCodec.toStructured(with(headers), plain(), ByteBuffer.allocate(0)))
				.isInstanceOf(MessagingException.class).hasMessageContaining("same CloudEvents");
		assertThatThrownBy(() -> CloudEventCodec.toBinaryHeaders(with(headers), "ce-")).isInstanceOf(MessagingException.class);
	}

	@Test
	void aNumberJsonCannotCarryIsRefused() {
		for (Object value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Float.NaN)) {
			assertThatThrownBy(() -> CloudEventCodec.toStructured(with(Map.of("n", value)), plain(), ByteBuffer.allocate(0)))
					.as("value " + value).isInstanceOf(MessagingException.class).hasMessageContaining("finite");
		}
		byte[] envelope = CloudEventCodec.toStructured(with(Map.of("n", 1.5d)), plain(), ByteBuffer.allocate(0));
		assertThat(new String(envelope, UTF_8)).contains("\"n\":1.5");
	}

	private static final String MIN = "\"specversion\":\"1.0\",\"id\":\"1\",\"source\":\"s\",\"type\":\"t\"";

	/** Remote input: what is no CloudEvent by its types is refused, and no JSON key becomes a header. */
	@Test
	void anEnvelopeIsCheckedForTypesAndNames() {
		for (String wrong : new String[] {
				"{\"specversion\":1.0,\"id\":\"1\",\"source\":\"s\",\"type\":\"t\"}",
				"{" + MIN + ",\"replyto\":{\"a\":\"b\"}}",
				"{" + MIN + ",\"correlationid\":7}",
				"{\"specversion\":\"1.0\",\"id\":[1],\"source\":\"s\",\"type\":\"t\"}",
				"{" + MIN + ",\"replyto\":\"a\\u000ab\"}",
				"{" + MIN + ",\"subject\":\"a\\u0000b\"}",
				"{" + MIN + ",\"myext\":\"a\\nb\"}",
				"{" + MIN + ",\"data\":\"x\",\"data_base64\":\"eA==\"}",
				"{" + MIN + ",\"data_base64\":\"not base64!\"}",
				"{" + MIN + ",\"data_base64\":5}" }) {
			assertThatThrownBy(() -> CloudEventCodec.fromStructured(wrong.getBytes(UTF_8))).as(wrong)
					.isInstanceOf(MessagingException.class);
		}
		CloudEventCodec.Structured ok = CloudEventCodec
				.fromStructured(("{" + MIN + ",\"myext\":\"v\",\"My-Key\":\"x\",\"\":\"y\"}").getBytes(UTF_8));
		assertThat(ok.cloudEvent().getExtensions()).containsOnlyKeys("myext");
	}

	@Test
	void binaryHeadersOfAnotherSpecversionAreRefused() {
		assertThatThrownBy(() -> CloudEventCodec
				.fromBinaryHeaders(Map.of("ce-specversion", "0.3", "ce-id", "1", "ce-source", "s", "ce-type", "t"), "ce-"))
				.isInstanceOf(MessagingException.class);
	}

}
