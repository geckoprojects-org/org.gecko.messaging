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
package org.gecko.messaging.tck;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.DEFAULT_REPLY_CHANNEL_PREFIX;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_REPLY_TO;
import static org.gecko.messaging.api.MessagingConstants.FEATURE_REPLY_TO_SUBSCRIPTION;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_TARGET_PROPERTY;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.ConnectionEvent;
import org.gecko.messaging.api.runtime.ConnectionListener;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.gecko.messaging.tck.spi.BrokerControl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.osgi.framework.ServiceReference;

/**
 * Connection loss: the instance reconnects on its own, restores its subscriptions and reports the
 * gap. Needs a {@link BrokerControl} of the TCK run.
 */
public class ReconnectTest extends AbstractMessagingTest {

	private BrokerControl control;

	@BeforeEach
	void needsBrokerControl() {
		ServiceReference<BrokerControl> ref = bundleContext.getServiceReference(BrokerControl.class);
		assumeTrue(ref != null, "no BrokerControl in this TCK run");
		control = bundleContext.getService(ref);
	}

	@AfterEach
	void brokerBack() {
		if (control != null) {
			control.setAvailable(true);
			tck.awaitConnected();
		}
	}

	private List<ConnectionEvent> listen() {
		List<ConnectionEvent> events = new CopyOnWriteArrayList<>();
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
		register(ConnectionListener.class, events::add, props);
		tck.awaitSize(events, 1);
		return events;
	}

	@Test
	void subscriptionsSurviveAConnectionLoss() throws Exception {
		String channel = tck.channel("reconnect");
		List<Message> received = collect(channel);
		List<ConnectionEvent> events = listen();
		publisher.publish(text(channel, "before")).getValue();
		tck.awaitSize(received, 1);
		control.dropConnections();
		tck.await("reconnected", () -> events.stream().anyMatch(ConnectionEvent::reconnect));
		assertThat(events).extracting(ConnectionEvent::state).containsSubsequence(ConnectionState.DISCONNECTED,
				ConnectionState.CONNECTED);
		ConnectionEvent back = events.stream().filter(ConnectionEvent::reconnect).findFirst().orElseThrow();
		assertThat(back.previousState()).as("the state before the reconnect").isEqualTo(ConnectionState.DISCONNECTED);
		publisher.publish(text(channel, "after")).getValue();
		tck.awaitSize(received, 2);
		assertThat(received).extracting(Tck::text).containsExactly("before", "after");
		assertThat(tck.service(MessageServiceRuntime.class).getRuntimeDTO().reconnects).isPositive();
	}

	@Test
	void publishFailsWhileDisconnectedAndWorksAfterwards() throws Exception {
		MessageServiceRuntime runtime = tck.service(MessageServiceRuntime.class);
		control.setAvailable(false);
		tck.await("disconnected", () -> runtime.getConnectionState() == ConnectionState.DISCONNECTED);
		String channel = tck.channel("offline");
		assertThat(publisher.publish(text(channel, "lost")).getFailure()).isNotNull();
		control.setAvailable(true);
		tck.awaitConnected();
		List<Message> received = collect(channel);
		publisher.publish(text(channel, "back")).getValue();
		tck.awaitSize(received, 1);
	}

	/**
	 * The connection breaks again while the instance restores its subscriptions (#41): the
	 * subscriptions, and with them a reply-to handler, are restored by the next attempt instead of
	 * ending.
	 */
	@Test
	void aConnectionLostWhileRestoringKeepsTheSubscriptions() throws Exception {
		String channel = tck.channel("reconnect", "restore");
		List<Message> received = collect(channel);
		boolean handler = tck.has(FEATURE_REPLY_TO_SUBSCRIPTION) && tck.has(FEATURE_REPLY_TO);
		String requests = tck.channel("reconnect", "restore", "requests");
		MessageServiceRuntime runtime = tck.service(MessageServiceRuntime.class);
		if (handler) {
			Hashtable<String, Object> props = new Hashtable<>();
			props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
			props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, requests);
			register(ReplyToSingleSubscriptionHandler.class,
					(request, response) -> response.content(Tck.bytes("re:" + Tck.text(request))).buildMessage(), props);
			tck.await("handler bound", () -> Arrays.stream(runtime.getRuntimeDTO().replyToSubscriptions)
					.anyMatch(d -> requests.equals(d.requestChannel.name) && d.requestChannel.connected));
		}
		List<ConnectionEvent> events = listen();
		assumeTrue(control.dropOnNextSubscribe(), "the broker control cannot drop a connection on subscribe");
		control.dropConnections();
		// the broken attempt counts as failed: the backoff grows, up to its default 30 s
		tck.await("reconnected", 50_000, () -> events.stream().anyMatch(ConnectionEvent::reconnect));
		publisher.publish(text(channel, "after")).getValue();
		tck.awaitSize(received, 1);
		assertThat(received).extracting(Tck::text).containsExactly("after");
		if (handler) {
			Message response = tck.service(ReplyToPublisher.class)
					.publishWithReply(builder().content(Tck.bytes("ping")).buildMessage(), builder().channel(requests)
							.correlationId("restore-1").replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("reconnect", "restore", "reply"))
							.buildContext())
					.getValue();
			assertThat(Tck.text(response)).isEqualTo("re:ping");
		}
	}

	/**
	 * An instance that resumes its session gets what the broker kept for it while it was away.
	 * The broker sends that right after the connect, before the instance has restored anything.
	 */
	@Test
	void whatTheBrokerKeptForAnAbsentSubscriberArrivesWhenItResumes() throws Exception {
		// the keys of every binding that can keep a session; the others ignore them
		Map<String, Object> keeps = Map.of("clientId", "tck-session-" + UUID.randomUUID().toString().substring(0, 8), "cleanStart",
				false, "sessionExpiryInterval", 300L, "cleanSession", false, "reconnectDelay", 3000L, "reconnectMaxDelay", 3000L);
		try (Sibling absent = new Sibling(tck, "session", keeps)) {
			absent.awaitConnected();
			List<ConnectionEvent> events = new CopyOnWriteArrayList<>();
			Hashtable<String, Object> props = new Hashtable<>();
			props.put(MESSAGING_TARGET_PROPERTY, "(" + MESSAGING_NAME_PROPERTY + "=" + absent.name() + ")");
			register(ConnectionListener.class, events::add, props);
			MessageSubscription subscriber = absent.service(MessageSubscription.class);
			Set<String> received = ConcurrentHashMap.newKeySet();
			int topics = 5;
			int each = 40;
			for (int t = 0; t < topics; t++) {
				String channel = tck.channel("resume", "t" + t);
				track(subscriber.subscribe(channel)).forEach(m -> received.add(channel + " " + Tck.text(m)));
			}
			MessageServiceRuntime runtime = tck.service(MessageServiceRuntime.class);
			long reconnects = runtime.getRuntimeDTO().reconnects;
			control.dropConnections();
			tck.await("the publisher is back", () -> runtime.getRuntimeDTO().reconnects > reconnects
					&& runtime.getConnectionState() == ConnectionState.CONNECTED);
			for (int i = 0; i < each; i++) {
				for (int t = 0; t < topics; t++) {
					publisher.publish(text(tck.channel("resume", "t" + t), Integer.toString(i))).getValue();
				}
			}
			assumeTrue(events.stream().noneMatch(ConnectionEvent::reconnect), "the subscriber was back before all was published");
			tck.await("the subscriber is back", () -> events.stream().anyMatch(ConnectionEvent::reconnect));
			assumeTrue(events.stream().filter(ConnectionEvent::reconnect).findFirst().orElseThrow().sessionPresent(),
					"the binding or the broker kept no session");
			try {
				tck.await("all kept messages", () -> received.size() >= topics * each);
			} catch (AssertionError e) {
				assertThat(received).as("the messages kept for the subscriber").hasSize(topics * each);
			}
		}
	}

}
