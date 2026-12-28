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

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Settles a message once that the client of a protocol hands to several listeners.
 * <p>
 * Subscriptions of one connection can overlap, as the MQTT filters {@code a/#} and {@code a/b}
 * do. The broker then sends a message once, and the client calls the listener of each
 * subscription with it, one after the other on one thread. Each of them completes the message
 * when its receivers are done. Without this, each would acknowledge it: an acknowledgement too
 * many names a packet id the broker may have given to the next message.
 * <p>
 * A listener reports the message with {@link #arrived(Object)} before it does anything else, and
 * asks {@link #settles(Object)} before it acknowledges. For a message with several listeners,
 * all completions but one are held back: the acknowledgement goes out with the last one, unless
 * the first listener had completed before the client called the second.
 */
public final class SharedArrivals {

	/** The message the client handed to a listener last; a client hands out one message at a time. */
	private volatile Object last;
	/** Messages with more than one listener, with the completions to hold back; guarded by itself. */
	private final Map<Object, Integer> extra = new IdentityHashMap<>();

	/**
	 * A listener was called with a message. Called by the thread of the client that hands the
	 * messages to the listeners.
	 *
	 * @param message the message, the same object for each of its listeners
	 */
	public void arrived(Object message) {
		if (message != last) {
			last = message;
			return;
		}
		synchronized (extra) {
			extra.merge(message, 1, Integer::sum);
		}
	}

	/**
	 * A listener has completed a message.
	 *
	 * @param message the message
	 * @return {@code true} to acknowledge it now; {@code false} if another completion does
	 */
	public boolean settles(Object message) {
		synchronized (extra) {
			Integer held = extra.get(message);
			if (held == null) {
				return true;
			}
			if (held == 1) {
				extra.remove(message);
			} else {
				extra.put(message, held - 1);
			}
			return false;
		}
	}

	/** The connection is gone, with what was not settled on it. */
	public void clear() {
		last = null;
		synchronized (extra) {
			extra.clear();
		}
	}

}
