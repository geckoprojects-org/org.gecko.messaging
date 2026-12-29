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
package org.gecko.messaging.sse.impl;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.gecko.messaging.core.outgoing.OutgoingBytes;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;

/**
 * One open stream. Frames go into a bounded queue and are written without blocking whenever the
 * container can take them; a client whose queue is full is closed, so a slow browser never holds
 * up the publisher or a thread.
 * <p>
 * The container is never called under the monitor: it may hold locks of its own while it calls the
 * listener methods, which need the monitor. One thread at a time writes; what others bring
 * meanwhile it finds in the queue.
 */
final class SseClient implements WriteListener, AsyncListener {

	private static final Logger LOG = Logger.getLogger(SseClient.class.getName());

	final String channel;
	private final AsyncContext async;
	private final ServletOutputStream out;
	private final int maxQueued;
	private final Consumer<SseClient> onClose;
	private final OutgoingBytes outgoing;
	private final OutgoingBytes.Receiver account;
	/** Under this. */
	private final ArrayDeque<Frame> queue = new ArrayDeque<>();
	/** Under this. */
	private boolean closed;
	/** Under this: the container called onWritePossible once, non-blocking writing has begun. */
	private boolean started;
	/** Under this: a thread is in {@link #drain()} and writes. */
	private boolean draining;
	/** Under this: somebody came to drain meanwhile, the writing thread looks again. */
	private boolean again;
	/** Of the writing thread, handed over with {@link #draining}: written, not yet flushed. */
	private boolean unflushed;
	private volatile long lastWrite = System.nanoTime();

	private record Frame(byte[] bytes, OutgoingBytes.Message counted) {
	}

	SseClient(String channel, AsyncContext async, int maxQueued, OutgoingBytes outgoing, Consumer<SseClient> onClose)
			throws IOException {
		this.channel = channel;
		this.async = async;
		this.out = async.getResponse().getOutputStream();
		this.maxQueued = maxQueued;
		this.onClose = onClose;
		this.outgoing = outgoing;
		this.account = outgoing.receiver(this::close);
		async.addListener(this);
	}

	/** Starts writing: from now on the container calls {@link #onWritePossible()}. */
	void start() {
		out.setWriteListener(this);
	}

	/**
	 * Queues a frame.
	 *
	 * @param frame the frame
	 * @param counted its bytes, counted once for all clients that get it
	 */
	void offer(byte[] frame, OutgoingBytes.Message counted) {
		boolean full;
		synchronized (this) {
			if (closed) {
				return;
			}
			full = queue.size() >= maxQueued;
			if (!full) {
				account.add(counted);
				queue.add(new Frame(frame, counted));
			}
		}
		if (full) {
			LOG.fine(() -> "Closing a client of " + channel + ": it does not keep up");
			close();
			return;
		}
		drain();
	}

	/**
	 * Sends a comment if nothing was written for the given time.
	 *
	 * @param silentNanos the silence after which a heartbeat is due
	 */
	void heartbeat(long silentNanos) {
		if (System.nanoTime() - lastWrite >= silentNanos) {
			comment();
		}
	}

	/** Sends a comment: the client sees that the stream is there. */
	void comment() {
		offer(SseFrames.HEARTBEAT, outgoing.message(SseFrames.HEARTBEAT.length));
	}

	@Override
	public void onWritePossible() {
		synchronized (this) {
			// only from here isReady() is non-blocking; until then frames wait in the queue
			started = true;
		}
		drain();
	}

	private void drain() {
		synchronized (this) {
			if (!started || closed) {
				return;
			}
			if (draining) {
				again = true;
				return;
			}
			draining = true;
		}
		try {
			while (true) {
				boolean ready = out.isReady();
				Frame frame = null;
				synchronized (this) {
					if (closed) {
						break;
					}
					if (ready) {
						frame = queue.poll();
					}
					if (frame == null && !(ready && unflushed)) {
						if (again) {
							// such as onWritePossible after isReady said no
							again = false;
							continue;
						}
						draining = false;
						return;
					}
				}
				if (frame == null) {
					unflushed = false;
					out.flush();
				} else {
					try {
						out.write(frame.bytes());
					} finally {
						account.done(frame.counted());
					}
					unflushed = true;
					lastWrite = System.nanoTime();
				}
			}
		} catch (IOException | RuntimeException e) {
			LOG.log(Level.FINE, "Closing a client of " + channel + ": writing failed", e);
			close();
		}
		// closed while this thread was writing: close() left the end of the response to it
		complete();
	}

	@Override
	public void onError(Throwable t) {
		close();
	}

	@Override
	public void onComplete(AsyncEvent event) {
		close();
	}

	@Override
	public void onTimeout(AsyncEvent event) {
		close();
	}

	@Override
	public void onError(AsyncEvent event) {
		close();
	}

	@Override
	public void onStartAsync(AsyncEvent event) {
		// the stream is started once
	}

	synchronized boolean isClosed() {
		return closed;
	}

	/** Ends the stream; the client may reconnect. */
	void close() {
		boolean writing;
		synchronized (this) {
			if (closed) {
				return;
			}
			closed = true;
			queue.forEach(f -> account.done(f.counted()));
			queue.clear();
			writing = draining;
		}
		account.close();
		onClose.accept(this);
		if (!writing) {
			complete();
		}
	}

	private void complete() {
		try {
			async.complete();
		} catch (IllegalStateException e) {
			// completed already
		}
	}

}
