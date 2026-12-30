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

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;

import java.nio.ByteBuffer;
import java.util.stream.IntStream;
import java.util.concurrent.CountDownLatch;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.util.promise.Deferred;
import org.osgi.util.pushstream.PushStreamProvider;

/**
 * Responses while a stream fills the send window (#53): the protocol refuses a message beyond it,
 * and the requester would learn of the lost response by its timeout only.
 */
class ReplyToWhiteboardTest {

	private final List<SubscriptionHandle> subscriptions = new CopyOnWriteArrayList<>();
	private final List<SimpleMessageContext> published = new CopyOnWriteArrayList<>();
	private final List<Deferred<Void>> unconfirmed = new CopyOnWriteArrayList<>();
	private final AtomicInteger handled = new AtomicInteger();
	private ByHandInstance instance;
	private ReplyToWhiteboard whiteboard;

	@AfterEach
	void stop() {
		whiteboard.close();
		instance.stop();
	}

	@Test
	void aResponseWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			return response.buildMessage();
		});
		request("r1");
		awaitHandled(1);
		assertThat(published).as("the window is full: the response waits").hasSize(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getCorrelationId()).isEqualTo("r1");
	}

	@Test
	void theFailureOfAHandlerWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			throw new IllegalStateException("asked to fail");
		});
		request("r1");
		awaitHandled(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getHeaders()).containsKey(HEADER_REPLY_ERROR);
	}

	@Test
	void theEndOfAResponseStreamWaitsForRoomInTheSendWindow() throws Exception {
		start(Map.of(), (ReplyToManySubscriptionHandler) (request, responses) -> {
			handled.incrementAndGet();
			return new PushStreamProvider().streamOf(Stream.empty());
		});
		request("r1");
		awaitHandled(1);
		confirm();
		await(() -> published.size() == 2);
		assertThat(published.get(1).getHeaders()).containsKey(HEADER_REPLY_COMPLETE);
	}

	@Test
	void theWaitingResponsesAreBounded() throws Exception {
		start(Map.of("publishAwaitMessages", 2), (ReplyToSingleSubscriptionHandler) (request, response) -> {
			handled.incrementAndGet();
			return response.buildMessage();
		});
		for (int i = 0; i < 5; i++) {
			request("r" + i);
		}
		awaitHandled(5);
		instance.window = Integer.MAX_VALUE;
		confirm();
		await(() -> published.size() == 3);
		Thread.sleep(100);
		assertThat(published).as("the stream's message and two responses").hasSize(3);
	}

	/** A requester chose the lease and never answered: its sessions kept everybody else out for minutes. */
	@Test
	void aSessionNeverConfirmedGivesWayWhenTheHandlerIsFull() throws Exception {
		startSessions((request, messages, builders) -> messages);
		openSession("silent");
		openSession("confirmed");
		await(() -> controls("accept").size() == 2);
		String channel = String.valueOf(accepted("confirmed").getHeaders().get(HEADER_SESSION_CHANNEL));
		session(channel, "confirmed", Map.of(HEADER_SESSION, "ping"));
		openSession("early");
		await(() -> refused("early"));
		assertThat(accepted("early")).as("the silent one still has time to answer").isNull();
		Thread.sleep(CONFIRM + 100);
		openSession("next");
		await(() -> accepted("next") != null);
		await(() -> controls("close").size() == 1);
		SimpleMessageContext close = controls("close").get(0);
		assertThat(close.getCorrelationId()).isEqualTo("silent");
		assertThat(close.getHeaders()).as("no normal end").containsEntry(HEADER_REPLY_ERROR, SessionResponder.NOT_CONFIRMED);
		// the confirmed one stays, however long it said nothing
		openSession("last");
		await(() -> refused("last"));
		assertThat(whiteboard.toDTOs()[0].openSessions).isEqualTo(2);
		await(() -> whiteboard.toDTOs()[0].refusedRequests == 2);
		assertThat(whiteboard.toDTOs()[0].handledRequests).as("without the refused").isEqualTo(3);
	}

	/** Its requester cannot answer yet. */
	@Test
	void aSessionItsHandlerStillOpensDoesNotGiveWay() throws Exception {
		CountDownLatch opening = new CountDownLatch(1);
		startSessions((request, messages, builders) -> {
			if (request.getContext().getCorrelationId().startsWith("slow")) {
				try {
					opening.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			return messages;
		});
		openSession("slow1");
		openSession("slow2");
		await(() -> whiteboard.toDTOs()[0].openSessions == 2);
		Thread.sleep(CONFIRM + 100);
		openSession("next");
		await(() -> refused("next"));
		opening.countDown();
		await(() -> accepted("slow1") != null && accepted("slow2") != null);
		// the time counts from the accept
		openSession("again");
		await(() -> refused("again"));
		assertThat(controls("close")).isEmpty();
	}

	/** With as many as there are workers nothing else of the instance was handled any more. */
	@Test
	void requestersThatGrantNothingMoreHoldNoWorker() throws Exception {
		AtomicInteger pushed = new AtomicInteger();
		startSessions(2, (request, messages, builders) -> new PushStreamProvider().streamOf(IntStream.range(0, 5).mapToObj(n -> {
			pushed.incrementAndGet();
			return builders.get().buildMessage();
		})));
		for (String id : List.of("one", "two")) {
			openSession(id);
			await(() -> accepted(id) != null);
			// one message, and from then on only pings
			session(String.valueOf(accepted(id).getHeaders().get(HEADER_SESSION_CHANNEL)), id,
					Map.of(HEADER_SESSION, "ready", HEADER_SESSION_GRANTED, 1));
		}
		await(() -> pushed.get() >= 4);
		CountDownLatch free = new CountDownLatch(2);
		for (int i = 0; i < 2; i++) {
			instance.workers().execute(() -> {
				free.countDown();
				try {
					free.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
		}
		assertThat(free.await(2, TimeUnit.SECONDS)).as("both workers are free").isTrue();
	}

	private static final long CONFIRM = 400;

	private void startSessions(ReplyToSessionHandler handler) throws Exception {
		startSessions(4, handler);
	}

	private void startSessions(int workers, ReplyToSessionHandler handler) throws Exception {
		instance = new ByHandInstance(Map.of("maxSessions", 2, "sessionLease", CONFIRM, "workerThreads", workers), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		whiteboard = new ReplyToWhiteboard(instance, context(handler));
		whiteboard.open();
	}

	private void openSession(String id) {
		session("requests", id, Map.of(HEADER_SESSION, "open", HEADER_SESSION_LEASE, 60_000L));
	}

	private List<SimpleMessageContext> controls(String kind) {
		return published.stream().filter(c -> kind.equals(c.getHeaders().get(HEADER_SESSION))).toList();
	}

	private SimpleMessageContext accepted(String id) {
		return controls("accept").stream().filter(c -> id.equals(c.getCorrelationId())).findFirst().orElse(null);
	}

	private boolean refused(String id) {
		return published.stream().anyMatch(c -> id.equals(c.getCorrelationId()) && c.getHeaders().containsKey(HEADER_REPLY_ERROR)
				&& c.getHeaders().get(HEADER_SESSION) == null);
	}

	/** The check of maxSessions and the opening were two steps: requests handled at once opened more. */
	@Test
	void requestsArrivingTogetherOpenNoMoreSessionsThanAllowed() throws Exception {
		instance = new ByHandInstance(Map.of("maxSessions", 4), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		whiteboard = new ReplyToWhiteboard(instance, context((ReplyToSessionHandler) (request, messages, builders) -> messages));
		whiteboard.open();
		SubscriptionHandle requests = subscriptions.get(0);

		List<CompletableFuture<Void>> senders = new ArrayList<>();
		for (int i = 0; i < 64; i++) {
			String id = "s" + i;
			senders.add(CompletableFuture.runAsync(() -> {
				SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
				b.correlationId(id).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x").header(HEADER_SESSION, "open");
				requests.deliver(b.buildSimple(), new byte[0], null);
			}));
		}
		CompletableFuture.allOf(senders.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
		await(() -> published.size() == 64);

		assertThat(published).filteredOn(c -> "accept".equals(c.getHeaders().get(HEADER_SESSION))).as("sessions accepted").hasSize(4);
	}

	/** A requester of before the totals: its increments add up, and it gets no credit it would not keep to. */
	@Test
	void aRequesterThatKnowsNoTotalsIsServedAsBefore() throws Exception {
		String channel = openSession(Map.of(HEADER_SESSION, "open"), 10);
		assertThat(accept().getHeaders()).doesNotContainKey(HEADER_SESSION_GRANTED).doesNotContainKey(HEADER_SESSION_CREDIT);

		session(channel, Map.of(HEADER_SESSION, "ready", HEADER_SESSION_CREDIT, 2));
		awaitResponses(2);
		session(channel, Map.of(HEADER_SESSION, "credit", HEADER_SESSION_CREDIT, 2));
		awaitResponses(4);
		session(channel, Map.of(HEADER_SESSION, "ping"));
		for (int i = 0; i < 2000; i++) {
			session(channel, Map.of());
		}
		Thread.sleep(100);

		assertThat(responses()).as("two and two more").isEqualTo(4);
		assertThat(control("close")).as("more than any window, and the session goes on").isNull();
		assertThat(published).as("no credit for a requester that would not read it")
				.noneMatch(c -> c.getHeaders().containsKey(HEADER_SESSION_GRANTED));
	}

	@Test
	void aRequesterThatKnowsTotalsIsGrantedCreditAndItsTotalsCount() throws Exception {
		String channel = openSession(Map.of(HEADER_SESSION, "open", HEADER_SESSION_GRANTED, 0), 10);
		long window = Extensions.number(accept().getHeaders().get(HEADER_SESSION_GRANTED));
		assertThat(window).as("the buffer of the handler").isPositive();

		session(channel, Map.of(HEADER_SESSION, "ready", HEADER_SESSION_GRANTED, 2, HEADER_SESSION_CREDIT, 2));
		awaitResponses(2);
		// repeated: the total counts, the increment beside it does not
		session(channel, Map.of(HEADER_SESSION, "credit", HEADER_SESSION_GRANTED, 2, HEADER_SESSION_CREDIT, 2));
		session(channel, Map.of(HEADER_SESSION, "ping", HEADER_SESSION_GRANTED, 2));
		Thread.sleep(200);
		assertThat(responses()).isEqualTo(2);
		session(channel, Map.of(HEADER_SESSION, "ping", HEADER_SESSION_GRANTED, 3));
		awaitResponses(3);

		// the handler holds one message, which it took: the window and that one are granted
		for (int i = 0; i < window + 2; i++) {
			session(channel, Map.of());
		}
		await(() -> control("close") != null);
		assertThat(control("close").getHeaders()).as("more than granted").containsKey(HEADER_REPLY_ERROR);
	}

	/** The 0 of the open is a mark, not a limit: a requester whose buffer drops names no credit at all. */
	@Test
	void aRequesterThatNamesNoCreditIsSentToWithoutAny() throws Exception {
		String channel = openSession(Map.of(HEADER_SESSION, "open", HEADER_SESSION_GRANTED, 0), 10);

		session(channel, Map.of(HEADER_SESSION, "ready"));

		awaitResponses(10);
	}

	/** A number that is none in a header of the requester failed the handling with a stack trace quoting it. */
	@Test
	void aHeaderOfTheRequesterThatIsNoNumberIsTakenAsNotNamed() throws Exception {
		String channel = openSession(Map.of(HEADER_SESSION, "open", HEADER_SESSION_LEASE, "soon\nWARNING forged", HEADER_SESSION_GRANTED, "x"), 3);
		assertThat(Extensions.number(accept().getHeaders().get(HEADER_SESSION_LEASE))).as("the lease of the configuration").isPositive();

		session(channel, Map.of(HEADER_SESSION, "ready", HEADER_SESSION_GRANTED, "many", HEADER_SESSION_CREDIT, "1".repeat(64)));

		awaitResponses(3);
		assertThat(control("close").getHeaders()).as("ended by the end of the stream").doesNotContainKey(HEADER_REPLY_ERROR);
	}

	/**
	 * Requests queued on the workers still reached a handler whose service was given back, and a
	 * session opened by one of them was ended by nobody: it lived as long as its requester pinged.
	 */
	@Test
	void aHandlerThatWentIsNotCalledForRequestsStillQueuedAndKeepsNoSession() throws Exception {
		instance = new ByHandInstance(Map.of("workerThreads", "1"), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		CountDownLatch inHandler = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		whiteboard = new ReplyToWhiteboard(instance, context((ReplyToSessionHandler) (request, messages, builders) -> {
			handled.incrementAndGet();
			inHandler.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return messages;
		}));
		whiteboard.open();
		SubscriptionHandle requests = subscriptions.get(0);
		for (int i = 0; i < 4; i++) {
			SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
			b.correlationId("s" + i).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x").header(HEADER_SESSION, "open");
			requests.deliver(b.buildSimple(), new byte[0], null);
		}
		assertThat(inHandler.await(5, TimeUnit.SECONDS)).as("the first request is with the handler, three wait").isTrue();

		whiteboard.close();
		release.countDown();

		Thread.sleep(300);
		assertThat(handled).as("calls of the handler").hasValue(1);
		await(() -> subscriptions.stream().allMatch(SubscriptionHandle::isClosed));
	}

	/**
	 * The requests in flight were limited by their number only: 1024 large ones could wait on the
	 * heap for a slow handler. Beyond the bytes of a buffer the receiving thread handles, and the
	 * flow control of the protocol holds the rest back.
	 */
	@Test
	void largeRequestsForASlowHandlerHoldTheReceivingThreadInsteadOfTheHeap() throws Exception {
		instance = new ByHandInstance(Map.of("workerThreads", "1", "bufferBytes", 1000L), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		CountDownLatch release = new CountDownLatch(1);
		whiteboard = new ReplyToWhiteboard(instance, context((ReplyToSingleSubscriptionHandler) (request, builder) -> {
			handled.incrementAndGet();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return builder.buildMessage();
		}));
		whiteboard.open();
		SubscriptionHandle requests = subscriptions.get(0);
		AtomicInteger delivered = new AtomicInteger();
		CompletableFuture<Void> receiving = CompletableFuture.runAsync(() -> {
			for (int i = 0; i < 5; i++) {
				SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
				b.correlationId("r" + i).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x");
				requests.deliver(b.buildSimple(), new byte[600], null);
				delivered.incrementAndGet();
			}
		});

		await(() -> handled.get() == 2);
		Thread.sleep(200);
		assertThat(delivered).as("one with a worker, the second on the receiving thread, which waits").hasValue(1);

		release.countDown();
		receiving.get(5, TimeUnit.SECONDS);
		await(() -> handled.get() == 5);
	}

	/** Opens the session {@code s1} with a handler that takes nothing and answers with a stream; @return its channel */
	private String openSession(Map<String, Object> open, int responses) throws Exception {
		instance = new ByHandInstance(Map.of(), subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		CountDownLatch never = new CountDownLatch(1);
		whiteboard = new ReplyToWhiteboard(instance, context((ReplyToSessionHandler) (request, messages, builders) -> {
			messages.forEach(m -> {
				try {
					never.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
			return new PushStreamProvider().streamOf(IntStream.range(0, responses).mapToObj(i -> builders.get().content(ByteBuffer.wrap(new byte[] { (byte) i })).buildMessage()));
		}));
		whiteboard.open();
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
		b.correlationId("s1").replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x").headers(open);
		subscriptions.get(0).deliver(b.buildSimple(), new byte[0], null);
		await(() -> accept() != null);
		String channel = accept().getHeaders().get(HEADER_SESSION_CHANNEL).toString();
		await(() -> subscriptions.stream().anyMatch(h -> channel.equals(h.context().getChannel())));
		return channel;
	}

	/** Delivers a message of the requester on the channel of the session. */
	private void session(String channel, Map<String, Object> headers) {
		session(channel, "s1", headers);
	}

	private void session(String channel, String id, Map<String, Object> headers) {
		SubscriptionHandle h = subscriptions.stream().filter(x -> channel.equals(x.context().getChannel())).findFirst().orElseThrow();
		h.deliver(new SimpleMessageContextBuilder().channel(channel).correlationId(id).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x")
				.headers(headers).buildSimple(), new byte[0], null);
	}

	private SimpleMessageContext accept() {
		return control("accept");
	}

	private SimpleMessageContext control(String kind) {
		return published.stream().filter(c -> kind.equals(c.getHeaders().get(HEADER_SESSION))).findFirst().orElse(null);
	}

	/** @return the messages of the handler's stream sent to the requester */
	private long responses() {
		return published.stream().filter(c -> c.getHeaders().get(HEADER_SESSION) == null).count();
	}

	private void awaitResponses(long count) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (responses() != count) {
			if (System.currentTimeMillis() > end) {
				throw new AssertionError("Expected " + count + " responses, published: "
						+ published.stream().map(c -> c.getChannel() + " " + c.getHeaders()).toList());
			}
			Thread.sleep(5);
		}
	}

	/** Starts an instance with the handler and a window of one, taken by the message of a stream. */
	private void start(Map<String, Object> config, Object handler) throws Exception {
		instance = new ByHandInstance(config, subscriptions, published, unconfirmed);
		instance.startStandalone();
		await(() -> instance.getConnectionState() == ConnectionState.CONNECTED);
		whiteboard = new ReplyToWhiteboard(instance, context(handler));
		whiteboard.open();
		assertThat(subscriptions).hasSize(1);
		instance.window = 1;
		CompletableFuture.runAsync(() -> instance.publish(
				new PushStreamProvider().streamOf(Stream.of(instance.newBuilder().channel("stream").buildMessage())), null));
		await(() -> unconfirmed.size() == 1);
	}

	private void request(String id) {
		SimpleMessageContextBuilder b = new SimpleMessageContextBuilder().channel("requests");
		b.correlationId(id).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "x");
		subscriptions.get(0).deliver(b.buildSimple(), new byte[0], null);
	}

	private void confirm() {
		unconfirmed.remove(0).resolve(null);
	}

	private void awaitHandled(int count) throws InterruptedException {
		await(() -> handled.get() == count);
		Thread.sleep(100); // what the handler gave is published after it returned
	}

	/** A bundle context with the handler as its only service. */
	private static BundleContext context(Object handler) {
		Map<String, Object> properties = Map.of(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, "requests", MESSAGING_TARGET_PROPERTY,
				"(" + MESSAGING_NAME_PROPERTY + "=byhand)");
		ClassLoader loader = ReplyToWhiteboardTest.class.getClassLoader();
		Object reference = Proxy.newProxyInstance(loader, new Class<?>[] { ServiceReference.class }, (p, m, args) -> switch (m.getName()) {
			case "getProperty" -> properties.get(args[0]);
			case "getPropertyKeys" -> properties.keySet().toArray(String[]::new);
			case "hashCode" -> System.identityHashCode(p);
			case "equals" -> p == args[0];
			case "toString" -> "handler";
			default -> null;
		});
		return (BundleContext) Proxy.newProxyInstance(loader, new Class<?>[] { BundleContext.class }, (p, m, args) -> switch (m.getName()) {
			case "getServiceReferences" -> new ServiceReference<?>[] { (ServiceReference<?>) reference };
			case "getService" -> handler;
			case "ungetService" -> true;
			default -> null;
		});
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
