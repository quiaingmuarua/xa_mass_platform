# Transport Platform Event Catalog

Status: current human-readable projection of Transport-owned platform events.

This catalog answers which complete platform Event Names Transport itself
installs or produces. Report event names below are not callable capabilities.
This is not a registry, cross-module capability catalog, discovery
service, Server whitelist, WorkerGroup declaration, or scheduling input. The
immutable Handler map loaded by a running endpoint remains execution truth and
is observable through that endpoint's `events.snapshot` event.

Callable Worker/Adapter Command Event Names have this shape:

```text
(platform|extension).(worker|adapter).<capability>
```

`platform` and `extension` identify the capability provider. They do not
identify the Command caller. `DeliveryCommand.src` remains invocation evidence
and is not part of Worker Handler lookup. Extension Hosts register a short
capability such as `string.md5`; TaskItem `eventCode`, WorkerGroup `eventCodes`,
Direct Call `messageType`, and Delivery Command `messageType` always carry the
full Event Name.

## Report Event Contracts

The three business categories are **command results**, **delivery facts**, and
**observations**. Identity is a connection protocol Report. Categories do not
create a runtime router or new queues. `diagnosticCode` is required string
diagnostics, normally empty; event contracts alone determine semantics.
A reason or state value stays in payload, not a new event name.

| Complete Report name | Producer → receiver | Payload and correlation | Produced when / does not mean |
| --- | --- | --- | --- |
| `platform.worker.command.succeeded` | WORKER → TASK/SERVER | Original opaque output and Command `forward` | Handler completed; not TaskItem finality |
| `platform.worker.command.failed` | WORKER → TASK/SERVER | Original opaque error output and Command `forward` | Input, missing Handler, execution or output failure; not final Task failure |
| `platform.worker.task-outcome.observed` | WORKER → TASK | `{tag, observedAtMillis, opaqueResultPayload?}`, original Command `forward` | Later observation of the same Item; never a second execution completion or Worker lease release |
| `platform.adapter.command.succeeded` | ADAPTER → SERVER/KERNEL | Original opaque Handler output and Command `forward` | Adapter Handler completed; not Worker execution |
| `platform.adapter.command.failed` | ADAPTER → SERVER/KERNEL | Original opaque error output and Command `forward` | Adapter Handler failed; not availability evidence |
| `platform.adapter.command.delivery-failed` | ADAPTER → TASK | `{"workerId":"...","reason":"DEADLINE_EXCEEDED"}`, original Command `forward` | TASK delivery expired and leaves retry; not a Handler failure or proof of disconnected Channel |
| `platform.adapter.worker-delivery.expired` | ADAPTER → KERNEL | `{"workerId":"...","observedAtMillis":...}`; `worker-serviceability-evidence:v1` | Independent serviceability evidence for that expiry; not atomically paired with TASK |
| `platform.adapter.worker-connection.changed` | ADAPTER → KERNEL | `{"workerId":"...","state":"CONNECTED\|DISCONNECTED","observedAtMillis":...}`; same evidence forward | Exact Route transition; not schedulability |
| `platform.server.worker-poll.observed` | SERVER/system-polling → KERNEL | `{"workerId":"...","observedAtMillis":...}`; same evidence forward | Binding-validated point poll, including empty; not a lease |
| `platform.worker.properties.updated` | WORKER → ADAPTER | Direct string KV Map, empty forward | Merge supplied keys into a full baseline; not upstream patch |
| `platform.worker.properties.replaced` | WORKER → ADAPTER | Direct string KV Map, empty forward | Replace full baseline including omissions; not a query reply |
| `platform.adapter.worker-properties.observed` | ADAPTER → SYSTEM | `{"workerId":"...","properties":{...}}`, empty forward | Complete installed observation for Server admission and Matching; not registration |
| `worker.connection.identify` | WORKER → ADAPTER | `null`, empty forward; workerId in sourceId | New physical connection identity declaration; not authentication or readiness ACK |

All payloads in this table are encoded into the existing Report **string**
field. Command results do not wrap or reinterpret Handler output. The ordinary
extension Command name is not copied into the Report and has no generated
success/failure event pair.

Task outcome observations accept integer tags 6..9 and positive reported
milliseconds within the Score Owner range. Optional content must be a nonblank
string. Higher tag takes precedence, then later milliseconds within one tag;
equal timestamps retain content. Omitted content never erases an existing
Result. This event uses the existing Adapter TASK lane and a dedicated Kernel
evidence LIST within the existing Result Convergence lifecycle. It adds no Task
mode, callable Handler or Direct Call response. The
[SDK Reporter](worker-core/README.md#later-task-outcome-observations) preserves
opaque correlation; Server admission and Kernel mechanisms own processing.

KERNEL connection snapshot results use `platform.adapter.command.succeeded`
with `worker-serviceability:v1:<checkStartedAtMillis>` and the existing
`stateByWorkerId` payload. Only that exact event/correlation/schema combination
is interpreted as a snapshot. Both Adapters reject malformed Worker ID lists
with `platform.adapter.command.failed` and diagnostic `23004`. A lookup
failure uses `23006`. The reply retains the original forward and carries
`null` without any Worker states. Neither failure changes availability.

The Redis mailbox and Server filter Commands already expired during acquisition.
Only an Adapter that received a TASK and can confirm it remained undelivered
through its deadline emits the two expiry reports. A Worker-side execution
deadline after handoff stays with Worker execution and lease recovery.

On Netty, no active Route or a temporarily non-writable Channel keeps Command
`RETRY_LATER` internal and produces no failure Report. An `UNKNOWN` physical
write cannot assert non-delivery. Direct Call expiry, queue exhaustion and
shutdown retain timeout/best-effort drop semantics. Only expired TASK delivery
uses `command.delivery-failed`, with diagnostic `23002`; no other reason is
defined in this slice.

## Platform Worker Events

Java and Android Worker assemblies install these events before Host extension
Definitions. Their mechanism contract is owned by
[Worker Core](worker-core/README.md#message-path).

| Event Name | Input payload | Result payload | Normal use |
| --- | --- | --- | --- |
| `platform.worker.probe` | `null` | `{"reachable":true}` | Observe that the Worker Handler lane can execute |
| `platform.worker.properties.snapshot` | `null` | `{"properties":{...}}` | Read the current Host-provided properties |
| `platform.worker.events.snapshot` | `null` | `{"eventNames":[...]}` in lexical order | Observe the immutable Event Names loaded by this Worker process |

`probe` is not schedulability, idleness, Binding, or connectivity truth.
`properties.snapshot` reads flat string KV from the Host Provider. TASK/SERVER
calls return ordinary correlated Results; an ADAPTER baseline request returns
one full `properties.replaced` instead. A normal query has no write effect;
an installed Adapter observation may be published through SYSTEM and Server
admission to Matching facts, without directly changing scheduling truth.
`events.snapshot` includes itself and all Host extensions, but does not replace
WorkerGroup `eventCodes` or authorization.

## Platform Adapter Events

The Netty Adapter composition root installs one immutable map containing these
events. Their detailed semantics are owned by the
[Netty Adapter](netty-adapter/README.md#delivery-processes).

| Event Name | Input payload | Result payload | Effect |
| --- | --- | --- | --- |
| `platform.adapter.probe` | `null` | Adapter identity and reachability | Observation only |
| `platform.adapter.events.snapshot` | `null` | `{"eventNames":[...]}` in lexical order | Observes the immutable Adapter event map |
| `platform.adapter.worker-connections.snapshot` | `{"workerIds":["..."]}` | `{"stateByWorkerId":{"worker-1":"CONNECTED"}}` | Observes current Adapter-local route state |
| `platform.adapter.worker-connections.close-current` | `{"workerIds":["..."]}` | `{"outcomeByWorkerId":{...}}` | Atomically removes and physically closes each observed current Channel |
| `platform.adapter.worker-properties.snapshot` | `{"workerIds":["..."]}` | `{"propertiesByWorkerId":{"worker-1":{...}}}` | Observes Adapter-local cached Worker properties |
| `platform.adapter.worker-properties.query` | Group and exact properties | Current matching Worker IDs and unknown count | Reserved for Server-internal selection |

Adapter events use the ordinary `SERVER -> ADAPTER`
Direct Call path. The Kernel may call only
`platform.adapter.worker-connections.snapshot`, using `KERNEL -> ADAPTER`, for
the [Worker Serviceability policy](../kernel_pacer_jvm/doc/dispatch/worker-serviceability-scheduling.md).
That Owner defines RECOVERY rechecks in every preset and additional HOT probing
where enabled. The resulting
`ADAPTER -> KERNEL` Report is ordinary Delivery evidence; Transport does not
interpret or write Worker score.

The Adapter also produces, but does not register as a callable Handler:

```text
platform.adapter.worker-connection.changed
  ADAPTER -> KERNEL
  payload={"workerId":"...","state":"CONNECTED|DISCONNECTED",
           "observedAtMillis":...}
  forward=worker-serviceability-evidence:v1

platform.adapter.worker-delivery.expired
  ADAPTER -> KERNEL
  payload={"workerId":"worker-1","observedAtMillis":...}
  forward=worker-serviceability-evidence:v1
```

One connection Report represents one exact Route availability transition.
For [built-in delivery](../server_jvm/README.md#built-in-adapter), this evidence
describes local Handler availability. The separate network view stays unknown. One
delivery-expired Report accompanies the correlated command.delivery-failed TASK Report when a
TASK-to-Worker Command misses its Adapter delivery deadline. It does not claim
that the Channel is disconnected. Both carry no WorkerGroup, Binding,
Properties, generation, or score. Several Reports may be submitted together by
the existing [Report Dispatcher](netty-adapter/README.md#result-ingress-loop).
The built-in reader uses the same [expiry reports](netty-adapter/src/main/java/com/xa/mass/workerdelivery/adapter/application/UndeliveredTask.java)
and submits separate TASK and KERNEL batches through Server. A missing fixed
route alone never authorizes an early expiry.
Queue pressure drops best-effort evidence without
closing the Worker Channel.
How Kernel weighs this evidence or maps it to a scheduling coordinate is
policy, not part of the Transport event contract.

Worker ID lists are unique, ordered, and bounded to `1..100`. Snapshot states
are `UNKNOWN` when this Adapter process has no verification evidence, including
while a first verification is pending, `CONNECTED` after verification with an
active current Channel, and
`DISCONNECTED` while retained verification evidence exists without an active
current Channel. Disconnected evidence is finite and becomes `UNKNOWN` after
its TTL or capacity eviction. These states do not imply Binding validity,
schedulability, writability, Worker idleness, or process liveness. Anonymous
physical Channels do not become Worker routes until identity succeeds. Closing
the current Channel does not unbind, disable, or pause the Worker; the existing
Client policy may reconnect it. Adapter restart clears this process-local
observation. There is no application heartbeat, so a silent half-open
connection converges only after the network stack, close, failure, or a write
detects it.

A Properties snapshot entry carries Adapter-written `updatedAtMillis` and
complete cached `properties`, with both null when the projection is unknown.
It is independent of the connection snapshot and provides no shared version or
freshness guarantee. The [Adapter Properties Owner](netty-adapter/README.md#worker-properties-projection)
defines retained-entry time ordering, visibility and cache lifetime.

### Worker-produced property observation

Two fixed `WORKER -> ADAPTER` Reports carry property observations. Neither is a
callable management Handler or part of `events.snapshot`. Both require the bound
Worker sourceId, empty forward, and a direct string KV Map payload; diagnostic
codes are not admission criteria:

- `platform.worker.properties.updated`, `{"network.type":"cellular"}`:
  overwrite supplied keys, retaining omitted keys.
- `platform.worker.properties.replaced`, `{"network.type":"wifi","battery":"87"}`:
  replace the whole Map, removing omitted keys.

Keys must be non-blank and values must be non-null strings; empty strings and
empty Maps are valid. Dots are literal key characters. Nested values and
implicit numeric/boolean conversion are not supported. Empty strings are values,
not removal markers. There is no incremental deletion: the Host removes keys
from its full data and sends a replacement. An empty update preserves content;
an empty replacement establishes an empty baseline. `set`, `remove`, and
`properties` are ordinary property names when their values are strings, not
control fields. The complete Report frame is limited to 1,000,000 UTF-8 bytes.

The [Adapter Properties Owner](netty-adapter/README.md#worker-properties-projection)
defines exact-Channel admission, baseline requirements, atomic cache installation
and loss boundaries. The [Core reporting API](worker-core/README.md#properties-reporting)
defines Provider use, explicit full/update calls and automatic snapshot output
conversion. Ordinary TASK/SERVER snapshot Results retain their wrapped query
payload and never act as either of these observation events.

### Adapter-produced complete Properties observation

Adapter is the producer of this complete observation; the `workerId` inside
its payload identifies the observed Worker:

```text
messageType = platform.adapter.worker-properties.observed
src         = ADAPTER
sourceId    = adapterId
dst         = SYSTEM
diagnosticCode = ""
forward     = ""
payload     = {"workerId":"...","properties":{"network.type":"cellular"}}
```

The payload contains exactly `workerId` and `properties`. `workerId` is a
non-blank string and `properties` is a complete string KV Map with the rules
above. An empty Map is a complete empty observation; empty string values remain
present. The complete encoded Report is limited to 1,000,000 UTF-8 bytes.
There are no timestamp, version, CRC or retry fields. This observation is
neither a callable Handler nor a Direct Call reply, connection event or ACK.

The [Adapter publication contract](netty-adapter/README.md#worker-properties-projection)
owns which installed value is offered and what survives delivery failure.
[Server Properties admission](../server_jvm/README.md#runtime-worker-properties-admission)
validates the event, uses the Matching `WorkerProperties` contract, and requests
candidate invalidation separately after changed facts. Persistent Properties
and Score transitions remain with their respective Owners. Unknown SYSTEM
events are per-item rejections and never complete Direct Call waiters.

## Extension Boundary

Concrete `extension.worker.*` events are intentionally not enumerated here.
They belong to the Host or capability module that supplies their Definitions,
such as [Scenario Workers](../worker_simulator_jvm/README.md) and
[Android Capabilities](../xa-android/capabilities/README.md). Those Owners
define their input, output, semantics, and evolution. Transport only validates
the Definition shape, assembles the immutable Worker Handler map, and performs
exact full-name dispatch.

For [streaming TASK delivery](worker-delivery-contract/README.md#streaming-task),
`platform.worker.stream.data` carries ordered WORKER → SERVER text on the
bound physical connection. `worker.stream.cancel` is an ADAPTER → WORKER
Command matching that connection, the original forward and stream ID.
The ordinary command success or failure Report returns to TASK. Cancellation
requests Handler termination and carries no release authority. The original
execution reports its terminal after exit, independently of the live reader.

`platform.worker.stream.trace` is a bounded `WORKER -> SERVER` observation on
the verified WebSocket route. The SDK owns correlation and the serialized budget.
The [Chat Reference Workload](../xa-llm/README.md#turn-evidence) owns its stage
names, Provider aliases and error vocabulary. The bound Chat receiver consumes it alongside stream
data and correlates it with the original Command. Ordinary TASK Reports carry
the separate execution outcome.

WorkerGroup `eventCodes` is a separate scheduling/resource declaration and may
lag the running process. `platform.worker.events.snapshot` is the observation
of extensions actually loaded by one Worker process. Adapter currently exposes
no public `extension.adapter.*` registration surface.

## Transport Protocol Messages That Are Not Handler Events

The long-connection protocol also uses the following `messageType` values.
They bypass the Adapter/Worker Event Definition maps:

| Message type | Direction | Transport meaning |
| --- | --- | --- |
| `worker.connection.identify` | `WORKER -> ADAPTER` Report | Declares the Server-issued `workerId` for a newly opened physical connection; payload is `null` |
| `worker.connection.close` | `ADAPTER -> WORKER` Command | Ends the current Worker run without producing a Delivery Report; payload is `null` or `{reason:"cooldown",cooldownUntilMillis:<positive integer>}` |

Their DTO and direction contracts are owned by the
[Worker Delivery Contract](worker-delivery-contract/README.md).

## Operations That Are Not Events

The following similarly named management surfaces are Owner operations or HTTP
use cases, not Transport events:

```text
Worker register and Endpoint bind
pause-scheduling and resume-scheduling
DIRECT_CALL /direct-calls
Adapter Command consume and Result append
Worker score lease, mark, recovery, and Result Routing transitions
```

They must not be added to Handler maps merely to make this catalog appear
complete.

## Evolution Rules

- Compatible optional input or output fields may retain an Event Name.
- Incompatible input, output, semantics, or side effects require a new full
  name such as `.v2`.
- There are no aliases, dual lookup, wildcard or prefix routing, or fallback.
- Server passes Event Names through as opaque values and does not maintain this
  catalog as an execution whitelist.
- Update this projection in the same change that adds, removes, or renames a
  Transport-owned platform event.
