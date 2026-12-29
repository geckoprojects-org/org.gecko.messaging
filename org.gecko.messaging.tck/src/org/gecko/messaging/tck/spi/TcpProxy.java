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
package org.gecko.messaging.tck.spi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.osgi.framework.BundleContext;

/**
 * A {@link BrokerControl} for TCK runs against a real broker: a TCP proxy between the instances
 * under test and the broker. The instances connect to the proxy, so the TCK can drop their
 * connections or make the broker unreachable without touching the broker itself.
 * <p>
 * A run project registers a subclass as immediate component (so the proxy listens before the
 * first test asks for the broker control), calls {@link #start} on activation and {@link #stop}
 * on deactivation. The framework properties {@code org.gecko.messaging.tck.proxy.listen} (port)
 * and {@code org.gecko.messaging.tck.proxy.broker} ({@code host:port}) override the defaults the
 * run project passes.
 */
public abstract class TcpProxy implements BrokerControl {

	private static final Logger LOG = Logger.getLogger(TcpProxy.class.getName());
	private static final String PREFIX = "org.gecko.messaging.tck.proxy.";

	private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean dropOnSubscribe = new AtomicBoolean();
	private int listenPort;
	private String brokerHost;
	private int brokerPort;
	private ServerSocket server;
	private Thread acceptor;

	/**
	 * Starts listening.
	 *
	 * @param context the bundle context, for the framework properties
	 * @param defaultListenPort the port of the proxy
	 * @param defaultBroker {@code host:port} of the broker
	 * @throws IOException if the port cannot be bound
	 */
	protected void start(BundleContext context, int defaultListenPort, String defaultBroker) throws IOException {
		String listen = context.getProperty(PREFIX + "listen");
		listenPort = listen == null ? defaultListenPort : Integer.parseInt(listen);
		String broker = context.getProperty(PREFIX + "broker");
		broker = broker == null ? defaultBroker : broker;
		int colon = broker.lastIndexOf(':');
		brokerHost = broker.substring(0, colon);
		brokerPort = Integer.parseInt(broker.substring(colon + 1));
		open();
	}

	/** Stops listening and drops every connection. */
	protected synchronized void stop() {
		closeServer();
		dropConnections();
	}

	@Override
	public void dropConnections() {
		for (Socket s : sockets) {
			close(s);
		}
	}

	@Override
	public synchronized void setAvailable(boolean available) {
		if (available) {
			try {
				open();
			} catch (IOException e) {
				throw new IllegalStateException("The proxy cannot listen on port " + listenPort + " again", e);
			}
		} else {
			closeServer();
			dropConnections();
		}
	}

	/**
	 * Arms {@link #dropOnNextSubscribe()} for a subclass that overrides it and
	 * {@link #isSubscribe(byte[], int)}.
	 *
	 * @return {@code true}
	 */
	protected final boolean armDropOnSubscribe() {
		dropOnSubscribe.set(true);
		return true;
	}

	/**
	 * Returns whether data the client sends starts a subscribe request of the protocol. Called per
	 * read while {@link #armDropOnSubscribe()} is armed.
	 *
	 * @param data the bytes read
	 * @param length the number of bytes read
	 * @return {@code true} for a subscribe request
	 */
	protected boolean isSubscribe(byte[] data, int length) {
		return false;
	}

	private synchronized void open() throws IOException {
		if (server != null) {
			return;
		}
		ServerSocket s = new ServerSocket();
		s.setReuseAddress(true);
		s.bind(new InetSocketAddress("localhost", listenPort));
		server = s;
		// no virtual thread: with one waiting in accept, close() frees the port only once that thread ran
		acceptor = Thread.ofPlatform().daemon().name("tck-proxy-accept").start(() -> accept(s));
	}

	private synchronized void closeServer() {
		if (server != null) {
			close(server);
			server = null;
			try {
				// a connection it is just taking belongs to those to drop
				acceptor.join(5_000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private void accept(ServerSocket s) {
		while (!s.isClosed()) {
			Socket client;
			try {
				client = s.accept();
				// as the client and the broker: a proxy that holds small packets back adds 40 ms
				client.setTcpNoDelay(true);
			} catch (IOException e) {
				return; // closed
			}
			Socket broker;
			try {
				broker = new Socket(brokerHost, brokerPort);
				broker.setTcpNoDelay(true);
			} catch (IOException e) {
				LOG.log(Level.WARNING, "The proxy cannot reach the broker " + brokerHost + ":" + brokerPort, e);
				close(client);
				continue;
			}
			sockets.add(client);
			sockets.add(broker);
			Thread.ofVirtual().name("tck-proxy-up").start(() -> pump(client, broker, true));
			Thread.ofVirtual().name("tck-proxy-down").start(() -> pump(broker, client, false));
		}
	}

	/**
	 * Copies from one socket to the other; when either side ends, both are closed. Upstream, an
	 * armed {@link #armDropOnSubscribe()} drops the connection instead of passing a subscribe on.
	 */
	private void pump(Socket from, Socket to, boolean upstream) {
		try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
			byte[] buffer = new byte[8192];
			int n;
			while ((n = in.read(buffer)) >= 0) {
				if (upstream && dropOnSubscribe.get() && isSubscribe(buffer, n) && dropOnSubscribe.compareAndSet(true, false)) {
					return; // the finally closes both sides, the broker never sees the subscribe
				}
				out.write(buffer, 0, n);
				out.flush();
			}
		} catch (IOException e) {
			// a dropped or closed connection
		} finally {
			close(from);
			close(to);
			sockets.remove(from);
			sockets.remove(to);
		}
	}

	private static void close(AutoCloseable c) {
		try {
			c.close();
		} catch (Exception e) {
			// closing anyway
		}
	}

}
