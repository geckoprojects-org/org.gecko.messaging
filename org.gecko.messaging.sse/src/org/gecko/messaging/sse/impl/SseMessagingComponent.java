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

import static org.gecko.messaging.sse.SseConstants.*;

import java.util.HashMap;
import java.util.Hashtable;
import java.util.Map;
import java.util.logging.Logger;

import jakarta.servlet.Servlet;

import org.gecko.messaging.api.MessagingException;
import org.gecko.messaging.api.cloudevents.CloudEventConstants;
import org.gecko.messaging.core.MessagingConfiguration;
import org.gecko.messaging.core.ProvideMessagingImplementation;
import org.gecko.messaging.sse.SseAuthorizer;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.servlet.whiteboard.HttpWhiteboardConstants;

/**
 * One SSE instance per factory configuration {@code org.gecko.messaging.sse}: the messaging
 * instance, and its servlet in the Jakarta Servlet Whiteboard at {@code <basePath>/*}. The keys
 * {@code osgi.http.whiteboard.target} and {@code osgi.http.whiteboard.context.select} are passed
 * to the servlet as given.
 */
@ProvideMessagingImplementation(protocol = PROTOCOL)
@Component(name = PID, configurationPolicy = ConfigurationPolicy.REQUIRE, service = {})
public class SseMessagingComponent {

	private static final Logger LOG = Logger.getLogger(SseMessagingComponent.class.getName());

	private volatile SseAuthorizer authorizer;
	private volatile SseInstance instance;
	/** The streams were allowed by the authorizer, not by a gateway in front. */
	private volatile boolean authorized;

	@Reference(name = "authorizer", cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC,
			policyOption = ReferencePolicyOption.GREEDY, unbind = "unsetAuthorizer")
	void setAuthorizer(SseAuthorizer a) {
		authorizer = a;
		authorizerChanged();
	}

	void unsetAuthorizer(SseAuthorizer a) {
		if (authorizer == a) {
			authorizer = null;
		}
		authorizerChanged();
	}

	/**
	 * The open streams were allowed by an authorizer that is gone or replaced: they end, and
	 * what a client asks for again is decided by the one there now, or refused without one.
	 */
	private void authorizerChanged() {
		SseInstance i = instance;
		if (i != null && authorized) {
			i.closeStreams();
		}
	}
	private ServiceRegistration<Servlet> servlet;

	@Activate
	void activate(BundleContext context, Map<String, Object> properties) {
		Map<String, Object> props = new HashMap<>(properties);
		Object mode = props.get("cloudEvents");
		if (mode == null) {
			props.put("cloudEvents", CloudEventConstants.MODE_STRUCTURED);
		} else if (!CloudEventConstants.MODE_STRUCTURED.equalsIgnoreCase(mode.toString())) {
			throw new MessagingException("An sse instance sends structured CloudEvents only, not cloudEvents=" + mode);
		}
		String basePath = basePath(props.get(BASE_PATH));
		Object auth = props.getOrDefault(AUTHORIZATION, AUTHORIZATION_AUTHORIZER);
		boolean gateway;
		if (AUTHORIZATION_GATEWAY.equals(auth)) {
			gateway = true;
		} else if (AUTHORIZATION_AUTHORIZER.equals(auth)) {
			gateway = false;
		} else {
			throw new MessagingException(AUTHORIZATION + " must be " + AUTHORIZATION_AUTHORIZER + " or " + AUTHORIZATION_GATEWAY);
		}
		SseInstance instance = new SseInstance(new MessagingConfiguration(props));
		instance.start(context);
		this.instance = instance;
		this.authorized = !gateway;
		if (gateway) {
			LOG.warning(() -> "SSE instance " + instance.getName() + " checks no authorization (authorization=gateway): its HTTP runtime "
					+ "must be reachable through the gateway only");
		}
		Hashtable<String, Object> sp = new Hashtable<>();
		sp.put(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_PATTERN, basePath + "/*");
		sp.put(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_ASYNC_SUPPORTED, Boolean.TRUE);
		sp.put(HttpWhiteboardConstants.HTTP_WHITEBOARD_SERVLET_NAME, "gecko-messaging-sse-" + instance.getName());
		copy(props, sp, HttpWhiteboardConstants.HTTP_WHITEBOARD_TARGET);
		copy(props, sp, HttpWhiteboardConstants.HTTP_WHITEBOARD_CONTEXT_SELECT);
		servlet = context.registerService(Servlet.class, new SseServlet(instance, gateway ? null : () -> authorizer), sp);
	}

	private static String basePath(Object value) {
		if (value == null || value.toString().isBlank()) {
			throw new MessagingException("An sse instance needs a " + BASE_PATH);
		}
		String p = value.toString().trim();
		if (!p.startsWith("/")) {
			p = "/" + p;
		}
		while (p.endsWith("/")) {
			p = p.substring(0, p.length() - 1);
		}
		if (p.isEmpty() || p.contains("*") || p.contains("/./") || p.contains("/../") || p.endsWith("/..") || p.endsWith("/.")) {
			throw new MessagingException("Invalid " + BASE_PATH + " " + value);
		}
		return p;
	}

	private static void copy(Map<String, Object> from, Hashtable<String, Object> to, String key) {
		Object v = from.get(key);
		if (v != null) {
			to.put(key, v);
		}
	}

	@Deactivate
	void deactivate() {
		try {
			servlet.unregister();
		} catch (IllegalStateException e) {
			// unregistered with the bundle
		}
		instance.stop();
	}

}
