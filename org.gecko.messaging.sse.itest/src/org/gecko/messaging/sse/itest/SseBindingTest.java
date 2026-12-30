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
package org.gecko.messaging.sse.itest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServletRequest;

import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.MessagePublisher;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContextBuilder;
import org.gecko.messaging.sse.SseAuthorizer;
import org.gecko.messaging.sse.SseConstants;
import org.gecko.messaging.typedevent.TypedEventRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.typedevent.TypedEventBus;
import org.osgi.util.tracker.ServiceTracker;

/**
 * The sse binding (#45) in Felix HTTP: HTTP clients read what the instances publish.
 */
@Timeout(60)
public class SseBindingTest {

	private static final long TIMEOUT = 10_000;

	/** A typed event for the bridge test. */
	public static class StatusEvent {
		public String name;
		public int step;
		public String secret;
	}

	private static BundleContext context;
	private static ConfigurationAdmin cm;
	private static HttpClient http;
	private static String base;

	private final List<Configuration> configs = new ArrayList<>();
	private final List<ServiceRegistration<?>> registrations = new ArrayList<>();
	private final List<AutoCloseable> closeables = new ArrayList<>();
	private String run;

	@BeforeAll
	static void setUp() throws Exception {
		context = FrameworkUtil.getBundle(SseBindingTest.class).getBundleContext();
		cm = service(ConfigurationAdmin.class, null);
		http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
		base = "http://localhost:" + context.getProperty("itest.port");
	}

	@BeforeEach
	void runId() {
		run = UUID.randomUUID().toString().substring(0, 8);
	}

	@AfterEach
	void cleanUp() throws Exception {
		for (AutoCloseable c : closeables) {
			try {
				c.close();
			} catch (Exception e) {
				// gone already
			}
		}
		for (ServiceRegistration<?> r : registrations) {
			r.unregister();
		}
		for (Configuration c : configs) {
			c.delete();
		}
	}

	// ------------------------------------------------------------------ helpers

	private static <T> T service(Class<T> type, String filter) throws Exception {
		ServiceTracker<T, T> t = new ServiceTracker<>(context,
				filter == null ? context.createFilter("(objectClass=" + type.getName() + ")")
						: context.createFilter("(&(objectClass=" + type.getName() + ")" + filter + ")"),
				null);
		t.open();
		T s = t.waitForService(TIMEOUT);
		assertThat(s).as(type.getSimpleName() + " " + filter).isNotNull();
		return s;
	}

	private static void await(String what, ThrowingSupplier condition) throws Exception {
		long end = System.currentTimeMillis() + TIMEOUT;
		while (!condition.get()) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Timed out waiting for: " + what);
			}
			Thread.sleep(20);
		}
	}

	private interface ThrowingSupplier {
		boolean get() throws Exception;
	}

	/** An instance with base path {@code /<run>/<name>}; gateway authorization unless the settings say otherwise. */
	private MessagePublisher instance(String name, Map<String, Object> settings) throws Exception {
		Configuration c = cm.getFactoryConfiguration(SseConstants.PID, run + "-" + name, "?");
		Hashtable<String, Object> p = new Hashtable<>();
		p.put(MESSAGING_NAME_PROPERTY, run + "-" + name);
		p.put(SseConstants.BASE_PATH, "/" + run + "/" + name);
		p.put(SseConstants.AUTHORIZATION, SseConstants.AUTHORIZATION_GATEWAY);
		p.putAll(settings);
		c.update(p);
		configs.add(c);
		MessagePublisher publisher = service(MessagePublisher.class, "(" + MESSAGING_NAME_PROPERTY + "=" + run + "-" + name + ")");
		// the servlet is there once it refuses a POST instead of the runtime answering 404
		await("servlet of " + name, () -> status("POST", path(name, "probe"), Map.of()) == 405);
		return publisher;
	}

	private String path(String instance, String channel) {
		return "/" + run + "/" + instance + "/" + channel;
	}

	private static int status(String method, String path, Map<String, String> headers) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
				.method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(b::header);
		HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
		r.body().close();
		return r.statusCode();
	}

	private Stream open(String path, Map<String, String> headers) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).GET();
		headers.forEach(b::header);
		HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
		assertThat(r.statusCode()).as("status of " + path).isEqualTo(200);
		assertThat(r.headers().firstValue("Content-Type")).hasValueSatisfying(
				ct -> assertThat(ct.toLowerCase().replace(" ", "")).isEqualTo("text/event-stream;charset=utf-8"));
		assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-store");
		assertThat(r.headers().firstValue("X-Accel-Buffering")).hasValue("no");
		Stream s = new Stream(r.body());
		closeables.add(s);
		// the first frame is the heartbeat that confirms the stream
		assertThat(s.next().get(":")).isEqualTo("");
		return s;
	}

	private Stream open(String path) throws Exception {
		return open(path, Map.of());
	}

	/** The frames of a stream, read on a thread of its own; a comment is the field {@code ":"}. */
	private static final class Stream implements AutoCloseable {

		final BlockingQueue<Map<String, String>> frames = new LinkedBlockingQueue<>();
		private final InputStream in;
		private volatile boolean ended;

		Stream(InputStream in) {
			this.in = in;
			Thread t = new Thread(this::read, "sse-itest-reader");
			t.setDaemon(true);
			t.start();
		}

		private void read() {
			try (BufferedReader r = new BufferedReader(new InputStreamReader(in, UTF_8))) {
				Map<String, String> frame = new LinkedHashMap<>();
				String line;
				while ((line = r.readLine()) != null) {
					if (line.isEmpty()) {
						frames.add(frame);
						frame = new LinkedHashMap<>();
					} else if (line.startsWith(":")) {
						frame.put(":", line.substring(1));
					} else {
						int c = line.indexOf(':');
						String field = line.substring(0, c);
						String value = line.substring(c + 1).stripLeading();
						frame.merge(field, value, (a, b) -> a + "\n" + b);
					}
				}
			} catch (IOException e) {
				// closed
			} finally {
				ended = true;
			}
		}

		Map<String, String> next() throws InterruptedException {
			Map<String, String> f = frames.poll(TIMEOUT, TimeUnit.MILLISECONDS);
			assertThat(f).as("a frame").isNotNull();
			return f;
		}

		/** The next frame that is no heartbeat. */
		Map<String, String> nextEvent() throws InterruptedException {
			Map<String, String> f;
			do {
				f = next();
			} while (f.containsKey(":"));
			return f;
		}

		/** @return no event within the given time; heartbeats do not count */
		boolean silent(long millis) throws InterruptedException {
			long end = System.currentTimeMillis() + millis;
			long left;
			while ((left = end - System.currentTimeMillis()) > 0) {
				Map<String, String> f = frames.poll(left, TimeUnit.MILLISECONDS);
				if (f != null && !f.containsKey(":")) {
					return false;
				}
			}
			return true;
		}

		boolean ended() {
			return ended;
		}

		@Override
		public void close() throws IOException {
			in.close();
		}
	}

	private static void publish(MessagePublisher p, String channel, String id, String type, String json) throws Exception {
		p.publish(b -> b.channel(channel).contentType("application/json").content(ByteBuffer.wrap(json.getBytes(UTF_8)))
				.adapt(CloudEventMessageContextBuilder.class).id(id).source("urn:itest").type(type).messageContextBuilder()
				.buildMessage()).getValue();
	}

	// ------------------------------------------------------------------ streams

	@Test
	void everyClientOfAPathReceivesEveryMessageAndOtherPathsNothing() throws Exception {
		MessagePublisher p = instance("a", Map.of());
		Stream one = open(path("a", "status/x"));
		Stream two = open(path("a", "status/x"));
		Stream other = open(path("a", "status/y"));
		// open() returns after the first heartbeat, which is sent once the client is registered

		publish(p, "status/x", "id-1", "org.gecko.itest.status", "{\"n\":1}");
		publish(p, "status/x", "id-2", "org.gecko.itest.status", "{\"n\":2}");

		for (Stream s : List.of(one, two)) {
			Map<String, String> e1 = s.nextEvent();
			assertThat(e1.get("id")).isEqualTo("id-1");
			assertThat(e1.get("event")).isEqualTo("org.gecko.itest.status");
			assertThat(e1.get("data")).doesNotContain("\n").contains("\"specversion\":\"1.0\"")
					.contains("\"id\":\"id-1\"").contains("\"source\":\"urn:itest\"").contains("\"type\":\"org.gecko.itest.status\"")
					.contains("\"data\":{\"n\":1}");
			assertThat(s.nextEvent().get("id")).isEqualTo("id-2");
		}
		assertThat(other.silent(300)).isTrue();
	}

	@Test
	void aSilentStreamGetsHeartbeats() throws Exception {
		instance("hb", Map.of(SseConstants.HEARTBEAT, 1L));
		Stream s = open(path("hb", "quiet"));
		assertThat(s.next().get(":")).isEqualTo("");
		assertThat(s.next().get(":")).isEqualTo("");
	}

	@Test
	void aClientThatDoesNotReadIsClosedWithoutHoldingUpTheOthers() throws Exception {
		// room for two streams: the fast and the slow one, then the slow one's place must come free
		MessagePublisher p = instance("slow", Map.of(SseConstants.MAX_QUEUED_FRAMES, 4L, SseConstants.MAX_CONNECTIONS, 2L));
		Stream fast = open(path("slow", "c"));
		// a client that sends its request and never reads
		Socket slow = new Socket("localhost", Integer.parseInt(context.getProperty("itest.port")));
		slow.setReceiveBufferSize(4096);
		closeables.add(slow);
		OutputStream out = slow.getOutputStream();
		out.write(("GET " + path("slow", "c") + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(UTF_8));
		out.flush();
		Thread.sleep(300);

		String big = "\"" + "x".repeat(64 * 1024) + "\"";
		long start = System.nanoTime();
		for (int i = 0; i < 200; i++) {
			publish(p, "c", "big-" + i, "org.gecko.itest.big", big);
		}
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("publishing is never held up").isLessThan(5_000);
		for (int i = 0; i < 200; i++) {
			assertThat(fast.nextEvent().get("id")).isEqualTo("big-" + i);
		}
		// the instance let the slow client go: its place is free again (the connection itself ends
		// with the HTTP runtime's idle timeout, the client does not read)
		assertThat(status("GET", path("slow", "probe"), Map.of())).isEqualTo(200);
	}

	// ------------------------------------------------------------------ authorization

	@Test
	void withoutAnAuthorizerEveryRequestIsRefused() throws Exception {
		instance("auth0", Map.of(SseConstants.AUTHORIZATION, SseConstants.AUTHORIZATION_AUTHORIZER));
		assertThat(status("GET", path("auth0", "c"), Map.of())).isEqualTo(503);
	}

	@Test
	void theAuthorizerDecides() throws Exception {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put("itest.run", run);
		registrations.add(context.registerService(SseAuthorizer.class, new SseAuthorizer() {
			@Override
			public boolean authorize(String instance, String channel, HttpServletRequest request) {
				return instance.equals(run + "-auth") && channel.equals("open")
						&& "Bearer good".equals(request.getHeader("Authorization"));
			}
		}, props));
		instance("auth", Map.of(SseConstants.AUTHORIZATION, SseConstants.AUTHORIZATION_AUTHORIZER,
				SseConstants.AUTHORIZER_TARGET, "(itest.run=" + run + ")"));

		assertThat(status("GET", path("auth", "open"), Map.of())).isEqualTo(403);
		assertThat(status("GET", path("auth", "open"), Map.of("Authorization", "Bearer bad"))).isEqualTo(403);
		assertThat(status("GET", path("auth", "closed"), Map.of("Authorization", "Bearer good"))).isEqualTo(403);
		open(path("auth", "open"), Map.of("Authorization", "Bearer good"));
	}

	@Test
	void anAuthorizerOfAnotherTargetIsNotUsed() throws Exception {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put("itest.run", "other");
		registrations.add(context.registerService(SseAuthorizer.class, (i, c, r) -> true, props));
		instance("auth2", Map.of(SseConstants.AUTHORIZATION, SseConstants.AUTHORIZATION_AUTHORIZER,
				SseConstants.AUTHORIZER_TARGET, "(itest.run=" + run + ")"));
		assertThat(status("GET", path("auth2", "c"), Map.of())).isEqualTo(503);
	}

	// ------------------------------------------------------------------ limits

	@Test
	void beyondMaxConnectionsAClientIsRefused() throws Exception {
		// a client that went is noticed when writing to it fails: the heartbeat writes every second
		instance("max", Map.of(SseConstants.MAX_CONNECTIONS, 2L, SseConstants.HEARTBEAT, 1L));
		Stream one = open(path("max", "c"));
		open(path("max", "c"));
		assertThat(status("GET", path("max", "c"), Map.of())).isEqualTo(503);
		one.close();
		await("room again", () -> {
			int s = status("GET", path("max", "probe"), Map.of());
			return s == 200;
		});
	}

	/** Browsers whose machine or line is gone: a reset instead of an end, on streams with and without events. */
	@Test
	void clientsThatVanishKeepNoPlace() throws Exception {
		MessagePublisher p = instance("gone", Map.of(SseConstants.MAX_CONNECTIONS, 6L, SseConstants.HEARTBEAT, 1L));
		for (int round = 0; round < 4; round++) {
			List<Socket> sockets = new ArrayList<>();
			// from the second round on only in the places of those that vanished
			await("six places in round " + round, () -> {
				Socket s = new Socket("localhost", Integer.parseInt(context.getProperty("itest.port")));
				closeables.add(s);
				s.setSoTimeout(5000);
				s.getOutputStream().write(("GET " + path("gone", sockets.size() % 2 == 0 ? "busy" : "quiet")
						+ " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(UTF_8));
				if (new String(s.getInputStream().readNBytes(12), UTF_8).equals("HTTP/1.1 200")) {
					sockets.add(s);
				} else {
					s.close();
				}
				return sockets.size() == 6;
			});
			assertThat(status("GET", path("gone", "c"), Map.of())).as("all places taken").isEqualTo(503);
			for (Socket s : sockets) {
				s.setSoLinger(true, 0);
				s.close();
			}
			publish(p, "busy", "e" + round, "org.gecko.itest.gone", "1");
		}
	}

	@Test
	void aMessageAboveMaxMessageSizeIsRefused() throws Exception {
		MessagePublisher p = instance("size", Map.of(SseConstants.MAX_MESSAGE_SIZE, 512L));
		Stream s = open(path("size", "c"));
		String big = "\"" + "x".repeat(1024) + "\"";
		assertThatThrownBy(() -> publish(p, "c", "big", "org.gecko.itest.big", big)).hasRootCauseInstanceOf(MessagingException.class);
		publish(p, "c", "small", "org.gecko.itest.small", "1");
		assertThat(s.nextEvent().get("id")).isEqualTo("small");
	}

	@Test
	void onlyGetIsAnswered() throws Exception {
		instance("m", Map.of());
		for (String method : List.of("POST", "PUT", "DELETE")) {
			assertThat(status(method, path("m", "c"), Map.of())).as(method).isEqualTo(405);
		}
	}

	@Test
	void aPathOutsideTheChannelsIsRefused() throws Exception {
		instance("p", Map.of());
		assertThat(status("GET", "/" + run + "/p", Map.of())).as("no channel").isEqualTo(400);
		assertThat(status("GET", "/" + run + "/p/", Map.of())).as("empty channel").isEqualTo(400);
		assertThat(status("GET", "/" + run + "/p/a//b", Map.of())).as("empty segment").isEqualTo(400);
		assertThat(status("GET", "/" + run + "/p/a/%2e%2e/b", Map.of())).as("dot segment").isEqualTo(400);
	}

	// ------------------------------------------------------------------ the instance

	@Test
	void theInstanceCannotSubscribe() throws Exception {
		instance("sub", Map.of());
		MessageSubscription s = service(MessageSubscription.class, "(" + MESSAGING_NAME_PROPERTY + "=" + run + "-sub)");
		assertThatThrownBy(() -> s.subscribe("c")).isInstanceOf(FeatureNotSupportedException.class);
	}

	@Test
	void theInstanceAnnouncesNoReplyTo() throws Exception {
		instance("f", Map.of());
		Object f = context.getServiceReferences(MessagePublisher.class, "(" + MESSAGING_NAME_PROPERTY + "=" + run + "-f)")
				.iterator().next().getProperty(MESSAGING_FEATURE_PROPERTY);
		assertThat(f instanceof String[] a ? List.of(a) : List.copyOf((Collection<?>) f)).contains(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_CLOUD_EVENTS, FEATURE_CONTENT_TYPE)
				.doesNotContain(FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SESSION, FEATURE_REPLY_TO_SUBSCRIPTION);
	}

	@Test
	void theBinaryModeIsRefused() throws Exception {
		Configuration c = cm.getFactoryConfiguration(SseConstants.PID, run + "-bin", "?");
		Hashtable<String, Object> p = new Hashtable<>();
		p.put(MESSAGING_NAME_PROPERTY, run + "-bin");
		p.put(SseConstants.BASE_PATH, "/" + run + "/bin");
		p.put("cloudEvents", "binary");
		c.update(p);
		configs.add(c);
		Thread.sleep(500);
		assertThat(context.getServiceReferences(MessagePublisher.class, "(" + MESSAGING_NAME_PROPERTY + "=" + run + "-bin)")).isEmpty();
	}

	// ------------------------------------------------------------------ end to end

	@Test
	void aTypedEventReachesTheBrowserThroughTheBridge() throws Exception {
		instance("bridge", Map.of());
		Configuration route = cm.getFactoryConfiguration(OUTBOUND_PID, run + "-route", "?");
		Hashtable<String, Object> p = new Hashtable<>();
		p.put(MESSAGING_TARGET, "(" + MESSAGING_NAME_PROPERTY + "=" + run + "-bridge)");
		p.put(TOPIC, "org/gecko/itest/" + run + "/status");
		p.put(CHANNEL, "status");
		p.put(CLOUDEVENT_TYPE, "org.gecko.itest.status");
		p.put(FIELDS, new String[] { "name", "step" });
		route.update(p);
		configs.add(route);
		service(TypedEventRoute.class, "(" + TOPIC + "=org/gecko/itest/" + run + "/status)");
		Thread.sleep(500);
		Stream s = open(path("bridge", "status"));

		StatusEvent e = new StatusEvent();
		e.name = "portal";
		e.step = 3;
		e.secret = "never";
		service(TypedEventBus.class, null).deliver("org/gecko/itest/" + run + "/status", e);

		Map<String, String> f = s.nextEvent();
		assertThat(f.get("event")).isEqualTo("org.gecko.itest.status");
		assertThat(f.get("id")).contains("~");
		assertThat(f.get("data")).contains("\"name\":\"portal\"").contains("\"step\":3").doesNotContain("secret")
				.contains("\"id\":\"" + f.get("id") + "\"");
	}

}
