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
package org.gecko.messaging.core;

import static org.gecko.messaging.api.MessagingConstants.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;

/**
 * An instance without a broker: it records what is published and subscribed and delivers nothing,
 * the test does. With a {@link #window} a publish stays unconfirmed until the test confirms it,
 * and one beyond the window is refused, as Paho does beyond the receive maximum of the broker.
 */
final class ByHandInstance extends AbstractMessagingInstance {

	/** Most unconfirmed publishes, {@link Integer#MAX_VALUE} to confirm all at once. */
	volatile int window = Integer.MAX_VALUE;
	/** Run by each publish on the protocol, before it is recorded. */
	volatile Runnable onPublish;
	/** Whether the broker can be reached, see {@link #lose()}. */
	volatile boolean up = true;
	/** How often each subscription was made on one connection, by handle and connection. */
	final Map<String, Integer> made = new ConcurrentHashMap<>();
	/** The subscriptions the broker has on the current connection. */
	final Set<SubscriptionHandle> onBroker = ConcurrentHashMap.newKeySet();
	/** Run by each subscribe on the protocol, before it is recorded; what it throws, the subscribe throws. */
	volatile Runnable onSubscribe;
	/** How long each connect takes. */
	volatile long connectMillis;
	/** Run at the end of each connect that succeeds. */
	volatile Runnable onConnect;
	volatile int connects;
	private final List<SubscriptionHandle> subscriptions;
	private final List<SimpleMessageContext> published;
	private final List<Deferred<Void>> unconfirmed;

	ByHandInstance(Map<String, Object> config, List<SubscriptionHandle> subscriptions, List<SimpleMessageContext> published,
			List<Deferred<Void>> unconfirmed) {
		super("memory", new MessagingConfiguration(properties(config)),
				List.of(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_ORDERED, FEATURE_HEADERS, FEATURE_ACKNOWLEDGE, FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY,
						FEATURE_REPLY_TO_SUBSCRIPTION, FEATURE_GENERATE_CORRELATION_ID, FEATURE_GENERATE_REPLY_CHANNEL,
						FEATURE_POINT_TO_POINT));
		this.subscriptions = subscriptions;
		this.published = published;
		this.unconfirmed = unconfirmed;
	}

	private static Map<String, Object> properties(Map<String, Object> config) {
		Map<String, Object> props = new HashMap<>(config);
		props.put(MESSAGING_NAME_PROPERTY, "byhand");
		props.put("uri", "memory://byhand");
		return props;
	}

	@Override
	protected boolean doConnect(long timeoutMillis) throws IOException {
		long takes = connectMillis;
		if (takes > 0) {
			try {
				Thread.sleep(takes);
			} catch (InterruptedException e) {
				throw new IOException("interrupted", e);
			}
		}
		if (!up) {
			throw new IOException("down");
		}
		connects++;
		onBroker.clear();
		Runnable hook = onConnect;
		if (hook != null) {
			hook.run();
		}
		return false;
	}

	@Override
	protected void doDisconnect() {
		// nothing to disconnect
	}

	/** The largest message of the protocol, {@code 0} for no limit. */
	volatile long maxSize;

	@Override
	protected long maxMessageSize() {
		return maxSize;
	}

	@Override
	protected int protocolSendWindow() {
		return window;
	}

	@Override
	protected boolean isLinkUp() {
		return up;
	}

	/** Loses the connection; the instance reconnects once {@link #up} is set again. */
	void lose() {
		up = false;
		connectionLost(new IOException("lost"));
	}

	@Override
	protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) {
		Runnable hook = onPublish;
		if (hook != null) {
			hook.run();
		}
		if (window == Integer.MAX_VALUE) {
			published.add(context);
			return promises.resolved(null);
		}
		if (unconfirmed.size() >= window) {
			// as Paho does beyond the receive maximum of the broker
			throw new IllegalStateException("Too many publishes in progress");
		}
		Deferred<Void> confirmed = promises.deferred();
		unconfirmed.add(confirmed);
		published.add(context);
		return confirmed.getPromise();
	}

	@Override
	protected void doSubscribe(SubscriptionHandle handle) {
		Runnable hook = onSubscribe;
		if (hook != null) {
			hook.run();
		}
		subscriptions.add(handle);
		// by id: two handles can have the same identity hash code
		made.merge(handle.id() + "@" + connects, 1, Integer::sum);
		onBroker.add(handle);
	}

	@Override
	protected void doUnsubscribe(SubscriptionHandle handle) {
		// the handle drops what still arrives
		onBroker.remove(handle);
	}

}
