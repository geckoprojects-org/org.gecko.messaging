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
package org.gecko.messaging.typedevent;

/**
 * Configuration of the Typed Event bridge. A route is one factory configuration: inbound routes
 * deliver what arrives on a messaging channel as typed events on a topic, outbound routes publish
 * the typed events of a topic to a channel. Nothing is forwarded without a route.
 */
public final class TypedEventBridgeConstants {

	private TypedEventBridgeConstants() {
	}

	/** Factory PID of inbound routes: messaging channel to typed event topic. */
	public static final String INBOUND_PID = "org.gecko.messaging.typedevent.in";

	/** Factory PID of outbound routes: typed event topic to messaging channel. */
	public static final String OUTBOUND_PID = "org.gecko.messaging.typedevent.out";

	/**
	 * Filter selecting the messaging instance, over its service properties, e.g.
	 * {@code (osgi.messaging.name=main)}. Required; the instance must announce
	 * {@code cloudEvents}.
	 */
	public static final String MESSAGING_TARGET = "messaging.target";

	/** The typed event topic, without wildcards. Required. */
	public static final String TOPIC = "topic";

	/** The messaging channel, without wildcards. Required. */
	public static final String CHANNEL = "channel";

	/** The CloudEvent {@code type} sent, and expected on receipt. Required. */
	public static final String CLOUDEVENT_TYPE = "cloudevent.type";

	/**
	 * The allow-list: fields that pass, dotted paths for fields of nested maps
	 * ({@code meta.owner}). Comma-separated, or a String array. Required; nothing else passes.
	 */
	public static final String FIELDS = "fields";

	/** Fields that must be present; an event without one of them is dropped. */
	public static final String FIELDS_REQUIRED = "fields.required";

	/**
	 * Types of fields, checked on receipt: {@code field:type}, comma-separated, with type one of
	 * {@code string}, {@code long}, {@code double}, {@code number}, {@code boolean}, {@code map},
	 * {@code list}.
	 */
	public static final String FIELDS_TYPES = "fields.types";

	/**
	 * Inbound: CloudEvent attributes put into the event, {@code attribute->field},
	 * comma-separated. Attributes are {@code id}, {@code source}, {@code type}, {@code subject},
	 * {@code time} and extension names. Without it no attribute reaches the application.
	 */
	public static final String CLOUDEVENT_ATTRIBUTES = "cloudevent.attributes";

	/** Inbound: drop an event with fields outside the allow-list instead of removing them. */
	public static final String STRICT = "strict";

	/** Largest JSON data of an event in bytes, both directions. */
	public static final String MAX_SIZE = "maxSize";

	/** Default of {@link #MAX_SIZE}: 64 KiB. It cannot be unbounded. */
	public static final long DEFAULT_MAX_SIZE = 65_536;

	/** Outbound: the CloudEvent {@code source}; the framework UUID by default. */
	public static final String NODE_ID = "node.id";

	/** Outbound: QoS of the published messages, where the instance supports it. */
	public static final String QOS = "qos";

	/** Outbound: an additional filter over the event data, as {@code event.filter}. */
	public static final String EVENT_FILTER = "event.filter";

	/**
	 * Outbound: also forward events an inbound route delivered (boolean, default {@code false}).
	 * An event is relayed at most once: the relayed CloudEvent carries {@link #RELAYED_ATTRIBUTE},
	 * an inbound route marks such an event with {@link #RELAYED_FIELD}, and no outbound route
	 * relays it again (drop {@code "relayed before"}). Within one bridge a relay cannot loop
	 * anyway: its own events come back as echoes.
	 */
	public static final String RELAY_IMPORTED = "relayImported";

	/** Service property of a {@link TypedEventRoute}: {@link #DIRECTION_IN} or {@link #DIRECTION_OUT}. */
	public static final String DIRECTION = "direction";

	/** An inbound route. */
	public static final String DIRECTION_IN = "in";

	/** An outbound route. */
	public static final String DIRECTION_OUT = "out";

	/**
	 * The field an inbound route adds to every event it delivers: the CloudEvent id. Outbound
	 * routes never publish an event that has it, so what came from outside does not go out again
	 * (no feedback, also not over several nodes). Applications can use it to trace an event, and
	 * with the id's sequence number to detect duplicates and gaps.
	 */
	public static final String IMPORTED_ID_FIELD = "_geckoCloudEventId";

	/**
	 * The field an inbound route adds to an event that was relayed before (it carried
	 * {@link #RELAYED_ATTRIBUTE}). An outbound route never relays such an event again.
	 */
	public static final String RELAYED_FIELD = "_geckoRelayed";

	/** CloudEvent extension attribute of an event an outbound route relayed: {@code true}. */
	public static final String RELAYED_ATTRIBUTE = "geckorelayed";

}
