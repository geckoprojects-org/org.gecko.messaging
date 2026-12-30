# Gecko Messaging Specification

Version 2.0 draft — API packages `org.gecko.messaging.api*` version 1.0.0
(`MessagingConstants.MESSAGING_SPECIFICATION_VERSION = "1.0.0"`).

Status: specification draft, written spec-first against the reference implementation in this
workspace. Requirements are those of OSGi RFP 0192 (Messaging); RFC 0246 was the earlier draft.
Where this document and the code of the reference implementation disagree, the code was taken
and the difference is listed in [17 Open Issues](#17-open-issues).

The key words MUST, MUST NOT, SHOULD, SHOULD NOT and MAY are to be interpreted as described in
RFC 2119.

---

## 1 Introduction

Applications talk to many messaging systems: MQTT brokers on the edge, AMQP brokers in the data
centre, WebSocket hubs towards browsers. Each comes with its own client library, threading model,
reconnect logic and vocabulary. This specification defines one asynchronous, protocol-neutral API
for sending messages to channels and receiving them from channels, and a way for an
implementation to say exactly what it can do.

The API lives in `org.gecko.messaging.api` and its sub-packages. It is designed so that it can
become an OSGi specification later: service properties and capabilities already use the
`osgi.messaging` namespace.

### 1.1 Essentials

- **Protocol neutral** — one API for MQTT 5, MQTT 3.1.1, AMQP 0-9-1, WebSocket and an in-JVM
  broker; application code does not import a client library.
- **Asynchronous** — publishing returns an OSGi `Promise`; subscribing returns an OSGi
  `PushStream`.
- **Features announced, never assumed** — every instance announces its features in the service
  property `osgi.messaging.feature`; anything not announced fails with
  `FeatureNotSupportedException`.
- **Instances** — a messaging instance is one configuration (one connection) exposed as a set of
  services with common properties; many instances may coexist.
- **Connection owned by the instance** — reconnects with exponential backoff and jitter;
  subscriptions are restored before the instance reports `CONNECTED`.
- **Request/response** — reply-to on the requesting side (`ReplyToPublisher`) and as a whiteboard
  on the answering side.
- **Acknowledgement** — filter, function or manual acknowledgement; reject with re-queue (queues
  only) at most once.
- **Introspection** — runtime DTOs and a connection listener whiteboard.
- **CloudEvents** — optional binary or structured content mode per instance.
- **Secure by default** — bounded resources, restricted reply channels, no credentials in
  service properties, hardened envelope parsing.
- **TCK** — one protocol-neutral TCK that tests every announced feature and that every feature not
  announced fails.

### 1.2 Entities

| Entity | Description |
|---|---|
| Messaging instance | One configuration of a protocol binding: a connection, its subscriptions and its services. Identified by `osgi.messaging.name`. |
| Channel | The address of messages: topic, queue or exchange, depending on protocol. |
| Channel extension | A second address part, e.g. an AMQP routing key. |
| `Message` | Immutable payload (`ByteBuffer`) plus `MessageContext`. |
| `MessageContext` | Immutable metadata: channel, content type, correlation, reply-to, headers, extensions. |
| `MessageContextBuilder` | Prototype-scoped service building contexts and messages; adaptable to specialised builders. |
| `MessagePublisher` | Publishes messages asynchronously. |
| `MessageSubscription` | Subscribes to channels, returns `PushStream<Message>`. |
| `ReplyToPublisher` | Sends a request and receives one or many responses. |
| `ReplyToSingleSubscriptionHandler`, `ReplyToManySubscriptionHandler` | Whiteboard services answering requests. |
| `MessageServiceRuntime` | Introspection: `MessagingRuntimeDTO`, `ConnectionState`. |
| `ConnectionListener` | Whiteboard service receiving `ConnectionEvent`s. |
| Feature | A named capability of an instance (`FEATURE_*` in `MessagingConstants`). |
| Extension | A key of `MessageContext.getExtensions()` that asks for an option, e.g. QoS. |
| Protocol binding | A bundle implementing the specification for one protocol. |

### 1.3 Synopsis

A protocol binding registers a Declarative Services component per factory configuration. Each
component creates one messaging instance, which registers its services with the instance
properties and starts connecting. A client selects an instance by filter, e.g.
`(osgi.messaging.name=sensors)`, and checks `osgi.messaging.feature` before it relies on a
feature.

To send, the client obtains a builder (prototype scope, or the builder handed to
`MessagePublisher.publish(Function)`), builds a `Message` with channel, payload and options, and
publishes it. The returned promise resolves when the message is handed over, or fails.

To receive, the client calls `MessageSubscription.subscribe` and connects a terminal operation to
the stream. The instance subscribes on the broker, delivers messages through a bounded buffer and
restores the subscription after every reconnect. Closing the stream ends the subscription.

For request/response, the client calls `ReplyToPublisher.publishWithReply`; an answering party
registers a reply-to handler whose `osgi.messaging.target` selects the instance.

---

## 2 Messaging Instance

### 2.1 Lifecycle

1. A configuration is created for the factory PID of a binding (§13). The configuration MUST
   contain `osgi.messaging.name`; otherwise construction fails with `MessagingException`.
2. The instance validates its configuration (unknown `cloudEvents` mode, missing `uri` for
   network bindings, unsupported binding options, TLS stores that cannot be read, §2.2.1) and
   fails activation on errors. With
   `cloudEvents=binary` on a protocol without headers, start fails with a `MessagingException`
   naming `cloudEvents=structured` as the alternative.
3. `start` registers the services (§2.3), opens the `ConnectionListener` tracker and, if
   `replyToSubscription` is announced, the reply-to whiteboard, then schedules the first connect
   attempt immediately.
4. `stop` (deactivation) closes the whiteboard, fails waiting reply-to exchanges and takes the
   subscriptions of the instance itself (reply channels, sessions) off the broker, fires
   `CLOSED`, unregisters the services, closes every subscription stream (normal close event),
   disconnects and releases all threads. The subscriptions of the application are not
   unsubscribed on the broker: a session the broker keeps (MQTT `cleanStart=false`) keeps them,
   which is what it is kept for; the generated reply channels are new with each start and would
   pile up in it.

Threads: one scheduler thread (timeouts), one thread for the time of a connect attempt, so
that no timeout runs late while the instance connects, at most `workerThreads` delivery
threads, which run the subscription streams and the handlers, and one thread for promise
callbacks and connection events, started on demand — all time out after 30 s idle. With
`workerThreads=virtual` delivery runs on a virtual thread per task. An implementation MUST NOT
run protocol driver reconnects in parallel to its own (§10).

**Blocking handlers.** A stream handler or reply-to handler that blocks holds a worker for that
time: with `workerThreads` platform threads, that many blocking handlers hold back every other
subscription of the instance. A stream handler never holds a protocol thread (§8, acknowledged
when taken). A reply-to handler does in one case: with more than `bufferSize` requests of it in
flight the receiving thread runs the handler itself (§9.3), and a handler that blocks then holds
every delivery of the connection. Promise
callbacks and connection events run apart from the workers, so a handler that waits for a
promise of its own instance — a request inside a stream handler — cannot wait for itself. Slow
or blocking handlers belong on `workerThreads=virtual` or an instance of their own.

### 2.2 Configuration

Common keys, read by `MessagingConfiguration` and `AbstractMessagingInstance`. Protocol keys are
listed per binding in §13. Numeric values may be given as numbers or strings.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `osgi.messaging.name` | String | required | Instance name, unique in the framework. |
| `uri` | String | binding specific | Connection URI. Required for `mqtt`, `mqtt3`, `amqp`, `websocket`. |
| `username` | String | — | User name. |
| `.password` / `password` | String | — | Password; `.password` (private property) is read first. |
| `tls.keystore` | String | — | Path of the key store with the client certificate and its key (§2.2.1). |
| `.tls.keystore.password` / `tls.keystore.password` | String | — | Its password, also of the key; the private property is read first. |
| `tls.keystore.type` | String | `PKCS12` | Its type. |
| `tls.truststore` | String | trust of the JVM | Path of the trust store with the certificates to trust (§2.2.1). |
| `.tls.truststore.password` / `tls.truststore.password` | String | — | Its password; the private property is read first. |
| `tls.truststore.type` | String | `PKCS12` | Its type. |
| `clientId` | String | instance name | Stable client identity on the broker. |
| `connectTimeout` | long ms | `10000` | Deadline of one connect attempt, including handshake; also of an MQTT subscribe and a WebSocket channel session. |
| `reconnectDelay` | long ms | `1000` | First backoff of the reconnect cycle (at least 10). |
| `reconnectMaxDelay` | long ms | `30000` | Largest backoff (at least `reconnectDelay`). |
| `reconnectBackoff` | String | `exponential` | How the backoff grows per attempt: `exponential`, `linear` or `fixed` (case-insensitive) (§10.2). |
| `reconnectMultiplier` | number | `2` | Factor of `exponential`, at least 1. |
| `reconnectGrowthAttempts` | long | `0` | Attempts after which the backoff stays at its last value; `0` grows up to `reconnectMaxDelay`. |
| `reconnectMaxAttempts` | long | `100` | Failed attempts in a row after which the instance gives up (`CLOSED`); `0` never gives up. |
| `reconnectStableAfter` | long ms | `30000` | How long a connection must hold before the backoff starts over. |
| `replyTimeout` | long ms | `30000` | Default wait of a `ReplyToPublisher` for a response. |
| `replyManyChannel` | String | `shared` | `shared`: requests with many responses that name no reply channel use the generated channel of the instance; `own`: each gets a generated channel and a subscription of its own (§9.1). |
| `replyChannelPrefix` | String | `osgi/messaging/reply/<clientId>` | Prefix of generated reply channels. |
| `replyToAllowed` | String (comma-separated), String[] or Collection | `osgi/messaging/reply/` and, if set, `replyChannelPrefix` + `/` | Prefixes a reply-to channel of a received request must start with to be answered; `*` allows any (§9.6). A configured prefix matches as given: end it with the separator to allow a subtree. |
| `sessionChannelAllowed` | as `replyToAllowed` | as `replyToAllowed` | Prefixes the channel a responder names in the `accept` of a duplex session must start with; `*` allows any (§9.7). The extension `osgi.messaging.replyTo.sessionChannelAllowed` adds prefixes per session. |
| `cloudEvents` | String | `none` | `none`, `binary` or `structured` (case-insensitive) (§11). |
| `cloudEvents.acceptPlain` | Boolean | `false` | With CloudEvents, also deliver received messages that are no CloudEvent, unchanged (§11.1). |
| `cloudEvents.source` | String | `/osgi/messaging/<name>` | `source` of plain messages sent as CloudEvents. |
| `cloudEvents.type` | String | `org.gecko.messaging.message` | `type` of plain messages sent as CloudEvents. |
| `workerThreads` | int or `virtual` | `4` (min 1) | Delivery and handler threads; `virtual` for a virtual thread per task. |
| `bufferSize` | int | `1024` (min 1) | Buffer of each subscription stream; in-flight limit of each reply-to handler. |
| `bufferBytes` | long | `16777216` (16 MiB) | Payload bytes of each subscription buffer. |
| `queuePolicy` | String | `BLOCK` (all bindings) | Policy of a full subscription buffer: `BLOCK`, `DISCARD_OLDEST`, `FAIL`. |
| `publishWindow` | int | `100` | Upper bound of the send window of the stream publishes and control messages (§6.1); the protocol's limit applies below it, for single publishes too. |
| `streamPublishFailures` | String | `stop` | A failed message of a stream publish ends it (`stop`) or is skipped and counted (`continue`, §6.1). |
| `publishAwaitConnection` | long ms | `0` (off) | How long a single publish waits for the connection instead of failing at once (§6.2). |
| `publishAwaitMessages` | int | `100` (min 1) | Messages that may wait for the connection at once (§6.2); also the responses (§9.3) and single publishes (§6.1) that may wait for the send window. |
| `publishAwaitBytes` | long | `1048576` (1 MiB) | Payload bytes that may wait for the connection at once (§6.2); also of the responses (§9.3) and single publishes (§6.1) that may wait for the send window. |
| `streamPublishAwaitConnection` | Boolean | `false` | A stream publish waits while the instance is not connected instead of failing its messages (§6.1). |
| `context.channel` | String | — | Default channel for `subscribe(null)` and publishing without channel. |
| `context.channelExtension` | String | — | Default channel extension (with `context.channel`). |
| `context.contentType` | String | — | Default content type of the default context. |
| `context.contentEncoding` | String | — | Default content encoding of the default context. |
| `context.extension.<key>` | any | — | Extension entry `<key>` of the default context. |

**Checked at activation.** A value that is no number, or one that cannot be meant, fails the
activation and not the first call that needs it: `connectTimeout`, `replyTimeout`, `bufferSize`,
`bufferBytes`, `publishWindow`, `publishAwaitMessages`, `publishAwaitBytes`, `sessionLease`,
`minSessionLease`, `maxSessionLease` at least 1; `publishAwaitConnection`, `maxSessions` at least 0;
`workerThreads` a number from 1 or `virtual`; `queuePolicy` one of its three names;
`streamPublishFailures` `stop` or `continue`;
`cloudEvents.acceptPlain`, `streamPublishAwaitConnection` `true` or `false`. Names of values are
read without regard to case, in every locale. An entry of `replyToAllowed` or
`sessionChannelAllowed` that is empty counts as not given; without any entry the default applies.
`reconnectMaxAttempts` counts the attempts that failed in a row, the first connect included, and
a connection lost before `reconnectStableAfter` as one of them.

The default context is used when `subscribe(MessageContext)` gets `null`, or when a published
message has no context; a context without channel takes the configured channel. With neither, the
operation fails with `MessagingException("No channel given and none configured")`.

#### 2.2.1 TLS

An instance connects over TLS when its `uri` has a TLS scheme (`ssl`, `wss`, `amqps`, per
binding §13). Without further configuration the broker is authenticated against the trust of
the JVM, and the instance presents no certificate.

- `tls.truststore` names the certificates the instance trusts instead of the trust of the JVM —
  a broker with a certificate of a private authority, without changing the JVM-wide trust store.
- `tls.keystore` names the client certificate and key the instance presents when the broker asks
  for one (mutual TLS).
- Either store alone is valid.
- The host name of the broker is always checked against its certificate; there is no key to
  turn the check off, and none to trust every certificate.
- The stores are read once, when the instance is created. A store that cannot be read (missing,
  wrong password, wrong type), a key store without a private key and a trust store without a
  trusted certificate fail activation with a `MessagingException` naming the path — not the
  first connect. A changed store is taken with the next configuration update.
- On a `uri` without TLS scheme any `tls.*` key is a configuration error and fails activation:
  a certificate nobody asks for protects nothing, and silently ignoring it would hide that.
- A refused handshake (no or an unknown client certificate, a broker certificate the instance
  does not trust, a host name that does not match) is a failed connect attempt of the reconnect
  cycle (§10.2), not a fatal error: the other side may be corrected.

### 2.3 Services and Service Properties

Every instance MUST register:

| Service | Condition | Scope |
|---|---|---|
| `MessagePublisher` | always | singleton |
| `MessageSubscription` | always | singleton |
| `MessageContextBuilder` | always | prototype (`PrototypeServiceFactory`) |
| `MessageServiceRuntime` | always | singleton |
| `ReplyToPublisher` | feature `replyTo` announced | singleton |

All services of an instance carry the same properties:

| Property | Constant | Type | Value |
|---|---|---|---|
| `osgi.messaging.name` | `MESSAGING_NAME_PROPERTY` | String | Instance name. |
| `osgi.messaging.provider` | `MESSAGING_PROVIDER_PROPERTY` | String | `gecko`. |
| `osgi.messaging.protocol` | `MESSAGING_PROTOCOL_PROPERTY` | String[] | Protocol name, e.g. `{"mqtt"}`. |
| `osgi.messaging.feature` | `MESSAGING_FEATURE_PROPERTY` | String[] | Announced features (§3). |
| `osgi.messaging.maxMessageSize` | `MESSAGING_MAX_MESSAGE_SIZE_PROPERTY` | Long | Largest payload in bytes; only if the instance limits it. |
| `uri` | — | String | The URI **without user info**. |
| every other configuration key | — | as configured | Except keys starting with `.`, `component.`, `service.`, `objectClass`, null values and secret keys (§14.4). |

A consumer MUST NOT assume a feature is present without checking `osgi.messaging.feature`, e.g.
`(&(osgi.messaging.name=sensors)(osgi.messaging.feature=acknowledge))`.

### 2.4 Capabilities

A binding bundle provides (annotation `ProvideMessagingImplementation` in core):

- `osgi.implementation;osgi.implementation=osgi.messaging;version:Version=1.0.0;osgi.messaging.protocol:List<String>=<protocol>`
- `osgi.service;objectClass:List<String>="org.gecko.messaging.api.MessagePublisher,org.gecko.messaging.api.MessageSubscription,org.gecko.messaging.api.MessageContextBuilder,org.gecko.messaging.api.runtime.MessageServiceRuntime"`

A consumer bundle SHOULD require an implementation with `@RequireMessaging` (package
`org.gecko.messaging.api.annotations`), optionally `@RequireMessaging(protocol = "mqtt")`; it
generates a requirement on `osgi.implementation=osgi.messaging` in the version range of the
specification, filtered by protocol if given (`osgi.messaging.protocol=*` otherwise). The TCK
bundle carries it without a protocol, every run project (§15.4) with its own.

---

## 3 Features

A feature is a capability an instance announces in `osgi.messaging.feature`. Features are **per
instance**: the configuration may change them (structured CloudEvents adds content type, headers
and reply-to on any protocol, §11). Using a feature that is not announced MUST fail with
`FeatureNotSupportedException` whose `getFeature()` names the feature — before anything is sent
or subscribed. `publish` and `publishWithReply` report it as failed promise; `subscribe` and
`publishWithReplyMany` throw it at once.

| Constant | Value | Meaning | Required by (checked in `Features`) |
|---|---|---|---|
| `FEATURE_PUBLISH_SUBSCRIBE` | `publishSubscribe` | Topics: every subscriber receives. | `osgi.messaging.channelType=topic` |
| `FEATURE_ORDERED` | `ordered` | The messages one sender publishes to one channel with one quality of service reach a receiver in the order published, see below. | announced only; `replyToMany` and `replyToSession` are offered only with it |
| `FEATURE_POINT_TO_POINT` | `pointToPoint` | Queues: one receiver per message. | `osgi.messaging.channelType=queue` |
| `FEATURE_WILDCARD` | `wildcard` | Wildcards in subscription channels. | a whole channel segment `+`, `#` or `*` (segments split on `/` and `.`) on subscribe |
| `FEATURE_CHANNEL_EXTENSION` | `channelExtension` | Channel extensions (routing keys). | `getChannelExtension() != null` |
| `FEATURE_CONTENT_TYPE` | `contentType` | Content type and encoding travel. | `contentType` or `contentEncoding` set on publish |
| `FEATURE_HEADERS` | `headers` | Application headers travel. | non-empty headers on publish |
| `FEATURE_QOS` | `qos` | QoS 1 and 2. | `osgi.messaging.qos` other than 0 |
| `FEATURE_TIME_TO_LIVE` | `timeToLive` | Message expiry. | `osgi.messaging.timeToLive` set on publish |
| `FEATURE_RETAIN` | `retain` | Retained messages. | `osgi.messaging.retain=true` on publish |
| `FEATURE_AUTO_CREATE` | `autoCreate` | Channels created on demand. | `osgi.messaging.autoCreate=true` |
| `FEATURE_DURABLE` | `durable` | Channels/subscriptions survive the client. | `osgi.messaging.durable=true` |
| `FEATURE_ACKNOWLEDGE` | `acknowledge` | Manual acknowledgement and rejection. | acknowledge filter/function/manual/post consumers/`requeueOnReject` on subscribe; `adapt(AcknowledgeMessageContextBuilder.class)` |
| `FEATURE_REPLY_TO` | `replyTo` | Reply-to with a single response; correlation id and reply-to travel. | `correlationId` or `replyTo` set on publish; `ReplyToPublisher` registered |
| `FEATURE_REPLY_TO_MANY` | `replyToMany` | Reply-to with a stream of responses; announced only with `ordered`. | `publishWithReplyMany`; binding of a `ReplyToManySubscriptionHandler` |
| `FEATURE_REPLY_TO_SUBSCRIPTION` | `replyToSubscription` | The reply-to whiteboard. | whiteboard opened |
| `FEATURE_REPLY_TO_SESSION` | `replyToSession` | Duplex sessions (§9.7); announced with `ordered`, `replyTo`, `replyToSubscription`, `headers` and `generateReplyChannel`. | `openSession`; binding of a `ReplyToSessionHandler` |
| `FEATURE_GENERATE_CORRELATION_ID` | `generateCorrelationId` | Missing correlation id of a request is generated. | request without correlation id |
| `FEATURE_GENERATE_REPLY_CHANNEL` | `generateReplyChannel` | Missing reply channel of a request is generated. | request without reply-to |
| `FEATURE_CLOUD_EVENTS` | `cloudEvents` | Messages are CloudEvents. | a `CloudEventMessageContext` on publish; `adapt(CloudEventMessageContextBuilder.class)` |

**Order.** An instance that announces `ordered` delivers the messages one sender publishes to one
channel with one quality of service to a receiver in the order they were published. The feature
says what the protocol keeps; the implementation adds nothing to it: nothing is sorted on
receipt, and an instance without `ordered` is not made to look ordered. What needs the order —
a stream of responses (`replyToMany`) and a session (`replyToSession`) — is announced only with
it, so that it is refused when the instance is used and not found out in operation. The order is
not said of:

- completeness: ordered is not without gaps. A message of QoS 0, or one a broker drops from a
  full queue, is missing and the others keep their order,
- messages of different quality of service on one channel (MQTT orders per topic and QoS),
- a queue with several receivers,
- a message that was re-queued or given back to its queue, and a message the broker or the
  client sends again after a connection loss (QoS 1 and above): it may come after later ones,
- messages published before and after a connection loss, unless the broker kept the session.

The order holds up to the consumer: a subscription stream hands its messages to its consumer one
at a time and in the order received, and so do the streams of a session and of
`publishWithReplyMany`. The handlers of the reply-to whiteboard are called for several requests
at a time (§9); only the messages within one session keep their order there. An ordinary
subscription is never refused for a missing order: an application that depends on it asks for
the feature, for example in the target filter of its reference.

Publishing keeps the order on every instance: messages go to the protocol in the order of the
calls, and a stream is published in the order of its elements (§6.1).

Further rules:

- QoS 0 (`QOS_AT_MOST_ONCE`) MUST always be accepted. A QoS value that is not an integer in
  0..2 fails with `FeatureNotSupportedException` for `qos`.
- An unknown value of `osgi.messaging.channelType` fails with `FeatureNotSupportedException`.
  `getFeature()` returns a `FEATURE_*` name or, for a value no feature covers (an unknown channel
  type), the extension key carrying it (`osgi.messaging.channelType`).
- A builder that cannot be adapted fails with the feature name (`acknowledge`, `cloudEvents`).
- A binding MAY refuse in addition what a feature cannot express, through the hook
  `checkContext(MessageContext, boolean publish)`, called after the feature check for every publish
  and subscribe and before anything is sent. Example: AMQP refuses QoS 2 (`qos`) and a queue with
  a channel extension (`channelExtension`) with `FeatureNotSupportedException`.
- Extension keys outside the standard set are implementation specific and are ignored by
  bindings that do not know them.

---

## 4 Channels

### 4.1 Channel Types

The extension `osgi.messaging.channelType` (`EXTENSION_CHANNEL_TYPE`) selects the type; without
it the instance default applies, which for all bindings of this workspace is a topic.

| Constant | Value | Semantics |
|---|---|---|
| `CHANNEL_TYPE_TOPIC` | `topic` | Publish-subscribe: every matching subscription receives each message. |
| `CHANNEL_TYPE_QUEUE` | `queue` | Point-to-point: each message goes to one of the subscriptions of the queue (competing consumers). |

Publisher and subscriber of a queue MUST both use the channel type `queue`. Mapping per binding:

| Binding | Topic | Queue |
|---|---|---|
| memory | MQTT-style topic | broker queue, round robin over all subscriptions of the name |
| mqtt, mqtt3 | MQTT topic | shared subscription `$share/<sharedGroup>/<channel>`, default group `messaging` (all instances compete); locally round robin over subscriptions of the same filter; a queue publish is a plain topic publish, so topic subscribers of the same name receive it too |
| amqp | routing key on the topic exchange (`exchange`, default `amq.topic`), one exclusive server-named queue per subscription | named queue on the default exchange |
| websocket | URL path below the base URI | not supported |

### 4.2 Wildcards

Wildcards are allowed in subscription channels only, on instances announcing `wildcard`. Without
the feature, a subscription whose channel has a whole segment `+`, `#` or `*` MUST fail with
`FeatureNotSupportedException` (`wildcard`), since the protocol would take the symbol literally.

| Binding | Separator | Single level | Multi level |
|---|---|---|---|
| memory | `/` | `+` | `#` |
| mqtt, mqtt3 | `/` | `+` | `#` |
| amqp | `.` | `*` | `#` |
| websocket | — | — | — |

A message received through a wildcard subscription MUST carry the concrete channel it was
published to (MSG260).

### 4.3 Channel Extension

`MessageContextBuilder.channel(name, extension)` sets a channel extension; requires
`channelExtension`. On AMQP the channel names an exchange (type `topic`) and the extension is the
routing key (wildcards allowed on subscribe); a received message carries the exchange as channel
and the concrete routing key as extension. On memory a subscription with extension receives only
messages with an equal extension. A queue has no extension (AMQP refuses it).

### 4.4 Auto-Create and Durable

| Extension | Type | Effect |
|---|---|---|
| `osgi.messaging.autoCreate` (`EXTENSION_AUTO_CREATE`) | Boolean | `true`: create the channel if missing. Requires `autoCreate`. |
| `osgi.messaging.durable` (`EXTENSION_DURABLE`) | Boolean | `true`: the channel or subscription survives the client. Requires `durable`. |

On AMQP, `autoCreate=true` declares the queue (on publish and subscribe) or the exchange of a
channel extension, once per connection, with the `durable` flag; `durable=true` also sends
persistent messages (delivery mode 2). Without `autoCreate` AMQP uses existing exchanges/queues
only ("do not auto-create"). MQTT, memory and WebSocket create channels implicitly; `false` has no
effect there. MQTT session persistence is configured with `cleanStart`/`sessionExpiryInterval`
(§13.2), not with `durable`.

---

## 5 Messages and Contexts

### 5.1 Message

`Message.payload()` MUST return a new read-only buffer over the same content, positioned at the
start, on every call; an empty payload is an empty buffer, never `null`. `getContext()` is never
`null`. Messages are immutable; a built message copies the remaining bytes of the given buffer.

### 5.2 MessageContext

| Method | Content | Received from |
|---|---|---|
| `getChannel()` | topic, queue or exchange | the concrete channel received on |
| `getChannelExtension()` | e.g. routing key | AMQP routing key with extension subscriptions |
| `getContentType()`, `getContentEncoding()` | payload description | protocol field / user property / envelope |
| `getCorrelationId()` | assigns response to request | protocol field / envelope |
| `getReplyToChannel()` | where responses go | protocol field / envelope |
| `getHeaders()` | application headers; values `String`, `Number`, `Boolean` | MQTT 5 user properties, AMQP headers, CloudEvents extensions |
| `getExtensions()` | options for the implementation, not transmitted as headers | e.g. `osgi.messaging.qos` of the received message |

Contexts are immutable; all maps are unmodifiable and never `null`. Values a protocol cannot carry
are `null`. A protocol carrying strings only (MQTT user properties) delivers every header value as
`String`. Every context of the implementation is an `AcknowledgeMessageContext`; received
CloudEvents have a `CloudEventMessageContext` (§11).

Standard extension keys (prefix `osgi.messaging.`):

| Constant | Key | Type | Used on |
|---|---|---|---|
| `EXTENSION_QOS` | `osgi.messaging.qos` | Integer 0/1/2 | publish, subscribe, received |
| `EXTENSION_TIME_TO_LIVE` | `osgi.messaging.timeToLive` | Long ms | publish |
| `EXTENSION_RETAIN` | `osgi.messaging.retain` | Boolean | publish, received (MQTT) |
| `EXTENSION_AUTO_CREATE` | `osgi.messaging.autoCreate` | Boolean | publish, subscribe |
| `EXTENSION_DURABLE` | `osgi.messaging.durable` | Boolean | publish, subscribe |
| `EXTENSION_CHANNEL_TYPE` | `osgi.messaging.channelType` | String `topic`/`queue` | publish, subscribe |
| `EXTENSION_REPLY_TIMEOUT` | `osgi.messaging.replyTo.timeout` | Long ms | reply-to request (removed before sending) |

### 5.3 MessageContextBuilder

The builder service MUST be registered with prototype scope; a builder is not thread safe. Obtain
one per user (`@Reference(scope = ReferenceScope.PROTOTYPE_REQUIRED)`) or use
`MessagePublisher.publish(Function)`, which hands over a fresh builder. A builder obtained through
`ServiceObjects` is given back with `ungetService`: the framework holds every one that is not,
until the bundle stops. One builder serves for any number of messages, one after the other.

- `buildContext()` / `buildMessage()` reset the builder to its initial state.
- `withContext(ctx)` replaces all values with those of `ctx`, including acknowledgement settings
  and CloudEvent attributes; later calls override.
- `content(ByteBuffer)` takes position..limit without changing the buffer;
  `content(T, Function<T,ByteBuffer>)` maps a typed object.
- `header(key, value)` accepts `String`, `Number`, `Boolean`; any other type MUST fail with
  `IllegalArgumentException`; `null` removes. `extensionEntry(key, null)` removes.
- `isAdaptable(type)` / `adapt(type)`: adapting to `AcknowledgeMessageContextBuilder` requires
  `acknowledge`, to `CloudEventMessageContextBuilder` requires `cloudEvents`; otherwise `adapt`
  throws `FeatureNotSupportedException` naming that feature. No other type is adaptable
  (implementation types are not part of the contract). The adapted builder shares the state;
  `messageContextBuilder()` returns to the base builder.

```java
Message m = builder.channel("sensors/t1")
    .contentType("application/json")
    .header("unit", "C")
    .extensionEntry(MessagingConstants.EXTENSION_QOS, MessagingConstants.QOS_AT_LEAST_ONCE)
    .content(ByteBuffer.wrap(json))
    .buildMessage();
```

---

## 6 Publishing

`MessagePublisher` methods:

| Method | Context used |
|---|---|
| `publish(Message)` | the message context (default context if it has none) |
| `publish(Message, String channel)` | the message context with the channel replaced |
| `publish(Message, MessageContext)` | the given context replaces the message context; only the payload is used; `null` → message context |
| `publish(Function<MessageContextBuilder, Message>)` | a fresh builder is handed to the function |

Pipeline, in this order (`AbstractMessagingInstance.publish`); every failure is reported as a
failed promise, never thrown:

1. Resolve the context and the default channel (§2.2).
2. Feature check (§3), then the binding's `checkContext`.
3. Size check: a payload larger than the binding limit fails with `MessagingException`.
4. Connection check: while not `CONNECTED`, publishing MUST fail with `MessagingException`.
   Messages are not buffered for a reconnect — unless the instance is configured to wait for the
   connection (§6.2, off by default).
5. CloudEvents encoding if configured (§11), then hand-over to the protocol.

The promise MUST resolve when the message is handed over: with QoS ≥ 1 (MQTT) or publisher
confirms (AMQP, QoS 1) when the broker confirmed it, otherwise when it was written to the
connection. A broker nack fails it.

**Quality of service** (`osgi.messaging.qos`): `0` at most once (send-and-forget), `1` at least
once (send-and-forward, duplicates possible), `2` exactly once. Without the extension the binding
default applies (configuration `qos`, default `1` for MQTT and AMQP).

**Time-to-live** (`osgi.messaging.timeToLive`, ms): MQTT 5 message expiry interval in seconds,
rounded up, at least 1; AMQP `expiration` in ms.

**Retain** (`osgi.messaging.retain=true`): the broker keeps the last message of a topic for later
subscribers; an empty payload clears it (MQTT, memory). Not on queues.

**Size limits**: an instance that limits payloads SHOULD announce the limit in
`osgi.messaging.maxMessageSize` and MUST fail a larger publish before sending (MSG205). MQTT,
MQTT 3.1.1, AMQP and WebSocket limit to `maxMessageSize` (default 1 MiB), sent and received; the
in-memory binding has no limit. The limit is that of the payload: a payload of exactly the
announced size MUST arrive at an instance with the same limit. What a protocol counts besides
(topic, properties, frame header) gets room of its own: the MQTT bindings accept packets of
`maxMessageSize` plus 128 KiB, and MQTT 5 refuses a publish whose channel and headers exceed
that room.

### 6.1 Publishing a Stream

`publish(PushStream<? extends Message>)` and `publish(PushStream<? extends Message>, MessageContext)`
publish every message of a stream in its order, through the pipeline above, each to the channel
of its context or with the given context.

- **Send window.** The stream publishes of an instance share one window of messages not yet
  handed over; the thread delivering a stream waits for room, never a thread of the protocol. The
  window is the protocol's own limit — the point where its client refuses a publish — at most
  `publishWindow` (default 100), and asked for every message, so that a new limit after a
  reconnect applies:

  | Binding | Limit |
  |---|---|
  | mqtt | the broker's receive maximum from its CONNACK (65535 when not sent) |
  | mqtt3 | `maxInflight` of the client |
  | amqp, websocket, memory | none: `publishWindow` |

  On a binding with a limit of its own (mqtt, mqtt3) single `publish` calls count against that
  limit too, together with the streams: the client would refuse the message beyond it, whoever
  published it. A single publish that finds no room does not block and does not fail: it waits, on
  no thread, and goes out in its order when room is given back, before the next message of a
  stream. At most `publishAwaitMessages` messages and `publishAwaitBytes` payload bytes wait;
  beyond that the promise fails at once with a `MessagingException`. What waits fails when the
  instance stops or gives up connecting. On the other bindings a single publish is not counted.
  With `publishAwaitConnection` (§6.2) a stream also waits for the connection, at most that long,
  on the thread delivering it, and behind the single publishes waiting for the connection; a
  message for which the instance did not connect in time fails as any failed message.
- **Result.** The promise resolves with the number of messages handed over once the stream has
  ended and every message is settled. With `streamPublishFailures=stop` (default) the first
  failure of a message fails the promise and closes the stream; with `continue` a failed message
  is skipped and counted in `MessagingRuntimeDTO.streamPublishFailures` — also every message
  while the instance is disconnected. A failure of the stream itself always fails the promise.
  Closing the stream ends the publishing.
- **Waiting for the connection** (`streamPublishAwaitConnection=true`, default `false`). While
  the instance is not `CONNECTED`, the thread delivering the stream waits — as for room in the
  window — instead of failing the message; the source holds the messages, nothing is buffered
  by the instance. The stream goes on once the instance is connected and its subscriptions are
  restored (as for §6.2), and fails when the instance is closed. A message already handed over when the connection breaks fails as above (`stop` or
  `continue`). A synchronous source (`PushStreamProvider.streamOf`) waits on the thread that
  called `publish`; give it a thread of its own (`buffer()`).
- **Passing a subscription on.** `publish(subscription.subscribe(a).map(f), contextOfB)` relays
  from one channel or broker to another, throttled end to end: with §8 the source acknowledges a
  message only once the relay has taken it.
- **Threads.** Room in the window is made by promise callbacks, which run on a thread of their
  own, apart from the workers: a stream delivered by the workers cannot wait for itself. A
  stream published in a promise callback or a connection listener of the instance is delivered
  on that very thread: as long as there is room it goes out, and when it would have to wait, for
  room or for the connection, it fails with a `MessagingException` instead of waiting for
  ever and holding every callback of the instance with it. Such a stream is published on
  another thread. On virtual workers nothing waits on a monitor (window, connection, buffer):
  any number of them may wait without holding the others up.

TCK: `StreamPublishTest`; load profiles `aStreamPublishedAtFullSpeedStaysWithinTheWindow` and
`requestsWithAStreamOfResponses` (§15.6); core `SendWindowTest`;
`AwaitConnectionTest.aStreamPublishWaitsForTheConnectionWhenConfigured`.

### 6.2 Waiting for the Connection

By default a publisher learns of a missing connection at once (§6 step 4) and decides itself. A
publisher that would only retry — one that publishes as soon as it gets the service, while the
instance is still `CONNECTING`, or that should ride out a short reconnect — can leave that to
the instance (GitHub #20):

- `publishAwaitConnection` (ms, default `0` = off): a single publish while the instance is not
  `CONNECTED` waits at most that long. Its promise resolves when the message is handed over after
  the (re)connect, as in §6, and fails with `MessagingException` when the time is up, when the
  instance stops or when it gives up connecting.
- **Bounded.** At most `publishAwaitMessages` (default 100) messages of together at most
  `publishAwaitBytes` (default 1 MiB) payload bytes wait; a publish beyond the bounds fails at
  once. The instance holds the payload until then, it does not copy it.
- **Order.** Waiting messages go out in their order once the instance is connected, after its
  subscriptions are restored and before the `CONNECTED` event; a publish made while messages
  wait queues behind them, so nothing published later overtakes them. They go out within the
  send window of §6.1, never more than the protocol takes; each waits there for its turn (on no
  thread: the next goes out when one is handed over).
  While the subscriptions are being restored the instance already is `CONNECTED`; with
  `publishAwaitConnection` a publish in that moment waits too, so that a message to a channel the
  instance subscribes itself is not sent before the subscription is back.
- **No thread of its own.** The timeouts run on the scheduler of the instance; the messages go
  out on the thread that connected or that settled the previous one.
- `MessagingRuntimeDTO.awaitingPublishes` is the number of messages waiting now.

Checks 1 to 3 of §6 run at once: a message the instance would refuse anyway fails at once. A
waiting message is encoded (CloudEvents) when it goes out.

Neither option changes what a publish gives: a message handed over when the connection breaks
fails as before, and QoS 0 stays send-and-forget. The services of an instance stay registered
while it is not connected (§2.3), so that subscriptions survive a reconnect; waiting for the
connection is the publisher's choice of the instance, not a change of the service.

TCK: `AwaitConnectionTest` (a sibling of the instance under test, created through Configuration
Admin); core unit tests for timeout, bounds and stop.

---

## 7 Subscribing

`subscribe(String channel)` subscribes with defaults; `subscribe(MessageContext)` with channel and
options (QoS, channel type, acknowledgement); `null` uses the configured default context. Unlike
publishing, `subscribe` checks the context at once and throws: `FeatureNotSupportedException` for
a feature not announced (wildcards, queues, acknowledgement, ...), `MessagingException` for a
context without channel. What happens later on the broker fails the stream.

Rules:

- The subscription is made when a terminal operation connects to the stream and ends when the
  stream is closed (the broker subscription is removed).
- If the instance is connected, the subscription MUST be in place on the broker when the terminal
  operation returns; messages published afterwards are received. If not connected, it is made
  on the next connect.
- A subscription MUST survive connection losses; the instance restores it after every reconnect
  before it reports `CONNECTED`. Connection changes are not stream events; they go to
  `ConnectionListener`s (§10).
- The stream fails only if the subscription cannot be made or restored (broker refusal, broker
  cancellation, fatal connect failure, a failing consumer); it is closed normally when the
  instance stops.
- Messages of one subscription are delivered in the order received.
- **Own publications (echo).** An instance receives what it publishes to a channel it has
  subscribed itself, like any other subscriber; publisher and subscriber are not told apart. This
  is defined behaviour, not a loop: two components of one framework sharing an instance reach each
  other only so, and MQTT (`noLocal` off) and AMQP (every bound queue) behave alike. An
  implementation MUST NOT suppress it. Nothing is published again because of it; feedback arises
  only where something publishes in reaction to a received message (§9.8).
- A message the instance cannot decode (e.g. an invalid CloudEvent) is dropped, rejected without
  re-queue and logged without stack trace.

**Buffers and back-pressure**: each stream has a buffer, bounded in messages and in payload
bytes (a single larger message is taken into an empty buffer), with a queue policy and a fixed
push-back of 0, drained on the worker threads of the instance. Its memory is taken as it fills.
A subscription sets its own buffer with extensions, bounded by the instance (a larger value or an
unknown policy fails the subscribe with `MessagingException`):

| Extension | Default (instance) | |
|---|---|---|
| `osgi.messaging.bufferSize` | `bufferSize` | messages, at most the instance's |
| `osgi.messaging.bufferBytes` | `bufferBytes` | payload bytes, at most the instance's |
| `osgi.messaging.queuePolicy` | `queuePolicy` | `BLOCK`, `DISCARD_OLDEST`, `FAIL` |
| `osgi.messaging.groupHeader` | — | header marking the first message of a group (`true`), see below |

| Queue policy | Full buffer |
|---|---|
| `BLOCK` (default) | delivery waits for room. With broker flow control (§8, acknowledged when taken) the buffer of at least the broker window never fills; without it (QoS 0, WebSocket) the delivering thread waits — counted in `SubscriptionDTO.blockedMillis` |
| `DISCARD_OLDEST` | latest wins: the oldest buffered message is discarded, counted in `droppedMessages` and rejected without re-queue. With `groupHeader` whole groups are discarded — the oldest message and every following one up to the next group start, and when that empties the buffer, also what arrives of that group later — so that nothing reaches the stream without its group start, e.g. a key frame of a video stream |
| `FAIL` | the stream fails |

**The end of the stream** has a place of its own in the buffer and never waits for room: who
ends a subscription — `stop()`, a timer, a thread of the protocol — is not held by an application
that does not take its messages. What is buffered stays for the stream, the end goes behind it.
A delivery waiting for room (`BLOCK`) returns, and what arrives after the end is settled as
abandoned (§8).

A video stream next to commands on one instance: the video subscription with a small buffer,
`DISCARD_OLDEST` and `groupHeader`, the command subscription with the instance defaults.

**Buffers of the application.** The buffer of a subscription belongs to the flow control with
the broker (§8): its settings are the ones above, its queue and policy cannot be replaced. An
application that wants parallel processing, an executor of its own or a different order buffers
behind it with the PushStream API, e.g.
`stream.buildBuffer().withExecutor(executor).withParallelism(4).build()`; a buffer built so is
the application's, with the PushStream defaults (32 messages, `FAIL`) unless it sets others.

---

## 8 Acknowledgement

Requires `acknowledge`. A subscription configures it with
`builder.adapt(AcknowledgeMessageContextBuilder.class)`. The modes are decided in this order:

| Mode | Builder method | Behaviour |
|---|---|---|
| Function | `acknowledgeFunction(Consumer<Message>)` | Called before the stream with the message's `AcknowledgeHandler`. If it decides nothing the message is acknowledged; a rejected message does not enter the stream. |
| Filter | `acknowledgeFilter(Predicate<Message>)` | Accepted → acknowledged and streamed; refused → rejected, not streamed. |
| Manual | `manualAcknowledge()` | The consumer calls `acknowledge()`/`reject()` on `((AcknowledgeMessageContext) m.getContext()).getAcknowledgeHandler()`. Messages still open when the stream closes are rejected. |
| Automatic | — | Acknowledged when the stream takes the message from the subscription buffer. |

Further options: `requeueOnReject(boolean)` (re-queue instead of dead-letter/discard),
`postAcknowledge(Consumer)` and `postReject(Consumer)` (called after the decision; failures are
logged).

`AcknowledgeHandler`: only the first `acknowledge()`/`reject()` has an effect and returns `true`;
later calls return `false`. `getAcknowledgeState()` is `RECEIVED`, `ACKNOWLEDGED`, `REJECTED`, or
`UNSUPPORTED` when the message has no acknowledgement.

**Re-queue only on queues, at most once.** `requeueOnReject` takes effect on point-to-point
subscriptions only: on a topic a message published again would reach every subscriber, so a
reject on a topic never re-queues. A message MUST be re-queued at most
`Acknowledger.MAX_REQUEUES = 1` times (fixed, not configurable); a reject with re-queue of a
message that was re-queued before drops it. A function or filter that throws rejects the message
**without** re-queue. A message arriving for an already closed subscription is rejected, with
re-queue only on a queue.

| Binding | Acknowledge | Reject | Re-queue (queues) | "Re-queued before" detected by |
|---|---|---|---|---|
| memory | no-op | drop | route again to the next subscriber of the queue | redelivery counter |
| mqtt | PUBACK/PUBREC (`messageArrivedComplete`, manual acks on) | acknowledge and drop | publish again to the queue topic, acknowledge original | user property `requeued` |
| mqtt3 | as mqtt | as mqtt | as mqtt | fingerprint (topic + payload) in a set of at most 1024 (`REQUEUE_MEMORY`) |
| amqp | `basicAck` | `basicNack` without requeue | `basicNack` with requeue | broker `redelivered` flag (also set after a lost connection) |
| websocket | not supported | — | — | — |

**Acknowledged when taken (flow control).** The protocol hears of an accepted message only once
the stream has taken it from the subscription buffer, also when a function or filter accepted it
before: until then the message holds a place of the broker's flow control (`receiveMaximum`
mqtt, the broker's in-flight limit mqtt3, `prefetch` amqp). A slow or stalled subscriber thereby
throttles the broker instead of blocking a thread of the protocol (which, on MQTT, would stop
the keep-alive and drop the connection), and a buffer at least as large as that window never
fills. Where several local subscriptions share one broker subscription (§13.2), the message is
completed once every one has taken and decided it. A message still in the buffer when the
subscription ends is rejected, with re-queue on a queue, also when the consumer closes the stream
while a delivery waits for room in a full `BLOCK` buffer (that delivery returns); one a
`DISCARD_OLDEST` buffer discards is counted as dropped and rejected without re-queue. Without broker flow control (QoS 0, AMQP
auto-ack, WebSocket) the queue policy applies; WebSocket reads further frames only while fewer
than `bufferSize` messages are in flight and the buffer of every `BLOCK` subscription of the channel
has room for a message of `maxMessageSize` (with `bufferBytes` below it: one message at a time). That holds the messages back at the hub, it does not
slow the sender: the bundled hub queues a bounded number of frames for a session
(`maxOutgoingFrames`) and closes one that falls further behind. The instance then opens the
session of that channel anew, logs a warning and counts it; the messages of that channel sent
meanwhile are lost, the other channels of the instance and the connection are not touched. A
publisher receives its own messages back and is closed in the same way if it does not read them:
the publish then fails. MQTT flow control is per
connection: a slow subscription holds back the QoS ≥ 1 messages of every subscription of its
instance, so slow consumers belong in an instance of their own.

**The window follows the buffer.** Nothing blocks and nothing overflows as long as

> `bufferSize` ≥ receive window and `bufferBytes` ≥ receive window × largest message.

The instance therefore lowers a configured receive window to `bufferSize` (logged once at INFO)
instead of trusting the configuration. For bytes it depends on what is configured, when
window × `maxMessageSize` exceeds `bufferBytes`:

- the window is not configured and `bufferBytes` is: the window follows it,
  `bufferBytes / maxMessageSize`, at least 1 (logged once at INFO) — the bytes are bounded on
  purpose;
- the window is configured, or only `maxMessageSize` is: the window stays, logged once as a
  WARNING — the byte bound protects the heap, and the queue policy applies when it is reached.
  A `maxMessageSize` is an upper bound as a rule, and a window for the largest message would
  slow down the usual ones (throughput over a link is about window / round trip);
- nothing is configured: the defaults stay (100 × 1 MiB against 16 MiB, the largest message is
  rarely the usual one), logged at FINE.

The effective window is `receiveWindow` of the
runtime DTO and of each `SubscriptionDTO` (`0` where the client sets none).

| Binding | Window | Follows the buffer |
|---|---|---|
| mqtt | `receiveMaximum`, one per connection, fixed at CONNECT | lowered to the instance's `bufferSize`; a subscription or response stream with a smaller own buffer (`BLOCK`, `FAIL`) cannot lower it and is warned about |
| amqp | `prefetch`, per subscription channel | lowered to the instance's `bufferSize` and to each subscription's own `bufferSize`; the shared reply channel keeps the instance's, a smaller response-stream buffer is warned about (once) |
| mqtt3 | the broker's in-flight limit (e.g. Mosquitto `max_inflight_messages`), not set by the client | no adjustment, `receiveWindow` is `0`: keep `bufferSize` at least the broker's limit |
| websocket | reads further frames only while fewer than `bufferSize` are in flight and every `BLOCK` buffer of the channel has room | aligned by construction, `receiveWindow` `0` |
| memory | none | — |

Settings by scenario (MQTT/AMQP; measured with `LoadTest`, `LOAD_INSTANCE=tck-load-edge` /
`tck-load-high` in the `load.bndrun` of the run projects):

| Scenario | Settings |
|---|---|
| Low load / edge | window (`receiveMaximum`/`prefetch`) 30, `bufferSize` 30, `bufferBytes` 4 MiB, `maxMessageSize` 128 KiB, `workerThreads` 2 |
| Default | window 100, `bufferSize` 1024, `bufferBytes` 16 MiB, `maxMessageSize` 1 MiB, `workerThreads` 4 |
| High throughput | window 1000, `bufferSize` 2048, `bufferBytes` 64 MiB, `maxMessageSize` 64 KiB, `workerThreads=virtual`, `publishWindow` 500 |
| Telemetry/video, loss acceptable | QoS 0, `DISCARD_OLDEST`, `groupHeader` for video (§7) |
| A slow consumer among fast ones | an instance of its own (MQTT: one window per connection) |

Measured 2026-11-12 (one local machine, Mosquitto and RabbitMQ in containers, `LOAD_SCALE=1`):
in every scenario all seven profiles of `LoadTest` (§15.6) passed on both bindings — nothing lost,
order kept, no reconnect, no failed stream. The profiles run at fixed rates, so they show
robustness rather than capacity; where the scenarios differ:

| | mqtt edge | mqtt default | mqtt high | amqp edge | amqp default | amqp high |
|---|---|---|---|---|---|---|
| Stream publish at full speed (msg/s) | 6100 | 9400 | 8000 | 5800 | 5200 | 5300 |
| Commands next to a video stream, latency p50 / p99 (ms) | 141 / 400 | 26 / 47 | 25 / 47 | 120 / 224 | 21 / 43 | 24 / 29 |

The edge settings cost latency when a second stream competes (two worker threads, small window),
not robustness. A larger window does not raise the rate of a single stream on one machine: the
broker and the subscriber are the limit, the window only decides how much is outstanding.

---

## 9 Reply-To

### 9.1 Requesting: ReplyToPublisher

Registered when `replyTo` is announced.

| Method | Result |
|---|---|
| `publishWithReply(Message[, MessageContext])` | `Promise<Message>` with the first response; fails with `TimeoutException` after the reply timeout, and with `MessagingException` at once on a response carrying `replyerror`. Every failure goes through the promise. |
| `publishWithReplyMany(Message[, MessageContext])` | `PushStream<Message>`; requires `replyToMany` (`FeatureNotSupportedException` thrown at once). The request is published when the stream is connected. The stream ends with the response carrying header `replycomplete=true` (not part of the stream) or when the consumer closes it; it fails with `MessagingException` if that response also carries `replyerror`, and with `TimeoutException` if no response arrives within the timeout since the request or the previous response while the consumer is not behind. |

Reply headers (`MessagingConstants`, all valid CloudEvents extension names):

| Constant | Header | Value | Meaning |
|---|---|---|---|
| `HEADER_REPLY_COMPLETE` | `replycomplete` | `true` | Last, empty response of a response stream. |
| `HEADER_REPLY_ERROR` | `replyerror` | short reason | The exchange ended with a failure of the responder. |
| `HEADER_REPLY_EXCHANGE` | `replyexchange` | `true` | Every message of an exchange except its request: responses, session messages and session control messages (§9.8). |

The requester's `MessagingException` reads `The responder failed: <reason>`, the remote reason cut
to 64 characters without control characters.

Rules:

- The implementation MUST subscribe to the reply channel **before** it publishes the request,
  MUST accept only responses with the correlation id of the request, and MUST unsubscribe when the
  exchange is over.
- Without correlation id one is generated (UUID) if `generateCorrelationId` is announced,
  otherwise `FeatureNotSupportedException`. Without reply-to channel a generated one is used if
  `generateReplyChannel` is announced, otherwise `FeatureNotSupportedException`.
- A request needs a channel (`MessagingException` otherwise) and a connected instance
  (`MessagingException` otherwise). A second request with a correlation id that is still waiting
  fails with `MessagingException`.
- Timeout: `osgi.messaging.replyTo.timeout` if positive, else configuration `replyTimeout`.
- A request that still waits to be sent when its exchange is over — it waits for the connection
  (§6.2) or for room in the send window (§6.1) and the reply timeout ran out — does not go out
  any more: the requester has reported the failure and may have asked again.
- A request whose reply channel receives the request itself (equal to, or as a wildcard
  matching, its channel; without channel extension) fails with `MessagingException` before
  anything is sent (§9.8). A message on the reply channel that names a reply-to channel is a
  request, not a response, and is not taken.
- A response stream is buffered like a subscription stream (§7, §8): `bufferSize`, `bufferBytes`,
  `queuePolicy` and `groupHeader` of the request's extensions, bounded by the instance's; invalid
  settings throw at once. The settings are not sent with the request. Each request has a buffer of
  its own, so a slow consumer does not hold up the dispatcher of the shared reply channel as long
  as its buffer has room; a
  response counts as taken, and is acknowledged on the broker, once the stream takes it from that
  buffer. As for subscriptions, a buffer at least the broker window never fills; a stalled stream
  then holds places of that window (on MQTT per connection). The reply timeout does not run while
  responses wait in the buffer: the responder is held back by the consumer, not late.
- A response stream whose buffer is smaller than the window, with `BLOCK`, and whose consumer
  takes nothing, holds whoever delivers into it. What that is depends on the protocol, measured
  with a buffer of 2, 20 responses and a second request beside it on one instance:

  | Binding | shared reply channel | reply channel of its own |
  |---|---|---|
  | amqp | the other request times out | answered at once: a consumer per subscription |
  | mqtt (v5) | times out | times out: one thread of the client delivers every subscription |
  | mqtt3, websocket | answered | answered |
  | memory | times out | times out: one delivery thread of the broker |

  With `replyManyChannel=own` every request with many responses that names no reply channel gets
  a generated channel and a subscription of its own (one subscribe and unsubscribe per request);
  that separates the requests where the protocol separates subscriptions, which is AMQP. On
  WebSocket it separates them at the hub: there a burst of responses beyond `maxOutgoingFrames`
  closes the session of the reply channel (§7), and on the shared one the responses to every other
  request of the instance that arrive until it is open again are lost as well. On MQTT
  it does not: there a consumer that may stall gets a buffer at least the window, `FAIL` or
  `DISCARD_OLDEST`, or an instance of its own.

### 9.2 Generated Reply Channels

Requests without reply-to share one generated channel per instance, subscribed once and dispatched
by correlation id. Its name is `<replyChannelPrefix>/<UUID>` with the default prefix
`DEFAULT_REPLY_CHANNEL_PREFIX + clientId`, i.e. `osgi/messaging/reply/<clientId>/<uuid>`. A
request naming its own reply channel gets a subscription of its own for the exchange.

### 9.3 Answering: Whiteboard Handlers

Requires `replyToSubscription`. A handler is a service of type `ReplyToSingleSubscriptionHandler`
(one response, `null` = none) or `ReplyToManySubscriptionHandler` (a `PushStream` of responses).

| Property | Constant | Required | Meaning |
|---|---|---|---|
| `osgi.messaging.target` | `MESSAGING_TARGET_PROPERTY` | yes | Filter over the runtime service properties of the instances to bind to. |
| `osgi.messaging.replyToSubscription.channel` | `REPLY_TO_SUBSCRIPTION_CHANNEL_PROPERTY` | yes | Request channel. |
| `osgi.messaging.replyToSubscription.channelExtension` | `REPLY_TO_SUBSCRIPTION_CHANNEL_EXTENSION_PROPERTY` | no | Extension of the request channel. |
| `osgi.messaging.replyToSubscription.replyChannel` | `REPLY_TO_SUBSCRIPTION_REPLY_CHANNEL_PROPERTY` | no | Channel for requests without reply-to; without it they get no response. |
| `osgi.messaging.replyToSubscription.channelType` | `REPLY_TO_SUBSCRIPTION_CHANNEL_TYPE_PROPERTY` | no | `queue` for competing handlers, or `topic`. |
| `osgi.messaging.replyToSubscription.sessionChannelPrefix` | `REPLY_TO_SUBSCRIPTION_SESSION_CHANNEL_PREFIX_PROPERTY` | no | Session handlers only: prefix of the channel a session's messages to the handler go to (§9.7); without it a generated channel. |

Component property types: `@MessagingTarget("(osgi.messaging.name=x)")` and
`@ReplyToSubscription(channel = ..., channelExtension = "", replyChannel = "", channelType = "",
sessionChannelPrefix = "")`;
empty values mean "not set".

Rules:

- A handler without target or channel property MUST NOT be bound. A many-handler is not bound on
  an instance without `replyToMany` (logged). A handler whose subscription fails the feature check
  is not bound. A handler whose request channel receives its own `replyChannel`, the channels of
  its sessions or the generated reply channels is not bound (logged, §9.8).
- Every message the whiteboard sends carries `replyexchange=true`, also a response the handler
  built without the builder it was given. A received message with it is not handled and counted
  in `refusedRequests`.
- Per request, the handler gets a builder already set to reply channel and the request's
  correlation id (a fresh one per response for many-handlers). A single response is published if
  non-null; a many-stream is published as a stream publish (§6.1: pulled only while the send
  window has room, `streamPublishFailures` applies), on a worker thread, followed by an empty
  response with header `replycomplete=true` (`HEADER_REPLY_COMPLETE`) once every response is
  handed over.
- A single handler that throws is answered with an empty response carrying
  `replyerror=The responder failed`; a response stream that fails ends with `replycomplete=true`
  and `replyerror=The responder failed`; so does one whose response cannot be published. The
  reason MUST NOT carry exception text or other internals of the responder; the failure is
  logged on the responder side.
- Modifying the service properties rebinds; unregistering unbinds and ends the subscription.
- A response, the end of a response stream and the answer to a failed handler take part in the
  send window (§6.1): when streams fill it they wait, on no thread, and go out before a stream's
  next message. Single responses waiting are bounded by `publishAwaitMessages` and
  `publishAwaitBytes`; one beyond is not sent (logged).
- Handlers run on the worker threads. When more than `bufferSize` requests of one handler are in
  flight, the receiving thread runs the handler itself (caller runs), so broker flow control holds
  back further requests.

### 9.4 Default Reply Channel and Correlation

The response goes to the reply-to channel of the request, or to the handler's `replyChannel` if the
request names none. The correlation id of the request is copied if present.

### 9.5 Protocol Mapping

| Binding | Correlation id | Reply-to |
|---|---|---|
| memory | context field | context field |
| mqtt | correlation data (UTF-8) | response topic |
| amqp | `correlation_id` | `reply_to`; responses are published as topic messages to that routing key |
| mqtt3, websocket | only with `cloudEvents=structured` (envelope `correlationid`, `replyto`) | same |

### 9.6 Allowed Reply Channels

A request names its reply channel itself. A received request MUST be answered only if its reply-to
channel starts with one of the `replyToAllowed` prefixes — by default `osgi/messaging/reply/`
(`DEFAULT_REPLY_CHANNEL_PREFIX`) and the subtree of the configured `replyChannelPrefix`
(prefix + `/`, so `app/replies` does not allow `app/replies-admin`); `*` allows any. Configured
prefixes match as given. A refused
request is not handled at all (no handler side effects) and counted in
`ReplyToSubscriptionDTO.refusedRequests`. The handler's own `replyChannel` (configured, not chosen
by the sender) is not subject to this check.

### 9.7 Duplex Sessions

A session joins a stream from a responder and messages to it for as long as it lives — the case
of a camera streaming video to a viewer that steers it with commands. Requires
`replyToSession`.

| Side | API |
|---|---|
| Requester | `ReplyToPublisher.openSession(Message[, MessageContext])` → `Promise<MessagingSession>`: `receive()` (`PushStream<Message>`, the same on every call), `send(Message)`, `send(PushStream)` (streaming publish, §6.1), `closed()`, `close()`, `getSessionId()` |
| Responder | whiteboard service `ReplyToSessionHandler.handleSession(openRequest, messages, responseBuilders)` → `PushStream<Message>`, bound like the other handlers (§9.3) |

**Wire protocol.** All messages of a session carry its id as correlation id. Control messages
carry the header `replysession` and are not delivered to the application:

1. The requester subscribes a reply channel R and publishes `open` (with
   `replysessionlease`, its payload and headers reach the handler) to the handler's request
   channel, reply-to R. R is the reply-to channel of the `openSession` context if it names one,
   otherwise a generated channel.
2. The responder checks the reply-to channel (§9.6: a channel not allowed is not answered at all,
   the requester's `openSession` fails after the reply timeout) and `maxSessions` (refused:
   `replyerror` on R), takes a channel C — the handler's service property
   `osgi.messaging.replyToSubscription.sessionChannelPrefix` followed by `/` and a generated id,
   otherwise a generated channel —, calls the handler and answers `accept` with
   `replysessionchannel=C` and the granted lease. The requester checks C before it sends
   anything there: C MUST start with a prefix of its `sessionChannelAllowed` or of the extension
   `osgi.messaging.replyTo.sessionChannelAllowed` of the `openSession` context, otherwise the
   session fails (`MessagingException`) and nothing — not even `close` — goes to C. Messages to
   the handler arrive on C; those
   before the handler connects its stream are held (at most `bufferSize`, the oldest first out).
3. When the requester connects `receive()`, it sends `ready` on C; only then the responder
   publishes the handler's stream to R — on a virtual thread of the session, never a protocol
   thread nor a worker: it may wait there for the requester's credit as long as the session lives. Nothing is
   sent before the requester listens.
4. Either side sends `ping` when it has sent nothing for a third of the lease, and ends the
   session when it heard nothing from the other side for the lease (`TimeoutException`).
   Control messages take part in the send window (§6.1): when streams fill it they wait, on no
   thread, and go out before a stream's next message. The protocol would refuse them otherwise
   (MQTT 5: beyond the broker's receive maximum), and a lost `close` is only noticed by the lease. The
   responses of a reply-to handler wait in the same way (§9.3).
5. `close` from either side ends the session: on the requester after the messages already in the
   buffer of `receive()`; on the responder the handler's message stream ends and its returned
   stream is closed. The end of the handler's stream ends the session (`close` to the
   requester); its failure as well, with `replyerror` (the fixed reason, never the exception's
   text). The requester's control and receive subscriptions MAY be delivered without order
   between them (AMQP: a queue each), so once `receive()` is connected, the end — normal or with
   `replyerror` — counts when the receive subscription sees it, behind the last message. Seen on
   the control subscription alone it stops sending; the session then ends when the receive
   subscription got nothing for the lease while its buffer was empty.
   The responder's `close` carries `replysessioncount=n`, the messages of the handler's stream it
   sent, also those whose publish failed and was skipped (§6.1). The requester counts what the
   receive subscription gets, before its buffer. With all n received the session ends at once,
   whichever subscription saw the `close`. With fewer it waits for the rest as above; then
   `receive()` and `closed()` fail with `MessagingException` (`<m> of <n> messages received`). A
   failure of the responder stays the failure reported. A receive buffer that drops
   (`DISCARD_OLDEST`) accepts missing messages: the session ends normally. The last message with a reason
   (step 6) is not counted and carries no count: its failure is reported anyway. The value MAY be
   a number or its decimal string. Without the header (an older responder) nothing is checked. A message delivered twice (QoS 1) can hide a lost one.
6. A handler ends the session with a reason of its own by letting its stream fail with
   `SessionEndedException(reason[, lastMessage])`. The responder publishes the last message (or an
   empty one) on R as an ordinary session message with the header `replysessionreason=<reason>`
   and ends the session without `close`: a control message travels on another subscription and
   could overtake it. The requester's `receive()` delivers that message as its last element and
   then fails with `SessionEndedException` (reason cut to 64 characters without control
   characters, as `replyerror`); `closed()` fails with it, and the requester sends `close`. Should
   the message be lost, the requester ends with the lease.

**Credit.** Each side grants the other credit, as reactive streams do, so that neither fills the
buffer of the other and holds up its connection. A grant is the header `replysessiongranted=n` of
a control message: the messages of the application the other side may have sent **in all**,
counted from the start of the session — what the granting side's application took so far plus
its window. A grant is a total, not an increment: the same or a lower total changes nothing, and
a grant lost on the way is made up by the next one. Only a total above `0` is a limit: a side that
never gets one sends without credit. Every `ready`, `credit` and `ping` of a side
that grants credit carries its current total; a side sends `credit` each time its application
took half its window since the total it told last.

- *Requester to responder.* The window is the extension `osgi.messaging.replyTo.sessionCredit`
  of the `openSession` context, kept to the size of the receive buffer; by default that size when
  the buffer waits (`BLOCK`, `FAIL`), and `0` — no credit — when it drops (`DISCARD_OLDEST`), so
  that a video viewer skips frames rather than slow the camera down. The first total goes with
  `ready`. The responder publishes only within the credit and otherwise holds the handler's stream
  in the delivering thread (as a stream publish waits for its send window, §6.1). A requester
  that never names a total gets the stream without credit: its `ready`, `credit` and `ping` then
  carry neither header.
- *Responder to requester.* The window is the buffer of the handler's stream of messages
  (`bufferSize`), none when it drops. The requester's `open` carries `replysessiongranted=0`: no
  limit, but the mark of a requester that reads totals and keeps to them. Only for such a
  requester the responder grants credit; its first total goes with `accept`. `send(PushStream)` holds
  the stream in the delivering thread while the handler is behind; `send(Message)` does not wait:
  without credit its promise fails at once (`MessagingException`). A responder that receives more
  than it granted ends the session with `replyerror`: it never waits for room on a thread of the
  protocol, as the requester's credit arrives on that thread and the handler may wait for that
  credit before it takes more. An `accept` without the header (an older responder) means no
  credit.
- *Acknowledgement.* A message of a session whose receiver grants credit is acknowledged to the
  broker when it reaches the buffer, not when the application takes it: the credit bounds what
  is there, and unread messages of one session must not fill the window the broker has for the
  whole connection. Without credit it is acknowledged when taken, as on any subscription.
- *Ends that know no totals.* Before `replysessiongranted` a requester granted with the header
  `replysessioncredit=n` of `ready` and `credit`: n messages more, an increment, and a responder
  granted nothing. Both still work with an end of this specification. A requester sends
  `replysessioncredit` beside the total in `ready` and `credit` — what it granted since its last
  `ready` or `credit` — and not in `ping`, which such a responder does not count. A responder
  reads the total of a message and ignores the increment beside it; a message with the increment
  alone adds to what was granted. For a requester whose `open` lacks `replysessiongranted` the
  responder grants no credit and takes all it is sent, as before.

One requester, one responder: a stream to many receivers has no
credit by design. The application's last message (step 6) is sent outside the credit. A message
lost on the way stays counted as sent: the window is smaller by one from then on (QoS 1 does not
lose them).

**Channels under an ACL.** A broker ACL that lets each node read only its own subtree (for
example `<replyChannel>/<node>`, mosquitto with `use_identity_as_username`) holds sessions as it
holds single requests: the requester names R in that subtree, and the responder's C lies under the
handler's session channel prefix, which the requester allows with
`osgi.messaging.replyTo.sessionChannelAllowed` (or its `sessionChannelAllowed`).
`replyChannelPrefix` does the same per instance; the named
channel and the prefix property set it per request and per handler, for an instance that serves
many contracts. Several sessions MAY share a named R: each takes only the messages with its own id.

**Receive buffer.** `receive()` is a subscription stream of R with the buffer extensions of the
`openSession` context (§7): a video viewer asks for a small `DISCARD_OLDEST` buffer with
`groupHeader` (key frames), so that a slower viewer skips whole groups and always shows the
newest. A group that lost a message is discarded up to its end, also what arrives later, so that
nothing is shown without its group start.

| Instance key | Default | |
|---|---|---|
| `sessionLease` | `10000` ms | requested lease (extension `osgi.messaging.replyTo.sessionLease`) |
| `minSessionLease` / `maxSessionLease` | `1000` / `300000` ms | the responder keeps a lease within; the requester takes a granted one up to the larger of its own `maxSessionLease` and what it asked for |
| `maxSessions` | `16` | open sessions per handler, of all requesters together |

**A full handler.** The requester chooses the lease, up to the responder's `maxSessionLease`. So that
`open` messages sent and forgotten do not keep everybody else out for as long, a session is
*unconfirmed* from its `accept` until the first message of its requester on C, whatever its kind.
When an `open` finds `maxSessions` reached, the session unconfirmed for longest gives way, if that
is longer than the responder's `sessionLease`: it ends with `close` and
`replyerror=The session was not confirmed in time`, so that its requester does not take it for a
complete stream. Without such a session the `open` is refused. A confirmed session never gives way,
nor does one whose handler has yet to return its stream. A requester that asks for a lease of more
than three times that `sessionLease` SHOULD connect `receive()` at once: until then its first message
is the `ping` after a third of the lease.

This bounds what a silent requester holds, not what a hostile one can do: one that answers each
`accept`, or keeps sending `open`, still fills a handler. Messages carry no verified identity, so there is no
limit per requester here. Who may send requests is for the ACL of the broker, and a
limit per caller belongs where the caller is known, in the application.

**Flow.Publisher.** `org.gecko.messaging.api.util.Flows` adapts between `PushStream` and
`java.util.concurrent.Flow.Publisher`, for applications whose own API speaks Flow:

- `toPublisher(PushStream[, Executor])` — one subscriber. The stream is consumed on a thread of
  its own (a virtual thread by default) that waits while the subscriber asked for nothing;
  `cancel` closes the stream; the stream's end and failure become `onComplete` and `onError`; a
  request of 0 or less fails the subscriber and cancels (Reactive Streams 3.9).
- `fromPublisher([PushStreamProvider,] Flow.Publisher)` — an unbuffered stream on the
  publisher's threads, requesting one element at a time; a positive back-pressure delays the
  next request, a negative one cancels. Closing the stream cancels the subscription, so a
  session's end (or a stream publish that stops) reaches the application's source. A
  handler may return `fromPublisher(...)` from `handleSession`.

`ReplyToSubscriptionDTO.session` and `openSessions` show a handler's sessions. TCK:
`SessionTest`; load profile `aVideoStreamWithCommands` (§15.6).

### 9.8 Feedback

Reply-to is the only place where the implementation publishes in reaction to a received message.
If a request channel receives what is sent in reply, a response comes back as a request and is
answered again, without end, or a requester takes its own request as the response. The
implementation MUST NOT feed back by itself, whatever the configuration; there is no setting to
allow it. A channel meant for requests and responses at once is two channels.

| Case | Rule |
|---|---|
| Handler's `replyChannel` received by its request channel (equal, or matched by a wildcard) | not bound, logged |
| Session channels (`sessionChannelPrefix` + `/…`) or generated reply channels received by the request channel | not bound, logged |
| Request whose reply-to channel is received by the request channel of the handler | not handled, counted in `refusedRequests` |
| Received message with `replyexchange=true` on a request channel | not handled, counted in `refusedRequests` |
| Requester: reply channel receives the request itself | `MessagingException` before sending (`publishWithReply` through the promise, `publishWithReplyMany` and `openSession` as their failure) |
| Requester: message on the reply channel naming a reply-to channel | not taken as response |

Matching follows the wildcard rules of the binding (§4.2: `+`/`#` with `/`, AMQP `*`/`#` with
`.`); without wildcards it is equality. A request channel with a channel extension (AMQP exchange
and routing key) is not checked statically: responses go to the topic exchange.

The marker `replyexchange=true` covers what the static checks cannot see, e.g. two handlers whose
reply channels are each other's request channels, or responders on other nodes. It is set on
every response, error response and end of a response stream, and on every data and control
message of a duplex session in both directions; only the request and the session's `open` lack
it. Consequence: a response is never a request, also not for a handler on another node — a chain
of handlers forwards with an explicit request, not with a response. Responses of foreign
responders without the marker are still taken by the requester; the requester does not require
it.

Echo of own publications (§7) is not feedback and stays as it is. Feedback built by applications
that subscribe and publish again is theirs to avoid; the user guide shows how, and the Typed Event
bridge (GitHub #43) marks what it imported.

---

## 10 Connection and Reconnect

### 10.1 States

| `ConnectionState` | Meaning |
|---|---|
| `CONNECTING` | Initial state until the first connection is made. |
| `CONNECTED` | Connected; subscriptions in place. |
| `DISCONNECTED` | Connection lost; the instance reconnects. |
| `CLOSED` | Stopped, or gave up after a fatal failure; no more reconnects. |

### 10.2 Reconnect Cycle

The instance is the only reconnect owner; the automatic reconnect of the client library MUST be
off (Paho `automaticReconnect=false`, RabbitMQ `automaticRecovery`/`topologyRecovery` off).

- Each attempt first releases the previous connection completely, then connects with a deadline of
  `connectTimeout`.
- Backoff of attempt *n* (n counts the failed attempts in a row, from 0), with
  `d = max(10, reconnectDelay)`, `M = max(d, reconnectMaxDelay)`, `f = reconnectMultiplier` and
  `k = min(n, g − 1)` for `g = reconnectGrowthAttempts > 0`, else `k = n`:
  `exponential` `b = min(M, d · f^k)`, `linear` `b = min(M, d · (k + 1))`, `fixed` `b = d`.
  The delay is drawn uniformly from `[b/2, b]` (equal jitter), so a fleet does not reconnect in
  lockstep. Example: `reconnectGrowthAttempts=5` waits 1, 2, 4, 8, 16 s and then 16 s per attempt.
- After `reconnectMaxAttempts` failed attempts in a row (default 100; with the default backoff,
  jitter and connect timeouts roughly half an hour to an hour) the instance gives up like after a fatal failure. `0` never gives up;
  an edge device that must outlast a broker away for hours or a weekend sets it to `0`, or to a
  bound it can afford, typically with a larger `reconnectMaxDelay`. The default is finite: an
  instance that can never reach its broker again does not retry for ever unnoticed.
- The backoff starts over only after a connection that held at least `reconnectStableAfter`; a
  connection that drops at once (client id taken over, broker refusing after the handshake, lost
  again while restoring) keeps backing off and counts as a failed attempt.
- Fatal failures end the cycle: MQTT 5 reason codes `0x86`, `0x87`, `0x8A`, `0x8C`; MQTT 3.1.1
  failed authentication / not authorised; AMQP `AuthenticationFailureException`. The state becomes
  `CLOSED`, waiting publishes fail and all subscription streams fail with the cause; a
  subscription made later fails at once.
- After a successful connect, all subscriptions are restored **before** `CONNECTED` is reported.
  A subscription the broker refuses on a standing connection fails its stream. If the connection
  breaks while restoring, nothing is reported: the state goes back to what it was, every
  subscription (streams, reply-to handlers, sessions) stays and the next attempt restores it — a
  connection lost at the wrong moment never ends a subscription. `MessagingRuntimeDTO.reconnects`
  counts reconnects.

### 10.3 Events and Listeners

`ConnectionEvent(instanceName, previousState, state, reconnect, sessionPresent, timestamp, cause)`:
`previousState` is the real previous state — `CONNECTING` before the first `CONNECTED`,
`DISCONNECTED` before a reconnect;
`reconnect` is `true` when connected again after an earlier connection — messages published in
between may be lost and consumers SHOULD re-synchronise unless `sessionPresent` says the broker
resumed the session; `cause` is set for `DISCONNECTED` and `CLOSED`.

`ConnectionListener` is a whiteboard service:

- `osgi.messaging.target` selects instances by their runtime service properties; **without target
  the listener hears all instances** (unlike reply-to handlers).
- A listener registered while an instance is in a state is told that state at once with
  `previousState == null`.
- Events of one instance are delivered in order, on its thread for callbacks (§2.1); a listener MUST NOT block.
  Exceptions are logged.

---

## 11 CloudEvents

Optional per instance, configuration `cloudEvents` = `none` | `binary` | `structured`
(`CloudEventConstants.MODE_BINARY`, `MODE_STRUCTURED`), CloudEvents spec version `1.0`.
With a mode other than `none` the instance announces `cloudEvents`.

**API.** `builder.adapt(CloudEventMessageContextBuilder.class)` sets `id`, `source`, `type`,
`subject`, `dataSchema`, `time` or copies a `CloudEvent` (`withCloudEvent`). `type` and `source`
are required (`MessagingException` at build); a missing `id` is generated (UUID), a missing
`time` is the build time. `time` is written as an RFC 3339 timestamp, seconds included
(`2026-11-10T17:04:00Z`), in both content modes. The content type is `datacontenttype`; headers are the extension
attributes. Received CloudEvents have a `CloudEventMessageContext` whose `getCloudEvent()` gives
the attributes; `CloudEvent.getExtensions()` equals the message headers.

**Plain messages** published on a CloudEvents instance are sent as CloudEvents with a generated
id, `source` = `cloudEvents.source`, `type` = `cloudEvents.type`, the current time and the headers
as extensions. Received messages that are no CloudEvent keep a plain context.

**Binary mode**: attributes travel as protocol headers, data is the payload. It needs a protocol
with headers; a protocol without them refuses `binary` at start.

| Binding | Header prefix |
|---|---|
| memory | `ce-` |
| mqtt | none — user properties (CloudEvents MQTT binding) |
| amqp | `cloudEvents_` — application properties (CloudEvents AMQP binding) |
| mqtt3, websocket | refused, use `structured` |

**Structured mode**: the payload is a JSON envelope, content type `application/cloudevents+json`
(`STRUCTURED_JSON_CONTENT_TYPE`). The envelope carries content type (`datacontenttype`),
headers (as extensions), correlation (`correlationid`), reply-to (`replyto`) and content encoding
(`contentencoding`) for any protocol; such instances therefore additionally announce
`contentType`, `headers`, `replyTo`, `replyToMany`, `replyToSubscription`,
`generateCorrelationId`, `generateReplyChannel`. Data is embedded as JSON for `application/json`
or `*+json` content types if valid JSON, as string for `text/*`, otherwise as `data_base64`. JSON
data reaches the subscriber as its sender wrote it, numbers and escapes unchanged, but without the
space around it.
The size limit of the protocol holds for the envelope as it is sent: a publish whose envelope
exceeds it fails, also when its payload alone was within the limit (binary data grows by a third
as `data_base64`).
Header names become attribute names: lower-case letters and digits only. A publish fails
with `MessagingException` when a header cannot travel as an attribute: its attribute name is one
of the event itself (`id`, `source`, `type`, `time`, `subject`, `specversion`, `dataschema`,
`datacontenttype`, `data`; in the structured mode also `correlationid`, `replyto`,
`contentencoding`, which the message context fills), two headers give the same attribute name
(`trace-id` and `traceid`), or its value is a number that is not finite. Sent, such a message
would be dropped by every receiver or read with the header as the event's own attribute. Native protocol
correlation id and reply-to take precedence over envelope values.

### 11.1 Received Messages That Are No CloudEvent

An instance with CloudEvents MUST by default take CloudEvents only: a received message that is no
CloudEvent — in the binary mode one without the CloudEvents headers, in the structured mode one
whose content type is not `application/cloudevents+json` or, on protocols without content type
(mqtt3, websocket), one that does not parse as an envelope with `specversion` 1.0, `id`, `source`
and `type` — is dropped, rejected without re-queue and counted in
`SubscriptionDTO.droppedMessages`. With `cloudEvents.acceptPlain=true` such a message is delivered
unchanged as a plain message: its context is no `CloudEventMessageContext`, and nothing is made up
for it. A message announced as envelope by its content type that is not a valid one is dropped in
both cases. Rationale: an instance configured for CloudEvents relies on their attributes; a
message without them is not silently treated as one (§14).

Envelope parsing limits are in §14.3.

---

## 12 Runtime Introspection and DTOs

`MessageServiceRuntime.getRuntimeDTO()` returns a snapshot; `getConnectionState()` the current
state.

`MessagingRuntimeDTO`:

| Field | Content |
|---|---|
| `serviceDTO` | `ServiceReferenceDTO` of the runtime service |
| `name`, `providerName` | instance name, `gecko` |
| `protocols`, `features` | as the service properties |
| `connectionURI` | URI without user info |
| `connectionState` | name of `ConnectionState` |
| `reconnects` | reconnects since start |
| `streamPublishFailures` | messages of stream publishes skipped after a failure (`streamPublishFailures=continue`) |
| `awaitingPublishes` | single publishes waiting for the connection now (`publishAwaitConnection`, §6.2) |
| `receiveWindow` | the receive window the client sets, at most `bufferSize` (§8); `0` if it sets none |
| `subscriptions` | `SubscriptionDTO[]` — application subscriptions only (reply-to internals excluded) |
| `replyToSubscriptions` | `ReplyToSubscriptionDTO[]` of bound handlers |
| `replyStreams` | `SubscriptionDTO[]` of the response streams of `publishWithReplyMany` open now: `channel` the reply channel, `receivedMessages` the responses so far, `droppedMessages` and the buffer fields of the stream's own buffer |

`SubscriptionDTO`: `channel` (`ChannelDTO`), `receivedMessages`, `droppedMessages` (undecodable,
no CloudEvent on an instance that takes CloudEvents only, or discarded by a full buffer),
`receiveWindow` (the window that applies to it, §8), `bufferSize`, `bufferBytes` (limits),
`bufferedMessages`, `bufferedBytes` (in the buffer now) and
`blockedMillis` (time a full `BLOCK` buffer held back delivery): a slow subscriber and a
throttling broker are visible.
`ChannelDTO`: `name`, `extension`, `connected` (subscribed on the broker right now).
`ReplyToSubscriptionDTO`: `handlerService`, `requestChannel`, `replyChannel` (or `null`), `many`,
`session`, `openSessions` (sessions of a session handler open now),
`handledRequests`, `refusedRequests`.

---

## 13 Protocol Bindings

All bindings are DS components with `configurationPolicy = REQUIRE`, one instance per factory
configuration, building on `org.gecko.messaging.core`.

### 13.1 Feature Matrix

`●` announced, `○` announced only with `cloudEvents=structured`, `—` not announced. With
`cloudEvents=binary` (memory, mqtt, amqp only) the column changes only in `cloudEvents`. `sse`
is publish-only and always structured (§13.9).

| Feature | memory | mqtt | mqtt3 | amqp | websocket | sse |
|---|---|---|---|---|---|---|
| `publishSubscribe` | ● | ● | ● | ● | ● | ● (publish) |
| `ordered` | ● | ● | ● | ● | ● | — |
| `pointToPoint` | ● | ● | ● | ● | — | — |
| `wildcard` | ● | ● | ● | ● | — | — |
| `channelExtension` | ● | — | — | ● | — | — |
| `contentType` | ● | ● | ○ | ● | ○ | ● |
| `headers` | ● | ● | ○ | ● | ○ | ● |
| `qos` | ● | ● | ● | ● (0, 1) | — | — |
| `timeToLive` | ● | ● | — | ● | — | — |
| `retain` | ● | ● | ● | — | — | — |
| `autoCreate` | ● | ● | ● | ● | ● | ● |
| `durable` | ● | — | — | ● | — | — |
| `acknowledge` | ● | ● | ● | ● | — | — |
| `replyTo` | ● | ● | ○ | ● | ○ | — |
| `replyToMany` | ● | ● | ○ | ● | ○ | — |
| `replyToSubscription` | ● | ● | ○ | ● | ○ | — |
| `replyToSession` | ● | ● | ○ | ● | ○ | — |
| `generateCorrelationId` | ● | ● | ○ | ● | ○ | ● |
| `generateReplyChannel` | ● | ● | ○ | ● | ○ | — |
| `cloudEvents` | binary/structured | binary/structured | structured | binary/structured | structured | structured |

### 13.2 MQTT 5 (`mqtt`)

| Item | Value |
|---|---|
| Protocol / factory PID | `mqtt` / `org.gecko.messaging.mqtt` |
| Client | Eclipse Paho MQTT v5, one `MqttAsyncClient` per instance, `MemoryPersistence`, manual acks |
| URI schemes | `tcp://`, `ssl://`, `ws://`, `wss://`; `ssl` and `wss` with the stores of §2.2.1 as socket factory, host name check of the client on |
| Channels | topic = channel; queue = `$share/<sharedGroup>/<channel>`; wildcards `+`, `#` |
| QoS | 0, 1, 2 on publish and subscribe; received messages carry their QoS in `osgi.messaging.qos` and `osgi.messaging.retain=true` if retained |
| Context mapping | content type → content type; content encoding → user property `content-encoding`; headers → user properties (values as String); correlation id → correlation data, as UTF-8 text: correlation data of a foreign client that is no UTF-8 is not returned byte for byte; reply-to → response topic; TTL → message expiry interval (s) |
| Acknowledgement | QoS 1/2 acknowledged after the decision; reject = acknowledge and drop; re-queue (queues only) = republish with user property `requeued`, at most once. Topic filters of one instance may overlap (`a/#` and `a/b`): the broker sends such a message once, each of the subscriptions receives it, and it is acknowledged once, when the last of them is done with it |
| Size limit | `maxMessageSize` on publish; the Paho maximum packet size is `maxMessageSize` plus 128 KiB for topic and properties, and is not sent for `maxMessageSize=0`; announced in `osgi.messaging.maxMessageSize` |
| Fatal | reason codes `0x86`, `0x87`, `0x8A`, `0x8C` |
| Checked at activation | the scheme of `uri` (`tcp`, `ssl`, `ws`, `wss`), `qos` 0 to 2, `keepAliveInterval` 0 to 65535, `sharedGroup` without `/`, `+`, `#`; a QoS extension above 2 is refused with `FeatureNotSupportedException` |

| Key | Default | Meaning |
|---|---|---|
| `cleanStart` | `true` | MQTT clean start |
| `sessionExpiryInterval` | `0` | s |
| `keepAliveInterval` | `30` | s |
| `receiveMaximum` | `100` | unacknowledged QoS 1/2 messages from the broker; at most `bufferSize` (§8) |
| `qos` | `1` | default QoS |
| `maxMessageSize` | `1048576` | bytes, sent and received |
| `sharedGroup` | `messaging` (`DEFAULT_SHARED_GROUP`) | group of shared subscriptions; one group for all instances, so every instance on a queue competes |

Several local subscriptions of the same topic filter share one broker subscription
(`SubscriptionGroup`, also used by mqtt3 and websocket): every one receives a message on a topic,
one in turn on a queue, and the message is completed on the broker once all have decided. A later
subscription needing a higher QoS subscribes the filter again with it; the broker subscription
keeps the QoS the broker granted and is not lowered when that subscription ends. The repeated
subscribe sets retain handling 1, so existing subscriptions do not receive a retained message
again — and a later local subscription of an already subscribed filter does not receive it at all.

**Small packets.** The `mqtt` and `mqtt3` bindings set `TCP_NODELAY` on their connection, with and
without TLS. The broker has to do the same, or it holds a small packet back until the client has
acknowledged the one before, which takes 40 ms: Mosquitto does not by default, `set_tcp_nodelay true`
turns it on. A request and its response between two instances, measured on one machine (median):
86 ms with neither, 43 ms with the bindings alone, 5 ms with both.

**Subscribers that are behind.** The receive window keeps what is under way to a subscriber small;
what it has not taken yet waits in the broker, and the broker's limit applies. Mosquitto keeps 1000
messages per client (`max_queued_messages`) and drops the ones beyond it, at QoS 1 and 2 too. The
publisher gets its acknowledgement nevertheless, and neither side learns of the loss; it shows only
in the log of the broker and in `$SYS/broker/publish/messages/dropped`. Set the limit for the longest
backlog there can be. This holds for `mqtt3` as well.

### 13.3 MQTT 3.1.1 (`mqtt3`)

A binding of its own for brokers and devices without MQTT 5.

| Item | Value |
|---|---|
| Protocol / factory PID | `mqtt3` / `org.gecko.messaging.mqtt3` |
| Client | Eclipse Paho MQTT v3, protocol version 3.1.1, manual acks |
| URI schemes | as mqtt, TLS as mqtt (§2.2.1) |
| Channels | as mqtt; queues via `$share/<sharedGroup>/<channel>` — not defined by MQTT 3.1.1, only where the broker offers it (Mosquitto, HiveMQ, EMQX) |
| Wire | topic, payload, QoS, retain flag only; no content type, headers, TTL or reply-to without structured CloudEvents |
| Acknowledgement | as mqtt; re-queue detected by fingerprint (at most 1024 kept) |
| Fatal | failed authentication, not authorised |

| Key | Default | Meaning |
|---|---|---|
| `cleanSession` | `true` | MQTT clean session |
| `keepAliveInterval` | `30` | s |
| `maxInflight` | `100` | in-flight messages |
| `qos` | `1` | default QoS |
| `maxMessageSize` | `1048576` | bytes, payload sent and received; the largest inbound packet is 128 KiB more |
| `sharedGroup` | `messaging` (`DEFAULT_SHARED_GROUP`) | group of shared subscriptions; one group for all instances, so every instance on a queue competes |

Shared broker subscriptions as mqtt. MQTT 3.1.1 has no retain handling: when a filter is
subscribed again for a higher QoS, the broker sends its retained message again, and existing
subscriptions may receive it twice.

### 13.4 AMQP 0-9-1 (`amqp`)

| Item | Value |
|---|---|
| Protocol / factory PID | `amqp` / `org.gecko.messaging.amqp` |
| Client | RabbitMQ Java client, one connection per instance, automatic recovery off |
| URI | `amqp://`, `amqps://` with user, password, virtual host |
| TLS | `amqps` with the stores of §2.2.1, or the default context of the JVM; the host name is checked. The client's own default for `amqps` (trust any certificate, no host name check) is never used |
| Topics | routing key on `exchange` (default `amq.topic`); each subscription an exclusive, auto-delete, server-named queue bound with the channel; wildcards `*`, `#`, separator `.` |
| Channel extension | channel = exchange (type `topic`), extension = routing key |
| Queues | named queue on the default exchange; competing consumers; no extension |
| QoS | 0 (no confirm, auto-ack on receive) and 1 (publisher confirm, manual ack); 2 refused with `FeatureNotSupportedException`; configuring `qos` other than 0/1 fails activation. A subscription at QoS 0 whose buffer blocks when full (`queuePolicy` `BLOCK`, the default) is acknowledged as well, when the stream takes the message: only so the `prefetch` holds and the broker waits for a subscriber that stands still, instead of the client, where it would end up holding the thread that reads the connection. On a queue, what such a subscriber had not taken when its connection is lost goes to another receiver |
| Context mapping | content type, content encoding, correlation id, reply-to → basic properties; headers → `headers` (received values of other field types — timestamp, table, array, byte[] — become Strings); TTL → `expiration`; `durable` → delivery mode 2 |
| Acknowledgement | `basicAck`/`basicNack`; re-queue unless `redelivered` |
| Retain | not supported |
| Size limit | `maxMessageSize` on publish and for received bodies (`setMaxInboundMessageBodySize`, instead of the client's 64 MiB); announced in `osgi.messaging.maxMessageSize` |
| Fatal | `AuthenticationFailureException` |
| Checked at activation | the `uri` parses and has the scheme `amqp` or `amqps` (a failure names no part of it: it may carry a password), `heartbeat` 0 to 65535, `maxMessageSize` not negative, `prefetch` at most 65535 |
| Deadlines | the calls of a channel (declare, bind, consume, close) answer within `connectTimeout` |
| Channels | one per subscription and one for publishing; a subscribe beyond the broker's `channel_max` (RabbitMQ: 2047) fails with a `MessagingException`, what exists goes on |
| Threads | besides those of §14.5 the client's own: a reader, a heartbeat and a pool of one consumer thread per processor, for the life of the connection |
| `durable` on a topic | not applied: the queue of a topic subscription is exclusive and ends with the connection. What is published to a topic while its subscriber is not connected does not reach it, at QoS 1 as well; a queue (§4.3) keeps it |

| Key | Default | Meaning |
|---|---|---|
| `exchange` | `amq.topic` | exchange of topics |
| `heartbeat` | `30` | s |
| `prefetch` | `100` | unacknowledged messages per subscription; at most `bufferSize` and the subscription's own buffer (§8) |
| `maxMessageSize` | `1048576` | bytes, bodies sent and received |
| `qos` | `1` | default QoS, 0 or 1 |

### 13.5 WebSocket (`websocket`)

| Item | Value |
|---|---|
| Protocol / factory PID | `websocket` / `org.gecko.messaging.websocket` |
| Client | Jetty 12 WebSocket client |
| Model | raw WebSocket; channel `a/b` of base `ws://host/m` is the WebSocket `ws://host/m/a/b`; a hub relays every message of a path to all sessions of the path, **including the sender** |
| Sessions | one per channel in use (publish and receive) plus one control session on the base URI; the loss of any session triggers reconnect and restore; every session pinged each `keepAliveInterval`; a control session that hears nothing from the hub for two intervals is taken as lost (the idle timeout does not see a line that is dead without a word: every ping written counts as activity) |
| Channels | relative path; empty, `.` and `..` segments refused with `MessagingException`; no wildcards, no queues |
| Frames | sent as binary; received text frames taken as UTF-8 bytes |
| Features | `publishSubscribe`, `autoCreate`; content type, headers and reply-to only with structured CloudEvents; binary CloudEvents refused |

| Key | Default | Meaning |
|---|---|---|
| `uri` | required | `ws://` or `wss://` base of the channel paths; `wss` with the stores of §2.2.1, host name check of the client on |
| `keepAliveInterval` | `30` | s, 1 to 86400; idle timeout is three times that |
| `maxThreads` | `8` | client threads |
| `maxMessageSize` | `1048576` | bytes, checked before sending, largest message received; announced in `osgi.messaging.maxMessageSize` |
| `maxPublishSessions` | `16` (min 1) | sessions kept for channels only published to; least recently used closed beyond |

### 13.6 WebSocket Hub (`org.gecko.messaging.websocket.hub`)

Not a messaging instance: an embedded Jetty 12 server relaying messages per URL path, the
counterpart of §13.5. It keeps nothing — a message reaches the sessions open at that moment.
**It has no authentication and is meant for trusted networks only.**

| Key | Default | Meaning |
|---|---|---|
| `host` | `localhost` | interface; `0.0.0.0` for all |
| `port` | `8090` | `0` for any free port |
| `idleTimeout` | `120` | s |
| `maxMessageSize` | `1048576` | bytes |
| `maxThreads` | `16` | server threads |
| `maxConnections` | `256` | open connections |
| `maxOutgoingFrames` | `64` | frames queued per session; a slower session is closed (policy violation) |
| `maxQueuedBytes` | `67108864` | bytes queued for all sessions together, at least `maxMessageSize`; beyond, the session with the most waiting is cut off without a close frame (logged). A binary message for many sessions counts once, a text message once per session |
| `allowedOrigins` | none | origins a browser page may connect from; an upgrade with another `Origin` gets 403 |

### 13.7 In-Memory (`memory`)

| Item | Value |
|---|---|
| Protocol / factory PID | `memory` / `org.gecko.messaging.memory` |
| Broker | in the JVM, named by `uri` `memory://<broker>`, default `default`; instances on the same broker talk to each other; one routing thread per broker and one delivery thread per connected instance, both only while in use |
| Channels | MQTT topic matching (`+`, `#`, `/`); queues round robin; extension must match if the subscription has one |
| Features | all except `cloudEvents` (which follows the configuration) |
| Purpose | tests of messaging applications and the reference TCK run without external broker |

QoS 1 and 2 are met by lossless in-process delivery; `timeToLive` applies to the kept (retained)
message and to one that waits in a queue — an expired one reaches no later subscriber, others are
delivered at once; `durable` channels last as long as the broker. A message to a queue nobody
receives from waits for the first receiver. A single message has no size limit, but what waits is
bounded: a publish fails while 100 000 messages or 64 MiB wait for the routing thread, in the queue
the message goes to, or for an instance that subscribes its channel. A stalled subscriber holds up
its own instance, no other one on the broker. `InMemoryBroker`
offers `dropConnections()` and `setAvailable(boolean)` for tests.

### 13.8 Typed Event Bridge (`org.gecko.messaging.typedevent`)

Not a binding: a bundle that distributes OSGi Typed Events (Compendium 157) over any instance
announcing `cloudEvents` (GitHub #43; the idea of RFC 214 *Distributed Eventing*). An
application keeps publishing and handling typed events; which topics leave or enter the
framework is configuration.

**Routes.** One factory configuration per route; without a route nothing is forwarded.

| Factory PID | Direction |
|---|---|
| `org.gecko.messaging.typedevent.in` (`INBOUND_PID`) | subscribes to `channel`, delivers on `topic` through one `TypedEventPublisher` per route (Typed Event 1.1), in the order received |
| `org.gecko.messaging.typedevent.out` (`OUTBOUND_PID`) | an `UntypedEventHandler` on `topic` publishes to `channel` |

| Key | Required | Meaning |
|---|---|---|
| `messaging.target` | yes | filter selecting the instance; it MUST announce `cloudEvents`, otherwise the route is not active (logged) |
| `topic` | yes | typed event topic, no wildcards |
| `channel` | yes | channel, no wildcards and no empty segments |
| `cloudevent.type` | yes | CloudEvent `type` sent, and expected on receipt; decoupled from the topic |
| `fields` | yes | allow-list: fields that pass, dotted paths for nested maps (`meta.owner`); a route without it is not active |
| `fields.required` | no | fields that must be present (non-null); must be in the allow-list |
| `fields.types` | no | `field:type` with `string`, `long`, `double`, `number`, `boolean`, `map`, `list`, checked on receipt |
| `cloudevent.attributes` | no (in) | `attribute->field`: CloudEvent attributes (`id`, `source`, `type`, `subject`, `time`, `dataschema`, `specversion`, extensions) put into the event; none without it. They are remote input as the data is: a field set this way is checked against `fields.types`, and the attributes taken, with the id, count against `maxSize`; the field is one of the event itself, without a dot |
| `strict` | no (in) | `true`: an event with fields outside the allow-list is dropped instead of filtered. Anything but `true` or `false` fails the activation, as for `relayImported` |
| `maxSize` | no | largest JSON data in bytes, both directions, inbound together with the id and the attributes taken; default 65536, MUST be positive |
| `node.id` | no (out) | CloudEvent `source`; default the framework UUID |
| `qos` | no (out) | `osgi.messaging.qos` of the published messages |
| `event.filter` | no (out) | additional filter over the event data, combined with the loop filter |
| `relayImported` | no (out) | `true`: also forward events an inbound route delivered (relay, e.g. MQTT → SSE); default `false` |

Topics are one per event type, not one per state: e.g. `org/example/apps/installation` with the
phase as a field. Local handlers select with `event.filter=(phase=ACTIVE)`; a new state needs no
new route.

**Conversion.** The bridge loads no application class. Outbound, the bus hands every event,
also a typed one, as a map; the allowed fields are written as JSON (enums by name, dates and times
as ISO text, non-finite numbers as `null`). Inbound, the JSON object is filtered and checked and
delivered untyped; typed handlers get it converted by the bus (strings to enums, numbers to the
field types). JSON numbers arrive as `Long` or `Double`, which untyped handlers see as such.
Nesting is limited to 32 levels and number tokens to 64 characters.

**On the wire** an event is a CloudEvent: `type` from the route, `source` the node id,
`datacontenttype=application/json`, `time`, `data` the allowed fields; the instance chooses
structured or binary mode by its `cloudEvents` setting. The `id` is `<bridgeId>~<seq>`:
`bridgeId` a UUID made once per class loader of the bundle (new after a framework restart, so
`source` + `id` stay unique), `seq` a counter over all outbound routes. No further state.

**Loop and echo prevention.**

- Every event an inbound route delivers carries the field `_geckoCloudEventId`
  (`IMPORTED_ID_FIELD`) with the CloudEvent id. Outbound routes register with
  `event.filter=(!(_geckoCloudEventId=*))`: what came from outside never goes out again, also not
  over several nodes with routes in both directions.
- An inbound route drops a CloudEvent whose id starts with the own `bridgeId`: the echo of an
  outbound route of the same framework over the broker (§7).
- A received event that carries `_geckoCloudEventId` or `_geckoRelayed` in its data is dropped:
  a sender cannot forge the marks. Neither field may be in an allow-list or an attribute mapping.
- **Relay (`relayImported=true`, #47).** Such an outbound route also forwards imported events,
  as every route only its allow-list, under a new id of this bridge, and adds the CloudEvent
  extension attribute `geckorelayed=true`. An inbound route marks an event with that attribute
  with the field `_geckoRelayed` (`RELAYED_FIELD`); an outbound route never relays such an event
  again (drop "relayed before"). So an event is relayed at most once, also when two nodes relay
  in opposite directions. Within one bridge a relay cannot loop anyway: what it publishes comes
  back as echo. Without `relayImported` the loop filter above stays as it is.
- Applications may use the field to trace an event and, with the sequence number per
  `bridgeId`, to detect duplicates and gaps; the bridge keeps nothing.

**Dropped, counted, logged.** Inbound: not a CloudEvent, another `type`, data larger than
`maxSize`, not JSON, invalid JSON, a required field missing, a field of the wrong type, fields
outside the allow-list with `strict`, the reserved field. Outbound: a required field missing,
nesting too deep, larger than `maxSize`, the publish failed (e.g. not connected; no buffer of
the bridge's own), relayed before. The first drop of a reason is logged as warning, later ones at FINE.

**Monitoring.** Each active route is a `TypedEventRoute` service (`isInbound`, `getTopic`,
`getChannel`, `getForwarded`, `getEchoes` — own events received back, expected and not a drop —
and `getDropped` per reason) with the route's configuration and
`direction` (`in`/`out`) as service properties.

**Delivery.** At-most-once or at-least-once as the instance's QoS allows; order per route as far
as the protocol keeps it — `seq` serves gap detection, not a global order. An event published on
a topic before the bus has picked up the outbound route's handler is not forwarded: the bus
picks a handler up some time after its service is registered (Aries Typed Event: such an event
goes to the `UnhandledEventHandler`), and a service of the route is no sign that the bus has it.
In practice this concerns events in the first moments after a route is configured. Request and
response through typed events, wildcards in routes and the Typed Event 1.1 history are not in scope.
The bridge requires Typed Event 1.1 (`createPublisher`); tested with Aries Typed Event 1.1.0-RC1.

Tests: unit tests in the bundle (`FieldsTest`; the JSON in core, `JsonTest`); the integration
tests wait for routes, handlers and subscriptions by probes, not by fixed pauses; `TypedEventBridgeTest` in
`org.gecko.messaging.typedevent.itest`, run with memory (`itest.bndrun`), MQTT 5
(`itest-mqtt.bndrun`) and AMQP (`itest-amqp.bndrun`). Reconnect is covered by the subscription
rules of §7 (`ReconnectTest`): the route is a plain subscription.

### 13.9 Server-Sent Events (`sse`)

A publish-only instance for browser clients (GitHub #45): what is published to a channel goes
to every client that has the channel's path open, as a Server-Sent Event. Clients cannot send.

| Item | Value |
|---|---|
| Protocol / factory PID | `sse` / `org.gecko.messaging.sse` |
| Server | a servlet in the Jakarta Servlet Whiteboard 2.0 (async), no server of its own; `osgi.http.whiteboard.target` and `osgi.http.whiteboard.context.select` of the configuration are passed to the servlet as given (unset: every runtime, default context); the runtime picks the context with the longest matching path first, so a `basePath` below another context's path (e.g. a Jakarta REST application) is not reached |
| Model | channel `a/b` of `basePath` `/events` is `GET /events/a/b`; every client of the path receives every message published to the channel while it is connected |
| Channels | relative path; empty, `.` and `..` segments refused (`400` on HTTP, `MessagingException` on publish); no wildcards, no queues |
| Features | `publishSubscribe` (publish only: `subscribe` fails with `FeatureNotSupportedException`), `autoCreate`, `cloudEvents` (structured only, set by default; `binary` or `none` refused), with it `contentType`, `headers`, `generateCorrelationId`; no reply-to, no QoS, no acknowledgement |
| Methods | `GET` only; every other method `405` |

**Wire format.** Per message one event; the instance always runs with structured CloudEvents:

```
id: <CloudEvent id>
event: <CloudEvent type>
data: <the CloudEvent, structured JSON>

```

`data` is the whole envelope, one `data:` line per line of it (compact JSON is one line); the
client reads the event's own fields from `data.data`. Line breaks in `id` and `event` are
removed, so no field can be forged. A payload that is no envelope goes out without `id` and
`event`. Response headers: `Content-Type: text/event-stream;charset=UTF-8`,
`Cache-Control: no-store`, `X-Accel-Buffering: no`. The first frame of a stream is a heartbeat,
so the client knows it is open. **No buffer, no replay**: a message reaches the clients connected
at that moment; `Last-Event-ID` is ignored. A client that reconnects reads the current state
through the application's API.

**Heartbeat.** A comment `":\n\n"` on a stream silent for `heartbeat` seconds, written by the
instance's scheduler (no thread of its own). A failing write closes the client and frees its
place.

**Slow clients.** Each client has a queue of `maxQueuedFrames` frames, written without blocking
whenever the container can take them. A client whose queue is full is closed: the publisher is
never held up by a browser. The TCP connection of a client that does not read ends with the
HTTP runtime's idle timeout.

**Authorization** (key `authorization`):

| Value | Behaviour |
|---|---|
| `authorizer` (default) | every request is decided by an `SseAuthorizer` service (`authorize(instance, channel, request)`), selected with `authorizer.target`; none bound: `503`; refused or failed: `403`. A stream is decided when it opens; when the authorizer goes or another takes its place, the open streams end, and a client that asks again (an `EventSource` does by itself) is decided anew. An authorizer whose decisions run out with time (a token that expires) ends such streams itself, by going and coming back, or keeps the lifetime of its tokens short |
| `gateway` | the instance checks nothing and trusts the gateway in front of it; logged as warning at start. The HTTP runtime must be reachable through the gateway only (e.g. bound to `localhost`) |

| Key | Default | Meaning |
|---|---|---|
| `basePath` | required | path below which the channels lie, e.g. `/events` |
| `authorization` | `authorizer` | see above |
| `authorizer.target` | none | filter selecting the `SseAuthorizer` |
| `heartbeat` | `20` | s of silence after which a comment is due, written within half as much again (min 1) |
| `maxConnections` | `64` | open streams of the instance, then `503` |
| `maxQueuedFrames` | `64` | frames queued per client, then the client is closed |
| `maxQueuedBytes` | `67108864` | bytes queued for all clients of the instance together, at least `maxMessageSize`; beyond, the client with the most waiting is closed. A frame for many clients counts once |
| `maxMessageSize` | `1048576` | bytes, checked before publishing; announced in `osgi.messaging.maxMessageSize` |

Core: the four-argument constructor of `AbstractMessagingInstance` takes features the instance
never announces, even when the structured envelope would carry them (here the reply-to family).

Tests: `SseFramesTest` in the bundle; `SseBindingTest` in `org.gecko.messaging.sse.itest` with
Felix HTTP (Jetty 12): several clients per path and none on others, the event fields, heartbeat,
a client that does not read is closed without holding up the publisher or the others,
`authorizer` without service `503`, refused `403`, allowed stream, a foreign authorizer not used,
`maxConnections`, `maxMessageSize`, `405`, `400`, subscribe refused, no reply-to announced,
binary refused, and end to end a typed event through an outbound route of §13.8 to a client. The
TCK of §15 is not run against `sse`: it observes every behaviour through a subscription of the
instance under test, which a publish-only instance does not have.

---

## 14 Security

Security is a design principle of this specification: implementations MUST be safe by default and
MUST bound every resource a remote party can make them use.

### 14.1 Re-queue Bound

A message MUST be re-queued at most once (`Acknowledger.MAX_REQUEUES = 1`, fixed), and only on a
queue. A reject with re-queue of a re-queued message drops it, so a poison message cannot cycle
and occupy receivers; a reject on a topic never re-queues, so one receiver cannot multiply a
message to every subscriber. A failing acknowledgement decision (exception in function or filter)
rejects without re-queue. Undecodable messages are rejected without re-queue.

### 14.2 Reply Channels

A request chooses its reply channel; without a check, a sender could direct responses (and
handler side effects) to any channel the answering instance may write to. The whiteboard MUST
answer only reply channels starting with `osgi/messaging/reply/`, the subtree of the configured
`replyChannelPrefix` (prefix + `/`), or a configured `replyToAllowed` prefix (`*` for any);
refused requests are not handled and counted (`refusedRequests`).

In the other direction a responder names the channel a session's requester sends to (`accept`,
§9.7). The requester MUST send there only if the channel starts with a `sessionChannelAllowed`
prefix (default as `replyToAllowed`) or one the `openSession` context adds; otherwise a forged
or rogue `accept` could direct the requester's messages to any channel it may write to.

A failing responder answers with `replyerror=The responder failed` (§9.3): the error response
MUST NOT carry exception text or other internals of the responder. The requester quotes the
received reason cut to 64 characters without control characters.

#### 14.2.1 Feedback

A configuration error or a forged request MUST NOT make the implementation answer itself without
end: that would use up the broker, the network and the handler's side effects. The checks and the
marker of §9.8 are always on and cannot be switched off. A refused handler is logged; refused
messages are counted in `refusedRequests`.

### 14.3 CloudEvents Envelope

The JSON of the envelope and of event data is read and written by the public class
`org.gecko.messaging.core.cloudevents.Json` (nanojson behind bounds of its own, no reflection; one
parser for core and the Typed Event bridge). The structured envelope parser MUST refuse: nesting deeper than 64
levels (`Json.MAX_DEPTH`), number tokens longer than 64 characters (`Json.MAX_NUMBER_LENGTH`),
duplicate members, malformed escapes, control characters in strings, trailing content, a
`specversion` other than `1.0`, and events without `id`, `source` or `type`. Received values
quoted in exception messages are cut to 64 characters with control characters replaced by `?`, so
a sender can neither flood nor forge log lines.

An instance with CloudEvents takes CloudEvents only unless `cloudEvents.acceptPlain` is set
(§11.1): a message without the attributes is not treated as an event, and none are made up for it.

### 14.4 Credentials

- Service properties and `MessagingRuntimeDTO.connectionURI` show `uri` without user info.
- Configuration keys whose normalised name (lower case, without `-`, `_`, `.`) contains
  `password`, `secret`, `token`, `credential`, `apikey` or `privatekey`, and keys starting with
  `.`, are not service properties.
- When credentials (user name, password or user info) go over a plaintext scheme (`tcp`, `mqtt`,
  `ws`, `amqp`), the instance logs a warning recommending a TLS scheme.
- The passwords of the TLS stores (§2.2.1) are such keys: they appear in no service property, no
  DTO and no log or exception message. The paths of the stores are no secret and are service
  properties.
- Over a TLS scheme the broker certificate and its host name are always verified, on every
  binding (§2.2.1, §13.4).

### 14.5 Bounded Resources

| Resource | Bound |
|---|---|
| Threads | 1 scheduler + `workerThreads` + 1 callback thread per instance (idle ones end after 30 s); with `virtual`, tasks bounded by the buffers and the handlers' in-flight limits; WebSocket client `maxThreads` |
| Subscription buffers | `bufferSize` messages and `bufferBytes` bytes of payload and headers with `queuePolicy`; per subscription only lower (§7) |
| Unacknowledged messages | MQTT `receiveMaximum`/`maxInflight`, AMQP `prefetch` |
| Reply-to handlers | at most `bufferSize` requests in flight per handler, then caller runs |
| Payload size | `maxMessageSize` (MQTT, MQTT 3.1.1, AMQP, WebSocket; default 1 MiB), checked before sending and on receipt |
| WebSocket sessions | at most `maxPublishSessions` publish-only sessions (a request names its reply channel; unbounded, a sender could open a session per request) |
| WebSocket paths | no empty, `.` or `..` segments: no channel leaves the base path |
| Hub | `maxMessageSize`, `maxConnections` (256), `maxOutgoingFrames` (64, slow sessions closed), `maxQueuedBytes` (64 MiB for all sessions), `Origin` check against `allowedOrigins`, binds `localhost` by default, **no authentication — trusted networks only** |
| Re-queue memory (mqtt3) | 1024 fingerprints, per instance: with several instances on one queue a message all of them reject is re-queued once by each; an equal later message on the topic can be taken for the re-queued one and dropped. `mqtt` carries the marker in the message and is exact |
| SSE | `maxConnections` (64, then `503`), `maxQueuedFrames` (64, slow clients closed), `maxQueuedBytes` (64 MiB for all clients), `maxMessageSize`; no stream without an `SseAuthorizer` unless `authorization=gateway` is set; paths below `basePath` only; `GET` only |
| Typed Event bridge | nothing without a route and an allow-list; `maxSize` (64 KiB) per event, nesting 32, numbers 64 characters; drops counted, the first per reason logged |
| Reconnect | minimum delay 10 ms, jittered exponential backoff, gives up after 100 failed attempts in a row (`reconnectMaxAttempts`) |

---

## 15 Technology Compatibility Kit

Bundle `org.gecko.messaging.tck` (package `org.gecko.messaging.tck`) holds protocol-neutral JUnit 5
tests on OSGi-Test. They test the instance selected by a filter, check every announced feature
and that every feature not announced fails.

### 15.1 Framework Properties (`Tck`)

| Property | Default | Meaning |
|---|---|---|
| `org.gecko.messaging.tck.filter` | `(osgi.messaging.name=tck)` | selects the instance under test |
| `org.gecko.messaging.tck.timeout` | `10000` | ms to wait for anything |
| `org.gecko.messaging.tck.separator` | `/` | separator of channel segments |
| `org.gecko.messaging.tck.wildcard.single` | `+` | single-level wildcard |
| `org.gecko.messaging.tck.wildcard.multi` | `#` | multi-level wildcard |
| `org.gecko.messaging.tck.proxy.listen` | run project default | port of the `TcpProxy` |
| `org.gecko.messaging.tck.proxy.broker` | run project default | `host:port` of the broker |
| `org.gecko.messaging.tck.tls.uri` | — | URI (TLS scheme) of a broker that demands a client certificate; without it `TlsTest` is skipped |
| `org.gecko.messaging.tck.tls.keystore` | — | key store with a client certificate that broker accepts |
| `org.gecko.messaging.tck.tls.truststore` | — | trust store with the authority of that broker, one the JVM does not trust by itself |
| `org.gecko.messaging.tck.tls.password` | — | password of both stores |

Channels are unique per run (`tck/<random>/...`). Every test has a 60 s timeout; a service or
connection that never appeared fails later tests at once.

### 15.2 Feature-Driven Skipping

Positive tests are skipped (`assumeTrue`) when the feature is not announced; the negative tests in
`FeatureEnforcementTest` run exactly when it is not announced (`assumeFalse`) and expect
`FeatureNotSupportedException` with the feature name. Reconnect tests are skipped without a
`BrokerControl` service.

### 15.3 BrokerControl SPI and TcpProxy

`org.gecko.messaging.tck.spi.BrokerControl` (consumer type): `dropConnections()` drops every
connection of the instance under test (new ones accepted); `setAvailable(boolean)` makes the broker
unreachable or reachable. `TcpProxy` is an abstract `BrokerControl`: a TCP proxy between the
instances and the broker. A run project registers a subclass as immediate component, calls
`start(context, listenPort, "host:port")` on activation and `stop()` on deactivation; instances
connect to the proxy port.

### 15.4 Run Projects

A run project (`org.gecko.messaging.<binding>.tck`) contains:

- `bnd.bnd` — buildpath on the TCK; `-includeresource: OSGI-INF/configurator/=configs/` and a
  requirement on `osgi.configurator`; `-dependson` on API, core, binding and TCK.
- `configs/tck.json` — Configurator resource with two factory configurations: `<pid>~tck`
  (`osgi.messaging.name=tck`) and `<pid>~tckce` (`osgi.messaging.name=tck-cloudevents`,
  `cloudEvents=structured`); short `reconnectDelay`/`reconnectMaxDelay` (50/200 ms) and
  `connectTimeout` 3000 ms, URI pointing at the proxy.
- A `BrokerControl` component (`TcpProxy` subclass; in-memory: `InMemoryBrokerControl`).
- `tck.bndrun` and `tck-cloudevents.bndrun` — include `cnf/ext/tck-run.bnd` (Felix 7, JavaSE-21,
  `biz.aQute.tester.junit-platform`, SCR, Config Admin, Configurator, timeout 10000) and require
  TCK, binding and run project; the CloudEvents run sets the filter to
  `(osgi.messaging.name=tck-cloudevents)`.

Example (`org.gecko.messaging.mqtt.tck/configs/tck.json`):

```json
{
  ":configurator:resource-version": 1,
  "org.gecko.messaging.mqtt~tck": {
    "osgi.messaging.name": "tck", "uri": "tcp://localhost:11884",
    "reconnectDelay:Long": 50, "reconnectMaxDelay:Long": 200, "connectTimeout:Long": 3000
  },
  "org.gecko.messaging.mqtt~tckce": {
    "osgi.messaging.name": "tck-cloudevents", "uri": "tcp://localhost:11884",
    "reconnectDelay:Long": 50, "reconnectMaxDelay:Long": 200, "connectTimeout:Long": 3000,
    "cloudEvents": "structured"
  }
}
```

### 15.5 The Thirteen Runs

| # | Project | bndrun | Broker | BrokerControl | Extra properties |
|---|---|---|---|---|---|
| 1 | memory.tck | tck | in-memory `memory://tck` | `InMemoryBrokerControl` | — |
| 2 | memory.tck | tck-cloudevents | in-memory `memory://tck-cloudevents` | same | `org.gecko.messaging.memory.tck.broker=tck-cloudevents` |
| 3 | mqtt.tck | tck | Mosquitto 2 `:11883` (`docker/brokers.sh`) | `TcpProxy` `:11884` | — |
| 4 | mqtt.tck | tck-cloudevents | same | same | filter |
| 5 | mqtt3.tck | tck | Mosquitto 2 `:11883` | `TcpProxy` `:11886` | — |
| 6 | mqtt3.tck | tck-cloudevents | same | same | filter |
| 7 | amqp.tck | tck | RabbitMQ 4.1 `:15675` | `TcpProxy` `:15676` | separator `.`, wildcard.single `*` |
| 8 | amqp.tck | tck-cloudevents | same | same | filter, separator, wildcard |
| 9 | websocket.tck | tck | `WebSocketHub` `:18090` (in the run) | `TcpProxy` `:18091` | — |
| 10 | websocket.tck | tck-cloudevents | same | same | filter |
| 11 | memory.tck | tck-cloudevents-binary | in-memory `memory://tck-ce-binary` | `InMemoryBrokerControl` | filter, `org.gecko.messaging.memory.tck.broker=tck-ce-binary` |
| 12 | mqtt.tck | tck-cloudevents-binary | Mosquitto 2 `:11883` | `TcpProxy` `:11884` | filter |
| 13 | amqp.tck | tck-cloudevents-binary | RabbitMQ 4.1 `:15675` | `TcpProxy` `:15676` | filter, separator, wildcard |

Runs 11–13 use the CloudEvents binary mode, where the protocol has headers; the other
`tck-cloudevents` runs the structured mode.

Runs 3, 5 and 7 also run `TlsTest`: Mosquitto (`ssl://localhost:11887`) and RabbitMQ
(`amqps://localhost:15677`) listen over TLS as well and demand a client certificate there.
`docker/brokers.sh up` makes the certificates anew — an authority, the broker certificate for
`localhost`, and `client.p12` and `truststore.p12` in `build/tck-tls` (password `tck-tls`, the
properties `tck.tls` of `cnf/ext/tck-run.bnd`) — and needs `openssl` and the `keytool` of the JDK
for it. The TLS connections go to the broker directly, not through the proxy. `wss` is tested in
the WebSocket bundle against a server of the test (`WebSocketTlsTest`); the hub has no TLS.

### 15.6 Load Profiles

Every run project also has a `load.bndrun` (`LoadTest`, only with the framework property
`org.gecko.messaging.tck.load`) against an instance `tck-load` with a keep-alive of 2 s and a
buffer of 256: a protocol thread held up by a full buffer then shows as a reconnect. MQTT and
AMQP also have the scenario instances `tck-load-edge` and `tck-load-high` of §8, selected with
`LOAD_INSTANCE=<name>` in the environment (CI runs `tck-load` only). `ReceiveWindowTest` checks
that the window is lowered to `bufferSize` and that a stalled `BLOCK` subscriber with a buffer of
3 never blocks where the window follows the subscription (AMQP).

| Profile | Load | Asserted |
|---|---|---|
| `burstIsAbsorbed` | 500 messages at full speed, subscriber 2 ms per message | all, in order; no reconnect; the publisher is done before the subscriber |
| `sustainedLoadTheSubscriberKeepsUpWith` | 500/s for 5 s | all, in order; no reconnect |
| `sustainedLoadAboveTheSubscriberIsThrottled` (QoS) | 200/s for 6 s, subscriber 125/s | all, in order; no reconnect; the publisher keeps its rate |
| `aStalledSubscriberDoesNotBlockTheConnection` (QoS) | 100/s for 8 s, the subscriber stalls 10 s once | all, in order; no reconnect; the publisher keeps its rate |
| `aStreamPublishedAtFullSpeedStaysWithinTheWindow` | 3000 messages as one stream at full speed | all, in order; no failed publish; no reconnect |
| `aVideoStreamWithCommands` (sessions) | 32 KiB frames at 50/s, QoS 0, viewer 25/s with a 4-frame `DISCARD_OLDEST` buffer by key frame; 100 commands at QoS 1 | every command, in order, p99 latency below 2 s; gaps end at key frames; no reconnect |
| `aSlowSubscriberAtQos0KeepsTheLatest` | 400/s for 5 s at QoS 0, subscriber 100/s, buffer 16 `DISCARD_OLDEST` | every message received or counted as dropped; the newest arrives; no reconnect; the publisher keeps its rate |
| `requestsWithOneResponse` (reply-to whiteboard) | 8 requesters, 1000 requests each, one after the other | every request answered by its own response; no reconnect |
| `requestsWithAStreamOfResponses` (reply-to-many) | 4 requesters, 50 requests each, 100 responses per request at full speed | every stream complete and in order; no reconnect |
| `aSessionThatEchoes` (sessions) | 5000 messages as one stream into a session whose responder answers each | every echo, in order; no reconnect |

Throughput and latency (p50, p99, max) are reported as JUnit report entries, not asserted.
`LOAD_SCALE` in the environment scales counts and durations (CI: 1), `LOAD_PAYLOAD` sets the
bytes per message (1024), and with `LOAD_RESULTS=<file>` every profile appends its numbers to
that file, a JSON object per line. The first profile of a run waits for a warm-up of two seconds.
`performance/load-round.sh` runs every setup in turn for three rounds and prints median and range
(`performance/summary.py`, which also compares two rounds); it is run by hand, on a quiet machine. Without broker flow
control (no `qos` feature, WebSocket) the throttling profiles are skipped: a subscriber that stays
slower than the sender loses messages there.

### 15.7 Test Classes

| Class | Tests |
|---|---|
| `DynamicsTest` | `whatComesAndGoesLeavesNothingAndDisturbsNobody`, `aConnectionLostAgainAndAgainLeavesNothing`, `aBundleThatIsReplacedLeavesNothing`: rounds in random order; objects, threads, descriptors and services are counted before and after, and what grows with every block of rounds is a leak. `TCK_DYNAMICS_ROUNDS` (default 6) and `TCK_DYNAMICS_SEED` in the environment; alone: `LOAD_TEST=DynamicsTest LOAD_INSTANCE=tck` with `testrun.load` |
| `InstanceServicesTest` | `everyServiceCarriesTheInstanceProperties`, `builderIsPrototypeScoped`, `replyToPublisherExactlyWhenAnnounced`, `runtimeDescribesTheInstance`, `buildersAdaptOnlyToAnnouncedFeatures` |
| `PublishSubscribeTest` | `roundTrip`, `allByteValuesSurvive`, `emptyPayload`, `publishToGivenChannel`, `publishWithBuilderFunction`, `contextParameterReplacesTheMessageContext`, `subscribeWithContext`, `manyMessagesArriveInOrder`, `everySubscriberOfATopicReceives`, `closingTheStreamEndsTheSubscription`, `otherChannelsAreNotReceived` |
| `MessageContextTest` | `contentTypeAndEncodingTravel`, `headersTravel`, `correlationIdAndReplyToTravel`, `contextsAreImmutableAndBuildersReset`, `withContextStartsFromAnotherContext`, `payloadBuffersAreIndependent` |
| `ChannelTypesTest` | `queueDeliversEachMessageToOneReceiver`, `singleLevelWildcard`, `multiLevelWildcard`, `channelExtension` |
| `DeliveryOptionsTest` | `atLeastOnceIsConfirmed`, `atMostOnceIsAlwaysAccepted`, `invalidQosFails`, `timeToLiveIsAccepted`, `retainedMessageReachesLateSubscribers`, `aMessageAboveTheAnnouncedLimitFails` (runs announcing a limit) |
| `FeatureEnforcementTest` | `qos`, `headers`, `contentType`, `timeToLive`, `retain`, `channelExtension`, `queue`, `replyTo`, `acknowledge`, `cloudEvents`, `wildcard`, `unknownChannelTypeFails` |
| `AcknowledgeTest` | `filterDecidesBeforeTheStream`, `functionDecidesBeforeTheStream`, `manualAcknowledgeInTheStream`, `rejectedMessageIsRequeued`, `aMessageIsRequeuedAtMostOnce`, `aRejectOnATopicIsNotRequeued` |
| `ReplyToTest` | `singleResponseWithOwnCorrelationAndChannel`, `generatedCorrelationAndReplyChannel`, `concurrentRequestsGetTheirOwnResponses`, `noResponseTimesOut`, `manyResponsesEndWithTheCompleteHeader`, `manyResponsesTimeOutWithoutEnd` |
| `ReplyToWhiteboardTest` | `requestNamingAForeignReplyChannelIsNotAnswered`, `singleHandlerAnswers`, `manyHandlerStreamsAndCompletes`, `defaultReplyChannelForRequestsWithout`, `handlerWithoutTargetIsNotBound`, `unregisteringUnbinds`, `aFailingHandlerFailsTheRequestAtOnce`, `aFailingResponseStreamEndsWithAnError` |
| `AccountingTest` | `everyMessageOfSeveralSendersArrivesInTheOrderOfItsSender`, `whatASlowSubscriberDoesNotGetIsCountedAsDropped` (with a `Ledger`: sent, received, failed and counted as dropped add up, and match `SubscriptionDTO`) |
| `RuntimeTest` | `subscriptionsAreListed`, `listenerIsToldTheCurrentState`, `listenerWithForeignTargetHearsNothing` |
| `ReconnectTest` | `subscriptionsSurviveAConnectionLoss` (also asserts `DISCONNECTED` as previous state of the reconnect event), `publishFailsWhileDisconnectedAndWorksAfterwards` |
| `AwaitConnectionTest` | `aPublishWaitsForTheConnectionWhenConfigured`, `aStreamPublishWaitsForTheConnectionWhenConfigured` (runs with `BrokerControl` and Configuration Admin) |
| `TlsTest` | `aClientCertificateAuthenticatesTheInstance`, `theStorePasswordsAreNoServiceProperties`, `withoutAClientCertificateTheBrokerRefusesTheInstance`, `aBrokerOfAnUnknownAuthorityIsNotTrusted` (runs with `org.gecko.messaging.tck.tls.uri` and Configuration Admin) |
| `CloudEventsTest` | `attributesAndDataTravel`, `extensionsAreHeaders`, `generatedIdAndTime`, `plainMessagesTravelAsCloudEventsToo`, `aMessageThatIsNoCloudEventIsDroppedByDefault` |

---

## 16 Requirements Traceability

RFP 0192 lists the id MSG100 twice, for two different requirements. Both are kept here and labelled
**MSG100a** (fail on unknown or unsupported intents) and **MSG100b** (asynchronously send messages
to a channel).

| Id | Level | Requirement | Status | Section | TCK |
|---|---|---|---|---|---|
| MSG010 | MUST | Technology, vendor and protocol independent | Met | 1, 13 | all classes, run against five bindings (§15.5) |
| MSG030 | MUST | Configurable: address space, timeouts, QoS | Met | 2.2, 13 | `ReconnectTest` (reconnect settings), `DeliveryOptionsTest` |
| MSG050 | MUST | Announce capabilities/intents to consumers | Met | 2.3, 3 | `InstanceServicesTest.everyServiceCarriesTheInstanceProperties`, `runtimeDescribesTheInstance` |
| MSG060 | MUST | Information about registered channels, connection states | Met | 10, 12 | `RuntimeTest.subscriptionsAreListed`, `listenerIsToldTheCurrentState`, `listenerWithForeignTargetHearsNothing`; `ReconnectTest.subscriptionsSurviveAConnectionLoss` (previous state `DISCONNECTED`) |
| MSG070 | MUST | Asynchronous programming model | Met | 6, 7 | `PublishSubscribeTest.roundTrip`, `publishWithBuilderFunction` |
| MSG080 | MUST | Client API | Met | 5–9 | `PublishSubscribeTest`, `MessageContextTest` |
| MSG090 | MUST | Respect requested intents | Met | 3, 6, 8 | `DeliveryOptionsTest.*`, `ChannelTypesTest.*`, `AcknowledgeTest.*` (incl. `aRejectOnATopicIsNotRequeued`) |
| MSG095 | MUST | Announce supported intents | Met | 3, 13.1 | `InstanceServicesTest.buildersAdaptOnlyToAnnouncedFeatures`, `replyToPublisherExactlyWhenAnnounced` |
| MSG100a | MUST | Fail on unknown or unsupported intents | Met — unknown, implementation-specific extension keys are ignored (§3) | 3, 4.2 | `FeatureEnforcementTest.*` (incl. `wildcard`, `unknownChannelTypeFails`), `DeliveryOptionsTest.invalidQosFails`, `InstanceServicesTest.buildersAdaptOnlyToAnnouncedFeatures` |
| MSG100b | MUST | Asynchronously send messages to a channel | Met | 6 | `PublishSubscribeTest.roundTrip`, `publishToGivenChannel`, `contextParameterReplacesTheMessageContext` |
| MSG120 | MUST | Point-to-point channels | Met (not WebSocket) | 4.1 | `ChannelTypesTest.queueDeliversEachMessageToOneReceiver` |
| MSG130 | MUST | Publish-subscribe channels | Met | 4.1 | `PublishSubscribeTest.everySubscriberOfATopicReceives` |
| MSG140 | MUST | Quality of service | Met (AMQP 0–1, WebSocket 0) | 6 | `DeliveryOptionsTest.atLeastOnceIsConfirmed`, `atMostOnceIsAlwaysAccepted`, `invalidQosFails`, `subscriptionsOfOneChannelWithDifferentQosAllReceive` |
| MSG150 | MUST | Send-and-forget and send-and-forward | Met | 6 | `DeliveryOptionsTest.atMostOnceIsAlwaysAccepted`, `atLeastOnceIsConfirmed` |
| MSG160 | SHOULD | Reply-to, caller and receiver side | Met | 9 | `ReplyToTest.*`, `ReplyToWhiteboardTest.*` (incl. `requestNamingAForeignReplyChannelIsNotAnswered`, `aFailingHandlerFailsTheRequestAtOnce`, `aFailingResponseStreamEndsWithAnError`, `aSlowConsumerReceivesEveryResponseOfAFastResponder`; feedback §9.8: `aHandlerWhoseReplyChannelIsItsRequestChannelIsNotBound`, `aHandlerWhoseRequestChannelMatchesItsReplyChannelIsNotBound`, `aRequestWhoseReplyChannelIsTheRequestChannelIsNotHandled`, `twoHandlersDoNotAnswerEachOther`, `aResponseBuiltWithoutTheBuilderIsMarkedToo`), `ReplyToTest.aRequestWhoseReplyChannelIsItsChannelFails`, `aRequestOnTheReplyChannelIsNotTakenAsResponse`, `SessionTest.aSessionWhoseReplyChannelIsItsChannelFails` |
| MSG170 | SHOULD | Filter semantics: exchange/routing key, wildcards | Met (memory, MQTT, AMQP) | 4.2, 4.3 | `ChannelTypesTest.singleLevelWildcard`, `multiLevelWildcard`, `channelExtension` |
| MSG180 | MAY | Auto-create / do-not-autocreate | Met — do-not-autocreate kept on AMQP, refused with `FeatureNotSupportedException` where channels are created on first use (MQTT) | 4.4 | `ChannelTypesTest.noAutoCreateIsKeptOrRefused`, `DeliveryOptionsTest.durableQueueDelivers` |
| MSG200 | MUST | Byte bodies | Met | 5.1 | `PublishSubscribeTest.allByteValuesSurvive`, `emptyPayload`; `MessageContextTest.payloadBuffersAreIndependent` |
| MSG205 | MAY / SHOULD signal | Size limits, signalled | Met — `osgi.messaging.maxMessageSize` on mqtt, mqtt3, amqp, websocket; memory unlimited | 2.3, 6 | `DeliveryOptionsTest.aMessageAboveTheAnnouncedLimitFails` |
| MSG210 | SHOULD | Further properties: sequencing, correlation | Partly — correlation and per-subscription order, no sequence numbers | 5.2, 7, 9 | `MessageContextTest.correlationIdAndReplyToTravel`, `headersTravel`; `PublishSubscribeTest.manyMessagesArriveInOrder` |
| MSG220 | MAY | Content encoding | Met | 5.2 | `MessageContextTest.contentTypeAndEncodingTravel` |
| MSG230 | MAY | Time-to-live | Met (MQTT 5, AMQP; memory for retained messages) | 6, 13.7 | `DeliveryOptionsTest.timeToLiveIsAccepted` |
| MSG240 | MAY | Manual acknowledge/reject | Met | 8 | `AcknowledgeTest.*` (re-queue at most once, only on queues) |
| MSG250 | MAY | Journalling | Not supported | — | — |
| MSG260 | MUST | Identify the channel a message was received on | Met | 4.2, 5.2 | `PublishSubscribeTest.roundTrip`, `ChannelTypesTest.singleLevelWildcard`, `channelExtension` |

Out of scope: journalling (MSG250), exactly-once over AMQP, retained messages over AMQP and
WebSocket, buffering of messages published while disconnected.

---

## 17 Open Issues

### 17.1 Behaviour to Decide

1. **Unknown extension keys** (including unknown `osgi.messaging.*` keys) are ignored rather than
   refused; only known keys with unsupported values fail (MSG100a).

### 17.2 Gaps

2. **No sequence numbers** (MSG210 Partly: correlation and per-subscription order only) and no
   journalling (MSG250).
3. **The envelope limits of §14.3** (depth, number length) are unit-tested in core only, not in
   the TCK.
4. **MQTT does not announce `durable`**; sessions are configured with
   `cleanStart`/`sessionExpiryInterval` (mqtt) and `cleanSession` (mqtt3).

### 17.3 Resolved since the first draft

- GitHub #43: Typed Event bridge (§13.8): routes with allow-lists, CloudEvents with JSON data,
  loop and echo prevention by the id `<bridgeId>~<seq>`.
- GitHub #45: Server-Sent Events binding `sse` (§13.9), publish-only, authorization required by
  default.
- GitHub #44: reply-to never feeds back (§9.8, §14.2.1): handlers and requests whose channels
  overlap are refused, every message of an exchange but its request carries `replyexchange=true`
  and is never handled as a request. Echo of own publications is defined behaviour (§7).

- Received messages that are no CloudEvent: dropped and counted by default, delivered unchanged
  with `cloudEvents.acceptPlain` (§11.1).
- GitHub #12: `AbstractMessagingInstance` split — `CloudEventBinding` (chosen once at start),
  the acknowledgement decision in `AcknowledgeSupport`, the services in `OsgiBinding`,
  `Extensions` for extension values, `SimpleMessageContextBuilder.buildSimple()`, a `doClose()`
  hook with `stop()` final.
- GitHub #21: key store and trust store per instance (`tls.*`, §2.2.1) on mqtt, mqtt3, amqp and
  websocket — mutual TLS and private authorities; `amqps` verifies the broker certificate and
  host name instead of trusting any.
- GitHub #13: shared MQTT broker subscriptions take the highest QoS (`SubscriptionGroup`, §13.2).
- Reserved MQTT user properties `requeued` and `content-encoding` are refused as application
  headers; `autoCreate=false` is refused where channels are created on first use (MSG180).
- TCK runs for `durable`, `autoCreate` and the CloudEvents binary mode (§15.5).
- GitHub #20: publishing while not connected can wait for the connection, off by default
  (`publishAwaitConnection`, `streamPublishAwaitConnection`, §6.1, §6.2).

Wildcard enforcement, size limits on AMQP and WebSocket, the previous state of reconnect events,
feature names from `adapt()`, the `MessagePublisher`/`MessageSubscription` failure Javadoc,
`queuePolicy` and `configureResponse` Javadoc, error responses (`replyerror`), the MQTT shared
group `messaging`, re-queue only on queues, AMQP header types, comma-separated `replyToAllowed`
with the own prefix as subtree, and time-to-live of retained in-memory messages.
