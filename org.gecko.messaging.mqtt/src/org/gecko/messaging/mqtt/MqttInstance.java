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
package org.gecko.messaging.mqtt;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.util.Locale;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.paho.mqttv5.client.IMqttMessageListener;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttActionListener;
import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.MqttSubscription;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.UserProperty;
import org.eclipse.paho.mqttv5.common.util.MqttTopicValidator;
import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.core.AbstractMessagingInstance;
import org.gecko.messaging.core.Acknowledger;
import org.gecko.messaging.core.Extensions;
import org.gecko.messaging.core.MessagingConfiguration;
import org.gecko.messaging.core.SharedArrivals;
import org.gecko.messaging.core.SimpleMessageContext;
import org.gecko.messaging.core.SimpleMessageContextBuilder;
import org.gecko.messaging.core.SubscriptionGroup;
import org.gecko.messaging.core.SubscriptionHandle;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;

/**
 * A messaging instance over MQTT 5 with the Paho client — one client per instance.
 * <p>
 * The instance owns reconnecting: Paho's automatic reconnect is off, every connect attempt has a
 * deadline, subscriptions are restored by the instance. Received QoS 1/2 messages are
 * acknowledged manually — on receipt, or when the subscription decides — so the broker's
 * {@code receiveMaximum} bounds the unacknowledged messages. Point-to-point channels are shared
 * subscriptions ({@code $share/<group>/<topic>}); within the instance a queue message goes to one
 * of its local subscriptions, in turn. Reply-to uses the MQTT 5 response topic and correlation
 * data. A rejected message is acknowledged and dropped; with re-queue it is published again
 * unchanged and the original acknowledged (MQTT redelivers unacknowledged messages only on a
 * reconnect with a kept session).
 * <p>
 * Configuration, besides the common keys: {@code uri} ({@code tcp://}, {@code ssl://},
 * {@code ws://}, {@code wss://}; over TLS with the {@code tls.*} keys of the core),
 * {@code cleanStart} (default {@code true}),
 * {@code sessionExpiryInterval} (s, default 0), {@code keepAliveInterval} (s, default 30),
 * {@code receiveMaximum} (default 100, at most {@code bufferSize}), {@code qos} (default publish and subscribe QoS, default 1),
 * {@code maxMessageSize} (bytes, default 1 MiB, packets received and messages sent),
 * {@code sharedGroup} (group of point-to-point subscriptions, default
 * {@value #DEFAULT_SHARED_GROUP}: every instance on a queue competes for its messages, whatever its
 * name).
 */
public final class MqttInstance extends AbstractMessagingInstance {

	private static final Logger LOG = Logger.getLogger(MqttInstance.class.getName());

	/** The protocol name. */
	public static final String PROTOCOL = "mqtt";

	/**
	 * User property marking a message published again after a reject with re-queue; such a
	 * message is not re-queued a second time ({@link Acknowledger#MAX_REQUEUES}). Not a header.
	 */
	static final String REQUEUED_PROPERTY = "requeued";

	/** User property carrying the content encoding, which MQTT 5 has no field for. */
	public static final String CONTENT_ENCODING_PROPERTY = "content-encoding";

	static final List<String> FEATURES = List.of(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_ORDERED, FEATURE_POINT_TO_POINT, FEATURE_WILDCARD,
			FEATURE_CONTENT_TYPE, FEATURE_HEADERS, FEATURE_QOS, FEATURE_TIME_TO_LIVE, FEATURE_RETAIN, FEATURE_AUTO_CREATE,
			FEATURE_ACKNOWLEDGE, FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SUBSCRIPTION,
			FEATURE_GENERATE_CORRELATION_ID, FEATURE_GENERATE_REPLY_CHANNEL);

	/** MQTT 5 reason codes that end the reconnect cycle: bad credentials, not authorised, bad auth method, banned. */
	private static final Set<Integer> FATAL = Set.of(0x86, 0x87, 0x8A, 0x8C);

	private final int defaultQos;
	/**
	 * Shared subscription group of a queue. One group for all instances: a queue is one set of
	 * competing receivers, and MQTT keeps the groups of different topic filters apart.
	 */
	static final String DEFAULT_SHARED_GROUP = "messaging";

	private final String sharedGroup;
	/** The client on which a failed hand-back was last warned of. */
	private volatile Object notGivenBackOn;
	/** {@code keepAliveInterval}, seconds. */
	private final int keepAlive;
	/** {@code sessionExpiryInterval}, seconds. */
	private final long sessionExpiry;
	/** Largest packet received and message sent, in bytes. */
	private final long maxMessageSize;
	/** {@code receiveMaximum}, at most {@code bufferSize}. */
	private final int receiveWindow;
	private volatile MqttAsyncClient client;
	/** Broker subscriptions by topic filter, with the local subscriptions they feed. */
	private final Map<String, SubscriptionGroup> filters = new ConcurrentHashMap<>();
	/** Subscriptions can overlap: a message several of them receive is acknowledged once. */
	private final SharedArrivals arrivals = new SharedArrivals();
	/**
	 * Queues this instance has just left, by topic filter: the broker may have sent messages for
	 * them before it learned of the UNSUBSCRIBE, and those go back to the queue. The value is the
	 * {@link System#nanoTime()} until which the entry is kept, {@link Long#MAX_VALUE} until the
	 * broker answered.
	 */
	private final Map<String, Long> leaving = new ConcurrentHashMap<>();
	private static final long LEAVING_GRACE_NANOS = TimeUnit.SECONDS.toNanos(10);
	/**
	 * What a packet may carry besides the largest payload: topic, properties and header. A
	 * message with more is refused on publish, as a receiver with the same limit could not take it.
	 */
	static final int PACKET_OVERHEAD = 1 << 17;
	/** The broker's receive maximum of the current connection, from its CONNACK. */
	private volatile int serverReceiveMaximum = 65_535;

	/**
	 * Creates the instance.
	 *
	 * @param config the configuration
	 */
	public MqttInstance(MessagingConfiguration config) {
		super(PROTOCOL, config, FEATURES);
		if (config.uri() == null) {
			throw new MessagingException("An MQTT instance needs a 'uri'");
		}
		// what the client would refuse on every connect or publish is refused here, once
		String scheme;
		try {
			scheme = URI.create(config.uri()).getScheme();
		} catch (IllegalArgumentException e) {
			scheme = null;
		}
		if (scheme == null || !Set.of("tcp", "ssl", "ws", "wss").contains(scheme.toLowerCase(Locale.ROOT))) {
			throw new MessagingException("The 'uri' of an MQTT instance needs one of the schemes tcp, ssl, ws and wss");
		}
		this.defaultQos = (int) config.number("qos", QOS_AT_LEAST_ONCE, 0, 2);
		this.sharedGroup = config.string("sharedGroup", DEFAULT_SHARED_GROUP);
		if (sharedGroup.contains("/") || sharedGroup.contains("+") || sharedGroup.contains("#")) {
			throw new MessagingException("'sharedGroup' must not contain /, + or #: " + sharedGroup);
		}
		this.keepAlive = (int) config.number("keepAliveInterval", 30, 0, 65_535);
		this.maxMessageSize = Math.min(Integer.MAX_VALUE, config.number("maxMessageSize", 1 << 20));
		this.receiveWindow = receiveWindow("receiveMaximum", 100);
		this.sessionExpiry = config.number("sessionExpiryInterval", 0, 0, 0xFFFF_FFFFL);
	}

	@Override
	protected boolean doConnect(long timeoutMillis) throws Exception {
		MqttAsyncClient c = new MqttAsyncClient(config.uri(), config.clientId(), new MemoryPersistence());
		c.setCallback(new Callback(c));
		c.setManualAcks(true);
		MqttConnectionOptions options = new MqttConnectionOptions();
		options.setAutomaticReconnect(false);
		options.setCleanStart(config.bool("cleanStart", true));
		options.setSessionExpiryInterval(sessionExpiry);
		options.setKeepAliveInterval(keepAlive);
		options.setConnectionTimeout((int) Math.max(1, (timeoutMillis + 999) / 1000));
		options.setReceiveMaximum(receiveWindow);
		// the limit is that of the payload; a packet carries its topic and properties besides.
		// No limit is not sent: zero is a protocol error
		options.setMaximumPacketSize(maxMessageSize == 0 ? null : maxMessageSize + PACKET_OVERHEAD);
		if (config.username() != null) {
			options.setUserName(config.username());
		}
		if (config.password() != null) {
			options.setPassword(config.password().getBytes(UTF_8));
		}
		// client certificate and trust of the instance, and no delay of small packets; the host name
		// check of the client stays on
		options.setSocketFactory(tls.socketFactory());
		client = c;
		filters.clear();
		leaving.clear();
		arrivals.clear();
		IMqttToken token = c.connect(options);
		token.waitForCompletion(timeoutMillis);
		if (!c.isConnected()) {
			throw new MessagingException("MQTT connect to " + config.displayUri() + " did not complete");
		}
		// the client refuses publishes beyond the broker's receive maximum (65535 when not sent)
		MqttProperties connack = token.getResponseProperties();
		Integer receiveMaximum = connack == null ? null : connack.getReceiveMaximum();
		serverReceiveMaximum = receiveMaximum == null || receiveMaximum <= 0 ? 65_535 : receiveMaximum;
		return token.getSessionPresent();
	}

	@Override
	protected int protocolSendWindow() {
		return serverReceiveMaximum;
	}

	@Override
	protected int receiveWindow() {
		return receiveWindow;
	}

	/**
	 * Says goodbye to the broker and waits until that is sent. Not {@code disconnectForcibly}: it
	 * waits for an answer MQTT does not know, its full timeout every time.
	 *
	 * @return {@code false} if the client is not connected or did not get it out in time
	 */
	private static boolean leave(MqttAsyncClient c) {
		if (!c.isConnected()) {
			return false;
		}
		try {
			c.disconnect(0).waitForCompletion(1000);
			return true;
		} catch (MqttException e) {
			// not allowed on the callback thread of the client, or the connection just broke
			LOG.log(Level.FINE, "MQTT disconnect failed", e);
			return false;
		}
	}

	@Override
	protected void doDisconnect() {
		MqttAsyncClient c = client;
		client = null;
		filters.clear();
		if (c == null) {
			return;
		}
		try {
			if (!leave(c)) {
				// also while it connects: the client refuses to close then, and left alone it would
				// keep its socket and threads and could still complete the connect
				c.disconnectForcibly(0, 0, false);
			}
		} catch (MqttException | RuntimeException e) {
			LOG.log(Level.FINE, "MQTT disconnect failed", e);
		}
		try {
			c.close(true);
		} catch (MqttException | RuntimeException e) {
			LOG.log(Level.FINE, "MQTT close failed", e);
		}
	}

	@Override
	protected boolean createsChannelsImplicitly() {
		return true;
	}

	/** User property names the binding uses itself; an application header must not take them. */
	static final Set<String> RESERVED_PROPERTIES = Set.of(REQUEUED_PROPERTY, CONTENT_ENCODING_PROPERTY);

	@Override
	protected void checkContext(MessageContext context, boolean publish) {
		for (String key : context.getHeaders().keySet()) {
			if (RESERVED_PROPERTIES.contains(key)) {
				// it would be stripped (requeued) or read as content encoding on receipt
				throw new FeatureNotSupportedException(FEATURE_HEADERS,
						"The header '" + key + "' is reserved by the MQTT binding");
			}
		}
	}

	@Override
	protected long maxMessageSize() {
		return maxMessageSize;
	}

	@Override
	protected boolean isLinkUp() {
		MqttAsyncClient c = client;
		return c != null && c.isConnected();
	}

	@Override
	protected boolean isFatal(Throwable failure) {
		return failure instanceof MqttException e && FATAL.contains(e.getReasonCode());
	}

	@Override
	protected String cloudEventHeaderPrefix() {
		// CloudEvents MQTT binding, binary mode: attributes are user properties without prefix
		return "";
	}

	private MqttAsyncClient client() {
		MqttAsyncClient c = client;
		if (c == null || !c.isConnected()) {
			throw new MessagingException("MQTT client of " + getName() + " is not connected");
		}
		return c;
	}

	/** One warning per connection; the others at FINE: a closed queue subscription gives back a window of messages. */
	private void notGivenBack(String topic, Throwable e) {
		Object c = client;
		Level level = notGivenBackOn == c ? Level.FINE : Level.WARNING;
		notGivenBackOn = c;
		LOG.log(level, () -> "MQTT could not give a message on " + topic
				+ " back to its queue; the broker sends it again after the next connect: " + e);
	}

	private int qos(MessageContext context) {
		int q = Extensions.qos(context);
		if (q > 2) {
			throw new FeatureNotSupportedException(FEATURE_QOS, "MQTT knows the qualities of service 0, 1 and 2, not " + q);
		}
		return q < 0 ? defaultQos : q;
	}

	private String topicFilter(SubscriptionHandle h) {
		if (CHANNEL_TYPE_QUEUE.equals(h.context().getExtensions().get(EXTENSION_CHANNEL_TYPE))) {
			return "$share/" + sharedGroup + "/" + h.channel();
		}
		return h.channel();
	}

	// ------------------------------------------------------------------ publish

	@Override
	protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) throws Exception {
		byte[] bytes = new byte[payload.remaining()];
		payload.get(bytes);
		MqttMessage message = new MqttMessage(bytes);
		message.setQos(qos(context));
		message.setRetained(Boolean.TRUE.equals(Extensions.bool(context.getExtensions().get(EXTENSION_RETAIN))));
		MqttProperties props = new MqttProperties();
		if (context.getContentType() != null) {
			props.setContentType(context.getContentType());
		}
		if (context.getReplyToChannel() != null) {
			props.setResponseTopic(context.getReplyToChannel());
		}
		if (context.getCorrelationId() != null) {
			props.setCorrelationData(context.getCorrelationId().getBytes(UTF_8));
		}
		Long ttl = Extensions.number(context.getExtensions().get(EXTENSION_TIME_TO_LIVE));
		if (ttl != null) {
			props.setMessageExpiryInterval(Math.max(1, (ttl + 999) / 1000));
		}
		List<UserProperty> user = new ArrayList<>();
		if (context.getContentEncoding() != null) {
			user.add(new UserProperty(CONTENT_ENCODING_PROPERTY, context.getContentEncoding()));
		}
		context.getHeaders().forEach((k, v) -> user.add(new UserProperty(k, String.valueOf(v))));
		if (!user.isEmpty()) {
			props.setUserProperties(user);
		}
		message.setProperties(props);
		if (maxMessageSize > 0) {
			// an upper bound of the encoded size: every string has a length of two bytes
			long besides = 64L + utf8(context.getChannel()) + utf8(context.getContentType()) + utf8(context.getReplyToChannel())
					+ utf8(context.getCorrelationId());
			for (UserProperty u : user) {
				besides += 5L + utf8(u.getKey()) + utf8(u.getValue());
			}
			if (besides > PACKET_OVERHEAD) {
				throw new MessagingException("The channel and headers of a message for " + context.getChannel() + " take "
						+ besides + " bytes, more than the " + PACKET_OVERHEAD + " a message may carry besides its payload");
			}
		}
		Deferred<Void> deferred = promises.deferred();
		client().publish(context.getChannel(), message, null, new MqttActionListener() {
			@Override
			public void onSuccess(IMqttToken token) {
				deferred.resolve(null);
			}

			@Override
			public void onFailure(IMqttToken token, Throwable failure) {
				deferred.fail(failure == null ? new MessagingException("MQTT publish failed") : failure);
			}
		});
		return deferred.getPromise();
	}

	private static long utf8(String s) {
		// three bytes are the most a char takes
		return s == null ? 0 : 2L + 3L * s.length();
	}

	// ------------------------------------------------------------------ subscribe

	@Override
	protected void doSubscribe(SubscriptionHandle handle) throws Exception {
		String filter = topicFilter(handle);
		for (;;) {
			SubscriptionGroup group = filters.computeIfAbsent(filter, f -> new SubscriptionGroup(f.startsWith("$share/")));
			// one at a time per filter: the last subscription leaving takes the broker subscription
			// with it, and one that joins meanwhile must not be left on a group that is gone
			synchronized (group) {
				if (filters.get(filter) == group) {
					subscribe(handle, filter, group);
					return;
				}
			}
		}
	}

	/** Called with the monitor of the group, which is the one in {@link #filters}. */
	private void subscribe(SubscriptionHandle handle, String filter, SubscriptionGroup group) throws Exception {
		int qos = group.add(handle, qos(handle.context()));
		if (qos < 0) {
			return; // the broker subscription serves it
		}
		MqttAsyncClient c;
		try {
			c = client();
		} catch (RuntimeException e) {
			if (group.remove(handle)) {
				filters.remove(filter, group);
			}
			throw e;
		}
		String plain = handle.channel();
		IMqttMessageListener listener = (topic, message) -> {
			arrived(message);
			if (!topic.equals(plain) && !MqttTopicValidator.isMatched(plain, topic)) {
				// the client picks the listener by subscription identifier, and a message kept in a
				// resumed session carries that of the connection before, which now is another filter's
				unclaimed(c, topic, message);
				return;
			}
			group.dispatch(context(topic, message), message.getPayload(), new Received(c, topic, message));
		};
		try {
			MqttSubscription subscription = new MqttSubscription(filter, qos);
			if (group.isSubscribed()) {
				// subscribed again for a higher QoS: retained messages only for a new subscription,
				// the existing receivers have them
				subscription.setRetainHandling(1);
			}
			IMqttToken token = c.subscribe(new MqttSubscription[] { subscription }, null, null, listener, new MqttProperties());
			token.waitForCompletion(config.connectTimeout());
			int[] codes = token.getReasonCodes();
			if (codes != null && codes.length > 0 && codes[0] >= 0x80) {
				throw new MessagingException("The broker refused the subscription of " + filter + " (reason code 0x"
						+ Integer.toHexString(codes[0]) + ")");
			}
			group.subscribed(codes != null && codes.length > 0 ? codes[0] : qos);
		} catch (Exception e) {
			if (group.remove(handle)) {
				// the broker may have made the subscription all the same, or make it yet
				unsubscribe(c, filter, null);
				filters.remove(filter, group);
			}
			throw e;
		}
	}

	@Override
	protected void doUnsubscribe(SubscriptionHandle handle) {
		String filter = topicFilter(handle);
		SubscriptionGroup group = filters.get(filter);
		if (group == null) {
			return;
		}
		synchronized (group) {
			if (filters.get(filter) != group || !group.remove(handle)) {
				return;
			}
			// the group leaves the map last: until then a new subscription of the filter finds it
			// and waits here, so that its SUBSCRIBE follows this UNSUBSCRIBE
			unsubscribe(client, filter, filter.startsWith("$share/") ? handle.channel() : null);
			filters.remove(filter, group);
		}
	}

	/**
	 * @param queue the topic filter of a queue whose subscription ends, {@code null} for a topic
	 */
	private void unsubscribe(MqttAsyncClient c, String filter, String queue) {
		if (c == null || !c.isConnected()) {
			return;
		}
		if (queue != null) {
			leaving.put(queue, Long.MAX_VALUE);
		}
		try {
			c.unsubscribe(filter, null, new MqttActionListener() {
				@Override
				public void onSuccess(IMqttToken token) {
					answered();
				}

				@Override
				public void onFailure(IMqttToken token, Throwable failure) {
					answered();
				}

				private void answered() {
					if (queue != null) {
						// what the broker sent before may still wait in the client
						leaving.replace(queue, System.nanoTime() + LEAVING_GRACE_NANOS);
					}
				}
			});
		} catch (MqttException | RuntimeException e) {
			LOG.log(Level.FINE, "MQTT unsubscribe of " + filter + " failed", e);
			if (queue != null) {
				leaving.remove(queue);
			}
		}
	}

	/** A message no listener of a subscription took. */
	private void unclaimed(MqttAsyncClient c, String topic, MqttMessage message) {
		if (left(topic)) {
			Received received = new Received(c, topic, message);
			received.handBack();
			received.complete();
		} else if (!resumed(c, topic, message)) {
			complete(c, message);
		}
	}

	/**
	 * A message no listener took, for a subscription of this instance: the broker resumed the
	 * session and sends what it kept before the subscriptions are restored, which is when their
	 * listeners are set.
	 *
	 * @return {@code false} if the instance has no subscription for the topic
	 */
	private boolean resumed(MqttAsyncClient c, String topic, MqttMessage message) {
		SubscriptionGroup topics = null;
		SubscriptionGroup queue = null;
		for (SubscriptionHandle h : openSubscriptions()) {
			if (!MqttTopicValidator.isMatched(h.channel(), topic)) {
				continue;
			}
			if (topicFilter(h).startsWith("$share/")) {
				queue = queue == null ? new SubscriptionGroup(true) : queue;
				queue.add(h, 0);
			} else {
				topics = topics == null ? new SubscriptionGroup(false) : topics;
				topics.add(h, 0);
			}
		}
		// which of its subscriptions the broker sent it for is not known: the topic comes first
		SubscriptionGroup group = topics != null ? topics : queue;
		if (group == null) {
			return false;
		}
		group.dispatch(context(topic, message), message.getPayload(), new Received(c, topic, message));
		return true;
	}

	/** @return {@code true} if the topic belongs to a queue this instance has just left */
	private boolean left(String topic) {
		if (leaving.isEmpty()) {
			return false;
		}
		long now = System.nanoTime();
		leaving.values().removeIf(until -> until != Long.MAX_VALUE && until - now < 0);
		for (String queue : leaving.keySet()) {
			if (MqttTopicValidator.isMatched(queue, topic)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Publishes a rejected message again, marked as re-queued; the broker picks the receiver anew.
	 *
	 * @return the promise of the copy, {@code null} if the message was re-queued before and is dropped
	 */
	private Promise<Void> requeue(String topic, MqttMessage message) {
		if (requeued(message)) {
			LOG.fine(() -> "Dropping a rejected message on " + topic + ": it was re-queued before");
			return null;
		}
		return publishAgain(again(topic, message, true), message.getPayload());
	}

	/**
	 * Publishes a queue message no subscription of this instance saw again, as it came: with its
	 * mark if it was re-queued before, and without a new one.
	 */
	private Promise<Void> handBack(String topic, MqttMessage message) {
		return publishAgain(again(topic, message, requeued(message)), message.getPayload());
	}

	private static boolean requeued(MqttMessage message) {
		List<UserProperty> user = message.getProperties() == null ? null : message.getProperties().getUserProperties();
		return user != null && user.stream().anyMatch(u -> REQUEUED_PROPERTY.equals(u.getKey()));
	}

	/** The context of a received message for publishing it again. */
	private static SimpleMessageContext again(String topic, MqttMessage message, boolean mark) {
		SimpleMessageContextBuilder b = builder(topic, message).extensionEntry(EXTENSION_RETAIN, null);
		Long expiry = message.getProperties() == null ? null : message.getProperties().getMessageExpiryInterval();
		if (expiry != null) {
			b.extensionEntry(EXTENSION_TIME_TO_LIVE, expiry * 1000);
		}
		if (mark) {
			b.header(REQUEUED_PROPERTY, "1");
		}
		return b.buildSimple();
	}

	/**
	 * A received message on its way through the subscriptions. One that goes back to its queue is
	 * published again through the send window of the instance, as every message is, and completed
	 * at the broker once that copy is confirmed: if the copy fails, the original stays unsettled
	 * and the broker sends it again after the next connect.
	 */
	private final class Received implements SubscriptionGroup.Broker {

		private final MqttAsyncClient c;
		private final String topic;
		private final MqttMessage message;
		/** The copy on its way back to the queue, {@code null} if there is none; guarded by this. */
		private Promise<Void> again;

		Received(MqttAsyncClient c, String topic, MqttMessage message) {
			this.c = c;
			this.topic = topic;
			this.message = message;
		}

		@Override
		public void complete() {
			Promise<Void> copy;
			synchronized (this) {
				copy = again;
			}
			if (copy == null) {
				MqttInstance.this.complete(c, message);
				return;
			}
			copy.onSuccess(done -> MqttInstance.this.complete(c, message)).onFailure(e -> notGivenBack(topic, e));
		}

		@Override
		public synchronized void requeue() {
			again = MqttInstance.this.requeue(topic, message);
		}

		@Override
		public synchronized void handBack() {
			again = MqttInstance.this.handBack(topic, message);
		}

	}


	/** A subscription listener was called with a message. */
	private void arrived(MqttMessage message) {
		if (message.getQos() > 0) {
			arrivals.arrived(message);
		}
	}

	private void complete(MqttAsyncClient c, MqttMessage message) {
		if (message.getQos() == 0 || !arrivals.settles(message)) {
			return;
		}
		try {
			c.messageArrivedComplete(message.getId(), message.getQos());
		} catch (MqttException | RuntimeException e) {
			LOG.log(Level.FINE, "MQTT acknowledgement failed", e);
		}
	}

	private static SimpleMessageContext context(String topic, MqttMessage message) {
		return builder(topic, message).buildSimple();
	}

	private static SimpleMessageContextBuilder builder(String topic, MqttMessage message) {
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel(topic);
		MqttProperties p = message.getProperties();
		if (p != null) {
			b.contentType(p.getContentType());
			b.replyTo(p.getResponseTopic());
			if (p.getCorrelationData() != null) {
				b.correlationId(new String(p.getCorrelationData(), UTF_8));
			}
			if (p.getUserProperties() != null) {
				for (UserProperty u : p.getUserProperties()) {
					if (REQUEUED_PROPERTY.equals(u.getKey())) {
						continue;
					}
					if (CONTENT_ENCODING_PROPERTY.equals(u.getKey())) {
						b.contentEncoding(u.getValue());
					} else {
						b.header(u.getKey(), u.getValue());
					}
				}
			}
		}
		b.extensionEntry(EXTENSION_QOS, message.getQos());
		if (message.isRetained()) {
			b.extensionEntry(EXTENSION_RETAIN, Boolean.TRUE);
		}
		return b;
	}

	private final class Callback implements MqttCallback {

		private final MqttAsyncClient owner;

		Callback(MqttAsyncClient owner) {
			this.owner = owner;
		}

		@Override
		public void disconnected(MqttDisconnectResponse response) {
			if (client == owner) {
				connectionLost(response == null ? null : response.getException());
			}
		}

		@Override
		public void mqttErrorOccurred(MqttException exception) {
			LOG.log(Level.WARNING, "MQTT error on " + getName(), exception);
		}

		@Override
		public void messageArrived(String topic, MqttMessage message) {
			// only messages no subscription listener took, left over from an ended subscription:
			// those of a queue go back to it, the others every receiver has anyway
			unclaimed(owner, topic, message);
		}

		@Override
		public void deliveryComplete(IMqttToken token) {
			// publish promises complete through their own listeners
		}

		@Override
		public void connectComplete(boolean reconnect, String serverURI) {
			// the instance tracks the connection itself
		}

		@Override
		public void authPacketArrived(int reasonCode, MqttProperties properties) {
			// no enhanced authentication
		}

	}

}
