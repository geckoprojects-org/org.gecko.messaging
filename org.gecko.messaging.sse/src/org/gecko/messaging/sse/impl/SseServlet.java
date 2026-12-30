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
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.gecko.messaging.sse.SseAuthorizer;

/**
 * The servlet of an instance: {@code GET <basePath>/<channel>} opens a stream; every other method
 * is refused, a client cannot send anything.
 */
final class SseServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;
	private static final Logger LOG = Logger.getLogger(SseServlet.class.getName());

	private final transient SseInstance instance;
	/** {@code null} with {@code authorization=gateway}. */
	private final transient Supplier<SseAuthorizer> authorizer;

	/**
	 * @param instance the instance
	 * @param authorizer the bound authorizer, {@code null} if the gateway decides
	 */
	SseServlet(SseInstance instance, Supplier<SseAuthorizer> authorizer) {
		this.instance = instance;
		this.authorizer = authorizer;
	}

	@Override
	protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
		String path = request.getPathInfo();
		String channel = path == null ? "" : path.startsWith("/") ? path.substring(1) : path;
		if (!SseInstance.isValidChannel(channel)) {
			response.sendError(HttpServletResponse.SC_BAD_REQUEST);
			return;
		}
		if (authorizer != null) {
			SseAuthorizer a = authorizer.get();
			if (a == null) {
				// secure by default: no authorizer, no stream
				response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
				return;
			}
			boolean allowed;
			try {
				allowed = a.authorize(instance.getName(), channel, request);
			} catch (RuntimeException e) {
				LOG.log(Level.WARNING, "The authorizer of " + instance.getName() + " failed", e);
				allowed = false;
			}
			if (!allowed) {
				response.sendError(HttpServletResponse.SC_FORBIDDEN);
				return;
			}
		}
		if (!instance.reserve()) {
			response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			return;
		}
		SseClient client = null;
		try {
			response.setStatus(HttpServletResponse.SC_OK);
			response.setContentType("text/event-stream");
			response.setCharacterEncoding("UTF-8");
			response.setHeader("Cache-Control", "no-store");
			response.setHeader("X-Accel-Buffering", "no");
			AsyncContext async = request.startAsync();
			// the stream lasts until the client goes or the instance ends it
			async.setTimeout(0);
			client = new SseClient(channel, async, instance.maxQueuedFrames(), instance.outgoing(), instance::remove);
			instance.add(client);
			if (client.isClosed()) {
				// ended by the container before it was added, or the instance stopped meanwhile
				instance.remove(client);
				return;
			}
			// the headers go out at once, so the client knows the stream is open
			client.comment();
			client.start();
			if (client.isClosed()) {
				instance.remove(client);
			}
		} catch (IOException | RuntimeException e) {
			if (client == null) {
				instance.release();
			} else {
				client.close();
			}
			throw e;
		}
	}

	@Override
	protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
		if (!"GET".equals(request.getMethod())) {
			response.setHeader("Allow", "GET");
			response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
			return;
		}
		doGet(request, response);
	}

}
