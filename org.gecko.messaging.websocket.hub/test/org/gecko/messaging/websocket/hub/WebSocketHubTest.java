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
package org.gecko.messaging.websocket.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.annotation.Annotation;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebSocketHubTest {

	private static final int PORT = 18190;
	private static final long MAX_QUEUED = 256 << 10;

	private final WebSocketHub hub = new WebSocketHub();
	private final WebSocketClient client = new WebSocketClient();

	/** A listener that collects received binary messages. */
	public static final class Collector implements Session.Listener.AutoDemanding {

		final BlockingQueue<String> received = new LinkedBlockingQueue<>();

		@Override
		public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
			byte[] b = new byte[payload.remaining()];
			payload.get(b);
			received.add(new String(b));
			callback.succeed();
		}

	}

	@BeforeEach
	void start() throws Exception {
		hub.activate(new WebSocketHub.Config() {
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
				return 16;
			}

			@Override
			public int maxOutgoingFrames() {
				return 64; // 4 MiB of the largest messages
			}

			@Override
			public long maxQueuedBytes() {
				return MAX_QUEUED;
			}

			@Override
			public String[] allowedOrigins() {
				return new String[] { "https://allowed.example" };
			}
		});
		// fixed: the system lets a receive buffer grow to tens of MB, and nothing would wait at the hub
		client.getHttpClient().getContainedBeans(ClientConnector.class).forEach(c -> c.setReceiveBufferSize(1 << 16));
		client.start();
	}

	@AfterEach
	void stop() throws Exception {
		client.stop();
		hub.deactivate();
	}

	private Session connect(Object listener, String origin) throws Exception {
		return connect("/a/b", listener, origin);
	}

	private Session connect(String path, Object listener, String origin) throws Exception {
		ClientUpgradeRequest request = new ClientUpgradeRequest(URI.create("ws://localhost:" + PORT + path));
		if (origin != null) {
			request.setHeader("Origin", origin);
		}
		return client.connect(listener, request).get(5, TimeUnit.SECONDS);
	}

	@Test
	void relaysToEverySessionOfThePath() throws Exception {
		Collector a = new Collector();
		Collector b = new Collector();
		Session sa = connect(a, null);
		connect(b, null);
		sa.sendBinary(ByteBuffer.wrap("hello".getBytes()), Callback.NOOP);
		assertThat(a.received.poll(5, TimeUnit.SECONDS)).as("the sender too").isEqualTo("hello");
		assertThat(b.received.poll(5, TimeUnit.SECONDS)).isEqualTo("hello");
	}

	/** Clients that vanish without a word, more than maxConnections: none keeps its place, whatever it had reached. */
	@Test
	void clientsThatVanishKeepNoPlace() throws Exception {
		String upgrade = "GET /gone HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
				+ "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n";
		for (int round = 0; round < 5; round++) {
			List<Socket> sockets = new ArrayList<>();
			for (int i = 0; i < 12; i++) {
				Socket s = new Socket("localhost", PORT);
				sockets.add(s);
				s.setSoTimeout(5000);
				if (i % 3 > 0) {
					// every third sends half a request only
					s.getOutputStream().write((i % 3 == 1 ? upgrade.substring(0, 40) : upgrade).getBytes());
				}
				if (i % 3 == 2) {
					assertThat(s.getInputStream().read()).as("the answer to the upgrade").isEqualTo('H');
				}
			}
			await("the sessions of round " + round, 4);
			for (Socket s : sockets) {
				s.setSoLinger(true, 0); // a reset, no goodbye
				s.close();
			}
			await("sessions left of round " + round, 0);
		}
		Collector here = new Collector();
		connect(here, null).sendBinary(ByteBuffer.wrap("room".getBytes()), Callback.NOOP);
		assertThat(here.received.poll(5, TimeUnit.SECONDS)).isEqualTo("room");
		assertThat(hub.queuedBytes()).isZero();
	}

	private void await(String what, int sessions) throws InterruptedException {
		long end = System.currentTimeMillis() + 5000;
		while (hub.sessions() != sessions && System.currentTimeMillis() < end) {
			Thread.sleep(5);
		}
		assertThat(hub.sessions()).as(what).isEqualTo(sessions);
	}

	/** Reads nothing: it demands no frame. Without these methods Jetty would read on by itself. */
	public static final class Deaf implements Session.Listener {

		@Override
		public void onWebSocketOpen(Session session) {
			// no demand
		}

		@Override
		public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
			// never called
		}

	}

	/**
	 * Sessions that send and read nothing back, each within its bound of frames: together they are
	 * bounded in bytes, and a session that reads is not the one that pays.
	 */
	@Test
	void whatIsQueuedForAllSessionsIsBounded() throws Exception {
		Collector reading = new Collector();
		Session reader = connect("/reads", reading, null);
		List<Session> deaf = new ArrayList<>();
		long most = 0;
		byte[] large = new byte[1 << 16];
		for (int i = 0; i < 8; i++) {
			deaf.add(connect("/deaf/" + i, new Deaf(), null));
		}
		// the hub may learn of a session after the client has it
		long joined = System.currentTimeMillis() + 5000;
		while (hub.sessions() < deaf.size() + 1 && System.currentTimeMillis() < joined) {
			Thread.sleep(5);
		}
		assertThat(hub.sessions()).isEqualTo(deaf.size() + 1);
		// far beyond what the sockets take, at most 4 MB for each session
		for (int round = 0; round < 400; round++) {
			for (Session s : deaf) {
				if (s.isOpen()) {
					s.sendBinary(ByteBuffer.wrap(large), Callback.NOOP);
				}
			}
		}
		long end = System.currentTimeMillis() + 15_000;
		while (hub.sessions() == deaf.size() + 1 && System.currentTimeMillis() < end) {
			most = Math.max(most, hub.queuedBytes());
			Thread.sleep(1);
		}
		// what the others still send
		for (int i = 0; i < 500; i++) {
			most = Math.max(most, hub.queuedBytes());
			Thread.sleep(1);
		}
		assertThat(hub.sessions()).as("sessions left").isLessThanOrEqualTo(deaf.size());
		assertThat(hub.queuedBytes()).as("queued in the end").isLessThanOrEqualTo(MAX_QUEUED);
		// not exact at every moment: a message per server thread comes on top before the check, and
		// a session that is cut off holds its bytes a little longer. Without the limit: 32 MB
		assertThat(most).as("the most queued at any time").isLessThan(6 << 20);
		reader.sendBinary(ByteBuffer.wrap("still here".getBytes()), Callback.NOOP);
		assertThat(reading.received.poll(5, TimeUnit.SECONDS)).isEqualTo("still here");
		deaf.forEach(Session::disconnect);
		end = System.currentTimeMillis() + 5000;
		while (hub.queuedBytes() > 0 && System.currentTimeMillis() < end) {
			Thread.sleep(10);
		}
		assertThat(hub.queuedBytes()).as("nothing is counted for sessions that are gone").isZero();
	}

	@Test
	void browserPagesNeedAnAllowedOrigin() throws Exception {
		assertThatThrownBy(() -> connect(new Collector(), "https://evil.example")).isInstanceOf(ExecutionException.class)
				.hasMessageContaining("403");
		assertThat(connect(new Collector(), "https://allowed.example").isOpen()).isTrue();
	}

}
