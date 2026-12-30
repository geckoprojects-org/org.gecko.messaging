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
package org.gecko.messaging.tck;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;

import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;

/**
 * What a JVM holds at one moment: threads by name, objects of the messaging bundles and their
 * client libraries, file descriptors, services and their users. Two of them, taken with rounds of
 * something in between, tell a cache (stays the same) from a leak (grows with the rounds).
 */
final class Remains {

	/** A line of the class histogram: rank, instances, bytes, class. */
	private static final Pattern LINE = Pattern.compile("^\\s*\\d+:\\s+(\\d+)\\s+\\d+\\s+(\\S+)");
	private static final Pattern OURS = Pattern.compile("org\\.gecko\\.messaging\\.(?!tck).*|org\\.eclipse\\.paho.*|com\\.rabbitmq.*"
			+ "|org\\.eclipse\\.jetty\\.(websocket(?!.*MethodHolder)|io).*|org\\.osgi\\.util\\.(promise|pushstream).*|java\\.lang\\.Thread"
			+ "|java\\.util\\.concurrent\\.ScheduledThreadPoolExecutor.*|java\\.util\\.concurrent\\.ThreadPoolExecutor");
	/** Generated parts of names: ids, numbers. */
	private static final Pattern GENERATED = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|[0-9a-f]{8}(?![0-9a-z])|\\d+");

	private final Map<String, Long> counts = new TreeMap<>();

	private Remains() {
	}

	/**
	 * Counts what is there now; forces a garbage collection.
	 *
	 * @param context the bundle context of the test
	 * @return the counts
	 * @throws JMException if the JVM does not tell its objects
	 */
	static Remains now(BundleContext context) throws JMException {
		Remains r = new Remains();
		MBeanServer server = ManagementFactory.getPlatformMBeanServer();
		String histogram = (String) server.invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
				new Object[] { null }, new String[] { String[].class.getName() });
		for (String line : histogram.split("\n")) {
			Matcher m = LINE.matcher(line);
			if (m.find() && OURS.matcher(m.group(2)).matches()) {
				r.add("object " + m.group(2), Long.parseLong(m.group(1)));
			}
		}
		for (Thread t : Thread.getAllStackTraces().keySet()) {
			r.add("thread " + GENERATED.matcher(t.getName()).replaceAll("#"), 1);
		}
		String[] descriptors = new File("/proc/self/fd").list();
		if (descriptors != null) {
			r.add("file descriptors", descriptors.length);
		}
		for (Bundle b : context.getBundles()) {
			ServiceReference<?>[] registered = b.getRegisteredServices();
			for (ServiceReference<?> s : registered == null ? new ServiceReference<?>[0] : registered) {
				String type = ((String[]) s.getProperty(Constants.OBJECTCLASS))[0];
				r.add("service " + type + " of " + b.getSymbolicName(), 1);
			}
			ServiceReference<?>[] used = b.getServicesInUse();
			r.add("services in use by " + b.getSymbolicName(), used == null ? 0 : used.length);
		}
		return r;
	}

	private void add(String what, long count) {
		counts.merge(what, count, Long::sum);
	}

	/**
	 * Compares with an earlier state.
	 *
	 * @param before the earlier state
	 * @param atLeast the least growth to report
	 * @return what grew by that much
	 */
	Map<String, String> grownSince(Remains before, long atLeast) {
		Map<String, String> grown = new TreeMap<>();
		counts.forEach((what, count) -> {
			long was = before.counts.getOrDefault(what, 0L);
			if (count - was >= atLeast) {
				grown.put(what, was + " -> " + count);
			}
		});
		return grown;
	}

}
