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
package org.gecko.messaging.typedevent.itest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Dictionary;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessagePublisher;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.cloudevents.CloudEvent;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContext;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContextBuilder;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.gecko.messaging.typedevent.TypedEventRoute;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.typedevent.TypedEventBus;
import org.osgi.service.typedevent.TypedEventConstants;
import org.osgi.service.typedevent.TypedEventHandler;
import org.osgi.service.typedevent.UntypedEventHandler;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.tracker.ServiceTracker;

/**
 * The Typed Event bridge (#43) against the instance the framework properties name. A remote node
 * is played by CloudEvents published directly, with ids of another bridge.
 */
@Timeout(60)
public class TypedEventBridgeTest {

	private static final long TIMEOUT = 10_000;

	/** The DTO of the portal's installation events, as an example of a typed event. */
	public static class InstallationEvent {
		public String installation;
		public String packageId;
		public Phase phase;
		public int step;
		public int total;
		public boolean keepData;
	}

	public enum Phase {
		INSTALLING, ACTIVE, FAILED
	}

	private static BundleContext context;
	private static ConfigurationAdmin cm;
	private static Configuration bridge;
	private static Configuration plain;
	private static MessagePublisher publisher;
	private static MessageSubscription subscription;
	private static TypedEventBus bus;

	private final List<Configuration> routes = new ArrayList<>();
	/** The active routes of the test and their drops after the last readiness check. */
	private final Map<TypedEventRoute, Map<String, Long>> baseline = new HashMap<>();
	private final List<ServiceRegistration<?>> registrations = new ArrayList<>();
	private final List<PushStream<?>> streams = new ArrayList<>();
	private String run;

	@BeforeAll
	static void instances() throws Exception {
		context = FrameworkUtil.getBundle(TypedEventBridgeTest.class).getBundleContext();
		cm = service(ConfigurationAdmin.class, null);
		bus = service(TypedEventBus.class, null);
		String pid = context.getProperty("itest.instance.pid");
		bridge = instance(pid, "bridge", true);
		plain = instance(pid, "plain", false);
		String filter = "(" + MESSAGING_NAME_PROPERTY + "=bridge)";
		MessageServiceRuntime runtime = service(MessageServiceRuntime.class, filter);
		await("bridge instance connected", () -> runtime.getConnectionState() == ConnectionState.CONNECTED);
		publisher = service(MessagePublisher.class, filter);
		subscription = service(MessageSubscription.class, filter);
	}

	private static Configuration instance(String pid, String name, boolean cloudEvents) throws Exception {
		Configuration c = cm.getFactoryConfiguration(pid, name, "?");
		Hashtable<String, Object> p = new Hashtable<>();
		p.put(MESSAGING_NAME_PROPERTY, name);
		p.put("uri", context.getProperty("itest.uri"));
		if (context.getProperty("itest.username") != null) {
			p.put("username", context.getProperty("itest.username"));
			p.put(".password", context.getProperty("itest.password"));
		}
		if (cloudEvents) {
			p.put("cloudEvents", "structured");
		}
		c.update(p);
		return c;
	}

	@AfterAll
	static void removeInstances() throws Exception {
		bridge.delete();
		plain.delete();
	}

	@BeforeEach
	void runId() {
		run = UUID.randomUUID().toString().substring(0, 8);
	}

	@AfterEach
	void cleanUp() throws Exception {
		streams.forEach(PushStream::close);
		for (ServiceRegistration<?> r : registrations) {
			r.unregister();
		}
		for (Configuration c : routes) {
			c.delete();
		}
		await("routes gone", () -> context.getServiceReferences(TypedEventRoute.class, null).isEmpty());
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

	/** For negative checks only: what has not arrived by then is taken as not coming. */
	private static void quietPeriod() throws InterruptedException {
		Thread.sleep(500);
	}

	// ------------------------------------------------------------------ readiness

	/** CloudEvent type of probes over a channel; routes drop it as "wrong type", collectors skip it. */
	private static final String PROBE_TYPE = "org.gecko.itest.probe";
	/** Field of probes on the bus; handlers of the test skip it, outbound routes drop it (no required field). */
	private static final String PROBE_FIELD = "_itestProbe";

	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	/**
	 * Sends probes until one is seen. A new handler or subscription becomes active some time after its
	 * service is registered (the bus picks handlers up asynchronously, a broker acknowledges a
	 * subscription later); a probe sent before that is lost, so one is sent at a time and the next
	 * only when it did not arrive within 200 ms.
	 */
	private static void probeUntil(String what, ThrowingRunnable send, ThrowingSupplier seen) throws Exception {
		long end = System.currentTimeMillis() + TIMEOUT;
		while (System.currentTimeMillis() < end) {
			send.run();
			long window = System.currentTimeMillis() + 200;
			while (System.currentTimeMillis() < window) {
				if (seen.get()) {
					return;
				}
				Thread.sleep(5);
			}
		}
		throw new AssertionError("Not ready: " + what);
	}

	private static long dropSum(TypedEventRoute r) {
		return r.getDropped().values().stream().mapToLong(Long::longValue).sum();
	}

	/** Takes the drops of every route as the base of {@link #dropped}, once late probes are in. */
	private void rebase() throws Exception {
		long before;
		long after = baseline.keySet().stream().mapToLong(TypedEventBridgeTest::dropSum).sum();
		do {
			before = after;
			Thread.sleep(50);
			after = baseline.keySet().stream().mapToLong(TypedEventBridgeTest::dropSum).sum();
		} while (after != before);
		baseline.replaceAll((r, m) -> Map.copyOf(r.getDropped()));
	}

	/** The drops of a route since the test's readiness checks, without the probes. */
	private Map<String, Long> dropped(TypedEventRoute r) {
		Map<String, Long> base = baseline.getOrDefault(r, Map.of());
		Map<String, Long> delta = new HashMap<>();
		r.getDropped().forEach((k, v) -> {
			long d = v - base.getOrDefault(k, 0L);
			if (d > 0) {
				delta.put(k, d);
			}
		});
		return delta;
	}

	private String topic(String name) {
		return "org/gecko/itest/" + run + "/" + name;
	}

	private String channel(String name) {
		return "itest/" + run + "/" + name;
	}

	private TypedEventRoute route(String pid, String instance, Map<String, Object> settings) throws Exception {
		Configuration c = cm.getFactoryConfiguration(pid, run + "-" + routes.size(), "?");
		Hashtable<String, Object> p = new Hashtable<>(settings);
		p.put(MESSAGING_TARGET, "(" + MESSAGING_NAME_PROPERTY + "=" + instance + ")");
		c.update(p);
		routes.add(c);
		String topic = settings.get(TOPIC).toString();
		TypedEventRoute r = service(TypedEventRoute.class,
				"(&(" + TOPIC + "=" + topic + ")(" + DIRECTION + "=" + (pid.equals(INBOUND_PID) ? DIRECTION_IN : DIRECTION_OUT) + "))");
		AtomicInteger n = new AtomicInteger();
		if (pid.equals(OUTBOUND_PID)) {
			// a probe without the required field: the route drops it, nothing is published
			assertThat(settings).as("an outbound route of these tests has required fields").containsKey(FIELDS_REQUIRED);
			long before = dropSum(r);
			probeUntil("outbound route " + topic, () -> bus.deliverUntyped(topic, Map.of(PROBE_FIELD, n.incrementAndGet())),
					() -> dropSum(r) > before);
		} else {
			long before = r.getDropped().getOrDefault("wrong type", 0L);
			String channel = settings.get(CHANNEL).toString();
			probeUntil("inbound route " + channel, () -> remote(channel, PROBE_TYPE, "probe~" + n.incrementAndGet(), "{}"),
					() -> r.getDropped().getOrDefault("wrong type", 0L) > before);
		}
		baseline.put(r, Map.of());
		rebase();
		return r;
	}

	private Map<String, Object> installationRoute(String topic, String channel) {
		Map<String, Object> m = new Hashtable<>();
		m.put(TOPIC, topic);
		m.put(CHANNEL, channel);
		m.put(CLOUDEVENT_TYPE, "org.gecko.itest.installation");
		m.put(FIELDS, "installation, packageId, phase, step, total, keepData");
		m.put(FIELDS_REQUIRED, "installation");
		return m;
	}

	/** A handler of the topic, active when this returns; probes are not in the list. */
	private List<Map<String, Object>> untyped(String topic) throws Exception {
		List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
		AtomicBoolean probed = new AtomicBoolean();
		Dictionary<String, Object> p = new Hashtable<>(Map.of(TypedEventConstants.TYPED_EVENT_TOPICS, topic));
		registrations.add(context.registerService(UntypedEventHandler.class, (t, e) -> {
			if (e.containsKey(PROBE_FIELD)) {
				probed.set(true);
			} else {
				got.add(e);
			}
		}, p));
		AtomicInteger n = new AtomicInteger();
		probeUntil("handler of " + topic, () -> bus.deliverUntyped(topic, Map.of(PROBE_FIELD, n.incrementAndGet())), probed::get);
		rebase();
		return got;
	}

	/** A subscription of the channel, active when this returns; probes are not in the list. */
	private List<Message> collect(String channel) throws Exception {
		List<Message> got = new CopyOnWriteArrayList<>();
		AtomicBoolean probed = new AtomicBoolean();
		PushStream<Message> s = subscription.subscribe(channel);
		streams.add(s);
		s.forEach(m -> {
			if (m.getContext() instanceof CloudEventMessageContext c && PROBE_TYPE.equals(c.getCloudEvent().getType())) {
				probed.set(true);
			} else {
				got.add(m);
			}
		});
		AtomicInteger n = new AtomicInteger();
		probeUntil("subscription of " + channel, () -> remote(channel, PROBE_TYPE, "probe~" + n.incrementAndGet(), "{}"), probed::get);
		rebase();
		return got;
	}

	/** Publishes a CloudEvent as a remote bridge would. */
	private void remote(String channel, String type, String id, String json) throws Exception {
		remote(channel, type, id, json, Map.of());
	}

	private void remote(String channel, String type, String id, String json, Map<String, String> headers) throws Exception {
		publisher.publish(b -> b.channel(channel).contentType("application/json").content(ByteBuffer.wrap(json.getBytes(UTF_8)))
				.headers(headers).adapt(CloudEventMessageContextBuilder.class).id(id).type(type).source("remote-node").messageContextBuilder()
				.buildMessage()).getValue();
	}

	private static String text(Message m) {
		return UTF_8.decode(m.payload()).toString();
	}

	// ------------------------------------------------------------------ tests

	@Test
	void outboundPublishesTheAllowedFieldsAsCloudEvent() throws Exception {
		String topic = topic("out");
		String channel = channel("out");
		List<Message> received = collect(channel);
		route(OUTBOUND_PID, "bridge", installationRoute(topic, channel));
		bus.deliverUntyped(topic, Map.of("installation", "i-1", "packageId", "p", "phase", Phase.ACTIVE, "step", 3, "total", 5,
				"keepData", false, "secret", "never"));
		await("published", () -> received.size() == 1);
		CloudEvent ce = ((CloudEventMessageContext) received.get(0).getContext()).getCloudEvent();
		assertThat(ce.getType()).isEqualTo("org.gecko.itest.installation");
		assertThat(ce.getSource()).isEqualTo(context.getProperty("org.osgi.framework.uuid"));
		assertThat(ce.getId()).matches("[0-9a-f-]{36}~\\d+");
		assertThat(ce.getTime()).isNotNull();
		String data = text(received.get(0));
		assertThat(data).contains("\"installation\":\"i-1\"", "\"phase\":\"ACTIVE\"", "\"step\":3").doesNotContain("secret", "never");
	}

	@Test
	void aTypedEventGoesOutToo() throws Exception {
		String topic = topic("typed");
		String channel = channel("typed");
		List<Message> received = collect(channel);
		route(OUTBOUND_PID, "bridge", installationRoute(topic, channel));
		InstallationEvent e = new InstallationEvent();
		e.installation = "i-2";
		e.phase = Phase.INSTALLING;
		bus.deliver(topic, e);
		await("published", () -> received.size() == 1);
		assertThat(text(received.get(0))).contains("\"installation\":\"i-2\"", "\"phase\":\"INSTALLING\"");
	}

	@Test
	void inboundDeliversATypedEvent() throws Exception {
		String topic = topic("in");
		String channel = channel("in");
		Map<String, Object> settings = installationRoute(topic, channel);
		settings.put(CLOUDEVENT_ATTRIBUTES, "source->origin");
		TypedEventRoute r = route(INBOUND_PID, "bridge", settings);
		List<InstallationEvent> typed = new CopyOnWriteArrayList<>();
		AtomicBoolean typedProbed = new AtomicBoolean();
		registrations.add(context.registerService(TypedEventHandler.class, (TypedEventHandler<InstallationEvent>) (t, e) -> {
			// a probe converts to an event without installation
			if (e.installation == null) {
				typedProbed.set(true);
			} else {
				typed.add(e);
			}
		}, new Hashtable<>(Map.of(TypedEventConstants.TYPED_EVENT_TOPICS, topic, TypedEventConstants.TYPED_EVENT_TYPE,
				InstallationEvent.class.getName()))));
		AtomicInteger n = new AtomicInteger();
		probeUntil("typed handler of " + topic, () -> bus.deliverUntyped(topic, Map.of(PROBE_FIELD, n.incrementAndGet())),
				typedProbed::get);
		List<Map<String, Object>> untyped = untyped(topic);
		remote(channel, "org.gecko.itest.installation", "remote~1",
				"{\"installation\":\"i-3\",\"phase\":\"FAILED\",\"step\":2,\"token\":\"secret\"}");
		await("delivered", () -> typed.size() == 1 && untyped.size() == 1);
		assertThat(typed.get(0).installation).isEqualTo("i-3");
		assertThat(typed.get(0).phase).isEqualTo(Phase.FAILED);
		assertThat(typed.get(0).step).isEqualTo(2);
		assertThat(untyped.get(0)).containsEntry(IMPORTED_ID_FIELD, "remote~1").containsEntry("origin", "remote-node")
				.doesNotContainKey("token");
		assertThat(r.getForwarded()).isEqualTo(1);
	}

	@Test
	void whatDoesNotFitTheRouteIsDroppedAndCounted() throws Exception {
		String topic = topic("drop");
		String channel = channel("drop");
		Map<String, Object> settings = installationRoute(topic, channel);
		settings.put(FIELDS_TYPES, "step:long");
		settings.put(MAX_SIZE, 200);
		TypedEventRoute r = route(INBOUND_PID, "bridge", settings);
		List<Map<String, Object>> untyped = untyped(topic);
		remote(channel, "org.other.type", "remote~1", "{\"installation\":\"x\"}");
		remote(channel, "org.gecko.itest.installation", "remote~2", "{\"phase\":\"ACTIVE\"}");
		remote(channel, "org.gecko.itest.installation", "remote~3", "{\"installation\":\"x\",\"step\":\"two\"}");
		remote(channel, "org.gecko.itest.installation", "remote~4", "{\"installation\":\"" + "x".repeat(300) + "\"}");
		remote(channel, "org.gecko.itest.installation", "remote~5", "{\"installation\":");
		remote(channel, "org.gecko.itest.installation", "remote~6", "{\"installation\":\"x\",\"" + IMPORTED_ID_FIELD + "\":\"forged\"}");
		remote(channel, "org.gecko.itest.installation", "remote~7", "{\"installation\":\"ok\"}");
		await("the valid one delivered", () -> untyped.size() == 1);
		quietPeriod();
		assertThat(untyped).hasSize(1);
		assertThat(untyped.get(0)).containsEntry("installation", "ok");
		await("drops counted", () -> dropped(r).values().stream().mapToLong(Long::longValue).sum() == 6);
		assertThat(dropped(r)).containsKeys("wrong type", "required field missing", "field of wrong type", "too large",
				"invalid JSON data");
	}

	/** What a route takes from the attributes of the CloudEvent is checked as its data is. */
	@Test
	void attributesAreCheckedAsTheDataIs() throws Exception {
		String topic = topic("attr");
		String channel = channel("attr");
		Map<String, Object> settings = installationRoute(topic, channel);
		settings.put(FIELDS, "installation, step");
		settings.put(FIELDS_TYPES, "step:long");
		settings.put(CLOUDEVENT_ATTRIBUTES, "subject->step");
		settings.put(MAX_SIZE, 200);
		TypedEventRoute r = route(INBOUND_PID, "bridge", settings);
		List<Map<String, Object>> untyped = untyped(topic);
		// a text into the field that must be a number, by way of the attribute
		publisher.publish(b -> b.channel(channel).contentType("application/json")
				.content(ByteBuffer.wrap("{\"installation\":\"x\",\"step\":2}".getBytes(UTF_8))).adapt(CloudEventMessageContextBuilder.class)
				.id("remote~1").type("org.gecko.itest.installation").source("remote-node").subject("two").messageContextBuilder()
				.buildMessage()).getValue();
		// an id larger than the event may be
		remote(channel, "org.gecko.itest.installation", "remote~" + "9".repeat(300), "{\"installation\":\"x\"}");
		remote(channel, "org.gecko.itest.installation", "remote~3", "{\"installation\":\"ok\"}");
		await("the valid one delivered", () -> untyped.size() == 1);
		quietPeriod();
		assertThat(untyped).hasSize(1);
		assertThat(untyped.get(0)).containsEntry("installation", "ok");
		await("drops counted", () -> dropped(r).values().stream().mapToLong(Long::longValue).sum() == 2);
		assertThat(dropped(r)).containsKeys("field of wrong type", "too large");
	}

	@Test
	void strictRefusesFieldsOutsideTheAllowList() throws Exception {
		String topic = topic("strict");
		String channel = channel("strict");
		Map<String, Object> settings = installationRoute(topic, channel);
		settings.put(STRICT, true);
		TypedEventRoute r = route(INBOUND_PID, "bridge", settings);
		List<Map<String, Object>> untyped = untyped(topic);
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"x\",\"token\":\"secret\"}");
		remote(channel, "org.gecko.itest.installation", "remote~2", "{\"installation\":\"ok\"}");
		await("the valid one delivered", () -> untyped.size() == 1);
		assertThat(untyped.get(0)).containsEntry("installation", "ok");
		assertThat(dropped(r)).containsEntry("fields outside the allow-list", 1L);
	}

	@Test
	void anImportedEventIsNotExportedAgain() throws Exception {
		// both directions on the same topic and channel, as on every node of a distributed setup
		String topic = topic("loop");
		String channel = channel("loop");
		route(INBOUND_PID, "bridge", installationRoute(topic, channel));
		TypedEventRoute out = route(OUTBOUND_PID, "bridge", installationRoute(topic, channel));
		List<Map<String, Object>> local = untyped(topic);
		List<Message> onChannel = collect(channel);
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"from remote\"}");
		await("delivered", () -> local.size() == 1);
		quietPeriod();
		assertThat(local).as("delivered once").hasSize(1);
		assertThat(onChannel).as("only the remote event on the channel").hasSize(1);
		assertThat(out.getForwarded()).isZero();
	}

	@Test
	void anOwnEventComingBackIsDropped() throws Exception {
		String topic = topic("echo");
		String channel = channel("echo");
		TypedEventRoute in = route(INBOUND_PID, "bridge", installationRoute(topic, channel));
		TypedEventRoute out = route(OUTBOUND_PID, "bridge", installationRoute(topic, channel));
		List<Map<String, Object>> local = untyped(topic);
		bus.deliverUntyped(topic, Map.of("installation", "local"));
		await("published", () -> out.getForwarded() == 1);
		quietPeriod();
		assertThat(local).as("only the local event, not its echo").hasSize(1);
		assertThat(in.getForwarded()).isZero();
		await("echo counted", () -> in.getEchoes() == 1);
		assertThat(dropped(in)).as("an echo is no drop").isEmpty();
	}

	@Test
	void withoutARouteNothingIsForwarded() throws Exception {
		String topic = topic("none");
		String channel = channel("none");
		List<Message> onChannel = collect(channel);
		List<Map<String, Object>> local = untyped(topic);
		bus.deliverUntyped(topic, Map.of("installation", "x"));
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"y\"}");
		await("local delivery", () -> local.size() == 1);
		quietPeriod();
		assertThat(local).hasSize(1);
		assertThat(onChannel).as("the remote one only").hasSize(1);
	}

	@Test
	void anInstanceWithoutCloudEventsGetsNoRoute() throws Exception {
		Configuration c = cm.getFactoryConfiguration(OUTBOUND_PID, run + "-plain", "?");
		Hashtable<String, Object> p = new Hashtable<>(installationRoute(topic("plain"), channel("plain")));
		p.put(MESSAGING_TARGET, "(" + MESSAGING_NAME_PROPERTY + "=plain)");
		c.update(p);
		routes.add(c);
		service(MessageServiceRuntime.class, "(" + MESSAGING_NAME_PROPERTY + "=plain)");
		quietPeriod();
		ServiceReference<?>[] refs = context.getServiceReferences(TypedEventRoute.class.getName(), null);
		assertThat(refs).isNull();
	}

	@Test
	void aRouteWithoutAllowListIsNotActive() throws Exception {
		Map<String, Object> settings = installationRoute(topic("nofields"), channel("nofields"));
		settings.remove(FIELDS);
		settings.remove(FIELDS_REQUIRED);
		Configuration c = cm.getFactoryConfiguration(INBOUND_PID, run + "-nofields", "?");
		Hashtable<String, Object> p = new Hashtable<>(settings);
		p.put(MESSAGING_TARGET, "(" + MESSAGING_NAME_PROPERTY + "=bridge)");
		c.update(p);
		routes.add(c);
		quietPeriod();
		assertThat(context.getServiceReferences(TypedEventRoute.class.getName(), null)).isNull();
	}

	@Test
	void manyEventsKeepTheirOrderAndIds() throws Exception {
		String topic = topic("order");
		String channel = channel("order");
		List<Message> received = collect(channel);
		route(OUTBOUND_PID, "bridge", installationRoute(topic, channel));
		for (int i = 0; i < 50; i++) {
			bus.deliverUntyped(topic, Map.of("installation", "i", "step", i));
		}
		await("all published", () -> received.size() == 50);
		List<Long> seqs = new ArrayList<>();
		for (Message m : received) {
			String id = ((CloudEventMessageContext) m.getContext()).getCloudEvent().getId();
			seqs.add(Long.parseLong(id.substring(id.indexOf('~') + 1)));
		}
		assertThat(seqs).isSorted().doesNotHaveDuplicates();
	}

	// ------------------------------------------------------------------ relay (#47)

	@Test
	void aRelayForwardsWhatAnInboundRouteDelivered() throws Exception {
		String topic = topic("relay");
		String in = channel("relay-in");
		String out = channel("relay-out");
		Map<String, Object> inbound = installationRoute(topic, in);
		inbound.put(CLOUDEVENT_ATTRIBUTES, "source->origin");
		route(INBOUND_PID, "bridge", inbound);
		Map<String, Object> outbound = installationRoute(topic, out);
		outbound.put(FIELDS, "installation, phase, origin");
		outbound.put(RELAY_IMPORTED, true);
		TypedEventRoute relay = route(OUTBOUND_PID, "bridge", outbound);
		List<Message> received = collect(out);
		remote(in, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"m\",\"phase\":\"ACTIVE\",\"token\":\"secret\"}");
		await("relayed", () -> received.size() == 1);
		CloudEvent ce = ((CloudEventMessageContext) received.get(0).getContext()).getCloudEvent();
		assertThat(ce.getId()).as("a new id of this bridge").isNotEqualTo("remote~1").contains("~");
		assertThat(ce.getExtensions()).containsEntry(RELAYED_ATTRIBUTE, "true");
		assertThat(text(received.get(0))).contains("\"installation\":\"m\"", "\"origin\":\"remote-node\"")
				.doesNotContain("token", IMPORTED_ID_FIELD, RELAYED_FIELD);
		assertThat(relay.getForwarded()).isEqualTo(1);
	}

	@Test
	void anEventRelayedBeforeIsDeliveredButNotRelayedAgain() throws Exception {
		String topic = topic("relayed");
		String in = channel("relayed-in");
		String out = channel("relayed-out");
		route(INBOUND_PID, "bridge", installationRoute(topic, in));
		Map<String, Object> outbound = installationRoute(topic, out);
		outbound.put(RELAY_IMPORTED, true);
		TypedEventRoute relay = route(OUTBOUND_PID, "bridge", outbound);
		List<Map<String, Object>> local = untyped(topic);
		List<Message> received = collect(out);
		remote(in, "org.gecko.itest.installation", "other~1", "{\"installation\":\"x\"}", Map.of(RELAYED_ATTRIBUTE, "true"));
		await("delivered locally", () -> local.size() == 1);
		assertThat(local.get(0)).containsEntry(RELAYED_FIELD, true);
		await("counted", () -> dropped(relay).containsKey("relayed before"));
		quietPeriod();
		assertThat(received).isEmpty();
		assertThat(relay.getForwarded()).isZero();
	}

	@Test
	void aRelayBackToItsOwnChannelEndsAsEcho() throws Exception {
		String topic = topic("relay-echo");
		String channel = channel("relay-echo");
		TypedEventRoute in = route(INBOUND_PID, "bridge", installationRoute(topic, channel));
		Map<String, Object> outbound = installationRoute(topic, channel);
		outbound.put(RELAY_IMPORTED, true);
		TypedEventRoute relay = route(OUTBOUND_PID, "bridge", outbound);
		List<Map<String, Object>> local = untyped(topic);
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"x\"}");
		await("relayed", () -> relay.getForwarded() == 1);
		await("echo counted", () -> in.getEchoes() >= 1);
		quietPeriod();
		assertThat(local).as("delivered once").hasSize(1);
		assertThat(relay.getForwarded()).isEqualTo(1);
	}

}
