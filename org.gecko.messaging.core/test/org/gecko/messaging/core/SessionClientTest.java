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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.util.concurrent.atomic.AtomicInteger;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.replyto.MessagingSession;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.pushstream.PushStreamProvider;

/**
 * The end of a session when the protocol keeps no order between the control and the receive
 * subscription (#49), or loses messages (#51): the test is the broker and delivers to each of
 * them by hand.
 */
class SessionClientTest {

	private static final long LEASE = 600;

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<SimpleMessageContext> published = new CopyOnWriteArrayList<>();
	private final List<String> received = new CopyOnWriteArrayList<>();
	private final AtomicReference<Throwable> failure = new AtomicReference<>();
	private final CountDownLatch streamEnded = new CountDownLatch(1);
	/** Publishes the broker has yet to confirm, with a window. */
	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private ByHandInstance instance;
	private MessagingSession session;

	@BeforeEach
	void open() throws Exception {
		open("BLOCK");
	}

	private void open(String queuePolicy) throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		Promise<MessagingSession> opened = SessionClient.open(instance, instance.newBuilder().channel("s").buildMessage(),
				instance.newBuilder().channel("s").extensionEntry(EXTENSION_SESSION_LEASE, LEASE)
						.extensionEntry(EXTENSION_QUEUE_POLICY, queuePolicy).buildContext());
		await(() -> published.size() == 1);
		String id = published.get(0).getCorrelationId();
		deliver(0, id, "", Map.of(HEADER_SESSION, "accept", HEADER_SESSION_CHANNEL, DEFAULT_REPLY_CHANNEL_PREFIX + "c"));
		session = opened.getValue();
	}

	@AfterEach
	void stop() {
		instance.stop();
	}

	@Test
	void aSessionThatCannotBeRequestedLeavesNoSubscription() throws Exception {
		int before = subscriptions.size();
		Promise<MessagingSession> opened = SessionClient.open(instance, instance.newBuilder().channel("s").buildMessage(),
				instance.newBuilder().channel("s").extensionEntry(EXTENSION_REPLY_TIMEOUT, "30s").buildContext());
		assertThat(opened.getFailure()).isNotNull();
		// the control subscription was made before the request failed
		assertThat(subscriptions).hasSize(before + 1);
		await(() -> subscriptions.get(before).isClosed());
	}

	/** The responder names the lease; it does not decide alone how long a session it left is kept. */
	@Test
	void aLeaseBeyondTheMaximumIsCapped() throws Exception {
		instance.stop();
		subscriptions.clear();
		published.clear();
		instance = new ByHandInstance(Map.of("maxSessionLease", LEASE), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		Promise<MessagingSession> opened = SessionClient.open(instance, instance.newBuilder().channel("s").buildMessage(),
				instance.newBuilder().channel("s").extensionEntry(EXTENSION_SESSION_LEASE, LEASE).buildContext());
		await(() -> published.size() == 1);
		deliver(0, published.get(0).getCorrelationId(), "", Map.of(HEADER_SESSION, "accept", HEADER_SESSION_CHANNEL,
				DEFAULT_REPLY_CHANNEL_PREFIX + "c", HEADER_SESSION_LEASE, 9_000_000_000_000_000_000L));
		session = opened.getValue();
		// nothing more is heard of the responder
		await(() -> session.closed().isDone());
		assertThat(session.closed().getFailure()).isInstanceOf(TimeoutException.class);
	}

	@Test
	void aCloseThatOvertakesTheLastValuesWaitsForThem() throws Exception {
		receive(0);
		value("v0");
		close(0);
		assertThat(session.send(instance.newBuilder().buildMessage()).getFailure()).as("the responder is gone")
				.isInstanceOf(MessagingException.class);
		value("v1");
		value("v2");
		assertThat(session.closed().isDone()).as("the receive stream did not see the end yet").isFalse();
		close(1);
		assertEnded();
		assertThat(received).containsExactly("v0", "v1", "v2");
		assertThat(failure.get()).isNull();
		assertThat(session.closed().getFailure()).isNull();
	}

	@Test
	void aFailureThatOvertakesTheLastValuesWaitsForThem() throws Exception {
		receive(0);
		failed(0);
		value("v0");
		value("v1");
		failed(1);
		assertEnded();
		assertThat(received).containsExactly("v0", "v1");
		assertThat(awaitFailure()).isInstanceOf(MessagingException.class);
		assertThat(session.closed().getFailure()).isInstanceOf(MessagingException.class);
	}

	@Test
	void theReceiveStreamMaySeeTheEndFirst() throws Exception {
		receive(0);
		value("v0");
		close(1);
		assertEnded();
		close(0);
		assertThat(received).containsExactly("v0");
		assertThat(session.closed().getFailure()).isNull();
	}

	@Test
	void anEndWithoutAnyValueEndsTheSession() throws Exception {
		receive(0);
		close(0);
		close(1);
		assertEnded();
		assertThat(received).isEmpty();
		assertThat(session.closed().getFailure()).isNull();
	}

	@Test
	void aCloseBeforeTheReceiveStreamIsConnectedEndsTheSessionAtOnce() throws Exception {
		close(0);
		assertThat(session.closed().isDone()).isTrue();
		receive(0);
		assertEnded();
		assertThat(failure.get()).isNull();
	}

	@Test
	void aFailureBeforeTheReceiveStreamIsConnectedReachesIt() throws Exception {
		failed(0);
		assertThat(session.closed().isDone()).isTrue();
		receive(0);
		assertEnded();
		// a stream tells its close before its error
		long end = System.currentTimeMillis() + 5000;
		while (failure.get() == null && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		assertThat(failure.get()).as("not taken for a normal end").isInstanceOf(MessagingException.class);
	}

	@Test
	void anEndTheReceiveStreamNeverSeesEndsTheSessionAfterTheLease() throws Exception {
		receive(0);
		value("v0");
		close(0);
		assertEnded();
		assertThat(received).containsExactly("v0");
		assertThat(session.closed().getFailure()).isNull();
	}

	@Test
	void aSlowApplicationIsNotCutOffByTheLease() throws Exception {
		receive(2 * LEASE);
		value("v0");
		value("v1");
		close(0);
		// longer than the lease since the last message, but the application is still at them
		Thread.sleep(LEASE * 5 / 2);
		value("v2");
		close(1);
		assertEnded();
		assertThat(received).containsExactly("v0", "v1", "v2");
	}

	/** The responder gave the place away: an empty stream would look complete. */
	@Test
	void aSessionThatGaveWayFailsBeforeAndAfterReceiveIsConnected() throws Exception {
		Map<String, Object> close = Map.of(HEADER_SESSION, "close", HEADER_REPLY_ERROR, SessionResponder.NOT_CONFIRMED,
				HEADER_SESSION_COUNT, 0);
		String id = published.get(0).getCorrelationId();
		deliver(0, id, "", close);
		assertThat(session.closed().getFailure()).isInstanceOf(MessagingException.class)
				.hasMessageContaining(SessionResponder.NOT_CONFIRMED);
		instance.stop();
		subscriptions.clear();
		published.clear();
		open("BLOCK");
		receive(0);
		id = published.get(0).getCorrelationId();
		deliver(0, id, "", close);
		assertEnded();
		assertThat(awaitFailure()).isInstanceOf(MessagingException.class);
		assertThat(session.closed().getFailure()).hasMessageContaining(SessionResponder.NOT_CONFIRMED);
	}

	@Test
	void aLostValueFailsTheSession() throws Exception {
		receive(0);
		value("v0");
		value("v2");
		close(0, 3);
		close(1, 3);
		assertThat(session.closed().isDone()).as("the missing value may still come").isFalse();
		assertEnded();
		assertThat(received).containsExactly("v0", "v2");
		assertThat(awaitFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("2 of 3 messages");
		assertThat(session.closed().getFailure()).isSameAs(failure.get());
	}

	@Test
	void aLostValueAndALostCloseFailTheSession() throws Exception {
		receive(0);
		value("v0");
		close(0, 2);
		assertEnded();
		assertThat(awaitFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("1 of 2 messages");
	}

	@Test
	void theCountMayBeAString() throws Exception {
		receive(0);
		value("v0");
		deliver(0, session.getSessionId(), "", Map.of(HEADER_SESSION, "close", HEADER_SESSION_COUNT, "1"));
		assertThat(session.closed().isDone()).isTrue();
		assertEnded();
		assertThat(failure.get()).isNull();
	}

	@Test
	void aLateValueCompletesTheSession() throws Exception {
		receive(0);
		value("v0");
		close(1, 2);
		assertThat(session.closed().isDone()).isFalse();
		value("v1");
		assertThat(session.closed().isDone()).as("complete: no wait for the lease").isTrue();
		assertEnded();
		assertThat(received).containsExactly("v0", "v1");
		assertThat(failure.get()).isNull();
	}

	@Test
	void withAllValuesTheCloseOnTheControlSubscriptionIsEnough() throws Exception {
		receive(0);
		value("v0");
		value("v1");
		close(0, 2);
		assertThat(session.closed().isDone()).as("complete: no wait for the lease").isTrue();
		assertEnded();
		assertThat(received).containsExactly("v0", "v1");
		assertThat(failure.get()).isNull();
	}

	@Test
	void aFailureOfTheResponderStaysTheFailureWithValuesMissing() throws Exception {
		receive(0);
		value("v0");
		deliver(1, session.getSessionId(), "",
				Map.of(HEADER_SESSION, "close", HEADER_REPLY_ERROR, "failed", HEADER_SESSION_COUNT, 5));
		assertEnded();
		assertThat(awaitFailure()).isInstanceOf(MessagingException.class).hasMessageContaining("The responder failed");
	}

	@Test
	void aStreamThatDropsMessagesAcceptsMissingOnes() throws Exception {
		stop();
		subscriptions.clear();
		published.clear();
		open("DISCARD_OLDEST");
		receive(0);
		value("v0");
		close(1, 5);
		assertThat(session.closed().isDone()).as("nothing to wait for").isTrue();
		assertEnded();
		assertThat(received).containsExactly("v0");
		assertThat(failure.get()).isNull();
	}

	@Test
	void aCloseGoesOutBeforeTheNextMessageOfAStreamThatFillsTheSendWindow() throws Exception {
		instance.window = 2;
		int before = published.size();
		// the thread that connects the stream waits for room
		CompletableFuture<Promise<Long>> sent = CompletableFuture.supplyAsync(() -> instance.publish(new PushStreamProvider().streamOf(
				Stream.of("a", "b", "c", "d").map(c -> instance.newBuilder().channel(c).buildMessage())), null));
		await(() -> unconfirmed.size() == 2);
		session.close();
		assertThat(published).as("the window is full: the close waits, it is not refused").hasSize(before + 2);
		unconfirmed.remove(0).resolve(null);
		await(() -> published.size() == before + 3);
		assertThat(published.get(before + 2).getHeaders()).containsEntry(HEADER_SESSION, "close");
		instance.window = Integer.MAX_VALUE;
		while (!sent.isDone() || !sent.get().isDone()) {
			if (!unconfirmed.isEmpty()) {
				unconfirmed.remove(0).resolve(null);
			}
			Thread.sleep(1);
		}
		assertThat(sent.get().getValue()).isEqualTo(4);
		assertThat(published.subList(before, published.size())).extracting(SimpleMessageContext::getChannel)
				.containsExactly("a", "b", DEFAULT_REPLY_CHANNEL_PREFIX + "c", "c", "d");
	}

	/** Sent without credit, a session filled the buffer of the handler and held the thread of the protocol. */
	@Test
	void aMessageBeyondTheCreditOfTheResponderIsNotSent() throws Exception {
		credit(2);
		assertThat(session.send(message("1")).getFailure()).isNull();
		assertThat(session.send(message("2")).getFailure()).isNull();

		assertThat(session.send(message("3")).getFailure()).as("two granted, two sent").hasMessageContaining("no credit");

		credit(2); // repeated: a total, not two more
		assertThat(session.send(message("3")).getFailure()).hasMessageContaining("no credit");
		credit(3);
		assertThat(session.send(message("3")).getFailure()).isNull();
		assertThat(sentToResponder()).isEqualTo(3);
	}

	@Test
	void aStreamSentWaitsForTheCreditOfTheResponder() throws Exception {
		credit(1);
		CompletableFuture<Promise<Long>> sent = CompletableFuture.supplyAsync(
				() -> session.send(new PushStreamProvider().streamOf(Stream.of("1", "2", "3").map(this::message))));
		await(() -> sentToResponder() == 1);
		Thread.sleep(200);
		assertThat(sentToResponder()).as("one granted").isEqualTo(1);

		deliver(0, session.getSessionId(), "", Map.of(HEADER_SESSION, "ping", HEADER_SESSION_GRANTED, 3));

		assertThat(sent.get(5, TimeUnit.SECONDS).getValue()).as("a ping repeats the grant").isEqualTo(3);
		assertThat(sentToResponder()).isEqualTo(3);
	}

	@Test
	void aStreamWaitingForCreditFailsWhenTheSessionEnds() throws Exception {
		credit(1);
		CompletableFuture<Promise<Long>> sent = CompletableFuture.supplyAsync(
				() -> session.send(new PushStreamProvider().streamOf(Stream.of("1", "2").map(this::message))));
		await(() -> sentToResponder() == 1);

		session.close();

		assertThat(sent.get(5, TimeUnit.SECONDS).getFailure()).isNotNull();
	}

	/** A grant was an increment in a message sent once: lost, the responder waited for ever. */
	@Test
	void theCreditGrantedToTheResponderIsATotalRepeatedWithEveryControlMessage() throws Exception {
		receive(0);
		await(() -> control("ready") != null);
		long window = number(control("ready").getHeaders().get(HEADER_SESSION_GRANTED));
		assertThat(window).as("the receive buffer").isPositive();

		for (int i = 0; i < window / 2; i++) {
			value("v" + i);
		}

		await(() -> control("credit") != null);
		assertThat(number(control("credit").getHeaders().get(HEADER_SESSION_GRANTED))).as("taken and the window")
				.isEqualTo(window + window / 2);
		// the responder never got it: the ping of a silent session says it again
		// a ping put together before that credit message may follow it with an older total: the
		// responder takes the largest it has seen, and the next ping says the newest
		await(() -> control("ping") != null
				&& number(control("ping").getHeaders().get(HEADER_SESSION_GRANTED)) >= window + window / 2);
	}

	/**
	 * A responder that knows no totals adds up {@code replysessioncredit}: it must stay the
	 * increment it always was, or such a responder stops after the first window.
	 */
	@Test
	void aResponderThatKnowsNoTotalsGetsIncrementsUnderTheOldName() throws Exception {
		receive(0);
		await(() -> control("ready") != null);
		long window = number(control("ready").getHeaders().get(HEADER_SESSION_GRANTED));
		assertThat(number(control("ready").getHeaders().get(HEADER_SESSION_CREDIT))).as("the first increment").isEqualTo(window);

		for (int i = 0; i < window; i++) {
			value("v" + i);
		}
		await(() -> received.size() == window);

		// the last credit message goes out after the application took the last value
		await(() -> increments() == 2 * window);
		assertThat(increments()).as("the increments add up to the total").isEqualTo(2 * window);
		await(() -> control("ping") != null);
		assertThat(control("ping").getHeaders()).as("a ping is not counted by such a responder").doesNotContainKey(HEADER_SESSION_CREDIT);
	}

	/**
	 * A ping told the total and with it put off the next credit message. A responder that knows
	 * no totals learnt nothing from the ping: with a reader slower than half a window per ping it
	 * never got credit again and stood still after the first window.
	 */
	@Test
	void aPingDoesNotPutOffTheCreditOfAResponderThatKnowsNoTotals() throws Exception {
		receive(0);
		await(() -> control("ready") != null);
		long window = number(control("ready").getHeaders().get(HEADER_SESSION_CREDIT));
		for (int i = 0; i < window / 2 - 1; i++) {
			value("v" + i);
		}
		await(() -> received.size() == window / 2 - 1);
		await(() -> control("ping") != null);
		assertThat(control("credit")).as("not yet half the window").isNull();

		value("last of the half");

		await(() -> control("credit") != null);
		assertThat(number(control("credit").getHeaders().get(HEADER_SESSION_CREDIT))).isEqualTo(window / 2);
	}

	/**
	 * A message of a session was acknowledged when the application took it. Unread ones filled the
	 * window of the broker (20 with mosquitto), and nothing else arrived on the connection. The
	 * credit bounds them to the buffer already.
	 */
	@Test
	void theMessagesOfASessionWithCreditAreAcknowledgedWhenTheyReachTheBuffer() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		session.receive().forEach(m -> {
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		await(() -> control("ready") != null);
		AtomicInteger acknowledged = new AtomicInteger();
		SubscriptionHandle h = subscriptions.get(1);
		for (int i = 0; i < 30; i++) {
			SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel(h.channel());
			h.deliver(b.correlationId(session.getSessionId()).buildSimple(), new byte[0], new Acknowledger() {
				@Override
				public void acknowledge() {
					acknowledged.incrementAndGet();
				}

				@Override
				public void reject(boolean requeue) {
					// not expected
				}
			});
		}

		assertThat(acknowledged).as("30 delivered, the application holds the first").hasValue(30);
		release.countDown();
	}

	@Test
	void theOpenTellsTheResponderThatThisEndKnowsTotals() {
		assertThat(number(published.get(0).getHeaders().get(HEADER_SESSION_GRANTED))).isZero();
	}

	/** The accept of the set-up names no credit, as that of a responder that knows none. */
	@Test
	void aResponderThatGrantsNothingIsSentToWithoutCredit() throws Exception {
		for (int i = 0; i < 500; i++) {
			assertThat(session.send(message("m" + i)).getFailure()).isNull();
		}
		// an increment is nothing a responder grants with
		deliver(0, session.getSessionId(), "", Map.of(HEADER_SESSION, "credit", HEADER_SESSION_CREDIT, 1));
		assertThat(session.send(message("more")).getFailure()).isNull();
	}

	@Test
	void aRequesterWhoseBufferDropsNamesNoCredit() throws Exception {
		stop();
		subscriptions.clear();
		published.clear();
		open("DISCARD_OLDEST");
		assertThat(number(published.get(0).getHeaders().get(HEADER_SESSION_GRANTED))).as("the mark in open, no limit").isZero();
		receive(0);
		await(() -> control("ready") != null);
		assertThat(control("ready").getHeaders()).doesNotContainKey(HEADER_SESSION_GRANTED).doesNotContainKey(HEADER_SESSION_CREDIT);
	}

	/** The promises of a session never settled when its instance stopped. */
	@Test
	void aSessionEndsWithAFailureWhenItsInstanceStops() throws Exception {
		receive(0);
		Promise<MessagingSession> notAccepted = SessionClient.open(instance, instance.newBuilder().channel("s").buildMessage(),
				instance.newBuilder().channel("s").buildContext());

		instance.stop();

		assertThat(session.closed().getFailure()).as("the session").hasMessageContaining("stopped");
		assertThat(notAccepted.getFailure()).as("a session not yet accepted").isNotNull();
		session.close(); // must not throw: the scheduler is gone
	}

	/** An endless stream went on publishing to a responder that had left, and its promise resolved. */
	@Test
	void aStreamSentEndsWithTheSession() throws Exception {
		AtomicBoolean sourceClosed = new AtomicBoolean();
		PushStream<Message> endless = new PushStreamProvider().streamOf(Stream.generate(() -> {
			pause(1);
			return message("more");
		})).onClose(() -> sourceClosed.set(true));
		CompletableFuture<Promise<Long>> sent = CompletableFuture.supplyAsync(() -> session.send(endless));
		await(() -> sentToResponder() > 3);

		close(0);

		assertThat(sent.get(5, TimeUnit.SECONDS).getFailure()).as("the promise of the send").isNotNull();
		await(sourceClosed::get);
		long after = sentToResponder();
		Thread.sleep(100);
		assertThat(sentToResponder()).as("nothing more goes to the responder").isEqualTo(after);
	}

	private void credit(long total) {
		deliver(0, session.getSessionId(), "", Map.of(HEADER_SESSION, "credit", HEADER_SESSION_GRANTED, total));
	}

	private Message message(String text) {
		return instance.newBuilder().content(ByteBuffer.wrap(text.getBytes(UTF_8))).buildMessage();
	}

	/** @return the messages of the application sent to the responder */
	private long sentToResponder() {
		return published.stream().skip(1).filter(c -> c.getHeaders().get(HEADER_SESSION) == null).count();
	}

	/** @return the last control message of that kind sent to the responder, {@code null} for none */
	private SimpleMessageContext control(String kind) {
		SimpleMessageContext found = null;
		for (SimpleMessageContext c : published) {
			if (kind.equals(c.getHeaders().get(HEADER_SESSION))) {
				found = c;
			}
		}
		return found;
	}

	private static long number(Object value) {
		return Long.parseLong(String.valueOf(value));
	}

	private void receive(long millisPerMessage) throws Exception {
		session.receive().onError(failure::set).onClose(streamEnded::countDown).forEach(m -> {
			received.add(new String(SimpleMessage.bytes(m), UTF_8));
			pause(millisPerMessage);
		});
	}

	private static void pause(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * The failure of the receive stream. A stream runs its close callback before its error callback:
	 * right after the end the failure may not be set yet.
	 */
	private Throwable awaitFailure() throws InterruptedException {
		long end = System.currentTimeMillis() + 2000;
		while (failure.get() == null && System.currentTimeMillis() < end) {
			Thread.sleep(2);
		}
		return failure.get();
	}

	private void assertEnded() throws InterruptedException {
		assertThat(streamEnded.await(10, TimeUnit.SECONDS)).as("the receive stream ends").isTrue();
	}

	/** @return what the increments sent to the responder add up to */
	private long increments() {
		return published.stream().filter(c -> c.getHeaders().get(HEADER_SESSION_CREDIT) != null)
				.mapToLong(c -> number(c.getHeaders().get(HEADER_SESSION_CREDIT))).sum();
	}

	private void value(String text) {
		deliver(1, session.getSessionId(), text, Map.of());
	}

	private void close(int subscription) {
		deliver(subscription, session.getSessionId(), "", Map.of(HEADER_SESSION, "close"));
	}

	private void close(int subscription, int count) {
		deliver(subscription, session.getSessionId(), "", Map.of(HEADER_SESSION, "close", HEADER_SESSION_COUNT, count));
	}

	private void failed(int subscription) {
		deliver(subscription, session.getSessionId(), "", Map.of(HEADER_SESSION, "close", HEADER_REPLY_ERROR, "failed"));
	}

	/** Delivers to the control subscription (0) or the one of the receive stream (1). */
	private void deliver(int subscription, String id, String text, Map<String, Object> headers) {
		SubscriptionHandle h = subscriptions.get(subscription);
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel(h.channel());
		b.correlationId(id);
		headers.forEach(b::header);
		h.deliver(b.buildSimple(), text.getBytes(UTF_8), null);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Condition not met in time");
			}
			Thread.sleep(5);
		}
	}

}
