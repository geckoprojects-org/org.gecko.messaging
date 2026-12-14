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

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;

/**
 * One open stream. Frames go into a bounded queue and are written without blocking whenever the
 * container can take them; a client whose queue is full is closed, so a slow browser never holds
 * up the publisher or a thread.
 */
final class SseClient implements WriteListener, AsyncListener {

	private static final Logger LOG = Logger.getLogger(SseClient.class.getName());

	final String channel;
	private final AsyncContext async;
	private final ServletOutputStream out;
	private final int maxQueued;
	private final Consumer<SseClient> onClose;
	/** Under this. */
	private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
	/** Under this. */
	private boolean closed;
	/** Under this: the container called onWritePossible once, non-blocking writing has begun. */
	private boolean started;
	/** Under this: a frame was written, not yet flushed. */
	private boolean unflushed;
	private volatile long lastWrite = System.nanoTime();

	SseClient(String channel, AsyncContext async, int maxQueued, Consumer<SseClient> onClose) throws IOException {
		this.channel = channel;
		this.async = async;
		this.out = async.getResponse().getOutputStream();
		this.maxQueued = maxQueued;
		this.onClose = onClose;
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
	 */
	void offer(byte[] frame) {
		synchronized (this) {
			if (closed) {
				return;
			}
			if (queue.size() >= maxQueued) {
				LOG.fine(() -> "Closing a client of " + channel + ": it does not keep up");
				close();
				return;
			}
			queue.add(frame);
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
			offer(SseFrames.HEARTBEAT);
		}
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
			try {
				while (started && !closed && out.isReady()) {
					byte[] frame = queue.poll();
					if (frame == null) {
						if (unflushed) {
							unflushed = false;
							out.flush();
							continue;
						}
						return;
					}
					out.write(frame);
					unflushed = true;
					lastWrite = System.nanoTime();
				}
			} catch (IOException | IllegalStateException e) {
				LOG.log(Level.FINE, "Closing a client of " + channel + ": writing failed", e);
				close();
			}
		}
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
		synchronized (this) {
			if (closed) {
				return;
			}
			closed = true;
			queue.clear();
		}
		onClose.accept(this);
		try {
			async.complete();
		} catch (IllegalStateException e) {
			// completed already
		}
	}

}
