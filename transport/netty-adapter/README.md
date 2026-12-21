# XA Mass Netty Worker Delivery Adapter

Status: Java 21 multi-endpoint Adapter with explicit aggregate, Batch Dispatcher,
connection, and complete WebSocket / line-Socket physical Server owners.

The production owner cut is frozen. Hardening may refine an owner's local
behavior and proof, but must not introduce a dynamic lifecycle registry,
shared Server base, Session, Bridge, reflection, ServiceLoader, or
protocol-extension framework.

This module is a plain `java-library`. It does not depend on Spring, Server,
Kernel, Redis, score, or Pacer code. It reaches the Server Worker Delivery
Command and Report batch APIs through one `WorkerDeliveryRemoteApi`. First
route verification uses the injected `WorkerRouteVerifier` application port;
every new physical connection is verified, including reconnects and replacements.
All Adapter instances share one process-lifetime JDK `HttpClient` for physical
HTTP resources.

The existing Adapter Manager can also own a [Built-in Adapter](../../server_jvm/README.md#built-in-adapter).
Only Netty instances use this module's listener, connection verification and
batch HTTP client. A verified streaming route binds to one physical connection
here and one installed Handler binding on the in-process path. Neither may
transfer an active execution to a replacement route.

[AdapterServiceability](src/main/java/com/xa/mass/workerdelivery/adapter/application/AdapterServiceability.java)
checks the Worker ID list, encodes route snapshots and constructs transition
and expiry evidence for both Adapters. The Netty registry supplies its actual
channel observations. The static Netty management map retains its own close
and Properties operations. Only the connection snapshot accepts a KERNEL caller.

## Instance Boundary

Server creates one process-scoped `NettyWorkerDeliveryAdapterFactory` from
the Remote API base URI, request timeout, and one `WorkerRouteVerifier`. The
Factory owns one immutable `WorkerDeliveryRemoteApi` and one codec, and creates
the two finite physical protocol variants from a complete
`NettyWorkerDeliveryAdapterConfig`. It
returns only the public `WorkerDeliveryAdapter` contract. Both variants
instantiate the same
package-private `NettyWorkerDeliveryAdapter`; every instance independently
owns:

```text
adapterId = endpointManagerId
listenHost + listenPort
one `WorkerConnectionMechanism`, `WorkerRouteRegistry`, and properties cache
one sharable `WorkerConnectionInboundHandler` adapting Netty callbacks
one complete `WebSocketNettyWorkerServer` or `SocketNettyWorkerServer`, with
one acceptor EventLoop and a CPU-bounded child EventLoop group
one fixed `AdapterProcessManager` with Command and Report Dispatchers
one retry-only Command Queue and four destination-specific Report Queues
one pure `DeliveryCommandProcess` and one `DeliveryReportDispatcher`
two resident daemon platform threads, one owned by each Dispatcher
```

The common Adapter aggregate owns public lifecycle and network ordering. Its
fixed `AdapterProcessManager` owns the two Dispatcher lifecycles and one shared
join deadline; it is not a Process registry. The Command
`BatchDispatcher<DeliveryCommandItem>` owns one finite retry Queue, its current
batch, retry placement, interruptible backoff, stop intent, and named daemon
platform thread. It also calls its fixed fresh supplier once per outer
iteration. `DeliveryCommandProcess` processes one supplied batch once and owns
no Queue, loop, sleep, thread, pending batch, or lifecycle state. The
`DeliveryReportDispatcher` owns four finite destination Queues, one rotating
consumer, destination-specific failure policy, and the second named daemon
platform thread. Queue count does not determine thread count.
The stateless inbound Handler only forwards normalized text, inactive, and
failure callbacks.
The shared connection mechanism owns identity
interpretation, route verification, Command routing, and Result ingress; its
Registry alone owns
the single per-Worker route truth. Each claimed Channel carries its Worker
identity and completed-verification mark as Adapter-local Netty metadata for
inbound correlation and admission. The selected
physical Server owns its listener, acceptor EventLoop, child EventLoop group,
all child Channels, complete Pipeline, framing, physical writes, asynchronous
write failures, and close behavior. These are internal owners, not a public SPI
or transport-kind branch.

The supported construction surface is deliberately limited to
`WorkerDeliveryAdapter`, `WorkerDeliveryAdapterManager`,
`WorkerRouteVerifier`, `NettyWorkerDeliveryAdapterConfig`, and
`NettyWorkerDeliveryAdapterFactory`. The config is one flat, complete Adapter
construction value; the Factory destructures it and passes each internal owner
only its own primitive values. Java types
under `netty.internal` are `public` only where repository packages must
collaborate without JPMS; they are repository-internal and carry no external
compatibility promise.

Implementation packages follow owner responsibility rather than protocol
similarity:

```text
netty/
  one complete public config + process factory + package-private aggregate
netty/internal/process/
  fixed Process Manager + Command Batch Dispatcher + Report Dispatcher
  + one pure Command Processor
netty/internal/connection/
  one Netty callback adapter + shared connection semantics + pure route truth
netty/internal/remote/
  one Factory-owned Remote API facade + one process-shared JDK HTTP client
netty/internal/network/
  internal Server contract + complete WebSocket and Socket physical owners
```

Java collaborators crossing those owner packages are `public` only for module
assembly and remain under `netty.internal`; they are not supported construction
contracts, and Server is guarded from importing them.
`WorkerConnectionInboundHandler` has only one dependency: the connection
mechanism. It owns no codec, route, verification, Result, or physical network
behavior. The shared connection mechanism exposes a concrete `deliver(...)`
owner operation and depends only on `WorkerRouteVerifier` plus the Report
`DeliveryReportDispatcher`. It sees normalized strings and Netty Channels as route
addresses, but all physical write/close operations return through
`NettyWorkerServer`; it does not see WebSocket
frames, Socket lines, handshake types, listener resources, or Pipeline
mutation.

`WorkerDeliveryRemoteApi` owns the two fixed Command consume and Report append
methods, including their paths, wire JSON, expected HTTP statuses, and
method-specific failure classification. One instance is
created per process Factory and keeps only its immutable base URI, request
timeout, and codec; every Adapter created by that Factory uses the same facade.
Its process-level static JDK `HttpClient` keeps shared connection resources,
uses HTTP/1.1, carries no Adapter configuration, and has no Adapter lifecycle.
Its explicit process-level virtual-thread executor owns HTTP execution without
restoring the JDK client's default cached platform-thread pool. Each request
receives the Factory-owned facade's timeout. Processes and connection mechanism
never see the Client, URL, status, or HTTP JSON contract.

WebSocket and Socket keep complete, separately understandable physical Server
implementations. Parameterized tests constrain their common physical contract
and only three cross-layer Adapter paths: Command/Result round trip, verified
reconnect, and rejection flush-before-close. Production does not share a
lifecycle helper or base class.

`WorkerDeliveryAdapterManager` manages complete instances: register before
start, start in order, and close in reverse order. Its narrow connection-control
operations validate a locally running Adapter and revoke one known Worker's
routes. They do not expose a generic lookup or observation directory. Multiple instances in one JVM are
meaningful only when they use different listener endpoints and different
endpoint-manager mailboxes.

Do not run competing Adapter instances for the same `endpointManagerId`.
Each physical Server keeps accept independent from established-connection I/O.
It owns one acceptor thread, an accept backlog of `4096`, and
`max(4, availableProcessors * 2)` child EventLoop threads. Netty preserves one
Channel's callback order while allowing different Worker Channels to progress
independently. The CPU-derived I/O width and listen backlog are internal
physical-Server policy, not Worker execution threads or per-Worker resources.

## Connection Protocol

[Server streaming RPC](../../server_jvm/README.md#local-streaming-rpc)
installs a local `VerifiedRouteExtension` on the WebSocket Adapter. Each verified
physical connection has its own route handle. Its admission time bound defaults
to zero. A reinstalled [local route](../../server_jvm/README.md#built-in-adapter)
can supply a process-local monotonic bound for Server's Session check. This
value never travels on the wire. The existing Server verification
supplies the Group from the registered Worker descriptor for that connection.
The handle checks current ownership before writing a Command, and disconnect
notifies the extension for that connection. The extension may consume a report
only after the Adapter has verified the Worker identity and checked its source.
For extension-delivered TASK Commands the route reserves one opaque forward
and deadline before the physical write. No private Command body or consumer is
retained there. A second live delivery cannot displace it. After payload
validation the extension calls `Route.acceptTerminal` to match the original
Worker, current route, TASK direction, event, forward and deadline exactly once.
Detaching a live consumer does not erase this correlation. A late control
cannot target the next execution. Expired state is discarded on access and
each replacement connection gets a fresh handle. Ordinary pass-through
Commands, Direct Calls and later Item observations do not claim this slot.
For private delivery Server rejects unexpected TASK or SERVER payloads from
the dedicated Group even when execution context is missing. Properties and
connection control retain their existing admission path. Server owns stream
buffers, framing and receipt checks. Assemblies without streaming take the
ordinary Command and Report paths below.

WebSocket uses:

```text
/api/v1/worker-delivery/websocket
```

Socket uses one compact JSON value per UTF-8 line. Both transports start
without an active Worker route. The first inbound value must be this strict
Adapter-directed identity Report:

```json
{
  "dst":"ADAPTER",
  "forward":"",
  "messageType":"worker.connection.identify",
  "diagnosticCode":"",
  "payload":"null",
  "sourceId":"server-issued-worker-id",
  "src":"WORKER"
}
```

Every physical connection sends this identity first. Adapter requires
`src=WORKER`, a non-blank opaque `sourceId`, and exact `null` payload. It does
not parse the workerId format.

Each physical connection submits one route-verification request. The first
Channel atomically claims the single pending slot; another pending Channel for
the same workerId is physically closed. An existing verified Channel remains
usable while its replacement is pending. Server confirms that the workerId's
current Endpoint Binding points to this Adapter's `endpointManagerId` and that
its current connection control permits admission. A loopback WSS ingress can
supply the Provider user authenticated for this upgrade in `X-XA-Provider-User`.
The gateway must strip client-supplied identity headers. The Adapter accepts
this header only over a local loopback connection, associates it with the
physical Channel and passes it once to Server along with the first Worker ID.
Server checks the ID's registered owner and configured supply Group. A trusted
Host connection carries no Provider subject. Successful verification
atomically installs that exact pending Channel as the current route without an
identity ACK. No WorkerGroup metadata is stored on the Channel or route. A
`WorkerRouteVerifier.REJECTED` decision causes the Adapter to write
`DeliveryCommand(ADAPTER -> WORKER, worker.connection.close, payload="null")`
and close the physical Channel after the write flushes. A `COOLDOWN` decision
sends the same terminal command with the strict structured payload
`{"reason":"cooldown","cooldownUntilMillis":...}`. An exceptional
verification completion only closes the physical Channel, allowing the Worker
Client to consume its current-Endpoint reconnect budget.

An unverified Channel is never visible to `DeliveryCommandProcess`. Reads stay
enabled during asynchronous verification, but every later frame is released and
dropped until verification completes; there is no pre-verification message
buffer. If that Channel disconnects, its exact pending entry is cancelled and a
later connection may start verification again. A late callback cannot activate
the cancelled Channel.

Ordinary disconnect removes only the exact active Channel. Fresh verification
evidence remains cached for observation and Properties continuity; it never
authorizes a new connection without Server verification. WorkerGroup does not participate in route admission, route
state, or availability evidence. The retained `Disconnected` route is not
persistent Endpoint Binding, authentication, authorization, Worker online
truth, or a Property cache. It is bounded by the configured retention and
capacity and is always cleared when the Adapter closes or restarts. There is
currently no unbind operation.

After connection activation:

```text
Adapter -> Worker : direct DeliveryCommand JSON
Worker  -> Adapter: direct DeliveryReport JSON
```

There is no outer frame DTO. Adapter identity comes from its listener and
mailbox configuration, not from a URL path or message field.

After the physical Pipeline normalizes input to `String`, one sharable
`WorkerConnectionInboundHandler` forwards Netty callbacks to the instance's
`WorkerConnectionMechanism`. The Handler stores no connection-local state. The
mechanism validates the first Report and coordinates asynchronous verification.
Later input requires that Channel to have completed verification and its Worker
to retain Registry evidence. A pending replacement's input is dropped while the
old verified Channel remains usable. The callback Handler remains installed for the full
physical connection; there is no phase enum, Session, or Pipeline replacement. The fixed
identity Report is not routed through an
event registry or plugin dispatcher. Adapter-directed Reports never enter the
Server Result queue. Repeated identity and unknown Adapter events on an
established connection are logged and dropped. Before identity, a malformed,
invalid, or non-identity Report closes the physical Channel.

Once bound, malformed JSON, repeated identity, unknown Adapter events,
mismatched `src/sourceId`, unsupported destinations, and invalid result events
are logged and dropped without closing the Channel. TASK/SERVER Worker Reports
must use the bound Worker producer and exactly `platform.worker.command.succeeded`
or `platform.worker.command.failed`. TASK additionally accepts the exact
`platform.worker.task-outcome.observed` event from the current verified Worker
Channel. It uses the same TASK queue, append HTTP, capacity and retry rules;
Adapter adds no lane or destination and does not interpret Item state or leases.
Diagnostic strings never decide admission.
SYSTEM event semantics remain downstream-owned. These destinations enter their
respective Report Queues as decoded `DeliveryReport` objects. A full or closed
TASK Queue closes the exact Channel; best-effort SERVER/SYSTEM backpressure
drops the Report and keeps the Channel usable. Adapter-produced `dst=KERNEL`
evidence uses the fourth Queue.

Each Adapter constructs one `WorkerRouteRegistry`. It owns the process-local
`workerId -> RouteEntry` truth in one Caffeine cache. One immutable entry holds
at most one connected Channel, one pending replacement, and retained verification
time. A disconnected entry contains only observation evidence; these facts are never split into parallel
active/pending/verified maps. A claimed Channel stores its workerId as
thread-safe Channel-local metadata. That attribute answers which Worker a
Channel claimed for callback correlation; it does not say whether verification
succeeded and is not a second route index or wire field. A second Channel-local
boolean records completed verification for inbound eligibility: a pending
replacement cannot submit Results merely because the old route is verified.
The Registry still owns the only current route and pending slot.
Per-Worker `ConcurrentMap.compute` transitions prevent an old Channel's late
callback from changing a replacement route while still allowing its valid
ordinary execution Result before physical close. Later Task outcome observations
require the current verified Channel.
The connection mechanism selects a route and asks its physical Server to write
a normalized command string. The WebSocket Server emits a text frame; the
Socket Server emits one UTF-8 line. Those Servers also map semantic close
reasons to a WebSocket close frame or TCP close. A verified reconnect replaces
the current Channel for that workerId. Deactivation compares exact Channel
identity, so a delayed close from an old Channel cannot remove its replacement
or verified route.
Different Adapter instances never share a Session, cache, or Channel registry.
Ordinary execution Results already sent by an old connection are still eligible
evidence; Kernel Result Routing decides whether their `forward` context remains valid.

The mechanism emits one best-effort
`platform.adapter.worker-connection.changed` Report when an exact Route
transition first becomes connected or loses its current connected Channel.
The payload contains only `workerId`, `CONNECTED|DISCONNECTED`, and the
Adapter-observed wall-clock time; the Report is `ADAPTER -> KERNEL` with fixed
`worker-serviceability-evidence:v1` forward. First verification success and a
remotely verified disconnected reconnect produce `CONNECTED`. Exact inactive, write
failure, management close, and Adapter shutdown produce `DISCONNECTED`.
Connected-Channel replacement, pending verification, verification failure,
duplicate removal, and stale old-Channel callbacks produce no evidence. A full
or closed Result queue drops this evidence without closing the Worker Channel.
WorkerGroup remains outside Route state and payload.

Route observation evidence has a ten-minute retention horizon by default,
measured from successful verification, not from disconnect. A disconnected route
retains the remainder of that window. Every reconnect verifies remotely and a
successful verification renews that time. A current connected route remains
trusted for its physical lifetime unless explicitly revoked; a replacement
must pass verification before taking its place. Expired disconnected evidence
is discarded. Only
disconnected evidence participates in the configured capacity (`100000` by
default). Connected and pending entries have zero cache weight and no time
expiry; physical Channel resources, not the disconnected-cache budget, bound
them. Disconnected evidence is removed by TTL or capacity pressure and then
projects as `UNKNOWN`. Cache eviction never emits availability evidence.

The independent [Properties projection](#worker-properties-projection) is
visible through its own snapshot event and has no atomic join with Route state.

### Connection cooldown enforcement

Server owns persistent cooldown policy. After a confirmed policy write it invokes
the Manager's narrow `revokeWorkerConnection` operation; the Server accepts this
management path only for a locally managed WebSocket Endpoint. The Registry
atomically removes the current Channel, pending replacement and cached evidence,
and revokes their inbound verification marks. Exact pending-Channel comparison
prevents an earlier verification callback from installing a revoked route.
Terminal cooldown commands and physical close requests run outside route mutation.
An old close callback cannot remove a newly verified route.

Successful revocation confirms local route removal and close initiation, not
remote receipt of the terminal message. A synchronous close failure is surfaced;
the Server retains its saved cooldown and reports an unconfirmed operation.
Prepare and every new identity still consult Server policy, so delivery of the
terminal message is not a prerequisite for blocking reconnect. No per-frame
Redis read, maintenance thread, new retry queue or scheduling-state write is
introduced. A Handler admitted before closure may finish; cooldown neither
cancels its external side effects nor transfers its Reporter to another run.

## Worker Properties Projection

The optional verified route extension sees the provider account used during
successful verification, the exact route generation and whether the observation
replaced the full snapshot. It may strip a reserved field and supply a qualified
value in the report to Server. The raw properties cache remains observational.
A patch cannot carry authorization forward from that cache across reconnects.
The extension drops route evidence on disconnect. No route decision authorizes
another connection or exposes the provider account as a Worker property.

Each Adapter owns one `WorkerPropertiesCache` beside the Registry. It is
not route truth: `platform.worker.properties.updated` and
`platform.worker.properties.replaced` from the exact current verified Channel
are its only write paths. Replacement installs a complete immutable Map;
update merges supplied keys into an already-retained baseline. Neither exposes
an intermediate cleared or partially modified Map to readers.
A replaced old Channel may still submit valid ordinary execution Results,
but it cannot refresh this projection. Properties survive ordinary
disconnect and reconnect while route verification evidence is retained. Each
entry contains a flat immutable complete string Properties Map, metadata
(`propertiesFingerprint`, Adapter-written `updatedAtMillis`), and an internal
encoded weight. The time is strictly increasing for successive writes to a
retained entry, including same-millisecond updates or a short wall-clock
rollback. It is observation metadata, not a cross-restart version or CAS fence.

The fingerprint uses JDK CRC32C over UTF-8 JSON with lexically sorted property
keys. The same encoding supplies the capacity weight;
no second encoded snapshot is retained and reads do not parse JSON. Collisions
are acceptable: fingerprint equality never suppresses a valid cache write.
Full replacement and patch commit content, metadata and weight together through
the same per-worker cache compute. Conditional rollback cannot remove a newer
observation. The weight is a logical encoded-data budget, not measured heap size.

Properties have no independent time expiry. The connection mechanism gates
every read with current route verification evidence: losing that evidence by
TTL, route-cache capacity, or explicit clear makes the properties projection
`UNKNOWN`. A new first-verification claim also clears any previous route
lifetime's properties. No Caffeine removal callback joins the two owners;
inaccessible residue is removed lazily and remains bounded by the independent
64 MiB encoded-data budget. That budget is weighted by UTF-8 workerId plus
encoded properties bytes and may evict a connected Worker's properties without
changing its route. Management reads are quiet; only a valid current-Channel
full snapshot or incremental report refreshes an entry.

Worker connection state and cached properties are deliberately separate query
surfaces. A properties entry is known only when both `updatedAtMillis` and
`properties` are non-null. Route identity loss, properties capacity eviction,
or Adapter restart produces null fields. Adapter configuration supplies the
independent retention and capacity limits:

```yaml
reconnect-verification-retention: 10m
maximum-disconnected-workers: 100000
maximum-encoded-properties-bytes: 67108864
```

The two snapshot events do not call each other and have no atomic join or
shared version. `CONNECTED`, cached properties, current Binding and scheduling
eligibility remain independent facts. A caller needing a combined view invokes
both events and joins by workerId. `updatedAtMillis` is comparable only within
one retained entry lifetime; after UNKNOWN or Adapter restart, the next value is
a new baseline.

After committing each verified activation, including reconnect, Adapter requests
one `platform.worker.properties.snapshot`
directly on that exact Channel. The Command is ADAPTER -> WORKER, payload `null`,
empty forward, with the configured `sendTimeLimit` deadline. It runs outside
Route mutation, never enters a retry Queue and failure never closes a healthy
connection. There is no request registry or compensation. Entries are keyed by
workerId and do not repeat the caller-owned WorkerGroup. Both caches use
caller-thread maintenance only: no loader, refresh, listener, scheduler or
cleanup thread is installed.

The [Worker observation events](../EVENTS.md#worker-produced-property-observation)
select full replacement or merge. Their payload validation completes before
mutation. Update copies the existing full baseline and applies `putAll`;
replacement installs the supplied Map, removing omitted keys. Both retain the
per-Worker atomic installation and conditional rollback if the Channel ceases
to be current.

Before identity, during verification, from a replaced Channel, or for an invalid
payload, the report is dropped locally. An update after capacity eviction is also
dropped without a compensating snapshot request. Host explicit full reporting
or the next successful connection baseline can restore it. Report encoding is
bounded to the existing 1,000,000-byte frame limit.

The Worker observation events are consumed locally without acknowledgement or
verbatim forwarding. Ordinary TASK/SERVER snapshot Results still forward but
never refresh the cache. The [Core Properties contract](../worker-core/README.md#properties-reporting)
owns automatic baseline conversion and explicit Host reporting.

After a valid cache installation and current-Channel recheck, the connection
mechanism uses that exact immutable `ObservationWrite.written` value to offer
one [complete Adapter observation](../EVENTS.md#adapter-produced-complete-properties-observation).
Full, incremental, initial and reconnect baselines all use this one path.
Rollback, missing baseline and invalid input produce no publication.
Fingerprint equality does not suppress a valid write
or explicit full resubmission; no throttle or publication timestamp is stored.

The complete encoded upstream Report must fit 1,000,000 UTF-8 bytes. A merged
Map may exceed that even though each Worker update fit its own frame; encoding
failure or oversize drops only this publication. SYSTEM admission FULL/CLOSED
or HTTP failure likewise preserves the local cache and connection. HTTP stays
on the existing Report thread, outside Route/cache mutations. There is no
pending/latest snapshot, retry, ACK or quiet-period repair. A new explicit full
or later connection baseline can recover a lost publication.

A later valid Worker update also publishes the complete retained cache, not
just its changed keys. Thus a prior full observation lost only on the upstream
hop does not make Server combine the next update with its older Properties;
changes and omitted-key deletions already installed in Adapter travel together.
Worker-to-Adapter loss remains a separate best-effort boundary: retaining a
complete cache is not proof that it equals the Host's latest complete data.

[Server Properties admission](../../server_jvm/README.md#runtime-worker-properties-admission)
checks the Adapter producer, Binding and Group before writing through Matching's
`WorkerProperties` contract and independently requesting best-effort candidate
invalidation. Those effects remain downstream: Adapter has no Matching, Redis
or Score access and emits no connection evidence from a Properties write.
Prepare creates no Matching facts; a lost first observation can leave a
prepared Worker without them. Publication carries no ordering version or
reliable-convergence guarantee.

## Delivery Processes

### Command consumption loop

The Command `BatchDispatcher` owns one private retry Queue, one fixed fresh
supplier, and its permanent consumption thread. `DeliveryCommandProcess`
receives only `DeliveryCommandItem` batches and owns delivery, expiry, Adapter
event dispatch, and Report production for that batch. It returns only the
original batch indexes whose current Route asked for `RETRY_LATER`; the
Dispatcher reconstructs those items and appends them to its Queue tail.
Server may place a bounded prefix from its Adapter Direct FIFO in a
`commands:consume` response. Remaining capacity first comes from one consume of
the shared Worker Command Hash, whose fields may contain TASK or SERVER
Commands. If capacity still remains, Server may add one bounded Kernel
Serviceability Adapter snapshot Command. This is remote acquisition priority,
not local preemption: a full local retry queue never postpones the next Server
consume, and an already running Worker Handler is unaffected. Sustained
higher-priority Commands may starve Serviceability acquisition by design.

The Command Dispatcher first drains at most one configured-limit retry slice;
the pure Processor applies these rules once to that batch:

```text
expired TASK
  -> independently offer command.delivery-failed to TASK and one KERNEL
     worker-delivery.expired Report, then remove
any other expired Command
  -> remove without synthetic evidence
no active writable Worker Channel
  -> return to the retry queue
physical Server write started
  -> remove
dst=ADAPTER
  -> ignore the entry key and dispatch through the immutable map
```

Expired TASK delivery uses `platform.adapter.command.delivery-failed`,
diagnostic `23002`, original forward and JSON payload
`{"workerId":"...","reason":"DEADLINE_EXCEEDED"}`. It leaves retry before
reporting. `RETRY_LATER` and `UNKNOWN` never synthesize this event. The
independent KERNEL expiry observation has no execution-result correlation or
diagnostic gate. Direct Call expiry and shutdown remain best-effort drops.

Adapter Handler results are `platform.adapter.command.succeeded / failed`,
not echoes of Handler names. They retain the opaque Handler output, reply
destination and forward. Report event names do not enter the Handler map.

After a retry slice, the Dispatcher makes one `commands:consume` acquisition
before serving another retained slice. A non-empty fresh batch is processed
directly and does not enter or depend on retry Queue capacity. It continues
immediately,
without a fixed delay or batch-count ceiling, so sustained fresh traffic cannot
starve retained Commands. An empty response waits the current idle backoff as an
interruptible local sleep, then lengthens it linearly:

```text
non-empty fresh batch -> idle backoff = commandBackoffMin, no wait
empty fresh batch     -> wait idle backoff, then
                         idle backoff = min(idle backoff + commandBackoffStep, commandBackoffMax)
supplier/Processor RuntimeException
                      -> idle backoff = commandBackoffMax, wait it
```

A retained retry slice does not count as fresh work, so retries of undeliverable
Commands follow the same ramp. `commandBackoffStep = 0` with equal minimum and
maximum is a fixed backoff. Bursty Commands therefore wait tens of milliseconds
instead of the full maximum, while an idle Adapter still polls at most once per
maximum. The idle interval lives on the consumer thread only; there is no
scheduler, timer or shared backoff object. An unexpected Processor exception drops that current batch
rather than replaying Commands after a possible partial physical delivery;
normal `RETRY_LATER` still appends only the selected items to the Queue tail.
There is no inner retry loop, attempt counter, or second call to `process` for
one acquisition. The remote
endpoint remains immediate; this is not Server long polling. Adapter close
submits the Dispatcher stop intent and interrupts its thread, cancelling either the
backoff or a synchronous HTTP call. A Processor already entered may finish its
current batch, but the Dispatcher neither admits its retries nor acquires another
batch after stop.

A remote response containing more Commands than the requested limit is a
protocol failure and none of that response is dispatched.

TASK accepts `TASK -> WORKER`. DIRECT_CALL uses `SERVER -> WORKER` or
`SERVER -> ADAPTER`. Worker Serviceability uses only `KERNEL -> ADAPTER` with
`platform.adapter.worker-connections.snapshot`; every other KERNEL Adapter
event is rejected. A Worker Command entry key is its workerId; an Adapter
Command entry key is opaque and ignored. No active Channel is temporary while
the deadline remains live. DIRECT_CALL expiry creates no synthetic result;
the Server waiter owns timeout. The retry queue has no workerId index, and its
soft capacity is a backpressure target rather than delivery truth. When full,
a newly retryable batch is dropped best effort; it cannot create cross-Worker
head-of-line blocking for fresh Commands. Adapter does not read Worker score or
interpret Serviceability policy.

The composition root installs a finite immutable Adapter event map. This is an
execution surface, not a public registry or Server whitelist:

| Event | Input | Result payload |
| --- | --- | --- |
| `platform.adapter.probe` | `null` | Adapter identity and reachability |
| `platform.adapter.events.snapshot` | `null` | sorted full `eventNames` |
| `platform.adapter.worker-connections.snapshot` | `{"workerIds":[...]}` | `stateByWorkerId` |
| `platform.adapter.worker-connections.close-current` | `{"workerIds":[...]}` | `outcomeByWorkerId` |
| `platform.adapter.worker-properties.snapshot` | `{"workerIds":[...]}` | ordered `propertiesByWorkerId` containing `updatedAtMillis` and cached properties |
| `platform.adapter.worker-properties.query` | `workerGroupId` and 1–4 exact `properties` | matching `workerIds` and `unknown` count |

Reverse lookup is a Server-internal Direct Call. It walks at most 150,000
local route entries and rejects results over 15,000 IDs. It neither scans
Redis nor calls Workers. Only a complete baseline from this physical
connection, still in the bounded cache, is eligible. A concurrent change can
invalidate the view. Unknown baselines are counted, never treated as matches.
The response contains no properties, credentials or connection details.

The Event snapshot is precomputed when the immutable map is assembled, includes
itself, and is process-local execution evidence rather than Server
configuration or routing truth. Its reserved name cannot be replaced by another
static Handler.

Input Worker ID lists are unique, ordered and bounded to `1..100`. Snapshot values
are `UNKNOWN`, `CONNECTED`, or `DISCONNECTED`. A pending first
verification deliberately projects as `UNKNOWN`; it is not a separately
published lifecycle state. These values are
point-in-time Adapter route observations, not Binding validity, schedulability,
writability, Worker idleness, or proof that the Worker process is alive.
Anonymous physical Channels are not Worker routes. An Adapter restart clears
the process-local verification cache, so the next identity starts from
`UNKNOWN`. There is no application heartbeat; a silent half-open connection is
reported disconnected only after the network stack, close, failure, or a write
detects it. Close-current atomically moves the observed route to disconnected
and asks the physical Server to close that Channel (`1000` for WebSocket, TCP
close for Socket). This ordinary close does not set persistent cooldown. The
existing Client reconnect path may try again, but must pass fresh Server route
verification before installing a new active Channel.

### Result ingress loop

Explicit JFR recording may enable the fixed `xa.mass.AdapterRemote` and
`xa.mass.ReportQueue` observations. They are disabled by default and contain
only operation/destination classes, HTTP status, durations, batch/depth and
admission/drain/requeue/drop counts. They expose no Adapter/Worker identity,
payload, result or URL, add no Queue or sampling thread, and preserve the
existing retry, drop and shutdown sequence. Remote duration covers its existing
HTTP facade call; Queue depth is a non-atomic diagnostic snapshot. The
[Call Performance reader](../../integrations/worker-call-performance/README.md#jfr-diagnostics)
exports a bounded whitelist separately from formal throughput measurements.
TASK and SERVER lane counters support the aligned Task/Direct experiment without
changing either lane's admission, consumption concurrency or retry policy. They
are aggregate delivery evidence, not a count of unique completed TaskItems.

`DeliveryReportDispatcher` owns four finite
`LinkedBlockingQueue<DeliveryReport>` lanes: TASK, SERVER, SYSTEM, and KERNEL. It is
both their non-blocking multi-producer admission boundary and their one shared
consumer. Each accepted Report is decoded once before admission. The configured
`reportQueueCapacity` is the external soft limit of each lane, so the aggregate
external capacity is four times that value. The TASK Queue alone reserves 100
additional physical positions for the single in-flight batch to return.
SERVER, SYSTEM and KERNEL admission drops use owner-local cumulative sampling rather
than one warning per Report, so a 10k disconnect wave cannot create a matching
warning storm.

Size this per-lane budget for the expected simultaneous evidence burst, not
only steady Task throughput. The `consumer` profile's default 1,000 queued
Reports does not absorb 10,000 independent disconnect observations. The focused
Dispatcher witness blocks the first 100-Report append and then offers a total
of 10,020 observations: a 20,000 budget admits and drains every original Report,
while a 1,000 budget rejects the excess. It also preserves FIFO, original
timestamps, the fixed append limit, other-lane service and bounded shutdown.
This is a finite admission budget, not an automatic scale adjustment or a
durable evidence guarantee. The downstream Kernel handoff and evidence-age
limits remain independent; the Runtime Boundary separately checks 10,000
observations through actual HTTP, Redis and Score convergence.

One aggregate availability signal blocks the Report thread while all lanes are
empty. Ingress to any lane wakes it. A rotating cursor selects one non-empty
lane, `poll()` obtains its first item, and `drainTo(...)` takes at most 99 more
from that same lane. Every remote batch is therefore non-empty, FIFO within its
lane, at most 100 items, and homogeneous by `dst`; continuously busy TASK cannot
permanently starve SERVER, SYSTEM or KERNEL.

```text
select one non-empty lane, then drain up to the 100-Report batch limit
  -> call WorkerDeliveryRemoteApi.results:append once with Report objects
success or semantic rejection -> complete the batch
TASK remote unavailable        -> append exact batch to TASK tail, then backoff
TASK protocol/unclassified     -> drop batch, then backoff
SERVER/SYSTEM/KERNEL failure   -> drop batch, then backoff
```

All lanes use the one `POST /{adapterId}/results:append` endpoint. The request is
an array of `DeliveryReport` objects, not encoded strings. Server validates the
whole batch before an Owner side effect, rejects mixed or unsupported
destinations, and selects one destination branch from the first `dst`: TASK
enters Kernel Task Result truth, SERVER enters the Server-local Direct Call
owner, and KERNEL enters the Kernel Worker Serviceability handoff. SYSTEM is a
platform-event destination: the fixed complete Properties observation passes
Server admission into Matching, while unknown events are per-item rejected.
SYSTEM never completes a Direct Call waiter, even with matching `forward`.
Owner-local
correlation then interprets opaque `forward` and contributes per-item accepted
or rejected counts.

TASK remote unavailability appends the exact batch to its Queue tail, so Reports
already queued may pass it. TASK has no retry counter or deadline: it is
important, non-superseding completion evidence, while loss of the same Server
normally also stops fresh Command acquisition. Memory and work remain bounded
by the finite external Queue, one in-flight batch, the 100-item retry reserve,
one HTTP call, fixed backoff, and Adapter lifetime. This is continuous
best-effort retransmission, not durable delivery; a lost response or partial
Server application can still produce duplicates. SERVER replies and SYSTEM/KERNEL
evidence are best-effort and are dropped after any failed submission.

The fixed remote batch limit remains 100 for every lane and is independent of
queue capacity. TASK does not use larger appends: 500-Report bodies on the lane's
loopback Server connection caused kernel receive-queue drops (`TCPRcvQDrop`)
and 0.2-1s retransmission stalls of single appends. Because one Report thread
sends every lane, such a stall stopped all Worker lease releases while Dispatch
kept claiming, exhausting a Group. With 100-Report appends the same saturation
workload showed no append above about 100ms (Worker Call Performance runs
37206619356 and 37206641995).
While the remote owner accepts batches, the resident Dispatcher continuously
drains without a configured per-cycle limit. HTTP, logging, and backoff stay
outside the short per-lane admission gates. `reportBackoff` is used only after a
failed submission; normal idle waits indefinitely for ingress. After stop, the
Dispatcher clears current and queued data without another HTTP call.

The Command Queue and four Report Queues remain private to their respective
Dispatchers. Thread interrupt owns shutdown wakeup. Future Report concurrency,
if justified by measurements, must be one bounded executor inside the Report
owner with explicit in-flight, retry-reserve, and shutdown bounds; a Queue must
never imply a dedicated thread. Adapter failure can lose queued Commands or
Reports; there is no ACK, persistent Queue, or exactly-once claim.

A physical Channel close is a reconnectable network fact. It does not tell the
Worker to end its current run. Only a delivered
`ADAPTER/worker.connection.close` Command carries that control meaning.

## Lifecycle

Start:

```text
bind listener
-> Process Manager starts the fixed Report then Command Dispatchers
-> state RUNNING
```

Close:

```text
state STOPPING
-> stop and interrupt the Command loop
-> close listener and every pre-identity, pending-verification, or bound Channel
-> clear the remaining per-Worker route state; closed Channels release their metadata
-> stop Report ingress and interrupt the Report loop
-> join both consumer threads against one shared deadline
-> drop any remaining Command retry and Report current/queued data
-> state CLOSED
```

The aggregate serializes the complete public `start()` and `close()` lifecycle;
a concurrent close caller cannot observe `CLOSED` before the owner that began
    network and Dispatcher shutdown has finished.

`shutdownTimeout` is an owner-local budget, not one Adapter-wide deadline.
Each physical Server computes one deadline for its listener, all child
Channels, child EventLoop group, and acceptor EventLoop; timeout initiates
remaining closes without waiting again and reports `SHUTDOWN_TIMEOUT (21004)`.
The `AdapterProcessManager` then applies one separate shared deadline to its
two Dispatcher threads: every thread is interrupted first, and sequential
joins consume only the same deadline's remainder. A Dispatcher thread that misses
that budget returns `SHUTDOWN_TIMEOUT (21004)`. There is no close-thread Result
flush, so Adapter close is bounded by the physical Server budget and the one
shared Dispatcher join budget rather than a queue drain or additional HTTP request.

The WebSocket protocol accepts text only and normalizes
`TextWebSocketFrame <-> String`. Socket uses
`LineBasedFrameDecoder(1 MiB)`, UTF-8 decoding, and a UNIX `LineEncoder`; it
accepts LF or CRLF and emits one LF-delimited line. Netty owns TCP
fragmentation and coalescing. Both use `WriteTimeoutHandler`; neither resident
Process blocks on a `ChannelFuture`.

Runtime failures use one `WorkerDeliveryAdapterException` with numeric
module-local error codes. Logs use `System.Logger` and must not include command
payload, forward context, secrets, or full Worker result JSON.

## Verification

```text
./gradlew :transport:netty-adapter:test
```
