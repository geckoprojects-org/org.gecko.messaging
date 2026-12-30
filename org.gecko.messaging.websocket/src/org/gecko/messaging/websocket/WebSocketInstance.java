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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.core.AbstractMessagingInstance;
import org.gecko.messaging.core.MessagingConfiguration;
import org.gecko.messaging.core.SimpleMessageContext;
import org.gecko.messaging.core.SimpleMessageContextBuilder;
import org.gecko.messaging.core.SubscriptionGroup;
import org.gecko.messaging.core.SubscriptionHandle;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;

/**
 * A messaging instance over raw WebSocket with the Jetty 12 client.
 * <p>
 * A channel is a URL path below the base URI: channel {@code a/b} of base {@code ws://host/m} is
 * the WebSocket {@code ws://host/m/a/b}. A hub relays every message of a path to all sessions of
 * that path. The instance keeps one session per channel in use, for publishing and receiving, and
 * one session on the base URI that tells whether the hub is reachable. When that one closes
 * unexpectedly, the instance reconnects and restores its subscriptions; when the session of a
 * channel does, such as one the hub closed because its subscriber did not keep up, only that
 * session is opened anew, and what was sent to the channel meanwhile is lost. Every session is pinged
 * every {@code keepAliveInterval}, so idle sessions stay open and a dead link is noticed.
 * <p>
 * A WebSocket message is only bytes: the instance announces publish and subscribe. With structured
 * CloudEvents ({@code cloudEvents=structured}) the JSON envelope carries content type, headers,
 * correlation and reply-to, and the instance announces them; the binary mode needs headers and is
 * refused. Messages are sent as binary frames; received text frames are taken as UTF-8 bytes.
 * <p>
 * Configuration, besides the common keys: {@code uri} ({@code ws://} or {@code wss://}, the base
 * of the channel paths; over TLS with the {@code tls.*} keys of the core), {@code keepAliveInterval} (s, default 30; idle timeout three times that),
 * {@code maxThreads} (of the client, default 8), {@code maxMessageSize} (bytes, default 1 MiB),
 * {@code maxPublishSessions} (sessions kept open for channels only published to, default 16; the
 * least recently used one is closed beyond that — a request names its reply channel, so without
 * a bound a sender could make the instance open a session per request).
 * <p>
 * A channel is a relative path: an empty, {@code .} or {@code ..} segment is refused, so no
 * channel leaves the base path.
 */
public final class WebSocketInstance extends AbstractMessagingInstance {

	private static final Logger LOG = Logger.getLogger(WebSocketInstance.class.getName());

	/** The protocol name. */
	public static final String PROTOCOL = "websocket";

	static final List<String> FEATURES = List.of(FEATURE_PUBLISH_SUBSCRIBE, FEATURE_ORDERED, FEATURE_AUTO_CREATE);

	private final URI base;
	private final long keepAliveMillis;
	/** Messages of a channel session read ahead of the slowest subscription: the buffer size. */
	private final int window;
	private WebSocketClient client;
	/** Set by {@link #doClose()}: no client is made after it. */
	private boolean closed;
	/** The session on the base URI: the hub is reachable while it is open. */
	private volatile ChannelSession control;
	/** Sessions by channel. */
	private final Map<String, ChannelSession> sessions = new ConcurrentHashMap<>();
	/** Held while the session of a channel is opened, by the hash of the channel. */
	private final Object[] opening = new Object[16];
	/** Local subscriptions by channel. */
	private final Map<String, SubscriptionGroup> subscriptions = new ConcurrentHashMap<>();
	/** Channels with a session but no subscription, least recently published to first; under sessions. */
	private final Map<String, Boolean> publishOnly = new LinkedHashMap<>(16, 0.75f, true);
	private final int maxPublishSessions;
	/** Largest message sent or received, in bytes. */
	private final long maxMessageSize;
	private ScheduledFuture<?> pings;
	/** Sessions of single channels opened again while the hub stayed. */
	private final AtomicLong reopened = new AtomicLong();
	private volatile long reopenWarned;

	/**
	 * Creates the instance.
	 *
	 * @param config the configuration
	 */
	public WebSocketInstance(MessagingConfiguration config) {
		super(PROTOCOL, config, FEATURES);
		if (config.uri() == null) {
			throw new MessagingException("A WebSocket instance needs a 'uri'");
		}
		String u = config.uri();
		URI given = URI.create(u.endsWith("/") ? u.substring(0, u.length() - 1) : u);
		try {
			// without the user info: the client sends no credentials from a URI, and the URI is
			// named in the messages of failures
			this.base = new URI(given.getScheme(), null, given.getHost(), given.getPort(), given.getPath(), null, null);
		} catch (URISyntaxException e) {
			throw new MessagingException("The 'uri' of a WebSocket instance is no valid URI", e);
		}
		this.keepAliveMillis = TimeUnit.SECONDS.toMillis(config.number("keepAliveInterval", 30, 1, 86_400));
		for (int i = 0; i < opening.length; i++) {
			opening[i] = new Object();
		}
		this.window = config.bufferSize();
		this.maxPublishSessions = (int) Math.max(1, config.number("maxPublishSessions", 16));
		this.maxMessageSize = config.number("maxMessageSize", 1 << 20);
	}

	// ------------------------------------------------------------------ connection

	synchronized WebSocketClient client() throws Exception {
		if (closed) {
			// a publish or a connect that overlapped the stop would leave a client nobody stops
			throw new MessagingException("WebSocket instance " + getName() + " is closed");
		}
		if (client == null) {
			QueuedThreadPool threads = new QueuedThreadPool((int) config.number("maxThreads", 8), 1);
			threads.setName("msg-" + getName() + "-ws");
			HttpClient http = new HttpClient();
			if (tls.context() != null) {
				// client certificate and trust of the instance; Jetty's client checks the host name
				// of the server against its certificate by default, and that stays
				SslContextFactory.Client ssl = new SslContextFactory.Client();
				ssl.setSslContext(tls.context());
				http.setSslContextFactory(ssl);
			}
			http.setExecutor(threads);
			WebSocketClient c = new WebSocketClient(http);
			c.setIdleTimeout(Duration.ofMillis(3 * keepAliveMillis));
			c.setMaxBinaryMessageSize(maxMessageSize);
			c.setMaxTextMessageSize(maxMessageSize);
			c.start();
			client = c;
		}
		return client;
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
	protected boolean doConnect(long timeoutMillis) throws Exception {
		WebSocketClient c = client();
		c.setConnectTimeout(timeoutMillis);
		// the core subscribes anew what is still open; what was closed meanwhile is not on the hub
		subscriptions.clear();
		ChannelSession c0 = open(base, null, timeoutMillis);
		control = c0;
		if (!c0.isOpen()) {
			// closed by the hub between its open and here: nobody was there to be told
			throw new MessagingException("The hub closed the session of " + getName() + " right after it opened");
		}
		pings = scheduler().scheduleWithFixedDelay(this::ping, keepAliveMillis, keepAliveMillis, TimeUnit.MILLISECONDS);
		// the hub keeps no state between connections
		return false;
	}

	@Override
	protected void doDisconnect() {
		if (pings != null) {
			pings.cancel(false);
			pings = null;
		}
		ChannelSession c = control;
		control = null;
		if (c != null) {
			c.close();
		}
		List<ChannelSession> all;
		synchronized (sessions) {
			all = new ArrayList<>(sessions.values());
			sessions.clear();
			publishOnly.clear();
			// a subscription closed while not connected is never unsubscribed: none stays here
			subscriptions.clear();
		}
		all.forEach(ChannelSession::close);
	}

	@Override
	protected void doClose() {
		WebSocketClient c;
		synchronized (this) {
			c = client;
			client = null;
			closed = true;
		}
		if (c != null) {
			try {
				c.stop();
			} catch (Exception e) {
				LOG.log(Level.FINE, "WebSocket client stop failed", e);
			}
		}
	}

	@Override
	protected boolean isLinkUp() {
		// a channel has its own session; the control session stands for the hub
		ChannelSession c = control;
		return c != null && c.isOpen();
	}

	/** @return the session to the base path, by which the instance knows that the hub is there */
	ChannelSession controlSession() {
		return control;
	}

	void ping() {
		// a periodic task that throws once never runs again
		try {
			ChannelSession c = control;
			if (c != null && c.silentFor() > 2 * keepAliveMillis) {
				// Two pings without a pong. The idle timeout does not see this: a write that
				// succeeds counts as activity, and on a line that is dead without a word the
				// pings go into the socket buffer for minutes. The control session reads all
				// the time, so its silence is the hub's
				c.dead(new MessagingException("The hub of " + getName() + " answered no ping for "
						+ c.silentFor() + " ms: the connection is taken as lost"));
				return;
			}
			if (c != null) {
				c.ping();
			}
			sessions.values().forEach(ChannelSession::ping);
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "WebSocket ping failed", e);
		}
	}

	private ChannelSession open(URI uri, String channel, long timeoutMillis) throws Exception {
		ChannelSession s = new ChannelSession(channel);
		CompletableFuture<Session> opening = client().connect(s, uri);
		try {
			opening.get(timeoutMillis, TimeUnit.MILLISECONDS);
		} catch (ExecutionException e) {
			throw e.getCause() instanceof Exception x ? x : e;
		} catch (TimeoutException | InterruptedException e) {
			// the upgrade may still be answered: a session that opens now is in no map, and would
			// deliver every message of its channel a second time
			s.close();
			opening.cancel(true);
			throw e;
		}
		return s;
	}

	/** @return the open session of a channel, connected now if there is none */
	ChannelSession session(String channel) throws Exception {
		ChannelSession connection = control;
		if (connection == null) {
			throw new MessagingException("WebSocket instance " + getName() + " is not connected");
		}
		ChannelSession s = sessions.get(channel);
		if (s != null && s.isOpen()) {
			return s;
		}
		// One open per channel at a time, and not under the lock of all sessions: the upgrade
		// takes up to connectTimeout on a path that does not answer, and every other channel
		// of the instance, and its stop, would wait for it
		synchronized (opening[(channel.hashCode() & 0x7fffffff) % opening.length]) {
			s = sessions.get(channel);
			if (s != null && s.isOpen()) {
				return s;
			}
			s = open(channelUri(channel), channel, config.connectTimeout());
			synchronized (sessions) {
				if (control != connection) {
					// disconnected meanwhile: the session is of a connection that is gone, and
					// nothing would ever close it
					s.close();
					throw new MessagingException("WebSocket instance " + getName() + " lost its connection while the session of channel "
							+ channel + " was opened");
				}
				sessions.put(channel, s);
			}
			if (!s.isOpen()) {
				// closed between its open and here, when it was in no map yet: nobody heard
				sessions.remove(channel, s);
				throw new MessagingException("The hub closed the session of channel " + channel + " right after it opened");
			}
			return s;
		}
	}

	private URI channelUri(String channel) throws URISyntaxException {
		for (String segment : channel.split("/", -1)) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
				throw new MessagingException("A WebSocket channel is a relative path without empty, . or .. segments");
			}
		}
		for (int i = 0; i < channel.length(); i++) {
			char ch = channel.charAt(i);
			if (ch < 0x20 || ch == 0x7f) {
				throw new MessagingException("A WebSocket channel has no control characters");
			}
		}
		String path = (base.getPath() == null ? "" : base.getPath()) + "/" + channel;
		// the multi-argument constructor quotes what a path must not contain
		URI uri = new URI(base.getScheme(), null, base.getHost(), base.getPort(), path, null, null);
		// but not ';', which is legal in a path and starts a path parameter there: a server drops
		// it, so that 'a;x' would be the channel 'a', and '..;' a way out of the base path
		String channelPart = new URI(null, null, "/" + channel, null).getRawPath();
		if (channelPart.indexOf(';') < 0) {
			return uri;
		}
		String raw = uri.getRawPath();
		String quoted = raw.substring(0, raw.length() - channelPart.length()) + channelPart.replace(";", "%3B");
		return URI.create(base.getScheme() + "://" + uri.getRawAuthority() + quoted);
	}

	// ------------------------------------------------------------------ publish

	@Override
	protected Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) throws Exception {
		String channel = context.getChannel();
		Deferred<Void> deferred = promises.deferred();
		Callback sent = Callback.from(() -> deferred.resolve(null), deferred::fail);
		// a session found here can be closed before the send, by the end of the last subscription
		// of its channel or as the eldest of the publish-only ones: then the next one is taken
		for (int i = 0; i < 3; i++) {
			ChannelSession s = session(channel);
			if (!subscriptions.containsKey(channel)) {
				publishedOnly(channel);
			}
			if (s.send(payload, sent)) {
				return deferred.getPromise();
			}
		}
		throw new MessagingException("The WebSocket session of " + channel + " is closed");
	}

	/** Keeps at most maxPublishSessions sessions of channels without subscription open. */
	private void publishedOnly(String channel) {
		List<ChannelSession> evicted = new ArrayList<>();
		synchronized (sessions) {
			if (subscriptions.containsKey(channel)) {
				return; // subscribed meanwhile
			}
			publishOnly.put(channel, Boolean.TRUE);
			Iterator<String> eldest = publishOnly.keySet().iterator();
			while (publishOnly.size() > maxPublishSessions) {
				String c = eldest.next();
				eldest.remove();
				if (!subscriptions.containsKey(c)) {
					ChannelSession old = sessions.remove(c);
					if (old != null) {
						evicted.add(old);
					}
				}
			}
		}
		// a normal close: frames already queued on the session still go out
		evicted.forEach(ChannelSession::close);
	}

	/** @return the number of channel sessions, for tests */
	int channelSessions() {
		return sessions.size();
	}

	// ------------------------------------------------------------------ subscribe

	@Override
	protected void doSubscribe(SubscriptionHandle handle) throws Exception {
		String channel = handle.channel();
		// The group first, under the lock of the sessions: from here on neither the end of
		// another subscription of the channel nor the limit of publish-only sessions takes its
		// session. The session then, outside that lock: opening it can take connectTimeout
		synchronized (sessions) {
			subscriptions.computeIfAbsent(channel, c -> new SubscriptionGroup(false)).add(handle, 0);
			publishOnly.remove(channel);
		}
		try {
			session(channel);
		} catch (Exception e) {
			synchronized (sessions) {
				unsubscribeLocal(handle);
			}
			throw e;
		}
	}

	@Override
	protected void doUnsubscribe(SubscriptionHandle handle) {
		ChannelSession s = null;
		synchronized (sessions) {
			if (unsubscribeLocal(handle)) {
				// the last subscription of the channel: its session goes, a publish opens a new one
				s = sessions.remove(handle.channel());
			}
		}
		if (s != null) {
			s.close();
		}
	}

	/**
	 * Opens the session of a channel anew after it ended while the hub is still there. What was
	 * sent to the channel meanwhile is lost for its subscriptions: the hub keeps nothing.
	 */
	private void reopen(ChannelSession ended, Throwable cause) {
		String channel = ended.channel;
		ChannelSession c = control;
		if (c == null || !c.isOpen()) {
			return; // the connection went as well: all is restored with the next one
		}
		try {
			synchronized (sessions) {
				ChannelSession current = sessions.get(channel);
				if (current == ended) {
					sessions.remove(channel);
					publishOnly.remove(channel);
				}
				if (current == null || !subscriptions.containsKey(channel)) {
					return; // closed meanwhile, or published to only: the next publish opens a session
				}
				// a publish to the channel may have opened the next session before: what was sent
				// in between is lost for the subscriptions all the same, and that is to be told
			}
			session(channel);
			long n = reopened.incrementAndGet();
			long now = System.nanoTime();
			boolean first = n == 1 || now - reopenWarned > TimeUnit.MINUTES.toNanos(1);
			if (first) {
				reopenWarned = now;
			}
			LOG.log(first ? Level.WARNING : Level.FINE, () -> "WebSocket instance " + getName() + ": the session of channel "
					+ channel + " ended and was opened again (" + n + " so far); messages of the channel meanwhile are lost: "
					+ cause);
		} catch (Exception e) {
			connectionLost(cause);
		}
	}

	/** @return how often the session of a single channel was opened again, for tests */
	long reopened() {
		return reopened.get();
	}

	/** @return the channels with a subscription, for tests */
	int subscribedChannels() {
		return subscriptions.size();
	}

	/** @return {@code true} if it was the last subscription of its channel */
	private boolean unsubscribeLocal(SubscriptionHandle handle) {
		SubscriptionGroup group = subscriptions.get(handle.channel());
		if (group == null || !group.remove(handle)) {
			return false;
		}
		return subscriptions.remove(handle.channel(), group);
	}

	private void dispatch(String channel, byte[] payload, SubscriptionGroup.Broker broker) {
		SubscriptionGroup group = subscriptions.get(channel);
		if (group == null) {
			broker.complete();
			return;
		}
		group.dispatch(new SimpleMessageContextBuilder().channel(channel).buildSimple(), payload, broker);
	}

	/**
	 * A WebSocket session of a channel, or of the base URI ({@code channel == null}). Public, as
	 * Jetty calls the listener methods through method handles.
	 */
	public final class ChannelSession implements Session.Listener {

		private final String channel;
		private volatile Session session;
		private volatile boolean closing;
		/** When the peer was last heard, a frame of any kind. */
		volatile long lastHeard = System.nanoTime();
		/**
		 * Messages received and not yet taken by every subscription: the next frame is read only
		 * while fewer than {@link #window} are and the buffer of every subscription has room for
		 * the largest message, so that a slow subscriber holds the messages back at the hub
		 * instead of blocking a Jetty thread. Under {@link #flow}.
		 */
		private int inFlight;
		/** Under {@link #flow}: no frame was asked for, the next message completed looks again. */
		private boolean paused;
		private final Object flow = new Object();
		private final SubscriptionGroup.Broker taken = new SubscriptionGroup.Broker() {
			@Override
			public void complete() {
				synchronized (flow) {
					inFlight--;
					if (!paused || !closing && !room()) {
						return;
					}
					paused = false;
				}
				demand();
			}

			@Override
			public void requeue() {
				// no queues
			}
		};

		ChannelSession(String channel) {
			this.channel = channel;
		}

		/** @return {@code false} also for a session that is lost and that Jetty has not closed yet: it sends nothing more */
		boolean isOpen() {
			Session s = session;
			return !closing && s != null && s.isOpen();
		}

		/** @return {@code false} if the session is closed: nothing was sent and the callback not called */
		boolean send(ByteBuffer payload, Callback callback) {
			Session s = session;
			if (closing || s == null || !s.isOpen()) {
				return false;
			}
			s.sendBinary(payload, callback);
			return true;
		}

		void ping() {
			Session s = session;
			if (s != null && s.isOpen()) {
				s.sendPing(ByteBuffer.allocate(0), Callback.NOOP);
			}
		}

		/** @return the milliseconds since the peer was last heard */
		long silentFor() {
			return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastHeard);
		}

		/** The peer does not answer: the session ends without a closing handshake nobody would read. */
		void dead(Throwable cause) {
			Session s = session;
			lost(cause);
			if (s != null) {
				s.disconnect();
			}
		}

		void close() {
			closing = true;
			Session s = session;
			if (s != null && s.isOpen()) {
				s.close(StatusCode.NORMAL, null, Callback.NOOP);
			}
			synchronized (flow) {
				if (!paused) {
					return; // a frame is asked for, or who handles the present one asks for the next
				}
				paused = false;
			}
			demand();
		}

		@Override
		public void onWebSocketOpen(Session s) {
			session = s;
			if (closing) {
				// given up while it opened
				s.close(StatusCode.NORMAL, null, Callback.NOOP);
			}
			s.demand();
		}

		/**
		 * Asks for the next frame, also once this side has closed: the answer of the hub to the
		 * close is a frame as well, and unread it keeps the socket open until the idle timeout.
		 */
		private void demand() {
			Session s = session;
			if (s == null) {
				return;
			}
			try {
				s.demand();
			} catch (RuntimeException e) {
				LOG.log(Level.FINE, "No further frame from a WebSocket session that ended", e);
			}
		}

		private void received(byte[] bytes) {
			if (channel == null) {
				demand();
				return;
			}
			synchronized (flow) {
				inFlight++;
			}
			dispatch(channel, bytes, taken);
			synchronized (flow) {
				if (!closing && !room()) {
					paused = true;
					return;
				}
			}
			demand();
		}

		/** Under {@link #flow}. With nothing in flight there is room: who paused is woken by the last message at the latest. */
		private boolean room() {
			if (inFlight == 0) {
				return true;
			}
			SubscriptionGroup group = subscriptions.get(channel);
			return inFlight < window && (group == null || group.hasRoom(maxMessageSize));
		}

		@Override
		public void onWebSocketPing(ByteBuffer payload) {
			lastHeard = System.nanoTime();
			demand();
		}

		@Override
		public void onWebSocketPong(ByteBuffer payload) {
			lastHeard = System.nanoTime();
			demand();
		}

		@Override
		public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
			lastHeard = System.nanoTime();
			byte[] bytes = new byte[payload.remaining()];
			payload.get(bytes);
			callback.succeed();
			received(bytes);
		}

		@Override
		public void onWebSocketText(String text) {
			lastHeard = System.nanoTime();
			received(text.getBytes(UTF_8));
		}

		@Override
		public void onWebSocketClose(int statusCode, String reason, Callback callback) {
			callback.succeed();
			lost(new MessagingException("WebSocket session of " + (channel == null ? base : channel) + " closed: "
					+ statusCode + (reason == null ? "" : " " + reason)));
		}

		@Override
		public void onWebSocketError(Throwable cause) {
			lost(cause);
		}

		private void lost(Throwable cause) {
			if (closing) {
				return;
			}
			closing = true;
			if (this == control) {
				// the hub is gone: reconnect and restore everything
				connectionLost(cause);
			} else if (channel != null && sessions.get(channel) == this) {
				// one channel only, such as a subscriber the hub closed for not keeping up: the
				// other channels are not touched. Not on this thread, which is one of the client
				scheduler().schedule(() -> reopen(this, cause), config.reconnectDelay(), TimeUnit.MILLISECONDS);
			}
		}

	}

}
