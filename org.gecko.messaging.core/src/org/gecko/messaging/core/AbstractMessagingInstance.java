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

import static java.util.Objects.requireNonNull;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.api.FeatureNotSupportedException;
import org.gecko.messaging.api.Message;
import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.MessageContextBuilder;
import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.cloudevents.CloudEventConstants;
import org.gecko.messaging.api.dto.MessagingRuntimeDTO;
import org.gecko.messaging.api.dto.ReplyToSubscriptionDTO;
import org.gecko.messaging.api.dto.SubscriptionDTO;
import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.gecko.messaging.api.runtime.ConnectionEvent;
import org.gecko.messaging.api.runtime.ConnectionListener;
import org.gecko.messaging.api.runtime.ConnectionState;
import org.gecko.messaging.core.SendWindow.Room;
import org.gecko.messaging.core.memory.InMemoryBroker;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.promise.PromiseFactory;
import org.osgi.util.pushstream.PushEvent;
import org.osgi.util.pushstream.PushEventConsumer;
import org.osgi.util.pushstream.PushEventSource;
import org.osgi.util.pushstream.PushStream;
import org.osgi.util.pushstream.PushStreamProvider;
import org.osgi.util.pushstream.PushbackPolicyOption;

/**
 * The protocol-neutral part of a messaging instance: one connection, owned and reconnected by the
 * instance, the subscriptions as state of the instance (restored after every reconnect),
 * connection events, acknowledgement, reply-to, the reply-to whiteboard, CloudEvents and the
 * service registrations.
 * <p>
 * A protocol implements the {@code do*} methods. Contract:
 * <ul>
 * <li>{@link #doConnect(long)} creates a fresh connection within the timeout; driver-side
 * automatic reconnect must be off — the instance is the only reconnect owner.</li>
 * <li>{@link #doDisconnect()} releases every resource of the connection; it is called before each
 * reconnect attempt and on stop, and must tolerate a broken or missing connection.</li>
 * <li>The protocol calls {@link #connectionLost(Throwable)} when the connection breaks.</li>
 * <li>{@link #isLinkUp()} tells whether the connection still stands. A subscribe that fails on a
 * standing connection is refused for good; one that fails on a broken connection is restored by
 * the next connect attempt.</li>
 * <li>{@link #doSubscribe(SubscriptionHandle)} makes one subscription on the broker; received
 * messages go to {@link SubscriptionHandle#deliver(SimpleMessageContext, byte[], Acknowledger)}.</li>
 * </ul>
 * Threads: one scheduler thread for connect and timeouts, {@code workerThreads} that deliver
 * messages and run handlers, and one thread, started on demand, for promise callbacks and
 * connection events; all are released on {@link #stop()}.
 */
public abstract class AbstractMessagingInstance {

	private static final Logger LOG = Logger.getLogger(AbstractMessagingInstance.class.getName());

	/**
	 * What the structured CloudEvents envelope carries for any protocol: content type, headers as
	 * extensions, correlation and reply-to, and with them reply-to as a whole.
	 */
	static final List<String> STRUCTURED_ENVELOPE_FEATURES = List.of(FEATURE_CONTENT_TYPE, FEATURE_HEADERS,
			FEATURE_REPLY_TO, FEATURE_REPLY_TO_MANY, FEATURE_REPLY_TO_SUBSCRIPTION, FEATURE_GENERATE_CORRELATION_ID,
			FEATURE_GENERATE_REPLY_CHANNEL);

	/** The provider name of this implementation. */
	public static final String PROVIDER = "gecko";

	private final String protocol;
	protected final MessagingConfiguration config;
	/** The TLS scheme and stores of the connection, read when the instance is created. */
	protected final TlsSettings tls;
	protected final Features features;
	private final ScheduledThreadPoolExecutor scheduler;
	private final ExecutorService workers;
	/**
	 * Promise callbacks and connection events: one thread, started on demand, apart from the
	 * workers, so that handlers blocking the workers never hold back what releases them.
	 */
	private final ThreadPoolExecutor callbacks;
	/** The connect attempts: one thread, started on demand, apart from the scheduler and its timers. */
	private final ThreadPoolExecutor connector;
	/** The one thread of {@link #callbacks} at this time. */
	private volatile Thread callbackThread;
	private final SerialExecutor events;
	protected final PromiseFactory promises;
	private final PushStreamProvider pushStreams = new PushStreamProvider();
	private final MessageContext defaultContext;
	/** How messages go on the wire, chosen in {@link #prepare()}. */
	private volatile CloudEventBinding cloudEvents = CloudEventBinding.NONE;
	/** Held for writing while one connection is replaced by the next, for reading by who subscribes. */
	private final ReentrantReadWriteLock connecting = new ReentrantReadWriteLock();
	/** Counts the connections made: a subscription is made once on each. Written under stateLock. */
	private volatile long connection;
	/** The send window: every message handed to the protocol is counted there. */
	private final SendWindow sendWindow;

	/** A message checked for publishing. */
	private record Checked(SimpleMessageContext context, ByteBuffer payload) {
	}

	private final AtomicLong streamPublishFailures = new AtomicLong();
	/** Single publishes waiting for the connection, {@code publishAwaitConnection}. */
	private final PublishWait publishWait;
	/** Stream publishes waiting for the connection wait on it, {@code streamPublishAwaitConnection}. */
	private final Signal connectedSignal = new Signal();
	private final CloudEventBinding.Wire wire = this::publishOnWire;

	private final ReconnectBackoff backoff;
	private final Object stateLock = new Object();
	private volatile ConnectionState state = ConnectionState.CONNECTING;
	/**
	 * Connected and the subscriptions restored: what waited for the connection may go out. Set
	 * after the restore, cleared whenever the state leaves {@code CONNECTED}.
	 */
	private volatile boolean ready;
	/**
	 * The state before {@code CONNECTED} while the subscriptions are restored and nobody was told
	 * about the connection yet, else {@code null}; under stateLock.
	 */
	private volatile ConnectionState unannounced;
	private boolean everConnected;
	private boolean stopped;
	private int attempt;
	/** Messages that could not be decoded. */
	private final AtomicLong undecodable = new AtomicLong();
	/** Connect attempts that failed in a row, and connections that did not hold; guarded by stateLock. */
	private int failedInARow;
	/** When the current connection was made, {@link System#nanoTime()}; under stateLock. */
	private long connectedAt;
	private long reconnects;
	private ScheduledFuture<?> pendingConnect;

	private final Set<SubscriptionHandle> subscriptions = ConcurrentHashMap.newKeySet();
	private final List<ConnectionListener> listeners = new CopyOnWriteArrayList<>();

	private final ReplyToSupport replyTo;
	/** The services of the instance, {@code null} standalone. */
	private volatile OsgiBinding osgi;

	/**
	 * Creates the instance.
	 *
	 * @param protocol the protocol name, e.g. {@code mqtt}
	 * @param config the configuration
	 * @param features the features this instance supports with this configuration
	 */
	protected AbstractMessagingInstance(String protocol, MessagingConfiguration config, Collection<String> features) {
		this(protocol, config, features, List.of());
	}

	/**
	 * Creates the instance of a protocol that cannot offer everything the CloudEvents envelope
	 * would add, such as a publish-only one that can never receive a reply.
	 *
	 * @param protocol the protocol name, e.g. {@code sse}
	 * @param config the configuration
	 * @param features the features this instance supports with this configuration
	 * @param withheld features never announced, even when the envelope would carry them
	 */
	protected AbstractMessagingInstance(String protocol, MessagingConfiguration config, Collection<String> features,
			Collection<String> withheld) {
		this.protocol = requireNonNull(protocol);
		this.config = requireNonNull(config);
		// before any thread exists: a store that cannot be read fails the instance here
		this.tls = TlsSettings.of(config);
		this.backoff = ReconnectBackoff.of(config);
		Set<String> f = new LinkedHashSet<>(features);
		if (config.cloudEvents()) {
			f.add(FEATURE_CLOUD_EVENTS);
		}
		if (CloudEventConstants.MODE_STRUCTURED.equals(config.cloudEventsMode())) {
			// the envelope carries these whatever the protocol has itself
			f.addAll(STRUCTURED_ENVELOPE_FEATURES);
		}
		if (!f.contains(FEATURE_ORDERED)) {
			// a stream of responses is its order; none is made up for a protocol that keeps none
			f.remove(FEATURE_REPLY_TO_MANY);
		}
		if (f.containsAll(List.of(FEATURE_ORDERED, FEATURE_REPLY_TO, FEATURE_REPLY_TO_SUBSCRIPTION, FEATURE_HEADERS,
				FEATURE_GENERATE_REPLY_CHANNEL))) {
			// sessions are built of these: generated channels, correlation and control headers
			f.add(FEATURE_REPLY_TO_SESSION);
		}
		f.removeAll(withheld);
		this.features = new Features(f);
		String name = config.name();
		this.scheduler = new ScheduledThreadPoolExecutor(1, threads("msg-" + name + "-scheduler"));
		this.scheduler.setRemoveOnCancelPolicy(true);
		// as the other threads: gone when there is nothing to wait for
		this.scheduler.setKeepAliveTime(30, TimeUnit.SECONDS);
		this.scheduler.allowCoreThreadTimeOut(true);
		this.scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
		// one attempt after the other, on a thread that is there only while the instance connects
		this.connector = new ThreadPoolExecutor(0, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
				threads("msg-" + name + "-connect"));
		if (config.virtualWorkers()) {
			// a virtual thread per task: a handler that blocks holds back no other; the buffers and
			// the in-flight limits of the handlers bound the tasks
			this.workers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("msg-" + name + "-worker-", 1).factory());
		} else {
			int n = config.workerThreads();
			ThreadPoolExecutor pool = new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
					threads("msg-" + name + "-worker"));
			pool.allowCoreThreadTimeOut(true);
			this.workers = pool;
		}
		ThreadFactory callbackThreads = threads("msg-" + name + "-callbacks");
		this.callbacks = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
			Thread t = callbackThreads.newThread(r);
			callbackThread = t;
			return t;
		});
		this.callbacks.allowCoreThreadTimeOut(true);
		this.events = new SerialExecutor(callbacks);
		this.promises = new PromiseFactory(callbacks, scheduler);
		this.defaultContext = config.defaultContext();
		this.replyTo = new ReplyToSupport(this);
		this.publishWait = new PublishWait(this, config);
		this.sendWindow = new SendWindow(config.name(), this::protocolSendWindow, () -> (int) Math.min(Integer.MAX_VALUE,
				Math.max(1, config.number("publishWindow", 100))), publishWait.maxMessages(), publishWait.maxBytes(), promises,
				this::handOver, () -> {
					if (publishWait.enabled() && publishWait.hasWaiting()) {
						publishWait.send();
					}
				});
	}

	private static ThreadFactory threads(String prefix) {
		AtomicInteger count = new AtomicInteger();
		return r -> {
			Thread t = new Thread(r, prefix + "-" + count.incrementAndGet());
			t.setDaemon(true);
			return t;
		};
	}

	// ------------------------------------------------------------------ protocol SPI

	/**
	 * Creates a fresh connection.
	 *
	 * @param timeoutMillis the time the attempt may take, including the protocol handshake
	 * @return {@code true} if the broker resumed a previous session
	 * @throws Exception if the attempt failed or timed out
	 */
	protected abstract boolean doConnect(long timeoutMillis) throws Exception;

	/**
	 * Releases the connection and all its resources. Must not throw.
	 */
	protected abstract void doDisconnect();

	/**
	 * Publishes a message. Called only while connected.
	 *
	 * @param context the context to publish with; channel set, features checked; in binary
	 *            CloudEvents mode its headers already carry the attributes
	 * @param payload the payload
	 * @return a promise resolved when the message is handed over
	 * @throws Exception if publishing failed at once
	 */
	protected abstract Promise<Void> doPublish(SimpleMessageContext context, ByteBuffer payload) throws Exception;

	/**
	 * Makes the subscription on the broker. Called while connected, on subscribe and after every
	 * reconnect.
	 *
	 * @param handle the subscription
	 * @throws Exception if the broker refused it
	 */
	protected abstract void doSubscribe(SubscriptionHandle handle) throws Exception;

	/**
	 * Ends the subscription on the broker. Must not throw.
	 *
	 * @param handle the subscription
	 */
	protected abstract void doUnsubscribe(SubscriptionHandle handle);

	/**
	 * Releases what the protocol holds beyond a connection, such as a client shared by all
	 * connections. Called once on {@link #stop()}, after the last {@link #doDisconnect()}. Must
	 * not throw.
	 */
	protected void doClose() {
		// nothing beyond the connection by default
	}

	/**
	 * Returns whether a connect failure ends the reconnect cycle — only authentication and
	 * authorisation failures should.
	 *
	 * @param failure the failure
	 * @return {@code true} to give up
	 */
	protected boolean isFatal(Throwable failure) {
		return false;
	}

	/**
	 * Returns whether the connection to the broker still stands. Asked after a subscribe failed
	 * while restoring the subscriptions: on a standing connection the broker refused the
	 * subscription and it ends, on a broken one it stays and the next connect attempt restores it.
	 *
	 * @return {@code true} if the connection is up
	 */
	protected abstract boolean isLinkUp();

	/**
	 * Returns the header prefix of the protocol's CloudEvents binary binding.
	 *
	 * @return the prefix
	 * @throws FeatureNotSupportedException if the protocol has no binary mode
	 */
	protected String cloudEventHeaderPrefix() {
		throw new FeatureNotSupportedException(FEATURE_CLOUD_EVENTS, protocol + " has no CloudEvents binary mode");
	}

	/** Schemes that carry credentials in clear text. */
	private static final Set<String> PLAINTEXT_SCHEMES = Set.of("tcp", "mqtt", "ws", "amqp");

	/** Credentials over a plaintext scheme are allowed, but said once. */
	private void warnPlaintextCredentials() {
		String uri = config.uri();
		int colon = uri == null ? -1 : uri.indexOf("://");
		boolean credentials = config.username() != null || config.password() != null
				|| (colon > 0 && config.displayUri().length() < uri.length());
		if (credentials && colon > 0 && PLAINTEXT_SCHEMES.contains(uri.substring(0, colon).toLowerCase(Locale.ROOT))) {
			LOG.warning(() -> "Messaging instance " + config.name() + " sends credentials unencrypted to "
					+ config.displayUri() + "; use a TLS scheme");
		}
	}

	/**
	 * Chooses the CloudEvents binding once, before the instance announces anything; refuses the
	 * binary mode on a protocol without headers, otherwise every message would fail.
	 */
	private void prepare() {
		cloudEvents = CloudEventBinding.of(config, this::cloudEventHeaderPrefix);
		warnPlaintextCredentials();
	}

	/**
	 * Checks what the protocol cannot do beyond the announced features, such as a quality of
	 * service above its maximum, before anything is sent or subscribed. Called after the feature
	 * check, for every publish and subscribe.
	 *
	 * @param context the context of the publish or subscription
	 * @param publish {@code true} for a publish, {@code false} for a subscription
	 * @throws FeatureNotSupportedException if the protocol cannot do what the context asks
	 */
	protected void checkContext(MessageContext context, boolean publish) {
		// nothing beyond the features by default
	}

	/**
	 * Returns whether the protocol creates every channel on first use, so that it cannot keep to
	 * {@code autoCreate=false} ("do not create, fail if missing"). Such an instance refuses an
	 * explicit {@code autoCreate=false} instead of ignoring it.
	 *
	 * @return {@code true} for protocols without channel management, such as MQTT
	 */
	protected boolean createsChannelsImplicitly() {
		return false;
	}

	void checkProtocol(MessageContext context, boolean publish) {
		if (createsChannelsImplicitly()
				&& Boolean.FALSE.equals(Extensions.bool(context.getExtensions().get(EXTENSION_AUTO_CREATE)))) {
			throw new FeatureNotSupportedException(FEATURE_AUTO_CREATE,
					protocol + " creates channels on first use and cannot refuse to create one");
		}
		checkContext(context, publish);
	}

	/**
	 * Returns the default queue policy of subscription buffers.
	 *
	 * @return {@code BLOCK}, {@code DISCARD_OLDEST} or {@code FAIL}
	 */
	protected String defaultQueuePolicy() {
		return "BLOCK";
	}

	/**
	 * Hands a message to the protocol as it goes on the wire. The limit of the protocol is checked
	 * here once more: a structured CloudEvent is larger than the payload checked at the publish, by
	 * its attributes and, for binary data, by a third. Sent, the receiver dropped it or closed the
	 * connection, and the publisher was told nothing.
	 */
	private Promise<Void> publishOnWire(SimpleMessageContext context, ByteBuffer payload) throws Exception {
		long max = maxMessageSize();
		if (max > 0 && payload.remaining() > max) {
			throw new MessagingException("The message of " + payload.remaining() + " bytes as it goes on the wire exceeds the limit of " + max);
		}
		return doPublish(context, payload);
	}

	/**
	 * Returns the largest payload, {@code 0} if unlimited.
	 *
	 * @return the limit in bytes
	 */
	protected long maxMessageSize() {
		return 0;
	}

	/**
	 * Returns the receive window the client sets: the unacknowledged messages the broker sends at
	 * most, per connection (MQTT 5 {@code receiveMaximum}) or per subscription without buffer of
	 * its own (AMQP {@code prefetch}). Bindings compute it with {@link #receiveWindow(String, int)}.
	 *
	 * @return the window, {@code 0} if the client sets none
	 */
	protected int receiveWindow() {
		return 0;
	}

	/**
	 * Returns whether the protocol sets the receive window per subscription, so that it follows the
	 * buffer of each subscription; otherwise it is one for the connection.
	 *
	 * @return {@code true} for a window per subscription
	 */
	protected boolean receiveWindowPerSubscription() {
		return false;
	}

	/**
	 * Returns a configured receive window, lowered to {@code bufferSize}: the broker then stops
	 * sending before a buffer fills, and a full {@code BLOCK} buffer never holds the protocol's
	 * thread (§8). Logged once when lowered. When the window of messages of the largest size
	 * exceeds {@code bufferBytes}: a window that is not configured follows a configured {@code bufferBytes}
	 * ({@code bufferBytes / maxMessageSize}, at least 1); otherwise the window stays, warned about
	 * if it or {@code maxMessageSize} is configured; the defaults stay as they are.
	 *
	 * @param key the configuration key of the window
	 * @param defaultValue its default
	 * @return the window to set
	 */
	protected final int receiveWindow(String key, int defaultValue) {
		long configured = Math.max(1, config.number(key, defaultValue));
		int window = (int) Math.min(configured, config.bufferSize());
		if (window < configured) {
			LOG.info(() -> config.name() + ": " + key + " " + configured + " lowered to bufferSize " + window
					+ ", so that the broker stops sending before a buffer is full");
		}
		long max = maxMessageSize();
		if (max > 0 && window * max > config.bufferBytes()) {
			Map<String, Object> raw = config.raw();
			boolean chosen = raw.containsKey(key) || raw.containsKey("maxMessageSize");
			if (!raw.containsKey(key) && raw.containsKey("bufferBytes")) {
				// the bytes are bounded on purpose and the window is not chosen: it follows
				// them, as it follows bufferSize, so that the broker stops before a buffer is
				// full by its bytes. Not for a maxMessageSize alone: that is an upper bound as
				// a rule, and a window for the largest message would slow down the usual ones
				int fitted = (int) Math.max(1, Math.min(window, config.bufferBytes() / max));
				LOG.info(() -> config.name() + ": " + key + " " + window + " lowered to " + fitted + ", the messages of up to " + max
						+ " bytes that fit into bufferBytes " + config.bufferBytes() + "; set " + key + " to choose another window");
				return fitted;
			}
			LOG.log(chosen ? Level.WARNING : Level.FINE, () -> config.name() + ": " + key + " " + window + " messages of up to "
					+ max + " bytes exceed bufferBytes " + config.bufferBytes()
					+ ": large messages can fill a buffer before the broker stops sending, the queue policy then applies");
		}
		return window;
	}

	/**
	 * Returns the receive window that applies to a subscription.
	 *
	 * @param h the subscription
	 * @return the window, {@code 0} if the client sets none
	 */
	protected final int receiveWindow(SubscriptionHandle h) {
		int window = receiveWindow();
		SubscriptionBuffer buffer = h.sink().buffer();
		return window > 0 && receiveWindowPerSubscription() && buffer != null ? Math.min(window, buffer.size()) : window;
	}

	/**
	 * Warns when a buffer is smaller than the receive window that applies to it and would block
	 * or fail when full: the window cannot follow it (one per connection, or a shared reply
	 * channel).
	 *
	 * @param buffer the buffer
	 * @param window the window that applies
	 * @param what what the buffer belongs to
	 * @param level the level of the message
	 */
	void checkWindow(SubscriptionBuffer buffer, int window, String what, Level level) {
		if (window > buffer.size() && !buffer.dropsWhenFull()) {
			LOG.log(level, () -> config.name() + ": the buffer of " + what + " (" + buffer.size()
					+ ") is smaller than the receive window (" + window + "): when it is full, it holds up delivery of the connection");
		}
	}

	/**
	 * Creates the name of a generated reply channel.
	 *
	 * @return the channel name
	 */
	protected String createReplyChannel() {
		return config.replyChannelPrefix(DEFAULT_REPLY_CHANNEL_PREFIX + config.clientId()) + "/" + UUID.randomUUID();
	}

	/**
	 * Tells whether a subscription to one channel receives what is published to another, by the
	 * matching rules of the protocol (§4.2). Reply-to uses it to refuse settings that would feed
	 * back. The default matches MQTT-style: separator {@code /}, {@code +} one level, {@code #} the
	 * rest; without wildcards it is equality.
	 *
	 * @param subscription the channel subscribed to, may contain wildcards
	 * @param channel the channel published to
	 * @return {@code true} if the subscription receives messages published to the channel
	 */
	protected boolean channelMatches(String subscription, String channel) {
		return InMemoryBroker.matches(subscription, channel);
	}

	/**
	 * Returns the context to subscribe to a reply channel with.
	 *
	 * @param channel the reply channel
	 * @return the context
	 */
	protected SimpleMessageContext replySubscriptionContext(String channel) {
		return new SimpleMessageContextBuilder().channel(channel).buildSimple();
	}

	/**
	 * Prepares the builder of a response: channel and correlation id of the request. A protocol
	 * may add its own addressing; all bindings here answer on the reply channel as it is.
	 *
	 * @param builder the response builder
	 * @param request the request context
	 * @param replyChannel the channel to answer to
	 */
	protected void configureResponse(MessageContextBuilder builder, MessageContext request, String replyChannel) {
		builder.channel(replyChannel);
		if (request.getCorrelationId() != null) {
			builder.correlationId(request.getCorrelationId());
		}
	}

	// ------------------------------------------------------------------ lifecycle

	/**
	 * Registers the services and starts connecting.
	 *
	 * @param context the bundle context to register with
	 */
	public void start(BundleContext context) {
		prepare();
		OsgiBinding binding = new OsgiBinding(this, context);
		osgi = binding;
		binding.open();
		synchronized (stateLock) {
			pendingConnect = scheduler.schedule(this::startConnectAttempt, 0, TimeUnit.MILLISECONDS);
		}
	}

	/**
	 * Adds a listener directly, without the whiteboard. For use outside a framework.
	 *
	 * @param listener the listener; told the current state at once
	 */
	public void addConnectionListener(ConnectionListener listener) {
		synchronized (stateLock) {
			// with the state: the listener hears every change after the state it is told here
			listeners.add(listener);
			// while the subscriptions are restored the connection is not announced yet, and may never be
			ConnectionEvent current = new ConnectionEvent(config.name(), null, getConnectionState(), false, false,
					System.currentTimeMillis(), null);
			events.execute(() -> notifyListener(listener, current));
		}
	}

	/**
	 * Removes a listener.
	 *
	 * @param listener the listener
	 */
	public void removeConnectionListener(ConnectionListener listener) {
		listeners.remove(listener);
	}

	/**
	 * Starts connecting without registering services. For use outside a framework.
	 */
	public void startStandalone() {
		prepare();
		synchronized (stateLock) {
			pendingConnect = scheduler.schedule(this::startConnectAttempt, 0, TimeUnit.MILLISECONDS);
		}
	}

	/**
	 * Unregisters the services, ends all subscriptions, closes the connection and releases all
	 * threads.
	 */
	public final void stop() {
		synchronized (stateLock) {
			if (stopped) {
				return;
			}
			stopped = true;
			if (pendingConnect != null) {
				pendingConnect.cancel(false);
			}
		}
		OsgiBinding binding = osgi;
		if (binding != null) {
			try {
				binding.closeWhiteboard();
			} catch (RuntimeException e) {
				LOG.log(Level.FINE, "Closing the reply-to whiteboard failed", e);
			}
		}
		leaveInternal();
		leaveQueues();
		setState(ConnectionState.CLOSED, false, false, null);
		publishWait.failAll("is stopped");
		sendWindow.failAll("is stopped");
		signalConnected();
		if (binding != null) {
			binding.unregister();
		}
		replyTo.close();
		for (SubscriptionHandle h : new ArrayList<>(subscriptions)) {
			closeSubscription(h, null);
		}
		try {
			doDisconnect();
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "Disconnect failed", e);
		}
		state = ConnectionState.CLOSED;
		try {
			doClose();
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "Closing the protocol failed", e);
		}
		if (binding != null) {
			binding.closeListeners();
		}
		scheduler.shutdownNow();
		connector.shutdownNow();
		shutdown(workers);
		shutdown(callbacks);
	}

	/**
	 * Ends the subscriptions of the instance itself while the connection still stands, so that
	 * they are taken off the broker: reply channels are generated anew with each start, and a
	 * session the broker keeps would collect one more with each restart. The subscriptions of the
	 * application are not unsubscribed: they are what such a session is kept for.
	 */
	private void leaveInternal() {
		replyTo.close();
		if (state != ConnectionState.CONNECTED) {
			return;
		}
		for (SubscriptionHandle h : new ArrayList<>(subscriptions)) {
			if (h.isInternal()) {
				closeSubscription(h, null);
			}
		}
	}

	/**
	 * Ends the queue subscriptions while the connection still stands: what they hold and the
	 * application never saw goes back to the queues, which a protocol can only do connected.
	 * Waits, bounded, for the copies a protocol publishes for that.
	 */
	private void leaveQueues() {
		if (state != ConnectionState.CONNECTED) {
			return;
		}
		boolean left = false;
		for (SubscriptionHandle h : new ArrayList<>(subscriptions)) {
			if (h.isQueue()) {
				closeSubscription(h, null);
				left = true;
			}
		}
		if (!left) {
			return;
		}
		long start = System.nanoTime();
		long end = start + TimeUnit.MILLISECONDS.toNanos(Math.min(config.connectTimeout(), LEAVE_QUEUES_MILLIS));
		long quiet = TimeUnit.MILLISECONDS.toNanos(LEAVE_QUEUES_QUIET_MILLIS);
		synchronized (givenBack) {
			try {
				// until no copy is on its way and none was begun for a while: what the broker had
				// sent before it learned of the end still comes in, one message after the other
				for (long now = start; now < end; now = System.nanoTime()) {
					long wait = end - now;
					if (givenBack[0] == 0) {
						long since = now - Math.max(start, lastGivenBack);
						if (since >= quiet) {
							break;
						}
						wait = Math.min(wait, quiet - since);
					}
					givenBack.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(wait)));
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private static void shutdown(ExecutorService executor) {
		executor.shutdown();
		try {
			if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * @param reference a service that may name a messaging target
	 * @return {@code true} if it has no target or its target matches this instance
	 */
	boolean targets(ServiceReference<?> reference) {
		OsgiBinding binding = osgi;
		return binding == null || binding.targets(reference);
	}

	/** @return the protocol name */
	String protocol() {
		return protocol;
	}

	// ------------------------------------------------------------------ connection

	/**
	 * On the scheduler: hands the attempt to the thread of the connects. An attempt takes up to
	 * {@code connectTimeout} and then restores every subscription; on the scheduler the reply
	 * timeouts, the expiry of waiting publishes, session leases and pings would run late by that.
	 */
	private void startConnectAttempt() {
		try {
			connector.execute(this::connectAttempt);
		} catch (RejectedExecutionException e) {
			// stopped
		}
	}

	private void connectAttempt() {
		synchronized (stateLock) {
			if (stopped) {
				return;
			}
			pendingConnect = null;
		}
		boolean sessionPresent;
		boolean reconnect;
		ConnectionState previous;
		Throwable failed = null;
		// No subscription is made on the broker while one connection is replaced by the next:
		// it would not be known which of the two it was made on. What is added meanwhile is
		// restored below.
		connecting.writeLock().lock();
		try {
			try {
				safeDisconnect();
				sessionPresent = doConnect(config.connectTimeout());
			} catch (Throwable t) {
				safeDisconnect();
				failed = t;
				sessionPresent = false;
			}
			synchronized (stateLock) {
				if (failed == null && stopped) {
					safeDisconnect();
					return;
				}
				previous = state;
				reconnect = everConnected;
				if (failed == null) {
					connectedAt = System.nanoTime();
					everConnected = true;
					if (reconnect) {
						reconnects++;
					}
					state = ConnectionState.CONNECTED;
					connection++;
					unannounced = previous;
				}
			}
		} finally {
			connecting.writeLock().unlock();
		}
		if (failed != null) {
			if (isFatal(failed)) {
				giveUp(failed);
				return;
			}
			LOG.log(Level.FINE, "Connect attempt of " + config.name() + " failed", failed);
			synchronized (stateLock) {
				failedInARow++;
			}
			scheduleReconnect(failed);
			return;
		}
		// restore before telling anyone: a listener that re-synchronises on a reconnect must
		// find the subscriptions in place
		for (SubscriptionHandle h : new ArrayList<>(subscriptions)) {
			if (h.isClosed()) {
				continue;
			}
			try {
				connecting.readLock().lock();
				try {
					subscribeOnce(h);
				} finally {
					connecting.readLock().unlock();
				}
			} catch (Exception e) {
				if (state != ConnectionState.CONNECTED || !linkUp()) {
					// lost again: the subscriptions stay, the next attempt restores them
					// the protocol may report the loss later (then ignored) or never
					LOG.log(Level.FINE, () -> "Connection lost while restoring " + h + ": " + e);
					connectionLost(e);
					return;
				}
				// refused on a standing connection: the broker will refuse it again
				LOG.log(Level.WARNING, "Could not restore " + h, e);
				closeSubscription(h, e);
			}
		}
		synchronized (stateLock) {
			if (state != ConnectionState.CONNECTED) {
				return; // lost while restoring, never announced; the next attempt restores
			}
			ready = true;
			unannounced = null;
			// CONNECTING on the first connect, DISCONNECTED on a reconnect
			fire(previous, ConnectionState.CONNECTED, reconnect, sessionPresent, null);
		}
		signalConnected();
		// what waited for the connection goes out before anything published later
		publishWait.send();
		// a protocol reports a loss once, and one reported before the state was CONNECTED was
		// ignored: without this look nothing would ever notice it
		if (!linkUp()) {
			connectionLost(new MessagingException("The connection of " + config.name() + " was lost right after it was made"));
		}
	}

	/**
	 * The subscriptions of the instance that are not closed, made on the broker or not yet. For a
	 * protocol whose broker sends before the subscriptions of a resumed session are restored.
	 *
	 * @return a snapshot
	 */
	protected final List<SubscriptionHandle> openSubscriptions() {
		List<SubscriptionHandle> open = new ArrayList<>();
		for (SubscriptionHandle h : subscriptions) {
			if (!h.isClosed()) {
				open.add(h);
			}
		}
		return open;
	}

	private void safeDisconnect() {
		try {
			doDisconnect();
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "Disconnect failed", e);
		}
	}

	private void scheduleReconnect(Throwable cause) {
		synchronized (stateLock) {
			if (stopped || pendingConnect != null) {
				return;
			}
			if (!backoff.exhausted(failedInARow)) {
				long delay = backoff.delay(attempt, ThreadLocalRandom.current().nextDouble());
				attempt++;
				pendingConnect = scheduler.schedule(this::startConnectAttempt, delay, TimeUnit.MILLISECONDS);
				return;
			}
		}
		giveUp(new MessagingException("Messaging instance " + config.name() + " gave up after " + backoff.maxAttempts()
				+ " attempts in a row that failed or whose connection did not hold for reconnectStableAfter (reconnectMaxAttempts)", cause));
	}

	/**
	 * Ends the reconnect cycle for good: the instance is {@code CLOSED}, what waits for the
	 * connection fails and every subscription ends with the cause.
	 */
	private void giveUp(Throwable cause) {
		LOG.log(Level.SEVERE, "Messaging instance " + config.name() + " gives up connecting", cause);
		safeDisconnect();
		setState(ConnectionState.CLOSED, false, false, cause);
		publishWait.failAll("gave up connecting: " + cause);
		sendWindow.failAll("gave up connecting: " + cause);
		signalConnected();
		for (SubscriptionHandle h : new ArrayList<>(subscriptions)) {
			closeSubscription(h, cause);
		}
	}

	/** {@link #isLinkUp()}, a failing check counting as down. */
	private boolean linkUp() {
		try {
			return isLinkUp();
		} catch (RuntimeException e) {
			return false;
		}
	}

	/**
	 * The protocol lost the connection. Starts the reconnect cycle.
	 *
	 * @param cause the cause, or {@code null}
	 */
	protected final void connectionLost(Throwable cause) {
		ConnectionState back;
		synchronized (stateLock) {
			if (stopped || state != ConnectionState.CONNECTED) {
				return;
			}
			// lost while restoring: nobody was told about the connection, the state goes back silently
			back = unannounced;
			unannounced = null;
			state = back != null ? back : ConnectionState.DISCONNECTED;
			ready = false;
			if (back == null) {
				fire(ConnectionState.CONNECTED, ConnectionState.DISCONNECTED, false, false, cause);
			}
		}
		for (SubscriptionHandle h : subscriptions) {
			h.setConnected(false);
		}
		synchronized (stateLock) {
			// the backoff starts over only after a connection that held; one that drops at once
			// (a client id taken over, a broker refusing after the handshake) keeps backing off
			if (System.nanoTime() - connectedAt >= TimeUnit.MILLISECONDS.toNanos(config.reconnectStableAfter())) {
				attempt = 0;
				failedInARow = 0;
			} else {
				failedInARow++;
			}
		}
		scheduleReconnect(cause);
	}

	/** Wakes the stream publishes waiting for the connection. */
	private void signalConnected() {
		connectedSignal.signal();
	}

	/**
	 * Waits until the instance is connected ({@code streamPublishAwaitConnection}).
	 *
	 * @return {@code false} if the instance is closed and never connects again
	 * @throws InterruptedException if interrupted
	 */
	boolean awaitConnected() throws InterruptedException {
		while (true) {
			long seen = connectedSignal.seen();
			if (ready) {
				return true;
			}
			if (state == ConnectionState.CLOSED || isStopped()) {
				return false;
			}
			connectedSignal.await(seen, 100);
		}
	}

	/** @return whether the instance is connected and its subscriptions are restored */
	boolean isConnected() {
		return ready;
	}

	private void setState(ConnectionState newState, boolean reconnect, boolean sessionPresent, Throwable cause) {
		ConnectionState old;
		synchronized (stateLock) {
			// what the listeners were told last
			old = unannounced != null ? unannounced : state;
			unannounced = null;
			boolean same = old == newState;
			state = newState;
			ready = false;
			if (same) {
				return;
			}
			fire(old, newState, reconnect, sessionPresent, cause);
		}
	}

	/**
	 * Hands an event to the listeners. Called under stateLock, with the change of the state: the
	 * events are queued in the order of the changes, and the last one told is the state. The
	 * listeners run later, on the thread of the callbacks.
	 */
	private void fire(ConnectionState previous, ConnectionState now, boolean reconnect, boolean sessionPresent, Throwable cause) {
		ConnectionEvent e = new ConnectionEvent(config.name(), previous, now, reconnect, sessionPresent, System.currentTimeMillis(), cause);
		LOG.fine(() -> "Messaging instance " + config.name() + ": " + previous + " -> " + now + (reconnect ? " (reconnect)" : ""));
		for (ConnectionListener l : listeners) {
			events.execute(() -> notifyListener(l, e));
		}
	}

	private static void notifyListener(ConnectionListener l, ConnectionEvent e) {
		try {
			l.connectionChanged(e);
		} catch (RuntimeException | Error ex) {
			// an Error too (a class of the listener not found): the other listeners still hear
			LOG.log(Level.WARNING, "A connection listener failed", ex);
		}
	}

	/** @return the current connection state */
	public ConnectionState getConnectionState() {
		// connected, but the subscriptions are not restored and nobody was told yet: if the
		// connection is lost meanwhile the state goes back without an event
		ConnectionState before = unannounced;
		return before != null ? before : state;
	}

	/** @return the instance name */
	public String getName() {
		return config.name();
	}

	/** @return the features */
	public Features getFeatures() {
		return features;
	}

	/** @return the configuration */
	public MessagingConfiguration getConfiguration() {
		return config;
	}

	/** @return the promise factory of this instance */
	public PromiseFactory promises() {
		return promises;
	}

	/** @return the scheduler of this instance */
	protected ScheduledThreadPoolExecutor scheduler() {
		return scheduler;
	}

	/** @return the executor running delivery and handlers */
	protected ExecutorService workers() {
		return workers;
	}

	/** @return a new builder of this instance */
	public MessageContextBuilder newBuilder() {
		return new SimpleMessageContextBuilder(features.asSet());
	}

	// ------------------------------------------------------------------ publish

	/**
	 * Publishes a message.
	 *
	 * @param message the message, only its payload is used
	 * @param context the context
	 * @return the promise of the hand-over
	 */
	public Promise<Void> publish(Message message, MessageContext context) {
		return publish(message, context, Room.NONE, null);
	}

	/**
	 * Publishes a message that is of use for a time only, as a request is until its reply timeout:
	 * should it wait, for the connection or for room in the send window, and not be wanted any
	 * more when it could go out, it fails instead of going out.
	 *
	 * @param message the message
	 * @param context the context
	 * @param wanted whether the message is still wanted
	 * @return the promise of the hand-over
	 */
	Promise<Void> publishWhile(Message message, MessageContext context, BooleanSupplier wanted) {
		return publish(message, context, Room.NONE, wanted);
	}

	/**
	 * Publishes a message of a stream, for which {@link #acquireSend()} took room in the send
	 * window. The room is given back when the promise resolves.
	 *
	 * @param message the message
	 * @param context the context
	 * @return the promise of the hand-over
	 */
	Promise<Void> publishAcquired(Message message, MessageContext context) {
		return publish(message, context, Room.STREAM, null);
	}

	private Promise<Void> publish(Message message, MessageContext context, Room held, BooleanSupplier wanted) {
		Checked checked;
		try {
			checked = check(message, context);
		} catch (Exception e) {
			sendWindow.release(held);
			return promises.failed(e);
		}
		return handOver(checked.context(), checked.payload(), held, wanted);
	}

	private Checked check(Message message, MessageContext context) {
		requireNonNull(message, "message");
		MessageContext ctx = context != null ? context : message.getContext();
		if (ctx == null) {
			ctx = defaultContext;
		}
		if (ctx == null || ctx.getChannel() == null) {
			ctx = mergeDefaultChannel(ctx);
		}
		features.checkPublish(ctx);
		checkProtocol(ctx, true);
		ByteBuffer payload = message.payload();
		long max = maxMessageSize();
		if (max > 0 && payload.remaining() > max) {
			throw new MessagingException("The payload of " + payload.remaining() + " bytes exceeds the limit of " + max);
		}
		return new Checked(SimpleMessageContextBuilder.toSimple(ctx), payload);
	}

	/**
	 * The one place that decides where a checked message goes and that accounts its room in the
	 * send window: room is held exactly while the protocol has the message. A message that waits
	 * for the connection gives its room back and takes room again when it goes out; a single
	 * publish takes room here if the protocol has a send window of its own, and waits for it,
	 * bounded, if there is none.
	 *
	 * @param context the context, checked
	 * @param payload the payload
	 * @param held the room the caller took for the message
	 * @param wanted whether the message is still wanted should it wait, {@code null} for always
	 * @return the promise of the hand-over
	 */
	private Promise<Void> handOver(SimpleMessageContext context, ByteBuffer payload, Room held, BooleanSupplier wanted) {
		Room room = held;
		try {
			// waiting is ready-based: a message must not overtake the restore of the subscriptions
			if (state != ConnectionState.CONNECTED || publishWait.enabled() && (!ready || publishWait.hasWaiting())) {
				// a message published later never overtakes one waiting for the connection
				if (publishWait.enabled() && state != ConnectionState.CLOSED) {
					Promise<Void> waiting = publishWait.offer(context, payload, wanted);
					// after the offer: what is handed over next queues behind this message
					room = Room.NONE;
					sendWindow.release(held);
					return waiting;
				}
				if (state != ConnectionState.CONNECTED) {
					throw new MessagingException("Messaging instance " + config.name() + " is not connected (" + state + ")");
				}
			}
			if (room == Room.NONE && sendWindow.limited()) {
				Promise<Void> waiting = sendWindow.acquireOrWait(context, payload, Room.SINGLE, wanted);
				if (waiting != null) {
					return waiting;
				}
				room = Room.SINGLE;
			}
			Room taken = room;
			Promise<Void> p = send(context, payload);
			if (taken != Room.NONE) {
				p.onResolve(() -> sendWindow.release(taken));
			}
			return p;
		} catch (Exception e) {
			sendWindow.release(room);
			return promises.failed(e);
		}
	}

	/**
	 * Encodes and hands a checked message to the protocol.
	 *
	 * @param context the context, checked
	 * @param payload the payload
	 * @return the promise of the hand-over
	 */
	Promise<Void> send(SimpleMessageContext context, ByteBuffer payload) {
		try {
			if (context instanceof AsReceived) {
				return publishOnWire(context, payload);
			}
			return cloudEvents.publish(context, payload, wire);
		} catch (Exception e) {
			return promises.failed(e);
		}
	}

	/** The copies of {@link #publishAgain} not yet confirmed; guarded by itself. */
	private final int[] givenBack = new int[1];
	/** How long a stop waits at most for what goes back to the queues. */
	private static final long LEAVE_QUEUES_MILLIS = 2000;
	/** How long no further message must have gone back before a stop goes on. */
	private static final long LEAVE_QUEUES_QUIET_MILLIS = 250;
	/** When the last copy of {@link #publishAgain} was begun, {@link System#nanoTime()}; guarded by givenBack. */
	private long lastGivenBack;

	/** The context of a message that goes out as it was received: it is encoded already. */
	private static final class AsReceived extends SimpleMessageContext {

		AsReceived(SimpleMessageContext received) {
			super(received, null);
		}

	}

	/**
	 * Publishes a received message again as it came, for a protocol that gives a message back to
	 * a queue by publishing it. The message takes room in the send window like every single
	 * publish and waits for it if need be, so that it neither exceeds what the broker accepts
	 * nor takes the room of a message the application sends. It does not wait for a connection.
	 *
	 * @param received the context as received, with what the protocol changes for the copy
	 * @param payload the payload as received
	 * @return the promise of the copy
	 */
	protected final Promise<Void> publishAgain(SimpleMessageContext received, byte[] payload) {
		if (state != ConnectionState.CONNECTED) {
			return promises.failed(new MessagingException("Messaging instance " + config.name() + " is not connected (" + state + ")"));
		}
		Promise<Void> copy;
		synchronized (givenBack) {
			givenBack[0]++;
			lastGivenBack = System.nanoTime();
		}
		try {
			copy = handOver(new AsReceived(received), ByteBuffer.wrap(payload), Room.NONE, null);
		} catch (RuntimeException e) {
			copy = promises.failed(e);
		}
		return copy.onResolve(() -> {
			synchronized (givenBack) {
				givenBack[0]--;
				givenBack.notifyAll();
			}
		});
	}

	/**
	 * Publishes every message of a stream in its order, with at most {@link #publishWindow()}
	 * messages not yet handed over.
	 *
	 * @param messages the messages
	 * @param context the context of every message, {@code null} for the context of each message
	 * @return the promise of the number of messages handed over
	 */
	public Promise<Long> publish(PushStream<? extends Message> messages, MessageContext context) {
		requireNonNull(messages, "messages");
		if (!List.of("stop", "continue").contains(streamFailures())) {
			messages.close();
			return promises.failed(new MessagingException("streamPublishFailures must be stop or continue, not " + streamFailures()));
		}
		StreamPublish publish = new StreamPublish(this, context, streamFailures(),
				config.bool("streamPublishAwaitConnection", false), promises.deferred(), messages::close);
		messages.forEachEvent(publish);
		return publish.promise();
	}

	/**
	 * Returns the messages the stream publishes of this instance may have outstanding together:
	 * the protocol's own limit ({@link #protocolSendWindow()}), at most {@code publishWindow}
	 * (default 100). Asked for every message, so that a new limit after a reconnect applies.
	 *
	 * @return the window
	 */
	final int publishWindow() {
		return (int) Math.max(1, Math.min(config.number("publishWindow", 100), protocolSendWindow()));
	}

	/**
	 * Returns how many messages the protocol takes not yet handed over before it refuses more:
	 * MQTT 5 the broker's receive maximum, MQTT 3.1.1 {@code maxInflight}.
	 *
	 * @return the limit, {@link Integer#MAX_VALUE} for none
	 */
	protected int protocolSendWindow() {
		return Integer.MAX_VALUE;
	}

	/** {@link #acquireSend()}: room was taken. */
	static final int ACQUIRED = 0;
	/** {@link #acquireSend()}: the instance stopped meanwhile. */
	static final int STOPPED = 1;
	/** {@link #acquireSend()}: the instance did not connect within {@code publishAwaitConnection}. */
	static final int NOT_CONNECTED = 2;
	/** {@link #acquireSend()}: there is no room, and the caller is the thread that would make it. */
	static final int ON_CALLBACKS = 3;

	/**
	 * Waits for room in the send window for a message of a stream publish. Streams go last: with
	 * {@code publishAwaitConnection} the stream waits for the connection, at most that long, and
	 * for the messages waiting for it; and it waits while messages wait for room.
	 *
	 * @return {@link #ACQUIRED}, {@link #STOPPED} or {@link #NOT_CONNECTED}
	 * @throws InterruptedException if interrupted
	 */
	int acquireSend() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(publishWait.timeout());
		if (Thread.currentThread() == callbackThread) {
			// in a promise callback or a connection listener of this instance: room is given
			// back and connections are announced on this very thread, waiting here never ends
			if (isStopped()) {
				return STOPPED;
			}
			return ready && !publishWait.hasWaiting() && sendWindow.tryAcquire(Room.STREAM) ? ACQUIRED : ON_CALLBACKS;
		}
		while (true) {
			if (isStopped()) {
				return STOPPED;
			}
			boolean behind = false;
			if (publishWait.enabled() && state != ConnectionState.CLOSED) {
				if (!ready) {
					if (System.nanoTime() - deadline >= 0) {
						return NOT_CONNECTED;
					}
					long seen = connectedSignal.seen();
					if (!ready && !isStopped()) {
						connectedSignal.await(seen, 100);
					}
					continue;
				}
				// asked outside the send lock: the waiting publishes take it under their own
				behind = publishWait.hasWaiting();
			}
			if (behind) {
				TimeUnit.MILLISECONDS.sleep(10);
			} else if (sendWindow.acquire(Room.STREAM, 100)) {
				return ACQUIRED;
			}
		}
	}

	/**
	 * Takes room in the send window without waiting, for a message that waited for the connection.
	 *
	 * @return {@code false} if the window is full
	 */
	boolean tryAcquireSend() {
		return sendWindow.tryAcquire(Room.STREAM);
	}

	/**
	 * Publishes a control message of the implementation within the send window. Streams may fill
	 * the window, and the protocol refuses a message beyond it: the control message then waits, on
	 * no thread, and goes out before the next message of a stream. Control messages keep their
	 * order.
	 *
	 * @param message the message
	 * @param context the context, {@code null} for the message's
	 * @return the promise of the hand-over
	 */
	Promise<Void> publishControl(Message message, MessageContext context) {
		return publishWaiting(message, context, false);
	}

	/**
	 * Publishes the response to a request as {@link #publishControl(Message, MessageContext)}, but
	 * bounded: requests are remote input, and their responses hold memory while they wait. With
	 * {@code publishAwaitMessages} messages or {@code publishAwaitBytes} payload bytes waiting it
	 * fails at once.
	 *
	 * @param message the response
	 * @param context the context, {@code null} for the message's
	 * @return the promise of the hand-over
	 */
	Promise<Void> publishResponse(Message message, MessageContext context) {
		return publishWaiting(message, context, true);
	}

	private Promise<Void> publishWaiting(Message message, MessageContext context, boolean bounded) {
		try {
			Checked checked = check(message, context);
			return sendWindow.inOrder(checked.context(), checked.payload(), Room.STREAM, bounded);
		} catch (Exception e) {
			return promises.failed(e);
		}
	}

	/** A message that waited for the connection was handed over or failed. */
	void releaseSend() {
		sendWindow.release(Room.STREAM);
	}

	/** A message of a stream publish failed and was skipped. */
	void streamPublishFailed() {
		streamPublishFailures.incrementAndGet();
	}

	/** @return {@code stop} or {@code continue}: what a failed message of a stream publish does */
	private String streamFailures() {
		return config.string("streamPublishFailures", "stop").trim().toLowerCase(Locale.ROOT);
	}

	/** @return whether the instance is stopped */
	boolean isStopped() {
		synchronized (stateLock) {
			return stopped;
		}
	}

	private MessageContext mergeDefaultChannel(MessageContext ctx) {
		if (defaultContext == null || defaultContext.getChannel() == null) {
			throw new MessagingException("No channel given and none configured");
		}
		if (ctx == null) {
			return defaultContext;
		}
		return newBuilder().withContext(ctx).channel(defaultContext.getChannel(), defaultContext.getChannelExtension()).buildContext();
	}

	// ------------------------------------------------------------------ subscribe

	/**
	 * Subscribes.
	 *
	 * @param context the subscription context, {@code null} for the configured one
	 * @return the stream
	 */
	public PushStream<Message> subscribe(MessageContext context) {
		MessageContext ctx = context != null ? context : defaultContext;
		if (ctx == null || ctx.getChannel() == null) {
			ctx = mergeDefaultChannel(ctx);
		}
		features.checkSubscribe(ctx);
		checkProtocol(ctx, false);
		return subscribe(SimpleMessageContextBuilder.toSimple(ctx), null, null);
	}

	/**
	 * Builds a buffered stream of a source of the instance, with the buffer settings of a context.
	 *
	 * @param source the source
	 * @param context the context with buffer extensions
	 * @return the stream
	 */
	PushStream<Message> stream(PushEventSource<Message> source, MessageContext context) {
		return stream(source, buffer(context));
	}

	/**
	 * Returns a buffer with the settings of a context, bounded by the instance's.
	 *
	 * @param context the context with buffer extensions, {@code null} for the instance's settings
	 * @return the buffer
	 * @throws MessagingException if a setting is invalid
	 */
	SubscriptionBuffer buffer(MessageContext context) {
		return SubscriptionBuffer.of(config, defaultQueuePolicy(),
				context != null ? context : new SimpleMessageContextBuilder().buildSimple());
	}

	/**
	 * Builds a stream of a source of the instance through a buffer.
	 *
	 * @param source the source
	 * @param buffer the buffer, used by this stream only
	 * @return the stream
	 */
	PushStream<Message> stream(PushEventSource<Message> source, SubscriptionBuffer buffer) {
		return pushStreams.buildStream(source)
				.withBuffer(buffer.newQueue())
				.withQueuePolicy(buffer)
				.withPushbackPolicy(PushbackPolicyOption.FIXED, 0)
				.withExecutor(workers)
				.withScheduler(scheduler)
				.build()
				.filter(buffer::taken);
	}

	/**
	 * Takes a message before it enters the buffer of a subscription stream.
	 */
	@FunctionalInterface
	interface Intercept {

		/**
		 * @param message the message
		 * @param handle the subscription
		 * @return {@code true} to deliver it to the stream, {@code false} if it is consumed
		 */
		boolean deliver(Message message, SubscriptionHandle handle);

		/**
		 * Whether a delivered message is the last of the stream.
		 *
		 * @param message the message, already in the buffer
		 * @return the failure that ends the stream after it, {@code null} to go on
		 */
		default Throwable endsAfter(Message message) {
			return null;
		}

	}

	/**
	 * Subscribes a stream, features checked.
	 *
	 * @param simple the context
	 * @param intercept takes messages before the buffer, {@code null} for none
	 * @param opened told the subscription once it is made, {@code null} for none
	 * @return the stream
	 */
	PushStream<Message> subscribe(SimpleMessageContext simple, Intercept intercept, Consumer<SubscriptionHandle> opened) {
		SubscriptionBuffer buffer = SubscriptionBuffer.of(config, defaultQueuePolicy(), simple);
		PushEventSource<Message> source = consumer -> open(simple, consumer, buffer, intercept, opened);
		return pushStreams.buildStream(source)
				.withBuffer(buffer.newQueue())
				.withQueuePolicy(buffer)
				.withPushbackPolicy(PushbackPolicyOption.FIXED, 0)
				.withExecutor(workers)
				.withScheduler(scheduler)
				.build()
				.filter(buffer::taken);
	}

	/**
	 * Subscribes to a channel with the defaults.
	 *
	 * @param channel the channel
	 * @return the stream
	 */
	public PushStream<Message> subscribe(String channel) {
		return subscribe(new SimpleMessageContextBuilder().channel(requireNonNull(channel, "channel")).buildContext());
	}

	private AutoCloseable open(SimpleMessageContext ctx, PushEventConsumer<? super Message> consumer,
			SubscriptionBuffer buffer, Intercept intercept, Consumer<SubscriptionHandle> opened) throws Exception {
		SubscriptionHandle[] self = new SubscriptionHandle[1];
		SubscriptionHandle.Sink sink = new SubscriptionHandle.Sink() {
			@Override
			public long accept(Message message) throws Exception {
				if (intercept != null && !intercept.deliver(message, self[0])) {
					// consumed before the buffer: taken as far as the broker is concerned
					AcknowledgeSupport ack = AcknowledgeSupport.of(message);
					if (ack != null) {
						ack.taken();
					}
					return 0;
				}
				long r = consumer.accept(PushEvent.data(message));
				Throwable end = intercept != null ? intercept.endsAfter(message) : null;
				if (end != null) {
					// behind the message in the buffer: the stream delivers it, then fails
					consumer.accept(PushEvent.error(end));
				}
				return r;
			}

			@Override
			public void closed(Throwable failure) {
				try {
					consumer.accept(failure == null ? PushEvent.close() : PushEvent.error(failure));
				} catch (Exception e) {
					LOG.log(Level.FINE, "Closing a stream failed", e);
				}
			}

			@Override
			public SubscriptionBuffer buffer() {
				return buffer;
			}
		};
		SubscriptionHandle h = addSubscription(ctx, sink, false);
		self[0] = h;
		buffer.attach(h);
		checkWindow(buffer, receiveWindow(h), h.toString(), Level.WARNING);
		if (opened != null) {
			opened.accept(h);
		}
		return () -> {
			// first, so that a delivery blocked on the full buffer returns
			buffer.release();
			closeSubscription(h, null);
		};
	}

	/**
	 * Adds a subscription and makes it on the broker if connected.
	 *
	 * @param ctx the context
	 * @param sink the receiver
	 * @param internal whether it is an internal subscription
	 * @return the handle
	 * @throws Exception if the broker refused it
	 */
	SubscriptionHandle addSubscription(SimpleMessageContext ctx, SubscriptionHandle.Sink sink, boolean internal) throws Exception {
		if (stopped || state == ConnectionState.CLOSED) {
			throw new MessagingException("Messaging instance " + config.name() + " is " + (stopped ? "stopped" : "closed"));
		}
		SubscriptionHandle h = new SubscriptionHandle(this, ctx, sink, internal);
		subscriptions.add(h);
		// asked again now that it is in the set: stop() and giving up end the subscriptions they
		// find there, and one added behind their back would never end
		if (stopped || state == ConnectionState.CLOSED) {
			subscriptions.remove(h);
			h.markClosed();
			throw new MessagingException("Messaging instance " + config.name() + " is " + (stopped ? "stopped" : "closed"));
		}
		// while a connection is being made the restore after it subscribes what is in the set
		Exception lost = null;
		if (state == ConnectionState.CONNECTED && connecting.readLock().tryLock()) {
			try {
				if (state == ConnectionState.CONNECTED) {
					subscribeOnce(h);
				}
			} catch (Exception e) {
				if (state == ConnectionState.CONNECTED && linkUp()) {
					// refused on a standing connection
					subscriptions.remove(h);
					h.markClosed();
					throw e;
				}
				// the connection broke under it: as one made while not connected, it stays and
				// the next connect makes it
				lost = e;
			} finally {
				connecting.readLock().unlock();
			}
		}
		if (lost != null) {
			Exception cause = lost;
			LOG.log(Level.FINE, () -> "Connection lost while subscribing " + h + ": " + cause);
			// the protocol may report the loss later (then ignored) or never
			connectionLost(cause);
		}
		return h;
	}

	/**
	 * Makes the subscription on the broker unless it is closed or was made on this connection
	 * already. A new subscription and the restore after a connect both come here for a handle
	 * added just as the instance connects; only one of them subscribes. Closing takes the same
	 * lock, so that a closed handle is either not subscribed or unsubscribed again.
	 */
	private void subscribeOnce(SubscriptionHandle h) throws Exception {
		synchronized (h.brokerLock) {
			long current = connection;
			if (h.isClosed() || h.subscribedOn == current) {
				return;
			}
			doSubscribe(h);
			h.subscribedOn = current;
			h.setConnected(true);
		}
	}

	/**
	 * Ends a subscription.
	 *
	 * @param h the subscription
	 * @param failure the cause, {@code null} for a normal end
	 */
	void closeSubscription(SubscriptionHandle h, Throwable failure) {
		if (!h.markClosed()) {
			return;
		}
		subscriptions.remove(h);
		synchronized (h.brokerLock) {
			// only what was subscribed on this connection is on the broker
			if (state == ConnectionState.CONNECTED && h.subscribedOn == connection) {
				try {
					doUnsubscribe(h);
				} catch (RuntimeException e) {
					LOG.log(Level.FINE, "Unsubscribe failed", e);
				}
			}
		}
		for (AcknowledgeSupport open : new ArrayList<>(h.openAcknowledgements)) {
			open.abandoned();
		}
		SubscriptionBuffer buffer = h.sink().buffer();
		if (buffer != null && h.isQueue()) {
			// what the application never saw went back to the queue just now, for another
			// receiver: delivered here as well it would be processed twice
			buffer.dropHandedBack();
		}
		h.sink().closed(failure);
	}

	void deliver(SubscriptionHandle h, SimpleMessageContext messageContext, byte[] payload, Acknowledger acknowledger) {
		SimpleMessage message;
		try {
			message = cloudEvents.decode(messageContext, payload);
		} catch (RuntimeException | StackOverflowError e) {
			// remote input: no stack trace per message at WARNING, it would flood the log
			// the first at WARNING, the others at FINE: who sends one sends many
			LOG.log(undecodable.getAndIncrement() == 0 ? Level.WARNING : Level.FINE, () -> "Dropping an undecodable message on " + h
					+ ": " + e.getClass().getSimpleName() + " (further ones are logged at FINE and counted as dropped)");
			LOG.log(Level.FINE, "Undecodable message", e);
			h.dropped();
			if (acknowledger != null) {
				acknowledger.reject(false);
			}
			return;
		}
		if (message == null) {
			// not a CloudEvent on an instance that takes CloudEvents only
			LOG.fine(() -> "Dropping a message that is no CloudEvent on " + h);
			h.dropped();
			if (acknowledger != null) {
				acknowledger.reject(false);
			}
			return;
		}
		message = AcknowledgeSupport.decide(h, message, acknowledger);
		if (message == null) {
			return;
		}
		try {
			long r;
			// one message at a time into a subscription; a lock, not a monitor, so that a virtual
			// worker waiting here does not pin its carrier thread
			h.deliveryLock.lock();
			try {
				r = h.sink().accept(message);
			} finally {
				h.deliveryLock.unlock();
			}
			AcknowledgeSupport ack = AcknowledgeSupport.of(message);
			if (ack != null && h.isClosed()) {
				// the subscription closed while this message was on its way into it: the close has
				// gone through the open ones already and did not see this one
				ack.abandoned();
			} else if (ack != null && !h.sink().takesItself()) {
				ack.taken();
			}
			if (r < 0) {
				closeSubscription(h, null);
			}
		} catch (Exception e) {
			closeSubscription(h, e);
		}
	}

	// ------------------------------------------------------------------ runtime

	/**
	 * Returns the runtime DTO.
	 *
	 * @return the DTO
	 */
	public MessagingRuntimeDTO getRuntimeDTO() {
		MessagingRuntimeDTO dto = new MessagingRuntimeDTO();
		dto.replyToSubscriptions = new ReplyToSubscriptionDTO[0];
		OsgiBinding binding = osgi;
		if (binding != null) {
			binding.fill(dto);
		}
		dto.name = config.name();
		dto.providerName = PROVIDER;
		dto.protocols = new String[] { protocol };
		dto.features = features.asSet().toArray(new String[0]);
		dto.connectionURI = config.displayUri();
		dto.connectionState = getConnectionState().name();
		synchronized (stateLock) {
			dto.reconnects = reconnects;
		}
		dto.streamPublishFailures = streamPublishFailures.get();
		dto.awaitingPublishes = publishWait.size();
		dto.replyStreams = replyTo.streamDTOs();
		dto.receiveWindow = receiveWindow();
		dto.subscriptions = subscriptions.stream().filter(h -> !h.isInternal()).map(SubscriptionHandle::toDTO)
				.toArray(SubscriptionDTO[]::new);
		return dto;
	}

	MessageContext defaultContext() {
		return defaultContext;
	}

	/** @return the reply-to support of this instance */
	public ReplyToPublisher replyToPublisher() {
		return replyTo;
	}

}
