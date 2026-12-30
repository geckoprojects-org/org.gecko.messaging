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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.nio.ByteBuffer;
import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.cloudevents.CloudEvent;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContext;
import org.gecko.messaging.core.cloudevents.Json;
import org.gecko.messaging.typedevent.TypedEventRoute;
import org.osgi.annotation.bundle.Capability;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.namespace.service.ServiceNamespace;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.typedevent.TypedEventBus;
import org.osgi.service.typedevent.TypedEventPublisher;

/**
 * An inbound route: subscribes to a channel and delivers what arrives as untyped events on a
 * topic; typed handlers get them converted by the bus. Only CloudEvents of the route's type pass,
 * with the allowed fields; every delivered event carries the CloudEvent id in
 * {@code _geckoCloudEventId}.
 */
// registered in activate, so bnd cannot see it
@Capability(namespace = ServiceNamespace.SERVICE_NAMESPACE, //
		attribute = "objectClass:List<String>=\"org.gecko.messaging.typedevent.TypedEventRoute\"", //
		uses = TypedEventRoute.class)
@Component(configurationPid = INBOUND_PID, configurationPolicy = ConfigurationPolicy.REQUIRE, service = {})
public final class InboundRoute implements TypedEventRoute {

	private final AtomicLong forwarded = new AtomicLong();
	private final AtomicLong echoes = new AtomicLong();
	/** Static and mandatory: bound before {@link #activate}. */
	private MessageSubscription subscription;
	private Map<String, Object> instance;
	@Reference
	private TypedEventBus bus;
	/** Typed Event 1.1: one publisher per route, delivery in the order received. */
	private TypedEventPublisher<Object> publisher;
	private RouteSettings settings;
	private Drops drops;
	private InboundStream stream;
	private ServiceRegistration<TypedEventRoute> registration;

	@Reference(name = "messaging")
	void bindMessaging(MessageSubscription subscription, Map<String, Object> properties) {
		this.subscription = subscription;
		this.instance = properties;
	}

	@Activate
	void activate(BundleContext context, Map<String, Object> properties) {
		this.settings = new RouteSettings(properties);
		Routes.requireCloudEvents(instance);
		this.publisher = bus.createPublisher(settings.topic);
		this.drops = new Drops("Inbound route " + settings.channel + " -> " + settings.topic);
		this.stream = new InboundStream(subscription, settings.channel, this::receive, drops);
		try {
			stream.open();
			Hashtable<String, Object> props = Routes.serviceProperties(properties);
			props.put(DIRECTION, DIRECTION_IN);
			this.registration = context.registerService(TypedEventRoute.class, this, props);
		} catch (RuntimeException e) {
			// a component that failed to activate is not deactivated
			stream.close();
			publisher.close();
			throw e;
		}
	}

	@Deactivate
	void deactivate() {
		stream.close();
		publisher.close();
		try {
			registration.unregister();
		} catch (IllegalStateException e) {
			// unregistered with the bundle
		}
	}

	void receive(Message message) {
		MessageContext context = message.getContext();
		if (!(context instanceof CloudEventMessageContext ce) || ce.getCloudEvent() == null) {
			drops.drop("no CloudEvent");
			return;
		}
		CloudEvent event = ce.getCloudEvent();
		if (EventIds.isOwn(event.getId())) {
			// an echo of an outbound route of this bridge: expected, counted apart from drops
			echoes.incrementAndGet();
			return;
		}
		if (!settings.type.equals(event.getType())) {
			drops.drop("wrong type");
			return;
		}
		ByteBuffer payload = message.payload();
		long size = payload.remaining();
		if (size > settings.maxSize) {
			drops.drop("too large");
			return;
		}
		String contentType = context.getContentType();
		if (contentType != null && !contentType.toLowerCase().contains("json")) {
			drops.drop("no JSON data");
			return;
		}
		Map<String, Object> data;
		try {
			data = Routes.decimalsAsDouble(Json.parseObject(UTF_8.decode(payload).toString(), Routes.MAX_DEPTH));
		} catch (IllegalArgumentException e) {
			drops.drop("invalid JSON data");
			return;
		}
		if (data.containsKey(IMPORTED_ID_FIELD) || data.containsKey(RELAYED_FIELD)) {
			drops.drop("reserved field");
			return;
		}
		if (settings.strict && settings.fields.hasOthers(data)) {
			drops.drop("fields outside the allow-list");
			return;
		}
		Map<String, Object> allowed = settings.fields.filter(data);
		if (settings.fields.missing(allowed) != null) {
			drops.drop("required field missing");
			return;
		}
		// what comes from the attributes is remote input as the data is: it counts against the
		// size, and a field it sets is checked for its type like one of the data
		size += length(event.getId());
		for (Map.Entry<String, String> e : settings.attributes.entrySet()) {
			Object v = attribute(event, e.getKey());
			if (v != null) {
				size += length(v);
				allowed.put(e.getValue(), v);
			}
		}
		if (size > settings.maxSize) {
			drops.drop("too large");
			return;
		}
		if (settings.fields.mistyped(allowed) != null) {
			drops.drop("field of wrong type");
			return;
		}
		allowed.put(IMPORTED_ID_FIELD, event.getId());
		if (event.getExtensions() != null && event.getExtensions().containsKey(RELAYED_ATTRIBUTE)) {
			allowed.put(RELAYED_FIELD, Boolean.TRUE);
		}
		publisher.deliverUntyped(allowed);
		forwarded.incrementAndGet();
	}

	private static long length(Object value) {
		return value == null ? 0 : value.toString().length();
	}

	private static Object attribute(CloudEvent event, String name) {
		return switch (name) {
			case "id" -> event.getId();
			case "source" -> event.getSource();
			case "type" -> event.getType();
			case "subject" -> event.getSubject();
			case "dataschema" -> event.getDataSchema();
			case "specversion" -> event.getSpecVersion();
			case "time" -> event.getTime() == null ? null : event.getTime().toString();
			default -> event.getExtensions() == null ? null : event.getExtensions().get(name);
		};
	}

	@Override
	public boolean isInbound() {
		return true;
	}

	@Override
	public String getTopic() {
		return settings.topic;
	}

	@Override
	public String getChannel() {
		return settings.channel;
	}

	@Override
	public long getForwarded() {
		return forwarded.get();
	}

	@Override
	public long getEchoes() {
		return echoes.get();
	}

	@Override
	public Map<String, Long> getDropped() {
		return drops.counts();
	}

}
