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

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The ids of outgoing events: {@code <bridgeId>~<seq>}, in the style of factory PIDs. The bridge
 * id is made once per class loader of the bundle, so a framework restart (or a refresh of the
 * bundle) gives a new one and ids stay unique ({@code source} + {@code id} of CloudEvents); the
 * sequence counts every event of all outbound routes. No further state.
 */
final class EventIds {

	static final String BRIDGE_ID = UUID.randomUUID().toString();
	private static final String PREFIX = BRIDGE_ID + "~";
	private static final AtomicLong SEQ = new AtomicLong();

	private EventIds() {
	}

	/** @return the id of the next outgoing event */
	static String next() {
		return PREFIX + SEQ.incrementAndGet();
	}

	/**
	 * @param id a received CloudEvent id
	 * @return {@code true} if this bridge sent it: an echo over the broker
	 */
	static boolean isOwn(String id) {
		return id != null && id.startsWith(PREFIX);
	}

}
