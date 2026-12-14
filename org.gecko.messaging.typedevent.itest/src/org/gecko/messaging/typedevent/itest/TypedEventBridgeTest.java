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
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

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

	private static void settle() throws InterruptedException {
		Thread.sleep(500);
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
		// the bus and the subscription pick the route up asynchronously
		settle();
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

	private List<Map<String, Object>> untyped(String topic) {
		List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
		Dictionary<String, Object> p = new Hashtable<>(Map.of(TypedEventConstants.TYPED_EVENT_TOPICS, topic));
		registrations.add(context.registerService(UntypedEventHandler.class, (t, e) -> got.add(e), p));
		return got;
	}

	private List<Message> collect(String channel) {
		List<Message> got = new CopyOnWriteArrayList<>();
		PushStream<Message> s = subscription.subscribe(channel);
		streams.add(s);
		s.forEach(got::add);
		return got;
	}

	/** Publishes a CloudEvent as a remote bridge would. */
	private void remote(String channel, String type, String id, String json) throws Exception {
		publisher.publish(b -> b.channel(channel).contentType("application/json").content(ByteBuffer.wrap(json.getBytes(UTF_8)))
				.adapt(CloudEventMessageContextBuilder.class).id(id).type(type).source("remote-node").messageContextBuilder()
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
		registrations.add(context.registerService(TypedEventHandler.class, (TypedEventHandler<InstallationEvent>) (t, e) -> typed.add(e),
				new Hashtable<>(Map.of(TypedEventConstants.TYPED_EVENT_TOPICS, topic, TypedEventConstants.TYPED_EVENT_TYPE,
						InstallationEvent.class.getName()))));
		List<Map<String, Object>> untyped = untyped(topic);
		settle();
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
		settle();
		remote(channel, "org.other.type", "remote~1", "{\"installation\":\"x\"}");
		remote(channel, "org.gecko.itest.installation", "remote~2", "{\"phase\":\"ACTIVE\"}");
		remote(channel, "org.gecko.itest.installation", "remote~3", "{\"installation\":\"x\",\"step\":\"two\"}");
		remote(channel, "org.gecko.itest.installation", "remote~4", "{\"installation\":\"" + "x".repeat(300) + "\"}");
		remote(channel, "org.gecko.itest.installation", "remote~5", "{\"installation\":");
		remote(channel, "org.gecko.itest.installation", "remote~6", "{\"installation\":\"x\",\"" + IMPORTED_ID_FIELD + "\":\"forged\"}");
		remote(channel, "org.gecko.itest.installation", "remote~7", "{\"installation\":\"ok\"}");
		await("the valid one delivered", () -> untyped.size() == 1);
		settle();
		assertThat(untyped).hasSize(1);
		assertThat(untyped.get(0)).containsEntry("installation", "ok");
		await("drops counted", () -> r.getDropped().values().stream().mapToLong(Long::longValue).sum() == 6);
		assertThat(r.getDropped()).containsKeys("wrong type", "required field missing", "field of wrong type", "too large",
				"invalid JSON data");
	}

	@Test
	void strictRefusesFieldsOutsideTheAllowList() throws Exception {
		String topic = topic("strict");
		String channel = channel("strict");
		Map<String, Object> settings = installationRoute(topic, channel);
		settings.put(STRICT, true);
		TypedEventRoute r = route(INBOUND_PID, "bridge", settings);
		List<Map<String, Object>> untyped = untyped(topic);
		settle();
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"x\",\"token\":\"secret\"}");
		remote(channel, "org.gecko.itest.installation", "remote~2", "{\"installation\":\"ok\"}");
		await("the valid one delivered", () -> untyped.size() == 1);
		assertThat(untyped.get(0)).containsEntry("installation", "ok");
		assertThat(r.getDropped()).containsEntry("fields outside the allow-list", 1L);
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
		settle();
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"from remote\"}");
		await("delivered", () -> local.size() == 1);
		settle();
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
		settle();
		bus.deliverUntyped(topic, Map.of("installation", "local"));
		await("published", () -> out.getForwarded() == 1);
		settle();
		assertThat(local).as("only the local event, not its echo").hasSize(1);
		assertThat(in.getForwarded()).isZero();
		await("echo counted", () -> in.getEchoes() == 1);
		assertThat(in.getDropped()).as("an echo is no drop").isEmpty();
	}

	@Test
	void withoutARouteNothingIsForwarded() throws Exception {
		String topic = topic("none");
		String channel = channel("none");
		List<Message> onChannel = collect(channel);
		List<Map<String, Object>> local = untyped(topic);
		settle();
		bus.deliverUntyped(topic, Map.of("installation", "x"));
		remote(channel, "org.gecko.itest.installation", "remote~1", "{\"installation\":\"y\"}");
		await("local delivery", () -> local.size() == 1);
		settle();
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
		settle();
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
		settle();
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

}
