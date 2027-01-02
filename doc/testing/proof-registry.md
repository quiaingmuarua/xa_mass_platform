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

Shared Task admission is a Server Owner claim: access-key authenticated callers, stored ownership/input ownership, request-correlated creation, full-batch statistics preflight and guarded finite approval. Scenario proofs retain business conversion/content oracles while using the common Task management routes. Authentication of browser sessions is covered separately below. These Task assertions cover neither an operation-history store nor historical migration.

**Primary Owner:** each touched JVM module; CI aggregates their deterministic
contracts and architecture guards.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| [Managed Result observation](../../server_jvm/README.md#managed-task-call) | Server tests cover mixed local and servlet recipients, independent admission, wake and fallback, cancellation before and during consumption, uncertain takes and shutdown. Short SSE and Chat Provider exercise receipt handoff over the real execution path. |
| [Local streaming RPC](../../server_jvm/README.md#local-streaming-rpc) | Server exercises single-reader callbacks without Servlet, bounded reservations, verified route and private receipt admission. Runtime Boundary exercises a standalone raw caller. Chat Provider checks private delivery, native responses and consumer outcomes. |
| [XA LLM resource admission](../../xa-llm/deployment/README.md#resource-admission) | CodingSessionTest checks model and affinity dimensions. ChatTurnContractTest verifies one binding lookup, actual model queries and shared refill without Task preparation. ScenarioArchitectureTest protects the application boundary. |
| [Model library](../../xa-llm/README.md#model-library-json) | ModelLibraryTest checks PostgreSQL batch rollback, revision conflicts, clearing and restart. ConsumptionTest checks that a profile edit preserves a pending Key grant and admitted terms. ChatTurnContractTest verifies scoped model facts and explicit overrides. RuntimeDatabaseTest verifies migration of existing models. |
| [Desktop client and keys](../../xa-llm/acceptance/README.md#desktop-gateway) | DesktopTest checks eligibility before pagination and submission. ConsumptionTest protects ordered migration, target confirmation, withdrawal and restart. The workspace checks client, actual and outbound names in one form, explicit maker registration, recovery after partial saves, preservation of unrelated aliases, shared entry confirmation, legacy links, key selection and revocation. Verify real Desktop separately from SDK and proxy tests. |
| [Invited signup](../../xa-llm/README.md#invited-customers) | PlatformWalletTest verifies competing transfers, rollback and unknown commits. The [packaged Usage proof](../../xa-llm/acceptance/README.md#persistent-usage) follows direct and agent links through verified identity, first Key, model delivery, attribution, budget, replay and recovery. |
| [Browser login](../../server_jvm/README.md#browser-login) | BrowserSessionsTest controls expiry and capacity. PostgresUserDirectoryTest covers competing links, independent credentials, restart and disabled users. The [packaged Usage check](../../xa-llm/acceptance/README.md#personal-consumption) uses private OAuth and OIDC exchanges, TLS and browser tabs. Public provider configuration needs separate authorized acceptance. |
| [Personal consumption](../../xa-llm/acceptance/README.md#personal-consumption) | ConsumptionTest checks whole and selected grants, independent key routes per maker, single membership, reviewed updates, stale private delivery, offline cutover (CatalogMigrationTest), secret lifetime and withdrawn approvals. AccessKeyFilterTest and PrivateStreamTest fence operation and route scope. Workspace tests check selection, projection, pause, limits and reset. SettlementTest covers idempotent Key debits and revocation during background writes. The packaged Usage proof checks browser rotation, restart, recovery and denial before upstream execution. Run the controlled two-channel check for physical delivery claims. |
| [Qualified channel cutover](../../xa-llm/acceptance/README.md#qualified-channel-cutover) | QualifiedChannelsTest checks append-only mappings, approvals, fingerprints and durable retirement. Distribution tests check reviewed candidate files. The isolated ZIP and two-Host exercise covers rejection of platform inference, personal credentials, exact HTTPS destinations, withheld delivery, Manager resize, capacity installation and Basic rollback. It does not establish real gateway routing or provider throughput. |
| [XA LLM supply configuration](../../xa-llm/acceptance/README.md#built-in-supply) | ProviderChannelTest checks file parsers and disclosure. ManagedSupplyTest and SupplyControllerTest cover storage, destination policy, permissions and one-shot verification. Boot checks OpenAPI. Workspace tests cover access, exports, fragments, import, management and sample differences. BuiltInWorkerDeliveryAdapterTest and StreamSessionsTest exercise withdrawal, late binding and terminal sends. The local Runtime Boundary checks 200 identities and manual pause. Chat Provider checks managed channels and independent supplier Hosts. Separate browser checks cover real downloads and managed HTTPS execution. The [definition checks](../../xa-llm/acceptance/README.md#global-definitions) cover independent storage, per-instance authentication, disjoint mapping adoption and mixed Host versions. |
| [XA LLM remote instance management](../../xa-llm/acceptance/README.md#remote-instance-management) | RemoteHostTest covers source drift, credential boundaries and repeated edits. WorkerStreamsTest checks drain through terminal delivery. The local two-Host check covers targeted operations, restart and stale revisions. Its browser option verifies the persisted model subset after two editors conflict. The optional 100-slot Host check includes the additional Manager connection. StreamSessionsTest checks the aggregate delivery budget and the per-stream bound. JavaWorkerPlatformTest checks bounded virtual starts and shutdown. |
| Staging Canary configuration and verdicts | The Distribution Canary suite reads the deployed configuration template and uses controlled replies to check restricted routing, executor identity, result correlation, CSV contents and the original debit. The [hourly run](../../distribution/server/README.md#hourly-staging-canary) checks live Worker IDs, connection and scheduling state with a separate observer. It verifies executors against reviewed target cohorts and reconciles the operator debit. Private profile changes require a fresh snapshot. |
| Matching admission and correlation | Complete Catalog admission precedes resource access; immutable queries are normalized once and correlated in input order. Unsupported inputs fail, IDs remain call-local, and address/exclusion filtering does not trigger replacement takes. |
| Pool and function effects | Immutable occurrences include equal-value reinsertion; concurrent consumption/capacity, Group isolation and lazy expiry remain local. Earlier function/Pool effects survive later failure. Failed refill qualification admits no stock; declared fixed-window rules qualify independent Pools at refill, and its take performs no Facts read. |
| Fixed Matching composition | Properties, Catalog and refill coordination retain distinct responsibilities, one stable interface pair and independently closed connection. No-Pool Identity/Phone need no startup I/O; failed startup never closes the Server-owned client. Literal Proof values, ALL/PAGED rotation and empty-demand cursor cleanup do not imply deduplication or background expiry. |
| Pacer assignment and budgets | Independent roots and single-flight Producers preserve raw-row charging, deficit bounds, round remainders and independent supply/recycling rotation. Candidateization precedes qualification, each successful candidateization is supplied once and admitted to at most one Pool, and no substitute discovery occurs. Strict/current acquisition remain separate; only TRANSITIONED with the returned fence permits Item claim, without fallback or compensation. |
| Observation handoff | Notification follows execution acquisition and Item claim but precedes publication; sink failure cannot control dispatch. Unmatched Group/event notices are rejected before queue admission/diagnostics. Bounded saturation, immutable routing, one enqueue and per-handler-instance batching preserve receipt order. |
| Projection and receiver lifecycle | Worker ordering, duplicate/unsorted times, local patch visibility and overlapping-field precedence survive grouping into bounded reads and one patch per Worker per drain. Read/compute/write/handler failures are isolated without replay. Duplicate registration, stop checks before later handlers/writes, close timeout and restart only after old-thread exit are tested; pure handlers own no lifecycle. |
| RPC consumption and timeout handoff | Controlled races prove timeout-first skips consumption and take-first includes obtained entries before completing timeout, including partial/empty/failing probes. Unrelated Registry admission and timeout remain independent of the blocked take. Real servlet callbacks cover platform and virtual threads; Redis atomicity and client receipt are separate claims. |
| Host window bindings and projection | Strict named windows with required paired feedback, explicit Group enablement, Group overrides, duplicate selection/output rejection, and the union of known dependency reads. Window arithmetic, invalid values, older observations and restart continuation retain a lossy projection, not execution counting or an admission quota. |
| Group window scope | Project Task admission and Pool Group enablement are independent. A/B/C real Host fixtures change each scope separately, check the allowed intersection, paired activation and directed-event feedback. No Project stock, quota or pool-consumption accounting is claimed. |
| Batch Checks configuration | PostgreSQL configuration ownership, checkId-keyed checks, content-fingerprint comparison, one-time initialization, transaction rollback and readback after uncertain saves. Named check types/seed types, parameter replacement and immutable Task snapshot interpretation. Shared Groups merge Scenario requirements; host declarations separately select feedback events. Configured seed grouping preserves ordered group replay identity, Item counts and per-seed answers/CSV; real batch carrier/MD5 witnesses, malformed-group exclusion and archive readback retain separate evidence. Runtime identities and execution state remain in Redis; this is not a historical Task store. |

[Candidate selection](../../kernel_pacer_jvm/src/test/java/com/xa/mass/kernel/pacer/dispatch/WorkerCandidateSelectionPolicyTest.java)
checks the original selectors, one Matching take, opaque Worker/Score pairs and
batched address lookup. The [dispatch boundary](../../kernel_pacer_jvm/src/test/java/com/xa/mass/kernel/pacer/dispatch/DispatchMechanismBoundaryTest.java)
checks Owner dependencies and Score opacity independently.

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
| Service points | PlatformWalletTest and SettlementTest use PG 17 to verify concurrent adjustment replay, pending spend, conditional correction, debt, aggregate settlement rollback, duplicate calls, mismatched evidence and restart. The wallet proof injects connection acquisition failure, rollback, lost COMMIT reply and pool return failure. MeteringTest checks a rolling five-event window, mode isolation, concurrent completions, diagnostic eviction and fixed expiry under a controlled clock. SettlementTest checks unbillable reasons, no debit, restart and precise capacity refusals. The packaged Usage proof compares real delivery with account debits and a restored database. |
| [Wallet reconciliation](../../server_jvm/README.md#wallet-reconciliation) | PlatformWalletTest checks one statement per batch and clock sampling after a blocked account. WalletReconciliationTest covers offsetting omissions, sequence discontinuity, date carry, rollback and scoped paging. SettlementTest checks delayed posting, replay holes, old periods, raw verification, rebuild and lag. The packaged Usage journey injects a balanced gross discrepancy in a disposable database, drills to the adjustment and checks invitation conservation and backup restoration. |
| Batch Checks points | BatchChecksIntegrationTest exercises actual seed counts, two kinds of lost response, rejection replay, model charges pending during a purchase, unique successful purchase, rollback, purge and restart. BatchPriceMigrationTest checks archived prices and inactive imported prices. PointCutoverTest covers the V11 live preview, stopped archive and repeated migration. TaskCreditRedisIntegrationTest covers the opaque scoped intent and unknown legacy receipts. BatchChecksIntegrationTest exercises blocked import, closure and competing request during an unconfirmed purchase, then verifies that a confirmed retry only reads the existing receipt. CreditAccountRedisIntegrationTest preserves the historical Redis fixture contract only. |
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
proves PostgreSQL publication/reuse, complete input retention, explicit Runtime read refusal,
expiry with and without still-retained history, resumed cleanup and fresh execution identity
after conditional creation-association removal. TaskHistoryStoreTest uses isolated PostgreSQL 17 databases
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
retains its workload and reports Redis memory, PostgreSQL relation size, publication latency and
process memory separately; RSS/file-size reduction is not required. Export equality preserves
all rows and multiplicities without assuming traversal order. Controlled clocks own 30d expiry;
the real workload proves independent history survives the Runtime purge.
Closed raw RPC channel coverage additionally proves immediate conditional slot
release, a fresh channel identity, purge-only Redis cleanup without PostgreSQL rows,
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

[Shared text Workers](../../server_boot_jvm/src/test/java/com/xa/mass/serverboot/SharedTextWorkersTest.java)
exercise a real managed Host through native Messages and Responses on
the same authorized Key. Check exact Worker identity, both orders of
mutual exclusion, cancellation, recovery after upstream failure and mixed
protocol/model subsets with the eligible instance offline. Observe actual
upstream requests and charge outcomes. The [100-Worker run](../../xa-llm/acceptance/README.md#shared-text-capacity)
is an independent capacity experiment. Ordinary PRs run the small case.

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
| Raw finite Task and Project lifecycle | The administrator creates a Project, binds and registers a Group. Its operator discovers only that Project, reads the registered event, submits a finite Task to the WebSocket Worker by ID and verifies the executor and raw output in preview and JSONL. After the last Project withdrawal the same key resolves to the same member with no grants and cannot read the directory, Project, Groups or Tasks. The completed Task retains its owner and blocks deletion (`409/18015`) until retention reclaims it, then deletion returns `204`. A separate Pool case exercises the same Handler via `worker.any`. |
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
- **Packaged delivery witness:** the schema-3 kit retains `acceptance/run_loaded.py` and its compiled Harness (verified by the distribution archive contract tests). Runtime Distribution no longer invokes this retired public-route diagnostic in CI; local loaded recovery belongs to this nightly/manual workflow.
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

An application-only change can select the Batch Checks or Messages suite.
Keep mixed supply, device preflight, the complete selected restart chain and
cleanup. Both check provenance for all four demo APKs and install only the one
they exercise. The three extra demo apps and their ports belong to triad
recovery. An independent consumer change alone runs mixed supply with its own
TLS APKs. Changes to shared inputs and full manual Proof select all phases.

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
- **Stage routing:** on PRs, non-Android core scheduling/Server/Transport changes select `android_suite=mixed` as a single real hot-path fallback (TLS + Java + three lab apps + outage/original-workerId recovery + Batch Checks + RPC, without Android APK Assembly). Targeted `messages` and `batch-checks` PRs run only their respective Debug App demo suites. Android-owned paths, shared build/CI infrastructure and manual Proof run `all`.
- **Evidence:** the Owner's complete Debug App and Triad scenarios using the same candidate ZIP pair and independently built APKs, plus an RPC Android digest-content witness. The fixture uses the consumer profile, DEFAULT Pacer and the explicit `android-demo` Project.
- **Nonclaims:** throughput, Handler concurrency, exact connection attempts/transient Scores, Item finality across process loss, general UI coverage beyond the Messages interactions, arbitrary replicas, dynamic Properties mutation end to end, multi-device compatibility, cached-process survival, Doze/OEM policy or physical-device background behavior.

## frontend

- **Primary Owner:** [Frontend](../../frontend/README.md).
- [Console directory](../../frontend/tests/user-directory-source.test.ts) checks login independent
  of directory availability, shared reads, refresh, failed permissions and stale results.
- [Project reads](../../frontend/tests/project-tasks.test.ts) cover Mock discovery
  and Task scope, denied HTTP snapshots, transient errors and late reads after logout.
- [Workspace requests](../../xa-llm/web/tests/workspace.test.ts) exercise the chosen Key across
  history, analysis, recent calls and browser navigation. They check the write and read
  counts for common edits, assignment review, one-time credentials and uncertain writes.
  A Codex handoff retains Responses through a Key change. A fresh guide with
  multiple eligible Keys waits for a choice. [Chat session tests](../../xa-llm/web/tests/chat-session.test.ts)
  distinguish clearing data from switching conversations, including stopped
  tool callbacks, retained drafts and the following request’s exact context.
  [HTTP operations](../../xa-llm/web/tests/http-operations.ts) match methods and paths actually
  sent by those tests against OpenAPI, including Credits, invitations and Key lifecycle.
  [Schema and protocol checks](../../xa-llm/web/tests/openapi-contract.test.ts) cover additional
  contracts. The recorded requests cover the journeys executed in the suite.
- [Entry recovery](../../frontend/tests/entry-recovery.test.ts) covers missing modules,
  slow startup and a failed lazy import with mounted work. [Boot composition](../../server_boot_jvm/README.md#build-and-verification)
  exercises conditional requests to built pages and cache headers on their bundles.
- **XA LLM.** [Workspace tests](../../xa-llm/web/tests/workspace.test.ts) cover role-scoped reads,
  Host-scoped Provider counts, separate built-in service and remote Host views,
  cross-Host search, paging and instance-only results for 200 simulated remote
  accounts. Provider reads skip connection and scheduling queries. Definition
  lists skip Worker samples and managed Host reads. Coverage includes
  single-transaction model imports, mixed suggestions and pasted IDs, duplicate and
  ownership checks, stale review and readback after a lost response. Model library
  and OpenAPI tests check the same document, capability fields, scoped exports and
  explicit clearing of local overrides. The workspace also covers full channel templates,
  preconfigured channels without implicit grants or accounts, multi-maker
  selection, removal and restoration of edited outbound names, independent
  account subsets and checking the adopted target before credential submission.
  The suite also checks explicit personal channel selection, exact model
  coverage, the first copied model-specific command, channel changes and credential-file ownership,
  local filtering, read-only observer details,
  alias search and copy, eligible integration examples, model selection during streaming,
  bounded samples, binding comparisons, missing and stale observations, usage scope, paging and cancellation of stale reads.
  The [API-mode group tests](../../xa-llm/web/tests/group-grants.test.ts) cover
  single-group replacement, one channel per maker on each key, explicit model subsets,
  recommendation without authorization, stale edits, suspension, restoration,
  unchanged destinations for dispatched calls and explicit reselection on the same key.
  The [consumption group tests](../../xa-llm/web/tests/consumption-groups.test.ts)
  exercise the Mock transport with immutable Key membership, maker-specific
  destinations, per-member group concurrency, explicit restoration, admission
  pricing and historical debits. Walk through the [local consumer journey](../../frontend/README.md#fixed-consumption-groups-in-the-local-demo)
  across two logins. Mock receipts cover simulated delivery and accounting only.
  Use the controlled Host proof for real delivery.
  The trace checks separate consumer details from observed routing, scope Host-local
  instances and keep unassigned calls visible. [Recent usage measurements](../../xa-llm/web/tests/usage-metrics.test.ts)
  check cursor continuity, sample boundaries, first-text P90, median end-to-end
  speed and token-weighted cache reads with incomplete reports.
  [Resource experience](../../xa-llm/web/tests/resource-experience.test.ts) checks
  safe return links, channel isolation, bounded samples, registration independent
  of supply, chat eligibility across clients, video exclusion and immutable
  personal call evidence.
  [Provider onboarding](../../xa-llm/web/tests/provider-onboarding.test.ts)
  checks preset targets, atomic batch registration, stale drafts, independent accounts,
  explicit grants and the channel-wide key scope. The separate
  [controlled browser check](../../xa-llm/acceptance/README.md#provider-onboarding-in-the-browser)
  follows production setup through the Host, Playground, SDK and Usage.
  Verify both creation orders, mapping changes, withdrawal and restoration,
  personal Usage links and identity changes in the interactive preview. Use
  the controlled Runtime for actual reads, redaction and stream correlation.
  Scheduling tests separate redacted pool totals, empty inventory and unavailable reads.
  [Project enrollment](../../xa-llm/web/tests/project-enrollment.test.ts) follows a supplier,
  manager, agent and customer through the shared demo directory. Verify the chosen
  Host, credential ownership, stream receipt, reloaded roster and exclusion of
  private text and secrets from tab storage. Only the controlled Runtime proves real delivery.
  Console tests cover old links, Mock isolation, restricted handoff after `/me`, role changes on refresh,
  management write revocation and late 401 responses from earlier logins. Verify both applications,
  mobile drawers and login-scoped streams in the [local preview](../../frontend/README.md#xa-llm-workspace).
- **Boundary:** Runtime projections, Project-scoped RPC/finite Task workbench, static API Reference, access-key login/logout and key issuance, centralized role policy and login-scoped Task observations and operations. Credit account tests cover shared-directory Mock admission, exact decimal adjustments and original-request reconciliation; browser acceptance uses Mock then real Server/Redis.
- **Required evidence:** Owner lint, type, test and build checks; a successful build alone does not replace the other checks.
- **Nonclaims:** browser compatibility, visual regression, or protection of a key stored in the tab against hostile scripts.

## independent_consumer

- **Primary proof:** [Independent Runtime Consumer](../../integrations/independent-runtime/consumer/README.md) builds an external Java Caller and two Java Worker applications from the candidate SDK's Maven repository.
- **Local candidate:** the Consumer observes both Provider Workers HOT before the administrator registers the cohort TARGET Pool. RPC preparation initially fails on the Project binding. Adding the Pool to the same Project makes the same preparation succeed. Using the original credential and the two observed Worker IDs, the Caller checks the executor, message and amount against each Host receipt.
- **Delayed execution:** the blue Handler identifies the invoice it is holding. While it is still held, the Caller observes its result as pending. After release, the Caller takes the result under the original message ID and verifies that a second take finds it consumed.
- **Public deployment:** [Public Runtime Acceptance](../../integrations/independent-runtime/consumer/README.md#public-runtime-acceptance) reuses the invoice channel and two stable Java aliases within the nightly mixed fleet. While the only eligible Android App is offline, the ordinary Task and invoices complete and the restricted Task's original Items wait. The returning App completes those Items under its original Worker ID. Receipt, CSV and debit reconciliation belongs to the business Caller. The [hourly canary](../../distribution/server/README.md#hourly-staging-canary) separately checks the standing fleet.
- **Build failure evidence:** when the packaged Caller or Worker fails to build, the runner records a bounded diagnostic in `summary.json`. A recognized Gradle cause and an explicitly reported task are independent evidence. A run stopped here has yet to exercise Worker registration or invoice routing.

## runtime_distribution

All four [distribution stages](../../TESTING.md#reading-the-selected-stages)
(`package`, `installation`, `gateway`, `all`) check the two packaged Runtime
profiles and one real packaged TLS Simulator hot-path round (`--simulator-home`).
`installation` and `all` additionally run offline PostgreSQL import and systemd
deployment proofs. `gateway` and `all` additionally run the raw
`staging_ingress` proxy proof together with packaged TLS revocation/reconnect
checks (`--staging-ingress`); the raw socket and packaged Worker checks use
separate ports and logs so their observation windows can overlap.

The packaged Simulator kit retains `acceptance/performance/` (verified by
`test_archive_tools.py`), while open-loop 500/s RPC throughput/latency
measurement, source trends and A/B comparisons belong exclusively to Nightly
[Worker Call Performance](#worker_call_performance) rather than Runtime
Distribution CI.

RuntimeDatabaseTest exercises V24 → V25 with existing Messages, Responses
and video routes, group references, a pinned Host snapshot and interrupted
conversion. Keep the authentication and billing checks below.
The [Forward Upgrade job](../../distribution/server/README.md#forward-upgrade-proof)
resolves the immutable source tag and checks release ID, commits, ZIP hashes and
producer attempt. A previous install exercises enabled and revoked identities,
customer assignment, spent Key, wallet, Task charge and registered Workers.
For V17 the source includes external bindings, ordinary Project combinations,
a delegated issuer and a customer reader. The proof compares old accounts
with only the expected `operator` to `member` substitution. It checks grant
conflicts before drain, named observation, old credentials, a newly created
member, rejection of the old binary and cold restart.
A fresh working directory and clean environment use the new ZIP, dry run,
approved inputs, real HTTPS and local services. The installed client reuses
the [CI member calls](../../xa-llm/acceptance/member_calls.py) and Operator Journey's
delivery checks. The original simulator, browser and origin ledger remain in CI.
Independent assertions cover
the protected old assets, two new origin responses, field parity between
live and persisted Usage for the two calls, cleanup, one recovery
point, unchanged PID on repetition and no duplicate debit. The job emits
`forward.json`. Price cutover, deliberate interruption after delivery and
independent operator trials use the same fixture as targeted extensions.
This tests a local host, with external connectivity and public reachability
left to environment operations.

The [gateway proof](../../distribution/server/staging_ingress/proof.py) checks
that public HTTP application requests never reach the backend, ACME remains
available and client forwarding headers are replaced. The [packaged Runtime
proof](../../distribution/server/staging_runtime_proof.py) also checks that direct
HTTP fails before authentication, including with a valid administrator key and
a client-supplied HTTPS declaration. The same key must work through the TLS portal.

The Runtime archive checker resolves local operator links against the unpacked
file names and Markdown headings. The optional two-Host exercise verifies a
pending pair of public Messages JSON and SSE receipts before approval, compares both
Message ID digests, confirms the activation without a hand-written evidence
file, and verifies committed history across restart without repeating inference.

- **Single-host delivery:** [deployment_proof.py](../../distribution/server/deployment_proof.py) consumes the candidate ZIP in a private Linux network namespace and uses actual systemd, Nginx, PG 17 and Redis. Check client disconnect, mutual exclusion, ten no-change runs, issued login, certificate and port changes, missing supply and restricted public access. A synthetic later version adds one migration, interrupts the installer after commit, checks recovery reuse and exercises compatible and incompatible program rollback. It is a compatibility fixture without a Production baseline.
- **Targeted extensions:** pass an independent LLM Host JAR to the same proof for browser login, two registered Managers, controlled HTTPS calls and historical receipts. `--scale` additionally measures an isolated million-row synthetic backup, restore and no-change path. The v4.29.0 [legacy proof](../../xa-llm/acceptance/postgres_legacy_proof.py) with `--deploy-import` hands the verified import to the packaged installer. With an independent Host JAR, the proof also holds ordinary traffic closed across repeated deployment and a real Runtime restart, then rechecks the same two committed calls. These are separate claims from the base CI lane.
- **Primary Owner:** [Server Distribution](../../distribution/server/README.md), [Worker SDK Distribution](../../distribution/worker-sdk/README.md) and [Worker Simulator Kit Distribution](../../distribution/worker-simulator/README.md).
- **Boundary:** publishable archives work outside the checkout and contain only declared runtime/publication boundaries.
- **All stages (`package`, `installation`, `gateway`, `all`):** launch from extracted artifacts without a checkout fallback.
  In the seeded PostgreSQL consumer profile, a new user starts disabled.
  The issued key survives restart. Clearing the only login returns 409 and
  leaves the key valid. Suspension makes it unusable.
  The extracted same-build Simulator kit connects as an external Java Host
  through its own TLS gateway and completes one packaged hot-path round with
  a member scoped to `staging-runtime-proof` and an explicit `runtime.view`
  grant for fleet diagnostics, checking each Task's owner and terminal state
  with CA trust and hostname verification enabled and internal delivery
  endpoints private.
- **Gateway stage (`gateway`, `all`):** prove Nginx/TLS refusal, administrator access-key
  forwarding, Worker credential separation, request and connection limits,
  and revocation after restart (including Simulator reconnect under a replacement
  key). The JDK fixture checks HTTP/2 negotiation,
  default stream-limit refusal, declared capacity above 128 streams, original
  POST bodies received once across GOAWAY, an explicit SNI-selected administrator
  reuse budget and HTTP/1.1 fallback.
- **Full stage (`all`):** combines installation and gateway checks against the packaged Runtime and Simulator kit.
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
  separate HTML entries, stale conditional requests and private usage reads. Live identity reconciliation,
  browser use, Qwen receipts and public canary require dated deployment evidence.

## docs_contract

- **Primary Owner:** [Docs checker](../../.github/scripts/check_docs.py) for repository contracts and [Frontend](../../frontend/README.md#documentation-site) for the static site.
- **Boundary:** current entrypoints, local files/anchors, documentation navigation, retired startup settings in current guides and runnable examples, selected retired vocabulary and generated pages/assets at `/docs/`.
- **Required evidence:** checker plus [checker unit tests](../../.github/scripts/test_check_docs.py), VitePress production build and documentation output checks. Current Owner Markdown supplies the site; build identity, internal references and excluded historical/tool content are checked. Semantic agreement still needs Owner/caller and assertion review.
- **Nonclaims:** implementation behavior, Runtime state, successful Worker execution or a fresh passing result from any behavioral proof.

The V10 installer tests distinguish a live account conflict from a stopped
migration failure. Verify no admission change, process stop, recovery point
or migration before successful preflight. The Usage proof checks a chat
manager's Host and instance against a completed real call in both recent and
persistent results, with raw Worker and Task details withheld.

## XA LLM Operator Journey

The independent [Nightly](../../.github/workflows/xa-llm-operator-nightly.yml)
tests one checkout and one [continuous installation](../../xa-llm/acceptance/README.md#operator-journey).
Real Chromium must register the first models and channel from service setup
and provision the first account and agent through the packaged UI.
Cancel self-enrollment after creating the group. Resume from the existing
group, confirm membership, issue a Key and match its first SDK receipt in
the guide. Extend that Key to a second maker and verify both calls with
the original secret, unchanged limits and the original Usage record.
A manager grants an offer. A separate customer browser requests access,
the agent approves the short code and only the applicant activates.
The member starts on a model card. Issuance returns to Playground with
the same target and Key. Check the agent's first completed order against
the browser and recorded delivery. A second agent has a zero-usage customer.
Reject cross-agent reads and delegated assignment. Verify the roster on restart.
[Browser Agent](../../xa-llm/acceptance/operator_journey/agent_task.py) uses
a Key issued in the Claude Code guide and explicitly carried into Playground.
Reopen the same model through Codex and reuse that Key. Fail if the browser
needs to correct the protocol, issues a second Key or starts a hidden request.
One parallel Responses batch contains both empty and omitted initial arguments.
Require the browser to identify the latter, execute both calls, and report
the text-only follow-up without attributing another tool execution to it.
Require Chromium to compute
the results on random data, return parallel and dependent tool IDs and answer
a follow-up. A further Messages request after clearing the data must keep
the visible answer and omit a private value previously observed in the
winning row, along with every tool ID. Reconcile each inference with its
actual Worker and Usage.
A second account is added through the browser during an open SDK stream.
The original account must retain its Workers and finish that delivery.
The official SDK, member Usage, administrative receipts,
installed Worker observations and independent simulator ledger must agree
before and after a process restart. Check denial without forwarding,
per-account debits across faults and 12/8/6/4/12 occupied subscription
slots. A blocked stage cannot establish success. Credentials, prompts,
response bodies and raw browser traces are excluded. This lane covers
managed supply. Keep independent Hosts, real Magpie and performance
evidence separate. [Chat Provider](#chat_provider) runs the fast identity
and verdict tests on PRs.

## Managed refill

Pacer tests pin declaration ownership, a rotating pair, a concurrent policy
change and independent Task demand. Matching covers full inventories, overlap
and expired entries. Server PoolController tests use real PostgreSQL, HTTP
binding, conflict and restart. The [isolated refill exercise](../../xa-llm/acceptance/README.md#managed-refill)
checks the packaged operator workflow, two Hosts, private member requests
and recovery. These checks do not assert a discovery deadline. The existing
Chat Provider lane retains its independent cross-channel and receipt checks.

## PostgreSQL migrations

The [compatibility contract](../../distribution/server/POSTGRESQL.md#migration-compatibility)
separates the initial storage cutover from subsequent schema changes.

| Proof | Trigger and evidence |
| --- | --- |
| Migration Integrity | SQL changes select [immutable Git history checks](../../.github/scripts/check_migrations.py). Flyway validates the migration history against a real PostgreSQL 17 database in JVM Contracts. |
| Migration Safety | Proof selection runs pinned Squawk on added SQL. The reviewed empty-database exceptions apply only to initial V1–V4. |
| [Operator Journey](#xa-llm-operator-journey) | Existing Nightly uses the latest checkout and its Runtime. |
| Service points cutover | RuntimeDatabaseTest checks the V19 heap identity, original amounts and interrupted migrations. UsageStoreTest checks exact pricing, cutoff and separate historical USD. Forward Upgrade exercises old client wire names and the new point amounts against the same receipts. |
| Wallet cutover | RuntimeDatabaseTest interrupts V17 → V18 before publishing the validated rank, resumes and checks signed balances, history coverage and restricted grants. Forward Upgrade compares the prior installed balances and retained application receipts through both packaged launchers. |
| Member cutover | `PointCutoverTest` checks V9 through the supplier split and V17 under the migration lock. `RuntimeDatabaseTest` checks a narrow template before and after V17. `ProjectMemberTest` reopens the same PostgreSQL directory after denied role edits and revocation. |
| Backward Compatibility | Today `RuntimeDatabaseTest` applies a future migration, tests unconfirmed and incompatible starts, and verifies a compatible restart and write. A full previous-release journey starts with the declared Production baseline. |

After declaring the Production baseline, the intended migration PR check uses
the actual Production Runtime and its matching Journey on an upgraded test
database. Include a new-version write followed by an old-version update and
verify that new data survives. No CI result establishes which compatibility
release Production has installed. Destructive cleanup needs that evidence
separately.

The [offline import proof](../../distribution/server/postgres_import_proof.py) runs in Runtime Distribution using
the two packaged JARs. It changes grants, a credential hash, Worker Provider status,
check contents, local endpoints and model mapping without changing user or channel
IDs. It also rejects invalid seeds, mismatched migration ranks and changed checksums,
and restores both stopped and online snapshots without clearing the run marker.

## chat_provider

The [stage decisions](../../TESTING.md#reading-the-selected-stages) distinguish
the packaged [Usage journey](../../xa-llm/acceptance/README.md#persistent-usage)
from provider delivery. They can run independently or together. The Usage
journey uses the standard Runtime, a verified Host and a loopback-only origin.
Require exactly one successful Usage step from the selected job. Manual Proof
includes both stages. Neither requires a live model call.

The [Seedance video proof](../../xa-llm/acceptance/README.md#seedance-video)
uses the official Ark Python SDK against the candidate ZIP and an isolated
HTTPS supplier. Check Ark's three native paths, exclusive authentication
headers and per-protocol model mappings at the supplier. The same personal
Key exercises both text protocols on one Worker while its video permission
is paused. The same template's managed video instances must retain their own
credentials and task ownership through restart and cancellation. Compare
the text prices and Usage before and after the independent video operations.
The fixture covers stable Key ownership, exact account qualification,
private delivery, status recovery, native batch isolation, cancellation, deletion
and non-debiting observation mode. The paid fixture covers online group
permissions, no-charge quotes, idempotent creation, active holds at restart,
Key soft limits, settlement after a policy change, independent wallet receipts
and an audited waiver after an uncertain submission. Customer Owner tests
verify roster isolation, video-only activity, snapshot invalidation and exports.
The CheAPI fixture checks native SDK fields,
mapped model discovery, SDK null handling, mixed media, returned frames,
480p draft grants and recovery, single reads on the original account,
refreshed links, rejected deletes and lost submission responses. Browser and capacity checks are selectable
locally. Real generation requires separate authorization and is outside CI.

[Local Supplier proof](../../distribution/server/supplier_proof.py) uses staged Preview artifacts,
PostgreSQL 17, a dedicated Redis URL in `XA_MASS_REDIS_URL`, Nginx TLS, two Supplier
accounts and the loopback model. Run `python distribution/server/supplier_proof.py`
after staging Preview. It checks cross-group single and batch denials, loopback
upstream receipts before and after withdrawing all WorkerGroup grants, successful
owner reconnect and Manager RPC, and rejection of the same ID under a different
user's key. Revoking the key separately prevents a fresh WSS upgrade.

The [PostgreSQL recovery proof](../../distribution/server/postgres_proof.py)
checks a second process, scope mismatch, control-session loss, operator
reconciliation and login after restore. The [v4.29.0 proof](../../xa-llm/acceptance/postgres_legacy_proof.py)
uses the original personal key and requires approval review after cutover.
The Usage proof accepts --import-from for the verified #345 archive. Run these
in an isolated test network. They supplement the existing managed Host,
cancellation and transfer assertions.

The [Usage proof](../../xa-llm/acceptance/README.md#persistent-usage) compares
the packaged workspace and API with two real Hosts and controlled Messages.
It verifies group rates across instances and Keys, historical prices,
global drilldown, restart, a blocked writer and a separate restored database.
Use `--import-from` with the pinned #345 source to verify the intact standard
amounts and absence of invented consumption amounts. `ConsumptionTest` covers
the admission snapshot, changed-grant writes and authorization revisions.
`RuntimeDatabaseTest` exercises the V6, V7 and V9 upgrade boundaries through
V10, including reserved roles, mixed accounts, legacy read-only agents and
retained supplier ownership. Redis Owner verifies the scoped registration
inventory and bounded restore target. `CustomerUsageTest` starts eight virtual
threads together on one activation. Only one can receive the credential and
the others must report conflicts. It also checks stale or revoked offers,
existing accounts, enrollment rollback,
agent isolation, fixed amounts, roster-bound cursors and the full CSV.
The packaged Usage proof covers customer login, reporting and key rotation.
`CustomerScaleTest` measures the scoped reports and export on demand.
`UsageStoreTest` covers exact sums
above the long range, group identity reuse, isolation and faults.
`UsageRollupTest` interrupts the initial projection and a later checkpoint,
checks ordered recovery across a sequence gap and a zone change, and reads
the monthly total while the ledger is locked. Test sparse filters against a
larger indexed range and keep customer export outside the database permit.
`UsageReconciliationTest` compares the three business views beyond the first
hundred rows, a sparse continuation, old dates, snapshot changes, permission
isolation, opposite daily discrepancies, wallet progress and cross-zone posting.
The packaged Usage journey compares actual instance identities to the independent
simulator. Trace one charged delivery by call ID through the customer's business
report and signed wallet debit. Verify the actual instance, agent, amount and
posting day, then check the user and inclusive dates in the opened wallet.
`UsageScaleTest` measures storage visibility independently of inference.
The optional [mixed usage study](../../xa-llm/acceptance/README.md#reporting-at-scale)
compares V8 and the candidate using the same synthetic members, real Hosts
and protected gateway. Neither replaces consumer repair or live evaluation.

**Provider delivery.** Run one [consumer repair](../../xa-llm/acceptance/README.md#consumer-repair)
on a candidate Runtime with two independently registered Java Hosts.
An ordinary member obtains two keys and changes groups X → Y → X. The official Java
client must finish a real read, edit and test cycle while the preferred Host
is occupied. Verify tool history at the borrowing origin, a denied cross-channel
fallback, upstream cancellation and return to the preferred Provider.
The same editor must reject truncated input and apply a complete edit once.
Hold the already delivered Y JSON response to maintain refill demand.
Before each idle reuse check require both X seats and the unoccupied Y
seat ready in a single observation. During deliberate contention, check the
specific required seat, including that spare Y seat before the isolation probe. Keep
the seven submitted Messages, six origin requests, independent public and
hidden test verdicts and sealed Redis privacy evidence.

[Codex](../../xa-llm/acceptance/README.md#consumer-repair) shares the candidate and both Hosts.
The remote Hosts adopt only the text portion of a three-protocol template.
Each Host has one X Worker that handles both text protocols and one Messages-only
Y Worker. Three can be Ready while Y is held. X retains the same Key and
Worker IDs for Codex. A Responses request on Y must fail before submission.
Run the pinned CLI with the [workbench provider configuration](../../xa-llm/web/src/resources/integration.ts).
The CLI must reject a truncated patch, read a separate checkout,
borrow another Host to apply the patch, compress its history locally, run
tests, answer a follow-up in a resumed process and return to its preferred
Provider. Match the seven Responses requests
with the actual origin credentials, Workers, Usage, cache counters and independent
judge. Release consumption checks both protocol receipts on one Worker of
the shipped Host. The scripted origin cannot establish the reasoning quality
of an external model.

The [Magpie onboarding proof](../../xa-llm/acceptance/README.md#magpie-onboarding)
runs separately on a candidate ZIP in a private network namespace.
It checks directory filtering, two group-specific routes for the same
model, managed capacity, no cross-channel fallback and restart with
the original identities. Include valid trailing SSE comments, a single
`data: [DONE]` after a complete Messages terminal, missing
terminal and extra business data. Check the client verdict, receipt, native
stop, partial token evidence and exact origin counts. Exercise mixed public,
private TLS and anonymous loopback supply under policy withdrawal and
restoration. Permanent JVM, ingress and frontend tests cover the admin
endpoint, single GET, network ranges, mapping review and partial saves.

The [Magpie subscription lab](../../xa-llm/acceptance/README.md#magpie-subscription-lab)
is a local check with a pinned CLI, four synthetic accounts and 16 real
replicas. Verify a shared gateway's cache against account identity, window
freshness, distinct channel occupancy and Usage. Provider delivery exercises
the standard candidate in the isolated HTTPS gateway test. JVM contracts
exercise identity, window admission, stale and failed reads, and shared
requests. No real Magpie installation is required in PR CI.

The [Provider Simulator proof](../../xa-llm/acceptance/README.md#provider-simulator)
runs loopback HTTP and clock tests, SDK tool turns and a separate simulator
and snapshot exporter with the candidate Runtime and two Hosts. Match
upstream debits to verified calls, real 8/4/2/0/8 occupancy, continued
in-flight work, stale recovery, overlapping limits and affinity in
`simulator.json`. This checks a synthetic account source only.

The [quota proof](../../xa-llm/acceptance/README.md#quota-driven-supply)
checks the packaged Runtime and two candidate Hosts through the SDK.
It requires 8/4/2/0/8 actual capacity, twelve connected identities, stale
expiration, same-session borrowing and return, and per-call receipt evidence.
The existing Chat Provider artifact includes its separate quota receipt.
XA LLM JVM tests cover official endpoint restrictions, quota parsing,
managed changes and concurrent reads. The optional local
[isolated HTTPS check](../../xa-llm/acceptance/README.md#quota-driven-supply)
covers both built-in configurations and real scheduling with simulated
supplier responses. The CI quota receipt covers the file source only.

The repair fixture also sets, repeats and clears an instance cooldown over
HTTPS. The same-named instance on the second Host must remain unchanged and
the seven-call Usage total must hold. Runtime Boundary separately checks 200
installed IDs through restart and manual pause, in-flight delivery, real
long-cooldown rejection, deferred qualification and reuse of the original ID.

**Delivery.** The [Host build](../../.github/actions/build-chat-host/action.yml)
uses the candidate Worker SDK outside the platform checkout. When Product
Coexistence also needs Preview, use the exact packaged JAR. Check producer
attempts, commit, SDK dependencies and gateway digests. See
[deployment](../../xa-llm/acceptance/README.md#standard-runtime-deployment).

**Focused checks.** [Session and member admission](../../xa-llm/acceptance/README.md#session-routing-and-pi),
[Worker liveness](../../transport/java-worker/README.md#verification),
[Runtime Boundary](#runtime_boundary), [member directory](../../server_jvm/src/test/java/com/xa/mass/server/user/LlmMemberDirectoryTest.java)
and [upgrade tests](../../distribution/server/src/test/python/test_chat_upgrade_host.py)
cover their own failure boundaries. The [Release Preview verification tests](../../distribution/server/src/test/python/test_verify_upgrade.py)
reject disabled personal consumption, wrong group routes and stale or incomplete
public Messages JSON and SSE receipts. Check remote approvals and Manager registration
independently when required by the retained deployment.
[Live acceptance](../../distribution/server/README.md#external-host-handoff) additionally
requires operator checks of the installed workspace, key revocation, active Workers
and any configured management targets.
This PR task does not certify a deployed
migration, all provider combinations or silent-loss detection through Nginx.

**Release.** The [operator entry](../../distribution/server/README.md#release-operations)
checks GitHub state, recovers the original production attempts and verifies the
archive digest set including Simulator. Fast offline fixtures cover failed
Proof, interrupted Draft upload, asset mismatch and immutable repeat publication.
On a fresh runner the [independent consumer](../../xa-llm/acceptance/README.md#released-host)
checks the Host-only ZIP and CLI against the verified producers. Before downloading
the images it runs the [no-session Messages workload](../../xa-llm/acceptance/README.md#protocol-and-deployment-receipts)
and [overlapping capacity check](../../xa-llm/acceptance/README.md#shared-capacity).
Then install the same JAR with both real Qwen images. Require real inference
after idle, cross-Worker continuation, Stop and reuse, and outage isolation.
The [release validator](../../.github/scripts/prepare_release.py) binds the
standalone receipt, CLI, Runtime, SDK, Host, Preview and images to their source runs.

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
tests. Chat Provider runs the offline budget, fixture and evidence tests. This runner's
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
| [Source Nightly](../../xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly) | One actual model, 200 remote and 200 built-in Workers, shared CPUs with a 3 CPU / 4 GiB Runtime limit and a test-only 200 Item assignment limit. The [Java runner](../../xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Delivery.java) checks whole tasks, one adaptive probe after a valid main window, recovery and three consecutive short-stream windows. Python checks the disposable database after drain and shutdown. Reconcile verified stops, persistent calls and daily Tokens. Keep the short diagnostic out of the scheduled history and formal Gate. Stage valid misses before enforcing the 340-slot and 1,000 QPS gates. Fail on invalid measurements, missing evidence, integrity or cleanup errors. |
| [Manual scale](../../xa-llm/acceptance/capacity/README.md#scale-exploration) | One Channel per fresh scope. The same Java generator drives 17 configurations and 35 scan windows. Verify all IDs, idle growth, participation, recovery and receipt integrity. Only fresh repetitions support stable attainment. JVM and Boot own session limits, Frontend owns display. |

[PR selection](../../TESTING.md#ci-gate) runs deterministic fixture, admission, sampling,
accounting, provenance and publishing tests once. Performance scores do not gate PRs or releases.

## product_coexistence

Product Coexistence checks the Preview ZIP's producer commit, attempt and
digest before launching an isolated Runtime. Its standalone manual small run
builds a candidate locally. The manual Messages sending workload stages the
product from source. When CI also assigns [Usage](#chat_provider) here, that
journey starts a separate standard Runtime from the same run's verified ZIP.

**Primary Owner:** [Scenario Coexistence](../../integrations/scenario-coexistence/README.md).
[Batch Checks](../../scenarios/batch-checks-jvm/README.md#装配与证明) owns its additional
finite scenario within this lane.

The [Boot composition proof](../../server_boot_jvm/README.md#build-and-verification)
rejects a wrong model property, a misbound function and a literal `$order`
dimension before serving. Compatible deployments expose the catalog without
Workers or an inference Task. [Chat Provider](#chat_provider) separately checks
the actual SDK request, Worker binding and verified receipt.

The [Preview HTTP journey](../../integrations/scenario-coexistence/README.md#preview-http)
uses the same archive to prove that Console login, Key issuance and Playground
work at the direct loopback origin. Verify that a personal Bearer goes to the public
Messages route without platform credentials. Check the browser's actual requests and the
matching persisted receipt. Use the same administrator role in two disjoint
Projects. Check scoped configuration and observation, cross-Project list,
detail, statistics and export denial, and immediate withdrawal of the last
Project grant. The [Runtime Distribution](#runtime_distribution)
gateway proof separately rejects cleartext application traffic and checks that
the proxy replaces untrusted forwarded headers.

| Proven boundary | Conditions that distinguish the claim |
| --- | --- |
| Documentation delivery | The shared-products `functional` scenario checks the documentation entry, first-task page and local assets against the freshly extracted Preview ZIP (and local source runs). It compares the served bytes and build identity and requires 404 for missing resources. |
| Consumer business defaults | Consumer loads Batch Checks and Messages from valid external configuration without explicit enable overrides. Zero-Worker startup permits Catalog and finite input operations without creating Worker processes or implicit business Tasks; later Java Workers exercise both business paths and retained configuration/data. The same caller reuses one request ID across both Projects. Each replay must recover its own Task and export after restart with one Batch Checks debit. Single-business and raw consumer fixtures explicitly disable unused businesses and retain their original isolation assertions. |
| Shared business execution | A generic finite probe and a held Messages receipt share an inventory-selected Worker. The Host records which replica completed the probe. Product Messages creates application-bound Tasks using Messaging Pool only; three-Group US/ANY execution proves actual application/Group/country relationships while Messages/Batch Checks have no preprovisioned RPC Tasks. Text Workers confirm sends without automatic receipts; explicitly configured lab-json fixtures retain strict JSON rejection. No competing-supply fairness claim is made. |
| Later observations and uncertainty | Receipts remain correlated after Task completion/closure and duplicate or reordered feedback. The same Worker loses its held receipt on stop. After restart, the old Task retains its result, old recipient actions are rejected, and a fresh send on that Worker reaches DELIVERED. Partial real append leaves submission uncertain without approval/recreation. A delayed execution Result cannot erase a newer recipient reply. |
| Bounded optional observations | Reporter/observation/held/callback capacity does not gate confirmed sending. Short-window HTTP/Worker fixtures prove expiration and continued work. With one tracked receipt, 101 real sends must yield 101 independently identified Results, terminal Item states and complete JSONL despite a 100-row preview. |
| Explicit Messages sending | Optional messages-send-100k workload verifies 105000 messages and 51 Tasks through independent receiver acceptance fingerprints, complete Results and Item states, without receipts. It is separate from 100000-recipient import and the 12000-message mixed receipt workload. |
| Batch Checks execution | Python starts the source or extracted Preview and invokes the external Java harness. The harness calls the Runtime SDK, correlates Workers across App A/B registration and independently recomputes hashes and delays. Demo executes carrier, uint32-prime and MD5-prefix capabilities via Any. Fixed carrier vectors, a sieve with boundary cases and JDK message digests check raw Results, Item states, bounded previews and the complete CSV. [Boot integration proof](../../server_boot_jvm/src/test/java/com/xa/mass/serverboot/BatchChecksIntegrationTest.java) covers custom protocol/configuration activation, witnessed failures, late success, creator access and carrier/text verdicts and CSV through finite archival. |
| Batch Checks authenticated callers | Boot HTTP/Redis proof checks access-key directory admission, Project revocation/restoration, role changes, creator-based member reads/actions, admin access and creator retention after restart. Focused scenario tests prove refusal before file/results/storage effects and user-range directory reads. The source and extracted-ZIP runners use seeded directory users. These assertions cover Runtime access-key authentication and authorization in the fixture. |
| Projection before Results | Handler barriers establish actual allocation identities/times and Platform Properties before success/failure/late Reports; properties survive restart. This is evidence of projection, not reliable execution counting. |
| Configuration persistence and reload | Boot saves App C in PostgreSQL without changing the running Catalog, rejects missing host resources, then executes C using the saved binding after restart. The external deployment proof deletes a check and changes a check ID’s Group and protocol across restarts with the same database and Redis scope. It verifies raw Items/Results, business answers and CSV. The consumer test replaces the seed with an invalid document and verifies the stored configuration still loads. |
| New check on an installed contract | The Java workload saves a fresh check through the administrator API. Stale activation and unsatisfied host dependencies leave the current Catalog in service. Explicit activation of the valid fingerprint makes the new check usable immediately and the operator executes it before restart. The same Preview sends a text message before the configuration change. After restart it must preserve the original message on replay and deliver a new one. With the same configuration, Host and Redis scope, old-check controls execute on country-only and device-only Workers while the new task remains pending. Restoring one Worker property lets its original Items reach matched, unmatched and failed outcomes. The proof checks their IDs, raw Results, debit and three CSV exports. [Workload and limits](../../scenarios/batch-checks-jvm/README.md#配置新增检查项的端到端验收) |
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
