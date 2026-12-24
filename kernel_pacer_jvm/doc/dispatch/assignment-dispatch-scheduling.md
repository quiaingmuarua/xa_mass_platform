# Assignment-Dispatch Scheduling

Status: active Java Kernel Dispatch Convergence contract.

Detailed owners: [Initialization](task-initialization-policy.md),
[Task Dispatch](task-dispatch-pacer.md), [Matching](../../../worker_matching_jvm/README.md),
[Worker protocol](../../../kernel_jvm/doc/score/worker-hot-acquire-lease-protocol.md)
and [Delivery](../../../doc/kernel/worker-delivery-dispatch.md).

## Managed service refill

Server may enroll one service with an exact Group, shared declaration and
protected attribution constraints. Before Group aggregation, Refill captures
one plan for the round. Only a matching service-owned PARK_WHEN_IDLE descriptor
with its original single empty-target declaration qualifies. A rotating pair
contributes once. An enabled plan substitutes up to 100 validated declarations.
Otherwise the original declaration applies. Other Tasks still contribute their
own demand, including a higher count for the same target.

After a successful deficit observation the process records the observed
revision, time, service presence and competing declarations for that scope.
An empty round contributes nothing. A saved change can miss an already started
round. Inspection never starts a round. The snapshot is bounded by the existing
Main root and declaration limits and carries no Worker data.

This changes demand selection only. It preserves Task descriptors, eligibility
queries, candidate generation, Group and page rotation, scan budgets, opaque
fences, recycling and exact execution claims. A deficit of one can request
only one row even in a heterogeneous Group. No discovery deadline is implied.

## Authority

Main supplies complete bounded Group roots and immutable NORMAL Task descriptors
to fixed single-flight Producers. Task supply declarations name Pools; Item queries
independently name functions. Items never generate refill demand. Pacer forwards
opaque queries and scores without interpreting facts, indexes or coordinates.
`B` is the instance `xa.mass.kernel-pacer.assignment-batch-limit`: default 100,
range 1..1000, admitted by the public runtime assembly before resource creation.

Matching normalizes declarations and merges equivalent targets using MAX.
`observeRefillDeficits` returns positive Group shortage counts in an immutable Map;
observations do not advance target pages or reserve inventory. Matching owns the
count interpretation; Pacer uses it only to bound candidate supply. Actual refill
attempts retain Pool/target rotation. Country uses its complete
bounded target set; other policies retain bounded target pages. Server admission
has no inventory observation or maintenance authority.

Target counts are shortage watermarks. Inventory 200 against target 100 needs
no new supply; inventory 80 requests at most 20 raw candidates this round.
Matching qualifies supplied candidates against selected predicates without
truncating at the watermark. Batch budgets and actual Pool capacity still apply;
this does not permit copying generations already admitted to another Pool.

## Candidate Generation Boundary

**Refill candidateizes due ordinary HOT without changing its time. Assignment
alone establishes a future execution lease.** Matching receives only successful
candidate fences as Map<workerId, Long>, not held-lease DTOs or deadlines.

The 50ms completion-relative Refill Producer operates over Main's bounded Group
roots. Its Tasks are NORMAL RUNNING Tasks below idle park, independent of due
time, so every running Task's declarations take part in each round. A candidate
Matching rejects stays at mark=1 until aged recycling; a declaration missing from
a round would strand that Task's Workers for the recycle age. The steps are:

1. Observe a bounded old mark=1 head in each selected Group and exact-recycle it
   to mark=0 at the Owner clock's current slot, even when there is no Pool shortage.
2. For Groups needing supply, observe at most
   `min(B, observed deficit, remaining round budget)` raw rows from the due mark=0
   head at Assignment's optional floor, then
   exact-candidateize before qualification.
3. Supply only returned TRANSITIONED new fences to Matching once. Each admitted
   identity is removed before the next Pool receives the remaining batch.

Candidate supply uses `min(B, observed Group deficit, remaining round budget)`
raw rows and charges that requested count against 1000 per round. Empty reads,
corruption and qualification rejection do not refund rows or trigger substitute
scans. Zero shortage performs no ordinary observation/candidateization. Recycling
retains 100 per Group and 1000 per round. Supply and recycling each rotate their
bounded Group roots with an independent last-attempt hint, so unequal budgets
cannot skip the other operation's next Group. Both hints are process-local,
cleared when their Group leaves the roots, and advance before fallible work.
Each Group receives at most one batch of each operation per round.
The observation stage records the requested raw-row limit. No Worker offset,
extra thread, supplementary scan or durable cursor is introduced.
Recycling and refill honor the same optional floor. DEFAULT retains no Assignment
scan floor. On each Pacer start the recycle budget stays zero until the
single-flight Network Evidence lane observes an empty read with no batch in
flight, or its existing evidence validity window expires (30 seconds). This
includes the interval between dequeuing a previous deployment's disconnect
and applying its polarity change. Recycling during that interval can advance
the HOT time past the disconnect and leave a removed Worker eligible.
Ordinary candidateization preserves time and remains available, as do Task
dispatch and execution. The signal uses the existing consumer and creates no
extra reads. Loss, failure or expiry of evidence still uses normal recovery.

Runtime Boundary keeps a fixed 1-second candidate age without reading
Group statistics. Production and Scenario Lab use a 30-second ceiling. With a
positive Matching deficit, the Group's ordinary recycle age in milliseconds is
`clamp(activeHot × 5, 1000, 30000)`. Without a shortage the ceiling applies,
so satisfied inventory avoids unnecessary turnover. The cutoff covers the
Group's entire candidate lane, including resident stock for other targets.

Only Groups visited by the recycle rotation with a positive deficit sample
`summarizeGroupStates`. Each read is one Redis read-only script on the Group
score key. The HOT count includes both marks and future execution holds, and
excludes paused, recovery and cold identities. It estimates scheduling scale,
not idle capacity. Each SchedulerRun caches the computed age for five seconds
of monotonic time per continuously present Group. A failed sample keeps the last
age (initially 30 seconds) for another five seconds. Removing a Group from the
refill roots drops its sample. No timer, Worker scan or Item read is involved.

This age is distinct from Pool TTL and Serviceability HOT staleness.
Age uses the retained HOT time. A long-idle Worker can be recycled one round
after admission. [Advancing that time](../../../kernel_jvm/doc/score/worker-score-band-scheduling.md#candidate-generation-and-execution)
would supersede pending network evidence.

For ordinary and short recycling, Pacer sends Matching at most one Group batch of
**input** fences whose exact recycle returned TRANSITIONED with a changed score.
No notification follows an ambiguous or stale outcome. Local cleanup failure
does not undo a committed recycle, fail the short hints again or block supply.
The earlier deficit snapshot stands until the next round. TTL bounds surviving
stock and exact acquisition rejects a concurrent stale take. Neither path retries
the batch or reads Worker state back.

Both heads count raw rows, including corruption, against their budgets. Successful
candidateize moves a member to another mark band. Recycling advances generation,
so an old head cannot immediately repeat the same aged cycle. No match, capacity
refusal, qualification exception, lost response or process exit leaves no rollback
or replay; normal age-based recycling remains the recovery path while Main supplies the
Group. Old stock independently expires. Initial/closed/parked Tasks do not create
new demand, and a Task stop does not cancel an already admitted refill call.

## Full Candidate Recycling

Matching's immutable `RefillOutcome` separates actual admissions from capacity
deferrals that entered no Pool. Pacer records the latter with the original opaque
fence, Group and a monotonic deadline 10 seconds after receipt. It never interprets
business eligibility, app, country or lease time. This is a lossy acceleration of
ordinary aging. A shortage may end before the hint is due, so the 10-second
hint remains independent of the sampled age. If ordinary recycling wins first,
the original hint cannot change the newer generation.
The 1-second Runtime Boundary preset uses ordinary recycling only.

`SchedulerRun` owns one `CandidateRecycleHints` structure, with at most 1,000
identities per Group and 10,000 per run. A repeated fence keeps its deadline; a
new fence replaces the prior generation and goes to the Group tail. Full buffers
drop new hints. The existing single-flight refill Producer drains ordered due
heads; the next supply-root observation removes inactive Groups, including empty
roots. A new run inherits no hints. There is no timer, extra thread, background
scan, persistent key or Worker-by-partition state.

Both recycle paths share the existing 100-per-Group / 1,000-per-round budget and
Group rotation. At most 50 due hints use a Group's allowance; the remainder reads
ordinary aged candidates, preserving at least 50 ordinary raw slots. Merge the
two Maps and perform one existing exact recycle, preferring the ordinary observed
fence for overlaps. Due hints are removed on attempt, including stale outcomes
and failure. A successful recycle returns the identity to ordinary supply; it
does not replay a candidate or bypass the positive-deficit supply rule. Recycling
continues for current roots even with no observed shortage.

Default-off `xa.mass.CandidateRecycle` JFR records run-cumulative accepted,
dropped, attempted, recycled, stale, failed and retired counts plus pending/peak
gauges. `xa.mass.TaskDispatch` records `RECYCLE_OBSERVATION` and
`CANDIDATE_RECYCLE` alongside existing supply stages. These contain no Worker
identity or content, and diagnostic failure never changes scheduling.

## Candidate Selection

```text
NORMAL descriptors -> Group declarations and deficits
  -> old candidate recycle; due ordinary HOT -> exact candidateize
  -> Matching current qualification -> per-Pool local inventory
Item messageId/query -> fixed Matching function -> Pool take or direct lookup
  -> current Endpoint/Group -> execution acquisition -> exact Item claim
```

One supplied generation enters at most one Pool. Rejected identities can proceed
to later Pools; accepted identities cannot. Pool TTL begins at actual admission
and lasts 60 seconds. Duplicate Worker/fence offers do not extend TTL. Later
Pool demand waits for newly candidateized generations rather than copying stock.
Offers are independent immutable occurrences. On a newly qualified same-Worker
offer in the same TARGET bucket, [Matching](../../../worker_matching_jvm/README.md#inventory-and-refill-bounds)
discards superseded local occurrences before testing the updated watermark.
Pool capacity and admission-time TTL remain independent.
Catalog admits at most 1000 supplied candidates, then counts actual
admissions against that supplied collection. Internal maintenance has no second
fixed candidate-count ceiling. It retains Pool rotation and
partial successes if a later policy throws. There is no all-Pool fill guarantee.

Pool take removes entries before address lookup and claim. TTL only limits take;
a taken candidate has no extra expiry beyond Owner exact/due conditions. Old local
selection references cannot consume a replacement. Any needs explicit enablement
and declared supply. Direct Identity/Phone functions need no stock and generate
identity hints without creating supply or discovering replacement Pool candidates.

Dispatch checks at most the configured `B` Items per Task (default 100, 1..1000) and its bounded publication ordering hint:
unserved Tasks first, then least recently served. Matching validates the whole
request before consumption, groups equivalent selections and returns messageId
associations in original order. Later duplicate Workers or missing/wrong-Group
addresses are filtered only from their associated Item. Pacer never redistributes
another Item's candidate, restores stock or takes a replacement. Later failures
retain earlier consumption. Rare predicates may wait under bounded supply.

## Assignment Closure

At one sampled round time Dispatch adds the Group's [fixed execution lease](../application-assembly.md#production-configuration)
(default five seconds) using the existing Task descriptor. That absolute deadline goes to
Worker acquisition, Item claim and Command delivery together. The Item TTL controls admission
to a new attempt. An observed terminal can release the exact Worker early. Missing evidence,
including a cancelled consumer whose Command could not be delivered, leaves recovery to expiry.

Only package-private TaskAssignmentDispatcher creates claimed Commands:

```text
nonzero expected fence -> acquireObservedHotScoreLeases
identity hint          -> acquireCurrentHotScoreLeases
  -> returned execution fence -> exact ACTIVE Item claim
  -> best-effort worker.assigned notification, grouped by Item eventCode
  -> ResultContext -> Adapter-partitioned Worker mailbox
```

Both acquisition paths require strictly past HOT with either mark and a requested
future deadline. They atomically write mark=0 and the execution deadline. They
cannot preempt a current/future hold. Only TRANSITIONED with a returned score
permits claim. A strict failure never downgrades to an identity hint. No zero
sentinel reaches Kernel; it has a separate identity-only operation.

Each nonempty partition is one bounded Owner call, split according to its existing
capacity. An exception after an earlier commit leaves execution holds to expire,
without Item claim, rollback or retries. ResultContext carries the new execution
fence, never the candidate generation. Pool and Direct acquisition race
for one execution slot; stale copies cannot claim or release the winner's hold.

Properties invalidation atomically advances past HOT time and clears candidate
mark, making it observable by ordinary Refill after the current slot passes.
Past non-cold RECOVERY retains mark when advancing; both retain polarity.
Execution-first ordering preserves the future hold. Network evidence also retains
current/future time and mark. An accepted past polarity change advances generation
and clears mark; ordinary same-polarity evidence leaves the coordinate unchanged.
CONNECTED can additionally activate a below-floor past coordinate, provided the
evidence reaches the startup floor. Reconnect can therefore return a consumed
candidate to ordinary Refill without waiting for aged recycling.
Task Dispatch independently records exhausted/expired failure before terminal Item
movement. Result content, Item finality and Worker release keep separate commits.

Allocation observations contain only Workers with both transitions confirmed.
The source samples wall-clock milliseconds immediately after the claim response;
event batches retain their first-appearance order and original Worker association.
The immutable Worker list has no separate notification-size contract. A selected
candidate or execution lease alone does not produce an observation. Command
encoding/publication failures do not retract one, and a later successful allocation
attempt produces another. This is an observation of the allocation boundary, not
proof of Handler execution or delivery. Sink failures do not alter the closure's
publication count or trigger retry, compensation or Result activity.

## Failure Semantics

| Failure | Result |
| --- | --- |
| Invalid selector | Rejected before the corresponding consumption/mutation |
| Head read failure | Existing Producer backoff |
| Candidate CAS lost | No Matching offer |
| Qualification/capacity/return loss | No compensation; committed generations age into recycle |
| Properties or competing assignment changes fence | Stale strict acquisition, no fallback |
| TTL expires before take | Inventory removed locally |
| Claim/publication fails | Execution hold expires independently |
| Restart | Local stock lost; retained generations recover through bounded recycling |

There is no facts/Score transaction, reliable SYSTEM replay, global Worker scan,
allocator or rule-change sweep. Refill alone supplies no network evidence. An
actual delivery remains necessary for the existing delivery-evidence recovery path;
periodic Probe remains governed by its preset and bounded Serviceability policy.

### Serviceability And Verification Scope

Focused Pacer tests prove bounded attempts, independent budgets and no fallback.
Redis Owner proof establishes time/exact fences and four 100/100/50 head-progress
cases. Matching proof covers independent TTL, single-Pool admission and replacement.
Direct acquisition leaves cached Pool entries untouched; their old fences fail
Kernel exact acquisition, with no Pool notification or invalidation callback.
Runtime Boundary retains execution, Binding and delivery witnesses. System lanes
keep their existing thresholds and nonclaims; see [TESTING](../../../TESTING.md)
and [mainline proof pointers](../../../doc/kernel/scheduling-overview.md#production-and-proof-pointers).
