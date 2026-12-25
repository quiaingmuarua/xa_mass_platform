# XA Mass Java Worker

`transport:java-worker` is the Java 21 Worker assembly and Java networking
implementation for [`transport:worker-core`](../worker-core/README.md).

Host extensions can use the shared Core
[retained outcome Reporter](../worker-core/README.md#later-task-outcome-observations)
for later Task observations. It reuses this assembly's existing connection and
run lifetime; no additional Java Worker runtime or executor is installed.

```text
JavaWorker
  -> owns one package-private JavaWorkerPlatform
  -> WorkerControlPreparation
  -> WorkerCommandDispatcher
  -> TextMessageWorkerTransportFactory
  -> WorkerRunController

JavaWorkerManager
  -> one fixed WorkerGroup replica set
  -> owns one package-private JavaWorkerPlatform shared by its replicas
  -> explicit desired-state reconciliation

JavaWorkerPlatform (package-private)
  -> shared OkHttp infrastructure
  -> virtual-thread OkHttp WebSocket Dispatcher
  -> virtual-thread OkHttp TaskRunner backend
  -> shared WebSocket reconnect scheduler
  -> bounded line-Socket execution pool
  -> bounded Control pool
```

The concrete Platform, WebSocket, Control, and line-Socket Clients are
internal. Cross-module callers use `JavaWorker` or `JavaWorkerManager`.
`OkHttpWorkerPointClient` remains the public Polling client.

## Streaming Worker

The [4.21 release](../../distribution/server/RELEASE-4.21.md) includes the streaming
entry point, execution trace and connection observation used by the independent LLM Host.

Use the candidate Java 21 SDK for a WebSocket Worker with one streaming TASK
capability. Its event name follows the same extension naming rules as unary
Workers. The following Handler emits the request text in two pieces.

```java
var definition = WorkerStreamDefinition.extension(
        "example.text", WorkerEventParameterResolvers.jsonMap(),
        (input, execution) -> {
            execution.emit("received ");
            execution.emit((String) input.get("text"));
        });
try (var worker = JavaWorker.createStreaming(runtime, group, clientKey,
        properties, definition, options)) {
    worker.start();
    awaitShutdown();
}
```

The Handler runs on a virtual thread. For a blocking call, register
`execution.onCancel(call::cancel)` before starting I/O and honor
`execution.isCancelled()`. The SDK supplies `streamId()` and the original
`deadlineMillis()`. Returning normally while live seals the UTF-8 receipt.
Throw on upstream failure. Cancellation immediately withdraws output and asks
the Handler to stop. Return only after relinquishing the work owned by that
invocation. The SDK attempts one terminal outcome at exit on the original route.
A disconnect withdraws send access and requests local cancellation. Reconnect admits
fresh work once the prior Handler exits. The Host keeps its ordinary Prepare,
gateway credentials, Properties, cooldown and close APIs.

See [Worker Core](../worker-core/README.md#streaming-execution) for bounds and
[Short SSE](../../scenarios/short-sse-jvm/README.md) for a working consumer.
The Runtime must install a matching verified receiver for this event.
Applications own their upstream protocols and the caller-facing response.
The [XA LLM Host](../../xa-llm/README.md#standalone-worker-host) uses managed
streaming replicas. Unary Workers, Android, Polling and line Socket retain
their existing execution paths. Applications may publish bounded diagnostics
with `execution.tryTrace(fields)`. Inspect `worker.snapshot().connectionState()`
for [local connection observations](../worker-core/README.md#lifecycle).

## Replica Definitions

Use `JavaWorkerManager.Builder.streamingReplica(key, properties, definition)`
for one streaming TASK per WebSocket replica. Each replica keeps its own
Controller, connection, execution slot, cancellation, deadline and terminal
receipt. All share the [Manager platform](#platform-resources). Stopping one
leaves its peers running. The streaming assembly keeps the standard management
events. Put additional unary TASK definitions on separate `replica` entries.
A Manager with streaming replicas rejects common unary extensions at build time.

`JavaWorkerManager.Builder.replica(key, properties, extensions)` adds an
immutable construction-time extension set for that replica. The existing
two-argument overload supplies no replica extensions. Assembly combines the
fixed default management Definitions, Manager-common extensions and replica
extensions in that order and rejects duplicate full Event Names. A per-replica
Handler may capture its Host-local coordinate; shared platform resources,
Prepare, reconnect, Properties reporting and lifecycle remain unchanged. This
is not runtime Handler registration and cannot override management events.

## Worker Assembly

A Java 21 consumer that owns its delivery connection can use
`JavaWorker.openPreparation(runtime, group, clientKey, declaredProperties, transport, timeout, credential)`.
Use the returned object in try-with-resources. Its `properties()` contains an immutable complete
snapshot including the reserved registration key, suitable for reporting on the verified connection.
`prepare()` returns the existing prepared endpoint or cooldown result. Closing cancels outstanding
Prepare calls and releases their HTTP resources. The caller owns any subsequent endpoint connection.
Optional gateway credentials require HTTPS and a same-origin WSS endpoint. This entry is available
in candidate SDKs built from this change. The published v4.19.0 SDK retains its original API.

```java
JavaWorker worker = JavaWorker.create(
        URI.create("http://127.0.0.1:18082"),
        "phone-workers",
        "stable-installation-key",
        WorkerTransportType.WEBSOCKET,
        () -> Map.of(
                "runtime", "java",
                "region", "local"
        ),
        definitionExtensions,
        WorkerConnectionOptions.defaults()
);

worker.start();
worker.close();
```

The fixed client key is injected as the reserved
`workerProperties.clientWorkerKey`; caller Properties may not override it.
Java Worker does not store Worker ID. Each explicit start sends the Group,
fixed client key and complete Properties to Server Prepare; the Server-owned
identity registry returns the same Worker ID while its Redis state remains.
The request shape is unchanged, but Server consumes only identity coordinates
and never stores that Prepare Map as Matching facts.

`WEBSOCKET` selects the internal OkHttp text Client and `SOCKET` selects the
internal UTF-8 line Client. `POLLING` remains a separate request-response
assembly.

The Definition collection is an extension set, not the Worker's complete
Handler map. Assembly delegates to Core's static Definition assembly, which adds
`platform.worker.probe`, `platform.worker.properties.snapshot` and
`platform.worker.events.snapshot` before the defensive copy of business
extensions and rejects duplicate full Event Names. Host code registers only
short capability names through `WorkerEventDefinition.extension(...)`; the
internal map uses their `extension.worker.*` Event Names. Properties remain
live, while the sorted Event snapshot is fixed for the Worker process lifetime.
Neither exposes the assembly-owned `clientWorkerKey`. Connection close is
handled by Transport rather than registered as a Definition. The common
overload omits both extensions and options; another overload accepts extensions
with default connection options.
`create()` assembles local resources but performs no Prepare or
connection I/O until `start()`.

The optional [gateway credential](../worker-core/README.md#client-boundary)
is supplied through `WorkerConnectionOptions.withGatewayCredential(...)` to the
direct factory or Manager Builder. Java validates HTTPS and WEBSOCKET before
creating its platform resources. Both individual Prepare and Manager batch
Prepare attach the credential per request; every physical WSS connection and
reconnect does the same. The returned Endpoint must match the Runtime's HTTPS
host/effective port, using WSS. Authenticated clients disable HTTP and scheme
redirects without adding a shared interceptor or changing thread ownership.
No credential enters replica Properties, identity Reports or business content.
Trusted Hosts use the Basic gateway credential. An external Provider supplies
`WorkerConnectionOptions.defaults().withProviderAccessKey(accessKey)` and the
Worker HTTPS origin to the same factory. The Server binds its client key to the
authenticated user in the configured supply Group, including on a later run
with a rotated key. Keep keys outside public configuration and evidence.

`start()` submits one Preparation to the Worker's internal Control executor
and returns immediately:

```text
load Properties
-> one Worker Prepare request
-> receive workerId and Endpoint
-> install TextMessageWorkerTransport
-> return while the concrete Client connects asynchronously
```

Temporary disconnects reuse the prepared URI. WebSocket and line-Socket
clients use the [configured interval](../worker-core/README.md#client-boundary)
for the current failure count. Reconnect exhaustion returns
the Worker to `STOPPED`; only an explicit later `start()` performs another
Prepare. The Worker persists no Endpoint URI and caches no Command or Result.
Initial and runtime Properties use the shared reporting path below.

## Proactive Properties

`JavaWorker.reportProperties()` and `reportProperties(updates)` use the Host's
existing Provider and current run's Client through the
[Core Properties reporting contract](../worker-core/README.md#properties-reporting).
That contract owns Provider reads, argument/failure behavior, local acceptance
and run revocation; the [event catalog](../EVENTS.md#worker-produced-property-observation)
owns payload semantics. Reporting borrows this Platform's existing networking
resources and adds no Java Worker executor or publication lifecycle.

JavaWorkerManager exposes these methods with a first `replicaKey` argument,
delegating only to that Worker; there is no group broadcast.

## Platform Resources

A standalone `JavaWorker` owns one package-private Platform containing its
Control executor, OkHttp infrastructure, WebSocket scheduler, and line-Socket
execution capacity. Its threads are non-daemon so a standalone Worker cannot
silently disappear when `main` returns. `close()` closes the Controller first
and then all Platform resources.

There is no Host Command pool. Each active OkHttp WebSocket reader runs on a
virtual thread supplied by the owning Platform Dispatcher; Dispatcher
`maxRequests` equals the fixed Worker capacity rather than OkHttp's default
64. The same Platform supplies a virtual-thread backend for OkHttp's internal
WebSocket TaskRunner. This matters during reconnect bursts, when identify,
writer and close tasks must not expand OkHttp's default unbounded platform
thread pool. Managed streaming sockets also schedule periodic pings. OkHttp 5.3
scans ready queues under the TaskRunner lock. A large Manager spreads streaming
socket creation over one runner per 512 configured streaming replicas, rounded
up. All runners share the same backend, Dispatcher and connection pool. Unary
sockets stay on the original runner. The Manager cancels all runners before
shutting down their shared backend once, with one queue drain deadline.
This is local network work and does not partition execution slots or routing.

OkHttp WebSocket callbacks pass through a physical connection
directly into the Core Transport and Handler. A single
atomic current-Attempt state owns the WebSocket connection, reconnect count
and terminal transition; there is no callback gate or separate open/finished
state. The shared scheduler only creates or reconnects Attempts and never runs
business Handlers. The line-Socket implementation continues to invoke the
Transport from its blocking reader thread. One physical connection preserves
protocol order; replaced Attempts and different Workers are not globally
serialized.

OkHttp does not expose TaskRunner backend selection as a public Java API. The
5.3.0 internal call is isolated inside package-private `JavaWorkerPlatform`;
an OkHttp upgrade must re-prove both the 128-connection owner test and the real
10k reconnect lane.

Closing a WebSocket Client atomically makes it terminal, immediately
closes/cancels the current socket, and returns without waiting for an admitted
callback. Callbacks not admitted from stale Attempts are suppressed; admitted
callbacks may finish, and a late Result remains a one-shot best-effort send.
Platform shutdown remains the owning Worker or Manager's responsibility.

Only the WebSocket-derived OkHttp client uses the Platform's shared private
SocketFactory, which delegates to the original raw SocketFactory. Every returned
socket enables `SO_KEEPALIVE`. When that socket supports all three JDK 21
`jdk.net.ExtendedSocketOptions`, it sets `TCP_KEEPIDLE=60` seconds,
`TCP_KEEPINTERVAL=10` seconds and `TCP_KEEPCOUNT=3`. Otherwise the operating
system's keepalive timing remains unchanged. An option-setting failure closes
that socket and follows the existing connection-failure path. This uses the
exported `jdk.net` module in a standard JDK 21 runtime, without reflective JDK access.

TCP probes and their ACKs are handled by the kernel. WebSocket read and call
timeouts remain zero. Ordinary Java Workers and managed replicas leave
WebSocket Ping disabled so a synchronous Handler may occupy the reader.
TCP probes alone do not refresh an HTTP gateway's read-idle timeout.

OkHttp 5.3 uses this raw SocketFactory for direct and HTTP-proxy WS/WSS connections;
WSS retains its original TLS wrapping, trust checks and gateway credential. Its
SOCKS path bypasses this factory. Unsupported fast options and SOCKS routes carry
no equivalent recovery-time promise. A TCP peer that continues to ACK can still
have an unhealthy application or upstream; keepalive is not application health
evidence. Control HTTP, line-Socket, Android and reconnect budgets retain their
existing behavior.

### Streaming connection liveness

Both `JavaWorker.createStreaming()` and `streamingReplica()` enable OkHttp WebSocket Ping every 20 seconds
on its derived WS/WSS client. Streaming Handlers run off the reader, leaving
it available for control frames. The existing TaskRunner schedules the probes.
Prepare and model HTTP clients keep their own settings.

If the previous Ping still lacks a Pong at the next interval, OkHttp reports
a failure. Under normal scheduling this detects silent loss in roughly 20–40
seconds, depending on the fault's timing. It carries no delivery-time guarantee.
The existing physical attempt loses its send capability, cancels bound work
and reconnects to the prepared Endpoint within the same retry budget. No
Worker Delivery message, scheduling operation or Prepare is added. A Pong
only shows that the WebSocket peer responded. Actual execution still requires
verified admission, a suitable Worker and a new command.

## Managed Java Host

`JavaWorkerManager` runs a fixed replica set for exactly one WorkerGroup:

```java
JavaWorkerManager manager = JavaWorkerManager.builder(
                runtimeApiBaseUrl,
                "phone-workers",
                WorkerTransportType.WEBSOCKET
        )
        .extendEventDefinitions(phoneDefinitionExtensions)
        .extendEventDefinitions(commonDefinitionExtensions)
        .options(WorkerConnectionOptions.defaults())
        .replica("installation-1", properties1)
        .replica("installation-2", properties2)
        .build();
```

Without a batch kind, `start`, keyed `start`, and `reconcile` retain the
ordinary client-key Prepare path. A Host with a bounded, kind-specific replica
inventory may opt into batch preparation during assembly:

```java
JavaWorkerManager manager = JavaWorkerManager.builder(...)
        .batchWorkerKind("SCENARIO_LAB")
        .replica("workers-a.jsonl:1", properties1)
        .replica("workers-a.jsonl:2", properties2)
        .build();

manager.prepareAndStart(List.of(
        "workers-a.jsonl:1",
        "workers-a.jsonl:2"
));
```

`prepareAndStart` loads each selected stopped replica's complete Properties
once, sends one batch of at most 100 entries, correlates the ordered response
by request position, validates the entire tagged response, and injects each outcome
into that replica's Controller. A `prepared` item starts normally; a `cooldown`
item ends that replica's run without an Endpoint or immediate reconciliation retry.
Other items are unaffected. A later explicit `start` or `reconcile` performs a new
check; no automatic recovery timer or Host JVM exit is introduced.
For `CLIENT_KEY` batches the Manager supplies `clientWorkerKey` from the
replica key. A matching explicit value is accepted. A conflicting value fails
locally before submission. Other batch kinds use the supplied Properties unchanged.
Server owns identity resolution. For larger inventories the Host selects successive
groups of up to 100 stopped replicas with `prepareAndStart`. The batch creates no Matching facts; those arrive through the
verified connections. Running replicas are untouched. Batch failure does not fall back to
per-replica Prepare, and a concurrent stop prevents the returned coordinate
from starting that replica. On a batch-configured Manager, `start` and
`reconcile` use the same batch path; a keyed start is a one-record batch.
Batch preparation holds no Manager lock or cross-replica gate. Concurrent
requests may repeat the idempotent Prepare call for the same stopped replica;
the replica Controller still installs at most one run. Properties loading and
the batch control HTTP call stay on the caller's path. In a Manager with
only streaming replicas each replica start uses a virtual thread. The
Platform admits at most four starts at once, or the replica count if smaller.
The permit covers the Controller's start operation, not the lifetime of the
connection or stream. Closing the Manager revokes its replicas before
interrupting waiting starts. Standalone, mixed and unary control executors
retain their platform threads. Reconnect timers and line sockets are unchanged.

Topology is immutable after build. Repeated `extendEventDefinitions` calls
append in order, and zero business
extensions are valid. The effective registry is still finalized and checked
by Core when replicas are assembled. A Manager creates one daemon Platform;
replicas in that Manager share its Control pool, OkHttp infrastructure,
WebSocket scheduler, and Socket pool. Different Managers do not share
resources. `start()` and `reconcile()` request one start per stopped replica.
Endpoint termination does not schedule restart; a later explicit
`reconcile()` or `start()` is required. `close()` closes replicas in reverse
order and then closes the Manager Platform.

The Manager has no global execution monitor. Each replica owns one atomic
`desiredRunning` value; reconciliation rechecks that value after each
best-effort Controller operation. Keyed operations on different replicas are
independent. Group operations visit every replica in order without
prevalidation or rollback; the first failure is thrown after the pass and
later failures are suppressed. Close atomically rejects new entry, revokes
every desired state, tears replicas down in reverse order, and closes the
shared Platform exactly once.

Java Worker owns no pause state. A future pause remains Kernel delivery
admission plus Adapter delivery or Route behavior; the Worker either receives
no Command or its current run ends normally.

## Verification

```text
./gradlew :transport:java-worker:test
```

The liveness tests compare TCP-only and Ping-enabled sockets against a stalled
peer, observe a missing-Pong timeout, exercise cancellation and isolate one
silent peer among 128 open sockets. The [installed application](../../xa-llm/acceptance/README.md#connection-liveness)
checks the original routes after an idle interval. The ordinary Worker regression
keeps a synchronous reader occupied for 65 seconds.

The focused test includes 128 simultaneous local WebSockets, verifies that
their listeners and OkHttp TaskRunner execute on virtual threads, proves the
Dispatcher is not limited to 64 calls, and verifies Platform shutdown releases
the shared connections and both virtual-thread Executors. The separate
[Worker Loaded Capacity + Recovery Stability](../../integrations/worker-loaded-recovery/)
proof prepares 15,000 identities, retains 10,000 active connections, closes 40
loaded Tasks across one graceful and two hard Server restarts, and checks
connection, thread and file-descriptor recovery. It is not a throughput or soak
claim.

## Report Event Semantics

Report generation follows the [Core message path](../worker-core/README.md#message-path)
and [Event Catalog](../EVENTS.md#report-event-contracts). Protocol changes require
the [coordinated upgrade](../worker-delivery-contract/README.md#coordinated-upgrade).
