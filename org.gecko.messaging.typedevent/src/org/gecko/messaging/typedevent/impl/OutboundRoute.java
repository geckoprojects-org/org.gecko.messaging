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
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_QOS;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_QOS;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;
import static org.gecko.messaging.typedevent.TypedEventBridgeConstants.*;

import java.nio.ByteBuffer;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.gecko.messaging.api.MessagePublisher;
import org.gecko.messaging.api.cloudevents.CloudEventMessageContextBuilder;
import org.gecko.messaging.core.cloudevents.Json;
import org.gecko.messaging.typedevent.TypedEventRoute;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.typedevent.TypedEventConstants;
import org.osgi.service.typedevent.UntypedEventHandler;

/**
 * An outbound route: handles the typed events of a topic and publishes them to a channel, as
 * CloudEvents with the allowed fields as JSON data. Events that came in through an inbound route
 * are never published.
 */
@Component(configurationPid = OUTBOUND_PID, configurationPolicy = ConfigurationPolicy.REQUIRE, service = {})
public final class OutboundRoute implements UntypedEventHandler, TypedEventRoute {

	private final AtomicLong forwarded = new AtomicLong();
	/** Static and mandatory: bound before {@link #activate}. */
	private MessagePublisher publisher;
	private Map<String, Object> instance;
	private RouteSettings settings;
	private String source;
	private Integer qos;
	private Drops drops;
	private ServiceRegistration<?> registration;
	private boolean relayImported;

	@Reference(name = "messaging")
	void bindMessaging(MessagePublisher publisher, Map<String, Object> properties) {
		this.publisher = publisher;
		this.instance = properties;
	}

	@Activate
	void activate(BundleContext context, Map<String, Object> properties) {
		this.settings = new RouteSettings(properties);
		Routes.requireCloudEvents(instance);
		Object node = properties.get(NODE_ID);
		this.source = node != null && !node.toString().isBlank() ? node.toString() : context.getProperty(Constants.FRAMEWORK_UUID);
		Object q = properties.get(QOS);
		this.qos = q == null ? null : Integer.valueOf(q.toString().trim());
		if (qos != null && !Routes.features(instance).contains(FEATURE_QOS)) {
			// every event would fail
			throw new IllegalArgumentException(QOS + " is set, but the messaging instance " + instance.get(MESSAGING_NAME_PROPERTY)
					+ " does not announce qos");
		}
		this.drops = new Drops("Outbound route " + settings.topic + " -> " + settings.channel);
		this.relayImported = RouteSettings.bool(properties, RELAY_IMPORTED);
		// without relayImported never what an inbound route delivered: no feedback; with it the
		// handler counts what was relayed before
		String filter = relayImported ? null : "(!(" + IMPORTED_ID_FIELD + "=*))";
		Object extra = properties.get(EVENT_FILTER);
		if (extra != null && !extra.toString().isBlank()) {
			filter = filter == null ? extra.toString().trim() : "(&" + filter + extra.toString().trim() + ")";
		}
		if (filter != null) {
			try {
				FrameworkUtil.createFilter(filter);
			} catch (InvalidSyntaxException e) {
				throw new IllegalArgumentException("Invalid " + EVENT_FILTER, e);
			}
		}
		Hashtable<String, Object> props = Routes.serviceProperties(properties);
		props.put(DIRECTION, DIRECTION_OUT);
		props.put(TypedEventConstants.TYPED_EVENT_TOPICS, settings.topic);
		if (filter != null) {
			props.put(TypedEventConstants.TYPED_EVENT_FILTER, filter);
		}
		this.registration = context.registerService(new String[] { UntypedEventHandler.class.getName(), TypedEventRoute.class.getName() },
				this, props);
	}

	@Deactivate
	void deactivate() {
		try {
			registration.unregister();
		} catch (IllegalStateException e) {
			// unregistered with the bundle
		}
	}

	@Override
	public void notifyUntyped(String topic, Map<String, Object> event) {
		if (event == null) {
			return;
		}
		boolean imported = event.containsKey(IMPORTED_ID_FIELD);
		if (imported && !relayImported) {
			return;
		}
		if (imported && event.containsKey(RELAYED_FIELD)) {
			drops.drop("relayed before");
			return;
		}
		Map<String, Object> data = settings.fields.filter(event);
		String missing = settings.fields.missing(data);
		if (missing != null) {
			drops.drop("required field missing");
			return;
		}
		byte[] json;
		try {
			json = Json.write(data, Routes.MAX_DEPTH).getBytes(UTF_8);
		} catch (IllegalArgumentException e) {
			drops.drop("nested too deep");
			return;
		}
		if (json.length > settings.maxSize) {
			drops.drop("too large");
			return;
		}
		publisher.publish(b -> {
			b.channel(settings.channel).contentType("application/json").content(ByteBuffer.wrap(json));
			if (qos != null) {
				b.extensionEntry(EXTENSION_QOS, qos);
			}
			if (imported) {
				b.header(RELAYED_ATTRIBUTE, "true");
			}
			return b.adapt(CloudEventMessageContextBuilder.class).id(EventIds.next()).type(settings.type).source(source)
					.time(OffsetDateTime.now(ZoneOffset.UTC)).messageContextBuilder().buildMessage();
		}).onSuccess(v -> forwarded.incrementAndGet()).onFailure(t -> drops.drop("not published (" + t.getClass().getSimpleName() + ")"));
	}

	@Override
	public boolean isInbound() {
		return false;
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
		return 0;
	}

	@Override
	public Map<String, Long> getDropped() {
		return drops.counts();
	}

}
