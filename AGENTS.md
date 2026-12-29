# XA Mass Agent Handoff

Status: current repository change contract.

Start with the [root README](README.md) for a concrete Task from submission to
result. If you already have a task, use the [reading path](README.md#reading-path)
to go straight to its Owner. This file governs changes; mechanism and storage
contracts live with their Owners.

## Applying This Contract

- Check the current Git HEAD, worktree and requested outcome; preserve unrelated
  edits. Reuse established session evidence and refresh what the change affects.
  A local edit does not require another whole-repository scan.
- Follow the authorized scope through its necessary slices. Slice boundaries,
  status labels and missing template fields do not require another approval.
  Review-only requests remain read-only and do not imply tests or a PR. Ask only
  when a material unresolved choice affects the next action; continue independent
  authorized work.
- Read the affected Owner sections, their mandatory linked clauses and actual
  callers/consumers. Follow each affected input, state effect and failure boundary;
  the applicable contract is not every chapter of every linked document.
- Current ownership governs ordinary changes. An explicitly requested migration
  may revise the affected contract with its callers, Owner document and proof;
  "fixed" or "frozen" does not prohibit it. Hardening does not authorize unrelated
  boundary changes.
- Skills and memory are working guidance, not current project truth or permission
  to expand scope. Retrieve history only when the requested investigation needs it.

## Evolution Principles

- Exercise independent Owner judgment. Understand the user's goal and constraints.
  Test proposed designs, including earlier Agent conclusions, against actual
  callers and counterexamples. Before planning, compare mature implementations
  and the reasons behind them. Weigh alternatives on the same evidence, benefit
  and lifetime cost. Explain disagreements and what would change the decision.
- For new execution needs, [start with the current Task path](README.md#choosing-where-a-new-requirement-belongs).
  Try application logic and configuration first. Distinguish a defect in an
  existing contract from a missing capability. Prefer extending a suitable public
  capability when a concrete gap remains. Justify a new mechanism against that
  alternative, including what future changes can reuse or retire.
- Distinguish implemented behavior, authorized plans, possible directions and
  version-scoped history. Discussion creates no required work or reserved interface.
- Let concrete problems drive small, verifiable changes. Foundational risks or
  clear high-return improvements may justify earlier structural work: establish
  the cost or risk, expected benefit and verification without requiring an incident.
- Evidence-based, authorized migrations may revise Owner boundaries with their
  callers and proof. These principles add no scoring system, proposal template or
  approval step and do not interrupt authorized implementation.

### Planning

Use `xa-mass-planning` only when the user asks to write or revise an engineering
plan. Keep brainstorming, ROI comparisons, architecture discussions and Owner
reviews conversational unless the user also asks for a plan.

### Implementation Judgment

When asked to implement an agreed plan, proceed within its authorized scope.
Preserve agreed outcomes, explicit constraints, delivery checkpoints and proof
strength. Recheck design assumptions against current callers and new evidence.
Adapt the approach without further approval when those commitments hold.
If existing behavior already meets a requirement, verify it and skip redundant
work. Report material deviations, the evidence behind them and how the revised
solution was verified.

If a change would cross an agreed boundary, such as business semantics,
authority, security, cost limits or required guarantees, explain the tradeoff
and obtain a decision before that change. Continue independent authorized work.

### Engineering Evidence

- Agents must independently review implementation and experimental results for
  engineering quality even when functionality, tests and performance targets pass.
  During implementation, follow ownership and growth along the real call path.
  Separate fixed, per-instance and per-operation costs, idle work and active load.
- Before handoff, identify, explain and report disproportionate resource use,
  avoidable complexity, adverse scaling and duplicate mechanisms. Separate facts,
  supported hypotheses and unknowns. Acceptance criteria limit what a proof
  establishes. They do not define the full standard of engineering quality.
- Set representative targets independently of current throughput. Keep measured
  capability, release criteria and optimization priority distinct. Preserve
  failures and inconclusive results. Explain changes to workload, resources,
  windows, denominators or success criteria [before comparing evidence](doc/guide/verification.md#如何审查看似正常的运行).
- Keep recurring proofs for enduring risks. Retire duplicates only when the
  replacement detects the same failures across the required boundaries.
  A focused investigation can end with a reproducible finding. Review grants
  no authorization to run workloads, alter thresholds or use external resources.

## Trust Order

Choose evidence by the question, affected Owner and claim, not by a fixed ranking
of document types or test layers.

| Question | Evidence and limits |
| --- | --- |
| What is implemented now? | Current production code and its actual callers/assembly; test source shows intended assertions, not an executed result. |
| What has been verified? | Executed proof for that claim, with its tested commit/worktree, configuration, environment and result. CI success covers only the selected assertions; a source link or site build is not runtime proof. |
| What behavior is required? | The requested outcome and applicable Owner contracts, including an authorized migration. Current code or a passing test can still fail that requirement. |
| What happened previously? | Immutable, version-scoped records. Their result does not automatically apply to changed code or conditions. |

Current prose must agree with implementation and applicable proof evidence;
it does not overrule a demonstrated result. Resolve disagreements within those
scopes: correct stale documentation, report confirmed code defects, and repair
behavior only when the task covers it. Do not change production merely to match prose.

## Authority And Change Rules

| Owner | Authority |
| --- | --- |
| Kernel | Mechanical scheduling state, Scores, resources and exact execution claims |
| Pacer | Kernel scheduling policy, bounded rounds, retry/recovery and lifecycle |
| Matching | Properties, qualification, fixed queries, indexes and bounded candidate evidence |
| Server | API admission, identity, application use cases, routing, correlation and assembly |
| Transport | Delivery of decided Commands and endpoint-local Handler execution |

Behavioral domains do not create modules or relocate mutation authority. Do not
move candidate selection, Worker lease, TaskItem claim, retry, recovery or Task
finality into Server or Transport. Boot, Distribution, Scenario, Android, frontend
and proof surfaces retain their [existing Owners](README.md#authority-and-dispatch).

- Call out core authority or scheduling-flow changes in the implementation plan,
  report and Owner document; implement only explicitly discussed and authorized
  mechanism changes. Preserve owners for truth, evidence, address, correlation,
  projection and hints.
- Treat new Kernel operations as long-lived costs. Prefer caller-bounded identities,
  same-key aggregation and owner-local operations. Keep cross-key fan-out, global
  discovery, owner-spanning aggregation and background coordination in the caller
  or policy unless a named invariant proves otherwise.
- Keep Scores opaque outside their Owner. Pacer may retain, associate, exact-compare
  and return raw scores; it must not decode, construct or calculate coordinates.
  Opacity does not require another wrapper class.
- Build Redis keys from `RedisKeyspace`'s fixed `xa_mass:<scope>` base; each Owner
  appends only its domain suffix. Proofs use unique `test_*` scopes and clean only
  their exact scope with `SCAN` plus `UNLINK`, never `KEYS`, `FLUSHDB` or `FLUSHALL`.
- Best-effort hints must not become correctness prerequisites. A bounded evidence
  handoff may be lossy across process failure; local capacity is retryable
  backpressure when upstream already owns bounded retry, not semantic rejection.
- Do not add bridge layers, compatibility aliases, mirrored DTOs, fallback Owners
  or speculative modules. The bounded Pacer lifecycle bridges in its
  [public boundary](kernel_pacer_jvm/README.md#public-boundary) are the explicit
  internal assembly exception.
- Authorize operations by effective capabilities and resource scope. Keep
  role presets with their application and account persistence with Server.
  Adding a role must not grant unreviewed platform operations.
- Keep module-coded exceptions local: `errorCode + owner.method operation + message
  + cause`. Put context in safe logs/traces; never log opaque Worker payload or
  result content. JVM-only modules use `System.Logger`; Android-consumed Java 11
  modules use `java.util.logging`.
- Apply the [storage principles](README.md#storage-principles) and the
  [ownership table](server_jvm/README.md#storage-and-runtime-data-ownership).
  Default to PostgreSQL for long-lived platform and application business data.
  Each Owner controls its schema, constraints, transactions and access logic.
  Use platform migrations, backups and recovery. Justify a different store
  against the existing facilities and its ongoing operating cost.
- Release Preview is currently a pre-delivery environment. Prefer one working
  path and a tested forward upgrade. Do not add compatibility layers solely to
  keep older Preview binaries working. Keep applied migrations immutable and
  preserve data and revocations. Declare a Production compatibility baseline
  after reseller and pricing contracts settle, as described in
  [migration compatibility](distribution/server/POSTGRESQL.md#migration-compatibility).
- Preserve Redis Runtime Data ownership and atomic operations across restarts.
  Never mirror Redis state or introduce SQL in Kernel, Pacer, Matching or Transport.
  Use immutable snapshots for hot authorization, routing, pricing and refill.
  Keep independent master keys outside PostgreSQL and remote credentials on the Host.
  Update architecture allowlists and database proofs when ownership changes.
  SQLite and legacy platform business files are offline migration inputs only.
- Update the owning mechanism document in the same change as behavior.

## Applicable Owner Contracts

Use these entrypoints for the affected path, not as a serial reading checklist.
The root module map and [development guide](doc/guide/development/index.md) locate
business, capability and observation Owners.

| Change | Required contract entrypoints |
| --- | --- |
| Kernel operations, dependencies or Scores | [Production caller closure](kernel_jvm/README.md#production-call-closure), [boundaries](kernel_jvm/README.md#boundaries), affected mechanical Owner and [Result commit contract](kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md) for Score/content changes |
| Cross-owner scheduling or Pacer policy | Affected [scheduling mainline](doc/kernel/scheduling-overview.md), including scale/liveness when applicable; [Pacer assembly guardrails](kernel_pacer_jvm/doc/application-assembly.md#guardrails) and affected Dispatch/Result Policy |
| Matching queries, refill, resources or lifecycle | [Matching Owner](worker_matching_jvm/README.md#owner-boundary), affected query/refill/failure clauses and [fixed composition](worker_matching_jvm/README.md#fixed-resource-composition) for resource/lifecycle changes |
| Server API, access, accounts, Task data or Scenario composition | Affected [Server operation](server_jvm/README.md#projects-tasks-and-results), [response rules](server_jvm/README.md#api-reference-and-response-contract) and [assembly boundaries](server_jvm/README.md#assembly-boundaries); affected Scenario Owner and [Boot](server_boot_jvm/README.md) for composition |
| Events, wire shape or delivery | [Delivery Contract](transport/worker-delivery-contract/README.md) and [Event Catalog](transport/EVENTS.md); affected [Adapter loops/lifecycle](transport/netty-adapter/README.md#delivery-processes) |
| Worker lifecycle or capabilities | [Core run](transport/worker-core/README.md#one-worker-run), affected Java/Android Owner, including [Android callback admission and close](transport/android-worker/README.md#callback-admission-and-close); [Simulator](worker_simulator_jvm/README.md) or [Android Host](xa-android/README.md) for capability/Host changes |
| Proof, frontend or delivery | Affected [Proof Registry entry](doc/testing/proof-registry.md) and linked Integration workload/fault/evidence/assertion clauses; [Frontend](frontend/README.md), [Distribution](distribution/server/README.md) or [Preview](distribution/server/PREVIEW.md) for those surfaces |

## Verification And Execution

Select checks by the changed claim through [TESTING](TESTING.md#selection-decision)
and the [Proof Registry](doc/testing/proof-registry.md). Behavior changes require
the focused Owner lane first; Redis concurrency/atomicity and runtime claims need
their named real-infrastructure proof. Documentation-only changes use Docs Contract
and link/content review without runtime proofs, even when describing a runtime mechanism.

For compilation, tests, packaging and CI, follow the existing
[long-command and waiting guidance](TESTING.md#long-running-commands-and-ci-waiting).
Do not create a sub-agent solely to wait. Keep searches and output scoped, reuse
established evidence and report meaningful changes instead of unchanged logs or
repeated analysis.

Before completion, run `git diff --check`; scan affected references after removals
or renames; confirm historical material is not linked as current truth. Report
checks actually run and required proof that could not run. Distinguish source
inspection, executed proof, submitted changes and externally applied results.
Finish independent authorized work and state remaining dependencies; do not claim
completion while a required external step remains pending.

## Documentation And Environment Boundaries

Keep one current source for each contract and follow
[publishing and maintenance](doc/README.md#publishing-and-maintenance) for guide,
Owner and skill updates. Pruning must preserve raw proof records and the active
release-tool contract.

Ordinary development and review use repository evidence and selected local/CI
checks. Access GCP, host records or credentials, deploy Releases or perform public
acceptance only when explicitly included in the task. An undeployed change is not
unfinished ordinary development. For authorized environment work, follow the
[Release Preview guide](doc/guide/operations/deploy.md#release-preview), target
Release contract and actual operation records; external capacity work starts from
the dated [public acceptance closeout](doc/guide/capabilities.md#external-public-closeout).
Closed investigations do not require repeating historical failed loads.

Treat release and deployment as independently resumable operations. Start from
[release status](distribution/server/README.md#release-operations) with the requested
version and any pinned commit or run. An operator can choose parameters within
explicit authority. Prior conversation, a vanished client directory and process
memory cannot establish publication, an authorized charge or a completed call.
Use existing receipts and report uncertain effects before retrying. The normal
handoff must work from a fresh session.

For releases carrying the [standard installer](distribution/server/src/main/dist/DEPLOY.md),
use the verified target ZIP and its bundled `xa-mass deploy`. Treat the active
operation, database binding, live services and admission checks as handoff evidence.
Reconcile uncertain state before retrying. Keep the original recovery point
and never infer permission to issue a paid call, release or environment change.
Finish legacy operations with their own reviewed release contract.

A replacement operator must be able to resume from the verified package,
target records and current authorization. Start at [Agent handoff](distribution/server/src/main/dist/DEPLOY.md#agent-handoff).
Check the active operation before creating decisions. Keep single-use business
inputs separate from environment defaults. Never replace an uncertain call or
fund a wallet to make an upgrade pass. Owners changing existing installations
ship any required decisions, actions, effective-state checks and retry proof
with the change. Keep scheduled monitoring independent of initial admission.
Reuse the application's existing acceptance cases for necessary on-host checks.
Keep feature correctness and data conversion coverage in development and Release
Proof. Only changes to infrastructure, upgrade prerequisites or core service
availability should require a change to the general deployment tool.

For an authorized Release Preview upgrade, identify the core tasks a real member
and operator must complete. Check effective settings before switching and verify
those tasks on the installed build. A disabled or hidden required feature, or a
missing receipt, leaves acceptance pending. Preserve login identities and data
without carrying forward obsolete access modes. Follow the [XA LLM handoff](distribution/server/README.md#external-host-handoff)
for LLM deployments.

[Distribution local launch](distribution/server/README.md#source-launch) and
[staging ingress](distribution/server/src/main/dist/examples/staging-ingress/README.md)
own process/configuration and gateway procedures. Cleanup is limited to owned
processes, touched ADB mappings and explicitly owned temporary scopes; do not take
over unrelated processes or expand cleanup to other data.
