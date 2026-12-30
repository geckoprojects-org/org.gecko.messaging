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
import static org.gecko.messaging.api.MessagingConstants.*;
import static org.gecko.messaging.api.replyto.ReplyToSubscriptionConstants.REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessagePublisher;
import org.gecko.messaging.api.MessageSubscription;
import org.gecko.messaging.api.replyto.MessagingSession;
import org.gecko.messaging.api.replyto.ReplyToManySubscriptionHandler;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.replyto.ReplyToSessionHandler;
import org.gecko.messaging.api.replyto.ReplyToSingleSubscriptionHandler;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.gecko.messaging.tck.spi.BrokerControl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.Timeout;
import org.osgi.framework.Bundle;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.framework.wiring.FrameworkWiring;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.SimplePushEventSource;

/**
 * Things come and go under load, in random order: afterwards nothing is left of them, every
 * promise is resolved and every stream closed, and who had nothing to do with it noticed nothing.
 * The environment variable {@code TCK_DYNAMICS_ROUNDS} sets the number of rounds (default 6),
 * {@code TCK_DYNAMICS_SEED} repeats an order.
 */
@Timeout(1800)
public class DynamicsTest extends AbstractMessagingTest {

	/** Rounds before the first count: what is made once and kept is there by then. */
	private static final int WARM_UP = 2;
	private static final int BLOCKS = 4;
	private static final int CACHED = 20;
	private static final long SHORT = 1000L;

	private final int rounds = Math.max(4, number("TCK_DYNAMICS_ROUNDS", 6).intValue());
	private final long seed = number("TCK_DYNAMICS_SEED", System.nanoTime());
	private final PushStreamProvider streams = new PushStreamProvider();
	private final Map<String, Promise<?>> promises = new ConcurrentHashMap<>();
	private final AtomicInteger names = new AtomicInteger();

	private static Long number(String variable, long defaultValue) {
		String value = System.getenv(variable);
		return value == null || value.isBlank() ? defaultValue : Long.valueOf(value);
	}

	private interface Step {
		void run() throws Exception;
	}

	/** Configurations, handlers, sessions and subscriptions of one instance and its siblings. */
	@Test
	void whatComesAndGoesLeavesNothingAndDisturbsNobody(TestReporter reporter) throws Exception {
		List<Step> steps = new ArrayList<>(List.of(this::anInstance, this::subscriptions, this::aStreamPublish));
		if (tck.has(FEATURE_REPLY_TO_SUBSCRIPTION)) {
			steps.add(this::aHandler);
			if (tck.has(FEATURE_REPLY_TO_MANY)) {
				steps.add(this::aHandlerOfStreams);
			}
			if (tck.has(FEATURE_REPLY_TO_SESSION)) {
				steps.addAll(List.of(this::sessions, this::anAbandonedSession));
			}
		}
		Random random = new Random(seed);
		int before = subscriptionsLeft();
		try (Bystander bystander = new Bystander()) {
			ExecutorService threads = Executors.newFixedThreadPool(3);
			try {
				compare(reporter, bystander, () -> {
					Collections.shuffle(steps, random);
					List<Future<?>> running = new ArrayList<>();
					for (Step step : steps) {
						running.add(threads.submit(() -> {
							step.run();
							return null;
						}));
					}
					for (Future<?> f : running) {
						f.get(60, TimeUnit.SECONDS);
					}
				});
			} finally {
				threads.shutdownNow();
			}
			bystander.verify();
		}
		tck.await("the subscriptions of the runtime are gone", () -> subscriptionsLeft() <= before);
		assertThat(tck.service(MessageServiceRuntime.class).getRuntimeDTO().replyToSubscriptions).as("handlers left").isEmpty();
	}

	/** The connection goes while everything is in use; the instance comes back and keeps nothing of the old one. */
	@Test
	void aConnectionLostAgainAndAgainLeavesNothing(TestReporter reporter) throws Exception {
		ServiceReference<BrokerControl> ref = bundleContext.getServiceReference(BrokerControl.class);
		assumeTrue(ref != null, "no BrokerControl in this TCK run");
		BrokerControl control = bundleContext.getService(ref);
		MessageServiceRuntime runtime = tck.service(MessageServiceRuntime.class);
		Random random = new Random(seed);
		String keptChannel = name("kept");
		AtomicInteger kept = new AtomicInteger();
		track(subscription.subscribe(keptChannel)).forEach(m -> kept.incrementAndGet());
		compare(reporter, null, () -> {
			List<Closed> open = new ArrayList<>();
			ServiceRegistration<?> handler = null;
			String channel = name("lost");
			if (tck.has(FEATURE_REPLY_TO_SESSION)) {
				handler = endlessSessions(channel);
				MessagingSession s = tck.service(ReplyToPublisher.class).openSession(text(channel, "open"), lease(channel)).getValue();
				promises.put(name("session"), s.closed());
				open.add(new Closed(s.receive()));
			}
			for (int i = 0; i < 20; i++) {
				promise(publisher.publish(text(name("inflight"), "x")));
			}
			Thread.sleep(random.nextInt(30));
			long reconnects = runtime.getRuntimeDTO().reconnects;
			control.dropConnections();
			for (int i = 0; i < 20; i++) {
				promise(publisher.publish(text(name("inflight"), "x")));
			}
			tck.await("reconnected", 30_000, () -> runtime.getRuntimeDTO().reconnects > reconnects
					&& runtime.getConnectionState() == ConnectionState.CONNECTED);
			if (handler != null) {
				handler.unregister();
			}
			for (Closed c : open) {
				c.await("a session of the lost connection");
			}
			int size = kept.get();
			tck.await("the subscription is back", () -> {
				publisher.publish(text(keptChannel, "back"));
				sleep(20);
				return kept.get() > size;
			});
		});
	}

	/** The bundles of the binding and the core are stopped, loaded anew and started. */
	@Test
	void aBundleThatIsReplacedLeavesNothing(TestReporter reporter) throws Exception {
		Bundle binding = tck.reference(MessageServiceRuntime.class).getBundle();
		Bundle core = Arrays.stream(bundleContext.getBundles()).filter(b -> "org.gecko.messaging.core".equals(b.getSymbolicName()))
				.findFirst().orElse(null);
		publisher = null;
		subscription = null;
		List<WeakReference<ClassLoader>> loaders = new ArrayList<>();
		compare(reporter, null, () -> {
			replace(binding, loaders);
			if (core != null && core != binding) {
				replace(core, loaders);
			}
		});
		tck.await("the class loaders of the old bundles are collected", 20_000, () -> {
			System.gc();
			return loaders.stream().allMatch(l -> l.get() == null);
		});
	}

	private void replace(Bundle bundle, List<WeakReference<ClassLoader>> loaders) throws Exception {
		Closed old = new Closed(tck.service(MessageSubscription.class).subscribe(name("replaced")));
		MessagePublisher p = tck.service(MessagePublisher.class);
		for (int i = 0; i < 20; i++) {
			promise(p.publish(text(name("replaced"), "x")));
		}
		WeakReference<ClassLoader> loader = new WeakReference<>(bundle.adapt(BundleWiring.class).getClassLoader());
		bundle.stop();
		FrameworkWiring wiring = bundleContext.getBundle(Constants.SYSTEM_BUNDLE_LOCATION).adapt(FrameworkWiring.class);
		Collection<Bundle> affected = wiring.getDependencyClosure(List.of(bundle));
		if (!affected.contains(bundleContext.getBundle())) {
			CountDownLatch refreshed = new CountDownLatch(1);
			wiring.refreshBundles(List.of(bundle), e -> refreshed.countDown());
			assertThat(refreshed.await(20, TimeUnit.SECONDS)).as("refreshed").isTrue();
			loaders.add(loader);
			old.await("a subscription of a replaced bundle");
		} else {
			// a library is in use until its users are refreshed, and one of them is this test
			old.stream.close();
		}
		bundle.start();
		tck.awaitConnected();
		String channel = name("again");
		List<Message> received = Collections.synchronizedList(new ArrayList<>());
		PushStream<Message> s = tck.service(MessageSubscription.class).subscribe(channel);
		s.forEach(received::add);
		MessagePublisher again = tck.service(MessagePublisher.class);
		tck.await("the new bundle delivers", () -> {
			again.publish(text(channel, "x"));
			sleep(20);
			return !received.isEmpty();
		});
		s.close();
	}

	/** Counts after the warm-up and after the rounds, both at rest, and reports what grew with the rounds. */
	private void compare(TestReporter reporter, Bystander bystander, Step round) throws Exception {
		for (int i = 0; i < WARM_UP; i++) {
			round.run();
		}
		Remains before = atRest(bystander);
		Map<String, String> grown = Map.of();
		// a cache fills up and stops, a leak goes on: only what grew in every block counts
		for (int block = 1; block <= BLOCKS; block++) {
			long start = System.nanoTime();
			for (int i = 0; i < rounds; i++) {
				round.run();
			}
			String took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms";
			Remains after = atRest(bystander);
			Map<String, String> now = after.grownSince(before, rounds / 2);
			if (block > 1) {
				now.keySet().retainAll(grown.keySet());
			}
			grown = now;
			before = after;
			reporter.publishEntry("dynamics", rounds + " rounds in " + took + ", seed " + seed + ", grown " + grown);
			if (grown.isEmpty()) {
				return;
			}
		}
		assertThat(grown).as("grew in %d blocks of %d rounds, seed %d", BLOCKS, rounds, seed).isEmpty();
	}

	private Remains atRest(Bystander bystander) throws Exception {
		tck.await("every promise is resolved: " + unresolved(), () -> unresolved().isEmpty());
		promises.clear();
		if (bystander != null) {
			bystander.pause();
		}
		// what an instance keeps per channel up to a bound, as the sessions of the WebSocket binding, is full
		MessagePublisher p = tck.service(MessagePublisher.class);
		for (int i = 0; i < CACHED; i++) {
			p.publish(text(name("cached"), "x")).getValue();
		}
		// the shortest lease and the reply timeouts of the rounds run out
		Thread.sleep(SHORT + 500);
		Remains r = Remains.now(bundleContext);
		if (bystander != null) {
			bystander.resume();
		}
		return r;
	}

	private List<String> unresolved() {
		return promises.entrySet().stream().filter(e -> !e.getValue().isDone()).map(Map.Entry::getKey).sorted().toList();
	}

	// what comes and goes

	private void anInstance() throws Exception {
		try (Sibling sibling = new Sibling(tck, "dynamic", Map.of())) {
			sibling.awaitConnected();
			Closed first = new Closed(sibling.service(MessageSubscription.class).subscribe(name("sibling")));
			sibling.update(Map.of("bufferSize", 32L));
			first.await("a subscription of the instance before its update");
			sibling.awaitConnected();
			String channel = name("sibling");
			Closed second = new Closed(sibling.service(MessageSubscription.class).subscribe(channel));
			MessagePublisher p = sibling.service(MessagePublisher.class);
			for (int i = 0; i < 20; i++) {
				promise(p.publish(text(channel, "x")));
			}
			sibling.close();
			second.await("a subscription of a deleted instance");
		}
	}

	private void subscriptions() throws Exception {
		List<Closed> open = new ArrayList<>();
		String channel = name("subscriptions");
		for (int i = 0; i < 5; i++) {
			open.add(new Closed(subscription.subscribe(channel)));
		}
		for (int i = 0; i < 10; i++) {
			promise(publisher.publish(text(channel, "x")));
		}
		for (Closed c : open) {
			c.stream.close();
			c.await("a closed subscription");
		}
	}

	private void aStreamPublish() throws Exception {
		SimplePushEventSource<Message> source = streams.createSimpleEventSource(Message.class);
		Promise<Void> connected = source.connectPromise();
		promise(publisher.publish(streams.createStream(source), builder().channel(name("stream")).buildContext()));
		connected.getValue();
		for (int i = 0; i < 10; i++) {
			source.publish(builder().content(Tck.bytes("x")).buildMessage());
		}
		source.close();
	}

	/** The handler goes while it still works on a request. */
	private void aHandler() throws Exception {
		String channel = name("handler");
		ServiceRegistration<?> handler = bundleContext.registerService(ReplyToSingleSubscriptionHandler.class, (request, builder) -> {
			if ("slow".equals(Tck.text(request))) {
				sleep(50);
			}
			return builder.content(Tck.bytes("re")).buildMessage();
		}, properties(channel));
		awaitBound(channel);
		ReplyToPublisher requests = tck.service(ReplyToPublisher.class);
		for (int i = 0; i < 5; i++) {
			assertThat(Tck.text(requests.publishWithReply(text(channel, "fast"), brief(channel)).getValue())).isEqualTo("re");
		}
		promise(requests.publishWithReply(text(channel, "slow"), brief(channel)));
		handler.unregister();
		promise(requests.publishWithReply(text(channel, "late"), brief(channel)));
	}

	/** The requester leaves in the middle of one stream, the handler in the middle of another. */
	private void aHandlerOfStreams() throws Exception {
		String channel = name("many");
		ServiceRegistration<?> handler = bundleContext.registerService(ReplyToManySubscriptionHandler.class, (request, builders) -> streams
				.streamOf(IntStream.range(0, 2000).mapToObj(i -> builders.get().content(Tck.bytes("r" + i)).buildMessage())),
				properties(channel));
		awaitBound(channel);
		ReplyToPublisher requests = tck.service(ReplyToPublisher.class);
		// without a quality of service a burst can cost its channel messages: not that of the other requests
		MessageContext context = tck.has(FEATURE_QOS) ? brief(channel)
				: builder().withContext(brief(channel)).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + name("many")).buildContext();
		PushStream<Message> cancelled = requests.publishWithReplyMany(text(channel, "x"), context);
		CountDownLatch some = new CountDownLatch(3);
		Closed c = new Closed(cancelled, some::countDown);
		assertThat(some.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("responses").isTrue();
		c.stream.close();
		c.await("a cancelled stream of responses");
		Closed left = new Closed(requests.publishWithReplyMany(text(channel, "x"), context));
		handler.unregister();
		left.await("a stream of responses whose handler left");
	}

	/** One session is closed by its requester, the handler leaves the other. */
	private void sessions() throws Exception {
		String channel = name("sessions");
		ServiceRegistration<?> handler = endlessSessions(channel);
		ReplyToPublisher requests = tck.service(ReplyToPublisher.class);
		List<MessagingSession> open = new ArrayList<>();
		List<Closed> received = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			MessagingSession s = requests.openSession(text(channel, "open"), lease(channel)).getValue();
			promises.put(name("session"), s.closed());
			CountDownLatch some = new CountDownLatch(1);
			open.add(s);
			received.add(new Closed(s.receive(), some::countDown));
			promise(s.send(builder().content(Tck.bytes("x")).buildMessage()));
			assertThat(some.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("an answer in the session").isTrue();
		}
		open.get(0).close();
		received.get(0).await("a session closed by its requester");
		handler.unregister();
		received.get(1).await("a session whose handler left");
	}

	/** A requester that opens and is never heard of again. */
	private void anAbandonedSession() throws Exception {
		String channel = name("abandoned");
		CountDownLatch ended = new CountDownLatch(1);
		ServiceRegistration<?> handler = bundleContext.registerService(ReplyToSessionHandler.class, (request, commands, builders) -> {
			commands.onClose(ended::countDown).forEach(m -> {
				// nothing
			});
			return streams.createStream(streams.createSimpleEventSource(Message.class));
		}, properties(channel));
		awaitBound(channel);
		publisher.publish(builder().content(Tck.bytes("open")).buildMessage(),
				builder().channel(channel).correlationId(UUID.randomUUID().toString()).replyTo(DEFAULT_REPLY_CHANNEL_PREFIX + "tck/" + name("nobody"))
						.header(HEADER_SESSION, "open").header(HEADER_SESSION_LEASE, SHORT).buildContext())
				.getValue();
		assertThat(ended.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("an abandoned session ends").isTrue();
		handler.unregister();
	}

	private ServiceRegistration<?> endlessSessions(String channel) {
		ServiceRegistration<?> handler = bundleContext.registerService(ReplyToSessionHandler.class, (request, commands, builders) -> commands
				.map(c -> builders.get().content(Tck.bytes("echo")).buildMessage()), properties(channel));
		awaitBound(channel);
		return handler;
	}

	// helpers

	/** A stream that is consumed and must end. */
	private final class Closed {

		private final PushStream<Message> stream;
		private final CountDownLatch closed = new CountDownLatch(1);

		private Closed(PushStream<Message> stream) {
			this(stream, () -> {
				// nothing
			});
		}

		private Closed(PushStream<Message> stream, Runnable each) {
			this.stream = stream.onClose(closed::countDown);
			this.stream.forEach(m -> each.run());
		}

		private void await(String what) throws InterruptedException {
			assertThat(closed.await(tck.timeout(), TimeUnit.MILLISECONDS)).as("%s ends, seed %d", what, seed).isTrue();
		}
	}

	/** Subscriptions and requests that have nothing to do with what comes and goes. */
	private final class Bystander implements AutoCloseable {

		private final Ledger ledger = new Ledger();
		private final String channel = name("bystander");
		private final String requests = name("bystander-requests");
		private final MessageContext context = builder().channel(channel)
				.extensionEntry(EXTENSION_QOS, tck.has(FEATURE_QOS) ? QOS_AT_LEAST_ONCE : null).buildContext();
		private final boolean replies = tck.has(FEATURE_REPLY_TO_SUBSCRIPTION);
		private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
		private final AtomicInteger answered = new AtomicInteger();
		private final PushStream<Message> stream;
		private final Sibling responder;
		private ServiceRegistration<?> handler;
		private final Thread publishing;
		private final Thread requesting;
		private volatile boolean paused;
		private volatile boolean done;
		private volatile boolean publisherRests;
		private volatile boolean requesterRests;

		private Bystander() throws Exception {
			// an instance of its own answers: the handlers of the instance under test come and go
			responder = replies ? new Sibling(tck, "bystander", Map.of("maxPublishSessions", 2L)) : null;
			if (replies) {
				responder.awaitConnected();
				Hashtable<String, Object> p = new Hashtable<>();
				p.put(MESSAGING_TARGET_PROPERTY, "(" + MESSAGING_NAME_PROPERTY + "=" + responder.name() + ")");
				p.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, requests);
				handler = bundleContext.registerService(ReplyToSingleSubscriptionHandler.class,
						(request, builder) -> builder.content(Tck.bytes("re " + Tck.text(request))).buildMessage(), p);
				tck.await("the bystander is bound", () -> responder.runtime().getRuntimeDTO().replyToSubscriptions.length == 1);
			}
			stream = subscription.subscribe(context);
			stream.forEach(ledger::received);
			tck.settle();
			Ledger.Sender sender = ledger.sender();
			publishing = new Thread(() -> {
				while (!done) {
					publisherRests = paused;
					if (!paused) {
						ByteBuffer payload = sender.next(64);
						Promise<Void> p = sender.published(payload, publisher.publish(builder().content(payload).buildMessage(), context));
						tck.await("a publish beside", p::isDone);
					}
					sleep(2);
				}
			}, "tck-bystander-publisher");
			requesting = new Thread(() -> {
				ReplyToPublisher r = tck.service(ReplyToPublisher.class);
				for (int n = 0; !done; n++) {
					requesterRests = paused;
					if (!paused) {
						String text = "q" + n;
						try {
							String answer = Tck.text(r.publishWithReply(text(requests, text), brief(requests)).getValue());
							if (answer.equals("re " + text)) {
								answered.incrementAndGet();
							} else {
								failures.add(text + ": " + answer);
							}
						} catch (Exception e) {
							failures.add(text + ": " + e);
						}
					}
					sleep(5);
				}
			}, "tck-bystander-requester");
			publishing.start();
			if (replies) {
				requesting.start();
			} else {
				requesterRests = true;
			}
		}

		private void pause() {
			paused = true;
			tck.await("the bystander rests", () -> publisherRests && (requesterRests || !replies));
			tck.await("the bystander has every message: " + ledger, () -> ledger.missing() == 0);
		}

		private void resume() {
			paused = false;
		}

		private void verify() {
			pause();
			assertThat(ledger.sent()).as("the bystander was at work").isGreaterThan(10);
			assertThat(ledger.failed()).as("publishes beside: %s", ledger).isZero();
			assertThat(ledger.outOfOrder()).as("order beside: %s", ledger).isZero();
			assertThat(ledger.duplicates()).as("duplicates beside: %s", ledger).isZero();
			assertThat(failures).as("requests beside, %s answered, seed %s", answered, seed).isEmpty();
		}

		@Override
		public void close() throws Exception {
			done = true;
			publishing.join(tck.timeout());
			requesting.join(tck.timeout());
			stream.close();
			if (replies) {
				handler.unregister();
				responder.close();
			}
		}
	}

	private String name(String label) {
		return tck.channel("dynamics", label + names.incrementAndGet());
	}

	private void promise(Promise<?> p) {
		promises.put("promise " + names.incrementAndGet(), p);
	}

	private Hashtable<String, Object> properties(String channel) {
		Hashtable<String, Object> props = new Hashtable<>();
		props.put(MESSAGING_TARGET_PROPERTY, tck.filter());
		props.put(REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY, channel);
		return props;
	}

	private void awaitBound(String channel) {
		tck.await("bound: " + channel, () -> Arrays.stream(tck.service(MessageServiceRuntime.class).getRuntimeDTO().replyToSubscriptions)
				.anyMatch(d -> channel.equals(d.requestChannel.name) && d.requestChannel.connected));
	}

	private MessageContext brief(String channel) {
		return builder().channel(channel).extensionEntry(EXTENSION_REPLY_TIMEOUT, SHORT).buildContext();
	}

	private MessageContext lease(String channel) {
		return builder().channel(channel).extensionEntry(EXTENSION_SESSION_LEASE, SHORT).buildContext();
	}

	private int subscriptionsLeft() {
		return tck.service(MessageServiceRuntime.class).getRuntimeDTO().subscriptions.length;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

}
