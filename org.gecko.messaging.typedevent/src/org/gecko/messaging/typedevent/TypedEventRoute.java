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
package org.gecko.messaging.typedevent;

import java.util.Map;

import org.osgi.annotation.versioning.ProviderType;

/**
 * An active route of the Typed Event bridge, registered as a service for monitoring. Its service
 * properties are the route's configuration.
 */
@ProviderType
public interface TypedEventRoute {

	/** @return {@code true} for an inbound route (channel to topic) */
	boolean isInbound();

	/** @return the typed event topic */
	String getTopic();

	/** @return the messaging channel */
	String getChannel();

	/** @return the events forwarded so far: delivered (inbound) or handed to the instance (outbound) */
	long getForwarded();

	/**
	 * @return the own events an inbound route received back over the broker and dropped as
	 *         expected (echo); always 0 for an outbound route. Information, not an error.
	 */
	long getEchoes();

	/**
	 * @return the events dropped so far per reason, e.g. {@code "no CloudEvent"},
	 *         {@code "wrong type"}, {@code "too large"}, {@code "required field missing"}
	 */
	Map<String, Long> getDropped();

}
