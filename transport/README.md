# XA Mass Worker Delivery Transport Implementations

Status: repository-local transport contracts and implementations.

Cross-module scheduling and delivery authority is fixed by the root
[architecture entrypoint](../README.md). This document owns only the Transport
module map and common implementation boundaries.

In the [global behavior loop](../doc/kernel/scheduling-overview.md#system-behavior-model),
Transport delivers and locally executes work, and produces Result, connection
and Properties evidence for Convergence. Execution admission and resulting
platform-state changes remain with their respective platform owners.

```text
:transport:worker-delivery-contract
  -> Worker Delivery DTOs, Jsons, strict codecs

:transport:netty-adapter
  -> adapter.application shared route evidence, Probe checks and verified streaming routes
  -> stable WebSocket and Socket Adapter facades
  -> aggregate lifecycle over fixed Command and Report Dispatchers
  -> Command retry queue; four Report destination queues under one Report owner
  -> stateless one-batch Command Process
  -> one shared Netty connection mechanism and route registry per instance
  -> one complete protocol-specific physical Server per instance

:server_jvm (built-in delivery)
  -> process-local Adapter for trusted, statically declared Worker Handlers
  -> ordinary Task and streaming execution with the same Worker Core

:transport:worker-core
  -> Java 11 Worker execution mechanism and common execution/observation reports
  -> WorkerPreparation + owner-local two-state WorkerRunController
  -> one Preparation per accepted start on an injected Control Executor
  -> synchronous WorkerCommandExecutor and TextMessageClient ports
  -> Polling remains a separate request-response mechanism
  -> network Client, Properties, and one-shot Prepare contracts
  -> no concrete network or platform implementation

:transport:java-worker
  -> Java 21 Worker WebSocket/line-Socket assembly
  -> virtual-thread OkHttp WebSocket readers and internal tasks
  -> shared Java network, Control, and Socket resources

:transport:android-worker
  -> shared Android OkHttp, HandlerThread, and Control resources
  -> persistent Android client key and complete Worker assembly
```

`transport/` groups local transport mechanisms and implementations. It does
not change Kernel ownership. The Adapter delivers already-assigned commands;
the Worker executes statically supplied business handlers. See [Built-in Adapter](../server_jvm/README.md#built-in-adapter) for local TASK delivery. On Netty, TASK execution and
caller-targeted DIRECT_CALL reuse the same Delivery DTOs, Adapter Processes,
physical connection, and Worker Dispatcher. Server owns Direct Call admission
and correlation; the delivery owner supplies the shared Worker mailbox.
Transport does not introduce a Direct mode field, score check, or second queue
owner.
Keep evidence for the same fact in one place. Adapter Application owns route
and delivery evidence. Worker Core owns ordinary Handler replies and later
Item observations. Each implementation controls its physical delivery,
backpressure, lifetime and the point at which it can confirm an observation.
Use actual reuse, dependency boundaries, runtime cost and maintenance cost
when deciding whether shared code warrants a separate module.

Netty Adapter management events come from one immutable `platform.adapter.*`
Handler map. Java and Android Workers prepend finite `platform.worker.*`
Definitions before Host `extension.worker.*` Definitions. Event Names describe
capability ownership, while Command `src` remains invocation evidence. Neither
surface supports runtime registration. Their fixed `events.snapshot` handlers
report only the immutable names loaded by that process, not WorkerGroup or
scheduling truth.

The
[Worker Delivery Contract](worker-delivery-contract/README.md) remains
the protocol source shared by Kernel, Server, Adapter, and Worker. Do not move
connection management, handler execution, lifecycle, or network-library code
into that wire contract.

`transport:worker-core` is not a generic transport framework. Its long-lived
path has three owners: a concrete Client owns networking and transparent
reconnect, the package-private Transport owns identity/Command/Result protocol, and
`WorkerRunController` owns only the two-state Worker run. Java and Android
hosts compose `WorkerControlPreparation` with one Controller and expose the
same `WorkerLifecycle` contract. One accepted `start()` performs exactly one
Preparation on the injected Control Executor and, if successful, starts one
reconnecting endpoint Client. Platform modules provide the one-shot control
Client, concrete network Clients, shared network resources, and asynchronous
execution. A physical connection's protocol callback synchronously enters the
Transport, Dispatcher, and Handler; there is no long-connection Command
executor or queue. The Java WebSocket Client closes without waiting for an
admitted callback, and Core adds no cross-Attempt or cross-run Handler fence.
Worker Core creates and closes no thread, executor, or scheduler.
Preparation failure or Client reconnect exhaustion ends that run; only another
explicit Host `start()` prepares again. Active stop revokes the run before
closing its Client outside the run-state gate. Active stop does not wait for an
admitted Handler; Android [callback admission and close](android-worker/README.md#callback-admission-and-close)
revokes Listener under the state gate before socket teardown. Reconnect and physical connection state are
not Worker lifecycle events or queries. Worker
owns no pause or delivery-admission state; those remain Kernel and Adapter
concerns. No Endpoint URI or Worker business message is persisted.
The Netty Adapter is Netty-specific rather than a generic transport framework.
Its shared connection mechanism owns identity, route verification, Command
routing, and Result ingress; its WebSocket and Socket Servers independently
own their complete physical network resources and protocols. This three-owner
production cut is frozen. The two physical Servers share a behavior contract
in tests rather than a lifecycle implementation, and each Server plus the
Adapter Process Manager enforces its own bounded shutdown budget. Source priority
applies when Server answers a remote Command consume request; it does not
reorder commands already in the Adapter queue or preempt a Worker Handler
already running on the connection callback lane.

The connection owner retains one per-Worker Route entry; only disconnected
verification evidence is TTL/capacity cached. The independent
[Adapter Properties projection](netty-adapter/README.md#worker-properties-projection)
has its own bounded cache and no atomic join with Route state. Neither
projection establishes Binding, Worker lifecycle or scheduling truth.

Properties follow one path: the Host's
[Core reporting API](worker-core/README.md#properties-reporting) sends the
[fixed observation events](EVENTS.md#worker-produced-property-observation),
Adapter installs a complete local projection and offers one SYSTEM observation,
then [Server admission](../server_jvm/README.md#runtime-worker-properties-admission)
uses Matching's `WorkerProperties` contract and independently requests
best-effort candidate invalidation after changed facts. Transport owns the
local cache and delivery loss boundaries; Matching and Kernel retain their
respective Properties and Score authority. Prepare creates no Matching facts,
and publication adds no ACK, replay or unconditional repair guarantee.

See:

- [Transport Platform Event Catalog](EVENTS.md)
- [Netty Adapter](netty-adapter/README.md)
- [Worker Core](worker-core/README.md)
- [Java Worker](java-worker/README.md)
- [Android Worker](android-worker/README.md)

## Verification

```text
./gradlew :transport:worker-delivery-contract:test
./gradlew :transport:worker-core:test
./gradlew :transport:netty-adapter:test
./gradlew :transport:java-worker:test
./gradlew :transport:android-worker:testDebugUnitTest
./gradlew :transport:android-worker:assembleDebug
```
