# XA Mass

For a formal release start with [release status and publication](distribution/server/README.md#release-operations).
For an installed environment use the verified target ZIP and its [deployment entry](distribution/server/src/main/dist/DEPLOY.md).

Full Server deployments require PostgreSQL 17 and Redis. Follow the
[database setup and migration guide](distribution/server/POSTGRESQL.md) before first launch.
Workers and SDKs retain their existing transport and authentication contracts.

Status: current cross-module architecture and repository entrypoint.

XA Mass runs business Tasks on fleets of Java and Android Workers. A **Project**
identifies the business and the Worker resources it may use. For example, a caller
can submit texts for MD5 calculation in a finite **Task**. Each Item specifies an
event, its input and which Workers qualify. After approval, the **Runtime**
schedules the work, eligible Workers run their installed Handlers, and the caller
can read progress and Results.

For repeated calls, the caller can use a prepared RPC channel in the same Project
when its bindings allow it. A **Scenario** such as Batch Checks adds a business
workflow around execution, including seed import, a quote and a classified CSV.

## Start Here

- **第一次了解项目：** [架构图](doc/guide/architecture.md#平台如何对外提供价值)展示谁提交、谁执行、结果如何返回。[中文指南](doc/guide/index.md)可按业务需求查入口。
- **运维现有环境：** [接管、部署与运行](doc/guide/operations/deploy.md#release-preview) →
  [配置与数据](doc/guide/operations/configuration.md)、[按现象排障](doc/guide/operations/troubleshooting.md)。
  先确认环境身份、授权和已安装能力；明确的环境任务才访问主机。
- **本地体验：** [快速启动](doc/guide/quick-start.md) →
  [第一个 MD5 任务](doc/guide/first-task.md)，使用 Preview 的演示配置。
- **已有开发任务：** 新需求先看[该改哪一层](#choosing-where-a-new-requirement-belongs)；已知改动点可直接[按任务定位 Owner](doc/guide/development/index.md)。
- **验证与能力：** [证明如何选](doc/guide/verification.md)、
  [有日期和条件的能力摘要](doc/guide/capabilities.md)。已结束的公网调查保留边界与证据，
  不作为继续重跑历史负载的待办。

The Console and packaged Runtime/Preview serve this documentation at `/docs/`.
Guides explain user steps and navigation; the existing Owner Markdown remains
the source of mechanism contracts. Current documentation describes its source
version, not an API stability promise or a compatibility layer for older deployments.

## Reading Path

Choose a route by the question at hand. For a change, check HEAD and the worktree,
then trace the behavior to the module that owns it (its **Owner**) and the
[evidence for that behavior](AGENTS.md#trust-order).

| Task | Read | Stop expanding when |
| --- | --- | --- |
| Quick orientation | Opening example above and the [architecture diagram](doc/guide/architecture.md#平台如何对外提供价值) | You can trace one request from an authorized Project to a Worker's Handler and back to a Result. |
| New execution requirement or experiment | [Choosing where a new requirement belongs](#choosing-where-a-new-requirement-belongs), then the applicable Owner | You can describe how the existing execution path serves the requirement and identify any specific change it needs. |
| Full technical handoff | This summary, the complete [behavior mainline](doc/kernel/scheduling-overview.md), then Owner/proof navigation | State ownership, main calls, failure boundaries and evidence locations are clear. |
| GCP / Release Preview maintenance | [Environment role and handoff](doc/guide/operations/deploy.md#release-preview), then read-only environment records; target release notes or an affected Owner only as needed | Release identity, configuration coordinates, completed/pending acceptance and the requested operation are clear. Environment maintenance alone does not require the scheduling mainline. |
| Cross-owner mechanism change | This summary and authority map; the three [overview chapters](doc/kernel/scheduling-overview.md#system-behavior-model); affected Dispatch, Results, Scale or [Delivery](doc/kernel/worker-delivery-dispatch.md) sections; applicable Owners, callers, assembly and proof | Every affected input, state writer, consumer, call order and failure window has been checked. Follow adjacent modules only where they participate in that chain. |
| Local change | The responsible Owner's applicable contract, the change site and its direct callers/consumers, then relevant validation | The local effect is understood. Escalate to the cross-owner route if state, authority or lifecycle propagation crosses that boundary. A local prose/link change does not require the scheduling model or runtime proof. |

For a cross-owner change, the three overview chapters run from **System Behavior
Model** through **Behavior Domains And Owners**. Follow the affected path into
the [module map](#authority-and-dispatch) or [Kernel index](doc/kernel/README.md)
and its [production callers](doc/kernel/scheduling-overview.md#production-and-proof-pointers).
Read the Owner's applicable contract and its mandatory linked clauses.

[AGENTS](AGENTS.md) governs changes. The [Documentation Index](doc/README.md)
identifies the contract for each topic. Use the [Proof Registry](doc/testing/proof-registry.md)
for what a lane proves and [TESTING](TESTING.md) for how to run it.

### Choosing where a new requirement belongs

| Concept | Architectural role |
| --- | --- |
| [Project](server_jvm/README.md#projects-and-explicit-rpc-tasks) | First-class boundary for business attribution and resource access. Server enforces caller permissions, Project access, Task ownership and the Project's bindings to Pools and targeted queries within Worker Groups. |
| [Runtime / Tasks](server_jvm/README.md#projects-tasks-and-results) | Execution core. Finite Tasks run batches of Items. Prepared RPC channels accept repeated calls. The Runtime schedules eligible Workers and tracks Item outcomes and Results. |
| [Scenario](server_jvm/README.md#assembly-boundaries) | Optional business adapter around a Project. Callers can submit raw Tasks in a Project without a Scenario. A Scenario can supply a dedicated UI, input validation and conversion, Result interpretation or billing. Where it owns inputs exclusively, use its business entry point. |

**Start with an authorized Project whose business scope fits the request.** Identify
the installed Handler, the Item payload, the allowed Worker selector and the Result
the caller needs. When those fit, the caller can run the experiment as a Task or RPC
call and interpret the Result. Use the [workbench](doc/guide/usage/workbench.md) or
HTTP API for raw finite Task writes. The [Java SDK](runtime_client_jvm/README.md)
supports raw RPC, the Batch Checks workflow and selected Task and Result reads.

| What does the requirement change? | Where to make the change |
| --- | --- |
| Who owns the work or may use a resource | Grant the user access to the appropriate Project. Change its bindings when the business should gain or lose resource access. Create a separate Project when distinct business attribution or access must persist. |
| Which Workers qualify | Pass new criteria to an enabled query when it supports them. **Platform-level instantiation (no code):** instantiate an existing Pool Type (`ANY`, `WINDOW`, `TARGET`, `QUALITY`) as a named Pool bound to Groups via `POST /api/v1/pools` (hot-swapped in Matching and persisted in PostgreSQL), then authorize it in a Project—`/api/v1/pools` instantiates existing mechanisms, not a dynamic rule engine. **Mechanism-level extension (Java + TCK):** add a new Pool Type in `worker_matching_jvm` via `PoolRegistration` and `PoolStrategyContractTest`. [Matching composition](worker_matching_jvm/README.md#fixed-resource-composition) |
| What the Worker does | Install or extend a Handler on the Worker Host. A remote Host or an [in-process Adapter](server_jvm/README.md#built-in-adapter) registers a short name such as `string.md5.batch`. The Group declaration and Item use the full event name `extension.worker.string.md5.batch`. [Capability walkthrough](doc/guide/development/walkthrough.md) |
| How people submit or interpret work | Extend the relevant Scenario, or add one when users need a repeatable business workflow such as quoting an import and exporting classified results. |
| What execution must guarantee | If the existing contract falls short, name the operation, the condition and the required outcome (for example, what must survive a retry). Take that specific gap to its [Owner](#authority-and-dispatch). |

## Authority And Dispatch

| Module | Responsibility and detailed Owner |
| --- | --- |
| [Kernel](kernel_jvm/README.md) | Mechanical scheduling state, Scores, resources, execution admission and exact claims |
| [Pacer](kernel_pacer_jvm/README.md) | Kernel scheduling policy, bounded rounds, retry/recovery decisions and lifecycle |
| [Matching](worker_matching_jvm/README.md) | Worker/Platform Properties, query functions, indexes, Pool maintenance and candidate stock |
| [Server](server_jvm/README.md) | Runtime API, validation, identity/Binding, cross-owner use cases, routing and assembly |
| [Java Runtime client](runtime_client_jvm/README.md) | Caller-side API for identity, resource provisioning, raw RPC and finite Batch Checks over HTTP |
| [Server Boot](server_boot_jvm/README.md) | Sole production main, Boot JAR, production YAML and explicit profiles |
| [Transport](transport/README.md) | Adapter routes/delivery; Worker-local Event Handlers and execution evidence; Java and Android SDKs |
| [XA LLM](xa-llm/README.md) | Native Messages and Responses, model access and scheduling, dedicated workspace, independently packaged Worker Host and application evaluation |
| [XA Android](xa-android/README.md) | Android application, device capabilities and external Worker SDK consumption |
| [Frontend](frontend/README.md) | Runtime observation, scenario pages, finite Task files, Direct Debug and public Mock demo |
| Distribution | [Server Runtime and Preview](distribution/server/README.md), [Worker SDK](distribution/worker-sdk/README.md), [Worker Simulator kit](distribution/worker-simulator/README.md): packaging existing owners |

Matching selects bounded candidate evidence; Kernel decides whether the current
Worker and Item can be assigned. Server routes an
already-owned command or result; Transport delivers it and invokes a local
handler. Neither Server nor Transport selects replacement Workers or decides
scheduling eligibility.

## Storage Principles

Classify data by the fact it represents and the operations that keep it
consistent. Access frequency and survival across restarts alone do not
determine ownership.

- **Storage Data.** PostgreSQL is the default for business records the platform
  or its applications maintain across processes and versions. Each Owner defines
  its schema, constraints, transaction boundaries and access logic. The platform
  coordinates [migrations, backups and recovery](distribution/server/POSTGRESQL.md).
- **Runtime Data.** Redis Owners retain their state transitions and atomic
  operations, including long-lived Worker registrations and the Batch Checks approval intent.
- **Platform Wallet.** Each user has one wallet. Authorized applications share its
  service points (one point represents CNY 1 of service). The platform issues Credits and maintains the
  balance. Applications set prices, choose when to charge and explain each debit.
  The [wallet and application](server_jvm/README.md#user-credit-accounts) commit the
  balance delta and the corresponding consumption fact in one PostgreSQL transaction.
  Matching keeps bounded candidate stock in memory. A saved Pool target and
  the candidates that currently satisfy it have different lifecycles.
- **Deployment and external data.** Deployment settings, independent secrets,
  supplier resources and temporary files follow their own lifecycle and trust
  boundaries. Remote Host credentials stay with the supplier.

Use the [Server ownership table](server_jvm/README.md#storage-and-runtime-data-ownership)
to place new state. Release Preview permits coordinated program and schema
changes before the Production baseline is declared. Append migrations, preserve
business data and verify the [upgrade boundary](distribution/server/POSTGRESQL.md#migration-compatibility).

## Main Paths

[Worker observation](frontend/README.md#worker-observation) shows who
registered a sampled Worker using the [Server identity record](server_jvm/README.md#external-worker-providers).
This identifies the supplier even after disconnection or loss of supply
privileges. Check connection, scheduling and application eligibility separately.

A Task declares supply separately from Item queries. For an opted-in service
operators can [adjust refill targets](server_jvm/README.md#managed-refill)
without replacing the Task. Lower targets leave existing candidates to normal
consumption and expiry. Coverage does not reserve Workers.


The execution loop tracks Task/Item progress, retries, termination and later outcomes.
It also tracks Worker resources, including scheduling state and accepted facts.
Matching supplies candidates, Execution admits and delivers the work, and Convergence
applies feedback to the responsible Owners for the next round.
The supported load shape is a bounded set of active Tasks, many Items per Task and
many Workers within finite Groups.

```text
TASK ADMISSION
API -> Server admission with Matching -> Kernel Task descriptors and Items

POOL SUPPLY (independent of Item dispatch)
Task supply declarations -> Pacer candidate generation -> Matching Pool qualification

ITEM DISPATCH
due Items -> Matching query -> Kernel execution admission and Item claim
    -> Pacer Command -> Server / Transport -> Worker
    -> feedback to the responsible Owners -> later work/resource decisions

DIRECT_CALL
caller-selected target -> Server correlation -> Adapter / Worker -> caller observation
```

The [scheduling mainline](doc/kernel/scheduling-overview.md#dispatch-mainline)
connects supply, independent Item queries and exact execution admission.
The [delivery boundary](doc/kernel/worker-delivery-dispatch.md) follows Prepare,
Command and observation handoffs, including DIRECT_CALL's best-effort limits.
[Result storage](kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md)
and the [Worker Reporter contract](transport/worker-core/README.md#later-task-outcome-observations)
explain independent finality, failure windows and later observations.

A scheduled execution can also deliver transient increments. The Java
[streaming Handler](transport/worker-core/README.md#streaming-execution)
uses the existing TASK Command and terminal Report path. The application
chooses the client protocol. See the [execution and cancellation example](doc/guide/architecture.md#流式执行与取消)
for the distinction between closing a reader and returning capacity.

## Active Surfaces

[Message Campaigns](scenarios/message-campaigns-jvm/README.md) and
[Batch Checks](scenarios/batch-checks-jvm/README.md) validate realistic business
workloads: message delivery/later receipts, and
one-shot lookups with assignment-window observations. Each owns its business
state and assertions; these validation surfaces do not commit to separate product
deployments. [Boot](server_boot_jvm/README.md#platform-and-preview) owns their
shared Preview assembly, and [Coexistence](integrations/scenario-coexistence/README.md)
owns the shared-Worker business proof.

Independent consumers own their business decisions, implementation and
acceptance. [XA Android](xa-android/README.md) supplies device capabilities.
[XA LLM](xa-llm/README.md) schedules shared model capacity for
[Anthropic Messages](xa-llm/README.md#native-messages-gateway) and
[OpenAI Responses](xa-llm/README.md#codex-and-responses).
A standard client can call with a Base URL, Consumer key and model.
[Provider affinity](xa-llm/README.md#session-provider-affinity) is optional.
The API runs in Boot, the [workspace](xa-llm/README.md#console-workspace)
shares the Console build and [browser login](server_jvm/README.md#browser-login). Choose a [built-in Host](xa-llm/README.md#built-in-host),
an independent [Worker Host](xa-llm/README.md#standalone-worker-host) or both in one pool.
The [Worker Simulator](worker_simulator_jvm/README.md) supplies additional test capabilities.

[Server](server_jvm/README.md#projects-and-explicit-rpc-tasks) rejects the retired `default` Project ID. Administrators
can manage non-exclusive host Projects in the PostgreSQL control plane.
RPC channels require explicit preparation. Projects do not partition Kernel
scheduling or Matching stock. For an overall handoff, read Scenario workloads
after the platform mainline to distinguish business state from scheduling and
delivery truth.

## Runtime And Deployment

For a standard Linux installation, verify and extract the target Runtime ZIP.
Use its [DEPLOY.md](distribution/server/src/main/dist/DEPLOY.md) and
`./xa-mass deploy --version "$VERSION" --config /etc/xa-mass/deployment.yaml`.
Start with the [handoff steps](distribution/server/src/main/dist/DEPLOY.md#agent-handoff).
Inspect `status` and the dry run before a new operation. Supply the returned
decision template via `--inputs` only for authorized changes. Resume unfinished
work with the original package and configuration. The target retains its receipts. A new binary
does not authorize a cloud deployment or a billable model request.

Use [Boot](server_boot_jvm/README.md) for main, profiles and page/Scenario assembly;
[Server Distribution](distribution/server/README.md) for artifacts, prerequisites
and delivery commands; and [Preview](distribution/server/PREVIEW.md) for the
Server/Simulator launcher. Worker SDKs are [published separately](distribution/worker-sdk/README.md), and
external users run the published [Worker Simulator kit](distribution/worker-simulator/README.md).
The [independent Java consumer](integrations/independent-runtime/consumer/README.md) builds its Worker and caller from the SDK ZIP and provisions their resources over HTTP. Server never starts Worker processes. AgentForge consumes release artifacts and
public APIs. Within one Redis scope, only one Server may enable Pacer; the
[Pacer lifecycle contract](kernel_pacer_jvm/doc/application-assembly.md#lifecycle) defines this boundary.

For local work, `python run_local_runtime.py` starts the business Preview;
`--profile default` starts the plain platform and `--profile consumer` selects
Server/Adapter with Batch Checks and Messages enabled by default. Consumer deployments
supply their business configuration and resources; they start no Worker process.
The linked delivery documents own the complete
build, configuration and launch procedures.

The [public UI demo](https://frontend-kylerrun-s-projects.vercel.app) uses Mock
data. Real Runtime observation requires a running Server; its live API
reference is `/scalar`, while the demo's static reference cannot send requests.

The [human architecture guide](doc/guide/architecture.md) projects the same
behavior model and Owner boundaries into the shared documentation site.
