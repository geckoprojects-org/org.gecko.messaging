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
package org.gecko.messaging.mqtt3;

import static org.gecko.messaging.api.MessagingConstants.*;

import java.util.Locale;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.MqttTopic;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.FeatureNotSupportedException;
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
 * A messaging instance over MQTT 3.1.1 with the Paho client — one client per instance, for
 * brokers and devices without MQTT 5.
 * <p>
 * Reconnects, acknowledgement, queues and re-queue work as in the MQTT 5 instance: Paho's
 * automatic reconnect is off, received QoS 1/2 messages are acknowledged manually, point-to-point
 * channels are shared subscriptions ({@code $share/<group>/<topic>}, which MQTT 3.1.1 does not
 * define but brokers such as Mosquitto, HiveMQ and EMQX offer), a re-queued message is published
 * again.
 * <p>
 * MQTT 3.1.1 carries only topic, payload, QoS and the retain flag. Without CloudEvents the
 * instance announces no content type, headers, time-to-live or reply-to; with structured
 * CloudEvents ({@code cloudEvents=structured}) the JSON envelope carries content type, headers,
 * correlation and reply-to, and the instance announces them.
 * <p>
 * Configuration, besides the common keys: {@code uri} ({@code tcp://}, {@code ssl://},
 * {@code ws://}, {@code wss://}; over TLS with the {@code tls.*} keys of the core),
 * {@code cleanSession} (default {@code true}),
 * {@code keepAliveInterval} (s, default 30), {@code maxInflight} (default 100), {@code qos}
 * (default publish and subscribe QoS, default 1), {@code maxMessageSize} (bytes, default 1 MiB,
 * packets received and messages sent), {@code sharedGroup} (group of point-to-point
 * subscriptions, default {@value #DEFAULT_SHARED_GROUP}: every instance on a queue competes for
 * its messages, whatever its name).
 */
public final class Mqtt3Instance extends AbstractMessagingInstance {

	private static final Logger LOG = Logger.getLogger(Mqtt3Instance.class.getName());

	/** The protocol name. */
	public static final String PROTOCOL = "mqtt3";

	static final List<String> FEATURES = List.of(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_ORDERED, FEATURE_POINT_TO_POINT, FEATURE_WILDCARD,
			FEATURE_QOS, FEATURE_RETAIN, FEATURE_AUTO_CREATE, FEATURE_ACKNOWLEDGE);


	/** Connect return codes that end the reconnect cycle: bad credentials, not authorised. */
	private static final Set<Integer> FATAL = Set.of((int) MqttException.REASON_CODE_FAILED_AUTHENTICATION,
			(int) MqttException.REASON_CODE_NOT_AUTHORIZED);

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
	/** {@code maxInflight}: the client refuses publishes beyond. */
	private final int maxInflight;
	/** Largest packet received and message sent, in bytes. */
	private final long maxMessageSize;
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
	/** What a packet may carry besides the largest payload: the topic (at most 65535 bytes) and the header. */
	static final int PACKET_OVERHEAD = 1 << 17;
	/** Most fingerprints of re-queued messages kept, see {@link #requeue}. */
	static final int REQUEUE_MEMORY = 1024;

	/**
	 * Fingerprints (topic and payload) of messages this instance published again after a reject:
	 * MQTT 3.1.1 has no properties to mark such a message, so it is recognized by this bounded set
	 * and dropped when rejected again ({@link Acknowledger#MAX_REQUEUES}). An equal message coming
	 * later is at worst dropped instead of re-queued once. Guarded by itself.
	 */
	private final Map<Long, Boolean> requeued = new LinkedHashMap<>(16, 0.75f, false) {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
			return size() > REQUEUE_MEMORY;
		}
	};


	/**
	 * Creates the instance.
	 *
	 * @param config the configuration
	 */
	public Mqtt3Instance(MessagingConfiguration config) {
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
		this.maxInflight = (int) config.number("maxInflight", 100, 1, 65_535);
		this.maxMessageSize = Math.min(Integer.MAX_VALUE, config.number("maxMessageSize", 1 << 20));
	}

	/** The client refuses publishes beyond {@code maxInflight}. */
	@Override
	protected int protocolSendWindow() {
		return maxInflight;
	}

	@Override
	protected boolean doConnect(long timeoutMillis) throws Exception {
		MqttAsyncClient c = new MqttAsyncClient(config.uri(), config.clientId(), new MemoryPersistence());
		c.setCallback(new Callback(c));
		c.setManualAcks(true);
		MqttConnectOptions options = new MqttConnectOptions();
		options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
		options.setAutomaticReconnect(false);
		options.setCleanSession(config.bool("cleanSession", true));
		options.setKeepAliveInterval(keepAlive);
		options.setConnectionTimeout((int) Math.max(1, (timeoutMillis + 999) / 1000));
		options.setMaxInflight(maxInflight);
		// the limit is that of the payload; a packet carries its topic and header besides
		options.setMaxInboundPacketSize(maxMessageSize == 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, maxMessageSize + PACKET_OVERHEAD));
		if (config.username() != null) {
			options.setUserName(config.username());
		}
		if (config.password() != null) {
			options.setPassword(config.password().toCharArray());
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
		return token.getSessionPresent();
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
		Deferred<Void> deferred = promises.deferred();
		client().publish(context.getChannel(), message, null, new IMqttActionListener() {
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
		// subscribed again for a higher QoS, the broker sends retained messages again: MQTT 3.1.1
		// has no retain handling, so existing receivers may get a retained message twice then
		IMqttMessageListener listener = (topic, message) -> {
			arrived(message);
			group.dispatch(context(topic, message), message.getPayload(), new Received(c, topic, message));
		};
		try {
			IMqttToken token = c.subscribe(filter, qos, null, null, listener);
			token.waitForCompletion(config.connectTimeout());
			int[] granted = token.getGrantedQos();
			if (granted != null && granted.length > 0 && granted[0] >= 0x80) {
				throw new MessagingException("The broker refused the subscription of " + filter);
			}
			group.subscribed(granted != null && granted.length > 0 ? granted[0] : qos);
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
			c.unsubscribe(filter, null, new IMqttActionListener() {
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
			if (!MqttTopic.isMatched(h.channel(), topic)) {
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
			if (MqttTopic.isMatched(queue, topic)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Publishes a rejected message again, as it came; the broker picks the receiver anew.
	 *
	 * @return the promise of the copy, {@code null} if the message was re-queued before and is dropped
	 */
	private Promise<Void> requeue(String topic, MqttMessage message) {
		long fingerprint = ((long) topic.hashCode() << 32) ^ (Arrays.hashCode(message.getPayload()) & 0xffffffffL);
		synchronized (requeued) {
			if (requeued.remove(fingerprint) != null) {
				LOG.fine(() -> "Dropping a rejected message on " + topic + ": it was re-queued before");
				return null;
			}
			requeued.put(fingerprint, Boolean.TRUE);
		}
		return handBack(topic, message);
	}

	/** Publishes a queue message no subscription of this instance saw again, as it came. */
	private Promise<Void> handBack(String topic, MqttMessage message) {
		return publishAgain(new SimpleMessageContextBuilder().channel(topic).extensionEntry(EXTENSION_QOS, message.getQos()).buildSimple(),
				message.getPayload());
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
				Mqtt3Instance.this.complete(c, message);
				return;
			}
			copy.onSuccess(done -> Mqtt3Instance.this.complete(c, message)).onFailure(e -> notGivenBack(topic, e));
		}

		@Override
		public synchronized void requeue() {
			again = Mqtt3Instance.this.requeue(topic, message);
		}

		@Override
		public synchronized void handBack() {
			again = Mqtt3Instance.this.handBack(topic, message);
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
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder();
		b.channel(topic);
		b.extensionEntry(EXTENSION_QOS, message.getQos());
		if (message.isRetained()) {
			b.extensionEntry(EXTENSION_RETAIN, Boolean.TRUE);
		}
		return b.buildSimple();
	}

	private final class Callback implements MqttCallback {

		private final MqttAsyncClient owner;

		Callback(MqttAsyncClient owner) {
			this.owner = owner;
		}

		@Override
		public void connectionLost(Throwable cause) {
			if (client == owner) {
				Mqtt3Instance.this.connectionLost(cause);
			}
		}

		@Override
		public void messageArrived(String topic, MqttMessage message) {
			// only messages no subscription listener took, left over from an ended subscription:
			// those of a queue go back to it, the others every receiver has anyway
			if (left(topic)) {
				Received received = new Received(owner, topic, message);
				received.handBack();
				received.complete();
			} else if (!resumed(owner, topic, message)) {
				complete(owner, message);
			}
		}

		@Override
		public void deliveryComplete(IMqttDeliveryToken token) {
			// publish promises complete through their own listeners
		}

	}

}
