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
package org.gecko.messaging.core.outgoing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.gecko.messaging.core.outgoing.OutgoingBytes.Message;
import org.gecko.messaging.core.outgoing.OutgoingBytes.Receiver;
import org.junit.jupiter.api.Test;

/** Who is dropped when too much waits, and what counts. */
class OutgoingBytesTest {

	private final OutgoingBytes outgoing = new OutgoingBytes(100);
	private final List<String> dropped = new ArrayList<>();

	@Test
	void aMessageForManyCountsOnceUntilTheLastHasIt() {
		Message m = outgoing.message(80);
		List<Receiver> all = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			Receiver r = outgoing.receiver(() -> dropped.add("r"));
			r.add(m);
			all.add(r);
		}
		outgoing.check();
		assertThat(dropped).isEmpty();
		assertThat(outgoing.waiting()).isEqualTo(80);
		all.subList(1, 10).forEach(r -> r.done(m));
		assertThat(outgoing.waiting()).isEqualTo(80);
		all.get(0).done(m);
		assertThat(outgoing.waiting()).isZero();
	}

	@Test
	void theReceiverWithTheMostWaitingIsDroppedAndOnlyThatOne() {
		Receiver fast = outgoing.receiver(() -> dropped.add("fast"));
		List<Message> held = new ArrayList<>();
		Receiver[] slow = new Receiver[1];
		slow[0] = outgoing.receiver(() -> {
			dropped.add("slow");
			held.forEach(slow[0]::done);
		});
		for (int i = 0; i < 4; i++) {
			Message m = outgoing.message(30);
			fast.add(m);
			slow[0].add(m);
			held.add(m);
			outgoing.check();
			fast.done(m);
		}
		assertThat(dropped).containsExactly("slow");
		assertThat(outgoing.waiting()).isZero();
	}

	@Test
	void aDroppedReceiverGetsTimeToLetGo() {
		Receiver a = outgoing.receiver(() -> dropped.add("a"));
		Receiver b = outgoing.receiver(() -> dropped.add("b"));
		Message large = outgoing.message(90);
		a.add(large);
		b.add(outgoing.message(20));
		outgoing.check();
		outgoing.check();
		assertThat(dropped).containsExactly("a");
		// but not the others the time to go beyond the limit
		b.add(outgoing.message(85));
		outgoing.check();
		assertThat(dropped).containsExactly("a", "b");
		a.done(large);
		outgoing.check();
		assertThat(dropped).containsExactly("a", "b");
	}

}
