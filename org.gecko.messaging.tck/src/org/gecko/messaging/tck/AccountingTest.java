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

import static org.assertj.core.api.Assertions.assertThat;
import static org.gecko.messaging.api.MessagingConstants.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;

import org.gecko.messaging.api.MessageContext;
import org.gecko.messaging.api.dto.SubscriptionDTO;
import org.gecko.messaging.api.runtime.MessageServiceRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.osgi.util.promise.Promise;

/**
 * No message is lost silently (#54): with a {@link Ledger}, what was sent, what arrived, what
 * failed and what the instance counted as dropped add up, and the counters of the runtime DTO
 * say the same as the ledger.
 */
public class AccountingTest extends AbstractMessagingTest {

	private static final int SENDERS = 4;
	private static final int MESSAGES = 250;
	/** Publishes of one sender outstanding at once: within the send window of every binding. */
	private static final int OUTSTANDING = 10;

	/** Several senders at once to one subscriber that keeps up: everything arrives, in the order of each sender. */
	@Test
	void everyMessageOfSeveralSendersArrivesInTheOrderOfItsSender(TestReporter reporter) throws Exception {
		String channel = tck.channel("accounting", "all");
		MessageContext context = builder().channel(channel).extensionEntry(EXTENSION_QOS, tck.has(FEATURE_QOS) ? QOS_AT_LEAST_ONCE : null)
				.buildContext();
		Ledger ledger = new Ledger();
		track(subscription.subscribe(context)).forEach(ledger::received);
		tck.settle();
		publish(ledger, context, 0);
		tck.await("every message: " + ledger, () -> ledger.received() == ledger.sent());
		reporter.publishEntry("ledger", tck.filter() + " " + ledger);
		assertThat(ledger.sent()).isEqualTo((long) SENDERS * MESSAGES);
		assertThat(ledger.failed()).as("failed publishes: %s", ledger).isZero();
		assertThat(ledger.outOfOrder()).as("messages out of the order of their sender: %s", ledger).isZero();
		assertThat(ledger.duplicates()).as("duplicates without a lost connection: %s", ledger).isZero();
		assertThat(ledger.foreign()).as("messages nobody sent: %s", ledger).isZero();
		SubscriptionDTO dto = dto(channel);
		assertThat(dto.receivedMessages).as("receivedMessages of the DTO").isEqualTo(ledger.sent());
		assertThat(dto.droppedMessages).as("droppedMessages of the DTO").isZero();
	}

	/**
	 * A subscriber slower than the senders with a small latest-wins buffer: what does not arrive
	 * is what the instance counts as dropped, not one message more.
	 */
	@Test
	void whatASlowSubscriberDoesNotGetIsCountedAsDropped(TestReporter reporter) throws Exception {
		String channel = tck.channel("accounting", "dropped");
		MessageContext context = builder().channel(channel).extensionEntry(EXTENSION_QOS, tck.has(FEATURE_QOS) ? QOS_AT_MOST_ONCE : null)
				.extensionEntry(EXTENSION_BUFFER_SIZE, 8).extensionEntry(EXTENSION_QUEUE_POLICY, "DISCARD_OLDEST").buildContext();
		Ledger ledger = new Ledger();
		track(subscription.subscribe(context)).forEach(m -> {
			ledger.received(m);
			LockSupport.parkNanos(2_000_000L);
		});
		tck.settle();
		// about 2000 messages per second to a subscriber that takes 500
		publish(ledger, context, 2_000_000L);
		tck.await("received or dropped: " + ledger, () -> ledger.settled() + dto(channel).droppedMessages >= ledger.sent());
		tck.settle();
		SubscriptionDTO dto = dto(channel);
		reporter.publishEntry("ledger", tck.filter() + " " + ledger + ", counted as dropped " + dto.droppedMessages);
		assertThat(ledger.failed()).as("failed publishes: %s", ledger).isZero();
		assertThat(ledger.duplicates()).as("duplicates: %s", ledger).isZero();
		assertThat(ledger.outOfOrder()).as("out of order: %s", ledger).isZero();
		assertThat(dto.droppedMessages).as("a subscriber four times slower than the senders drops").isPositive();
		assertThat(dto.droppedMessages).as("missing messages are the dropped ones: %s", ledger).isEqualTo(ledger.missing());
		assertThat(dto.receivedMessages).as("receivedMessages of the DTO counts the dropped ones too").isEqualTo(ledger.sent());
	}

	/** Every sender on a thread of its own publishes MESSAGES messages, with a pause after each. */
	private void publish(Ledger ledger, MessageContext context, long pauseNanos) throws Exception {
		List<Thread> threads = new ArrayList<>();
		List<Throwable> errors = new ArrayList<>();
		for (int s = 0; s < SENDERS; s++) {
			Ledger.Sender sender = ledger.sender();
			Thread t = new Thread(() -> {
				Semaphore outstanding = new Semaphore(OUTSTANDING);
				try {
					for (int n = 0; n < MESSAGES; n++) {
						ByteBuffer payload = sender.next(64);
						outstanding.acquire();
						Promise<Void> p = sender.published(payload, publisher.publish(builder().content(payload).buildMessage(), context));
						p.onResolve(outstanding::release);
						if (pauseNanos > 0) {
							LockSupport.parkNanos(pauseNanos);
						}
					}
					outstanding.acquire(OUTSTANDING);
				} catch (Throwable e) {
					synchronized (errors) {
						errors.add(e);
					}
				}
			}, "tck-sender-" + s);
			threads.add(t);
			t.start();
		}
		for (Thread t : threads) {
			t.join(tck.timeout() * 4);
		}
		assertThat(errors).as("errors of the senders").isEmpty();
	}

	private SubscriptionDTO dto(String channel) {
		for (SubscriptionDTO s : tck.service(MessageServiceRuntime.class).getRuntimeDTO().subscriptions) {
			if (channel.equals(s.channel.name)) {
				return s;
			}
		}
		throw new AssertionError("no subscription on " + channel + " in the runtime DTO");
	}

}
