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
package org.gecko.messaging.websocket;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_BUFFER_SIZE;
import static org.gecko.messaging.api.MessagingConstants.EXTENSION_QUEUE_POLICY;
import static org.gecko.messaging.api.MessagingConstants.MESSAGING_NAME_PROPERTY;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.MessagingConfiguration;
import org.gecko.messaging.websocket.hub.WebSocketHub;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.osgi.util.promise.Promise;
import org.osgi.util.pushstream.PushStream;

/** Bounds of the WebSocket instance against a hub in the test. */
class WebSocketInstanceTest {

	private static final int PORT = 18192;

	private final WebSocketHub hub = new WebSocketHub();
	private WebSocketInstance instance;

	private void startHub() throws Exception {
		Method activate = WebSocketHub.class.getDeclaredMethod("activate", WebSocketHub.Config.class);
		activate.setAccessible(true);
		activate.invoke(hub, new WebSocketHub.Config() {
			@Override
			public Class<? extends Annotation> annotationType() {
				return WebSocketHub.Config.class;
			}

			@Override
			public String host() {
				return "localhost";
			}

			@Override
			public int port() {
				return PORT;
			}

			@Override
			public long idleTimeout() {
				return 30;
			}

			@Override
			public long maxMessageSize() {
				return 1 << 16;
			}

			@Override
			public int maxThreads() {
				return 8;
			}

			@Override
			public int maxConnections() {
				return 64;
			}

			@Override
			public int maxOutgoingFrames() {
				return 64;
			}

			@Override
			public long maxQueuedBytes() {
				return 64 << 20;
			}

			@Override
			public String[] allowedOrigins() {
				return new String[0];
			}
		});
	}

	private void stopHub() throws Exception {
		Method deactivate = WebSocketHub.class.getDeclaredMethod("deactivate");
		deactivate.setAccessible(true);
		deactivate.invoke(hub);
	}

	private static WebSocketInstance instance(String uri, long connectTimeout) {
		return new WebSocketInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "ws", "uri", uri,
				"maxPublishSessions", 3L, "connectTimeout", connectTimeout, "reconnectDelay", 50L, "reconnectMaxDelay", 200L)));
	}

	private static void awaitConnected(WebSocketInstance i) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (i.getConnectionState() != ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		assertThat(i.getConnectionState()).isEqualTo(ConnectionState.CONNECTED);
	}

	@BeforeEach
	void start() throws Exception {
		startHub();
		instance = instance("ws://localhost:" + PORT + "/m", 3000);
		instance.startStandalone();
		awaitConnected(instance);
	}

	@AfterEach
	void stop() throws Exception {
		instance.stop();
		stopHub();
	}

	@Test
	void sessionsOfChannelsOnlyPublishedToAreBounded() throws Exception {
		for (int i = 0; i < 20; i++) {
			instance.publish(instance.newBuilder().channel("reply/" + i).content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(),
					null).getValue();
			assertThat(instance.channelSessions()).isLessThanOrEqualTo(3);
		}
	}

	@Test
	void aChannelCannotLeaveTheBasePath() throws Exception {
		for (String channel : new String[] { "../other", "a/../../b", "a//b", "./a" }) {
			Throwable failure = instance.publish(
					instance.newBuilder().channel(channel).content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(), null)
					.getFailure();
			assertThat(failure).as(channel).isInstanceOf(MessagingException.class);
		}
	}

	/** A path that does not answer held every other channel of the instance for connectTimeout. */
	@Test
	void aChannelThatDoesNotOpenHoldsNoOtherChannel() throws Exception {
		int proxyPort = PORT + 7;
		List<Socket> held = new CopyOnWriteArrayList<>();
		AtomicReference<Boolean> stall = new AtomicReference<>(false);
		try (ServerSocket proxy = new ServerSocket(proxyPort)) {
			Thread accept = new Thread(() -> {
				while (!proxy.isClosed()) {
					try {
						Socket in = proxy.accept();
						held.add(in);
						if (stall.get()) {
							continue; // accepted and never answered
						}
						Socket out = new Socket("localhost", PORT);
						held.add(out);
						pump(in, out);
						pump(out, in);
					} catch (IOException e) {
						return;
					}
				}
			}, "stalling-proxy");
			accept.setDaemon(true);
			accept.start();
			WebSocketInstance through = instance("ws://localhost:" + proxyPort + "/m", 4000);
			try {
				through.startStandalone();
				awaitConnected(through);
				Message one = through.newBuilder().channel("open/a").content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage();
				through.publish(one, null).getValue();
				stall.set(true);
				Thread slow = new Thread(() -> through.publish(
						through.newBuilder().channel("stalled").content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(), null));
				slow.setDaemon(true);
				slow.start();
				Thread.sleep(300); // the open of the stalled channel is under way

				long start = System.nanoTime();
				assertThat(through.publish(one, null).getFailure()).isNull();
				assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("millis for a publish to an open channel")
						.isLessThan(1500);
			} finally {
				through.stop();
			}
		} finally {
			for (Socket s : held) {
				s.close();
			}
		}
	}

	private static void pump(Socket from, Socket to) {
		Thread t = new Thread(() -> {
			try {
				from.getInputStream().transferTo(to.getOutputStream());
			} catch (IOException e) {
				// closed
			} finally {
				try {
					to.close();
				} catch (IOException e) {
					// closed
				}
			}
		}, "stalling-proxy-pump");
		t.setDaemon(true);
		t.start();
	}

	/** The idle timeout does not see a dead line: every ping written counts as activity. */
	@Test
	void aHubThatAnswersNoPingIsTakenAsLost() throws Exception {
		List<ConnectionState> states = new CopyOnWriteArrayList<>();
		instance.addConnectionListener(e -> states.add(e.state()));
		// answered: nothing happens
		instance.ping();
		Thread.sleep(300);
		assertThat(instance.getConnectionState()).isEqualTo(ConnectionState.CONNECTED);
		// as if the hub had been silent for two minutes
		instance.controlSession().lastHeard = System.nanoTime() - TimeUnit.MINUTES.toNanos(2);
		instance.ping();
		long end = System.currentTimeMillis() + 5000;
		while (!states.contains(ConnectionState.DISCONNECTED) && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		assertThat(states).contains(ConnectionState.DISCONNECTED);
		// the hub is there, in fact: the instance comes back
		awaitConnected(instance);
	}

	/** A ';' starts a path parameter, which a server drops: 'a;x' must not be the channel 'a'. */
	@Test
	void aPathParameterIsPartOfTheChannelName() throws Exception {
		List<Message> plain = new CopyOnWriteArrayList<>();
		List<Message> marked = new CopyOnWriteArrayList<>();
		instance.subscribe("param/a").forEach(plain::add);
		instance.subscribe("param/a;x").forEach(marked::add);
		long end = System.currentTimeMillis() + 5000;
		while (instance.subscribedChannels() < 2 && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		// subscribed in the instance; the sessions are open when subscribe returns
		instance.publish(instance.newBuilder().channel("param/a;x").content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(), null)
				.getValue();
		end = System.currentTimeMillis() + 5000;
		while (marked.isEmpty() && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		assertThat(marked).hasSize(1);
		Thread.sleep(200);
		assertThat(plain).as("the channel without the parameter").isEmpty();
		for (String channel : new String[] { "..;/x", "a/..;x/..;/b", "a\nb" }) {
			Throwable failure = instance.publish(
					instance.newBuilder().channel(channel).content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage(), null)
					.getFailure();
			if (failure == null) {
				// taken as a name: then it is one channel of its own below the base path
				continue;
			}
			assertThat(failure).as(channel).isInstanceOf(Exception.class);
		}
	}

	@Test
	void subscriptionsClosedWhileNotConnectedLeaveNothingBehind() throws Exception {
		List<PushStream<Message>> streams = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			PushStream<Message> stream = instance.subscribe("gone/" + i);
			stream.forEach(m -> { });
			streams.add(stream);
		}
		assertThat(instance.subscribedChannels()).isEqualTo(10);
		stopHub();
		long end = System.currentTimeMillis() + 5000;
		while (instance.getConnectionState() == ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
			Thread.sleep(20);
		}
		assertThat(instance.getConnectionState()).isNotEqualTo(ConnectionState.CONNECTED);
		for (PushStream<Message> stream : streams) {
			stream.close();
		}
		startHub();
		awaitConnected(instance);
		assertThat(instance.subscribedChannels()).isZero();
		// and their channels count as published to only
		for (int i = 0; i < 10; i++) {
			instance.publish(message("gone/" + i), null).getValue();
		}
		assertThat(instance.channelSessions()).isLessThanOrEqualTo(3);
	}

	@Test
	void aSubscriptionMadeWhileTheLastOtherOfItsChannelClosesReceives() throws Exception {
		ExecutorService other = Executors.newSingleThreadExecutor();
		try {
			for (int round = 0; round < 300; round++) {
				PushStream<Message> first = instance.subscribe("turn");
				first.forEach(m -> { });
				Future<?> closing = other.submit(first::close);
				CountDownLatch arrived = new CountDownLatch(1);
				PushStream<Message> second = instance.subscribe("turn");
				second.forEach(m -> arrived.countDown());
				closing.get(5, TimeUnit.SECONDS);
				// the subscription is made when the stream is consumed; a publish follows it
				long end = System.currentTimeMillis() + 3000;
				while (arrived.getCount() > 0 && System.currentTimeMillis() < end) {
					instance.publish(message("turn"), null).getValue();
					arrived.await(100, TimeUnit.MILLISECONDS);
				}
				assertThat(arrived.getCount()).as("round %d", round).isZero();
				second.close();
			}
		} finally {
			other.shutdownNow();
		}
	}

	@Test
	void aSessionThatOpensAfterItsConnectTimedOutIsClosed() throws Exception {
		instance.stop();
		AtomicReference<String> second = new AtomicReference<>();
		CountDownLatch done = new CountDownLatch(1);
		try (ServerSocket server = new ServerSocket(0)) {
			Thread acceptor = new Thread(() -> {
				try {
					Socket control = server.accept();
					upgrade(control);
					Socket late = server.accept();
					late.setSoTimeout(5000);
					Thread.sleep(1500); // beyond the connectTimeout of the instance
					try {
						upgrade(late);
						int first = late.getInputStream().read();
						second.set(first == -1 ? "closed" : first == 0x88 ? "close frame" : "frame " + first);
					} catch (SocketTimeoutException e) {
						second.set("left open");
					} catch (IOException e) {
						second.set("closed");
					}
					done.countDown();
				} catch (Exception e) {
					second.set(e.toString());
					done.countDown();
				}
			}, "late-hub");
			acceptor.setDaemon(true);
			acceptor.start();
			instance = instance("ws://localhost:" + server.getLocalPort() + "/m", 500);
			instance.startStandalone();
			awaitConnected(instance);
			assertThat(instance.publish(message("late"), null).getFailure()).isNotNull();
			assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(second.get()).isIn("closed", "close frame");
		}
	}

	/** Answers the upgrade request of a WebSocket client on a plain socket. */
	private static void upgrade(Socket socket) throws Exception {
		BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), ISO_8859_1));
		String key = null;
		for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
			if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
				key = line.substring(line.indexOf(':') + 1).trim();
			}
		}
		String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
				.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(ISO_8859_1)));
		OutputStream out = socket.getOutputStream();
		out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
				+ accept + "\r\n\r\n").getBytes(ISO_8859_1));
		out.flush();
	}

	@Test
	void noClientIsMadeAfterTheStop() throws Exception {
		instance.stop();
		assertThatThrownBy(() -> instance.client()).isInstanceOf(MessagingException.class);
		assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().startsWith("msg-ws-ws") && t.isAlive()
				&& t.getState() != Thread.State.TERMINATED && lingers(t));
	}

	private static boolean lingers(Thread t) {
		try {
			t.join(2000);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return t.isAlive();
	}

	@Test
	void theCredentialsOfTheUriAreNamedNowhere() throws Exception {
		instance.stop();
		List<String> said = new CopyOnWriteArrayList<>();
		Handler handler = new Handler() {
			@Override
			public void publish(LogRecord record) {
				said.add(String.valueOf(record.getMessage()));
				for (Throwable t = record.getThrown(); t != null; t = t.getCause()) {
					said.add(t.toString());
				}
			}

			@Override
			public void flush() {
				// nothing buffered
			}

			@Override
			public void close() {
				// nothing held
			}
		};
		handler.setLevel(Level.ALL);
		Logger logger = Logger.getLogger("org.gecko.messaging");
		Level before = logger.getLevel();
		logger.setLevel(Level.ALL);
		logger.addHandler(handler);
		try {
			instance = instance("ws://user:secret@localhost:" + PORT + "/m", 3000);
			instance.addConnectionListener(e -> {
				for (Throwable t = e.cause(); t != null; t = t.getCause()) {
					said.add(t.toString());
				}
			});
			instance.startStandalone();
			awaitConnected(instance);
			stopHub();
			long end = System.currentTimeMillis() + 5000;
			while (instance.getConnectionState() == ConnectionState.CONNECTED && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
			Thread.sleep(500); // some attempts against the closed port
			startHub();
			awaitConnected(instance);
		} finally {
			logger.removeHandler(handler);
			logger.setLevel(before);
		}
		assertThat(said).isNotEmpty().noneMatch(line -> line.contains("secret"));
	}

	/**
	 * The hub closes a session that does not read fast enough. That is the matter of its channel:
	 * the other channels of the instance lose nothing and the instance stays connected.
	 */
	@Test
	void aSubscriberTheHubClosesForNotKeepingUpCostsOnlyItsChannel() throws Exception {
		List<ConnectionState> states = new CopyOnWriteArrayList<>();
		instance.addConnectionListener(e -> states.add(e.state()));
		CountDownLatch stalled = new CountDownLatch(1);
		AtomicInteger slow = new AtomicInteger();
		instance.subscribe("slow").forEach(m -> {
			try {
				stalled.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (m.payload().remaining() == 1) {
				slow.incrementAndGet(); // a message sent after the session was opened again
			}
		});
		List<Integer> fast = new CopyOnWriteArrayList<>();
		instance.subscribe("fast").forEach(m -> fast.add(m.payload().getInt()));
		WebSocketInstance sender = new WebSocketInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "sender", "uri",
				"ws://localhost:" + PORT + "/m", "connectTimeout", 3000L)));
		sender.startStandalone();
		try {
			awaitConnected(sender);
			states.clear();
			byte[] large = new byte[60_000];
			int sent = 0;
			// far more than the hub queues for a session and the sockets hold. The hub also closes
			// the session of the sender when what comes back to it queues up: such a publish fails
			for (int round = 0; round < 100; round++) {
				for (int i = 0; i < 20; i++) {
					sender.publish(sender.newBuilder().channel("slow").content(ByteBuffer.wrap(large)).buildMessage(), null)
							.getFailure();
				}
				sender.publish(sender.newBuilder().channel("fast").content(ByteBuffer.allocate(4).putInt(0, sent)).buildMessage(),
						null).getValue();
				sent++;
			}
			int all = sent;
			long end = System.currentTimeMillis() + 5000;
			while (fast.size() < all && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
			assertThat(fast).as("the fast channel").hasSize(all).isSorted();
			assertThat(states).as("connection events").isEmpty();
			// the subscriber reads again, finds its session closed and opens it anew
			stalled.countDown();
			end = System.currentTimeMillis() + 10_000;
			while (instance.reopened() == 0 && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
			assertThat(instance.reopened()).as("the session of the slow channel was opened again").isPositive();
			assertThat(states).as("connection events").isEmpty();
			int before = slow.get();
			end = System.currentTimeMillis() + 5000;
			while (slow.get() == before && System.currentTimeMillis() < end) {
				sender.publish(message("slow"), null).getValue();
				Thread.sleep(50);
			}
			assertThat(slow.get()).isGreaterThan(before);
		} finally {
			stalled.countDown();
			sender.stop();
		}
	}

	/** More stalled subscriptions with a small buffer than the client has threads: the others go on. */
	@Test
	void stalledSubscriptionsWithASmallBufferHoldNoThreadOfTheClient() throws Exception {
		CountDownLatch stalled = new CountDownLatch(1);
		AtomicInteger taken = new AtomicInteger();
		int channels = 10; // maxThreads is 8
		// a worker per handler: only the threads of the client are in question
		instance.stop();
		instance = new WebSocketInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "ws", "uri",
				"ws://localhost:" + PORT + "/m", "connectTimeout", 3000L, "workerThreads", "virtual")));
		instance.startStandalone();
		awaitConnected(instance);
		int each = 6;
		for (int c = 0; c < channels; c++) {
			instance.subscribe(instance.newBuilder().channel("stalled/" + c).extensionEntry(EXTENSION_BUFFER_SIZE, 2).buildContext())
					.forEach(m -> {
						try {
							stalled.await();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
						taken.incrementAndGet();
					});
		}
		CountDownLatch other = new CountDownLatch(1);
		WebSocketInstance sender = new WebSocketInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "sender", "uri",
				"ws://localhost:" + PORT + "/m", "connectTimeout", 3000L)));
		instance.subscribe("other").forEach(m -> other.countDown());
		sender.startStandalone();
		try {
			awaitConnected(sender);
			for (int c = 0; c < channels; c++) {
				for (int i = 0; i < each; i++) {
					assertThat(sender.publish(message("stalled/" + c), null).getFailure()).isNull();
				}
			}
			Thread.sleep(500);
			Promise<Void> published = instance.publish(message("other"), null);
			long end = System.currentTimeMillis() + 3000;
			while (!published.isDone() && System.currentTimeMillis() < end) {
				Thread.sleep(10);
			}
			assertThat(published.isDone()).as("a publish beside the stalled channels is done").isTrue();
			assertThat(other.await(3, TimeUnit.SECONDS)).as("another channel is delivered").isTrue();
		} finally {
			stalled.countDown();
			sender.stop();
		}
		long end = System.currentTimeMillis() + 5000;
		while (taken.get() < channels * each && System.currentTimeMillis() < end) {
			Thread.sleep(10);
		}
		assertThat(taken).as("nothing is lost, reading goes on").hasValue(channels * each);
	}

	/** A publish that opened the session first hid that messages were lost: no warning, not counted. */
	@Test
	void aLostSessionIsToldAlsoWhenAPublishOpensTheNextOne() throws Exception {
		WebSocketInstance slow = new WebSocketInstance(new MessagingConfiguration(Map.of(MESSAGING_NAME_PROPERTY, "slow", "uri",
				"ws://localhost:" + PORT + "/m", "connectTimeout", 3000L, "reconnectDelay", 500L)));
		slow.startStandalone();
		try {
			awaitConnected(slow);
			slow.subscribe("lost").forEach(m -> { });
			slow.session("lost").dead(new MessagingException("cut off by the test"));
			slow.publish(message("lost"), null).getValue();
			assertThat(slow.reopened()).as("before the reconnect delay").isZero();
			long end = System.currentTimeMillis() + 5000;
			while (slow.reopened() == 0 && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
			assertThat(slow.reopened()).as("sessions opened again").isEqualTo(1);
		} finally {
			slow.stop();
		}
	}

	/** The answer to the close was not read when reading was held back: the socket stayed until the idle timeout. */
	@Test
	void aSessionClosedWhileItsSubscriberStallsLeavesNoSocket() throws Exception {
		CountDownLatch go = new CountDownLatch(1);
		try {
			for (int i = 0; i < 5; i++) {
				String channel = "stalled/" + i;
				PushStream<Message> stream = instance.subscribe(instance.newBuilder().channel(channel).extensionEntry(EXTENSION_BUFFER_SIZE, 1)
						.extensionEntry(EXTENSION_QUEUE_POLICY, "BLOCK").buildContext());
				stream.forEach(m -> {
					try {
						go.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				});
				for (int n = 0; n < 20; n++) {
					instance.publish(message(channel), null).getValue();
				}
				Thread.sleep(50);
				stream.close();
			}
			long end = System.currentTimeMillis() + 5000;
			while (instance.client().getOpenSessions().size() > 1 && System.currentTimeMillis() < end) {
				Thread.sleep(20);
			}
			assertThat(instance.client().getOpenSessions()).as("only the control session is left").hasSize(1);
		} finally {
			go.countDown();
		}
	}

	private Message message(String channel) {
		return instance.newBuilder().channel(channel).content(ByteBuffer.wrap(new byte[] { 1 })).buildMessage();
	}

}
