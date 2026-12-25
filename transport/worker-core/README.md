# Worker Core

`transport:worker-core` is the Java 11 Worker mechanism shared by Java and
Android assemblies.

It owns:

- Worker event definitions, parameter resolution, dispatch, and outcome
  mapping.
- Final Definition registry composition from Core built-ins and Host-supplied
  extensions.
- `WorkerPreparation` and the default single-request Prepare implementation.
- `WorkerRunController`, the two-state coordinator for one explicit Worker
  run.
- `TextMessageWorkerTransportFactory` and the package-private one-endpoint
  `TextMessageWorkerTransport`.
- Polling Worker behavior and platform-neutral network Client contracts.

It does not own concrete networking, platform storage, Host process lifetime,
threads, executors, schedulers, connection registries, Adapter behavior,
Redis, or Kernel scheduling.

## Owners

```text
WorkerRunController
  -> one asynchronous start request on a platform-injected Control Executor
  -> exactly one Preparation per accepted start
  -> one short owner-local run state and at most one installed Transport
  -> discarded Prepare results and stale Transport callbacks cannot install
     or end another run
  -> STOPPED/RUNNING observation

TextMessageWorkerTransportFactory
  -> prepared Endpoint + immutable Dispatcher -> Transport

TextMessageWorkerTransport
  -> Adapter-directed identity DeliveryReport on every physical open
  -> strict DeliveryCommand decode
  -> direct Adapter connection-close termination
  -> synchronous Dispatcher for unary and management events
  -> optional connection-bound TASK stream on the injected execution resources
  -> one-shot DeliveryReport send
  -> direct terminal callback delegated to the current Run owner

TextMessageClient
  -> protocol connection and framing
  -> protocol read order within one physical connection
  -> terminal close with no callback-completion guarantee
  -> bounded reconnect within one prepared Endpoint

WorkerCommandDispatcher
  -> immutable Definitions assembled from platform defaults + Host extensions
  -> synchronous Definition resolution and Handler execution
  -> optional WorkerCommandOutcome.succeeded(payload) / failed(WorkerErrorCode, payload)
```

Core creates or closes no execution resource. `WorkerRunController` submits
only Preparation to its injected Control `Executor`; active stop revokes the
run and closes its Client directly outside the state gate. Platform assemblies
own that Executor and all networking threads.

## Message Path

Unary and management Commands follow this synchronous path.

```text
Client protocol callback
  -> TextMessageWorkerTransport strict decode
  -> ADAPTER/worker.connection.close: end current run
  -> WorkerCommandDispatcher.execute
  -> WorkerEventDefinition(eventName, resolver, handler)
  -> optional WorkerCommandOutcome
  -> Transport creates DeliveryReport.fromCommand(WORKER, workerId, ...)
  -> one send attempt on the current connection
```

A physical Client connection preserves its protocol read order, so its
callbacks directly process Commands without a Core queue or Command executor.
Core does not serialize callbacks across replaced physical Attempts or Worker
runs. A callback admitted before close may finish after the Run is revoked,
and a new Run may execute concurrently with that old Handler. Definitions and
side effects shared by Worker instances or runs must therefore be thread-safe.

`WorkerCommandDispatcher` compares the Command deadline with the local system
epoch-millisecond clock, resolves the immutable `messageType` Event Name, and
invokes the resolver and handler. It
returns only `WorkerCommandOutcome`; it does not know workerId or construct a
protocol Report. Transport owns Report routing and Worker source identity;
Delivery defines no outer message or correlation ID.

TASK and DIRECT_CALL execution use this same path. A Host exposes an
additional Worker capability with
`WorkerEventDefinition.extension("device.snapshot", ...)`, which registers
the full name `extension.worker.device.snapshot`. Core does not add a
Direct mode, queue, executor, or special handler registry. Command
`src` remains invocation evidence and does not participate in Handler lookup.
`DeliveryReport.fromCommand()` naturally sends the result back to
`dst=SERVER` and preserves the Server-owned opaque `forward` value.

Workers create Dispatchers through `WorkerCommandDispatcher.forWorker()` or
`forWorker(definitions)`. Java and Android assemblies call
`WorkerManagementEventDefinitions.assemble(propertiesProvider, extensions)`
to copy Host extensions, prepend the platform Definitions and construct that
one immutable Dispatcher map:

| Event | Input | Result payload |
| --- | --- | --- |
| `platform.worker.probe` | `null` | `{"reachable":true}` |
| `platform.worker.properties.snapshot` | `null` | `{"properties":{...}}` |
| `platform.worker.events.snapshot` | `null` | sorted full `eventNames` |

Properties are loaded from the original Host provider on every snapshot. The
assembly-only `clientWorkerKey` is never injected into this result. The map
must be JSON-safe and the encoded result is capped below the one MiB transport
frame limit; invalid or unavailable properties map through the existing `3303`
execution failure. The Event snapshot is precomputed during assembly, includes
itself and all Host extensions in lexical order, and must fit the same result
limit. It is execution evidence for this Worker process, not WorkerGroup
`eventCodes`, authorization or schedulability. Duplicate full Event Names fail
assembly. Host extensions cannot construct or replace `platform.worker.*`
events. Runtime mutation and last-wins replacement are not supported.

An Event Name is the compatibility identity. Adding optional input or output
fields without changing existing meaning may retain the name. Incompatible
input, output, semantics or side effects require a new full name such as
`extension.worker.device.snapshot.v2`. Dispatcher lookup remains exact: Core
does not provide aliases, wildcard or prefix matching, dual lookup or fallback.

| Local diagnostic | Explicit outcome |
| --- | --- |
| empty string | Success: Handler returned a non-empty result payload |
| `3301` | Resolver or handler rejected event input |
| `3302` | No definition exists for `messageType` |
| `3303` | Handler execution failed |
| `3304` | Handler returned invalid output |

Success/failure is selected by the actual Dispatcher branch, not by parsing a
code. TextMessage and Polling produce the fixed `platform.worker.command.succeeded`
or `platform.worker.command.failed` event and retain the original Command
`forward` and opaque output. Report events are not installed in the Handler map.
Local typed errors still support Android capability HTTP status mapping;
Report diagnostic strings have no routing meaning.

Expired Commands are dropped before Handler invocation. A malformed frame or
an unexpected processing failure is logged with a Worker-owned `3xxx` code and
does not make the Worker reconnect. If a Result send is not accepted, the
Result is discarded. Long-connection Commands and Results are never queued, cached, or
replayed. Polling retains only its existing pending-result submission behavior;
later observations do not enter that pending execution Result.

## Streaming execution

A Host can attach a shared one-way `WorkerStreamDefinition.Drain` to
separate replica definitions. Withdrawal closes admission to this cohort.
An admitted execution holds its reference from enqueue through the terminal
send attempt, even after seal detaches the active slot. Cancel and DATA stay
on their original connection. An idle withdrawn replica may disconnect
independently. A new installation uses a fresh drain. Local completion gives
no guarantee of remote receipt.

[WorkerStreams](src/main/java/com/xa/mass/worker/runtime/WorkerStreams.java) shares one
execution implementation across the text transport and [local delivery](../../server_jvm/README.md#built-in-adapter).
An output checks the original binding and accepts a typed Report. The text
transport owns frame encoding and socket queue limits. Local delivery enters
the Server's bounded stream directly. Both require an asynchronous executor.

[Java WebSocket Workers](../java-worker/README.md#streaming-worker) can register
one `WorkerStreamDefinition` alongside the three built-in management events.
The stream appears in Events Snapshot. Only a TASK Command with that exact
name enters the stream path. A Direct Call cannot start a stream. The reader
checks the deadline and correlation, reserves the logical Worker's single slot
and submits the resolver and Handler to the injected executor. Management and
cancel remain readable. Another execution while busy fails without queueing.

The slot belongs to the logical Worker across runs. Each execution holds the
original binding (physical connection or local route) and opaque forward. Only the bound producer can
send [stream data and its receipt](../worker-delivery-contract/README.md#streaming-task).
One output fragment is at most 32 KiB of UTF-8. A send that would take the
socket queue above 256 KiB fails the execution. Delivery acceptance is local.
The receiver independently checks the actual data and correlated TASK Result.

Each execution serializes DATA, trace output and sealing with its own
`ReentrantLock`. A local send may wait for Server ingress on a Java 21
virtual thread. Holding a Java monitor across that wait would pin the
carrier needed by the consumer. Cancellation uses the separate Worker
slot monitor and never waits for the output lock.

The original deadline includes 250 ms reserved for result submission. The
platform timer revokes output even when the Handler is blocked. A matching
cancel, deadline, failure or connection loss requests the registered abort
action once on the injected executor. A late registration still observes
cancellation. If shutdown rejects the submission during registration or
terminal rejection, the Handler thread runs the abort outside both locks.
The Handler must arrange to exit
on cancellation. Its slot remains occupied until it exits, even after reconnect
or explicit restart. An admitted invocation reports failure only at exit,
including when cancellation suppressed entry. Rejection before admission can
fail immediately. After Handler exit, the last emit completes before the slot
is detached and the digest and counters become immutable. The Handler then
removes its deadline and sends the terminal outside both locks. A revoked
Handler retains at most its original timer until expiry or exit. The timer
checks execution identity and cannot revoke a successor. A consumer can
cancel synchronously during DATA delivery. Only the original live binding can
accept the terminal before the deadline. A failed terminal send ends the
attempt without replay.
Core owns no network resources, Handler threads or scheduler.

`WorkerStreamExecution.tryTrace(fields)` sends an optional application
observation only on the live execution's route. The SDK supplies the stream
and routing identities. Applications supply small scalar fields and own the
allowlist. Invalid fields, a payload over 512 UTF-8 bytes, a queue that would
exceed 128 KiB or a rejected send return false. True records local acceptance
only. Traces never increment sequence, affect the receipt or request a retry.

Ordinary Text Message, Polling and built-in Handlers use
[WorkerCommandOutcome.toReport](src/main/java/com/xa/mass/worker/execution/WorkerCommandOutcome.java)
to reply to the original Command sender with its opaque forward, event,
diagnostic and payload. A missing outcome produces no reply. Properties
management and stream terminal receipts retain their own contracts.

## Later Task Outcome Observations

The existing single-argument Handler remains an ordinary RPC Handler. A Host
can use the two-argument `extension(...)` overload to retain a
`WorkerOutcomeReporter` after its synchronous execution returns. For example,
with a Host-owned messaging client and callback association:

```java
WorkerEventDefinition.extension(
    "message.send",
    WorkerEventParameterResolvers.jsonMap(),
    (parameters, reporter) -> {
        String externalId = messaging.send(parameters);
        messaging.onDelivered(externalId, time -> reporter.report(7, time, null));
        messaging.onRead(externalId, time -> reporter.report(8, time, null));
        messaging.onReply(externalId,
            (time, text) -> reporter.report(9, time, text));
        return "sent";
    }
);
```

`messaging` represents the Host's business integration; the Host owns association
and callback cleanup. Core keeps no Reporter collection. Java and Android use
the same Core overload and implementation, without a Task mode or creation flag.
The ordinary return still produces execution-success evidence. Downstream Result
processing requests release of the correlated execution lease; returning from
the Handler does not acknowledge delivery or release. Later reports refer to
that same Item without managing Worker leases.

`report(tag, observedAtMillis, nullablePayload)` accepts tags 6..9, a positive
reported epoch-millisecond time, and optional nonblank content. Server also
checks the Score Owner time range. Transport binds the original opaque `forward`
and Worker send path; the Handler never parses Task, Item or Lease coordinates.
The exact event is `platform.worker.task-outcome.observed`, with WORKER source
and TASK destination. Non-TASK calls receive an unavailable Reporter returning
false, so DIRECT_CALL remains one response.

[WorkerOutcomeReports](src/main/java/com/xa/mass/worker/execution/WorkerOutcomeReports.java)
encodes the entire observation once and checks the 1,000,000-byte UTF-8
limit including the envelope and forward. Network senders use the checked
frame. In-process delivery uses the original checked report object.
A retained callback keeps the original forward and send path without
retaining the input Command.

Reporting runs on the caller's thread and returns local acceptance, not delivery
or processing acknowledgement. Invalid input, oversize frames, closed/stopped
runs and send failures return false. Transparent reconnect keeps the same
Reporter's send path; stopping or closing its run prevents transfer to a new run.
Task completion or closure does not end a retained Item's outcome observation
window. That Item-level contract does not extend the Reporter's original run:
the Host still owns callback cleanup, and a stopped run's Reporter remains
unavailable even if the Item is retained.
WebSocket and Socket send through their existing Client. Polling uses the existing
point Report HTTP and never occupies or retries through `pendingResult`.
Core adds no queue, thread, automatic retry or callback-completion fence.

Server's example names are delivered/read/replied for 7/8/9. Kernel advances
generic terminal state; Result content separately prefers higher tag, then later
reported milliseconds. Equal times retain the stored content. State-only reports
do not erase content. Existing `items:states` and repeatable `results:load` queries
expose state and latest content independently. Evidence loss has no replay or
repair guarantee; detailed commit boundaries belong to the
[Result Owner](../../kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md).

On every physical connection open, Transport first sends
`DeliveryReport(src=WORKER,sourceId=workerId,dst=ADAPTER,`
`messageType=worker.connection.identify,`
`payload="null",forward="")`. `PreparedWorker` and the Transport factory carry
only the prepared workerId and Endpoint; WorkerGroup remains a Prepare
control-plane coordinate owned by Preparation. Identity has no message ID or
correlation value. A failed identity send asks
the Client to close the current physical connection and consume its normal
reconnect budget. A non-expired `ADAPTER/worker.connection.close` Command is
the only protocol event that directly ends the current run. It is consumed by
Transport and produces no DeliveryReport; it never enters the business
Dispatcher.

## Properties Reporting

Java and Android use one Host `WorkerPropertiesProvider` for preparation,
snapshot Commands and explicit reporting. It supplies a consistent complete
`Map<String, String>`; the [Properties event schema](../EVENTS.md#worker-produced-property-observation)
defines accepted keys, values, merge/replacement semantics and the encoded
Report limit. The Provider must not expose the assembly-owned `clientWorkerKey`.
Core retains no Properties copy, patch history, watcher or second Provider.

`reportProperties()` reads the Provider once and sends
`platform.worker.properties.replaced`. The update overload
`reportProperties(Map<String, String> updates)` sends only its arguments as
`platform.worker.properties.updated`; the Host first updates its own complete
snapshot. The Controller captures its current Transport under the run gate,
then performs Provider reads, encoding and sending outside it. Inactive,
disconnected, stopped, closed or otherwise unaccepted sends return false.
Invalid update arguments throw; Provider failures return false with safe
diagnostics and do not end the run. The return value is local Client acceptance.
No ACK, Prepare, retry or publication queue is added.

On an ADAPTER-origin `platform.worker.properties.snapshot` Command, a successful
output becomes one `WORKER -> ADAPTER platform.worker.properties.replaced`
Report. Core extracts the Map from that output without another Provider read
or an additional ordinary Result. TASK/SERVER snapshot calls keep their wrapped
`{"properties":{...}}` Result, destination and correlation. Client `onOpen`
still sends only identity; there is no local ready state or identity ACK.

Every send uses the captured run's Client. A stop can revoke that run while
Provider work or sending is in progress; the old Client rejects late sends
best effort and never transfers them to a new run. Concurrent reports have no
cross-Attempt ordering promise. Core does not retain or retry a rejected or
lost report and has no upstream publisher, Matching dependency or scheduling
side effect.

The [Adapter Properties Owner](../netty-adapter/README.md#worker-properties-projection)
owns verified baseline requests, local cache admission and upstream loss.
[Server admission](../../server_jvm/README.md#runtime-worker-properties-admission)
owns persistent replacement through `WorkerProperties` and separate candidate
invalidation. A prepared Worker can remain without Matching facts after lost
publication. Polling has no equivalent Properties observation path; a new
Polling Worker can use an independent Identity query or explicitly supplied
Any Pool without a facts baseline.

## One Worker Run

One accepted `WorkerRunController.start()` represents one complete run:

```text
RUNNING
  -> submit exactly one WorkerPreparation.prepare()
  -> WorkerPreparationResult: prepared coordinate or connection cooldown
  -> create and start one TextMessageWorkerTransport
  -> Client reconnects within that Endpoint budget
  -> current Transport identity accepts one terminal transition
  -> STOPPED
```

Java Manager hosts may instead call `start(WorkerPreparationResult)` with an outcome
returned by their own explicit batch Prepare. That run uses the same state
fence and Transport creation path but does not invoke the Controller's
`WorkerPreparation`; the injected coordinate is not retained for a later run.
Core does not own the batch protocol or Properties aggregation.

`WorkerControlPreparation` owns `WorkerPropertiesProvider` and
`WorkerControlClient`. Each call loads one Properties map, validates and
copies its flat string KV entries, and performs exactly one Prepare request. Server resolves
the long-lived Worker ID from `workerGroupId + clientWorkerKey` and returns a
tagged outcome. `prepared` includes workerId, transportType and endpointUri;
`cooldown` includes workerId and cooldownUntilMillis with no Endpoint. Binding
and minimal Kernel initialization remain Server operations; identity resolution
may already have side effects when a cooldown is returned. `PreparedWorker`
remains a success-only coordinate inside `WorkerPreparationResult`.
Core never persists Worker ID, starts networking, or executes
Commands during preparation. It requires `workerId` to be non-blank but does
not parse its Server-owned format.

Prepare carries the existing Map for Server-owned identity resolution and does
not persist Matching facts. Live observation uses the separate
[Properties reporting path](#properties-reporting).

Cooldown ends the run without creating a Transport. Preparation failure or Endpoint termination ends the run. Core does not retry
Preparation, schedule restart, or persist the Endpoint URI. A Host may
explicitly call `start()` again. Temporary disconnects remain inside the
current `TextMessageClient` and reuse the current URI.

During Preparation, `stop()` marks that one side-effectful Prepare result for
discard and keeps the call single-flight until it returns; no Transport can be
installed from that result. This is control-call convergence, not a paused
Worker. After a Transport is installed, `stop()` first commits `STOPPED` and
detaches the current Transport, then closes its Client outside the state gate.
It does not enter the Control Executor or wait for Adapter acknowledgement.
Active stop does not wait for an admitted Handler, which may finish later while
its old Client rejects sends. Java and Android both follow that contract; see
Android [callback admission and close](../android-worker/README.md#callback-admission-and-close).
`close()` is terminal, closes Preparation and the current Client, and Core adds
no callback-completion fence or cross-run pending Result.

## Lifecycle

`WorkerLifecycle` exposes `start`, `stop`, `close`, `snapshot`, and Listener
registration. `start()` submits control work without waiting for Prepare;
active `stop()` commits its state before Client teardown. Its observable state
is only `STOPPED / RUNNING`; `RUNNING` includes a queued or executing
Preparation, a discarded Prepare result waiting for that one call to return,
Client connection and reconnect, and unary or streaming Handler execution. An active
stop commits `STOPPED` directly; endpoint exhaustion and Adapter close Commands
also end the current run. The state does not assert physical connectivity,
Adapter route verification, Kernel online truth, scheduling availability, or
pause state.

Lifecycle Listener calls are synchronous best-effort level observations after
the owner transition. Notifications may repeat or race; `snapshot()` is
authoritative.
Hosts move UI or blocking observation work to their own platform execution
mechanism.

`Snapshot.connectionState()` is a separate read-only local observation.
Java WebSocket reports `CONNECTING` after Prepare, `OPEN` after local Identify
submission, `DISCONNECTED` on observed physical loss and `EXHAUSTED` when
the Endpoint retry budget ends. Exhaustion stops the Run with `UNAVAILABLE`.
Before a connection is observed and for other Clients the default is
`UNOBSERVED`. A replacement attempt cannot inherit the old socket's observations.
Only Runtime verification and scheduling observations establish execution eligibility.

Snapshots distinguish `COOLDOWN`, `UNAVAILABLE`, `REJECTED`, `MANUAL` and
`TERMINATED` stop reasons without parsing diagnostics. A cooldown snapshot carries
the known Worker ID and the Server deadline, with no Endpoint. A new accepted start
clears those fields before asynchronous preparation. The state remains
`STOPPED / RUNNING`; stop reasons are observations, not scheduling state.
Hosts may use explicit cooldown as input to their own bounded retry policy;
Core never creates a retry timer. Transient preparation I/O and service failures
and HTTP 429 are `UNAVAILABLE`; invalid responses, configuration and permanent control rejection
are `REJECTED`.

The close reason is best-effort delivery. A busy synchronous Handler or lost
connection can prevent the cooldown Command from being received; endpoint loss
then remains `UNAVAILABLE`, not an invented cooldown. Server still rejects a
cooled identity on its next admission. A subsequent explicit or new-process
Prepare discovers the authoritative decision; ordinary network failure does not
silently acquire a new automatic Prepare loop.

There is no local Command injection or Properties-refresh lifecycle method.
Do not add in-flight registries or Result caches to Core.
Platform and extension capabilities use statically assembled
`WorkerEventDefinition` values delivered through ordinary `DeliveryCommand`
messages. SERVER and TASK Commands share the same immutable Event Name map and
physical connection callback path. A Direct Command cannot preempt a TASK
Handler already executing on that same physical protocol path, but Core does
not prevent overlap with a replaced Attempt or a newly started Run. Worker
Core neither reads score nor implements authority priority; a synchronous
Handler must remain bounded and thread-safe.

## Client Boundary

Core exposes string-only `WorkerPointClient` and `TextMessageClient`, plus the
JDK-type-only `WorkerControlClient`. Per-run Client creation remains local to
`TextMessageWorkerTransportFactory` because the Endpoint URI is only known
after preparation.
Concrete Clients own I/O, framing, reconnect timers, physical-attempt
filtering, and callback admission. Their expensive infrastructure comes from
the platform assembly; closing one Client closes only that connection.

The [Java streaming client](../java-worker/README.md#streaming-connection-liveness)
uses WebSocket Ping/Pong to expose silent loss to the same disconnect path.
Core revokes the bound execution and requests its abort action exactly as for
other physical failures. Ping does not renew the Command deadline, Worker
lease or scheduling eligibility.

`TextMessageClient.Listener` exposes `onOpen`, `onMessage`, and
`onEndpointTerminated`. Java WebSocket adds connection-aware open and message
callback and `onDisconnected` even on transient loss. The default methods
preserve the plain text path for other Clients. A connection handle can check
current ownership and send bounded text only on its own socket. A Client
suppresses callbacks not yet admitted from
superseded physical connections. The target close contract establishes no
callback-completion fence: admitted callbacks may finish naturally, including a
callback that closes its own Client. Java WebSocket returns after committing
terminal state and requesting socket teardown. Android follows the same
[admission and close contract](../android-worker/README.md#callback-admission-and-close). Core adds no global
serialization across physical Attempts. `send()` reports only whether the
current network stack accepted the frame.

`TextMessageReconnectPolicy` defaults to 20 unstable attempts, a fixed
500 ms interval and a 10 second stable window. `of(...)` keeps a fixed
interval. Hosts can opt into `stepped(...)` to wait
`base interval × ceil(consecutive failures / attempts per step)` after
each failure below the limit. The first failure counts as one. Reaching
the limit ends the run without scheduling another attempt. A stable
connection resets the count and the delay together. The threadless
`TextMessageReconnectState` remains an optional helper for concrete Clients;
each Client still owns its timer and I/O actions.

`WorkerConnectionOptions.defaults()` groups the 10 second Control request
timeout with the default reconnect policy. Java and Android direct factories
accept this immutable value only when a Host needs non-default connection
settings.

`options.withGatewayCredential(WorkerGatewayCredential.of(keyId, secret))`
returns a new immutable option value for a trusted-environment HTTPS/WSS gateway.
The default has no credential. The credential validates bounded input and has a
redacted `toString`; its `authorizationHeader()` is sensitive request material,
never Worker Properties, payload, identity or log content. Secret generation,
private storage and rotation belong to the Host/deployment. A Host can call
`validateRuntimeUri` before preparing inventory.

With this option Java and Android require an HTTPS Runtime URI without userinfo,
query or fragment and WEBSOCKET transport. A returned Endpoint must be WSS with
the same case-insensitive host and effective port (default 443), also without
userinfo, query or fragment. The platform request clients send Basic credentials
on Prepare and every WebSocket handshake, including reconnects; authenticated
requests do not follow redirects. Credentials are never sent to an unapproved
Endpoint. Unauthenticated local defaults retain their existing behavior.

Basic credentials admit trusted Hosts to the legacy Worker domain. For the
deployment's Provider Group both Java and Android Hosts use `options.withProviderAccessKey(key)`.
It sends the user's Bearer key on Prepare and each same-origin WSS upgrade.
The Server authorizes the Provider and verifies ownership of the first Worker
ID on each physical connection. Updated credentials take effect through
explicit Host replacement/restart. An admitted connection continues on its
existing lifecycle when a credential changes.

`PollingWorkerTransport` remains a separate request-response mechanism and
accepts an already assembled `WorkerCommandExecutor`; it does not compose
Definition collections.

## Verification

```text
./gradlew :transport:worker-core:test
```
