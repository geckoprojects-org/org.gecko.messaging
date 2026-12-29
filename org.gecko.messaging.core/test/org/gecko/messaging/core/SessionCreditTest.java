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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.gecko.messaging.core.SessionCredit.Gate;
import org.gecko.messaging.core.SessionCredit.Grant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Credit as totals: a grant lost on the way is made up by the next one. */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class SessionCreditTest {

	@Test
	void theReceiverGrantsWhatItTookAndItsWindowInBatchesOfHalfTheWindow() {
		Grant grant = new Grant(4);
		assertThat(grant.total()).isEqualTo(4);
		assertThat(grant.took()).as("one taken: no grant due").isEqualTo(-1);
		assertThat(grant.took()).as("half the window taken").isEqualTo(6);
		assertThat(grant.took()).isEqualTo(-1);
		assertThat(grant.took()).isEqualTo(8);
	}

	@Test
	void aGrantToldWithAnotherMessageIsNotToldAgain() {
		Grant grant = new Grant(4);
		grant.took();
		grant.announced();
		assertThat(grant.took()).as("one taken since the total was told").isEqualTo(-1);
		assertThat(grant.took()).isEqualTo(7);
	}

	@Test
	void theReceiverNoticesASenderBeyondItsCredit() {
		Grant grant = new Grant(2);
		assertThat(grant.received()).isTrue();
		assertThat(grant.received()).isTrue();
		assertThat(grant.received()).as("a third message with a window of two and none taken").isFalse();
	}

	@Test
	void aReceiverWithoutWindowGrantsNothingAndTakesAll() {
		Grant grant = new Grant(0);
		assertThat(grant.enabled()).isFalse();
		assertThat(grant.took()).isEqualTo(-1);
		for (int i = 0; i < 100; i++) {
			assertThat(grant.received()).isTrue();
		}
	}

	@Test
	void theSenderSendsWithoutCreditUntilTheReceiverGrantsAny() {
		Gate gate = new Gate();
		for (int i = 0; i < 100; i++) {
			assertThat(gate.tryTake()).isTrue();
		}
		assertThat(gate.limited()).isFalse();
	}

	@Test
	void grantsAreTotalsSoThatARepeatedOrLateGrantChangesNothing() {
		Gate gate = new Gate();
		gate.granted(2L);
		assertThat(gate.tryTake()).isTrue();
		assertThat(gate.tryTake()).isTrue();
		assertThat(gate.tryTake()).as("two granted, two sent").isFalse();
		gate.granted(2L);
		gate.granted(1L);
		gate.granted(null);
		assertThat(gate.tryTake()).as("the same and a lower total grant nothing").isFalse();
		gate.granted(3L);
		assertThat(gate.tryTake()).isTrue();
		assertThat(gate.tryTake()).isFalse();
	}

	@Test
	void aSenderWaitingForCreditGoesOnWithTheNextGrant() throws Exception {
		Gate gate = new Gate();
		gate.granted(1L);
		assertThat(gate.take(10, () -> false)).isTrue();
		CompletableFuture<Boolean> second = CompletableFuture.supplyAsync(() -> take(gate));
		Thread.sleep(100);
		assertThat(second).as("waits for credit").isNotDone();
		gate.granted(2L);
		assertThat(second.get(5, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void aSenderWaitingForCreditReturnsWhenTheGateEndsOrItGivesUp() throws Exception {
		Gate gate = new Gate();
		gate.granted(1L);
		gate.tryTake();
		assertThat(gate.take(5, () -> true)).as("gave up").isFalse();
		CompletableFuture<Boolean> waiting = CompletableFuture.supplyAsync(() -> take(gate));
		Thread.sleep(100);
		gate.end();
		assertThat(waiting.get(5, TimeUnit.SECONDS)).as("ended").isFalse();
	}

	/** More sessions whose requester grants nothing than the scheduler replaces carrier threads. */
	@Test
	void virtualThreadsWaitingForCreditLeaveTheOthersRunning() throws Exception {
		List<Gate> gates = new ArrayList<>();
		List<Thread> waiting = new ArrayList<>();
		for (int i = 0; i < 300; i++) {
			Gate gate = new Gate();
			gate.granted(1L);
			gate.tryTake();
			gates.add(gate);
			waiting.add(Thread.ofVirtual().start(() -> take(gate)));
		}
		Thread.sleep(1000);
		CompletableFuture<Void> other = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> other.complete(null));
		try {
			other.get(5, TimeUnit.SECONDS);
		} finally {
			gates.forEach(Gate::end);
			for (Thread t : waiting) {
				t.join(5000);
			}
		}
	}

	private static boolean take(Gate gate) {
		try {
			return gate.take(10, () -> false);
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

}
