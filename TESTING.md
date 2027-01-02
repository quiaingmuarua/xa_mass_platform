# XA Mass Proof Selection

Status: current repository proof-lane registry entrypoint.

## Choose the primary proof

Use the [evidence guide](doc/guide/verification.md#先分清要回答的问题) to separate
correctness, engineering targets and business evaluation. For a passing run,
[review comparability and remaining margins](doc/guide/verification.md#如何审查看似正常的运行)
before concluding that performance or recovery held steady.

| What could this change break? | Where to verify it |
| --- | --- |
| An Owner's validation, storage operation, API contract or user interface | JVM Contracts, Redis Owner, Android Host, Frontend and Docs Contract own their respective checks. |
| Execution across scheduling and delivery Owners | [Runtime Boundary](doc/testing/proof-registry.md#runtime_boundary) follows real Tasks across the assembled system. [Worker Dynamic Matching](integrations/worker-dynamic-matching/README.md) changes live eligibility and verifies execution and Host identity after restart. |
| A developer's ability to extend a running platform using the published SDK | [Independent Runtime Consumer](doc/testing/proof-registry.md#independent_consumer) starts with two Provider Workers already online. The same RPC preparation goes from denied to admitted after the Project binding changes. The Consumer reconciles each invoice with the selected Worker's receipt and takes a delayed result by its original message ID. |
| A delivered product or Android application | Product Coexistence runs its business assertions on one verified Preview ZIP. Android APK Assembly builds the external app; [Android Worker Proof](integrations/android-worker-proof/README.md) exercises it on the Emulator. |
| Behavior under load, faults or prolonged execution | [Loaded Recovery](integrations/worker-loaded-recovery/README.md), [Convergence Health](integrations/worker-convergence-health/README.md), the 1k Dynamic Matching run and Scenario Nightly cover recovery, perturbation and retention. Worker Call Performance measures trends, A/B comparisons and explicitly selected external workloads. |
| The deployed service | Public Runtime Acceptance checks standing-fleet RPC and Batch Checks hourly. Nightly, a fresh runner supplies Java and Android Workers, executes invoices and completes two routed Tasks across one App outage. |
| Model workload outcomes | [Chat Provider](doc/testing/proof-registry.md#chat_provider) uses a scripted model for cross-Host repair when provider delivery is selected. The [selector](#ci-gate) assigns offline evaluator tests. [XA LLM Hourly](xa-llm/acceptance/README.md#quality-and-cost) measures natural dispatch, task correctness, reference cost and cache usage in live runs. A [manual Hourly run](.github/workflows/xa-llm-hourly.yml) with `live=false` runs the full controlled evaluation. |
| Messages streaming capacity | [Local release-pair experiment](xa-llm/acceptance/capacity/README.md) for calibrated application-level throughput, contention and resource attribution. [Selection](#ci-gate) places deterministic checks in one job. |
| First deployment, operator changes and continued member access | [Operator Journey](doc/testing/proof-registry.md#xa-llm-operator-journey) runs nightly and on manual dispatch. Use Chat Provider for the deterministic PR checks. |
| Agent enrollment, customer isolation, historical pricing and points and CSV | Run `CustomerUsageTest`, directory and migration tests, and `customers.test.ts` before the [packaged Usage proof](xa-llm/acceptance/README.md#persistent-usage). The existing Operator Journey also checks enrollment and restart. |
| Usage storage, reporting pressure and recovery | Run `UsageRollupTest`, `UsageStoreTest` and `CustomerUsageTest` on PostgreSQL 17. Use the [opt-in reporting study](xa-llm/acceptance/README.md#reporting-at-scale) to test a full online window separately from PR checks. |
| Mixed delivery and short streams | [Streaming Performance](xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly) rebuilds main for an independent Nightly. Both deployments share the runner CPUs, cap Runtime at 3 CPUs and 4 GiB, and use a 200 Item assignment batch. Check the whole-task and 1,000 QPS gates, Usage reconciliation, resource limits and measured cohorts before comparing runs. PR automation runs deterministic capacity checks. |
| Scaling application sessions and Worker supply | [Local XA LLM sweep](xa-llm/acceptance/capacity/README.md#scale-exploration) uses verified source inputs and fresh confirmation runs. Keep the fixed Nightly and real model evaluation separate. |

Proof CI selects jobs by the change. The candidate producers identify the bytes
their consumers must use, Proof Gate checks their results, and Release promotion
uses the verified Runtime, SDK and Simulator archives from a complete manual run.
These four steps are described under [CI Gate](#ci-gate).

[Proof Registry](doc/testing/proof-registry.md) owns claims, nonclaims and
Primary Owners. Each linked Integration README owns its complete world,
workload, mutation sequence and oracle. This file owns selection, commands,
prerequisites and CI routing.

Ordinary development selects local and CI proof for the affected claim, including
Android Worker, API authentication and gateway changes. Real Redis, Runtime,
device and TLS fixtures run in those environments; GCP access or credentials are
not prerequisites. Public deployment acceptance is added only when the requested
task explicitly includes it. This does not change any selected lane, assertion or
complete manual Proof requirement for a Release.

For project orientation, follow the [root reading path](README.md#reading-path)
from Runtime summary through the behavior model to the affected Owner and caller.
Then choose proof for the changed claim. Matching, Execution and Convergence
span existing owners and proof lanes.
For a mechanism walkthrough, use the
[mainline code/proof pointers](doc/kernel/scheduling-overview.md#production-and-proof-pointers)
before selecting a lane. The pointers identify representative assertions, not
fresh run evidence. Docs Contract checks entrypoints, links, selected retired
terms and the documentation-site build; semantic agreement still requires
comparing prose with its Owner/caller and assertions. Site navigation and rendering
do not replace any Owner, Redis or runtime proof.

Deployment configuration proof lives in `server_boot_jvm`: the default,
consumer and preview classpath configurations plus the external platform proof fixture, explicit overrides and deployment
overlays. `server_jvm` tests and OpenAPI export use independent test resources;
only named real-infrastructure tests enable Redis and Pacers. Archive verification
checks the three host configurations, absence of application configuration in
nested platform/Scenario libraries, and absence of test configuration. Moving
configuration ownership retains the original proof-path selections.

Consumer defaults enable Batch Checks and Messages with required external inputs;
Composition proof covers zero-Worker readiness and
catalog/import availability, then reuses one caller's request ID across both Projects.
The two Tasks must stay distinct through execution and restart, including their exports
and the original Batch Checks debit.
Single-business fixtures explicitly disable the other business; raw/Android RPC,
gateway and platform fixtures disable both. Keep their original isolation assertions
instead of loading extra businesses. The packaged `examples/consumer-business`
inputs remain external examples, never automatically loaded configuration.

[Batch Checks](scenarios/batch-checks-jvm/README.md#装配与证明) uses the existing finite
scenario lane for composition, allocation projection and assignment-window changes.
When selected on a PR, Product Coexistence runs the complete Batch Checks
workload once against the freshly extracted Preview ZIP. Local source staging and extracted archives use the same
`run_acceptance.py` entry point. Its Owner defines fixtures and observation
bounds. [Product Coexistence](doc/testing/proof-registry.md#product_coexistence)
registers the claims without promoting projections to reliable counters or quotas.
Scenario-local real-file tests cover persistence, process-exclusive ownership,
fingerprint conflicts, atomic publication failures and unknown-save readback.
The packaged workload saves a new check, rejects stale activation and missing
host dependencies, then explicitly activates the restored configuration and runs
the check before restarting the Server. The same Preview must retain the original
text message and accept a fresh send after restart, alongside the saved binding.
Boot's external deployment fixture separately exercises removal, Group
rebinding and protocol replacement across restarts in fresh scopes, checking
raw execution and CSV in each world.

[Scenario Coexistence](integrations/scenario-coexistence/README.md) runs `functional`
and `pool-selection` against the freshly extracted Preview ZIP. In `functional`,
the Worker that executes the independent probe and sends Messages is stopped and restarted in the same
Preview. Its earlier result and the new run's delivery are checked together.
Use `--scenario lifecycle` to isolate that phase locally. Pool selection has its
own three-Group fixture. The larger Messages workload is manual:

```powershell
python integrations/scenario-coexistence/run_proof.py --build --scenario functional
python integrations/scenario-coexistence/run_proof.py --scenario pool-selection --port 18560
python integrations/scenario-coexistence/run_proof.py --scenario messages-send-100k
```

Install `distribution/server/requirements-preview.txt`; use `--root` with a fresh
extracted Preview to exercise its packaged launcher. The dedicated
`.github/workflows/product-coexistence.yml` also accepts `scenario=messages-send-100k` through workflow_dispatch. That workload
proves 105,000 actual sends without waiting for receipts. CI uploads only safe
summary/manifest evidence and bounded process-resource samples.

Every Nightly job that starts a local Runtime prepares the
[PostgreSQL 17 binaries](.github/actions/setup-postgresql/action.yml) on its own
runner. This includes matrix jobs and consumers of staged archives. Each fixture
starts and stops its own database. Public probes use the deployed Runtime.

Scheduled 1,000-Worker-per-Group Batch Checks coverage runs separately in
`.github/workflows/scenario-nightly.yml` (`cron: '0 20 * * *'` and manual
`workflow_dispatch`, outside the pull-request Proof Gate). It stages Preview
artifacts once and runs two parallel jobs: `batch-checks-1k`
(`python scenarios/batch-checks-jvm/run_nightly.py --workers-per-group 1000`,
exercising real `assignment-window` saturation/rollover, mixed `demo-sim` batch
capabilities, mid-batch Worker stop/restart perturbation, and continuous
resource sampling) and `batch-checks-retention`
(`python integrations/scenario-coexistence/run_retention_proof.py`).
Changes to the retention runner select its local PostgreSQL evidence test in JVM Contracts.
The [RPC Result memory workload](integrations/scenario-coexistence/README.md#rpc-result-memory-proof)
in the same directory runs manually.


PR changes to the Distribution Canary Java sources, tests or
`distribution/server/staging-canary.properties` select JVM Contracts.
Run `./gradlew :distribution:server:stagingCanaryTest` locally to check the
configured route and the RPC, CSV and debit verdicts against controlled inputs.

The GCP jobs in [Public Runtime Acceptance](.github/workflows/independent-runtime-nightly.yml)
run on `main` in the `release-preview-load` Environment. The scheduled hourly and
nightly jobs have separate concurrency groups. Both publish `summary.json` and
`summary.md` with seven-day retention.

At minute 15 of every hour, the Distribution Java Canary runs with a 10-minute
budget. A pre-funded `member` makes business calls. A separate read-only
account checks the scheduling state of the standing
`persistent-workers` and `staging-java-workers` Groups over public HTTPS. Both
business calls use the registration Handler in `staging-java-workers`. The Canary
verifies the pre-provisioned raw RPC channel's Project (`staging-rpc`), owner,
Group, parked disposition and restricted TargetPool refill. It submits three
rounds of 100 Items by default, matching each response to its message ID.
Batch Checks creates one finite `staging-target-registration` Task and imports
1,000 CN phone seeds by default. Each run assigns `CN/wifi` to one path and
`US/5g` to the other. For every Result, the Canary compares the executor with
the pre-task Worker Properties and recomputes the registration answer. Batch
Checks also verifies the frozen Task contract, approval, terminal state, three
CSV exports and the recorded debit.
GitHub Actions publishes counts and verdicts. [Staging canary setup](distribution/server/README.md#hourly-staging-canary)

The GCP mixed workload runs daily at 18:43 UTC (02:43 Asia/Shanghai) with a
45-minute budget. It connects to the deployed Runtime, takes the SDK version
from the deployment record and builds the Android Apps from the recorded commit.
For a manual GCP run, select `mode=hourly` for the standing fleet or
`mode=nightly` with `target=gcp` for mixed supply. Manual `mode=nightly` with
`target=local` starts the Runtime from the requested Release tag (latest by
default) and uses the SDK and Android sources from that release. The local
jobs can run on the selected ref without the GCP Environment. Manual
`mode=legacy` runs the original Java-only example on the selected target.

Nightly uses one API 33 Emulator with three independent applications and eight
Java Worker identities. During one App's outage the ordinary finite Task must
finish, the original restricted Items must remain pending, and the invoice RPC
must still work. Restoring the App must complete those same Items. The receipt
reconciles Host evidence, raw results, all three CSVs and both original debits.
When selected on a PR or `main` push, Android Worker Proof runs the same mixed
path on its Emulator with 12 ordinary and 3 restricted seeds. Complete manual
Proof uses 900 and 100. Independent Runtime Consumer runs the external Java
Caller and Worker against the candidate Runtime and SDK ZIPs in its own job.
For a consumer build failure inspect `diagnostics.gradle` in `summary.json`.

## Proof Model

Every mechanism claim has one **Primary Proof**. A repeated check elsewhere is
a prerequisite or Boundary Witness, not a second owner of that invariant.

Owner tests cover local algorithms, legal transitions and concurrency fences.
Boundary proofs follow an interaction across Owners or processes. For example,
Dynamic Matching uses the same workload at 200 Workers on PRs and 1,000 on its
nightly run. Use the [primary proof map](#choose-the-primary-proof) to select the workload.

World size is a fixture, not a proof level. Do not multiply topology, Group or
Adapter cardinality, mutation and workload dimensions into a Cartesian product.
Runtime Boundary owns protocol combinations; named convergence witnesses do not
imply all-offered success. A larger world does not replace correctness or create
a throughput, latency or resource claim. Shared Inventory materialization does
not transfer scenario or oracle ownership.

For the affected mechanism, follow its Owner and the registered proof boundary:

| Affected mechanism | Contract and proof entry |
| --- | --- |
| Worker preparation and binding | [Server](server_jvm/README.md#workergroup-and-worker-preparation), [Redis Owner](doc/testing/proof-registry.md#redis_owner), [Runtime Boundary](doc/testing/proof-registry.md#runtime_boundary) |
| Worker network evidence, candidate generations and execution fences | [Worker Score Owner](kernel_jvm/doc/score/worker-score-band-scheduling.md), [Redis Owner](doc/testing/proof-registry.md#redis_owner) |
| Matching admission, Properties, indexes and Pool resources | [Matching Owner](worker_matching_jvm/README.md#cost-failure-and-proof), [JVM Contracts](doc/testing/proof-registry.md#jvm_contracts), [Redis Owner](doc/testing/proof-registry.md#redis_owner) |
| Item outcomes and independent Result content | [Item Score](kernel_jvm/doc/score/task-item-score-band-scheduling.md), [Result Owner](kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md), [Runtime Boundary](doc/testing/proof-registry.md#runtime_boundary) |
| Allocation observations and assignment windows | [Observation selection](#allocation-observations-and-host-window-bindings) |

Proof Registry preserves claims and nonclaims; these links are selection aids,
not another definition of transitions, storage budgets or evidence guarantees.

## Selection Decision

Worker connection cooldown selects Server control/HTTP tests and real Redis CAS
proof, Adapter verification/revocation races, SDK preparation and terminal-reason
tests, and Runtime Boundary online rejection/release with finite Pool execution.
Android process-local checking uses a controllable clock; the existing Android
Worker Proof owns actual disconnect, process restart, early release and execution.
No hour-long wait, keepalive claim, GCP deployment or extra CI lane is required.

For Project topology and startup assembly, select the affected Server/Boot contracts.
For Project binding edits or deletion, run [PostgresProjectDirectoryTest](server_jvm/src/test/java/com/xa/mass/server/project/PostgresProjectDirectoryTest.java)
with `:server_jvm:test`. It checks administrator permissions, preserves the current snapshot
on write failure and restarts with an empty directory after the last Project is deleted.
For the hot Task directory that blocks Project deletion, run [TaskDirectoryRedisIntegrationTest](server_jvm/src/test/java/com/xa/mass/server/task/directory/TaskDirectoryRedisIntegrationTest.java)
with `:server_jvm:redisOwnerIntegrationTest`. It checks the directory in real Redis before
Task registration, while a Task is present and after its entry is removed.
For dynamic Pool registration on a running deployment and authorization to use it from an
existing Project, select [Independent Runtime Consumer](doc/testing/proof-registry.md#independent_consumer).
For the lifecycle of a new Project and WorkerGroup, `:server_jvm:runtimeBoundaryIntegrationTest`
executes a raw finite Task and verifies that its retention blocks Project deletion until reclamation.
Query admission and Pool changes select Matching contracts, with Redis Owner
for Facts/index atomicity and Runtime Boundary for actual Worker traversal.
The [registered claims](doc/testing/proof-registry.md) identify the exact boundary;
Integration Owners retain their fixed workload and observation limits.

Use the lowest-cost proof that owns the changed claim:

1. A local algorithm, state transition, validation rule or race changes: run
   the focused Owner test.
2. A DTO, codec, HTTP, Redis or adjacent-owner contract changes: run the
   corresponding Boundary Proof in addition to focused Owner tests.
3. Worker identity, Prepare, Properties, Matching, Candidate invalidation,
   assignment, per-replica Handler assembly or graceful Host restart identity
   retention changes: run Worker Dynamic Matching (PR uses the 200-Worker
   high-density fixture; nightly runs the 1,000-Worker fixture). Redis Owner
   still owns exact seal/transfer ordering and the separate facts/Score commit
   boundary; Runtime Boundary owns protocol traversal and lost-disconnect
   recovery.
4. Multi-process 1,000-Worker fault convergence (`state` and `task-fault`) or
   15k-to-10k loaded capacity/recovery stability: run via the nightly/manual
   `worker-loaded-recovery.yml` workflow (`workflow_dispatch` suite selector).
   TaskItem finality remains an Owner and Runtime Boundary claim; Convergence
   serves as a nightly downstream witness.
5. Java Worker connection resource ownership changes: run focused Java Worker
   tests; Worker Loaded Capacity + Recovery Stability remains nightly/manual
   unless its loaded recovery or resource-stability claim must be re-established.
6. Documentation-only changes run Docs Contract. They do not select runtime
   proofs.
7. Call-performance Harness or runner changes run their deterministic JVM/Python
   tests. Full offered-load and latency measurement belongs to the independent
   nightly/manual performance lane. A production optimization re-establishes its
   Owner claim and the selected existing lanes, then uses the lane's per-case
   A/B (`baseline_ref` with `lane_case`) for comparison; do not duplicate
   throughput or Worker-size tiers across lanes. `--diagnostics jfr` is manual
   attribution with private recordings and whitelist export; A/B keeps it off.
   The same module owns the local capacity experiment and CI saturation settings.
   Use its [world/configuration](integrations/worker-call-performance/README.md#world-and-configuration)
   and [local experiment](integrations/worker-call-performance/README.md#local-10k-capacity-experiment)
   contracts instead of copying resource values into correctness-lane selection.

An edit limited to API documentation metadata (for example `@Schema` bounds)
and its generated OpenAPI snapshot does not change DTO shape or runtime admission.
For local verification, export the snapshot and run the focused Server OpenAPI
contract/validation tests plus Docs Contract. Path-based CI selection remains
conservative: Java paths can still select runtime lanes, and the Proof Gate still
requires every selected lane. The local check set is not a claim that those CI
lanes ran, or permission to bypass them. Runtime validation/DTO behavior changes
retain the ordinary Owner and Boundary proof requirements above.

Inspect CI selection for committed branch changes without running a proof:

```powershell
python .github/scripts/explain_proof_selection.py --base origin/main
```

The changed paths come from the two committed trees. Use a clean checkout
of the tested merge with the event base for PR parity. A branch behind main
can include unrelated differences. Local rules and the Server test tag check
read the checkout. Assess uncommitted work by its affected claims.

Read `selectedLanes` and `llm_capacity_checks` before the [stage options](#reading-the-selected-stages).
A docs-only diff can print `android_suite=all` without selecting the emulator.
Use the actual job and step results to establish what ran.

For changes to selection or Gate behavior, check the representative paths,
event histories, stage decisions and failure cases from the repository root.

```powershell
python .github/scripts/test_check_proof_selection.py
python .github/scripts/check_proof_selection.py
python .github/scripts/test_consumer_ci_gate.py
```

The [path contract](.github/proof-selection-contract.json) checks tracked and non-ignored untracked files that still
exist, so a move can expose a stale rule before commit. A tagged, inherited
or missing Server test can expand a JVM-only match to the integration jobs.

## Assignment ceiling proof

Assignment-ceiling or round-budget changes select focused Pacer tests and the
[Redis Owner composition](doc/testing/proof-registry.md#redis_owner) for the full
qualification-to-publication and failure-settlement path. The
[Pacer assembly](kernel_pacer_jvm/doc/application-assembly.md) owns the ceiling
and resource budgets. Observation changes also select the Server Properties
handler contracts. Performance configuration experiments remain separate from
these correctness claims and add no heavy ordinary CI lane.

## Lane Index

Runtime fixtures use [PostgreSQL 17 tools](.github/actions/setup-postgresql/action.yml)
on the runner that starts them. They own their databases. Archive producers
can package a Runtime without starting one.

| Lane | Command or scope | Key dependencies |
| --- | --- | --- |
| JVM Contracts | Explicit non-Android Gradle module `build` tasks | JDK 21, PostgreSQL 17 for Server fixtures |
| Redis Owner | `.\gradlew.bat :server_jvm:redisOwnerIntegrationTest` | Redis 7 |
| Runtime Boundary | `.\gradlew.bat :server_jvm:runtimeBoundaryIntegrationTest` | Redis 7 |
| Worker Dynamic Matching | `python integrations/worker-dynamic-matching/run_worker_dynamic_matching.py --redis-url redis://127.0.0.1:6379/15 --workers-per-group 100 --background-items 5000` (PR) or default `500 / 50000` (nightly) | Redis, Server, Worker Simulator |
| Worker Convergence Health (nightly/manual) | `python integrations/worker-convergence-health/run_worker_convergence_health.py --scenario all --redis-url redis://127.0.0.1:6379/15` | Redis, Server, Worker Simulator |
| Worker Loaded Capacity + Recovery Stability | `python integrations/worker-loaded-recovery/run_worker_loaded_recovery.py --prepared-workers 15000 --retained-workers 10000 --minimum-initial-connected 14800 --minimum-retained-connected 9900 --workload-items-per-task 5000 --redis-url redis://127.0.0.1:6379/15` | Linux, Redis, Java 21 |
| [Worker Call Performance](integrations/worker-call-performance/README.md) | Source nightly/manual [execution and A/B](integrations/worker-call-performance/README.md#trend-and-ab); public-network [deployed entry](#deployed-call-performance) | Source: Ubuntu 24.04, 4 logical CPUs, Docker Redis 7.4.10, Java 21. External: dedicated Linux consumer, Java 21, Python 3.11+, published Simulator kit |
| Android Host | Platform Android library/proof-tool contracts; no consumer artifact prerequisite | Robolectric, MockWebServer, JDK HttpServer |
| Candidate Distribution Archives | One clean-commit Runtime/SDK/Simulator kit set, archive checks and hashes | Java, Android SDK, Node |
| Candidate Preview Archive | Use the checked Runtime frontend, then build and verify the shared Preview ZIP and record its commit, producer attempt and SHA256 | Java, Python |
| Android APK Assembly | Independent consumer unit tests and Debug plus three fixed Lab APKs from that SDK ZIP | Android SDK |
| Android Worker Proof | [Mixed supply and selected device phases](integrations/android-worker-proof/README.md#verification) | Redis, KVM API 33 Emulator |
| Frontend | Lint, unit tests and Demo bundle. [CI Gate](#ci-gate) assigns the API build and type check to one producer. | Node, pnpm |
| Runtime Distribution | [Installation and Runtime profiles, with ingress and Simulator in the full suite](doc/testing/proof-registry.md#runtime_distribution) | Disposable Linux host, systemd, Redis, Java 21, Nginx |
| Forward Upgrade | [Upgrade a previous installation](distribution/server/README.md#forward-upgrade-proof) using the candidate ZIP | Prior Release assets, Linux, Redis, Java 21, Nginx |
| Chat Provider | [Selected provider and Usage checks](#ci-gate) on the standard Runtime | Candidate Host, Redis, Java 21, Nginx, Docker for repair |
| Chat Release Consumer | [Standalone Host and reference images](xa-llm/acceptance/README.md#released-host) on a fresh runner during full manual Proof | Verified archives, systemd, Java 21, Nginx, Docker |
| Independent Runtime Consumer | Run the [external application](integrations/independent-runtime/consumer/README.md) from the candidate SDK against the matching Runtime ZIP | Redis, Java 21, Nginx, Gradle wrapper |
| Product Coexistence | [Shared products, recovery and HTTP Console](doc/testing/proof-registry.md#product_coexistence) on one Preview. Also hosts selected Usage on the standard Runtime. | Redis 7, Java 21, Python, Nginx, Chromium |
| Docs Contract | Repository checker, production site and output checks below | Python, Node, pnpm |

The exact JVM module build list and Android assembly commands are maintained in
[Proof CI](.github/workflows/proof-ci.yml), alongside their environment setup.
The JVM lane also installs Worker Simulator and runs
`python -m unittest discover -s worker_simulator_jvm/src/test/python -p 'test_*.py'`.
This invokes its actual installed entry with one configuration from a different
working directory and verifies generation and inventory reuse without a Server.
It does not replace the independently observed Worker Dynamic Matching or product proofs.

For documentation checks, run the checker tests, repository scan and static-site
verification. Use the existing frontend lockfile for a fresh install.

```powershell
python .github/scripts/test_check_docs.py
python .github/scripts/check_docs.py
pnpm --dir frontend install --frozen-lockfile
pnpm --dir frontend docs:build
pnpm --dir frontend docs:check
```

`docs:build` compiles and validates the VitePress production output;
`docs:check` runs documentation tests and checks that existing output. Together
they verify the documentation artifact, not Runtime startup, Worker execution or the truth of a prose claim.
Read the affected implementation and proof assertions when changing mechanism
descriptions; use their existing lanes when behavior also changes.

Local Console builds use the [Frontend toolchain](frontend/README.md#requirements-and-local-run).
[Boot composition](server_boot_jvm/README.md#build-and-verification) builds the Console
locally by default. Product CI tests both profile states using the verified
Preview frontend.

Worker one-shot runners support Python 3.11 or newer. Install their small
shared dependency set once before running them locally:

```powershell
python -m pip install -r .github/scripts/requirements.txt
```

The shared Redis scope cleanup utility uses `redis-py` for protocol,
authentication, TLS and URL handling.
Proof runners must not maintain a private RESP client. Each high-level lane
retains one orchestration entrypoint because its process topology and failure
sequence are part of that lane's evidence.

The local Worker Convergence `--scenario all` entry runs both scenarios.
The nightly/manual [Worker Loaded Recovery workflow](.github/workflows/worker-loaded-recovery.yml)
runs `state` and `task-fault` in independent matrix jobs with their own Redis
service, scope, evidence artifact and summary. PR JVM Contracts builds the
Convergence harness and runs its deterministic runner tests.

## Deployed Call Performance

The [deployed Call Performance mode](integrations/worker-call-performance/README.md#deployed-runtime-consumer)
measures performance on the public deployment. Select the existing Harness/runner tests and
Simulator archive-consumption checks for delivery changes; an actual public run
requires its own explicitly requested, versioned evidence. The
[Registry](doc/testing/proof-registry.md#worker_call_performance) records its claims.

Direct kit consumption requires Linux, Java 21, Python 3.11+, the pinned published
schema-3 Simulator kit, private deployment/credential files and a fresh private
output directory outside the kit. Use `--deployment-config` with
`--lane-modes open --lane-attribution off --diagnostics off` as shown in the
[Owner command](integrations/worker-call-performance/README.md#deployed-runtime-consumer).

For manual Actions execution, prepare the protected `release-preview-load`
Environment's coordinates, credentials, independent kit/Server pins and declared
host/gateway budgets from the
[external execution contract](integrations/worker-call-performance/README.md#external-actions-execution),
then dispatch on `main`:

```bash
gh workflow run worker-call-performance.yml --ref main \
  -f execution_target=external \
  -f external_workers_per_group=5000 \
  -f external_repetitions=1
```

Manual external execution uses the
[reusable consumer](.github/workflows/external-performance-consumer.yml).
The Nov 20–26, 2026 fixed-date observation schedule workflow and calendar file
have been retired; its completed window rules, admission, Run reuse, budgets,
cleanup and report retention belong to the
[Performance Owner](integrations/worker-call-performance/README.md#seven-date-external-observation).
Source Nightly remains independent. Use the Owner's
[bootstrap](integrations/worker-call-performance/README.md#bootstrap-readiness),
[case validity](integrations/worker-call-performance/README.md#case-status-and-validity)
and [reporting](integrations/worker-call-performance/README.md#reporting-and-run-attribution)
contracts when interpreting a run; workflow success alone is insufficient.

The [capability closeout](doc/guide/capabilities.md#external-public-closeout)
selects dated public observations and their immutable evidence. Historical results
do not select a new execution lane or establish current host health.

## External Release load

Public capacity measurement uses [Deployed Call Performance](#deployed-call-performance).
The Loaded workflow runs the local nightly/manual recovery proof.

The schema-3 Simulator kit still supplies `acceptance/run_loaded.py` and its
compiled Harness (checked by the archive contract tests); Runtime Distribution
no longer invokes that retired public-route diagnostic during CI runs. The
[Integration contract](integrations/worker-loaded-recovery/README.md#external-release-capacity)
retains the command's actual behavior and limits; the manifest and existing
published Release ZIPs are unchanged.

The dated [public acceptance closeout](doc/guide/capabilities.md#external-public-closeout)
retains historical public results and their limits.

## Proof Quality

Design recurring CI for **proof density**. As the system matures, raise the
acceptance standard. Ask which important failures a realistic task can now
expose and how an independent observer verifies what the consumer received.
The [selection rules](#selection-decision) help choose an economical check
for a particular change. Reducing code size, test count or elapsed time is
not a CI design goal. Stronger evidence can justify more code or a longer run.

Keep assertions tied to the consumer's contract. Reordering a list should
preserve a receipt check by ID unless order is itself a requirement. Opening
the wrong receipt must still fail. See the [refactoring example](doc/guide/verification.md#重构时保留什么).

When introducing a stronger proof, identify which earlier checks it replaces.
For each failure the old proof could catch, verify that the new task or a
focused Owner test can still detect it under the required conditions and
across the relevant boundaries. Preserve the evidence needed to diagnose it.
Once covered, retire redundant checks and their unused fixtures. Moving them
to Nightly or adding selection rules leaves the duplication in place.
Keep checks for distinct risks such as architecture violations, malformed
DTOs, races and Redis atomicity even when the same happy path runs end to end.
State any coverage deliberately dropped and why.

The existing Runtime Distribution job consumes the ZIP in the
[single-host deployment proof](doc/testing/proof-registry.md#runtime_distribution).
The service, TLS and interruption checks need a disposable systemd host, a private
network namespace and only fixture-owned services. Routine unit tests start none.

[Forward Upgrade](distribution/server/README.md#forward-upgrade-proof) consumes
the previous immutable Runtime and Host and the selected candidate ZIP. The
existing Proof workflow runs it for upgrade changes and all manual full runs.
Use `python3 -m unittest discover -s distribution/server/src/test/python -p 'test_*upgrade*.py'`
on Linux for local decision, receipt, interrupted activation and admission checks.
The release verifier requires the matching forward-upgrade artifact.

For gateway or Simulator changes, use the [full Runtime Distribution suite](doc/testing/proof-registry.md#runtime_distribution)
with [Linux ingress prerequisites](distribution/server/README.md#trusted-staging-ingress).
The installation subset covers the packaged launch and installer. Only the
full suite exercises both independent gateways and the external Simulator.
Keep TLS and hostname checks enabled. Public capacity needs its own
[authorized measurement](#deployed-call-performance).

Android App static access retains the existing Android Host/consumer/
Emulator lane selection; no new CI phase or workload is implied by a public
deployment check. Focused App tests own required/anonymous mode, private-file and
origin validation, captured startup credentials and safe unavailable startup;
provisioning tests own the stopped debuggable target and stdin transfer. Local Server/Adapter
and the existing test gateway cover these features during development. When explicitly
requested, the
[static App deployment check](integrations/android-worker-proof/README.md#public-runtime-deployment-acceptance)
uses the existing static build/install/provision/start sequence and authenticated
finite Task APIs against the published Runtime, with normal TLS and no SSH/ADB
reverse for Runtime traffic. It does not require Computer Use. Record App and
published SDK provenance separately. The scheduled
[mixed Java/Android acceptance](integrations/independent-runtime/consumer/README.md#public-runtime-acceptance)
exercises the Provider Group during an App outage and recovery. Device/API
evidence does not prove an unperformed browser flow; this limit does not add a browser
or GCP acceptance requirement to an unrelated development task.

A mechanism proof must reject at least one locally plausible but systemically
invalid implementation:

- architecture guards reject authority migration, forbidden dependencies,
  duplicate Owners and widened public APIs;
- race tests control one named interleaving rather than sleeping and hoping;
- Redis atomicity claims use real Redis and an exact `test_*` scope;
- boundary proofs relate independently observed identities, commands, reports
  and transitions without freezing opaque payloads;
- convergence proofs issue each Lab mutation once, first establish its local
  effect, then compare Adapter, Kernel and Task projections;
- Worker Loaded Capacity + Recovery Stability records resource evidence and
  thresholds without claiming functional correctness for every offered
  connection.

## Shared Infrastructure

CI installs Temurin 21 with `setup-java`; the pinned `setup-gradle` action owns
Gradle User Home caching. Its enhanced cache restores prior job/commit state
when build inputs change, so editing a packaging script does not discard all
downloaded dependencies. The repository wrapper still selects Gradle. Main
writes cache entries; PRs read them. A new cache namespace can start cold, and
upstream download errors still fail the job. Cached files accelerate dependency
resolution; they do not replace tests, candidate identities or proof evidence.
Root and standalone Android plugin resolution query Maven Central before Plugin
Portal, avoiding Portal redirects for libraries already available from Central.

The Convergence runner and the external Loaded runner share `integrations/worker_proof_support/processes.py`
for child-process creation, readiness, bounded log tails and owned-process shutdown.
It owns no phase registry, workload or scheduling behavior. Linux resource samplers
and Android ADB/freezer orchestration retain their own contracts.

Affected Scenario contracts select the existing Android Worker Proof lane. Its
[Batch Checks](integrations/android-worker-proof/README.md#batch-checks-finite-consumer)
and [Messages](integrations/android-worker-proof/README.md#messages-finite-consumer)
stages use independent configuration/scopes and the verified candidate ZIP/APK chain.
Those sections own workloads, credit/export checks and native interaction assertions;
RPC cannot replace finite-task proof, nor a directed query replace Pool selection.
Boot's external deployment test separately proves configuration-only Group expansion,
saved Task snapshots and paid execution with the same production artifact.

High-level Integration Harnesses use public Runtime and local device/Host APIs,
without production implementation imports or Report injection. Device/Host state
establishes a local mutation only; Network and Scheduling remain independent
observations. Bounded Runtime Preview samples must not become fleet enumeration.

Real Redis proofs isolate their data in unique `test_*` scopes. Stop owned
writers before cleaning the exact scope with bounded `SCAN` and `UNLINK`.
The shared [scope cleanup utility](.github/scripts/cleanup_redis_test_scope.py)
supports best-effort cleanup on persistent Redis and skips cleanup when the
job marks its Redis service ephemeral. When the
[independent consumer runner](integrations/independent-runtime/run.py) starts
a local Runtime, it uses `redis-cli` to clean its own scope and scans again to
verify that it is empty. This check also runs against the disposable Redis in
Proof CI. A cleanup error fails the proof even if the business assertions passed.

Runtime Boundary starts its Server context; Dynamic Matching and Convergence Health
own independent Server/Host processes. Use their linked
[Integration contracts](doc/testing/proof-registry.md) for process preconditions,
mutation order, workload, private evidence and observation deadlines. A successful
Harness does not replace a lane's independent runner audit. Loaded Recovery,
Convergence Health (`state` / `task-fault`) and the 1,000-Worker Dynamic Matching
scale run share the nightly/manual `worker-loaded-recovery.yml` workflow outside
the pull-request Proof Gate.
The default local mode's idle checkpoints gate connections and retained scheduling identities, with
HOT/RECOVERY counts retained as diagnostics. Actual recovery is proved by the
unchanged four finite workloads and exact terminal exports, without idle RPC roots.
Its explicitly selected external mode has two capacity workloads and no Server
faults; consumer-only process sampling does not establish remote Server resources.

Android Host owns platform deterministic tests and library assembly. The
[device runner](integrations/android-worker-proof/README.md#verification) uses
the same Runtime and SDK ZIPs as the independent consumer. APK Assembly tests
the demo outside the checkout and produces four variants when a demo build
or demo device test is selected. Consumer-only changes can require assembly
without a device. Mixed supply alone builds its own TLS clients on the
Emulator. Pure platform and proof-client test edits need no archive chain.

Android uses the packaged `consumer` profile, DEFAULT Pacer, explicit `android-demo`
Project and [consumer Group JSON](xa-android/config/worker-groups.json), not the
shared JVM fixture. Its full scenario remains owned by [Android Worker Proof](integrations/android-worker-proof/README.md).

### Finite Task history

Server focused tests include isolated PostgreSQL 17 databases: pending/confirmed publication, interrupted
writes, read snapshots during expiry, busy writer failure, scoped authorization and cursor
pagination. The existing Redis retention proofs own freeze/release/purge fences and
conditional identity cleanup; their PostgreSQL handoff preserves all inputs and observed
Results. Scenario Composition owns HTTP business history/CSV after Runtime purge.
Use controlled clocks for the 1h/7d/30d boundaries. The existing 10k/100k finite-storage
runner retains its workload, comparing full exports without assuming row order and
recording PostgreSQL relation size separately from Redis memory. No new lane or PostgreSQL matrix.

### RPC terminal Item retention

Select focused Kernel/Server tests, Redis Owner and Runtime Boundary for the
opt-in raw RPC reclamation path. Score traversal uses per-tag encoded-time ranges;
real Redis proves equal-Score/deleted-cursor progress, exact conditional batches,
1h input release, 24h input/Result/Score reclamation, type preflight and late writer
fences. Server tests cover raw attribution, parked eligibility, default-off
configuration, shared budgets and resumable progress. RPC take/exports keep their
existing loss/nullable-input behavior; no new lane or public load is required.
The [Server contract](server_jvm/README.md#rpc-terminal-item-retention) defines
Score-coordinate age and bounded replay. Tests use controlled clocks and unique
`test_*` scopes; current GCP data and immutable kits are not local test fixtures.

### Worker Project Fixture

The local JVM Worker lanes (Dynamic Matching, Convergence Health,
Loaded Recovery and Call Performance) load
`integrations/worker_proof_support/platform-runtime.yaml` through
`spring.config.additional-location` before lane overlays/CLI flags. It supplies
the explicit `scenario-workers` Project and test Group/Adapter identities without
activating a business profile or changing lane budgets. The fixture is not packaged
in the production Server; historical benchmark checkouts retain their version-specific
configuration inputs. Deployed Performance consumes the target's existing
configuration instead. Runners that
replace Group manifests must also replace the complete Project list under
[Boot's topology contract](server_boot_jvm/README.md#project-topology), preserving
the lane's intended Project/Group bindings. Each lane owns its workload, fault,
deadline and outcome assertions.

Finite Task creation includes `projectId` and a fixture-owned `requestId`; Runtime API clients send the built-in public development access key of their user (`Authorization: Bearer xak_dev_<userId>`) on every `/api/` request and never to Lab or device Host paths; exempt Worker routes ignore it. Approval supplies `{expectedItemCount}` from the fixture input set. Convergence Health and
Android clients explicitly provision their Server-minted RPC Task IDs through
`POST /api/v1/tasks/rpc` during setup. Project reads expose Pool and Targeted
bindings and their resolved Worker Groups. Group registration creates no Tasks. Dynamic Matching and
Loaded Recovery create finite Tasks without preparing RPC Tasks.
The separate [Worker Call Performance](integrations/worker-call-performance/README.md)
lane owns its preparation and measurement windows. Its deployed mode only reads
administrator-provided `rpcTaskIds`; source setup provisions its own channels.
RPC creation/recovery changes select focused Server tests and
TaskDirectoryRedisIntegrationTest; retained raw claims can resume PRE_REVIEW-only
creation, while service-channel collision refusal stays covered. Quiescent
Group/Worker deletion changes select WorkerGroupManagementServiceTest and
WorkerGroupManagementRedisIntegrationTest for same-coordinate tail retries and
cross-Group preservation; these tests do not claim concurrent registration safety.

## Shared Eligibility refill and dispatch

### Allocation observations and host window bindings

Changes to notification timing or dispatch isolation select focused Pacer tests.
Routing, queue admission, projection grouping and receiver lifecycle select Server
contracts; projection arithmetic and named host bindings select Server tests. The
[JVM Contracts registry](doc/testing/proof-registry.md#jvm_contracts) owns these
claims, and the [Server Owner](server_jvm/README.md#worker-allocation-observations)
owns the mechanism. Scenario composition and real assignment-window qualification
also select the [existing finite scenario proof](doc/testing/proof-registry.md#product_coexistence);
its execution witness does not establish reliable counting or strict quotas.

`GroupWindowBindingsIntegrationTest` exercises authorization and resource enablement on registered Groups A/B/C.
The `validation` Project gains access to the existing Any Pool on B. Later, a host binding enables the window Pool and
paired feedback on B. Only `host-ops` can then use that window on B. The fixture also runs it on A through
`validation` and on C through `host-ops`.
Selected events update properties even for directed workerId execution; unselected events do not. Actual external config hashes,
Item queries, raw Results, terminal states and complete JSONL remain independent witnesses.
The Android lane separately runs `WindowPool` on the verified ZIP/APK chain. Exact qualification boundaries and zero Facts reads on
consumption stay Matching Owner assertions. Reuse the development emulator and restore owned mappings.

### Existing Matching proof ownership

Use [Matching's proof entry](worker_matching_jvm/README.md#cost-failure-and-proof)
for local query, Pool, Properties and index changes, then the
[Redis Owner](doc/testing/proof-registry.md#redis_owner) for atomicity, command
budgets and actual Pacer/Matching composition. Runtime Boundary owns protocol
traversal; [Dynamic Matching](integrations/worker-dynamic-matching/README.md) owns
loaded live-facts execution, and [Coexistence](integrations/scenario-coexistence/README.md)
owns business observations. A focused pass does not establish another lane's
correctness or a performance improvement; retain each claim's own evidence.

## Console Chat

[Chat Provider](doc/testing/proof-registry.md#chat_provider) runs a [cross-Host coding task](xa-llm/acceptance/README.md#consumer-repair)
on the standard Runtime. Use [the application runner](xa-llm/acceptance/README.md)
for local commands and the [single-replica recovery contract](xa-llm/acceptance/README.md#single-replica-recovery)
for per-assembly evidence. [Product Coexistence](integrations/scenario-coexistence/README.md#preview-http)
checks direct loopback access in Chromium. Operator Journey exercises HTTPS
administration on a fresh deployment. Chat Release Consumer verifies the
independently installed kit and both real models on full manual Proof.

For group pricing or Usage projections, start with `ConsumptionTest`,
`UsageStoreTest`, `UsageTest`, `RuntimeDatabaseTest` and the XA LLM workspace
contracts. Select the [packaged Usage proof](xa-llm/acceptance/README.md#persistent-usage)
for the admission, billing evidence and recovery path. Use the reviewed #345
input for legacy projection changes. The opt-in scale test measures storage
and reporting independently of model generation.

## Shared text capacity

The Runtime Boundary job adds `:server_boot_jvm:sharedTextWorkersTest`
with Redis and PostgreSQL 17. Use the [capacity experiment](xa-llm/acceptance/README.md#shared-text-capacity)
to verify a single 100-Worker instance independently of CI.
[Chat Provider](xa-llm/acceptance/README.md#consumer-repair) checks the
same capability across two independently installed Hosts using the Java
Messages SDK and Codex CLI.

## Internal short SSE Scenario

The Runtime Boundary job also runs the [six short SSE cases](scenarios/short-sse-jvm/README.md)
with a source-only Runtime assembly, real Redis and external HTTP and WebSocket processes.
Run `./gradlew :scenarios:short-sse-jvm:test :scenarios:short-sse-jvm:shortSseBoundaryTest`
with Java 21, Python and the repository Python dependencies. Each case owns its processes
and an exact Redis scope. The Gradle task checks all six case names and their outcomes.

## Long-running commands and CI waiting

Compilation, tests, packaging and CI use one execution and one waiter per task.
Retain the process/session or Run ID and its existing log location. Prefer a
completion notification or watch mode over repeated one-shot status queries:

```bash
gh pr checks <PR> --watch --fail-fast --interval 60
gh run watch <RUN_ID> --exit-status --interval 60
```

Confirm the target PR head or workflow SHA before interpreting its results.
Watch mode still polls GitHub internally; it keeps that polling in one process
rather than requiring a fresh agent query and analysis on every interval.
Output may go to the existing task log directory; preserve the actual exit code
and return a concise outcome instead of streaming repeated status tables.

A process deadline and a tool's single wait/yield window are different limits.
Reuse the existing runner or CI deadline. A yielded session or `running` result
does not mean the command timed out or failed. If completion callbacks are
unavailable, use a longer wait within the tool's limits on the same task. Quiet
output alone is not evidence of a hang. These instructions add no supervisor,
common timeout value or guarantee that the harness will avoid every wakeup.

- On success, read the final outcome and required evidence summary; do not rerun
  unchanged successful checks merely because time has passed.
- On an explicit failure, locate the failed job or relevant log excerpt before
  choosing a retry scope. Preserve required artifact and consumer-proof integrity.
- `--fail-fast` ends the watcher on a failure; other CI jobs may still be running.
  It does not authorize automatic cancellation, redispatch or a full rerun.
- A failed status query, interrupted wait or cancellation alone does not establish
  a failed test assertion.
  Retain the original task identity, reconcile its actual state, and distinguish
  unconfirmed results from confirmed failures. Never report cancellation as success.

Independent work can proceed while a task runs, without adding a second watcher.
Follow the existing [verification guide](doc/guide/verification.md) for main and
manual Release Proof sequencing. Waiting commands do not change lane selection,
assertions, time limits or the release gate below.

## CI Gate

`.github/workflows/proof-ci.yml` runs on pull requests, `main` pushes and
manual dispatch. The [selector](.github/scripts/explain_proof_selection.py)
uses [owner paths](.github/proof-paths.yml) for local explanations and CI
decisions. A PR verifies both parents of the checked-out merge, then compares
that tree to its first parent. A move covers both paths. A push covers both the
event delta and outstanding changes since the most recent proven main ancestor.
If none of the ten latest successful pushes establishes that ancestor, select
all ordinary checks. Unverifiable event coordinates fail selection. Main
executes its own proofs even if a PR has the same tree. The job summary records
the actual tree, baseline and selected owners.

The [Proof Gate](.github/scripts/proof_gate.py) checks the selected jobs and their
artifact producers against the actual results. Preflight and selected jobs
must succeed. Unselected jobs must be skipped. Manual Proof selects all
stages and the independent Chat Release Consumer.

Proof CI handles cancellation at workflow scope. A new push supersedes the
previous main push, a PR update supersedes runs for that PR, and manual runs
are grouped by commit. A push and a manual release can share both the main
ref and the commit. Each uses its own hosted Android emulator, Redis service
and candidate artifacts. The emulator follows its parent run's cancellation
even when the mixed suite permits a skipped APK job.

### Reading the selected stages

In the Select proof lanes log, use `reason` to find the paths for each
selected owner. Interpret its [stage options](.github/scripts/explain_proof_selection.py)
only after confirming selection. Mixed changes retain the required phases.

| Selected owner | What runs |
| --- | --- |
| `android_emulator` | `android_suite=mixed` runs only the TLS [mixed supply](doc/testing/proof-registry.md#android_emulator) hot-path fallback (Java + three lab apps, no Android APK Assembly required), used by non-Android core scheduling/Server/Transport PRs. `messages` and `batch-checks` run their respective Debug App demo suites without re-running `mixed`. `all` runs the full shared lifecycle, both demo suites and mixed supply (Android-owned paths, shared infra and manual Proof). |
| `android_consumer` | APK Assembly builds and tests the demo independently of emulator selection. A selected demo suite (`messages`, `batch-checks`, `all`) also requires this archive. |
| `runtime_distribution` | `runtime_suite=package` runs the packaged Runtime profile checks plus one packaged TLS Simulator hot-path witness (`--simulator-home`). `installation` adds the PostgreSQL import and systemd deployment proofs. `gateway` adds the raw `staging_ingress` proof and packaged TLS revocation/reconnect checks (`--staging-ingress`). `all` combines installation and gateway (used for mixed changes, shared infra and manual Proof). Open-loop 500/s RPC performance belongs to Nightly `worker_call_performance`; `test_archive_tools.py` verifies the packaged `acceptance/performance/` kit contents. |
| `evaluation_checks` | Select proof lanes runs offline evaluator tests unless Chat Provider already runs them. An evaluator-test-only edit needs no Runtime archive. |
| `chat_provider` | `provider_delivery=true` runs the supply, video and [cross-Host repair](xa-llm/acceptance/README.md#consumer-repair) checks. `usage_evidence=true` separately requests the [packaged Usage journey](xa-llm/acceptance/README.md#persistent-usage). |

For example, changing only `usage_proof.py` or `invitation_proof.py` requires
Usage and skips provider delivery. A shared input such as `remote_hosts.py`
requires both. Gate requires exactly one successful Usage outcome when selected,
from Product Coexistence if Preview is selected and from Chat Provider otherwise.
Both paths use the standard Runtime ZIP. Product Coexistence reuses its
browser setup and verified Preview Host. Chat Release Consumer can start
as soon as its own inputs pass.

The `llm_capacity_checks` filter adds no job or archive dependency. For capacity tooling
changes, Select proof lanes runs the Java 21 `performanceTest` and
`installPerformance` tasks plus the Python deployment tests in `test_capacity`.
The same selection step owns these checks when other jobs run. Performance-only
source and test paths do not select Chat Provider. For an assembly or capacity
change, run the [four-Worker smoke and interruption control](xa-llm/acceptance/capacity/README.md#reproduce-and-interpret)
on the candidate inputs. The [Streaming Performance Nightly](xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly)
runs full delivery against main. Its scheduled results exclude the optional
short-only diagnostic.

### Reusing candidate artifacts

Docs Contract publishes a checked site. [Frontend builds](frontend/README.md#build-ownership)
verify the archive digest and published pages. Candidate Distribution Archives
owns the API build and type check when selected. Frontend supplies them otherwise
and bundles the Demo independently. [Preview](distribution/server/README.md#archive-verification)
reuses the checked Runtime frontend.

The [Host build](.github/actions/build-chat-host/action.yml) consumes the same
run's Worker SDK outside the checkout. With Preview, the archive includes that
verified JAR unchanged. Otherwise Chat Provider builds the Host directly.
Consumers verify commit and digest before launching their own environments.
A consumer-only rerun uses the successful producer's attempt. A Host rebuild
records a new digest and keeps the original SDK attempt. See
[Product Coexistence](doc/testing/proof-registry.md#product_coexistence) for
standalone manual scenarios.

### Release evidence

Read [release coordinates](distribution/release.json) once in Select proof lanes.
Its fast checks cover the version, release notes contract and publication states,
including a version-only PR. [Release operations](distribution/server/README.md#release-operations)
uses the same coordinates for a complete manual Proof. Dispatches for a pinned
commit are independent of later pushes to main.

The [Release validator](.github/scripts/prepare_release.py) selects the latest
manual Proof CI run in the same repository for the release SHA. Its current
attempt must include Chat Provider, Chat Release Consumer, both candidate archive producers,
Independent Runtime Consumer and the other required jobs. Every job returned for that
attempt must have completed successfully. After a partial rerun the validator
traces each producer and the independent Chat release consumer to their original attempts.
The [tag workflow](.github/workflows/release-server-runtime.yml) prepares a
Draft Release with those exact Runtime, Worker SDK, Worker Simulator and LLM Worker Host ZIPs,
the two fixed Provider image archives, the release receipt and a SHA256 sidecar for each asset. Publication follows
consumer acceptance. A remote-provider Host needs only the Host ZIP, checksum, private configuration
and Java 21. The Qwen reference installation additionally consumes both images.

CI does not retry failed proofs. Evidence artifacts contain IDs, relation sets,
counts, state timelines and process logs, never full Worker payloads,
Properties or Task results.

### Current-tree credential check

The existing Select proof lanes job also runs:

```powershell
python .github/scripts/test_check_credentials.py
python .github/scripts/check_credentials.py
```

The project-owned standard-library check reads only files in the current tracked
working tree. It detects production-shaped `xak_` plus 43 URL-safe characters,
complete PEM private-key material, and 43-character gateway secrets in explicit
secret assignments. It reports only file, line and kind. It does not inspect Git
history, follow symlink targets, scan ignored private directories or replace
general secret review. Public `xak_dev_` development keys are permitted. An
explicit `credential-check: synthetic` annotation on the same or preceding line
permits that fixture literal only in a test file; the rest of the file is still
checked. No directory is exempted wholesale. Failed checks fail the existing
selection/Gate chain; no workflow or proof lane is added.

On 2026-11-18, GitHub settings were applied and read back: `main` requires a PR,
the latest branch state and the GitHub Actions `Proof Gate` check (app 15368),
including administrators, with no forced human review; force pushes and deletion
are disabled. Secret Scanning and Push Protection are enabled. The external
Environment remains `main`-only without a manual reviewer. These are dated
configuration observations, not a claim of no historical leaks or comprehensive
security coverage; recheck actual repository settings for an administration task.

## Deliberate Nonclaims

There is no coverage threshold, flaky-test retry, browser visual matrix,
multi-JDK matrix, Android API matrix, general topology Cartesian product or
soak lane. Correctness lanes do not establish throughput or latency SLAs.
The separate [Worker Call Performance lane](integrations/worker-call-performance/README.md)
measures throughput, latency and saturation; measured performance values are not
correctness thresholds. Protocol combinations remain Runtime Boundary claims.
Physical Android device behavior remains a separate manual proof.

### Candidate Generation Before Rule Qualification

Candidateization, qualification and exact execution fences retain their
[assignment Owner](kernel_pacer_jvm/doc/dispatch/assignment-dispatch-scheduling.md#candidate-generation-boundary).
Select [Redis Owner](doc/testing/proof-registry.md#redis_owner) for actual
Pacer/Matching composition, including the idle-generation and delayed-disconnect
controls. Focused Pacer tests cover loss of recycle feedback. Matching tests
cover exact eviction racing take and shared reference accounting.
The registered claims preserve loss, partial success and no-compensation limits;
repeating a larger workload does not replace those proofs.

### Network Evidence And Candidate Generations

Use the [Worker Score Owner](kernel_jvm/doc/score/worker-score-band-scheduling.md)
and [network timestamp Owner](worker_matching_jvm/README.md#network-evidence-timestamps)
for the two independent commits. Select Redis Owner for exact transitions,
timestamp persistence and command budgets, Pacer contracts for evidence admission,
and Runtime Boundary for actual expiry/reconnect and filter-restart witnesses.
The [Convergence Owner](integrations/worker-convergence-health/README.md) separately
retains its established-fault observations and nonclaims. No lane implies strict
cross-queue ordering, reliable replay or an atomic Facts/Score transaction.

## Delivery tooling maintenance

| Disposition | Entry or responsibility |
| --- | --- |
| Retained | Source Runtime launch, portable dual-ZIP consumer and packaged Preview launcher |
| Consolidated | Runtime/SDK/Preview archive verification uses `python -m distribution.archive_tools` |
| Consolidated | Convergence and Loaded Recovery share process primitives; each owns its workload and fault sequence |
| Retained | Candidate production, external APK assembly, Runtime Distribution and Android Emulator are separate stages |

The [dated pre-retirement measurements](https://github.com/quiaingmuarua/xa_mass_platform/tree/fb5b56462be40dfe54237c4493fbefa059365560/scenarios/sms-reception-jvm/baselines) remain available with the source that recorded them. Current candidate recycling belongs to Pacer and Redis Owner.

The archive checker rejects unsafe Runtime member paths, duplicate names and
symlinks before inspecting payloads. Consumer identity/hash verification stays
independent. This tooling change neither publishes a Release nor changes the
AgentForge pin. Frida, Analysis and old device tools belong to their consuming
repository; no platform scheduling mechanism moves into Python.

## Unified local launch verification

The root local entry and packaged Preview share process coordinates and cleanup.
Run `python -m unittest discover -s .github/scripts -p test_run_local_runtime.py`,
Preview launcher/archive tests, and `python -m unittest discover -s xa-android/tests`.
Quantity startup additionally selects Simulator inventory/manager tests and existing
Worker Dynamic Matching. Use one retained inventory for 2/5/1 starts;
check selected connected identities independently of registered inventory size.
The existing Android lane retains its native, Triad, recovery and Scenario phases.
Local launcher acceptance additionally uses 1/3 Lab APKs and a mixed Java/Android
consumer, with exact ADB mapping restoration and no new emulator. The ordinary
launcher must not inherit the proof harness's reset/freezer mutations.
