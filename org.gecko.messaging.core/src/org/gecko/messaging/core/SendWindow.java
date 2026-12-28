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

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

import org.gecko.messaging.api.MessagingException;
import org.osgi.util.promise.Deferred;
import org.osgi.util.promise.Promise;
import org.osgi.util.promise.PromiseFactory;

/**
 * The send window of an instance: how many messages the protocol holds that it has not yet
 * confirmed as handed over. It is the one place that counts them, for every protocol alike; a
 * protocol only names its limit ({@link AbstractMessagingInstance#protocolSendWindow()}).
 * <p>
 * Room is held exactly while the protocol has the message: who takes room hands the message over
 * and gives the room back when the promise of the hand-over resolves. There are two kinds of room.
 * {@link Room#STREAM} is for the messages of stream publishes and for control messages; together
 * they stay within the stream limit ({@code publishWindow}). {@link Room#SINGLE} is for single
 * publishes on a protocol with a limit of its own. Both together stay within the limit of the
 * protocol, so that the protocol never refuses a message for being one too many.
 * <p>
 * A message that finds no room waits here, on no thread, and goes out in its order when room is
 * given back: one thread at a time hands the waiting messages over. While messages wait, nothing
 * takes room past them. Bounded messages (single publishes, responses to requests) fail at once
 * beyond {@code maxMessages} messages or {@code maxBytes} payload bytes waiting; control messages
 * are few and are not bounded. A message may name a condition under which it is still wanted (a
 * request whose reply timeout has not run out): when its turn comes and it is not, it fails
 * instead of going out. No thread and no timer of its own.
 */
final class SendWindow {

	/** Who holds room in the send window for a message. */
	enum Room {
		/** No room is held. */
		NONE,
		/** Room for a message of a stream publish or a control message. */
		STREAM,
		/** Room for a single publish. */
		SINGLE
	}

	/** Hands a message that holds room to the protocol and gives the room back when it is done. */
	@FunctionalInterface
	interface HandOver {

		/**
		 * @param context the context, checked
		 * @param payload the payload
		 * @param held the room taken for the message
		 * @param wanted whether the message is still wanted should it wait elsewhere, {@code null} for always
		 * @return the promise of the hand-over
		 */
		Promise<Void> handOver(SimpleMessageContext context, ByteBuffer payload, Room held, BooleanSupplier wanted);

	}

	private record Waiting(SimpleMessageContext context, ByteBuffer payload, Deferred<Void> result, Room room, boolean bounded,
			BooleanSupplier wanted) {

		boolean unwanted() {
			return wanted != null && !wanted.getAsBoolean();
		}

	}

	private final String name;
	private final IntSupplier protocolLimit;
	private final IntSupplier streamLimit;
	private final int maxMessages;
	private final long maxBytes;
	private final PromiseFactory promises;
	private final HandOver handOver;
	private final Runnable roomGiven;
	/** Guarded by this. */
	private int streamOutstanding;
	/** Guarded by this. */
	private int singleOutstanding;
	/** Guarded by this. */
	private final Deque<Waiting> waiting = new ArrayDeque<>();
	/** The bounded messages waiting. Guarded by this. */
	private int boundedWaiting;
	/** Their payload bytes. Guarded by this. */
	private long boundedBytes;
	/** One thread hands the waiting messages over, so that they keep their order. Guarded by this. */
	private boolean handingOver;
	/** Set by {@link #failAll(String)}: no message waits afterwards. Guarded by this. */
	private String closed;

	/**
	 * @param name the name of the instance, for messages
	 * @param protocolLimit the limit of the protocol, {@link Integer#MAX_VALUE} for none; asked every
	 *        time, so that a new limit after a reconnect applies
	 * @param streamLimit the limit of the stream publishes and control messages together
	 * @param maxMessages the most bounded messages that wait
	 * @param maxBytes the most payload bytes of bounded messages that wait together
	 * @param promises the promise factory of the instance
	 * @param handOver hands a waiting message over once it has room
	 * @param roomGiven called after room was given back, outside the lock
	 */
	/** Room was given back, or nothing waits for room anymore. */
	private final Signal changed = new Signal();

	SendWindow(String name, IntSupplier protocolLimit, IntSupplier streamLimit, int maxMessages, long maxBytes,
			PromiseFactory promises, HandOver handOver, Runnable roomGiven) {
		this.name = name;
		this.protocolLimit = protocolLimit;
		this.streamLimit = streamLimit;
		this.maxMessages = maxMessages;
		this.maxBytes = maxBytes;
		this.promises = promises;
		this.handOver = handOver;
		this.roomGiven = roomGiven;
	}

	/** @return whether the protocol has a limit of its own, so that single publishes take room too */
	boolean limited() {
		return protocolLimit.getAsInt() != Integer.MAX_VALUE;
	}

	/**
	 * Takes room without waiting.
	 *
	 * @param room the kind of room
	 * @return {@code false} if there is none or messages wait for room
	 */
	synchronized boolean tryAcquire(Room room) {
		if (!waiting.isEmpty() || handingOver || !hasRoom(room)) {
			return false;
		}
		take(room);
		return true;
	}

	/**
	 * Takes room, waiting for it on the calling thread at most the given time.
	 *
	 * @param room the kind of room
	 * @param millis how long to wait
	 * @return {@code false} if there was none in that time
	 * @throws InterruptedException if interrupted
	 */
	boolean acquire(Room room, long millis) throws InterruptedException {
		long seen = changed.seen();
		if (!tryAcquire(room)) {
			// not on the monitor: a virtual thread would keep its carrier while it waits
			changed.await(seen, millis);
			return tryAcquire(room);
		}
		return true;
	}

	/**
	 * Takes room for a message or lets it wait for room.
	 *
	 * @param context the context, checked
	 * @param payload the payload
	 * @param room the kind of room
	 * @param wanted whether the message is still wanted when its turn comes, {@code null} for always
	 * @return {@code null} if room was taken: the caller hands the message over; otherwise the
	 *         promise of the hand-over of the waiting message
	 * @throws MessagingException if too much waits already
	 */
	Promise<Void> acquireOrWait(SimpleMessageContext context, ByteBuffer payload, Room room, BooleanSupplier wanted) {
		Deferred<Void> result;
		synchronized (this) {
			if (tryAcquire(room)) {
				return null;
			}
			result = enqueue(context, payload, room, true, wanted);
		}
		handOverWaiting();
		return result.getPromise();
	}

	/**
	 * Lets a message go out in its order behind the messages that wait, as soon as there is room.
	 *
	 * @param context the context, checked
	 * @param payload the payload
	 * @param room the kind of room
	 * @param bounded whether the message fails at once if too much waits already
	 * @return the promise of the hand-over
	 * @throws MessagingException if bounded and too much waits already
	 */
	Promise<Void> inOrder(SimpleMessageContext context, ByteBuffer payload, Room room, boolean bounded) {
		Deferred<Void> result;
		synchronized (this) {
			result = enqueue(context, payload, room, bounded, null);
		}
		handOverWaiting();
		return result.getPromise();
	}

	/**
	 * Gives room back: the message was handed over, failed or waits elsewhere.
	 *
	 * @param room the room held, nothing happens for {@link Room#NONE}
	 */
	void release(Room room) {
		if (room == Room.NONE) {
			return;
		}
		synchronized (this) {
			if (room == Room.SINGLE) {
				singleOutstanding--;
			} else {
				streamOutstanding--;
			}
		}
		changed.signal();
		handOverWaiting();
		roomGiven.run();
	}

	/**
	 * Fails every waiting message, and every message that would wait from now on.
	 *
	 * @param reason the reason
	 */
	void failAll(String reason) {
		List<Waiting> all;
		synchronized (this) {
			closed = reason;
			all = new ArrayList<>(waiting);
			waiting.clear();
			boundedWaiting = 0;
			boundedBytes = 0;
		}
		changed.signal();
		for (Waiting w : all) {
			w.result().fail(new MessagingException("Messaging instance " + name + " " + reason));
		}
	}

	/** @return the messages waiting for room */
	synchronized int waiting() {
		return waiting.size();
	}

	/** @return the messages the protocol holds */
	synchronized int outstanding() {
		return streamOutstanding + singleOutstanding;
	}

	private boolean hasRoom(Room room) {
		int limit = protocolLimit.getAsInt();
		if (streamOutstanding + singleOutstanding >= limit) {
			return false;
		}
		return room == Room.SINGLE || streamOutstanding < Math.max(1, Math.min(streamLimit.getAsInt(), limit));
	}

	private void take(Room room) {
		if (room == Room.SINGLE) {
			singleOutstanding++;
		} else {
			streamOutstanding++;
		}
	}

	private Deferred<Void> enqueue(SimpleMessageContext context, ByteBuffer payload, Room room, boolean bounded,
			BooleanSupplier wanted) {
		if (closed != null) {
			throw new MessagingException("Messaging instance " + name + " " + closed);
		}
		if (bounded) {
			if (boundedWaiting >= maxMessages || boundedWaiting > 0 && boundedBytes + payload.remaining() > maxBytes) {
				// what nobody wants any more makes room first
				for (Iterator<Waiting> i = waiting.iterator(); i.hasNext();) {
					Waiting w = i.next();
					if (w.unwanted()) {
						i.remove();
						forget(w);
						w.result().fail(withdrawn());
					}
				}
			}
			if (boundedWaiting >= maxMessages || boundedWaiting > 0 && boundedBytes + payload.remaining() > maxBytes) {
				throw new MessagingException("The send window of messaging instance " + name + " is full and " + boundedWaiting
						+ " messages of " + boundedBytes + " bytes wait already");
			}
			boundedWaiting++;
			boundedBytes += payload.remaining();
		}
		Deferred<Void> result = promises.deferred();
		waiting.add(new Waiting(context, payload, result, room, bounded, wanted));
		return result;
	}

	/** Hands over the waiting messages there is room for; another thread leaves them to the one at work. */
	private void handOverWaiting() {
		synchronized (this) {
			if (handingOver) {
				return;
			}
			handingOver = true;
		}
		while (true) {
			Waiting w;
			synchronized (this) {
				w = waiting.peek();
				while (w != null && w.unwanted()) {
					waiting.poll();
					forget(w);
					w.result().fail(withdrawn());
					w = waiting.peek();
				}
				if (w == null || !hasRoom(w.room())) {
					// under the lock of enqueue: a message added after this sees handingOver=false
					handingOver = false;
					break;
				}
				waiting.poll();
				forget(w);
				take(w.room());
			}
			Promise<Void> p;
			try {
				p = handOver.handOver(w.context(), w.payload(), w.room(), w.wanted());
			} catch (RuntimeException e) {
				release0(w.room());
				p = promises.failed(e);
			}
			w.result().resolveWith(p);
		}
		// nothing waits anymore: a stream may take room again
		changed.signal();
	}

	/** Under lock: a waiting message left the queue. */
	private void forget(Waiting w) {
		if (w.bounded()) {
			boundedWaiting--;
			boundedBytes -= w.payload().remaining();
		}
	}

	private MessagingException withdrawn() {
		return new MessagingException("Messaging instance " + name + ": the message was withdrawn while it waited to be sent");
	}

	private synchronized void release0(Room room) {
		if (room == Room.SINGLE) {
			singleOutstanding--;
		} else {
			streamOutstanding--;
		}
	}

}
