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
package org.gecko.messaging.typedevent.impl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Counts the events a route drops, per reason. The first drop of a reason is logged as warning,
 * every further one at FINE: a remote sender cannot flood the log.
 */
final class Drops {

	private static final Logger LOG = Logger.getLogger(Drops.class.getName());

	private final String route;
	private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();

	Drops(String route) {
		this.route = route;
	}

	void drop(String reason) {
		long n = counts.computeIfAbsent(reason, r -> new AtomicLong()).incrementAndGet();
		Level level = n == 1 ? Level.WARNING : Level.FINE;
		LOG.log(level, () -> route + ": event dropped, " + reason + " (" + n + " so far)");
	}

	/** @return the drops per reason */
	Map<String, Long> counts() {
		Map<String, Long> out = new ConcurrentHashMap<>();
		counts.forEach((k, v) -> out.put(k, v.get()));
		return out;
	}

	/** @return all drops */
	long total() {
		return counts.values().stream().mapToLong(AtomicLong::get).sum();
	}

}
