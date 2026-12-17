# XA Mass Worker Delivery Contract

Status: repository-local Java 11 protocol boundary.

This module contains the transport-neutral Worker Delivery DTOs, strict
deterministic codec, fixed Report event names, and `Jsons` facade shared by
`kernel_jvm`, `server_jvm`, `transport/netty-adapter`, and
`transport/worker-core`. Java and Android Worker modules consume the protocol
through that Core boundary rather than defining platform-specific wire DTOs.

## Protocol

Command target identity remains outside the message. Reports carry the
producer declaration as `src + sourceId`. The two asymmetric message
contracts are:

```text
DeliveryCommand(
  src,
  dst,
  messageType,
  executeBeforeMillis,
  payload,
  forward
)

DeliveryReport(
  src,
  sourceId,
  dst,
  messageType,
  diagnosticCode,
  payload,
  forward
)
```

`src` and `dst` use the explicit wire enum:

```text
TASK | SERVER | SYSTEM | KERNEL | ADAPTER | WORKER
```

The DTO layer validates structure, not route policy. Current Worker execution
uses `TASK|SERVER|ADAPTER -> WORKER`; Kernel Serviceability uses
`KERNEL -> ADAPTER`. The receiving Owner validates the route combination.
`sourceId` is an opaque, non-blank identifier in the `src`
namespace. Workers use `workerId`; Adapters use `adapterId`. It is consistency
evidence, not authentication.

Delivery has no outer message or correlation ID. `DeliveryReport.fromCommand()`
requires an explicit Report event name, copies the opaque forward context, and
routes the Report to the Command source. It never copies the Command name.
TaskItem identity remains inside its owning Task contract and the opaque Result Context; Delivery does not inspect it.

For a Task command:

- `messageType` is the TaskItem `eventCode`;
- `payload` is the encoded TaskItem payload;
- `forward` is opaque Result Routing context;
- `executeBeforeMillis` is checked before execution starts.

For a Server-owned Direct Call:

- a Worker target uses `SERVER -> WORKER` and the Server-selected map key is
  the workerId;
- an Adapter target uses `SERVER -> ADAPTER`; its response-map key is a
  response-local opaque entry key which Transport must ignore;
- `DeliveryReport.fromCommand()` returns Worker or Adapter evidence to
  `dst=SERVER` with an explicit result event and the original `forward`;
- the Server Direct Call owner alone interprets that `forward` for waiter
  correlation.

`SERVER` names Server-owned requests and their correlated replies. `SYSTEM`
names platform events, not a Server process or Direct Call alias. A Report's
`src + sourceId` identifies its producer; its `messageType` contract defines the
event's semantic owner. An unsolicited Worker event does not become Server-owned
because its HTTP ingress is hosted by Server. The fixed Adapter-produced
`platform.adapter.worker-properties.observed` SYSTEM event carries a complete
observation for Server admission and Matching persistence. Unknown SYSTEM
events remain per-item rejections; none complete a Direct Call waiter.
Worker Properties update/replace reports remain `WORKER -> ADAPTER`; the
Adapter merges them before producing its distinct full upstream observation.

`DIRECT_CALL` is therefore not a Delivery DTO field or another protocol
envelope. Caller admission, Worker mailbox offer/replace policy, timeout,
Adapter FIFO priority and aggregate HTTP results remain outside this
transport-neutral module.

The fixed later Task outcome event is:

```text
src=WORKER, sourceId=workerId, dst=TASK
messageType=platform.worker.task-outcome.observed
forward=original Command forward (opaque)
payload={"tag":9,"observedAtMillis":1780000000123,"opaqueResultPayload":"reply"}
```

`TaskOutcomeObservation` and its codec accept exactly `tag` and
`observedAtMillis`, plus optional `opaqueResultPayload`. Tags are integers 6..9;
time is a positive integer in milliseconds. Optional content must be a nonblank
string; omitted content means only a state observation, never content deletion.
Server checks the supported Score time range. The Report's payload remains an
encoded JSON string. `diagnosticCode` remains required diagnostics only.
The event is not a callable Handler capability and cannot complete a SERVER
Direct Call. Transport preserves opaque correlation and leaves Item progression,
content ordering and business state names to their downstream owners. See the
[shared SDK example](../worker-core/README.md#later-task-outcome-observations).

The Worker supplies `src=WORKER`, `sourceId=workerId`, `diagnosticCode`, and its
opaque payload. An Adapter may instead report a pre-delivery rejection as
`src=ADAPTER`, `sourceId=adapterId` while preserving the Command routing
fields needed by downstream owners.

Before opening a Worker transport, the Worker obtains a long-lived
platform-issued `workerId` and public Endpoint URI from one Server Prepare call
using its `workerGroupId + clientWorkerKey`, requested transport, and complete
Worker Properties snapshot. The Worker does not persist or hint that ID on a
later explicit start. Worker Delivery treats
`workerId` as an opaque non-blank routing value; its concrete format remains
owned by the Server Identity implementation.

WebSocket and line Socket send a direct `DeliveryReport` as their first value:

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

The Adapter consumes this Adapter-directed Report locally and takes the opaque
route identity from `sourceId`; the payload is exactly `null`. Every physical
WebSocket identity admission, including reconnects and replacement Channels,
passes through the injected Server route-verification port. Server may batch
these reads of Endpoint Binding and current connection cooldown. A cached
previous allowance cannot admit a cooled Worker. The
[Adapter connection Owner](../netty-adapter/README.md#connection-protocol)
owns pending/active route fencing. There is no ACK or verification HTTP route.
Polling sends no identity Report; Server verifies its persisted
`system-polling` route on each point request.
Identity reporting does not create or update Endpoint Binding and is not
authentication, heartbeat, Worker resource mutation, or endpoint migration.

The [Kernel Worker Serviceability policy](../../kernel_pacer_jvm/doc/dispatch/worker-serviceability-scheduling.md)
queries current Adapter route state through the same DTOs. Every preset enables
network evidence and RECOVERY rechecks; additional HOT probing is preset-specific:

```text
Command
  src=KERNEL
  dst=ADAPTER
  messageType=platform.adapter.worker-connections.snapshot
  payload={workerIds:[...]}
  forward=worker-serviceability:v1:<checkStartedAtMillis>

Report
  src=ADAPTER
  dst=KERNEL
  messageType=platform.adapter.command.succeeded
  diagnosticCode=""
  same forward
  payload={stateByWorkerId:{...}}
```

This is a normal Adapter Handler invocation and Report, not a third envelope.
The Server transports the evidence to the Kernel-owned handoff; Transport does
not interpret snapshot state or mutate scheduling score.

The fixed connection-lifecycle control event is
`ADAPTER -> WORKER / worker.connection.close`. Its forward is empty; the payload
is either JSON `null` for ordinary terminal closure or exactly
`{"reason":"cooldown","cooldownUntilMillis":<positive integer>}`.
`WorkerConnectionClose` encodes this payload. Worker Transport consumes the
non-expired Command and ends its current run without returning a Result, preserving
the structured cooldown reason for its Host. It does not wait for the deadline,
retry, cancel admitted business effects or alter scheduling state.
Connection lifecycle and direct SERVER controls both use the existing
`DeliveryCommand` and `DeliveryReport` DTOs; there is no third connection DTO
or transport-specific outer wrapper.

## Report Semantics

Command `messageType` identifies an execution intent. Report `messageType`
identifies an event that has happened; the names need not and normally do not
match. There are three business categories and one protocol category:

| Category | Contract |
| --- | --- |
| Command result | `platform.worker.command.succeeded / failed` or `platform.adapter.command.succeeded / failed`; opaque Handler output, original `forward`, destination is the Command source |
| Delivery fact | `platform.adapter.command.delivery-failed` ends an expired TASK delivery; independent `platform.adapter.worker-delivery.expired` supplies KERNEL serviceability evidence |
| Observation | Properties updated/replaced/observed, connection.changed and worker-poll.observed; each name defines its own payload and semantic Owner |
| Connection protocol | `worker.connection.identify`; close remains a Command with no Result |

These categories are documentation, not a classification field, queue or
registry. The complete names, payloads and boundaries are in
[the event catalog](../EVENTS.md#report-event-contracts).
Event names identify contracts, not every possible error or state value.
Ordinary extension Commands share the fixed command-result events; Report
names are never callable capabilities or entries in `events.snapshot`.

`diagnosticCode` is a required non-null string, including `""`, used only for
diagnostics. It has no numeric format or namespace requirement and cannot
determine success, failure, admission, correlation or scheduling evidence.
Producers normally use `""` for success, identity and observations, and may
use local error codes for failure. Receivers select exact event names plus
source/destination/correlation, never code prefixes or event suffixes.
Codec validates structure without a global event allowlist.

`DeliveryReport.fromCommand(command, producer, sourceId, reportMessageType,
diagnosticCode, payload)` copies only the reply destination and opaque correlation.
Command results retain opaque output; no result envelope is added.

### Streaming TASK

The optional [Java streaming execution](../worker-core/README.md#streaming-execution)
uses the same Command and Report envelopes. A TASK extension payload carries
a nonblank `streamId` of at most 96 characters and application fields.
Correlation requires the original verified route, the opaque nonempty
`forward` and that stream ID. A route is a physical connection for Netty or a
single installed binding for [local delivery](../../server_jvm/README.md#built-in-adapter).
Local reports use the same typed envelopes without a network frame.

| Event | Direction | Payload |
| --- | --- | --- |
| `platform.worker.stream.data` | WORKER → SERVER | `streamId`, contiguous `seq` from one, and UTF-8 `data` |
| `platform.worker.stream.trace` | WORKER → SERVER | `streamId` and application scalar fields, best effort up to 512 UTF-8 bytes |
| `worker.stream.cancel` | ADAPTER → WORKER | `streamId` for the original execution |
| `platform.worker.command.succeeded` | WORKER → TASK | `streamId`, `lastSeq`, `bytes`, lowercase hex `sha256` over concatenated UTF-8 data |
| `platform.worker.command.failed` | WORKER → TASK | `null` with diagnostic `3303` for a failed streaming execution |

Data is transient. A zero-fragment result has sequence and byte count zero
and the SHA-256 of empty input. Ordinary TASK evidence and finality still
follow their existing path. Route replacement never transfers an
execution. [Local Server consumers](../../server_jvm/README.md#local-streaming-rpc)
handle ordered fragments before final receipt verification. The application
withholds its own success terminal until verification and business checks pass.

Cancel requests an early return. It revokes further output immediately. For an
admitted execution the Worker attempts its ordinary terminal Report only when
the Handler has exited or entry has been suppressed. The same data-free failure
is valid after the live receiver leaves, subject to original route and Command
correlation. An unverified success cannot substitute for a checked receipt.
Missing evidence leaves recovery to the existing lease deadline.

This timing guarantee requires the updated streaming SDK. Older senders can
emit the identical failure while the Handler is still running. In a controlled
deployment replace and verify every affected streaming Host before enabling
the updated receiver. The wire representation alone cannot distinguish them.

### Coordinated Upgrade

This is a direct protocol cutover. Server, Adapter, Java/Android Worker SDKs,
Polling clients and API clients must upgrade together. There is no old
Command-name echo, numeric classification fallback, overload or dual reader.
Observed Direct Call responses now require `messageType`; `diagnosticCode`
remains diagnostic, and `observed` can represent a failed command.
Reports and observed Direct Call results use only the `diagnosticCode` field
name; the retired diagnostic field spelling is not an accepted alias.
Existing Redis data is not cleared or rewritten by this migration.

Connection-control preparation uses the strict `status=prepared` or
`status=cooldown` response in both single and ordered batch HTTP operations.
Server and SDK clients upgrade together; a response without status is not a
legacy fallback. This HTTP shape remains Server-owned and is not a Delivery frame.

## JSON Boundary

`Jsons` exposes only JDK JSON values:

```text
Map / List / String / Boolean / Number / null
```

The private JSON engine is fixed inside this module. Gson types, arbitrary
POJO reflection, runtime engine selection, and fallback decoding are not part
of the public contract. Protocol codecs reject missing fields, extra fields,
wrong types, blank Report source IDs, missing/null/non-string diagnostics, and non-positive
deadlines. A legacy outer `messageId` is rejected as an extra field; missing
`src/sourceId` is not accepted as a legacy Report shape.

This module has no Spring, Redis, Server, Kernel, scheduling, connection,
lifecycle, or business-handler dependency. Server HTTP DTOs and Redis queue
suffixes remain owner-local.

## Verification

```text
./gradlew :transport:worker-delivery-contract:test
```
