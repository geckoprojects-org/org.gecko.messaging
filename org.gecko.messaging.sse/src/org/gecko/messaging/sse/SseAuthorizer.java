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
package org.gecko.messaging.sse;

import jakarta.servlet.http.HttpServletRequest;

import org.osgi.annotation.versioning.ConsumerType;

/**
 * Decides whether a client may read a channel of an SSE instance. Registered as a service; with
 * {@code authorization=authorizer} (the default) an instance answers every request with
 * {@code 503} while no authorizer is bound, and with {@code 403} when it refuses. An instance
 * selects its authorizer with the configuration key {@code authorizer.target}; without it, the
 * one with the highest ranking.
 */
@ConsumerType
public interface SseAuthorizer {

	/**
	 * Decides on a request. Called on the request thread before the stream is opened; it must not
	 * block for long.
	 *
	 * @param instance the name of the instance ({@code osgi.messaging.name})
	 * @param channel the channel the client asks for, the path below the instance's base path
	 * @param request the HTTP request, with its headers (e.g. {@code Authorization}) and cookies
	 * @return {@code true} to open the stream
	 */
	boolean authorize(String instance, String channel, HttpServletRequest request);

}
