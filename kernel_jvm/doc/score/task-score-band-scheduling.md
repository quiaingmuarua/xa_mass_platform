# Task Score-Band Scheduling

Status: current Java production Task Score Owner contract.

## Lifecycle

Task score has two positive lifecycle bands and one terminal region:

```text
PRE_REVIEW
  -> approve
RUNNING_VISIBLE / INITIAL
  -> due ACTIVE Item observed
RUNNING_VISIBLE / NORMAL
  -> explicit close or idle close
TERMINAL
```

`INITIAL` is not a band. It is one fixed time slot inside RUNNING used
only for the first start-condition check.

## Encoding

Positive scores use:

```text
score = tag * TAG_FACTOR + timeSlot * SUFFIX_FACTOR + suffix
```

Current tags and fixed coordinates are:

```text
RUNNING_VISIBLE = 1
PRE_REVIEW      = 2
TERMINAL        = -terminatedAtMillis (first successful close, Owner clock)

INITIAL_TIME_SLOT      = 100
INITIAL_TIME_MILLIS    = 10_000
NORMAL_TIME_SLOT_MIN   = 101
NORMAL_TIME_MIN_MILLIS = 10_100
```

Score encoding, Redis range construction, and complete-score comparison stay
inside `TaskScoreBandCore`. Pacer code receives opaque score observations.

## INITIAL Coordinate

Approve writes:

```text
timeSlot = INITIAL_TIME_SLOT
suffix   = MAX_SUFFIX - priority
```

Priority remains `0..99`; smaller values are higher priority. INITIAL reads
the exact slot in descending score order, so priority `0` with suffix `99` is
more likely to be observed before priority `99` with suffix `0`. Tasks with the
same priority have the same score and no FIFO or relative-order promise.

The fixed slot is a phase coordinate, not a Unix timestamp, deadline, approval
time, or process-start time. The suffix is only INITIAL-local priority. Both
remain stable across Kernel restarts.

## NORMAL Coordinate

An INITIAL Task is promoted only when it has a due ACTIVE Item. Promotion uses
the Owner clock and writes:

```text
band   = RUNNING_VISIBLE
time   = max(nowAligned, NORMAL_TIME_MIN_MILLIS)
suffix = 0
```

Scheduling reads one descending range from the latest due RUNNING score down
to zero. It returns only the ordered `taskId -> opaque score` map; it does not
decode a `TaskScoreState`. A separate Score Owner operation filters the exact
INITIAL subset. The Pacer obtains NORMAL identities by removing that subset and
never compares, decodes, calculates, or logs the scores.

The scan accepts `0..100` and never mutates Score. Malformed non-integral
members are skipped without a compensating second read, so a page may contain
fewer than the requested limit. With valid Owner data, due NORMAL scores appear
newest first, followed by the fixed INITIAL slot ordered by priority suffix.

`observe_running_tasks_ascending(limit)` is a separate bounded root observation
for Worker Serviceability. It reads RUNNING scores in ascending order from the
fixed INITIAL slot through the private idle park, independent of due time, and
excludes PAUSE, PRE_REVIEW and terminal scores. It accepts `1..100`, never
mutates Score and returns the same opaque ordered map. Malformed rows count
against the limit and are skipped without a replacement read. It is not an
Assignment source and grants no claim on the Tasks it observes.

`observe_normal_running_tasks_ascending(limit)` is the bounded Refill root
observation. It reads RUNNING scores in ascending order from the first NORMAL
slot up to, but excluding, the private idle park, independent of due time: it
includes Tasks Dispatch just rewrote into the current slot and future
coordinates, and excludes INITIAL, idle park, PAUSE, PRE_REVIEW and terminal
scores. It accepts `1..100`, is one ZRANGEBYSCORE, never mutates Score, and
skips malformed rows against the limit without a replacement read. It grants no
claim on the Tasks it observes.

## Owner Surface

Read operations:

```python
get_score_states(task_ids)
preview_score_states(limit)
count_running_tasks()
acquire_scheduling_tasks(limit)
filter_initial_task_scores(observed_task_scores)
observe_running_tasks_ascending(limit)
observe_normal_running_tasks_ascending(limit)
```

Lifecycle operations:

```python
initialize_score(task_id, suffix, lease_duration_millis)
start_observed_pre_review_task(
    task_id,
    observed_pre_review_score,
    priority,
)
promote_observed_initial_tasks(observed_initial_scores_by_task_id)
close_score(task_id)
close_observed_score(task_id, observed_score)
retire_parked_rpc(task_id, observed_score)
```

RUNNING pacing operations:

```python
rewrite_same_band_time_millis(task_id, expected_band, target_time_millis)
park_observed_idle_task(task_id, observed_score)
try_release_idle_park(task_id)
release_observed_score_hold(task_id, observed_hold_score)
```

There is no generic cross-band rewrite or arbitrary band scan. Lifecycle
transitions use narrow owner operations with exact observed-score fences.
RUNNING pacing and idle park reject INITIAL coordinates, so only the exact
initialization operation can enter NORMAL.

## Create And Approve

Task creation remains score-first:

```text
initialize a short PRE_REVIEW lease
-> create-only Descriptor fields
-> exact release of the creation lease
```

Approve first performs a read-only soft-limit precheck:

```text
count_running_tasks()
-> count >= 100: return the existing retryable approval result
-> count < 100: continue
```

The count covers INITIAL, NORMAL due scores, future holds, pause, and idle
park. It is a policy observation rather than a reservation or capacity fence.
Only terminal close removes a Task from that count.

Approval then calls `start_observed_pre_review_task`. Its same-key Lua requires
the complete stored score to equal the observed PRE_REVIEW score and writes the
fixed RUNNING INITIAL slot with the Owner-derived priority suffix. It does not
count other Tasks. Concurrent approvals that observed a count below 100 may
all succeed, so RUNNING may
temporarily exceed the soft limit. This is accepted drift, not a scheduling
safety violation.

## Initialization

Task Initialization receives only the Score Owner-filtered INITIAL map:

```text
TaskInitializationPolicy.initialize(initial taskId -> opaque score)
-> one bounded hasDueActiveItems(all task ids)
-> keep due ids with their original opaque score
-> one promoteObservedInitialTasks(exact scores of ready subset)
-> not ready: keep the fixed INITIAL slot and priority suffix
```

The batch promotion chooses one NORMAL coordinate from the Owner clock before its
single batch Lua. Java validates that every observed score lies in the fixed
INITIAL range before calling the encoding-blind exact CAS batch script, returning
`INVALID` immediately for out-of-range observations without Redis access. Each
Task still has an independent exact-score result.
There is no Task admission SPI, System admission policy, capacity reservation,
or priority recheck. A Task without a due Item is rediscovered on a later
joint scheduling scan.

`RedisTaskScoreBandCore` prepares every coordinate, range bound and target in
Java and calls two fixed encoding-blind write scripts (exact CAS batch for
observed transitions; interval rewrite for `closeScore`, `tryReleaseIdlePark`
and same-band `rewriteSameBandTimeMillis`, where Java supplies `SUFFIX_FACTOR`
when preserving a stored suffix) plus the package-shared keyset page script for
terminal and parked maintenance reads. No script decodes bands or reads Redis `TIME`.

## Dispatch And Idle Lifecycle

Only NORMAL observations enter ordinary scheduling. When Task dispatch finds
no claimable Item, it checks the complete ACTIVE Item band:

```text
ACTIVE exists
  -> normal same-band pacing

no ACTIVE + CLOSE_WHEN_IDLE
  -> exact observed-score terminal close

no ACTIVE + PARK_WHEN_IDLE
  -> exact move to the private idle park
  -> one ACTIVE post-check
  -> exact park release if append raced with park
```

Idle park remains RUNNING at `MAX_TIME_SLOT - 1` with the maximum theoretical
suffix. Pause remains RUNNING at `MAX_TIME_SLOT`. Both stay outside due scans
but both consume a RUNNING seat until explicit close.

Task Call submission remains:

```text
tryReleaseIdlePark
-> appendItems
-> tryReleaseIdlePark
```

INITIAL lies below the private park coordinate, so both release calls are
owner no-ops for an INITIAL Task. Its new Item is discovered by Initialization.

## Terminal Retention Observation

For a drained service RPC Task, `retireParkedRpc` accepts only the observed
idle park. A bounded same-Task Lua transition confirms the exact park, OPEN
RPC descriptor and zero ACTIVE Items using the Item Score Owner's range.
It marks the descriptor `rpcRetired=1` and sets the terminal Score from
the Task Score Owner clock. A changed Score or an ACTIVE Item defers retirement.
The marker fences delayed input and initialization, including an initializer
arriving after the caller lost confirmation of a batch. The ordinary close,
park, pause and Result paths retain their existing semantics.

`closeScore` and `closeObservedScore` construct the terminal value from the injected
Owner clock. Repeated closure preserves the first value. `TaskScoreState.terminatedAtMillis()`
exposes that fact without repurposing the positive band's scheduling time. The old
constant -1 is not valid persisted terminal data; use a fresh scope.

`scanTerminalTasks(cutoffMillis, cursor, limit)` is a separate maintenance read,
with a 1..1000 row budget. It keyset-pages the existing Score ZSET by `(score, taskId)`;
the opaque cursor remains usable after deletion of the previous page, including
same-time Tasks. A bounded Lua locates the insertion rank and returns one page.
Corrupt rows consume budget and are skipped without blocking later identities.
This is not a new terminal queue, scheduling root or public list pagination.
The caller checks finite disposition and applies retention policy. Task Score is
kept until all Task resources, application associations and archive files are removed.

## Parked RPC Maintenance Observation

`scanParkedTasks(cursor, limit)` reads the private idle-park coordinate in
bounded pages of 1..1000 rows. `TaskScoreState.isIdleParked()` interprets that
coordinate inside this Owner; callers do not reconstruct it. Its opaque
`(score, taskId)` keyset remains valid after a cursor member is removed and
across more than one page of equal Scores. Skipped corrupt rows still count in
`scannedCount`.

The page is an observation, not a reservation or a new scheduling root. Server
checks raw RPC ownership, OPEN data and current parked status before each
bounded Item reclamation. This maintenance does not mutate Task Score, close
the Task or change its existing append/unpark lifecycle.

## Runtime Preview

`preview_score_states(1..1000)` performs one descending ZSET read. It is a
bounded operational window, not pagination or full inventory. Server projects
an INITIAL score as `running-initial` and does not expose its fixed slot
as a timestamp. NORMAL RUNNING keeps the existing `running_visible` view.

## Failure And Concurrency

- Exact INITIAL start or promotion loses with `STALE` after pause, close, a
  newer transition, or any score drift.
- A soft-limit rejection leaves PRE_REVIEW unchanged and is safe to retry;
  concurrent approval or close may make the observed count immediately stale.
- Initialization observations may become stale before execution; exact CAS
  discards them without repair writes.
- Terminal scores never reopen.
- Scheduling commits remain independent. Finite retention is the named exception:
  its resource transaction exact-compares the observed terminal Score while
  changing the Task data fence, and removes the descriptor with the final Score.
- Existing ADMISSION data is not decoded or migrated. Deployment must clear
  old Task score data before enabling this contract.

## Writer Matrix

| Owner | Allowed Task score write |
| --- | --- |
| Task creation | initialize and exact-release PRE_REVIEW lease |
| Task approval | RUNNING soft-limit read, then exact PRE_REVIEW to INITIAL |
| Task initialization | exact INITIAL to NORMAL |
| Task dispatch | NORMAL pacing, exact idle park, or exact idle close |
| Task Call submission | idempotent private-park release before/after append |
| Explicit lifecycle command | close any positive score |
| Allocation, serviceability, result, transport | none |

## Guardrails

- Do not restore an ADMISSION band or generic cross-band rewrite.
- Do not interpret the fixed INITIAL slot as wall-clock evidence or its suffix
  as a general RUNNING lane.
- Do not admit INITIAL Tasks into Refill or Task Dispatch. Serviceability may
  derive Groups from INITIAL through idle-parked RUNNING roots without claiming
  or dispatching those Tasks.
- Do not treat the RUNNING soft-limit read as a reservation or hard invariant.
- Do not move TaskItem retry or Worker lease truth into Task score.
