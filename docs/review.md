# Review

**Status: plan only. Nothing has been reviewed or measured yet.**

The review covers all code of this workspace: API, core, every binding, the TCK, the scripts in
`ci/` and `docker/`, and the CI. Generated code is not part of it.

## 1 Procedure

1. Start conditions are met (below).
2. The project lead is told **and can switch the model first**. The review starts after the
   answer.
3. Findings are collected without changing anything. Every finding goes into the table of
   section 14.
4. Findings are fixed by severity. Every defect gets a test that shows it first.
5. All tests, all TCK runs and all measurements are repeated and compared with the values from
   before the review.

The code is split into blocks, each read by an independent reviewer that does not know the
earlier reasoning: (A) core: instance, buffers, send window, reconnect; (B) core: reply-to,
sessions, whiteboard; (C) MQTT 5 and MQTT 3.1.1; (D) AMQP; (E) WebSocket and hub; (F) SSE;
(G) Typed Event bridge; (H) API, manifests, TCK, build and CI.

### Start conditions

- [ ] No open issue that changes behaviour
- [ ] Unit tests and all thirteen TCK runs green (§15.5 of the specification)
- [ ] Specification and guide match the code
- [ ] Baseline measured (section 7): the last numbers are of 2026-11-12, before the session
      series (#31–#51) and the send window of #53

## 2 Code quality

| ID | Check | How |
|---|---|---|
| R-1 | No useless code: dead code, unused parameters, redundant checks, comments that say nothing | reading, compiler warnings |
| R-2 | Nothing is computed per message that is needed once | walk the path of a publish and of a received message; count allocation per message (P-1) |
| R-3 | One change leads to one rebuild: a configuration update, a handler coming or going | test counts activations and `service.changecount` per event |
| R-4 | Little duplicated code between the bindings, and between MQTT 5 and MQTT 3.1.1 | PMD CPD |
| R-5 | JDK means instead of own ones where they need no more resources | reading of every helper class |
| R-6 | One task per class; the core does not depend on a binding; a binding needs only the SPI of the core | reading, package dependencies |
| R-7 | Every exception names cause, consequence and remedy; none is swallowed | every `catch` and every `throw` |

## 3 Resources and life cycle

| ID | Check | How |
|---|---|---|
| R-10 | Everything is released, also on failure: services, streams, connections, threads, timers, class loaders, queues at the broker | pairs of acquire and release; dynamics test (section 8) |
| R-11 | Components are not deactivated and activated needlessly, at start and on configuration changes | test counts activations for several start orders |
| R-12 | Every thread and every hand-over between threads has a documented reason (§14.5) | list of all threads idle and under load, per binding; hand-overs per message (P-1) |
| R-13 | The settings by scenario (§8: edge, default, high throughput) are measured | section 7 |
| R-14 | Reserved memory is bounded per subscription, per session, per instance and in sum | calculation from the bounds of §14.5; run with a small heap |
| R-15 | The payload is not copied on its way unless the protocol needs it | count copies per message (P-1) |

## 4 Concurrency

| ID | Check | How |
|---|---|---|
| R-20 | Every shared field is immutable, `volatile` with one writer, or guarded by exactly one lock | table of all mutable fields with their guard |
| R-21 | No foreign code (handler, promise callback, framework call, client library) runs under a lock | every lock |
| R-22 | No wait without a deadline; no pinned carrier thread with `workerThreads=virtual` | every wait; JFR events for virtual threads |
| R-23 | Check and act are atomic at every bound and counter | every bound (send window, buffers, in-flight limits, session counts) |
| R-24 | No protocol thread waits for the application | reading; `LoadTest` stalled-subscriber profile on every binding |

Known critical places: the send window and its control queue (#53), end of a session against
its last messages (#49, #51), release of credit in reply-many (#27), reconnect against
close, the exchange of whiteboard handlers.

## 5 Delivery guarantees

What the specification promises, checked where it breaks. Every test of this section keeps a
**ledger**: each message carries sender and sequence number; at the end sent, received,
reported as failed and counted as dropped add up.

| ID | Check | How |
|---|---|---|
| G-1 | The guarantees are written down per binding and QoS: loss, duplicates, order | table in the specification (§8, §13.1); gaps are findings |
| G-2 | No silent loss: a message that does not arrive is a failed promise of the sender or a count in a DTO (`droppedMessages`) | ledger on every binding, every queue policy |
| G-3 | QoS 1 loses nothing across a lost connection, a broker restart, a slow or half-open line | `TcpProxy` and `BrokerControl` of the TCK (§15.3), with the ledger; duplicates counted |
| G-4 | A resolved publish promise means what §6 says (accepted by the broker at QoS 1) | cut the connection between send and acknowledgement |
| G-5 | Every request ends: one response, a failure or the timeout. Reply-many and sessions end with all messages or with a reported loss (§9.7, `replysessioncount`) | ledger of requests under fault injection; no pending promise at the end |
| G-6 | Order per channel holds with several worker threads and across a reconnect | ledger |
| G-7 | `BLOCK` never loses, `FAIL` reports, `DISCARD_OLDEST` counts, whole groups with `groupHeader` | ledger per policy with a slow subscriber |
| G-8 | A handler that throws: the fate of the message is defined, the subscription and the other handlers go on | test per binding |
| G-9 | Closing an instance: what was accepted is sent or reported; the fate of what waits in buffers is documented | close under load, with the ledger |
| G-10 | Messages for a subscriber that is away (persistent session, durable queue), where the binding offers it | test or documented as not offered |
| G-11 | Limits at the edge: payload of 0 bytes, exactly `maxMessageSize`, one byte more; many and long headers; channel names with every permitted character | TCK |
| G-12 | Random sequences of subscribe, publish, request, close and reconfigure against the memory binding as the model | model-based test with a printed seed |
| G-13 | Foreign clients: `mosquitto_pub`/`sub`, a second AMQP client, a CloudEvents SDK read and write what we write and read | interoperability test, optional |
| G-14 | The counters of the runtime DTOs match the ledger | every ledger test compares |

## 6 Security

Basis: OWASP Top 10, ASVS and §14 of the specification. For every item: what was checked, with
which test, with which result. "Not affected" needs a reason.

| ID | Check |
|---|---|
| S-1 | **Reply channels:** a requester cannot make a responder publish to a channel of its choice outside the reply space; wildcards and control characters in `replyTo`, correlation and session ids (§14.2) |
| S-2 | **Channels:** names from outside never become a wildcard subscription, leave the base path (WebSocket, SSE) or reach an OSGi filter |
| S-3 | **Envelopes:** CloudEvents JSON with deep nesting, huge numbers, duplicate keys, wrong types; no class is loaded by a name from outside (§14.3, Typed Event bridge) |
| S-4 | **Headers:** line breaks and control characters in headers, content type, SSE fields; no forged log lines |
| S-5 | **Sizes:** no size from outside decides an allocation unchecked; `maxMessageSize` on receipt on every binding |
| S-6 | **Growth:** no map or cache grows with values from outside: sessions, correlation ids, re-queue memory, reply subscriptions |
| S-7 | **Held resources:** sessions that never close, requests never answered, slow WebSocket and SSE clients, reply-many without credit are bounded and released (lease, timeouts) |
| S-8 | **Overload** ends with a fast refusal; afterwards the instance works normally |
| S-9 | **Access:** hub and SSE defaults (`localhost`, `Origin`, `SseAuthorizer`); nothing is reachable for a moment during a reconfiguration |
| S-10 | **TLS:** certificate and host name verified on every binding; no setting switches it off silently |
| S-11 | **Credentials:** in no service property, DTO, log or exception (§14.4) |
| S-12 | **Defaults:** every unsafe setting must be set on purpose and is documented |
| S-13 | **Supply chain:** dependencies, SBOM, rights of the CI and of the Jenkins gate, signatures |
| S-14 | **A broker that misbehaves:** oversized frames, unknown packets, a flood of redeliveries do not exhaust the client |

## 7 Performance

Three stages. Only the first runs in every build.

**Stage 1, counting tests in the CI** (deterministic, memory binding or the core without a
broker):

| ID | Counted | Per |
|---|---|---|
| P-1 | allocated bytes, copies of the payload, hand-overs between threads, lock acquisitions | published message, received message |
| P-2 | the same | request with one response; message of a reply-many stream; message of a session |
| P-3 | messages on the wire | request, reply-many stream, session (control messages included) |
| P-4 | threads and timers | idle instance; after `close` |
| P-5 | activations, `service.changecount` | configuration update, handler registered and unregistered |

**Stage 2, load profiles, optional** (`load.bndrun`, as today):

| ID | Change |
|---|---|
| P-10 | Profiles for request/response, reply-many and sessions under load |
| P-11 | Profiles for SSE, the hub and the Typed Event bridge |
| P-12 | Results written to a file per run (binding, scenario, profile, numbers), so that runs can be compared |
| P-13 | Three rounds after a warm-up, median and range instead of one run |
| P-14 | Many: 1, 100, 10 000 subscriptions; 1 to 100 instances; payloads of 64 B, 1 KiB, 64 KiB, 1 MiB |

Asserted remains robustness only. Times are reported.

**Stage 3, measurement round by hand**, result as a page of the documentation with date,
machine and limitations:

| ID | Setup | Measured |
|---|---|---|
| P-20 | Every binding (memory, mqtt, mqtt3, amqp, websocket, sse, hub, Typed Event bridge) × scenario (edge, default, high throughput) | throughput, latency p50/p99/max, CPU time and allocation per message |
| P-21 | Containers with limits: 512 MB/2 CPU, 128 MB/1 CPU, 96 MB/half a CPU; without limit for comparison | the same, RSS after start and after load, peak, heap after GC, threads, loaded classes, time to the first message |
| P-22 | Platform against virtual worker threads | the same |
| P-23 | A real edge device (Raspberry Pi), if one is at hand | P-20 for mqtt and memory |
| P-24 | Endurance run, optional | heap, threads, descriptors at start and end; ledger of section 5 |

Rules: count instead of timing where possible. Never a single run. Variants alternate (A-B-A-B).
Load generator and instance on separate fixed cores; the brokers too. The memory binding and
the core without a broker come first, otherwise the broker is what is measured. A difference
within the range is none. The machine is shared: measurement windows are agreed beforehand.

## 8 Dynamics

Things come and go under load, in many rounds, in random order with a printed seed. Afterwards
nothing is left and nobody else has noticed.

| ID | What fluctuates |
|---|---|
| D-1 | Configurations: instances created, updated and deleted |
| D-2 | Whiteboard: reply-to and session handlers registered and unregistered |
| D-3 | Subscriptions and sessions opened, closed and abandoned half-way |
| D-4 | Adapters: every binding bundle (mqtt, mqtt3, amqp, websocket, hub, sse, typedevent) and the core stopped, updated and started |
| D-5 | The broker: connection lost and back, broker restarted |
| D-6 | Clients of hub and SSE connecting and leaving without a goodbye |
| D-7 | All of the above at once |

Compared before and after each run:

| Resource | How |
|---|---|
| Threads and timers | counted by name, after a quiet period |
| Heap | after a forced GC; histogram of our classes |
| Class loaders of stopped bundles | a weak reference is cleared |
| Service registrations and services in use | asked from the framework |
| Runtime DTOs | no subscription, session or handler left |
| Descriptors | `/proc/<pid>/fd` |
| The broker | Mosquitto: clients and subscriptions; RabbitMQ: connections, channels, queues and consumers (reply queues above all) |
| Open operations | every promise resolved or failed, every stream closed |
| Bystanders | ledger of subscriptions and requests that have nothing to do with the change: no loss, no failure |

A remainder that stays the same over the rounds is a cache, one that grows is a leak: two
different numbers of rounds are compared. A short form (memory binding, few rounds) runs in the
CI, the bindings with a broker in their TCK run, the long form is optional.

## 9 Interfaces and OSGi

| ID | Check | How |
|---|---|---|
| R-60 | Exported is only what others need; nothing internal in API signatures | list of exported packages with a reason each |
| R-61 | Package versions follow semantic versioning; `@ProviderType` and `@ConsumerType` are right | bnd baselining from the first release on |
| R-62 | Manifests: import ranges neither too narrow nor too wide; no optional import that fails at run time | every manifest; start with the smallest set of bundles |
| R-63 | Every bundle can be stopped, updated and restarted without leftovers | D-4 |
| R-64 | Several instances and several bindings in one framework do not disturb each other | test; D-7 |
| R-65 | Runs on Felix and Equinox | TCK on both |
| R-66 | Start order: configuration before bundle, bundle before configuration, broker not there at start | test |

## 10 Behaviour by specification

| ID | Check | How |
|---|---|---|
| R-70 | Every MUST is implemented or documented as a deviation | §16 complete and current |
| R-71 | For every skipped TCK test it is settled whether it does not apply or is a gap | per feature and binding (§15.2) |
| R-72 | All bindings behave alike; differences are in §13 | same tests for all; table of differences |
| R-73 | Guide, specification and Javadoc say the same as the code: every setting exists, every default is right | comparison by script |

## 11 Quality of the tests

| ID | Check | How |
|---|---|---|
| R-80 | The tests find defects | mutation tests (PIT) for the core |
| R-81 | Branch coverage, above all of the failure paths; gaps have a reason | JaCoCo (today: 30 % instructions as the gate) |
| R-82 | No flaky test, no fixed sleep where an event can be awaited | 50 repetitions, also on a busy machine; MQTT runs one after the other (shared client ids) |
| R-83 | Inputs nobody thought of | fuzzing of the CloudEvents envelope, headers and channel names (Jazzer) |

## 12 Operation

| ID | Check | How |
|---|---|---|
| R-90 | Logs: right levels, no flood during a broker outage or under attack | count lines in D-5 and S-7 |
| R-91 | Failures: no memory, no descriptors, expired certificate, refused credentials, ACL refusal of the broker | a test each; afterwards work goes on or the reason is named |
| R-92 | Renewed TLS stores are picked up as documented | test |
| R-93 | The DTOs show what an operator needs: backlog, drops, blocked time, reconnects, sessions | G-14 |
| R-94 | Clock: leases and timeouts do not depend on the wall clock | reading |

## 13 Formal matters

| ID | Check | How |
|---|---|---|
| R-100 | License headers, `LICENSE`, `NOTICE`, licenses of all dependencies compatible with EPL-2.0 | Eclipse Dash |
| R-101 | Release: POM data, signatures, sources, Javadoc, reproducible build, no snapshot dependency | dry run |
| R-102 | `SECURITY.md`, `CONTRIBUTING.md`, change log, migration guide current | reading |
| R-103 | Every example of the guide compiles and runs | examples as tests |
| R-104 | Javadoc of the API complete and true | Javadoc check in the build |

A second opinion: another model without the earlier reasoning for sections 3 to 6, a human for
the architecture and every finding of severity high.

## 14 Results

None yet.

| Finding | Check | Severity | Place | Description | Fixed with | Test |
|---|---|---|---|---|---|---|

Severity: **high** (security hole, leak, race, wrong result, loss), **medium** (needless
consumption, misleading message, deviation from the documentation), **low** (readability).

The review is complete when every check has a result, no finding of severity high or medium is
open and all tests and TCK runs are green.
