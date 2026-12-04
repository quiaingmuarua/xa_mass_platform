# Worker Dynamic Matching

Primary proof: continuous Matching query execution overlaps real Worker Properties
changes, independently observed facts, actual execution on eligible replicas and
graceful Worker Host restart identity retention. This lane is the single cross-process
PR Worker integration guardrail; Convergence Health and Loaded Recovery run in the
nightly stability workflow.

## Process And Evidence Boundaries

Python owns one Runtime Server, one Worker Simulator, one Java Harness, private Lab
files and an exact Redis `test_*` scope. Java imports only the delivery JSON
contract and uses public Runtime and loopback Lab HTTP. It neither imports
implementations nor injects Reports or writes Redis.

The Scenario-only `extension.worker.lab.execution-witness` Handler captures its
actual Group and replica coordinate at Manager construction. An independent
bounded Host journal records entry/completion and the caller's synthetic token.
Tokens correlate to submitted message IDs; they never supply executor identity.
Task Result payload remains opaque. Every observed attempt must have an allowed
actual executor, including duplicate attempts. Every successful submitted token
must also have a completed execution witness. This is not exactly-once execution.

The runner waits for initial facts and identities, audits successful Prepare
traffic and control-file digests, then releases the Harness through private
ready/continue files. These files coordinate the proof only. Harness success is
`pending-runner-audit` until unchanged live Host/Server processes, 900 control
records and zero additional single/batch Prepare requests are independently
confirmed. The access log is unbuffered, unrotated and contains method/path/status
only; rejected Prepare attempts also fail the audit. After the Harness finishes
its assertions and saves evidence, it stops its HTTP clients without waiting for
cancelled reader requests. Client shutdown does not replace the runner audit.

## Fixed World And Workload

The runner supports a parameterized two-group world (`--workers-per-group`, multiples
of 100 in `100..500`, default `500`; `--background-items`, `100..50000`, default `50000`)
preserving identical file proportions (each 100-record file holds 40 stable A, 40 stable B
and 20 mutable targets) and all seven mutation/witness phases:

- **PR high-density fixture** (`--workers-per-group 100 --background-items 5000`):
  200 Workers (40 stable A, 40 stable B, 20 mutable targets, 100 Phone controls),
  180 control records, 3 background Tasks × 5,000 Items + 4 witness Tasks × 20 Items
  (15,080 Items total).
- **Nightly / default full fixture** (`--workers-per-group 500 --background-items 50000`):
  1,000 Workers (200 stable A, 200 stable B, 100 mutable targets, 500 Phone controls),
  900 control records, 3 background Tasks × 50,000 Items + 4 witness Tasks × 100 Items
  (150,400 Items total).

All runs use one WebSocket Adapter, one Manager per Group, `worker.proofPool`,
`worker.proofTarget=yes`, `platform.proofEnabled=yes`, `proof.worker.facts`, explicit
refill targets (`count=100`), `maxRetryTimes=3` and the bounded Host execution journal.

Each Group has five 100-record files. Each String file contains 40 stable A,
40 stable B and 20 mutable targets, retaining same-file isolation controls
throughout the 1,000-Worker world. The Host journal is bounded at 655,360 records,
covering 300,800 normal entry/completion records with duplicate-attempt headroom.
Journal overflow remains explicit: any page reporting `overflowed=true` fails
the proof. Truncated execution evidence cannot establish the executor claim;
the Harness also rejects sequence gaps rather than continuing from partial history.

All Tasks are fully seeded before their approval. The three background Tasks
are approved consecutively and must each show execution and successful Results
before dynamic operations begin. Before every subsequent mutation, an explicitly
observed nonterminal String background Task must retain unfinished work and
have an execution entry observed within ten seconds. A missing Task preview is
not nonterminal evidence. Preconditions fail rather than causing more load or
automatic retries of mutations.

Worker mutations use `POST ...:inputs` on stable Simulator file coordinates;
`properties.update` and `properties.replace` share the Host's actual persistence
and SDK publication path. Platform Properties still use their independent Server API.

## Scenario And Oracles

| Phase | Mutation and independent oracle |
| --- | --- |
| A baseline | Submit target-only B witness; three seconds with no execution or Result while background work runs. |
| A to B | Four Lab writers issue eight `properties.update` rounds over 100 targets, sequential per Worker and at least 500 ms between rounds, without remote observation waits. B witness subsequently succeeds on actual targets. |
| B stable | Submit target-only A witness; require no execution/Result for three seconds and retain it for final recovery. |
| Pool removed | `properties.replace` omits `proofPool` and prior delta fields. Facts observers confirm absence before the fixed target-only, enabled witness is created and succeeds; its query omits the pool condition. |
| Platform disabled | Restore B, change only target Platform Properties to `proofEnabled=no`, submit another B witness and establish a three-second negative window. |
| Platform enabled | Patch only Platform Properties to `yes`; the waiting B witness succeeds. Worker Properties remain unchanged. |
| Return A | Replace target Properties with their A baselines. The waiting A witness succeeds; drain all seven Tasks. |

Each Worker update changes correlated sequence/mirror values and adds a unique delta
key. Adapter and Runtime readers run independently during mutations. Every read
must equal a complete submitted snapshot whose local mutation succeeds; failed
or ambiguous mutation responses fail the entire proof. Mutation I/O failures retain
the same failure code and log only the exception type, without request/response
bodies; diagnostics neither retry mutations nor change the two-second timeout. A burst must overlap
valid reads at both surfaces and new background successful Results. Checkpoints
require all final deltas and exact replacements, unchanged control Properties
and Platform maps, exact live Lab identity/run state and all 1,000 connections.

Adapter, Network and Scheduling observations page caller-known identities in
batches of at most 100. Runtime Preview requests 500 per Group and requires the
exact 500 independently established Lab identities in each response. This fixed
world fits the bounded preview; the API is never used to enumerate an unknown
fleet. A dedicated reader checks both Groups every 200 ms. Bootstrap requires
facts for all 1,000 Workers. Every property checkpoint requires the latest Map
for every changed identity within the same five-second budget. Lab file checks use four
bounded concurrent readers and still verify every Worker record. Result polling
starts only after a Task is approved. Positive witness waits also read their own
at-most-100 pending Result identities directly, so the background reader's large
Task pages cannot delay a witness observation. Both successful Results and completed
execution witnesses must still be observed within the original 60-second window;
a read finishing after the deadline cannot turn a timeout into success. This uses
the existing waiting thread, without another reader thread or changed workload.

Actual executors of witness Items must be among the 100 targets. Stable A/B
Workers cannot execute the opposite background rule, and no execution crosses
Groups. Previously confirmed background executions on mutable Workers may
continue through a change. Runtime Properties do not define an atomic scheduling
cutover. Generation invalidation/execution acquisition ordering remains a Redis Owner proof.

Property checkpoints allow five seconds from the last mutation send to both
observations. Each HTTP request is bounded by two seconds and Adapter Direct
Call waits one second. Only temporary observation transport failures,
429/502/503/504 and Direct Call timeouts permit polling. Eligible witnesses have
60 seconds, dynamic operations 180 seconds, and workload approval through drain
600 seconds. These are fixed CI budgets, not production SLAs. Final acceptance checks both Task terminal projections and the exact submitted successful Result
sets, independently of the execution journal.

After the runner confirms unchanged processes, zero dynamic Prepare traffic and
unchanged control JSONL digests, it performs a **graceful Worker Simulator Host restart**
against the same running Server, Redis scope and `--config` file. All Lab coordinates
must come back `RUNNING` with their exact original `workerId`s and report `connected`
in Runtime network observations while the original Server PID stays alive.

The lane does not claim network-fault recovery, reliable SYSTEM replay, atomic
facts/Score writes, Task fairness, every Worker executing, throughput or soak.

## Run And Safe Evidence

Use Java 21, Python 3.11+ and Redis 7. Install `.github/scripts/requirements.txt`.
Ports 18082/18083/18086 must be free; the runner never attaches to existing
processes. An output directory must be fresh and below repository `build`.
The runner materializes its exact proof inventory, writes one complete Simulator
configuration selecting those Group events with inventory reuse, and starts Main
with only `--config`. It does not evaluate initialization templates.

```powershell
# PR high-density scale (200 Workers, 15,080 Items + graceful Host restart)
python integrations/worker-dynamic-matching/run_worker_dynamic_matching.py --redis-url redis://127.0.0.1:6379/15 --workers-per-group 100 --background-items 5000

# Full 1,000-Worker nightly scale (default)
python integrations/worker-dynamic-matching/run_worker_dynamic_matching.py --redis-url redis://127.0.0.1:6379/15
```

CI selects `worker_dynamic_matching` through the production owner paths and
requires it in Proof Gate. Upload only `evidence/worker-dynamic-matching.json`,
`runtime-server.log`, `scenario-host.log` and `scenario-host-restart.log`. Evidence
contains safe identities, phase counts, digests, observation timings, execution checks,
Host restart retention and runner audits.
Inventory, full Properties, access records, raw execution records, Harness logs
and private correlation mappings are excluded from uploaded artifacts.

Auxiliary checks: `:integrations:worker-dynamic-matching:test`, Python
`unittest discover -s integrations/worker-dynamic-matching -p 'test_*.py'`,
Java Manager tests and Worker Simulator tests. These do not replace the real runner.

## Project fixture

Local runs use the [shared Worker Project fixture](../../TESTING.md#worker-project-fixture)
before this lane's overlay/CLI flags; workload, budgets and assertions remain here.
