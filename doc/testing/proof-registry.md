# Proof Registry

Status: current high-level proof ownership registry.

This registry assigns stable claim identities, not size tiers. Owner tests stay
beside production code. [TESTING](../../TESTING.md) owns commands, prerequisites
and CI selection, including the [shared Integration boundaries](../../TESTING.md#shared-infrastructure);
the linked Integration/Scenario Owners own world, workload,
fault sequences, thresholds and oracles. Counts and timing fixtures do not
expand a lane's claim. Evidence links identify assertions, not a fresh passing run.

The existing proof-selection job includes the [current-tree credential check](../../TESTING.md#current-tree-credential-check)
and its synthetic regression tests. It is a bounded source safeguard, not another
execution lane or historical secret audit.

## jvm_contracts

[Adapter evidence](../../transport/netty-adapter/src/test/java/com/xa/mass/workerdelivery/adapter/application/AdapterServiceabilityTest.java)
checks bounded Probe input, the three snapshot states, observed transitions and
separate TASK and KERNEL expiry reports. Netty and built-in delivery tests
exercise their own admission failures and route lookups.
[Worker replies](../../transport/worker-core/src/test/java/com/xa/mass/worker/execution/WorkerOutcomeReportsTest.java)
check sender correlation, ordinary results and exact whole-frame UTF-8 limits.
Transport tests retain the distinct reconnect, Polling pending result and
local shutdown cases.

Shared Task admission is a Server Owner claim: access-key authenticated callers, stored ownership/input ownership, request-correlated creation, full-batch statistics preflight and guarded finite approval. Scenario proofs retain business conversion/content oracles while using the common Task management routes. No session authentication, operation-history store or historical migration is claimed.

**Primary Owner:** each touched JVM module; CI aggregates their deterministic
contracts and architecture guards.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| [Managed Result observation](../../server_jvm/README.md#managed-task-call) | Server tests cover mixed local and servlet recipients, independent admission, wake and fallback, cancellation before and during consumption, uncertain takes and shutdown. Short SSE and Chat Provider exercise receipt handoff over the real execution path. |
| [Local streaming RPC](../../server_jvm/README.md#local-streaming-rpc) | Server exercises single-reader callbacks without Servlet, bounded reservations, verified route and private receipt admission. Runtime Boundary exercises a standalone raw caller. Chat Provider checks private delivery, native responses and consumer outcomes. |
| [XA LLM resource admission](../../xa-llm/deployment/README.md#resource-admission) | CodingSessionTest checks model and affinity dimensions. ChatTurnContractTest verifies one binding lookup, actual model queries and shared refill without Task preparation. ScenarioArchitectureTest protects the application boundary. |
| [Desktop client and keys](../../xa-llm/acceptance/README.md#desktop-gateway) | DesktopTest checks eligibility before pagination and submission. ConsumptionTest protects ordered migration, target confirmation, withdrawal and restart. The workspace exercises maker mapping, key selection and revocation. Verify real Desktop separately from SDK and proxy tests. |
| [Personal consumption](../../xa-llm/acceptance/README.md#personal-consumption) | ConsumptionTest checks the maker lock, exact intersection, secret lifetime and withdrawn approvals. AccessKeyFilterTest and PrivateStreamTest fence operation and route scope. Workspace tests check selection, projection and reset. Run the controlled two-channel check for physical delivery claims. |
| [XA LLM supply configuration](../../xa-llm/acceptance/README.md#built-in-supply) | ProviderChannelTest checks file parsers and disclosure. ManagedSupplyTest and SupplyControllerTest cover storage, destination policy, permissions and one-shot verification. Boot checks OpenAPI. Workspace tests cover access, exports, fragments, import, management and sample differences. BuiltInWorkerDeliveryAdapterTest and StreamSessionsTest exercise withdrawal, late binding and terminal sends. The local Runtime Boundary checks 200 identities and manual pause. Chat Provider checks file-based supply. Separate browser checks cover real downloads and managed HTTPS execution. The [definition checks](../../xa-llm/acceptance/README.md#global-definitions) cover independent storage, per-instance authentication, disjoint mapping adoption and mixed Host versions. |
| Staging Canary configuration and verdicts | The Distribution Canary suite reads the deployed configuration template and uses controlled replies to check restricted routing, executor identity, result correlation, CSV contents and the original debit. The hourly run supplies the live fleet and ledger evidence. |
| Matching admission and correlation | Complete Catalog admission precedes resource access; immutable queries are normalized once and correlated in input order. Unsupported inputs fail, IDs remain call-local, and address/exclusion filtering does not trigger replacement takes. |
| Pool and function effects | Immutable occurrences include equal-value reinsertion; concurrent consumption/capacity, Group isolation and lazy expiry remain local. Earlier function/Pool effects survive later failure. Failed refill qualification admits no stock; declared fixed-window rules qualify independent Pools at refill, and its take performs no Facts read. |
| Fixed Matching composition | Properties, Catalog and refill coordination retain distinct responsibilities, one stable interface pair and independently closed connection. No-Pool Identity/Phone need no startup I/O; failed startup never closes the Server-owned client. Literal Proof values, ALL/PAGED rotation and empty-demand cursor cleanup do not imply deduplication or background expiry. |
| Pacer assignment and budgets | Independent roots and single-flight Producers preserve raw-row charging, deficit bounds, round remainders and independent supply/recycling rotation. Candidateization precedes qualification, each successful candidateization is supplied once and admitted to at most one Pool, and no substitute discovery occurs. Strict/current acquisition remain separate; only TRANSITIONED with the returned fence permits Item claim, without fallback or compensation. |
| Observation handoff | Notification follows execution acquisition and Item claim but precedes publication; sink failure cannot control dispatch. Unmatched Group/event notices are rejected before queue admission/diagnostics. Bounded saturation, immutable routing, one enqueue and per-handler-instance batching preserve receipt order. |
| Projection and receiver lifecycle | Worker ordering, duplicate/unsorted times, local patch visibility and overlapping-field precedence survive grouping into bounded reads and one patch per Worker per drain. Read/compute/write/handler failures are isolated without replay. Duplicate registration, stop checks before later handlers/writes, close timeout and restart only after old-thread exit are tested; pure handlers own no lifecycle. |
| RPC consumption and timeout handoff | Controlled races prove timeout-first skips consumption and take-first includes obtained entries before completing timeout, including partial/empty/failing probes. Unrelated Registry admission and timeout remain independent of the blocked take. Real servlet callbacks cover platform and virtual threads; Redis atomicity and client receipt are separate claims. |
| Host window bindings and projection | Strict named windows with required paired feedback, explicit Group enablement, Group overrides, duplicate selection/output rejection, and the union of known dependency reads. Window arithmetic, invalid values, older observations and restart continuation retain a lossy projection, not execution counting or an admission quota. |
| Group window scope | Project Task admission and Pool Group enablement are independent. A/B/C real Host fixtures change each scope separately, check the allowed intersection, paired activation and directed-event feedback. No Project stock, quota or pool-consumption accounting is claimed. |
| Batch Checks configuration | Scenario-local JSON file persistence, process-exclusive ownership, checkId-keyed checks and serialized content-fingerprint comparison, seed-once initialization, failed atomic publication and unknown-save readback; named check types/seed types, parameter replacement and immutable Task snapshot interpretation. Shared Groups merge Scenario requirements; host declarations separately select feedback events. Configured seed grouping preserves ordered group replay identity, Item counts and per-seed answers/CSV; real batch carrier/MD5 witnesses, malformed-group exclusion and archive readback retain separate evidence. Runtime identities and execution state remain in Redis; this is not a historical Task store. |

**Evidence:** [Matching proof](../../worker_matching_jvm/README.md#cost-failure-and-proof),
[Pacer assembly](../../kernel_pacer_jvm/doc/application-assembly.md#proof-boundary),
[Server observations](../../server_jvm/README.md#worker-allocation-observations),
[Batch Checks](../../scenarios/batch-checks-jvm/README.md#装配与证明).
**Nonclaims:** Redis behavior, process boundaries and system convergence.

## redis_owner

The [idle supply fixture](../../server_jvm/src/test/java/com/xa/mass/kernel/pacer/dispatch/IdleCandidateSupplyIntegrationTest.java)
uses production candidate aging and a controlled clock with real Redis. A later
target can acquire a previously rejected Worker after the small Group's one-second
age and the next due slot. The old fence fails and the new execution hold survives
another recycle round. Additional future HOT identities exercise the 30-second
ceiling alongside the independent 60-second Pool boundary. Both target orders
retain exact acquisition after idle. The assignment fixture counts one Group
summary per initial shortage, independent of candidate batch size.
[Restart ordering](../../server_jvm/src/test/java/com/xa/mass/kernel/pacer/dispatch/WorkerRefillDeficitIntegrationTest.java)
holds a disconnect between dequeue and application while ordinary supply
continues. The removed identity reaches RECOVERY and the retained candidate
recycles after the initial evidence pass.

Server's `WorkerConnectionControlStoreIntegrationTest` proves exact-record CAS,
concurrent control writes, release revisions, last-request reconciliation, expiry
without timer writes, corruption refusal and same-scope reopen. It does not prove
physical disconnection or transactional persistence plus route revocation.

**Primary Owner:** Java Redis providers and the Server Identity registry.
Real Redis establishes Owner-local atomicity, exact fences and bounded command
cost; it does not combine independent commits.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| Group directory discovery | Kernel Group HASH traversal is read-only, preserves corrupt entries as unavailable and covers more than the sample bound. Server Project reads point-load the Groups admitted by the Project bindings in bounded batches and expose their authorized Pools and functions. |
| Registration and Task descriptors | Cold NX registration, concurrent default-Endpoint selection and retry after partial Prepare stages preserve identity. Kernel descriptors remain create-only and opaque to Project/User. Server independently ensures its single per-Project attribution ZSET; Base36 precision, user-range batches, first-time preservation, concurrent ensure, missing-index recovery and corruption rejection are proved by TaskDirectoryRedisIntegrationTest. Raw RPC creation validates the complete Descriptor before reserving a slot and resumes a matching raw claim's PRE_REVIEW Score-only creation; service-channel collisions remain rejected. Directory registration is not atomic with Kernel creation. |
| Quiescent Group/Worker deletion | WorkerGroupManagementRedisIntegrationTest proves exact-coordinate cleanup, same-coordinate retry after tail failure and idempotent absence, while preserving active Workers, other Groups and single-Worker Identity mappings. Controllers and in-flight registration/Task management must already be stopped; no online cross-owner deletion transaction or global orphan discovery is claimed. |
| Server credit accounts | CreditAccountRedisIntegrationTest proves single-account atomic balance/transaction/receipt publication, duplicate and concurrent debits, safe-integer precision, stable sequence pagination, bounded corruption preflight, post-commit response loss and same-scope reconnection/directory reload. CreditHttpTest covers permission/parameter refusal before storage. TaskCreditRedisIntegrationTest additionally proves persistent precharge intent, input fencing, owner attribution and explicit same-request recovery. BatchChecksIntegrationTest proves seed-based precharge, debit/approval response loss, same-scope Server restart and ledger retention after Task purge. No automatic refund, Redis restart durability, reconciliation across scopes or payment guarantee is claimed. |
| Worker generation and execution | Exact candidateization does not renew time; bounded aged heads progress without admitting the current slot. Properties invalidation advances past HOT and clears its mark, while cold registration, RECOVERY marks and an execution-first future hold remain protected. Pool/Direct races have one acquisition winner; stale stock can neither acquire nor release that hold. Both strict and current acquisition reject current/future HOT, RECOVERY, missing and corrupt entries. |
| Network transitions and recovery | Evidence applied to a stored current/future Score preserves its time/mark; polarity change alone grants no execution. Accepted past polarity changes advance generation and clear the mark, including same-slot evidence, while ordinary same-polarity Polling is unchanged. Below-floor activation needs post-floor evidence. Pause and relative targets retain representable bounds; Recovery has no age/attempt cutoff and uses the Owner clock. |
| Bounded heads and supply | Refill filters corrupt raw rows; Serviceability retains strict conversion and merges mark ranges before final raw-budget truncation. Neither supplements a bounded head. Actual Pacer/Matching composition proves deficit-bounded candidateization before qualification. Watermarks do not cap inventory or clip supplied qualified candidates; request budgets, capacity, TTL and exact fences still apply. |
| Pool generations and Direct queries | Real Redis with a controlled clock separates long-idle recycling from recent HOT and no-recycle controls. Confirmed recycle retires the exact old Pool entry even when demand moves to another Pool. Candidateization preserves pending disconnects. Reconnect can supply a fresh generation without aged recycling. Later demand cannot copy stock. Phone and qualified Messaging Phone bypass stock without acquisition notification. Changed lookup values and corrupt Facts do not permit substitution. |
| Facts and indexes | Qualification reads only offered identities; Proof/fixed-window reads use bounded atomic Worker/Platform snapshots. Atomic Facts/property-HASH writes retain complete replacement, last-writer collisions and conditional deletion. Platform patches are independent. Retired keys are ignored; restart retains mappings without rebuild or Task demand. These commits remain separate from Score invalidation. |
| Consumption and read failure | Identity and ordinary Pool take/deficit observation add no Redis access; Phone lookup is bounded and non-consuming. Public Facts reads permit row-local outcomes. Fixed-window qualification reads atomic Facts snapshots during refill; storage/decoding failure admits none of that Pool's batch, while existing stock and earlier admissions by other Pools remain. Its take consumes admitted snapshots without reading Facts. |
| Item outcomes and Results | Exact ACTIVE claim races, terminal-preserving NX, generic terminal tags, strict maximum promotion and corruption rejection remain distinct. Promotion is caller-bounded; state reads keep their independent bound. Result ordering uses tag then reported time, including same-slot updates. Missing/corrupt Items create no content; Result replacement and Score finality have independent maxima and commits. |
| Assignment composition | Admitted batches traverse qualification, address lookup, execution lease, Item claim and mailbox publication; expired/exhausted Items settle failure Result and Score. The instance assignment ceiling does not widen registration or Properties inputs. |
| Network timestamp persistence | Group isolation, equal/older evidence, chunk-wide corruption preflight, cross-chunk partial success and concurrent monotonic writes survive restart without Facts/Pool prerequisites. Pacer validates source/Binding before filtering and fails open without retry. A timestamp commit neither joins nor rolls back a later Score commit. |

**Evidence:** [Worker Score proof](../../kernel_jvm/doc/score/worker-score-band-scheduling.md#cutover-and-proof),
[Task resource](../../kernel_jvm/doc/resource-model/task-resource-model.md),
[Item Score](../../kernel_jvm/doc/score/task-item-score-band-scheduling.md),
[Result Owner](../../kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md),
[Matching proof](../../worker_matching_jvm/README.md#cost-failure-and-proof) and
[Server verification](../../server_jvm/README.md#verification).
Controlled timing tests may resample a missed window, never a wrong result
inside the window.

**Nonclaims:** HTTP/Adapter/Worker traversal, process recovery, cross-owner
rollback or loss repair.

### Finite Task retention proof

FiniteTaskRetentionRedisIntegrationTest proves immutable first terminal time,
keyset progress after previous-page deletion and corrupt rows, atomic write seals,
retained Item counts, exact purge fences, RPC exclusion from finite freeze/release,
and terminal RPC purge-only admission. TaskRetentionServiceRedisIntegrationTest
proves SQLite publication/reuse, complete input retention, explicit Runtime read refusal,
expiry with and without still-retained history, resumed cleanup and fresh execution identity
after conditional creation-association removal. TaskHistoryStoreTest uses real SQLite files
for pending visibility, transaction rollback, busy-writer failure, reopen, permission-filtered
pagination, cross-scope isolation and independent expiry. Tests use unique Redis scopes and
private databases. Partial SQL batches and lost publication/release/directory/final-purge
responses retain their original identities. Multi-page maintenance advances past failures.
FrozenTaskResultReleaseRedisIntegrationTest traverses the production result policy
and real Redis Owners: ignored content after freeze, release and purge still
releases the original Worker lease. Independent Score/Result commits are not repaired.

Frontend history/retention tests prove explicit Storage routing, captured Bearer credentials,
no released Runtime Result fallback, stale reads, late responses, grouped seed identity,
Mock history after Runtime purge and expiry. BatchChecksIntegrationTest reads Scenario history
and CSV both before and after actual Runtime purge. The
[explicit 10k/100k acceptance](../../integrations/scenario-coexistence/README.md#finite-storage-acceptance)
retains its workload and reports Redis memory, SQLite/WAL size, publication latency and
process memory separately; RSS/file-size reduction is not required. Export equality preserves
all rows and multiplicities without assuming traversal order. Controlled clocks own 30d expiry;
the real workload proves independent history survives the Runtime purge.
Closed raw RPC channel coverage additionally proves immediate conditional slot
release, a fresh channel identity, purge-only Redis cleanup without SQLite rows,
and old-channel purge preserving the replacement slot. This does not establish
active RPC Item reclamation (covered below), historical file migration, database
replication or credit refund.

### RPC terminal Item retention proof

For [rotating service Tasks](../../server_jvm/README.md#rotating-service-tasks),
RpcTaskRetentionServiceRedisIntegrationTest delays the real initializer
across both sides of the atomic PARK close. ServiceTaskRotationRedisIntegrationTest
checks ownership, intake references, approval saturation, pause, lost replies,
interrupted creation and purge, disabled recovery and three 10,000-Item
generations on Redis. Each old Task loses its keys and directory entry.
The separate [real-time SDK control](../../xa-llm/acceptance/README.md#inference-task-rotation)
checks the cross-generation stream, receipt visibility and physical Worker IDs.

RpcRetentionScoreRedisIntegrationTest owns parked/terminal keyset traversal,
equal-Score pages, deleted predecessors, corrupted-row budgets and 100ms per-tag
age boundaries. RpcItemRetentionRedisIntegrationTest owns exact observed-Score
qualification, full type preflight, input-only/final reclamation, idempotent
responses, retained Result TTL and independent late Result/Score commits.
RpcTaskRetentionServiceRedisIntegrationTest and focused Server tests own raw RPC
qualification, default-off/timing configuration, stage order and bounded/resumable
maintenance. Existing Runtime Boundary and Result export tests retain HTTP/read
contracts; original Worker lease release is witnessed through the production
Result policy with reclaimed RPC data.

These are additions to existing Redis Owner/Runtime Boundary claims, not a new
proof lane. They do not establish a hard deletion deadline, infinite-ID
idempotency, continuously active RPC capacity or an applied GCP cleanup. Finite
archive/expiry proof remains independent.

## runtime_boundary

[Mixed delivery](../../server_jvm/src/test/java/com/xa/mass/server/integration/BuiltInAdapterRuntimeBoundaryTest.java)
uses one TARGET and query per workload over real Redis, a local Handler and Java WebSocket Workers.
Hold all eligible executions concurrently for ordinary RPC and finite results.
Observe both private streams before releasing either producer, then check cancellation,
Worker reuse and an empty receipt. Deny external delivery and Direct Call to the local address.
[Local restart](../../server_jvm/src/test/java/com/xa/mass/server/integration/BuiltInLocalRuntimeBoundaryTest.java)
starts two successive contexts on the same isolated scope, preserving 200 identities and PAUSE
without a WebSocket Adapter. [Lost disconnect](../../server_jvm/src/test/java/com/xa/mass/server/integration/BuiltInOfflineDeliveryRuntimeBoundaryTest.java)
removes actual shutdown evidence before DEFAULT can apply it. Restart with
2 → 1 → 2 local Workers. Observe a stale claim, expiry and recovery, continued
service on the retained slot and successful reuse of the restored identity.
[Adapter tests](../../server_jvm/src/test/java/com/xa/mass/server/delivery/adapter/builtin/BuiltInWorkerDeliveryAdapterTest.java)
check one reader with 1, 16 and 200 replicas, ordinary event failures on non-private
stream routes, independent expiry batches, delivery isolation and unclean shutdown. [Worker stream tests](../../transport/worker-core/src/test/java/com/xa/mass/worker/runtime/WorkerStreamsTest.java)
cover late abort registration during shutdown and terminal output outside both locks.
[Stream carrier handoff](../../server_jvm/src/test/java/com/xa/mass/server/task/call/StreamCarrierBoundaryTest.java)
forks a Java 21 JVM with three carriers. A controlled lock queues a signalled
consumer ahead of three local Handler threads. Exercise DATA, private receipts,
both together and deadline removal. Require the consumer to resume and all three
TASK receipts to pass the route. The fixture controls ingress and timer contention
without requiring a load spike. The mixed delivery proof covers the real Adapter
and Server sessions.
These are functional and structural checks. They establish no throughput target or live resizing.

[Heterogeneous dispatch](../../server_jvm/src/test/java/com/xa/mass/server/integration/HeterogeneousDispatchRuntimeBoundaryTest.java)
uses DEFAULT Pacer, three ordinary Java WebSocket Workers and one service RPC
channel with exact 2+1 capability targets. Exercise both serial orders across
two 65-second idle periods. Require the correct executor and exactly one Handler
call per five-second Item, with the original IDs throughout.

A Java Worker retains its original Reporter while a Server process exits and a replacement starts on the same Redis scope.
Before shutdown, `results:load` confirms that the first observation was stored without consuming it.
The replacement Server returns that exact payload on `results:take` and `not_observed` on the next take.
A fresh direct echo verifies the new connection before the original Reporter publishes a new observation
to the same Task and Item. The Handler runs only once across both observations.

The [internal short SSE Scenario](../../scenarios/short-sse-jvm/README.md) runs six named
source acceptance cases against an isolated Runtime, Redis, standard Java streaming WebSocket Worker
and controlled upstream. Server compile and runtime classpaths exclude XA LLM.
The Worker classpath excludes the XA LLM Host. The Java SDK consumer tests
separately keep the process alive across physical reconnect and observe that a late Handler cannot
write data or a terminal onto the replacement socket.
The independent HTTP caller verifies first-event delivery while the Handler is still running,
framing and call isolation, authorization and single binding, bounded slow writes and cancellation,
disconnect and receipt integrity, and deadline cleanup. Each case records its stage, safe counts
and cleanup verdict. The single-replica case delays Handler exit after Stop or
HTTP writer loss, requires the same Worker to serve fresh data before the old
deadline, then drops an ordinary terminal to verify natural expiry instead.
This proof covers the existing short execution window.

Worker cooldown traverses administrator HTTP, persisted control, live Adapter
revocation, mixed Prepare outcomes, explicit release and a recovered finite Any
Task. It checks saved Item query, actual executor, raw Result, terminal Item/Task
and complete JSONL. Adapter focused tests own exact late-verification/close races;
no scheduling pause, Pool exclusion or business cancellation is inferred.

**Primary Owner:** Server assembly over Kernel, Pacer, Matching and Transport ports.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| Raw finite Task and Project lifecycle | The administrator creates a Project, binds and registers a Group. Its operator submits a finite Task to the WebSocket Worker by ID and verifies the executor and raw output in preview and JSONL. A separate Pool case exercises the same Handler via `worker.any`. The completed Task blocks Project deletion (`409/18015`) until retention reclaims it, then deletion returns `204` and the Project disappears from the directory. |
| Explicit RPC configuration and batch debug | HTTP preparation saves explicit Pool supply or empty supply, reuses unchanged descriptors and rejects configuration conflicts. A 100-Item batch traverses a real Worker and is reconciled by known IDs; 101 Items are rejected, and empty-supply identity calls remain supported. No exactly-once or throughput claim is made. |
| Public Task/Result/Direct/Serviceability paths | One Java Server context traverses real WebSocket, Socket and Polling Workers. Prepare establishes identity/cold membership without Facts; network evidence and Properties have independent effects. Preview may expose identity before baseline, and explicit Any Polling executes without Facts. |
| Continuous Task observations | Actual Handlers return send success before later delivered/read/replied observations. Item-state queries, repeatable latest replies and subsequent execution establish the boundary through all three transports. |
| Matching traversal | Shared/different supply and query paths across Groups prove supplied-batch candidateization before qualification and finite execution. No-Pool identity queries and empty-supply Tasks retain real Worker traversal. |
| Lost-disconnect recovery | The DEFAULT witness first loses real disconnect evidence, then requires actual Adapter TASK expiry, correlated rejection and consumed network evidence to enter RECOVERY. Reconnect completes the same Item; a Probe, synthetic expiry Report or shortened recycle threshold cannot substitute for that sequence. |
| Filtering and HTTP completion | Still-fresh older network observations that Score time admission could accept are filtered across Server restart; corruption fails open without joining Score commits. Default, prestarted and virtual HTTP execution cover success, occupied-slot rejection, timeout, late-report rejection and shutdown, each with one servlet completion. |
| Bounded connection evidence burst | With Adapter Report capacity 20,000, 10,000 CONNECTED then 10,000 DISCONNECTED observations traverse the real HTTP, Redis and DEFAULT evidence chain and reach exact HOT then RECOVERY through the Score Owner within the original 30-second evidence window. There are no Task roots or HOT probes to compensate for lost reports; downstream LIST and batch budgets remain unchanged. This is an evidence-pipeline witness, not 10k physical connections or arbitrary burst capacity. |

**Evidence:** [Server verification and test entries](../../server_jvm/README.md#verification).
**Nonclaims:** fleet scale, Host restart, workload health/capacity, activation
guaranteed after evidence loss, atomic registration or Score/Result commits,
or observation replay.

## worker_dynamic_matching

- **Primary Owner:** [Worker Dynamic Matching](../../integrations/worker-dynamic-matching/README.md).
- **Boundary:** continuous query execution overlaps live Worker/Platform Properties changes without Prepare or process/Worker restart, followed by graceful Worker Simulator Host restart identity retention.
- **Required witness:** Adapter/Runtime snapshots converge independently; blocked witnesses remain unexecuted, eligible witnesses execute on actual target replicas, every submitted Result closes with an execution witness, and a post-workload graceful Host restart against the same Server/config retains every original `workerId` and `connected` observation.
- **Scale routing:** PR Proof CI runs the 200-Worker / 15,080-Item high-density fixture (`--workers-per-group 100 --background-items 5000`); the nightly `worker-loaded-recovery.yml` workflow runs the full 1,000-Worker / 150,400-Item fixture.
- **Evidence:** the Owner's live-mutation workload, graceful Host restart identity audit and Result/Host-journal oracle. Handler construction fixes actual executor identity; tokens only correlate. Journal overflow or sequence gaps fail the proof, and raw records/correlation mappings stay outside uploaded artifacts.
- **Nonclaims:** atomic Facts/Score cutover, exact invalidation/acquisition order, cancellation of confirmed work, exactly-once execution, reliable SYSTEM replay, recovery, fairness, throughput, latency SLA or soak.

## worker_convergence_health

- **Primary Owner:** [Worker Convergence Health](../../integrations/worker-convergence-health/README.md), scheduled in the nightly/manual `worker-loaded-recovery.yml` workflow (with JVM build and unit contracts kept in `jvm_contracts`).
- **Boundary:** Adapter/Kernel convergence after established state mutations and Server restart.
- **Required witness:** establish physical Host loss during execution before judging recovery; reconnect must recover named checkpoints/work, with named successful Results retained across later loss. Fleet Score samples after Host loss/Server restart are diagnostic; reconnect identities, the directed Worker's HOT check and named executions are mandatory.
- **Evidence:** the Owner's fault-establishment order and independent runner observations.
- **Nonclaims:** exact intermediate order/retry count, latency SLA, no transient regression, all-offered success, fleet unavailability from one lost disconnect notice, idle-fleet HOT without active roots, monotonic network evidence, background fault Result status/execution count, Item finality across interruption, executing Worker, random coverage, throughput or soak.

## worker_loaded_recovery

- **Primary Owner:** [Worker Loaded Recovery](../../integrations/worker-loaded-recovery/README.md), with a separate workflow.
- **Boundary:** the local nightly/manual proof establishes sustained work after deterministic Worker contraction, repeated graceful/hard Server recovery, exact terminal exports and bounded process resource drift. Its four 50,000-Item stages and original assertions remain unchanged.
- **Connection versus execution:** idle checkpoints require stable connections and retained scheduling identities; HOT/RECOVERY polarity is diagnostic without RUNNING Task roots. Recovery of execution is established by the real finite workloads, progress deadlines and exact exports, without auxiliary RPC roots or extra device starts.
- **Required witness:** periodic resource sampling remains healthy through finalization. Sampler failure or a coverage gap fails the lane even if work/recovery passes; sparse checkpoints and partial maxima cannot prove stability. Confirmed process-exit read races must not mask errors on a live process.
- **Evidence:** the Owner's workload, recovery sequence and resource oracle.
- **Packaged delivery witness:** the schema-3 kit retains `acceptance/run_loaded.py` and its compiled Harness. Runtime Distribution uses its reduced 6-to-4-Worker, 60-Result diagnostic through local Redis/TLS and a fresh ZIP. This is an archive-consumption witness, not public capacity or Server recovery evidence.
- **Retired public route:** the Loaded public Actions job and its scale/runner/network-diagnostic inputs were removed on 2026-11-19. The [dated public closeout](../guide/capabilities.md#external-public-closeout) preserves the passing 1,000-Worker baseline and unpassed public 15k/10k target. Current public capacity measurements use `worker_call_performance`.
- **Local nonclaims:** every prepared/retained Worker online or HOT, idle fleet HOT convergence without RUNNING Task roots, fairness, fixed execution ratio/order, throughput/latency, Handler concurrency, topology breadth or soak.


## worker_call_performance

- **Primary Owner:** [Worker Call Performance](../../integrations/worker-call-performance/README.md), with a separate workflow.
- **Boundary:** open-loop Any, targeted and Direct latency/success, deep-backlog Task turnaround per Worker, and same-host path ratios with configurable resources raised so they do not bind.
- **Required witness:** every accepted Task Item reaches an observed Result. Open-loop cases distinguish passed, saturated, invalid and failed; only failed is a case-level lane failure, while lifecycle/resource failures also fail the job. Configured saturation requires every case to pass with complete evidence; a non-passed case stops and fails that job. Unmet measurement prerequisites produce invalid, not a comparable result; in-flight-cap saturation bounds the whole consumer path and reports admitted rate rather than a Server completion ceiling.
- **Evidence:** the Owner's [world/configuration](../../integrations/worker-call-performance/README.md#world-and-configuration), [case validity](../../integrations/worker-call-performance/README.md#case-status-and-validity), [attribution](../../integrations/worker-call-performance/README.md#metrics-and-attribution) and [trend/A/B](../../integrations/worker-call-performance/README.md#trend-and-ab). Optional JFR leaves incomplete coverage explicit and proves no Handler concurrency. Started calls without responses remain unknown; capacity-refused arrivals remain not sent. Gateway stream-limit, GOAWAY and fallback proof belongs to `runtime_distribution`.
- **Bootstrap boundary:** [readiness](../../integrations/worker-call-performance/README.md#bootstrap-readiness) requires the current inventory's running, connected and HOT witnesses. Bounded Properties coverage excludes historical identities and does not prove every larger-fleet publication.
- **Deployed boundary:** the [deployed mode](../../integrations/worker-call-performance/README.md#deployed-runtime-consumer) measures the existing public open-loop paths with local client/Host evidence. Declared Server metadata is attribution, not measured Server resources. [Actions execution](../../integrations/worker-call-performance/README.md#external-actions-execution) and [fixed-date observation](../../integrations/worker-call-performance/README.md#seven-date-external-observation) use the same workload and [reporting contract](../../integrations/worker-call-performance/README.md#reporting-and-run-attribution); they add no lane, source trend, saturation or continuous-health claim. Process success and schedule configuration do not establish an executed or accepted public run.
- **Dated evidence:** [Capability evidence](../guide/capabilities.md#external-public-closeout) selects version/configuration-scoped outcomes and links original records. They are not current host health; later runs do not rewrite earlier invalid/unknown results or cleanup status.
- **Nonclaims:** scarce-resource turnover, Group fairness, production SLA, larger-world correctness, recovery, actual executor, Handler concurrency or soak. Redis Owner separately owns command cost/mailbox races; measured performance is not a correctness threshold.

## android_host

Worker connection-cooldown recovery is tested with a controlled clock and one
process-local callback: early release probes, jitter, manual stop, late observations
and Activity recreation. These tests do not claim process keepalive, exact wakeup
timing or delivery of the terminal reason across a lost connection.

- **Primary Owner:** [Android Worker](../../transport/android-worker/README.md) and [XA Android](../../xa-android/README.md).
- **Boundary:** library assembly, identity persistence, capability Definitions, local lifecycle, Control HTTP and Java proof-client compatibility.
- **Required condition:** focused tests establish stop returning while a Handler is blocked and suppressing later callbacks under the [callback admission contract](../../transport/android-worker/README.md#callback-admission-and-close). Emulator Proof separately witnesses the behavior through the Android Host API.
- **Evidence:** the linked Owners' deterministic tests and assembly checks. Real loopback WS/WSS tests require terminal close to disconnect the peer before an admitted Handler/callback is released, then observe no reconnect after release; WS covers the complete Worker and WSS covers the credentialed Client with trusted TLS. These Robolectric tests do not establish public Server projection convergence. App access tests cover static required/anonymous mode, strict private-file/origin checks, captured startup credentials and safe failure without Worker/Host HTTP creation. Provisioning tests check stopped debuggable targets and stdin-only secret transfer; these tests do not prove public device connectivity.
- **Nonclaims:** real process, Doze, vendor policy or physical-device behavior.

## android_consumer

- **Primary Owner:** [XA Android](../../xa-android/README.md) and [SDK Distribution](../../distribution/worker-sdk/README.md).
- **Boundary:** a standalone consumer copies outside the checkout, builds/tests actual Android code against the four verified SDK publications and emits four APKs plus binary provenance.
- **Required witness:** actual resolved artifact hashes match the candidate SDK ZIP; exclusive Maven resolution has no platform source fallback. Candidate production is separate from supplied-archive verification.
- **Nonclaims:** executing the APKs, downstream AgentForge business behavior or physical devices.

## android_emulator

The mixed Provider workload uses the existing Emulator and a released or candidate
SDK. Two finite Tasks freeze different selectors from the same check and TARGET
Pool. The ordinary Task and the existing invoice RPC progress while the sole
qualified Android App is stopped. Its return under the original Worker identity
must complete the restricted Task's original Items. Compare actual executors and
per-Host receipts before reconciling CSVs and debits. Three packages on one API
33 Emulator provide three application identities. Their shared device and the
eligible Java fleet establish no device-matrix or scheduling-fairness claim.

The existing lane also verifies an external Batch Checks consumer: one actual
Android Group, Any Pool, 123 finite Items, independently checked digests, bounded
previews, full CSV, one owner debit and same-scope restart reads. It consumes the
same candidate ZIP/APK chain. Scenario tests own malformed protocol cases; this
witness makes no claim about third-party Apps or throughput.

The consumer loads the three deployment examples from the candidate Runtime ZIP,
with actual per-start input hashes. A separate three-seed Batch Checks window phase
preserves the Any workload and proves paid finite execution, full raw/business
answers, CSV and observed allocation properties under external host configuration.
Boot's external deployment proof uses unchanged production classes across restarts
to add a second configured Group and retain original Task snapshots; this does not
claim Android runtime Group rebinding.

The raw Window Pool phase separately uses the existing Android digest Handler through an explicitly Group-bound window Pool,
verifying actual Item queries, three fixed answers, JSONL and observed Platform Properties. It enables no Scenario.
New-Group membership expansion belongs to Server/Boot's parameterized Host proof, not Android identity reconfiguration.

The Messages supplement consumes packaged external YAML/Group JSON without a
Simulator. It proves Messaging Pool execution, three completed SENT messages
before interaction, actual Android page/notification READ and REPLIED callbacks,
original-run isolation, 123 complete known-identity Results/Item states and JSONL,
bounded business preview, and same-scope restart reads with lost local acceptance.
It does not prove real SMS delivery, cross-device deduplication or exactly-once
physical effects. State and permission edge cases remain Android Host tests.


- **Primary Owner:** [Android Worker Proof](../../integrations/android-worker-proof/README.md); Python owns external process choreography only.
- **Boundary:** Debug App lifecycle, route recovery, Handler-time process loss, endpoint exhaustion and explicit identity-stable recovery; fixed App Triad adds same-Group identity isolation, explicit Worker ID targeting and partial outage.
- **Required witness:** real process/route and targeted identity evidence, rather than Properties affinity inferred as scheduling identity.
- **Evidence:** the Owner's complete Debug App and Triad scenarios using the same candidate ZIP pair and independently built APKs, plus an RPC Android digest-content witness. The fixture uses the consumer profile, DEFAULT Pacer and the explicit `android-demo` Project.
- **Nonclaims:** throughput, Handler concurrency, exact connection attempts/transient Scores, Item finality across process loss, general UI coverage beyond the Messages interactions, arbitrary replicas, dynamic Properties mutation end to end, multi-device compatibility, cached-process survival, Doze/OEM policy or physical-device background behavior.

## frontend

- **Primary Owner:** [Frontend](../../frontend/README.md).
- **XA LLM.** [Workspace tests](../../xa-llm/web/tests/workspace.test.ts) cover role-scoped reads,
  Host-scoped Provider channel counts, local filtering, read-only production details,
  alias search and copy, eligible integration examples, model selection during streaming,
  bounded samples, binding comparisons, missing and stale observations, usage scope, paging and cancellation of stale reads.
  [Resource experience](../../xa-llm/web/tests/resource-experience.test.ts) checks
  safe return links, channel isolation, bounded samples, publication independent
  of supply, preview-only edits and immutable personal call evidence.
  [Provider onboarding](../../xa-llm/web/tests/provider-onboarding.test.ts)
  checks preset targets, staged model identities, independent accounts,
  explicit grants and the channel-wide key scope. The separate
  [controlled browser check](../../xa-llm/acceptance/README.md#provider-onboarding-in-the-browser)
  follows production setup through the Host, Playground, SDK and Usage.
  Verify both creation orders, mapping changes, withdrawal and restoration,
  personal Usage links and identity changes in the interactive preview. Use
  the controlled Runtime for actual reads, redaction and stream correlation.
  Scheduling tests separate redacted pool totals, empty inventory and unavailable reads.
  Console tests cover old links, Mock isolation, restricted handoff after `/me`, role changes on refresh,
  management write revocation and late 401 responses from earlier logins. Verify both applications,
  mobile drawers and login-scoped streams in the [local preview](../../frontend/README.md#xa-llm-workspace).
- **Boundary:** Runtime projections, Project-scoped RPC/finite Task workbench, static API Reference, access-key login/logout and key issuance, centralized role policy and login-scoped Task observations and operations. Credit account tests cover shared-directory Mock admission, manual adjustments, original-request reconciliation, pagination and late-response isolation; browser acceptance uses Mock then real Server/Redis.
- **Required evidence:** Owner lint, type, test and build checks; a successful build alone does not replace the other checks.
- **Nonclaims:** browser compatibility, visual regression, or protection of a key stored in the tab against hostile scripts.

## independent_consumer

- **Primary proof:** [Independent Runtime Consumer](../../integrations/independent-runtime/consumer/README.md) builds an external Java Caller and two Java Worker applications from the candidate SDK's Maven repository.
- **Local candidate:** the Consumer observes both Provider Workers HOT before the administrator registers the cohort TARGET Pool. RPC preparation initially fails on the Project binding. Adding the Pool to the same Project makes the same preparation succeed. Using the original credential and the two observed Worker IDs, the Caller checks the executor, message and amount against each Host receipt.
- **Delayed execution:** the blue Handler identifies the invoice it is holding. While it is still held, the Caller observes its result as pending. After release, the Caller takes the result under the original message ID and verifies that a second take finds it consumed.
- **Public deployment:** [Public Runtime Acceptance](../../integrations/independent-runtime/consumer/README.md#public-runtime-acceptance) reuses the invoice channel and two stable Java aliases within the nightly mixed fleet. While the only eligible Android App is offline, the ordinary Task and invoices complete and the restricted Task's original Items wait. The returning App completes those Items under its original Worker ID. Receipt, CSV and debit reconciliation belongs to the business Caller. The [hourly canary](../../distribution/server/README.md#hourly-staging-canary) separately checks the standing fleet.
- **Build failure evidence:** when the packaged Caller or Worker fails to build, the runner records a bounded diagnostic in `summary.json`. A recognized Gradle cause and an explicitly reported task are independent evidence. A run stopped here has yet to exercise Worker registration or invoice routing.

## runtime_distribution

- **Primary Owner:** [Server Distribution](../../distribution/server/README.md), [Worker SDK Distribution](../../distribution/worker-sdk/README.md) and [Worker Simulator Kit Distribution](../../distribution/worker-simulator/README.md).
- **Boundary:** publishable archives work outside the checkout and contain only declared runtime/publication boundaries.
- **Required evidence:** Owner archive/launch checks from extracted artifacts, without checkout fallback. The packaged consumer profile also proves with a temporary users file that a created user's issued access key authenticates, survives Runtime restart and is rejected after clearing. The existing Linux lane also runs real Nginx/TLS refusal, administrator access-key forwarding and Worker credential separation, request/connection limits and restart-revocation checks. Its JDK fixture proves HTTP/2 negotiation, the default stream refusal, declared capacity above 128 concurrent streams, original POST bodies received once across GOAWAY, an explicit SNI-selected administrator connection-reuse budget, and HTTP/1.1 fallback; these are mock transport assertions, not a throughput result. It then runs the supplied Runtime with a private administrator key and the extracted same-build Worker Simulator kit as its external Java Host through the gateway. Every finite round uses the kit's shipped round command under an operator granted only the fixture Project `staging-runtime-proof`. The proof independently checks each round Task's owner and terminal state. Test CA trust and hostname verification remain enabled; original internal delivery endpoints stay private.
- **Staging nonclaims:** The Runtime authenticates administrator access keys.
  Trusted gateway credentials alone cannot prove which Worker executed a call.
  Android SDK and App changes use their local/CI proofs. The
  [public device/API witness](../../integrations/android-worker-proof/README.md#public-runtime-deployment-acceptance)
  applies only to an explicitly scoped environment task. Browser interaction
  requires its own evidence. The small archive witness runs locally.
  For explicitly authorized public capacity measurements use
  [Deployed Call Performance](../../TESTING.md#deployed-call-performance).
  The [Loaded public route](#worker_loaded_recovery) is retired.
- **Nonclaims:** OCI deployment or Redis lifecycle; repeated-round soak, scheduling or rate of external kit users.

- **Release Preview handoff:** [Distribution checks](../../distribution/server/README.md#external-host-handoff)
  use temporary installations and mocked HTTP to cover retained configuration,
  pending activation, rollback, report binding, explicit acceptance, cleanup,
  separate HTML entries and private usage reads. Live identity reconciliation,
  browser use, Qwen receipts and public canary require dated deployment evidence.

## docs_contract

- **Primary Owner:** [Docs checker](../../.github/scripts/check_docs.py) for repository contracts and [Frontend](../../frontend/README.md#documentation-site) for the static site.
- **Boundary:** current entrypoints, local files/anchors, documentation navigation, selected retired vocabulary and generated pages/assets at `/docs/`.
- **Required evidence:** checker plus [checker unit tests](../../.github/scripts/test_check_docs.py), VitePress production build and documentation output checks. Current Owner Markdown supplies the site; build identity, internal references and excluded historical/tool content are checked. Semantic agreement still needs Owner/caller and assertion review.
- **Nonclaims:** implementation behavior, Runtime state, successful Worker execution or a fresh passing result from any behavioral proof.

## chat_provider

The [consumer repair](../../xa-llm/acceptance/README.md#consumer-repair)
runs on each selected Gateway PR. One standard Runtime dispatches a real
read, edit and test cycle across two remote Hosts. A controlled HTTPS model
checks the original tool history on the borrowing Host. Verify return to
the preferred instance, cancellation, truncated tool input, zero cross-channel
fallback and independent public and hidden tests. Require seven Usage rows,
six upstream calls and a sealed private Redis observation. The
[selection rules](../../.github/scripts/explain_proof_selection.py) add
checks for the affected boundaries.

The [independent Messages check](../../xa-llm/acceptance/README.md#native-messages)
runs for protocol, admission and accounting changes and on full manual Proof.
Require early text, signed tool history, rejection, truncated-stream failure,
confirmed cancellation and reuse on one independent Worker. Match nine
origin requests to ten Usage rows including one local rejection. In shared
deployments check a single stream and its receipt on the fourth remote Worker
or the built-in replica. Local network state must remain `unknown`.
Chat Release Consumer runs its own independent check against the verified Host ZIP.

[Built-in supply](../../xa-llm/acceptance/README.md#built-in-supply) adds local and mixed
execution to this same candidate proof. Verify SDK receipts, Provider identity,
stopped reconfiguration and the active subset of retained registrations.
The same proof exercises two Host-local API channels, four instance keys and
six overlapping seats. Require original and upstream model names, byte-preserving
outbound replacement, access-filtered metadata, borrow/return evidence and
zero origin requests for unlisted supply and a listed model without supply
from the [channel fixture](../../xa-llm/acceptance/builtin_proof.py).

The [model identity proof](../../xa-llm/acceptance/README.md#model-identity)
starts the offline candidate, checks retained Worker IDs, JSON and SSE
outbound names, and rejects old names. Require zero extra origin calls
on model or channel isolation failures under deterministic occupancy.
For a saturated route or a catalog-only model, correlate the admitted Message
with Usage and require the full five-second wait, no Worker and no upstream
execution. The HTTP status alone cannot establish isolation.
[Operator regressions](../../distribution/server/src/test/python/test_chat_upgrade_host.py)
cover the closed rename pair, private files, dry run and rollback.

Use the [client evidence guide](../../xa-llm/acceptance/README.md#client-evidence)
to distinguish protocol, placement, client behavior and business outcomes.
The [standard Runtime control](../../xa-llm/acceptance/README.md#session-routing-and-pi)
exercises native Messages without session headers, plus model discovery,
exact aliases and optional Provider affinity. Compare verified bindings,
independent origin calls, delivery and reuse. A shared inventory watermark
supplies the Channel. Each Item requests one actual model.

- **Members.** [Directory tests](../../server_jvm/src/test/java/com/xa/mass/server/user/LlmMemberDirectoryTest.java)
  exercise directory upgrades, custom role persistence, reserved permissions, key rotation, concurrency and failed publication.
  The [controlled SDK proof](../../xa-llm/acceptance/README.md#member-access) checks preset and custom delegation,
  cross-Project observer projections, denied operations, two identities sharing capacity and personal usage on the standard Runtime.
- **Usage.** [Owner tests](../../xa-llm/chat-api/src/test/java/com/xa/mass/shortsse/UsageTest.java)
  cover concurrent accounting, caps, filtered reads and redaction. ChatTurnContractTest compares
  disabled, enabled and failing observers. The [standard routing fixture](../../xa-llm/acceptance/README.md#session-routing-and-pi)
  joins usage rows to SDK calls, origins, Worker identity and verified receipts.

- **Standalone consumption.** The [release consumer](../../xa-llm/acceptance/README.md#released-host)
  checks the Host-only ZIP and checksum before downloading Qwen images. The
  candidate JAR must pass the offline check and report its declared Host,
  Provider and replica. A controlled origin exercises qualified IDs and a
  distinct reported model name. The release helper checks the independent
  receipt hash and the same Runtime and JAR across both phases. No outside
  inference credential is used in automation.

- **Overlapping supply.** The [two-Host case](../../xa-llm/acceptance/README.md#shared-capacity)
  in the standard Runtime fixture uses two independent JVMs and controlled HTTPS
  origins. It checks three distinct verified Workers, model-specific dispatch,
  peaks of two and one, cancellation and reuse, isolated exit and same-ID capability
  changes. It records narrow demand waiting on a busy shared slot without imposing a
  scheduling preference. The mixed fixture also verifies loopback and HTTPS execution
  from one JVM. No external provider or subscription is used.


Unit tests check [public baseline](../../xa-llm/acceptance/README.md#run-the-public-baseline)
receipt handling, cancellation races, missing metrics, redaction and statistics
offline. The [public development session](../../xa-llm/acceptance/README.md#public-development-session)
runner targets the earlier 4.23 Runtime and 4.22 Hosts. Check its version and
sample limits before any separately authorized manual use.
The optional second Host check compares the verified connection union, replica
coordinates and exact capabilities. Idle gaps and concurrency target only Qwen.
A separate opt-in external stream records one attempt per selected source.
Gateway responses alone cannot establish vendor billing or execution identity.

The [released coding workload](../../xa-llm/acceptance/README.md#released-coding-workload)
checks cross-Worker tool history and Claude Code file edits against independent
tests. Select proof lanes runs offline budget, fixture and evidence tests on evaluator changes. This runner's
subscription and paid calls require a separately authorized manual run with a
persistent admission ledger. They supply no verdict on staging or other origins.

The independent [XA LLM Hourly](../../xa-llm/acceptance/README.md#quality-and-cost)
plans four two-call Flash tasks and two Qwen probes under a restricted identity.
It checks Worker identity and model against separate external and built-in
supply records. [Offline tests](../../xa-llm/acceptance/test_evaluation.py) cover
both built-in Providers, cross-Host duplicates and unknown or mismatched bindings.
Manual live and scheduled runs share [one allowance per UTC hour](../../xa-llm/acceptance/README.md#operating-hourly).
A successful workflow can skip an already reserved slot. Check `runStatus` and
`evidenceStatus` in `summary.json` before counting samples. For completed runs,
check the mode, task outcomes, price version, usage coverage and actual Worker
transitions. A green workflow alone cannot establish task success, cache
locality or actual charges. PRs use fixtures only.

| Streaming evidence | Independent claim and limits |
| --- | --- |
| [Manual capacity](../../xa-llm/acceptance/capacity/README.md) | The Java performance CLI verifies the pinned release pair, controlled generation, pressure and recovery. Check window validity and attribution. Ingress overrides apply only to the experiment. |
| [Source Nightly](../../xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly) | One actual model, 200 remote and 200 built-in Workers, 2 CPU / 4 GiB Runtime and a test-only 200 Item assignment limit. The [Java runner](../../xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Delivery.java) checks whole tasks, one adaptive probe after a valid main window, recovery and three consecutive short-stream windows. Python owns deployment and artifact handling. Java history starts with matching scheduled records. Stage valid misses before enforcing the 340-slot and 1,000 QPS gates. Fail on invalid measurements, missing evidence, integrity or cleanup errors. |
| [Manual scale](../../xa-llm/acceptance/capacity/README.md#scale-exploration) | One Channel per fresh scope. The same Java generator drives 17 configurations and 35 scan windows. Verify all IDs, idle growth, participation, recovery and receipt integrity. Only fresh repetitions support stable attainment. JVM and Boot own session limits, Frontend owns display. |

[PR selection](../../TESTING.md#ci-gate) runs deterministic fixture, admission, sampling,
accounting, provenance and publishing tests once. Performance scores do not gate PRs or releases.

- **Worker admission.** The standalone Host uses a supply-only XA Mass user in an isolated
  `chat-workers` Provider Group. Verify batched HTTPS Prepare and same-origin WSS, denied Consumer
  registration, denied model use by the supplier, rejection of foreign Worker ownership, and
  revocation on new connections. Exercise a restart without the status file and a restart with
  the same user's rotated key in separate scopes. Each must serve fresh requests on all three
  original IDs in that scope. Basic migration uses a separate
  gateway and scope. Manual Proof checks Provider-mode installation and private key permissions.

- **Native Messages.** The controlled [packaged application](../../xa-llm/acceptance/README.md#native-messages)
  also exercises the official Anthropic client, a fourth independent Worker,
  a long stream, tools and cancellation. External subscription use is manual only.
- **Application consumer.** The [Java CLI](../../xa-llm/acceptance/java/build.gradle)
  verifies Native Messages, Worker identity, complete history and cancellation.
  Invalid credentials and missing Project access must fail before admission.
  Shared capacity, model identity and Qwen reference checks still use the
  [Python client](../../xa-llm/acceptance/requirements-sdk.txt). Record the two SDK versions separately.
- **Primary Owner** is the [Chat Scenario](../../xa-llm/README.md#verification).
- **SDK and Preview identity.** Candidate Preview builds the [application Host](../../xa-llm/README.md#run-both-real-models-locally)
  outside the checkout using the selected candidate SDK. The producer and both Chat consumers
  check its original SDK attempt and ZIP digest, the packaged Host JAR digest and the gateway fixture.
  The application build receipt also records the three resolved SDK JARs.
- **Standalone Host.** The controlled run and the complete manual dual-model run start the candidate
  JAR independently through a loopback HTTPS/WSS gateway. The Runtime has no managed Chat Workers.
  The controlled run checks legacy registrations, restart with a removed status file, one Provider
  starting late and one replica disconnecting. Evidence includes the exercised JAR digest, admitted
  model properties, verified Worker IDs and observed terminals.
- **Transparent reconnect.** With the SDK-backed Host, cut only gamma's physical route
  in an isolated controlled run. Require a visible prefix, upstream cancellation, peer
  completion, local and Runtime disconnect observations and a fresh execution with the
  same Worker ID and process. Verify two Prepare batches, one replacement connection,
  settled local HTTP counters, no replay and a separate Redis witness in the [application evidence](../../xa-llm/acceptance/README.md#standalone-candidate).
- **Streaming liveness.** [Controlled gateway cases](../../xa-llm/acceptance/README.md#connection-liveness)
  run the candidate Host at the SDK's 20-second Ping interval. Verify 65 seconds of
  healthy idle in each fresh scope followed by concurrent first turns or four
  serial turns in either model order. Require one verified receipt and one
  Provider invocation per controlled turn. Keep independent downstream
  and bidirectional silent loss. Require
  dropped bytes, gateway-side termination, verified recovery with the same ID and
  no new Prepare, unaffected peer routes and fresh Provider work. JVM Contracts
  separately compare TCP-only and Ping-enabled connections and check the timeout cause.
- **Standard deployment.** [Shared consumer proof](../../xa-llm/acceptance/README.md#standard-runtime-deployment)
  boots the verified Runtime ZIP with its packaged examples, ingress and Console.
  Check the Console's XA LLM routes and `configurationReadOnly` before the first turn.
  The [three-Provider control](../../xa-llm/acceptance/README.md#session-routing-and-pi)
  covers one Channel, verified first success, same-name Host isolation, parallel borrowing,
  return, caller isolation, expansion and input digests with an explicit 2 MiB limit.
  [Built-in supply](../../xa-llm/acceptance/README.md#built-in-supply) checks the 4 MiB default and 32 MiB configured
  input through both local and remote channels, including rejection above each limit. SDK discovery precedes
  Task creation. Establish a preference through an alias, reuse it under the real ID and
  compare a 1 MiB mapped request at the origin. [Desktop acceptance](../../xa-llm/acceptance/README.md#desktop-gateway)
  runs manually with a separate client and budget. Verify thinking signatures,
  cache usage and tool history without session headers at the controlled origin.
  Matching tests exhaust weighted draw intervals for independent requests and
  borrowing after preferred stock runs out.
  The declaration requires Chat and Runtime observation access and leaves the RPC Task absent.
  Require both existing business catalogs, zero initial Chat Workers, shared user
  access and denied cross-origin operations. A live Basic Worker in the other Group
  advertises the same model. All three original Provider IDs must serve fresh requests
  after Host restart. Observe connection, properties and first binding separately,
  then require a visible HTTPS prefix before Stop and an unaffected peer.
- **Release delivery.** Complete manual Proof packages the exact candidate Host JAR with the
  single-machine installer. On a fresh runner, verify the original internal CLI ZIP
  and run the standalone gateway and shared capacity checks before downloading
  either image. Then install the same JAR and run the dual model workload.
  Bind the Runtime ZIP and Server JAR, Worker SDK, Preview Host, CLI digest, client versions and images
  to their original producers. Its small receipt identifies the hashes promoted
  to the [Host release](../../distribution/server/RELEASE-4.19.md). Failed runs can retain a
  separate [diagnostic summary](../../xa-llm/acceptance/README.md#released-host) for investigation.
- **Required evidence.** The two Preview regressions consume the same verified Preview candidate. The
  controlled two-model run observes all three Workers' admitted model properties, exact Worker
  selection, cross-Worker history, an independent 1.7B turn during 0.6B contention and isolated
  reader closure. The official client observes model, HTTP status and response
  identity. Both assemblies check 503, truncation, paused supply, outage isolation and
  [Stop followed by immediate reuse](../../xa-llm/acceptance/README.md#single-replica-recovery).
  Standard Runtime pairs normal, rejected and truncated executions with fresh calls
  on the sole eligible replica. Preview independently checks failure forwarding on the other origin.
  Two real calls separated by 6.5 seconds must increase prompt counters and return
  to idle. Require the expected Worker and native message_stop for a complete stream.
  The Gateway checks the internal Worker digest before releasing that event.
  The isolated Redis witness checks synthetic input and test credentials.
- **Provider HTTP lifecycle.** [Loopback inference checks](../../xa-llm/acceptance/README.md#provider-http-connections)
  verify fresh connections, no replay after a lost response and cancellation isolation
  on a shared client in the Host tests. The dual-model consumer checks eight short turns
  per model with immediate controls and 5.5, 6.5, 8 and 11 second waits. Require the
  correct Worker binding, work on only the selected Provider and intact delivery.
  Preserve the failing sample and any observed Worker failure cause.
- **Single-replica recovery.** [Controlled gamma turns](../../xa-llm/acceptance/README.md#single-replica-recovery)
  check fresh binding and output on the same Worker after HTTP reader departure,
  normal completion, refusal and truncation. The installed dual-model run observes
  one reader close, Provider idle and independent real work on the next turn.
- **Scope.** The summary records the observed stage and terminal outcome under the current short
  execution window. A deadline after observed real inference is recorded as incomplete. The
  [manual two-model run and built-in browser checks](../../xa-llm/acceptance/README.md)
  cover independently running Providers, real inference overlap where observed, an upstream
  outage, and Console interactions. The generic short-stream contract lives in
  [Runtime Boundary](#runtime_boundary).

## product_coexistence

Product Coexistence consumes the verified Preview ZIP, checks its producer commit, attempt and digest, and launches an isolated Runtime. Its manual small run builds a candidate locally. The manual Messages sending workload stages the product from source.

**Primary Owner:** [Scenario Coexistence](../../integrations/scenario-coexistence/README.md).
[Batch Checks](../../scenarios/batch-checks-jvm/README.md#装配与证明) owns its additional
finite scenario within this lane.

The [Boot composition proof](../../server_boot_jvm/README.md#build-and-verification)
rejects a wrong model property, a misbound function and a literal `$order`
dimension before serving. Compatible deployments expose the catalog without
Workers or an inference Task. [Chat Provider](#chat_provider) separately checks
the actual SDK request, Worker binding and verified receipt.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| Documentation delivery | The shared-products `functional` scenario checks the documentation entry, first-task page and local assets against the freshly extracted Preview ZIP (and local source runs). It compares the served bytes and build identity and requires 404 for missing resources. |
| Consumer business defaults | Consumer loads Batch Checks and Messages from valid external configuration without explicit enable overrides. Zero-Worker startup permits Catalog and finite input operations without creating Worker processes or implicit business Tasks; later Java Workers exercise both business paths and retained configuration/data. Single-business and raw consumer fixtures explicitly disable unused businesses and retain their original isolation assertions. |
| Shared business execution | A generic finite probe and a held Messages receipt share an inventory-selected Worker. The Host records which replica completed the probe. Product Messages creates application-bound Tasks using Messaging Pool only; three-Group US/ANY execution proves actual application/Group/country relationships while Messages/Batch Checks have no preprovisioned RPC Tasks. Text Workers confirm sends without automatic receipts; explicitly configured lab-json fixtures retain strict JSON rejection. No competing-supply fairness claim is made. |
| Later observations and uncertainty | Receipts remain correlated after Task completion/closure and duplicate or reordered feedback. The same Worker loses its held receipt on stop. After restart, the old Task retains its result, old recipient actions are rejected, and a fresh send on that Worker reaches DELIVERED. Partial real append leaves submission uncertain without approval/recreation. A delayed execution Result cannot erase a newer recipient reply. |
| Bounded optional observations | Reporter/observation/held/callback capacity does not gate confirmed sending. Short-window HTTP/Worker fixtures prove expiration and continued work; this does not extend Item retention or create reliable receipts. |
| Explicit Messages sending | Optional messages-send-100k workload verifies 105000 messages and 51 Tasks through independent receiver acceptance fingerprints, complete Results and Item states, without receipts. It is separate from 100000-recipient import and the 12000-message mixed receipt workload. |
| Batch Checks execution | Python starts the source or extracted Preview and invokes the external Java harness. The harness calls the Runtime SDK, correlates Workers across App A/B registration and independently recomputes hashes and delays. Demo executes carrier, uint32-prime and MD5-prefix capabilities via Any. Fixed carrier vectors, a sieve with boundary cases and JDK message digests check raw Results, Item states, bounded previews and the complete CSV. [Boot integration proof](../../server_boot_jvm/src/test/java/com/xa/mass/serverboot/BatchChecksIntegrationTest.java) covers custom protocol/configuration activation, witnessed failures, late success, creator access and carrier/text verdicts and CSV through finite archival. |
| Batch Checks authenticated callers | Boot HTTP/Redis proof checks access-key directory admission, Project revocation/restoration, role changes, creator-based operator reads/actions, admin access and creator retention after restart. Focused scenario tests prove refusal before file/results/storage effects and user-range directory reads. The source and extracted-ZIP runners use seeded directory users. These assertions cover Runtime access-key authentication and authorization in the fixture. |
| Projection before Results | Handler barriers establish actual allocation identities/times and Platform Properties before success/failure/late Reports; properties survive restart. This is evidence of projection, not reliable execution counting. |
| Configuration persistence and reload | Boot HTTP/Redis/Worker proof saves App C without changing the running Catalog, rejects missing host resources, then restarts from the same JSON file and executes C using its saved binding. External deployment proof also deletes a check and changes one checkId's Group and contract across new-scope restarts, verifying raw Items/Results, business answers and CSV. Removing the configuration file does not stop the existing runtime flow. |
| New check on an installed contract | The Java workload saves a fresh check through the administrator API. Stale activation and unsatisfied host dependencies leave the current Catalog in service. Explicit activation of the valid fingerprint makes the new check usable immediately and the operator executes it before restart. After restart with the same configuration, Host and Redis scope, old-check controls execute on country-only and device-only Workers while the new task remains pending. Restoring one Worker property lets its original Items reach matched, unmatched and failed outcomes. The proof checks their IDs, raw Results, debit and three CSV exports. [Workload and limits](../../scenarios/batch-checks-jvm/README.md#配置新增检查项的端到端验收) |
| Host binding independence | WorkerGroupBindingsIntegrationTest uses config-only Group C, custom Pool/function/field names and existing Simulator MD5 handlers through real HTTP/Redis/Worker. With no Batch Checks it runs raw finite Items and observes only selected events; with the Scenario it imports 23 seeds into three Items and exports 23 answers. Source observation/Item/Result witnesses remain independent; it does not claim exactly-once execution. |
| Assignment-window qualification | A real nonempty qualification rejection must precede execution after a window transition and candidate recycling. Empty stock or a busy Worker is insufficient evidence. Deterministic functions own exact/delayed/missing-projection cases; Redis Owner owns refill snapshot budgets, read-failure non-admission and take without Facts reads. |

**Evidence:** the linked scenario workloads, thresholds, deadlines and public
business/Runtime/Lab API oracles. [TESTING](../../TESTING.md) owns source/ZIP
selection, explicit larger-workload commands and the standalone scheduled
`.github/workflows/scenario-nightly.yml` lane (1,000-Worker-per-Group Batch Checks
window/batch/perturbation and 10k/100k finite retention outside PR Proof Gate). Generic Score/Result transitions
remain Redis Owner/Runtime Boundary claims.

**Nonclaims:** reliable receipts across failure, business-state restart recovery,
third-party sending, chat history, maximum capacity, fixed throughput, per-Task or
cross-Pool fairness, starvation freedom under insufficient supply, reliable
projection counts or strict quotas. Batch Checks additionally makes no exact
distribution, fixed-executor or single-execution claim.

## Platform proof configuration

The external `integrations/worker_proof_support/platform-runtime.yaml` is a
test fixture shared by existing Worker proofs and Runtime archive acceptance.
The raw RPC Result memory fixture declares its own targeted Project bound to `demo-sim`. Business and platform
proofs are assembled independently.

## RPC Result consumption

`RpcResultConsumptionRedisIntegrationTest` proves bounded atomic take, concurrent
consumers/writers, complete-batch corruption rejection, RPC-only write-refreshed
idle expiration and preservation of Item/Task resources. Focused Call tests prove
submit-only IDs are not consumed by mixed batches. Access and Runtime Boundary
proofs cover the consuming HTTP route and original-ID receipts without execution
resubmission.

The explicit [RPC Result memory proof](../../integrations/scenario-coexistence/README.md#rpc-result-memory-proof)
uses 10,000 HTTP calls through real Workers in a new scope, records Result HASH
fields/bytes, HTTP batch latency and Redis PING latency, then verifies short-test
idle expiry and subsequent writes on the same Task. The fixed workload establishes no platform capacity or RSS-release guarantee.

## Local runtime composition witness

Distribution owns the unified source and packaged Preview launch lifecycle.
The Runtime Distribution lane runs coordinate/precedence/environment and cleanup
contracts; Product Coexistence retains the packaged Preview witness. Android Host
runs local App lifecycle tests and the existing Android proof closes actual device
execution. Simulator quantity-mode tests own retained inventory growth and subset
selection. These checks do not establish throughput, permanent Android background
liveness or Pool eligibility merely from successful startup.
