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

import static java.lang.annotation.ElementType.PACKAGE;
import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.CLASS;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import org.gecko.messaging.api.replyto.ReplyToPublisher;
import org.osgi.annotation.bundle.Capability;
import org.osgi.namespace.service.ServiceNamespace;

/**
 * Put on the component of a protocol bundle whose instances have the feature {@code replyTo}, next
 * to {@link ProvideMessagingImplementation}: announces the {@link ReplyToPublisher} they register,
 * so that a bundle with a mandatory reference to it resolves.
 */
@Documented
@Retention(CLASS)
@Target({ TYPE, PACKAGE })
@Capability(namespace = ServiceNamespace.SERVICE_NAMESPACE, //
		attribute = "objectClass:List<String>=\"org.gecko.messaging.api.replyto.ReplyToPublisher\"", //
		uses = { ReplyToPublisher.class })
public @interface ProvideReplyTo {
	// no attributes
}
