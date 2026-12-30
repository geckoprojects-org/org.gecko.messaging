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
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_SESSION_CHANNEL_PREFIX_PROPERTY;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.dto.ReplyToSubscriptionDTO;
import org.gecko.messaging.api.replyto.MessagingSession;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.replyto.SessionEndedException;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.gecko.messaging.api.util.Flows;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.SimplePushEventSource;

/**
 * Duplex sessions (#19): a stream from the responder and messages to it, for as long as the
 * session lives — the case of a video stream steered by commands.
 */
public class SessionTest extends AbstractMessagingTest {

	private ReplyToPublisher replyTo;
	private final List<MessagingSession> sessions = new ArrayList<>();
	private final PushStreamProvider streams = new PushStreamProvider();
	/** An instance of its own for the handlers, where a test needs other limits. */
	private Sibling responder;

	@BeforeEach
	void needsSessions() {
		assumeTrue(tck.has(FEATURE_REPLY_TO_SESSION));
		replyTo = tck.service(ReplyToPublisher.class);
	}

	@AfterEach
	void closeSessions() throws Exception {
		sessions.forEach(MessagingSession::close);
		if (responder != null) {
			responder.close();
		}
	}

	private void handler(String channel, ReplyToSessionHandler handler) {
		handler(channel, null, handler);
	}

	private void handler(String channel, String sessionChannelPrefix, ReplyToSessionHandler handler) {
		Hashtable<String, Object> props = handlerProperties(channel, tck.filter());
		if (sessionChannelPrefix != null) {
			props.put(REPLY_TO_SUBSCRIPTION_SESSION_CHANNEL_PREFIX_PROPERTY, sessionChannelPrefix);
		}
		register(ReplyToSessionHandler.class, handler, props);
		tck.settle();
	}

	private static Hashtable<String, Object> handlerProperties(String channel, String target) {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, target);
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		return props;
	}

	/** Starts an instance with limits of its own and binds a handler of sessions to it. */
	private void responder(Map<String, Object> limits, String channel, ReplyToSessionHandler handler) throws Exception {
		responder = new Sibling(tck, "responder", limits);
		responder.awaitConnected();
		register(ReplyToSessionHandler.class, handler, handlerProperties(channel, responderFilter()));
	}

	private String responderFilter() {
		return "(" + MESSAGING_NAME_PROPERTY + "=" + responder.name() + ")";
	}

	/** Waits until the responder subscribed the channels of its handlers. */
	private void awaitHandlers(int count) {
		tck.await("handlers bound", () -> responder.runtime().getRuntimeDTO().replyToSubscriptions.length == count);
		tck.settle();
	}

	/** A requester that speaks the protocol by hand, so that it can stop anywhere in it. */
	private final class ByHand {

		private final String id = UUID.randomUUID().toString();
		private final String reply = DEFAULT_REPLY_CHANNEL_PREFIX + "tck/" + id;
		private final List<Message> received = collect(reply);

		private void open(String channel) throws Exception {
			publisher.publish(builder().content(Tck.bytes("open")).buildMessage(), builder().channel(channel).correlationId(id)
					.replyTo(reply).header(HEADER_SESSION, "open").header(HEADER_SESSION_LEASE, 60_000L).buildContext()).getValue();
		}

		private void control(String kind, long granted) throws Exception {
			String channel = String.valueOf(control("accept").getContext().getHeaders().get(HEADER_SESSION_CHANNEL));
			publisher.publish(builder().buildMessage(), builder().channel(channel).correlationId(id).header(HEADER_SESSION, kind)
					.header(HEADER_SESSION_GRANTED, granted).buildContext()).getValue();
		}

		private Message control(String kind) {
			return received.stream().filter(m -> kind.equals(m.getContext().getHeaders().get(HEADER_SESSION))).findFirst().orElse(null);
		}

		private List<String> messages() {
			return received.stream().filter(m -> !m.getContext().getHeaders().containsKey(HEADER_SESSION)).map(Tck::text).toList();
		}
	}

	private MessagingSession open(String channel) throws Exception {
		MessagingSession s = replyTo.openSession(text(channel, "open")).getValue();
		sessions.add(s);
		return s;
	}

	@Test
	void aSessionCarriesBothDirections() throws Exception {
		String channel = tck.channel("session", "echo");
		// every command is answered: the commands stream is connected when the answers start
		handler(channel, (request, commands, builders) -> commands
				.map(c -> builders.get().content(Tck.bytes("echo " + Tck.text(c))).buildMessage()));
		MessagingSession s = open(channel);
		List<Message> received = new CopyOnWriteArrayList<>();
		track(s.receive()).forEach(received::add);
		// sent at once after the open: held until the handler's stream is connected
		for (int i = 0; i < 5; i++) {
			s.send(builder().content(Tck.bytes("c" + i)).buildMessage()).getValue();
		}
		tck.awaitSize(received, 5);
		assertThat(received).extracting(Tck::text).containsExactly("echo c0", "echo c1", "echo c2", "echo c3", "echo c4");
		assertThat(received.get(0).getContext().getCorrelationId()).isEqualTo(s.getSessionId());
	}

	@Test
	void theEndOfTheRespondersStreamEndsTheSessionAfterItsMessages() throws Exception {
		String channel = tck.channel("session", "frames");
		handler(channel, (request, commands, builders) -> streams.streamOf(
				Stream.of("f0", "f1", "f2").map(f -> builders.get().content(Tck.bytes(f)).buildMessage())));
		MessagingSession s = open(channel);
		List<Message> received = new CopyOnWriteArrayList<>();
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onClose(ended::countDown).forEach(received::add);
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the receive stream ends").isTrue();
		assertThat(received).extracting(Tck::text).containsExactly("f0", "f1", "f2");
		s.closed().getValue();
	}

	@Test
	void closingTheSessionEndsTheHandlersStreams() throws Exception {
		String channel = tck.channel("session", "close");
		CountDownLatch commandsEnded = new CountDownLatch(1);
		SimplePushEventSource<Message> frames = streams.createSimpleEventSource(Message.class);
		handler(channel, (request, commands, builders) -> {
			commands.onClose(commandsEnded::countDown).forEach(c -> {
				// commands are consumed apart from the frames
			});
			return streams.createStream(frames);
		});
		MessagingSession s = open(channel);
		track(s.receive()).forEach(m -> {
			// frames
		});
		s.close();
		assertThat(commandsEnded.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the requester's stream ends at the handler").isTrue();
		assertThat(s.closed().getFailure()).isNull();
		tck.await("no open session", () -> openSessions(channel) == 0);
		frames.close();
	}

	@Test
	void aRequesterThatPingsKeepsItsSessionBeyondTheLease() throws Exception {
		String channel = tck.channel("session", "lease");
		handler(channel, (request, commands, builders) -> {
			commands.forEach(c -> {
				// nothing
			});
			return streams.createStream(streams.createSimpleEventSource(Message.class));
		});
		// a short lease; the session object is dropped without close, as by a crashed requester
		MessagingSession s = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).extensionEntry(EXTENSION_SESSION_LEASE, 1000L).buildContext()).getValue();
		assertThat(openSessions(channel)).isEqualTo(1);
		// a live requester pings: the session stays beyond its lease
		Thread.sleep(2500);
		assertThat(openSessions(channel)).as("pinged, still open").isEqualTo(1);
		s.close();
		tck.await("closed", () -> openSessions(channel) == 0);
	}

	@Test
	void aRequesterThatGoesSilentIsDroppedAfterItsLease() throws Exception {
		String channel = tck.channel("session", "silent");
		CountDownLatch commandsEnded = new CountDownLatch(1);
		handler(channel, (request, commands, builders) -> {
			commands.onClose(commandsEnded::countDown).forEach(c -> {
				// nothing
			});
			return streams.createStream(streams.createSimpleEventSource(Message.class));
		});
		// a requester that opens and is never heard of again: no pings, no close
		String reply = DEFAULT_REPLY_CHANNEL_PREFIX + "tck/" + UUID.randomUUID();
		publisher.publish(builder().content(Tck.bytes("open")).buildMessage(), builder().channel(channel).correlationId("silent-1")
				.replyTo(reply).header(HEADER_SESSION, "open").header(HEADER_SESSION_LEASE, 1000L).buildContext()).getValue();
		tck.await("the session opened", () -> openSessions(channel) == 1);
		assertThat(commandsEnded.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("ended after the lease").isTrue();
		tck.await("no open session", () -> openSessions(channel) == 0);
	}

	@Test
	void sessionsBeyondTheLimitAreRefused() throws Exception {
		String channel = tck.channel("session", "limit");
		handler(channel, (request, commands, builders) -> {
			commands.forEach(c -> {
				// nothing
			});
			return streams.createStream(streams.createSimpleEventSource(Message.class));
		});
		Throwable refused = null;
		for (int i = 0; i < 64 && refused == null; i++) {
			Promise<MessagingSession> p = replyTo.openSession(text(channel, "open"));
			refused = p.getFailure();
			if (refused == null) {
				sessions.add(p.getValue());
			}
		}
		assertThat(refused).as("refused beyond maxSessions").isNotNull();
	}

	/** More of them than the responder has workers: each waits for credit in the middle of its stream. */
	@Test
	void requestersThatTakeNothingMoreHoldUpNobodyElse() throws Exception {
		String channel = tck.channel("session", "stalled");
		String single = tck.channel("session", "stalled", "single");
		responder(Map.of("workerThreads", 2L), channel, (request, commands, builders) -> streams.streamOf(
				IntStream.range(0, 5).mapToObj(i -> builders.get().content(Tck.bytes("m" + i)).buildMessage())));
		register(ReplyToSingleSubscriptionHandler.class,
				(request, builder) -> builder.content(Tck.bytes("re " + Tck.text(request))).buildMessage(),
				handlerProperties(single, responderFilter()));
		awaitHandlers(2);
		List<ByHand> stalled = Stream.generate(ByHand::new).limit(4).toList();
		tck.settle();
		for (ByHand requester : stalled) {
			requester.open(channel);
			tck.await("accepted", () -> requester.control("accept") != null);
			requester.control("ready", 1);
			tck.await("the one message granted", () -> requester.messages().size() == 1);
		}
		for (int i = 0; i < 5; i++) {
			assertThat(Tck.text(replyTo.publishWithReply(text(single, "r" + i)).getValue())).as("a request beside them").isEqualTo("re r" + i);
		}
		for (ByHand requester : stalled) {
			assertThat(requester.messages()).as("no more than granted").containsExactly("m0");
			requester.control("credit", 10);
		}
		for (ByHand requester : stalled) {
			tck.await("the end of the stream", () -> requester.control("close") != null && requester.messages().size() == 5);
			assertThat(requester.messages()).containsExactly("m0", "m1", "m2", "m3", "m4");
		}
	}

	/** The requester chooses the lease: a few {@code open} sent and forgotten kept everybody else out for as long. */
	@Test
	void aSessionNeverConfirmedGivesWayToANewOneAndAConfirmedOneDoesNot() throws Exception {
		String channel = tck.channel("session", "giveway");
		responder(Map.of("maxSessions", 2L, "sessionLease", 1000L), channel,
				(request, commands, builders) -> commands.map(c -> builders.get().content(Tck.bytes("echo " + Tck.text(c))).buildMessage()));
		awaitHandlers(1);
		MessagingSession confirmed = open(channel);
		List<Message> echoes = collect(confirmed.receive());
		confirmed.send(builder().content(Tck.bytes("a")).buildMessage()).getValue();
		tck.awaitSize(echoes, 1);
		ByHand forgotten = new ByHand();
		tck.settle();
		forgotten.open(channel);
		tck.await("accepted", () -> forgotten.control("accept") != null);
		// longer than the lease of the responder, far less than the one this requester asked for
		Thread.sleep(1500);

		MessagingSession late = open(channel);
		List<Message> lateEchoes = collect(late.receive());
		late.send(builder().content(Tck.bytes("b")).buildMessage()).getValue();
		tck.awaitSize(lateEchoes, 1);
		tck.await("the forgotten session is told", () -> forgotten.control("close") != null);
		assertThat(forgotten.control("close").getContext().getHeaders()).as("not taken for a complete stream").containsKey(HEADER_REPLY_ERROR);
		confirmed.send(builder().content(Tck.bytes("c")).buildMessage()).getValue();
		tck.awaitSize(echoes, 2);
		assertThat(echoes).extracting(Tck::text).as("the confirmed session goes on").containsExactly("echo a", "echo c");
	}

	@Test
	void aSessionWithoutResponderFails() throws Exception {
		String channel = tck.channel("session", "nobody");
		Promise<MessagingSession> p = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).extensionEntry(EXTENSION_REPLY_TIMEOUT, 500L).buildContext());
		assertThat(p.getFailure()).isNotNull();
	}

	@Test
	void aResponderEndsTheSessionWithAReasonOfItsOwn() throws Exception {
		String channel = tck.channel("session", "reason");
		handler(channel, (request, commands, builders) -> streams.streamOf(Stream.of("f0", "f1", "fail")).map(f -> {
			if ("fail".equals(f)) {
				throw new SessionEndedException("E42", builders.get().content(Tck.bytes("diagnostic")).buildMessage());
			}
			return builders.get().content(Tck.bytes(f)).buildMessage();
		}));
		MessagingSession s = open(channel);
		List<Message> received = new CopyOnWriteArrayList<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicInteger receivedAtFailure = new AtomicInteger(-1);
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onError(t -> {
			receivedAtFailure.set(received.size());
			failure.set(t);
			ended.countDown();
		}).forEach(received::add);
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the receive stream fails").isTrue();
		assertThat(received).extracting(Tck::text).containsExactly("f0", "f1", "diagnostic");
		assertThat(receivedAtFailure.get()).as("the last message before the failure").isEqualTo(3);
		assertThat(received.get(2).getContext().getHeaders()).containsEntry(HEADER_SESSION_REASON, "E42");
		assertThat(failure.get()).isInstanceOf(SessionEndedException.class);
		assertThat(((SessionEndedException) failure.get()).getReason()).isEqualTo("E42");
		assertThat(s.closed().getFailure()).isInstanceOf(SessionEndedException.class);
		tck.await("no open session", () -> openSessions(channel) == 0);
	}

	@Test
	void aFailingResponderStillTellsNoDetail() throws Exception {
		String channel = tck.channel("session", "failing");
		handler(channel, (request, commands, builders) -> streams.streamOf(Stream.of("f0", "fail")).map(f -> {
			if ("fail".equals(f)) {
				throw new IllegalStateException("secret internals");
			}
			return builders.get().content(Tck.bytes(f)).buildMessage();
		}));
		MessagingSession s = open(channel);
		List<Message> received = new CopyOnWriteArrayList<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onError(t -> {
			failure.set(t);
			ended.countDown();
		}).forEach(received::add);
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the receive stream fails").isTrue();
		assertThat(failure.get()).isInstanceOf(MessagingException.class).isNotInstanceOf(SessionEndedException.class);
		assertThat(failure.get().getMessage()).doesNotContain("secret");
		assertThat(received).noneMatch(m -> m.getContext().getHeaders().containsKey(HEADER_SESSION_REASON));
	}

	@Test
	void theCreditOfASlowRequesterHoldsBackTheResponder() throws Exception {
		String channel = tck.channel("session", "credit");
		int count = 200;
		int buffer = 8;
		AtomicInteger produced = new AtomicInteger();
		handler(channel, (request, commands, builders) -> streams.streamOf(IntStream.range(0, count).boxed()).map(i -> {
			produced.incrementAndGet();
			return builders.get().content(Tck.bytes("m" + i)).buildMessage();
		}));
		// a waiting buffer: the credit is its size by default
		MessagingSession s = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).extensionEntry(EXTENSION_BUFFER_SIZE, buffer).extensionEntry(EXTENSION_QUEUE_POLICY, "BLOCK")
						.buildContext()).getValue();
		sessions.add(s);
		List<String> received = new CopyOnWriteArrayList<>();
		AtomicInteger ahead = new AtomicInteger();
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onClose(ended::countDown).forEach(m -> {
			received.add(Tck.text(m));
			ahead.accumulateAndGet(produced.get() - received.size(), Math::max);
			slowly();
		});
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the session ends after all messages").isTrue();
		assertThat(received).as("nothing dropped, in order")
				.containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "m" + i).toList());
		// in flight: the credit, and one message the responder holds while it waits for more
		assertThat(ahead.get()).as("the responder never ran ahead of the credit").isLessThanOrEqualTo(buffer + 1);
	}

	@Test
	void aRequesterWithoutCreditGetsEverythingAsBefore() throws Exception {
		String channel = tck.channel("session", "nocredit");
		int count = 100;
		handler(channel, (request, commands, builders) -> streams
				.streamOf(IntStream.range(0, count).mapToObj(i -> builders.get().content(Tck.bytes("m" + i)).buildMessage())));
		MessagingSession s = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).extensionEntry(EXTENSION_SESSION_CREDIT, 0).buildContext()).getValue();
		sessions.add(s);
		List<String> received = new CopyOnWriteArrayList<>();
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onClose(ended::countDown).forEach(m -> received.add(Tck.text(m)));
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the session ends after all messages").isTrue();
		assertThat(received).containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "m" + i).toList());
	}

	@Test
	void theEndDoesNotOvertakeTheMessagesASlowRequesterHasYetToTake() throws Exception {
		String channel = tck.channel("session", "lagging");
		int count = 30;
		handler(channel, (request, commands, builders) -> streams
				.streamOf(IntStream.range(0, count).mapToObj(i -> builders.get().content(Tck.bytes("m" + i)).buildMessage())));
		// no credit and a small waiting buffer: the responder is done long before the requester,
		// and where each subscription has a queue of its own the end is seen before the messages
		MessagingSession s = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).extensionEntry(EXTENSION_SESSION_CREDIT, 0).extensionEntry(EXTENSION_BUFFER_SIZE, 2)
						.extensionEntry(EXTENSION_QUEUE_POLICY, "BLOCK").extensionEntry(EXTENSION_SESSION_LEASE, 1000L)
						.buildContext()).getValue();
		sessions.add(s);
		List<String> received = new CopyOnWriteArrayList<>();
		CountDownLatch ended = new CountDownLatch(1);
		track(s.receive()).onClose(ended::countDown).forEach(m -> {
			received.add(Tck.text(m));
			slowly();
		});
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("the session ends after all messages").isTrue();
		assertThat(received).containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "m" + i).toList());
		assertThat(s.closed().getFailure()).isNull();
	}

	@Test
	void theCloseOfTheResponderCarriesTheNumberOfItsMessages() throws Exception {
		String channel = tck.channel("session", "count");
		handler(channel, (request, commands, builders) -> streams.streamOf(
				Stream.of("f0", "f1", "f2").map(f -> builders.get().content(Tck.bytes(f)).buildMessage())));
		String named = DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("session", "count", "reply");
		List<Message> wire = collect(named);
		tck.settle();
		MessagingSession s = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).replyTo(named).buildContext()).getValue();
		sessions.add(s);
		track(s.receive()).forEach(m -> {
			// the wire is looked at
		});
		assertThat(s.closed().getFailure()).isNull();
		tck.await("the close", () -> wire.stream().anyMatch(m -> "close".equals(m.getContext().getHeaders().get(HEADER_SESSION))));
		assertThat(wire).filteredOn(m -> "close".equals(m.getContext().getHeaders().get(HEADER_SESSION))).singleElement()
				.satisfies(m -> assertThat(String.valueOf(m.getContext().getHeaders().get(HEADER_SESSION_COUNT))).isEqualTo("3"));
	}

	@Test
	void aSessionUsesTheReplyChannelItNames() throws Exception {
		String channel = tck.channel("session", "named");
		// a tree a broker ACL grants: the consumer reads its own subtree, the provider its own
		String named = DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("session", "named", "consumer");
		String provider = tck.channel("session", "named", "provider");
		handler(channel, provider, (request, commands, builders) -> commands
				.map(c -> builders.get().content(Tck.bytes("echo " + Tck.text(c))).buildMessage()));
		List<Message> atNamed = collect(named);
		tck.settle();
		long generatedBefore = subscribedUnderGeneratedPrefix(named);
		// the provider's tree is allowed for this session only
		MessagingSession s = replyTo.openSession(text(channel, "open"), builder().channel(channel).replyTo(named)
				.extensionEntry(EXTENSION_SESSION_CHANNEL_ALLOWED, provider + "/").buildContext()).getValue();
		sessions.add(s);
		List<Message> received = new CopyOnWriteArrayList<>();
		track(s.receive()).forEach(received::add);
		s.send(builder().content(Tck.bytes("c0")).buildMessage()).getValue();
		tck.awaitSize(received, 1);
		assertThat(received).extracting(Tck::text).containsExactly("echo c0");
		// control and stream both arrived on the named channel
		tck.await("accept and answer on the named channel", () -> atNamed.size() >= 2);
		Message accept = atNamed.stream().filter(m -> "accept".equals(m.getContext().getHeaders().get(HEADER_SESSION))).findFirst()
				.orElseThrow();
		assertThat(accept.getContext().getCorrelationId()).isEqualTo(s.getSessionId());
		assertThat(String.valueOf(accept.getContext().getHeaders().get(HEADER_SESSION_CHANNEL))).as("the provider's tree")
				.startsWith(provider + "/");
		assertThat(atNamed).extracting(Tck::text).contains("echo c0");
		assertThat(subscribedUnderGeneratedPrefix(named)).as("nothing subscribed under the generated prefix")
				.isEqualTo(generatedBefore);
	}

	@Test
	void closingTheSessionCancelsAPublisherTheHandlerReturned() throws Exception {
		String channel = tck.channel("session", "flow");
		SubmissionPublisher<String> frames = new SubmissionPublisher<>();
		AtomicBoolean feeding = new AtomicBoolean(true);
		// an application source in Flow terms, fed until nobody listens
		Thread feeder = Thread.ofVirtual().start(() -> {
			int i = 0;
			while (feeding.get()) {
				if (frames.hasSubscribers()) {
					frames.offer("f" + i++, 50, TimeUnit.MILLISECONDS, null);
				} else {
					slowly();
				}
			}
		});
		try {
			handler(channel, (request, commands, builders) -> {
				commands.forEach(c -> {
					// nothing
				});
				return Flows.fromPublisher(frames).map(f -> builders.get().content(Tck.bytes(f)).buildMessage());
			});
			MessagingSession s = open(channel);
			List<Message> received = new CopyOnWriteArrayList<>();
			track(s.receive()).forEach(received::add);
			tck.await("frames arrive", () -> received.size() >= 3);
			assertThat(frames.hasSubscribers()).isTrue();
			s.close();
			tck.await("the publisher was cancelled", () -> !frames.hasSubscribers());
			tck.await("no open session", () -> openSessions(channel) == 0);
		} finally {
			feeding.set(false);
			feeder.join(tck.timeout());
			frames.close();
		}
	}

	@Test
	void anAcceptNamingAChannelNotAllowedEndsTheSession() throws Exception {
		String channel = tck.channel("session", "forged");
		String reply = DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("session", "forged", "reply");
		String foreign = tck.channel("session", "forged", "victim");
		// no handler: whoever reads the request channel answers in its place
		List<Message> requests = collect(channel);
		List<Message> atVictim = collect(foreign);
		tck.settle();
		Promise<MessagingSession> p = replyTo.openSession(text(channel, "open"), builder().channel(channel).replyTo(reply).buildContext());
		tck.awaitSize(requests, 1);
		String id = requests.get(0).getContext().getCorrelationId();
		publisher.publish(builder().content(Tck.bytes("")).buildMessage(), builder().channel(reply).correlationId(id)
				.header(HEADER_SESSION, "accept").header(HEADER_SESSION_CHANNEL, foreign).buildContext()).getValue();
		assertThat(p.getFailure()).as("not opened").isInstanceOf(MessagingException.class).hasMessageContaining("not allowed");
		tck.settle();
		assertThat(atVictim).as("nothing sent to the channel the responder chose").isEmpty();
	}

	@Test
	void aSessionNamingAForeignReplyChannelIsRefused() throws Exception {
		String channel = tck.channel("session", "foreign");
		String foreign = tck.channel("session", "foreign", "victim");
		AtomicInteger handled = new AtomicInteger();
		handler(channel, (request, commands, builders) -> {
			handled.incrementAndGet();
			return commands;
		});
		List<Message> atVictim = collect(foreign);
		tck.settle();
		Promise<MessagingSession> p = replyTo.openSession(text(channel, "open"),
				builder().channel(channel).replyTo(foreign).extensionEntry(EXTENSION_REPLY_TIMEOUT, 1000L).buildContext());
		assertThat(p.getFailure()).as("not accepted").isNotNull();
		tck.await("session refused", () -> refusedRequests(channel) == 1);
		assertThat(handled.get()).as("the handler never saw it").isZero();
		assertThat(atVictim).as("nothing answered to a channel the requester may not name").isEmpty();
		assertThat(openSessions(channel)).isZero();
	}

	/** A slow consumer: 5 ms per message. */
	private static void slowly() {
		try {
			Thread.sleep(5);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** The application subscriptions under the generated reply prefix, but for the named channel. */
	private long subscribedUnderGeneratedPrefix(String named) {
		return Arrays.stream(tck.service(MessageServiceRuntime.class).getRuntimeDTO().subscriptions)
				.map(d -> d.channel.name)
				.filter(n -> n.startsWith(DEFAULT_REPLY_CHANNEL_PREFIX) && !n.equals(named))
				.count();
	}

	private long refusedRequests(String channel) {
		for (ReplyToSubscriptionDTO dto : tck.service(MessageServiceRuntime.class).getRuntimeDTO().replyToSubscriptions) {
			if (dto.session && channel.equals(dto.requestChannel.name)) {
				return dto.refusedRequests;
			}
		}
		return -1;
	}

	private int openSessions(String channel) {
		for (ReplyToSubscriptionDTO dto : tck.service(MessageServiceRuntime.class).getRuntimeDTO().replyToSubscriptions) {
			if (dto.session && channel.equals(dto.requestChannel.name)) {
				return dto.openSessions;
			}
		}
		return -1;
	}

	@Test
	void aSessionWhoseReplyChannelIsItsChannelFails() throws Exception {
		String channel = DEFAULT_REPLY_CHANNEL_PREFIX + tck.channel("session", "self");
		Throwable failure = replyTo.openSession(builder().content(Tck.bytes("open")).buildMessage(),
				builder().channel(channel).replyTo(channel).buildContext()).getFailure();
		assertThat(failure).isInstanceOf(MessagingException.class);
	}

}
