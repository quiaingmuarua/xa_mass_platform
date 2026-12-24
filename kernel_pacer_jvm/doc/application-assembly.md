# Kernel Application Assembly

Status: active Kernel application and production lifecycle contract.

## Production Assembly

```text
Java Server
  -> KernelPacerAssembly                 Spring lifecycle adapter
     -> KernelPacerRuntime               kernel_pacer_jvm
        -> ResultConvergenceApplication
           -> TASK_SUCCESS virtual batches
           -> TASK_FAILURE virtual batches
           -> NETWORK_EVIDENCE virtual batch             every preset
           -> TASK_OBSERVATION virtual batches           every preset
        -> DispatchConvergenceRuntime
           -> DispatchMainScheduler fixed input planning
              -> due Task Score scan and INITIAL subset filter
              -> due-independent NORMAL RUNNING refill roots
              -> due-independent RUNNING Serviceability roots
              -> TASK_INITIALIZATION resource producer
              -> ELIGIBILITY_REFILL resource producer
              -> TASK_DISPATCH resource producer
              -> WORKER_SERVICEABILITY resource producer
```

## Production Configuration

Spring binds the finite lifecycle envelope, instance assignment ceiling and fixed Group lease durations.

```yaml
xa.mass.kernel-pacer:
  enabled: true
  preset: DEFAULT
  shutdown-timeout: 5s
  assignment-batch-limit: 100
  execution-lease-by-group: {}
```

`kernel_pacer_jvm` owns the checked presets and interprets all policy values.
Server passes the selected preset, assignment ceiling and immutable Group lease map to
`KernelPacerRuntime.assemble(...)`; Pacer validates the ceiling in `1..1000`
and interprets it as described under [Dispatch Convergence](#dispatch-convergence).
Server does not inspect lane policy. Internal lane intervals and capacities
remain preset-owned, with no production Pacer JSON, dynamic lane registry or
per-field Server override for those policies.

The optional `execution-lease-by-group` maps exact Worker Group IDs to positive whole-millisecond
durations such as `60s`. Dispatch validates these at assembly. Unlisted Groups keep five
seconds. This setting changes the lost-evidence recovery delay for **every** Task using the
Group. It does not change RPC waiting, Item expiry or the shutdown timeout.

Every preset consumes Network Evidence. Runtime samples one immutable millisecond
activation floor and supplies it to the event Mechanism for bounded CONNECTED
activation. HOT-probing presets also use that value for refill and candidate
recycling. DEFAULT runs RECOVERY-only Serviceability rechecks, with no Assignment
scan floor and no HOT Probe.
Score Owner alone aligns time. The floor is not stored in Redis or exposed by an
API, and restart of the same Runtime loops does not resample it.

Network evidence uses the existing bounded Score operation. Past polarity changes
advance generation and clear candidate mark; same-polarity normal observations,
including Polling, leave it alone. Below-floor HOT activation is the exception.
Current/future holds retain their exact absolute coordinate. Reconnected due HOT
can re-enter ordinary Refill without waiting for aged candidate recycling; no Pool
compensation, new Producer or additional clock sampling is introduced.

## Mechanical Owners

Pacer uses `WorkerMatching` to observe shortages, supply candidate fences, discard
confirmed recycled generations and take query results. Its Catalog
delegates supply organization and both local cursors to `PoolRefillCoordinator`.
Server-only Properties reads/writes use the separate `WorkerProperties` port.
Both interfaces are assembled under one MatchingComposition lifetime; this split
does not change Pacer Producers, Group rotation or Score operations.

The assembly also requires a standard `BiFunction<String, Map<String, Long>, Set<String>>`
for network evidence filtering. Server passes MatchingComposition's timestamp
resource method reference. The network Policy validates age, Binding and Endpoint
before calling it, then sends explicit Group/Worker-time Maps to Kernel events.
Pacer imports no Matching implementation; Server selects the resource without
performing filtering or scheduling. Timestamp persistence and Score transitions
are independent. Filter exceptions are diagnosed and fail open without retry;
Score failures never roll back the filter. The
[Serviceability Policy](dispatch/worker-serviceability-scheduling.md#evidence-forms)
defines this best-effort boundary.

`KernelPacerRuntime.assemble` also accepts one non-blocking
`Consumer<KernelPacerRuntime.WorkerObservation>`. The nested immutable record
contains only Group, Worker IDs, source time, message event name and observation
event name. It is a passive best-effort notification, not a mechanical event or
an acknowledgement. Assemblies without consumers pass an explicit no-op.
Assignment emits `worker.assigned` after confirmed execution acquisition and
exact Item claim, before Command encoding/publication. Batches share Group and
message event; Pacer forwards exact `TaskItem.eventCode` strings without business
interpretation. `TaskResultBatchPolicy` also emits `worker.execution.succeeded`
and `worker.execution.failed` only for Workers whose active lease actually
transitioned when released in Result Convergence (preventing duplicate or stale
redeliveries from double-counting), forwarding the optional `messageEventName`
recorded in `ResultContextCodec` (or `""` for legacy in-flight messages lacking
the field). Ordinary sink exceptions cannot prevent publication or Result
Convergence. This adds no Pacer thread, queue, deduplication, replay or new
Kernel operation.
The [Server consumer](../../server_jvm/README.md#worker-allocation-observations)
owns asynchronous delivery and any downstream projection.

`assemble` also accepts one non-blocking
`Consumer<KernelPacerRuntime.ResultObservation>`: Task ID and message IDs only.
The TASK SUCCESS policy emits it after `onItemsSucceeded` stores a Task's Results;
Dispatch emits it after storing Dispatch-terminal failure markers. It carries no
Result content, is not Result truth and may be lost; sink exceptions are ignored
and never change Result handling, Worker release or Dispatch. It adds no Pacer
thread, queue, retry or Kernel operation. The Server wakes in-process
[`items:call` waiters](../../server_jvm/README.md) with it; they still complete
only from a stored-Result read, so remote instances or lost notices keep the probe
interval.

`KernelPacerRuntime.setMetricsSink(...)` accepts an optional pure-JDK
`KernelPacerRuntime.MetricsSink` (defaulting to `MetricsSink.NOOP`). It emits
only coarse batch summaries at Dispatch Producer round completion and Result Lane
batch or consume-failure boundaries, using fixed Producer/Lane names and numeric
counts/durations without Task, Item or Worker identities. Sink exceptions are
ignored and never affect scheduling, claiming or Result handling. It introduces
no telemetry library dependency, thread, queue or Redis operation into
`kernel_pacer_jvm`; Server attaches it during startup in `assembly.metrics`.

The finite Java caller closure is:

```text
TaskRuntime / TaskResourceCatalog
TaskScoreBandCore / TaskItemScoreBandCore
WorkerResourceCatalog / WorkerScoreCore
TaskItemResultEvents / WorkerExecutionResultEvents / WorkerServiceabilityEvents
TaskInitializationPolicy
TaskAssignmentDispatcher / TaskIdleSettlement
WorkerMatching
WorkerCommandRuntime / TaskEvidenceRuntime
WorkerServiceabilityRuntime
```

Main supplies distinct bounded Task roots for Dispatch, Refill and
Serviceability as defined below. It passes complete immutable descriptors where
needed and derives Serviceability Groups from its own RUNNING root observation.
Refill groups Task supply declarations, asks Matching for Group shortage hints, and passes explicit
Group/Pool targets with each candidateized Group batch. Matching removes admitted
identities before offering the remainder to the next Pool. Dispatch calls Matching with the
Task's Group and messageId-to-WorkerQuery Maps, receiving messageId-to-WorkerCandidate
Maps. Each Item names its own function; candidates carry strict fences or identity
hints. Only Matching normalizes and groups queries;
Pacer keeps correlation and mechanical checks. No executable view or refill closure crosses the port.
Property HASHes retain the last Writer for each exact value independently of Pool
stock. Direct functions use the lookup interface; no index rebuild runs at startup.
Candidate inventory
is replenished from Task-declared targets without inspecting Items.
Messages Tasks declare `messaging` supply and consume Pool candidates through
`worker.messaging.available`, optionally restricting the sender country.
An Item admitted with an enabled direct Phone query instead supplies an identity
hint for current execution acquisition. Pacer interprets neither phone numbers
nor business qualification.

The module direction remains:

```text
server_jvm -> kernel_pacer_jvm -> kernel_jvm
```

- `kernel_jvm` owns mechanical contracts, Redis providers, finite cross-owner
  Mechanisms, bounded query ports, and codecs.
- `kernel_pacer_jvm` owns Main Scheduler input planning, Resource Producer
  policy, presets, and finite thread lifecycle.
- `server_jvm` owns Owner assembly, Spring lifecycle delegation, and Health.

## Dispatch Convergence

`DispatchMainScheduler` plans three bounded Task observations when their
Producers are eligible:

| Task observation | Root input | Consumer |
| --- | --- | --- |
| `acquireSchedulingTasks(100)` plus INITIAL filtering | Due RUNNING, split into INITIAL and NORMAL | Initialization and Task Dispatch |
| `observeNormalRunningTasksAscending(100)` | NORMAL RUNNING below idle park, independent of due time | Refill |
| `observeRunningTasksAscending(100)` | RUNNING from INITIAL through idle park, independent of due time | Serviceability |

The due observation returns two projections:

```text
NORMAL projection
  -> newest due RUNNING scores at or above 10,100ms

INITIAL projection
  -> fixed RUNNING slot 10,000ms after all returned NORMAL scores
```

The Score Owner returns one ordered `taskId -> opaque score` map and separately
filters its INITIAL subset. The Main Scheduler treats the remaining identities
as NORMAL, loads their Descriptors once for the due projection, validates identity,
and performs no Task Score point recheck. Initialization needs no Descriptor
wrapper. Refill and Serviceability each reuse those due NORMAL Descriptors and
load the missing identities from their own roots. These values
are round evidence, not locks; every later mutation still uses exact owner
fences.

Inside its single-flight Producer, Task Dispatch reorders the selected batch
using bounded recent-service history: unserved Tasks first, then least recently
served. Successful Command publication advances the hint; no-progress rounds do
not. It has no persistent cursor, additional discovery or capacity reservation.

`DispatchConvergenceRuntime` owns one non-daemon Main Scheduler thread.
`DispatchMainScheduler` owns one virtual thread per non-empty eligible Producer
round. Every Producer is single-flight. The Main Scheduler reads each applicable
Task source at most once per eligible sweep, then supplies each Producer only
its complete root input. A busy Producer skips its source snapshot and retains
no memory hint; unchanged Task score lets a later observation rediscover the
Task.

If an eligible refill Producer receives no NORMAL Task input, it waits for the
next source observation already triggered by another fixed Producer. An empty
page does not consume another full interval: otherwise its deadline can
repeatedly coincide with Task pacing's current-slot gap. This wait stores no Task
or Group input and neither wakes Main nor adds source reads. A non-empty round or
source failure restores the ordinary completion/backoff interval.

Serviceability does not share that due-Task source. When eligible, Main reads its
own bounded root observation, `observeRunningTasksAscending(100)`, which includes
INITIAL, NORMAL and idle-parked RUNNING Tasks regardless of pacing. It reuses the
same round's NORMAL Descriptors and loads only missing ones. Empty roots or a
root failure defer only Serviceability by its ordinary interval.
`DispatchBudgetTest` checks both Serviceability intervals under deliberately
paced clocks.

Task Dispatch checks at most the instance assignment ceiling `B` Items per Task per round.
`xa.mass.kernel-pacer.assignment-batch-limit` defaults to 100 and accepts 1..1000
in every preset; Boot binds `XA_MASS_KERNEL_PACER_ASSIGNMENT_BATCH_LIMIT`.
Server passes the value to the Pacer assembly, which validates it before creating
resources. Internal policies inherit it without repeating configuration admission.
Under DEFAULT, next eligibility is set 50ms after the Main Scheduler processes producer completion;
the interval does not start at dispatch launch. Slow producers remain single-flight
and do not catch up with overlapping rounds. A continuously full single Task is
therefore bounded above by `B / (0.05 + round_seconds)` checked Items/s, before
scan/observation delay and unsuccessful assignments. This is a policy budget,
not a platform QPS guarantee. Group-managed calls share that Task budget.
`DispatchBudgetTest` proves the bounded check and completion-relative scheduling
with controlled execution and time. The completion interval remains preset-owned; only the assignment ceiling is configurable.

The completion interval is not the only eligibility gate. Task Score scheduling
excludes the current 100ms Task Score slot, and Task Dispatch rewrites each visited
claimable Task to the round's start time. With aligned clocks and successful
rewrites, a continuously loaded single Task therefore normally becomes visible
at most once per slot: roughly `10 * B` checked Items/s (1,000 at the default 100-Item
budget), before slower rounds and unavailable Workers reduce progress. The 50ms
completion budget alone does not establish 2,000/s. This composition is observed
in the [2026-09-21 attribution](../../integrations/worker-call-performance/baselines/2026-09-21-task-any-attribution.md);
it is not a global multi-Task capacity limit or a change to Score interpretation
inside Pacer.

Initialization keeps its 100ms interval. Dispatch and refill each use
50ms so candidate availability can be consumed without adding another full
100ms idle interval after a mixed-Task round. The configured Item ceiling, single-flight
Producer, latest-due Item ordering and completion-relative backoff are unchanged;
this is additional checking headroom, not Item fairness or an all-load SLA.

Default-off `xa.mass.TaskDispatch` and `xa.mass.TaskResult` JFR events observe
existing refill/refill-observation/candidateize/round/check/candidate/confirmation-rejection/claim/publish
and Result consume/process/release
calls. Counts describe attempts or batches, not unique completed Items. Owner-local
events add no registry, queue, Redis operation or Score interpretation; sampled
correlation is joined only by the offline [call proof](../../integrations/worker-call-performance/README.md#jfr-diagnostics).
In particular, `WORKER_RELEASE` counts a normally returned Worker event call,
not successful per-Worker Score transitions. The current semantic event discards
the mechanical release statuses; release success cannot be inferred from this
JFR count alone.

The fixed Producers are:

| Producer | Main-planned root input | Responsibility |
| --- | --- | --- |
| TASK_INITIALIZATION | INITIAL RUNNING | one due-Item check and exact batch promotion to NORMAL |
| ELIGIBILITY_REFILL | NORMAL RUNNING Task descriptors below idle park, independent of due time | Group shortage observation, independent aged-candidate recycle, due-head candidateization and Matching admission; no Item read |
| TASK_DISPATCH | NORMAL RUNNING descriptors | consume inventory, acquire execution, Item finality/claim, Command publication, Task pacing/idle lifecycle |
| WORKER_SERVICEABILITY | ordered unique WorkerGroup IDs from ascending RUNNING Tasks, INITIAL through idle park | offer Adapter route probes |

Refill roots come from one bounded `observeNormalRunningTasksAscending` read.
A Task that Dispatch just rewrote into the current Task slot is not due, but it
keeps its supply declarations: otherwise a round driven by another Task's
shortage would candidateize its Workers, Matching would reject them, and they
would stay unusable candidates until aged recycling. Idle-parked Tasks are not
roots, so an idle managed Task does not hold Workers in Pools. Main reuses the
descriptors already read for Dispatch and loads only the missing ones; a failure
of this read or load defers only Refill. Matching performs only
named eligibility calls, with no Task configuration read. Candidate work is not
a prerequisite for dispatch expiry/exhaustion or idle settlement. Refill is
single-flight and targets shared Group/Pool stock. It has no Task-private cache,
queue or additional Task discovery. See [Matching](../../worker_matching_jvm/README.md).

A due Task Source or INITIAL-classification failure defers the eligible
Initialization, Refill and Task Dispatch Producers; Serviceability still uses
its independent root read. Descriptor loading failure for the due projection
defers Refill and Task Dispatch; already formed Initialization input may still
run. Empty input or a Producer
`RuntimeException` defers only that Producer by its own interval. A JVM
`Error`, rejected execution, or unexpected Main Scheduler exit fails Dispatch
Convergence and therefore Kernel readiness.

## Result Convergence

Server supplies execution failure and success target tags (currently 5 and 6)
through `KernelPacerRuntime.assemble`. Dispatch receives the failure tag and the
TaskItem result mechanism receives the success tag. These are application
contract values, not Score Owner business categories; the Score Owner only
validates generic terminal tags 2..9 and monotonic progression.

Result Convergence owns one coordinator and ten shared virtual-batch slots.
Its fixed lanes consume Task EXECUTION_SUCCESS, Task EXECUTION_FAILURE,
Network Evidence, and Task OUTCOME_OBSERVATION in every preset.
`TaskEvidenceRuntime` retains the execution LISTs and adds one observation LIST.
The observation lane follows the existing priorities, with target concurrency 1,
maximum 10, batch size 100 and the shared Task evidence idle backoff. It uses
the same coordinator and global ten-slot capacity.
Weighted-fair targets and maxima remain Kernel-internal policy. Result lanes
and Dispatch Resource Producers do not share queues, lifecycle state, topology,
or executors.

Its policies terminate `DeliveryReport` and JSON interpretation, perform
bounded grouping, and publish finite semantic callbacks. Execution retains
last-wins grouping; observations retain maximum tag/time state and content
independently for each Item. The Runtime
composition point constructs the default TaskItem, Worker execution and Worker
Serviceability event Mechanisms from the supplied mechanical owners. Policies do
not directly store Task results, promote Item scores, release Worker scores,
read Worker scores, or select Serviceability score transitions.

## Lifecycle

Startup is:

```text
Result Convergence
-> Dispatch Convergence
```

On every start Result Convergence reports whether initial network evidence
may still be in flight. [Refill](dispatch/assignment-dispatch-scheduling.md#candidate-generation-boundary)
defers only candidate recycling during this bounded interval. Neither application
waits for the other to start or for an external signal.

Shutdown is strictly reversed. Result Convergence and Dispatch Convergence
share one shutdown deadline. Dispatch shutdown interrupts and joins its Main
Scheduler thread; the Scheduler then interrupts outstanding virtual Producer
tasks. It has no stop queue, latch, or monitoring thread. Startup failure rolls
back every started runtime in reverse order. A required scheduler or worker-loop
death observed by runtime health moves `KernelPacerRuntime` to `FAILED`.

Spring readiness requires the Runtime and Kernel Redis to be UP. Liveness
remains a JVM-process signal. Kernel health exposes:

```text
mode
state
javaResultConvergenceState
javaDispatchConvergenceState
```

It does not expose Redis coordinates, Task batches, policy content, HOT floor,
payloads, or results.

Exactly one Server per Redis scope may enable Kernel Pacers. There is no
distributed leader election.

## Proof Boundary

The Redis Owner lane's
[AssignmentBatchIntegrationTest](../../server_jvm/src/test/java/com/xa/mass/kernel/pacer/dispatch/AssignmentBatchIntegrationTest.java)
exercises 101/1000-Item logical batches across 100-member storage chunks. It
checks qualification through mailbox publication and complete failed-Result/Score
settlement for expired or exhausted batches without widening unrelated inputs.

Runtime Boundary starts one Java Spring context and real Redis, with no
auxiliary Kernel process, and proves:

```text
Task API
-> Java Task owners
-> Dispatch Main Scheduler
-> Java Dispatch Convergence
-> Worker Delivery and execution
-> Java Result Convergence
-> TaskItem finality + result + exact Worker release
-> retained Worker reporter -> later Item observations + latest Result queries
```

Serviceability retains the 1-second production Producer interval and 100-successful-
hold round budget. It reads current HOT heads, falling back to RECOVERY only for an
empty raw HOT result in that Group. Range observations go directly through Binding
validation to the exact write; no Score-state point read is used. Pacer supplies
opaque observed Scores and one fixed batch delay to `deferObservedToRecovery`;
Score Owner writes the next eligible recheck time using its clock before the Probe offer.
HOT and RECOVERY each read two mark ranges; each is bounded
by limit, then merged and truncated to limit raw rows. Deferral keeps one EVAL;
there is no Score-state point read. There are
no per-Group scan cursors or empty-range restart timers. Recheck delay defaults to
15 seconds, independently of the 60-second HOT stale threshold. This delay does
not promise execution at 15 seconds. Recovery has no attempt limit or age cutoff; cold
parking is reserved for excluded Endpoints. No cleanup thread is installed. CONNECTED evidence keeps a
future recheck coordinate and mark. Execution must await strict due eligibility.
Candidate supply uses `min(B, observed Group deficit, remaining round budget)`
raw rows and charges that requested count against 1000 per round. Empty reads,
corruption and qualification rejection do not refund rows or trigger substitute
scans. Zero shortage performs no ordinary observation/candidateization. Recycling
retains 100 per Group and 1000 per round. Supply and recycling each rotate their
bounded Group roots with an independent last-attempt hint, so unequal budgets
cannot skip the other operation's next Group. Both hints are process-local,
cleared when their Group leaves the roots, and advance before fallible work. Matching supplies numeric shortage
hints without reserving stock. Target counts are watermarks: Matching does not
truncate already-supplied qualified candidates at those counts; admission still
honors its batch budget and actual capacity. Production and Scenario Lab use the
[Group shortage age](dispatch/assignment-dispatch-scheduling.md#candidate-generation-boundary)
of 1–30 seconds and keep 30 seconds for satisfied Groups. Runtime Boundary uses
1 second. Pool TTL is independently 60 seconds and checked
when entries are polled. Matching counts resident entries, including duplicates and
old entries not yet reclaimed; these remain shortage hints rather than executable
Worker counts. Capacity pressure can reclaim expired queue heads during the existing
shortage observation. No additional Pacer task or cleanup thread is introduced.
Each Group attempt supplies only the successful new candidateizations, once.
Matching also returns full-deferral IDs after excluding all admissions. The
current SchedulerRun may retain their original fences for fixed 10-second
recycling, bounded to 1,000 per Group and 10,000 per run. Due hints share the
existing recycle budgets with ordinary aging and never reserve stock or drive
Task discovery. Loss and overflow fall back to ordinary recycling. The
[assignment contract](dispatch/assignment-dispatch-scheduling.md#full-candidate-recycling)
owns timing, budget sharing, run isolation and default-off diagnostics.
Remaining shortage does not trigger stock copying, a supplementary scan or replay.
Matching retains Pool/target rotation while each generation enters at most one Pool.
Its composition supplies Pool order and target batching capability; Pacer does
not interpret them. Matching qualifies offered IDs from Facts (Proof uses an
atomic Worker/Platform snapshot), never source-index discovery or substitute IDs.
Direct queries bypass stock; successful execution acquisition sends no notification
to a Pool. Redis ordinary/aged candidate heads remain cursor-free.
The event Mechanism chooses target polarity and minimum activation time for the mechanical
Score operation. Provider construction and close ownership stay unchanged; the
package-private encoding helper has no separate lifecycle or assembly.

Focused Main Scheduler tests prove that Serviceability derives ordered
WorkerGroups from its independent RUNNING roots, including INITIAL and
idle-parked Tasks. Runtime Boundary proves Adapter Evidence convergence through
the Result Application. These remain separate proof claims.

The fixed RefillControl input to KernelPacerRuntime carries one immutable
service selection at a time and the last successful demand observation. See
[service refill](dispatch/assignment-dispatch-scheduling.md#managed-service-refill).
No Server objects or callbacks execute on this path.

## Guardrails

- Keep Task discovery in Main's three bounded Owner observations. Do not add
  Producer-local Task discovery, Candidate demand hints or a pending Batch queue.
  The bounded run-local full-deferral evidence above only accelerates existing
  candidate recycling; it does not supply demand or retain executable Batches.
- Do not add a dynamic Pacer/Producer registry, public policy SPI, reflection,
  ServiceLoader, or fallback owner.
- Do not assemble Pacer subpackage types from Server;
  `KernelPacerRuntime` is the only externally supported Pacer entry. The
  Result and Dispatch lifecycle bridges exist only for internal cross-package
  composition and are guarded against imports outside `kernel_pacer_jvm`.
- Keep the instance assignment ceiling in Pacer and request admission in
  Matching. Internal helpers must not repeat upstream logical size ceilings;
  storage chunks and hard capacity retain their local Owners. Do not create a
  cross-module batch constant or shared limit object.
- Do not decode opaque Score structure outside its owner.
- Do not move candidate selection, Worker lease, Item claim, retry, recovery,
  or Task finality into Server.

## Finite retention boundary

Idle settlement still owns the natural-close decision. TaskScoreBandCore records
the first terminal time; Pacer passes only the exact observation, never a terminal
coordinate. Server separately runs data retention and file maintenance. Frozen
Task data does not stop Result lane consumption or correlated Worker release,
and creates no new Pacer root, result repair queue or execution retry policy.
