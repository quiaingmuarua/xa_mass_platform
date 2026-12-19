# XA Mass Kernel JVM

Status: stable JVM Kernel owner contracts and mechanical Redis providers.

`kernel_jvm` owns the production-call closure of the Java Kernel mechanical
layer. It provides durable contracts and Redis state transitions, not
scheduling policy or background loops. Unsupported provider operations fail
with `KernelOperationNotImplementedException` rather than a no-op or fallback.

## Ownership

| Package | Responsibility |
| --- | --- |
| `task` | Task record, catalog, lifecycle, bounded Task Call commands and finite TaskItem result events |
| `worker` | One WorkerResourceCatalog for Group directory, persistent Binding, batch registration and bounded reads; opaque lease references and finite execution/serviceability events |
| `score` | Task, TaskItem and Worker score contracts plus exact Redis transitions |
| `assignment` | named Matching operations and immutable query and refill-target data |
| `delivery` | Worker Command and Task Evidence runtimes plus internal ResultContext codec |
| `serviceability` | Adapter probe and shared network-evidence handoff owner |
| owner-local `redis` packages | Redis implementations for their package Owner only |

The delivery codec checks an opaque Command context against an expected Task,
message and Worker, and can identify the original event of late execution evidence. The [short SSE proof](../scenarios/short-sse-jvm/README.md)
uses that identity check when binding a physical route. It grants no Worker lease
and performs no Redis operation.

Matching supplies bounded identities through the `WorkerMatching` port. Dispatch policy, result disposition,
serviceability policy, Pacer loops and thread lifecycle belong to
[`kernel_pacer_jvm`](../kernel_pacer_jvm/). Worker facts, fixed query functions, Pool maintenance and constraint evaluation belong to
[`worker_matching_jvm`](../worker_matching_jvm/).

Refill returns immutable `RefillOutcome` admissions and full-deferral identity hints.
Matching removes identities admitted by any Pool from the final deferral list.
These hints grant no execution authority and carry no retry deadline; the Pacer
owns their optional short-recycle policy using existing exact Score operations.

TaskItems carry `WorkerQuery(executorName, input)`, a bounded immutable JSON
request. Kernel stores its envelope without interpreting function names or local
parameters. Pacer passes Group and messageId-to-query Maps; Matching routes through
its fixed function table and returns at most one candidate per message ID. Pacer
retains correlation, address checks and mechanical execution admission.

Task Pool supply uses `RefillTarget(poolName,target,count)` and `EligibilityQuery`; declarations
are optional in descriptor `refill`, persisted as `refillJson`. Ordinary Tasks default to no supply. Item queries do not drive
refill and can name a different Group-enabled function. Old direct selector Maps
(including ANY/ID) are unreadable from the earlier Item cutover; use a new scope, with no
conversion or data cleanup. Matching Facts and source indexes are unchanged.

The three Result event interfaces are stable semantic Mechanism ports rather
than Pacer policy or new truth owners. Their default implementations may
compose bounded mechanical owners, while `DeliveryReport`, lane identity, JSON
and Adapter Event Names remain confined to `kernel_pacer_jvm` policies.
`WorkerLeaseReference` keeps the assignment fence opaque outside the Worker
owner package.

`WorkerResourceCatalog` owns one Worker-ID Binding HASH with Group and actual
Endpoint. Batch registration creates missing bindings and asks `WorkerScoreCore`
to initialize missing cold members. Descriptors are read snapshots. Existing
same-Group bindings win over changed defaults; Endpoint migration is not
implemented. Score membership is registration existence, not online evidence.
Every Pacer preset consumes network observations for best-effort activation.
Pacer validates their source against Binding and supplies Group/Worker-time Maps
to Kernel serviceability events. Matching owns the auxiliary timestamp prefilter;
Kernel has no evidence-history store or Matching dependency, and its Score writes
are independent of that filter's commit.

Worker Score uses package-private encoding arithmetic and fixed atomic Redis
operations inside its existing provider. Pacer supplies recheck delay; Worker
event Mechanisms select polarity and exact-release semantics. The
[Score Owner](doc/score/worker-score-band-scheduling.md#java-composition-and-fixed-atomic-operations)
defines composition and command budgets. High-mark Worker Score separates
ordinary/execution time from candidate generation. Candidate admission preserves
time; strict or current due acquisition establishes mark=0 execution leases.
Properties advances past time and clears HOT candidate mark, while retaining
RECOVERY mark and leaving current/future holds unchanged. Pause writes MAX,0, and
past network polarity changes clear mark and advance generation. Normal same-polarity
evidence is unchanged; below-floor HOT activation is the exception and requires
post-floor evidence. Current/future network corrections preserve the hold. The encoding
requires a new scope; no compatibility decoder or migration is added.

## Production Call Closure

The Java providers implement the operations currently called by the Runtime
API and the fixed production Pacers, including:

- Task create/lifecycle/Call submission, Item record access and read-only Item HASH pages, Result storage and bounded atomic RPC Result consumption;
- read-only parked Task, non-terminal Task and per-tag terminal Item keyset pages, and caller-bounded RPC input release/final Item reclamation for Server maintenance;
- Task, TaskItem and Worker score range reads, O(log N) per-Group Worker state summaries (`summarizeGroupStates`), bounded inactive-only peek/removal (`peekInactiveWorkerIds`/`removeInactiveWorkers`), exact CAS transitions, leases,
  idle park/close, final promotion and completed-HOT release;
- Worker registration, metadata update (`updateWorkerGroup`), Group removal (`deleteWorkerGroup`), conditional same-Group Binding cleanup (`removeWorkerBindings`), and minimal identity/Group/Endpoint descriptors, including caller-driven read-only Group HASH pages;
- authoritative and non-overwriting Worker Command writes plus bounded
  consume;
- explicit EXECUTION_SUCCESS/EXECUTION_FAILURE/OUTCOME_OBSERVATION Task evidence append/consume without diagnostic-code policy;
- Serviceability probe request offer/consume and evidence append/consume.

Worker Binding uses the new single-HASH layout and requires an exact-scope
rebuild, with no compatibility reads. Other owner keys remain unchanged. Worker Score uses time/mark encoding;
cold registration uses no Redis TIME or Score readback. Redis-sensitive
claims require the named real-Redis proof in [`TESTING.md`](../TESTING.md).
Operations outside the production caller closure remain explicit gaps.

Kernel Redis Owners read one injected millisecond clock, the process wall clock
in production and the same source Pacer uses. Redis `TIME` is not a scheduling
source; scripts receive time only as Java-prepared arguments. Clock skew between
writers of one scope affects when coordinates become due, not fence uniqueness.

TaskItem Score has one schedulable ACTIVE tag (1) and generic TERMINAL tags
(2..9). Existing scores only increase; terminal states can continue advancing
without rescheduling the Item or reopening its Task. The Server supplies the
execution failure/success tags to the fixed Pacer assembly. Terminal updates
use one Lua for the complete caller-bounded input; state reads use one
`ZMSCORE` for at most 100 IDs.
Result content remains a separate projection, conditionally replaced by higher
tag and then later reported milliseconds within one bounded Result Lua guarded by the Task data phase.
Observations promote Score before optional content and never release Worker
leases; execution success retains Result-before-Score ordering. The
[Result Owner](doc/runtime-redis/task-result-runtime-redis-shape.md) defines the
independent commits and exact-scope rebuild for the new Result shape.

Default-off `xa.mass.TaskSubmission` and `xa.mass.TaskStorage` JFR observations
time the existing Task Call activation, Item HASH write, Item Score initialization
and successful Result write. These calls remain separate, with their existing
partial-failure boundaries. Events contain durations, bounded counts and optional
1/64 SHA-256 correlations; they add no storage, registry, Redis read or public
mechanical operation. The [performance proof](../integrations/worker-call-performance/README.md#jfr-diagnostics)
owns offline joins and their incomplete/overlap limits. An observed Result write
does not establish the later separate TaskItem Score promotion.

### Read-only finite input traversal

`TaskRuntime.scanTaskItems(taskId, cursor, countHint)` reads one Item HASH page with
an opaque Redis cursor and count hint in 1..1000. Redis may return more than the hint
or repeat identities; the caller owns deduplication and traversal memory. Empty data
is not an execution count. Batch Checks consumes this through Server admission under
its existing Task mutation guard, checks every Item against Item Scores and the
complete total, then interprets grouped seeds. Kernel knows no price or account and
gains no scheduling transition. Archived input is not reconstructed for this query.

## Finite Task Retention

RPC Result HASHes use write-refreshed idle expiration and bounded `takeTaskItemResults`
through the [Result Owner](doc/runtime-redis/task-result-runtime-redis-shape.md).
These operations reclaim content only; Item/Task scheduling and resource lifetimes
are unchanged. They do not use the finite retention scheduler or archive.

[Task resources](doc/resource-model/task-resource-model.md#finite-task-data-retention)
own the persistent data fence and resource reclamation. The existing Score ZSET
records first termination time and supplies bounded maintenance traversal. The
cross-key retention fence is an explicit exception to ordinary independent commits:
late Item/Score/Result writers atomically check OPEN, and final descriptor/Score
removal preserves the cleanup entry until the end. Server owns timing, archive
files and application associations; Kernel starts no maintenance thread.

## RPC Terminal Item Retention

For whole-Task retirement of a drained service channel, Server can request
the [conditional idle RPC close](doc/score/task-score-band-scheduling.md#terminal-retention-observation).
This is a same-Task exception across Task Score, Item Score and descriptor
storage. Kernel atomically verifies PARK and absence of ACTIVE Items and seals
admission. Server owns service identity, local consumption, timing and purge.
Pacer keeps its existing idle and recovery responsibilities.

Server's existing maintenance Owner may select parked raw RPC Tasks and ask the
Score Owners for bounded terminal candidates. Task Score owns private parked
classification. Item Score owns per-tag time-range interpretation and opaque
`(score, messageId)` cursors, including equal-Score pages and deleted predecessors.
No Server caller decodes Score coordinates, and Kernel starts no cleanup thread.

`TaskRuntime.reclaimRpcItems` admits at most 100 caller-observed terminal Scores.
It confirms terminal qualification through the Item Score Owner, preflights Redis
types, requires OPEN/PARK Task data, and compares each current opaque Score before
mutation. RELEASE_INPUTS removes only input fields. PURGE_TERMINAL removes the
corresponding input, Result and Score fields together. This same-Task retention
operation is an explicit cross-resource exception, without new Redis keys or
changes to scheduling transitions. Task descriptor, Task Score, directory, Worker
and lease resources are not reclaimed by it.

RPC Result commits require existing Item Score membership in their own Lua;
missing retired identities are normal no-ops. RPC initialization preserves an
existing member as NOOP and creates a new member only while its input exists.
These guards remain effective when the maintenance feature is disabled. Result
storage and Score promotion keep independent commits and original lease release.
Server owns periods, raw-input attribution, budgets and the bounded replay
contract; the [resource contract](doc/resource-model/task-resource-model.md#rpc-terminal-item-retention)
and [Server policy](../server_jvm/README.md#rpc-terminal-item-retention) define it.

## Boundaries

`kernel_jvm` has no Spring, HTTP, Pacer thread or policy configuration
dependency. It never depends on `kernel_pacer_jvm` or `server_jvm`.

Public operations remain caller-driven and bounded. A new operation needs an
explicit production caller and focused proof; do not widen Task operations only
to broaden an API. Redis operations stay in their owning package, never in
Server connection or health code.

A Policy may call an existing mechanical Owner where its event contract permits.
Add a finite internal Mechanism only to compose a legal transition or protect an
exact fence, not to proxy an Owner operation. Priority, Matching, deficits, retry
cadence and lifecycle remain in Policy. Semantic Result events compose existing
Owners without new Redis state or another truth path; their
[event boundaries](../kernel_pacer_jvm/doc/result/result-routing-scheduling.md#application-and-guardrails)
remain applicable.

A second language implementation requires an authorized migration with one
production Owner and explicit cutover proof. It must not introduce a second
Kernel runtime or dependency on another Kernel implementation.

The
[`kernel_owner_contract_manifest.json`](src/test/resources/kernel_owner_contract_manifest.json)
is the Java public-contract snapshot guard. It is not source generation or an
external protocol. There is no remote fallback or dual owner.

Current mechanical Owner documents live under [`doc/`](doc/); the complete
Kernel index is [`doc/kernel/README.md`](../doc/kernel/README.md).

Build:

```text
./gradlew :kernel_jvm:build
```

Follow [Scheduling Mainline](../doc/kernel/scheduling-overview.md) for the
caller sequence across Task supply, Item queries, exact execution admission and
Result handling. The [HOT lease protocol](doc/score/worker-hot-acquire-lease-protocol.md)
defines the two execution operations and their fences.
