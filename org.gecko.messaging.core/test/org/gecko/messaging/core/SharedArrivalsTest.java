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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SharedArrivalsTest {

	private final SharedArrivals arrivals = new SharedArrivals();

	@Test
	void aMessageOfOneListenerSettlesWithItsCompletion() {
		Object a = new Object();
		Object b = new Object();
		arrivals.arrived(a);
		arrivals.arrived(b);
		assertThat(arrivals.settles(b)).isTrue();
		assertThat(arrivals.settles(a)).isTrue();
	}

	@Test
	void aMessageOfSeveralListenersSettlesWithTheLastCompletion() {
		Object a = new Object();
		arrivals.arrived(a);
		arrivals.arrived(a);
		arrivals.arrived(a);
		assertThat(arrivals.settles(a)).isFalse();
		assertThat(arrivals.settles(a)).isFalse();
		assertThat(arrivals.settles(a)).isTrue();
	}

	@Test
	void aMessageTheFirstListenerCompletedAtOnceIsNotSettledAgain() {
		Object a = new Object();
		arrivals.arrived(a);
		assertThat(arrivals.settles(a)).isTrue();
		arrivals.arrived(a);
		assertThat(arrivals.settles(a)).isFalse();
		// and nothing of it is left for the next one
		Object b = new Object();
		arrivals.arrived(b);
		assertThat(arrivals.settles(b)).isTrue();
	}

	@Test
	void aLostConnectionTakesWhatWasHeldBack() {
		Object a = new Object();
		arrivals.arrived(a);
		arrivals.arrived(a);
		arrivals.clear();
		assertThat(arrivals.settles(a)).isTrue();
	}

}
