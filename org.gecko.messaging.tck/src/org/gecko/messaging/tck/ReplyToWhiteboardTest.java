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
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.stream.IntStream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.dto.ReplyToSubscriptionDTO;
import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.osgi.framework.ServiceRegistration;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.SimplePushEventSource;

/**
 * The responding side of reply-to: handlers registered as whiteboard services (MSG160).
 */
public class ReplyToWhiteboardTest extends AbstractMessagingTest {

	private MessageServiceRuntime runtime;
	private ReplyToPublisher replyTo;

	@BeforeEach
	void needsWhiteboard() {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SUBSCRIPTION) && tck.has(FEATURE_REPLY_TO));
		runtime = tck.service(MessageServiceRuntime.class);
		replyTo = tck.service(ReplyToPublisher.class);
	}

	private Hashtable<String, Object> handlerProperties(String channel) {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		return props;
	}

	private ReplyToSubscriptionDTO awaitBound(String channel) {
		ReplyToSubscriptionDTO[] found = new ReplyToSubscriptionDTO[1];
		tck.await("handler bound on " + channel, () -> {
			found[0] = Arrays.stream(runtime.getRuntimeDTO().replyToSubscriptions)
					.filter(d -> channel.equals(d.requestChannel.name) && d.requestChannel.connected).findFirst().orElse(null);
			return found[0] != null;
		});
		return found[0];
	}

	private MessageContext request(String channel, String id) {
		// a reply channel an instance answers by default (MSG: replyToAllowed)
		return builder().channel(channel).correlationId(id)
				.replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("wb", id, "reply")).buildContext();
	}

	@Test
	void requestNamingAForeignReplyChannelIsNotAnswered() throws Exception {
		String channel = tck.channel("wb", "foreign");
		String foreign = tck.channel("wb", "foreign", "victim");
		List<String> handled = Collections.synchronizedList(new ArrayList<>());
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			handled.add(Tck.text(request));
			return response.content(Tck.bytes("answer")).buildMessage();
		}, handlerProperties(channel));
		awaitBound(channel);
		List<Message> atVictim = collect(foreign);
		publisher.publish(builder().content(Tck.bytes("redirect")).buildMessage(),
				builder().channel(channel).correlationId("f-1").replyTo(foreign).buildContext()).getValue();
		tck.await("request refused", () -> awaitBound(channel).refusedRequests == 1);
		tck.settle();
		assertThat(handled).as("not handled at all").isEmpty();
		assertThat(atVictim).as("no response to a channel the sender chose").isEmpty();
	}

	@Test
	void singleHandlerAnswers() throws Exception {
		String channel = tck.channel("wb", "single");
		ReplyToSingleSubscriptionHandler handler = (request, response) -> response
				.content(Tck.bytes(Tck.text(request).toUpperCase())).buildMessage();
		register(ReplyToSingleSubscriptionHandler.class, handler, handlerProperties(channel));
		ReplyToSubscriptionDTO dto = awaitBound(channel);
		assertThat(dto.many).isFalse();
		assertThat(dto.handlerService).isNotNull();
		Message response = replyTo.publishWithReply(builder().content(Tck.bytes("hello")).buildMessage(), request(channel, "s-1"))
				.getValue();
		assertThat(Tck.text(response)).isEqualTo("HELLO");
		assertThat(response.getContext().getCorrelationId()).isEqualTo("s-1");
	}

	@Test
	void manyHandlerStreamsAndCompletes() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_MANY));
		String channel = tck.channel("wb", "many");
		PushStreamProvider psp = new PushStreamProvider();
		ReplyToManySubscriptionHandler handler = (request, responses) -> psp
				.streamOf(List.of("1", "2", "3").stream().map(s -> responses.get().content(Tck.bytes(Tck.text(request) + s)).buildMessage()));
		register(ReplyToManySubscriptionHandler.class, handler, handlerProperties(channel));
		assertThat(awaitBound(channel).many).isTrue();
		List<String> got = Collections.synchronizedList(new ArrayList<>());
		replyTo.publishWithReplyMany(builder().content(Tck.bytes("n")).buildMessage(), request(channel, "m-1")).map(Tck::text)
				.forEach(got::add).getValue();
		assertThat(got).containsExactly("n1", "n2", "n3");
	}

	@Test
	void defaultReplyChannelForRequestsWithout() throws Exception {
		String channel = tck.channel("wb", "default");
		String replies = tck.channel("wb", "default", "replies");
		Hashtable<String, Object> props = handlerProperties(channel);
		props.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, replies);
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> response.content(Tck.bytes("d")).buildMessage(), props);
		awaitBound(channel);
		List<Message> received = collect(replies);
		publisher.publish(text(channel, "no reply-to")).getValue();
		tck.awaitSize(received, 1);
		assertThat(Tck.text(received.get(0))).isEqualTo("d");
	}

	@Test
	void handlerWithoutTargetIsNotBound() {
		String channel = tck.channel("wb", "untargeted");
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> null, props);
		tck.settle();
		assertThat(runtime.getRuntimeDTO().replyToSubscriptions).noneMatch(d -> channel.equals(d.requestChannel.name));
	}

	@Test
	void unregisteringUnbinds() {
		String channel = tck.channel("wb", "gone");
		var registration = bundleContext.registerService(ReplyToSingleSubscriptionHandler.class,
				(request, response) -> response.buildMessage(), handlerProperties(channel));
		awaitBound(channel);
		registration.unregister();
		tck.await("handler unbound", () -> Arrays.stream(runtime.getRuntimeDTO().replyToSubscriptions)
				.noneMatch(d -> channel.equals(d.requestChannel.name)));
	}

	/** Changed properties bound the handler once more each time, and unregistering left the last binding. */
	@Test
	void aHandlerWhosePropertiesChangeStaysBoundOnceAndIsUnboundWhenItGoes() throws Exception {
		String channel = tck.channel("rpc", "modified");
		List<String> handled = Collections.synchronizedList(new ArrayList<>());
		Hashtable<String, Object> props = handlerProperties(channel);
		ServiceRegistration<ReplyToSingleSubscriptionHandler> registration = bundleContext.registerService(
				ReplyToSingleSubscriptionHandler.class, (request, response) -> {
					handled.add(Tck.text(request));
					return response.content(Tck.bytes("r")).buildMessage();
				}, props);
		try {
			awaitBound(channel);
			for (int change = 1; change <= 2; change++) {
				props.put("changed", change);
				registration.setProperties(props);
				tck.settle();
				awaitBound(channel);
			}
			assertThat(Arrays.stream(runtime.getRuntimeDTO().replyToSubscriptions).filter(d -> channel.equals(d.requestChannel.name)))
					.as("bindings of the handler").hasSize(1);
			replyTo.publishWithReply(builder().content(Tck.bytes("once")).buildMessage(), request(channel, "mod-1")).getValue();
			tck.settle();
			assertThat(handled).as("one subscription of the request channel").containsExactly("once");
		} finally {
			registration.unregister();
		}
		tck.await("handler unbound", () -> Arrays.stream(runtime.getRuntimeDTO().replyToSubscriptions)
				.noneMatch(d -> channel.equals(d.requestChannel.name)));
		publisher.publish(builder().content(Tck.bytes("gone")).buildMessage(), request(channel, "mod-2")).getValue();
		tck.settle();
		assertThat(handled).as("no request reaches the unregistered handler").containsExactly("once");
	}

	@Test
	void aFailingHandlerFailsTheRequestAtOnce() throws Exception {
		String channel = tck.channel("wb", "failing");
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			throw new IllegalStateException("internal detail");
		}, handlerProperties(channel));
		awaitBound(channel);
		long start = System.currentTimeMillis();
		Throwable failure = replyTo.publishWithReply(builder().content(Tck.bytes("x")).buildMessage(), request(channel, "e-1"))
				.getFailure();
		assertThat(failure).isInstanceOf(MessagingException.class).hasMessageContaining("responder failed")
				.hasMessageNotContaining("internal detail");
		assertThat(System.currentTimeMillis() - start).as("not by the reply timeout").isLessThan(tck.timeout());
	}

	@Test
	void aSlowConsumerReceivesEveryResponseOfAFastResponder() throws Exception {
		// the responder's stream is synchronous and pushes at once; the consumer is slower: the
		// responder is held back by the send window, the requester by its buffer, nothing fails
		assumeTrue(tck.has(FEATURE_REPLY_TO_MANY));
		int count = 500;
		String channel = tck.channel("wb", "flow");
		PushStreamProvider psp = new PushStreamProvider();
		ReplyToManySubscriptionHandler handler = (request, responses) -> psp.streamOf(
				IntStream.range(0, count).mapToObj(n -> responses.get().content(Tck.bytes(String.valueOf(n))).buildMessage()));
		register(ReplyToManySubscriptionHandler.class, handler, handlerProperties(channel));
		awaitBound(channel);
		List<String> got = Collections.synchronizedList(new ArrayList<>());
		Promise<Void> done = replyTo.publishWithReplyMany(builder().content(Tck.bytes("n")).buildMessage(), request(channel, "flow-1"))
				.map(Tck::text).forEach(t -> {
					if (got.size() % 50 == 0) {
						try {
							Thread.sleep(20);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}
					got.add(t);
				});
		assertThat(done.getFailure()).isNull();
		assertThat(got).containsExactlyElementsOf(IntStream.range(0, count).mapToObj(String::valueOf).toList());
		tck.await("response stream closed", () -> runtime.getRuntimeDTO().replyStreams.length == 0);
	}

	@Test
	void aFailingResponseStreamEndsWithAnError() throws Exception {
		assumeTrue(tck.has(FEATURE_REPLY_TO_MANY));
		String channel = tck.channel("wb", "failingMany");
		PushStreamProvider psp = new PushStreamProvider();
		// a stream that delivers one response and then fails, as an event source reports a failure
		ReplyToManySubscriptionHandler handler = (request, responses) -> {
			SimplePushEventSource<Message> source = psp.createSimpleEventSource(Message.class);
			source.connectPromise().onSuccess(v -> {
				source.publish(responses.get().content(Tck.bytes("1")).buildMessage());
				source.error(new IllegalStateException("internal detail"));
			});
			return psp.createStream(source);
		};
		register(ReplyToManySubscriptionHandler.class, handler, handlerProperties(channel));
		awaitBound(channel);
		Throwable failure = replyTo.publishWithReplyMany(builder().content(Tck.bytes("n")).buildMessage(), request(channel, "e-2"))
				.forEach(m -> {
				}).getFailure();
		assertThat(failure).isInstanceOf(MessagingException.class).hasMessageContaining("responder failed");
	}

	/*
	 * Feedback (#44): the implementation never feeds back by itself. A response never comes back
	 * as a request, whatever the configuration.
	 */

	@Test
	void aHandlerWhoseReplyChannelIsItsRequestChannelIsNotBound() throws Exception {
		String channel = tck.channel("wb", "selfReply");
		Hashtable<String, Object> props = handlerProperties(channel);
		props.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, channel);
		List<String> handled = Collections.synchronizedList(new ArrayList<>());
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			handled.add(Tck.text(request));
			return response.content(Tck.bytes("again")).buildMessage();
		}, props);
		tck.settle();
		assertThat(runtime.getRuntimeDTO().replyToSubscriptions).noneMatch(d -> channel.equals(d.requestChannel.name));
		publisher.publish(text(channel, "start")).getValue();
		tck.settle();
		assertThat(handled).as("its responses would come back as requests").isEmpty();
	}

	@Test
	void aHandlerWhoseRequestChannelMatchesItsReplyChannelIsNotBound() {
		assumeTrue(tck.has(FEATURE_WILDCARD));
		String channel = tck.channel("wb", "wildReply", tck.multiWildcard());
		Hashtable<String, Object> props = handlerProperties(channel);
		props.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, tck.channel("wb", "wildReply", "replies"));
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> response.buildMessage(), props);
		tck.settle();
		assertThat(runtime.getRuntimeDTO().replyToSubscriptions).noneMatch(d -> channel.equals(d.requestChannel.name));
	}

	@Test
	void aRequestWhoseReplyChannelIsTheRequestChannelIsNotHandled() throws Exception {
		// allowed by replyToAllowed, so only the feedback check refuses it
		String channel = DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("wb", "selfRequest");
		List<String> handled = Collections.synchronizedList(new ArrayList<>());
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			handled.add(Tck.text(request));
			return response.content(Tck.bytes("answer")).buildMessage();
		}, handlerProperties(channel));
		awaitBound(channel);
		publisher.publish(builder().content(Tck.bytes("q")).buildMessage(),
				builder().channel(channel).correlationId("self-1").replyTo(channel).buildContext()).getValue();
		tck.await("request refused", () -> awaitBound(channel).refusedRequests == 1);
		tck.settle();
		assertThat(handled).as("not handled at all").isEmpty();
	}

	@Test
	void twoHandlersDoNotAnswerEachOther() throws Exception {
		String a = tck.channel("wb", "pingPong", "a");
		String b = tck.channel("wb", "pingPong", "b");
		List<String> atA = Collections.synchronizedList(new ArrayList<>());
		List<String> atB = Collections.synchronizedList(new ArrayList<>());
		Hashtable<String, Object> propsA = handlerProperties(a);
		propsA.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, b);
		Hashtable<String, Object> propsB = handlerProperties(b);
		propsB.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, a);
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			atA.add(Tck.text(request));
			return response.content(Tck.bytes("from a")).buildMessage();
		}, propsA);
		register(ReplyToSingleSubscriptionHandler.class, (request, response) -> {
			atB.add(Tck.text(request));
			return response.content(Tck.bytes("from b")).buildMessage();
		}, propsB);
		awaitBound(a);
		awaitBound(b);
		publisher.publish(text(a, "start")).getValue();
		tck.await("the response of a not taken as request by b", () -> awaitBound(b).refusedRequests == 1);
		tck.settle();
		assertThat(atA).containsExactly("start");
		assertThat(atB).isEmpty();
	}

	@Test
	void aResponseBuiltWithoutTheBuilderIsMarkedToo() throws Exception {
		String channel = tck.channel("wb", "ownMessage");
		String replies = tck.channel("wb", "ownMessage", "replies");
		Hashtable<String, Object> props = handlerProperties(channel);
		props.put(REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY, replies);
		// the handler ignores the builder it is given
		register(ReplyToSingleSubscriptionHandler.class,
				(request, response) -> builder().channel(replies).content(Tck.bytes("own")).buildMessage(), props);
		awaitBound(channel);
		List<Message> received = collect(replies);
		publisher.publish(text(channel, "q")).getValue();
		tck.awaitSize(received, 1);
		// on protocols with string headers the value arrives as text
		assertThat(String.valueOf(received.get(0).getContext().getHeaders().get(HEADER_REPLY_EXCHANGE))).isEqualTo("true");
	}

}
