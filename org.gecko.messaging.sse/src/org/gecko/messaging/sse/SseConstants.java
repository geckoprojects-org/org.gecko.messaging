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

/**
 * Configuration of the Server-Sent Events binding, factory PID {@link #PID}, besides the common
 * keys of every instance.
 */
public final class SseConstants {

	private SseConstants() {
	}

	/** The factory PID. */
	public static final String PID = "org.gecko.messaging.sse";

	/** The protocol name. */
	public static final String PROTOCOL = "sse";

	/** The path below which the channels lie, e.g. {@code /events}. Required. */
	public static final String BASE_PATH = "basePath";

	/** {@link #AUTHORIZATION_AUTHORIZER} (default) or {@link #AUTHORIZATION_GATEWAY}. */
	public static final String AUTHORIZATION = "authorization";

	/** Every request is decided by an {@link SseAuthorizer}; none bound: {@code 503}. */
	public static final String AUTHORIZATION_AUTHORIZER = "authorizer";

	/**
	 * The instance trusts the gateway in front of it and checks nothing itself. Set it only when
	 * the HTTP runtime is reachable through that gateway alone.
	 */
	public static final String AUTHORIZATION_GATEWAY = "gateway";

	/** Filter selecting the {@link SseAuthorizer}, over its service properties. */
	public static final String AUTHORIZER_TARGET = "authorizer.target";

	/** Seconds of silence after which a stream gets a comment line; default 20. */
	public static final String HEARTBEAT = "heartbeat";

	/** Open streams of the instance; default 64, then {@code 503}. */
	public static final String MAX_CONNECTIONS = "maxConnections";

	/** Frames queued for one client; a client whose queue is full is closed. Default 64. */
	public static final String MAX_QUEUED_FRAMES = "maxQueuedFrames";

	/**
	 * Bytes queued for all clients of the instance together; beyond, the client with the most is
	 * closed. A frame for many clients counts once. Default 64 MiB.
	 */
	public static final String MAX_QUEUED_BYTES = "maxQueuedBytes";

	/** Largest message in bytes, checked before publishing; default 1 MiB. */
	public static final String MAX_MESSAGE_SIZE = "maxMessageSize";

}
