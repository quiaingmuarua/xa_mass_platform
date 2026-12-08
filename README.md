# XA Mass

Status: current cross-module architecture and repository entrypoint.

XA Mass is a closed-loop execution Runtime for heterogeneous, changing Workers.
It connects business work with resources under explicit scheduling and execution
authority, and uses execution feedback and external observations to update work
progress and subsequent resource selection.

The work side tracks Task/Item progress, retries, termination and later results.
The resource side tracks Worker scheduling state, facts and candidate resources.
Three behavioral domains connect these two state lines:

- **Matching** organizes supply, qualification and candidate selection for work.
- **Execution** obtains execution authority, delivers Commands and invokes Worker Handlers.
- **Convergence** interprets internal feedback and external observations to update
  work progress, resource state, facts and business/resource observations.

The supported load shape is a small bounded active Task set, many Items per
Task, and many Workers inside finite Groups.

## Start Here

- **使用与运维现有环境：** [中文指南](doc/guide/index.md) →
  [接管、部署与运行](doc/guide/operations/deploy.md#release-preview) →
  [配置与数据](doc/guide/operations/configuration.md)、[按现象排障](doc/guide/operations/troubleshooting.md)。
  先确认环境身份、授权和已安装能力；明确的环境任务才访问主机。
- **本地体验：** [快速启动](doc/guide/quick-start.md) →
  [第一个 MD5 任务](doc/guide/first-task.md)，使用 Preview 的演示配置。
- **开发与 Agent：** [按任务定位 Owner](doc/guide/development/index.md)，
  再使用下面的 Reading Path 和 [AGENTS](AGENTS.md)。
- **验证与能力：** [证明如何选](doc/guide/verification.md)、
  [有日期和条件的能力摘要](doc/guide/capabilities.md)。已结束的公网调查保留边界与证据，
  不作为继续重跑历史负载的待办。

The Console and packaged Runtime/Preview serve this documentation at `/docs/`.
Guides explain user steps and navigation; the existing Owner Markdown remains
the source of mechanism contracts. Current documentation describes its source
version, not an API stability promise or a compatibility layer for older deployments.

## Reading Path

Check HEAD, the worktree and requested scope first. Choose the route below;
reuse established session evidence and refresh only what changed.
Each new session should be able to reconstruct the current system through these
sources without a previous chat. Use documents to locate behavior, its Owner and
the reasons for its boundaries; check mutable details against current code and
the [evidence for the relevant claim](AGENTS.md#trust-order).
Ordinary development and orientation use repository evidence and the selected
local/CI proofs. GCP records are needed only when the task includes that deployed environment.

| Task | Read | Stop expanding when |
| --- | --- | --- |
| New execution requirement or experiment | [Choosing where a new requirement belongs](#choosing-where-a-new-requirement-belongs), then the applicable Owner | You can describe how the existing execution path serves the requirement and identify any specific change it needs. |
| First overall handoff | This summary, the complete [behavior mainline](doc/kernel/scheduling-overview.md), then Owner/proof navigation | State ownership, main calls, failure boundaries and evidence locations are clear. Do not open every Owner, integration or historical record. |
| GCP / Release Preview maintenance | [Environment role and handoff](doc/guide/operations/deploy.md#release-preview), then read-only environment records; target release notes or an affected Owner only as needed | Release identity, configuration coordinates, completed/pending acceptance and the requested operation are clear. Environment maintenance alone does not require the scheduling mainline. |
| Cross-owner mechanism change | This summary and authority map; the three [overview chapters](doc/kernel/scheduling-overview.md#system-behavior-model); affected Dispatch, Results, Scale or [Delivery](doc/kernel/worker-delivery-dispatch.md) sections; applicable Owners, callers, assembly and proof | Every affected input, state writer, consumer, call order and failure window has been checked. Follow adjacent modules only where they participate in that chain. |
| Local change | The responsible Owner's applicable contract, the change site and its direct callers/consumers, then relevant validation | The local effect is understood. Escalate to the cross-owner route if state, authority or lifecycle propagation crosses that boundary. A local prose/link change does not require the scheduling model or runtime proof. |

The three overview chapters are **System Behavior Model**, **Convergence Sources
And State** and **Behavior Domains And Owners**; they end before **Independent
Scheduling Truth**. The full mainline is required for an overall handoff, not
as a precondition for every new task.

Use the module map below or [Kernel index](doc/kernel/README.md) to locate an
Owner, and [code/proof pointers](doc/kernel/scheduling-overview.md#production-and-proof-pointers)
to trace its implementation. The complete applicable contract includes the
relevant chapters and their mandatory linked constraints, not every chapter in
the file. [Proof Registry](doc/testing/proof-registry.md) defines each lane's
claims; [TESTING](TESTING.md) owns commands and selection. Open only the affected
lane and scenario. These indexes are alternative navigation surfaces, not a
serial reading checklist.

The [Documentation Index](doc/README.md) identifies each document's role.
[AGENTS](AGENTS.md) governs changes, including the
[evolution principles](AGENTS.md#evolution-principles). Current implementation,
authorized plans, possible directions and historical evidence have different
status; source pointers alone do not establish a passing proof.

### Choosing where a new requirement belongs

| Concept | Architectural role | Responsibility |
| --- | --- | --- |
| [Project](server_jvm/README.md#projects-and-explicit-rpc-tasks) | First-class business and resource authorization boundary | Organizes a business's right to use resources: records Task attribution and authorizes Pool-backed and unpooled targeted scheduling within Worker Groups. Server checks caller role, Project access and Task ownership. |
| [Runtime / Tasks](server_jvm/README.md#projects-tasks-and-results) ([workbench](doc/guide/usage/workbench.md), [SDK](examples/runtime-client/README.md)) | Execution core | Raw execution entry for finite Tasks and prepared RPC channels: accepts Tasks and Items, schedules eligible work for Worker Handlers, and tracks progress, outcomes and Results. |
| [Scenario](server_jvm/README.md#assembly-boundaries) | Optional productized adapter | Optional business surface layered on top of Runtime: dedicated UI, input translation/validation, Result interpretation, approval and billing. |

A Project can be declared and used without any Scenario; callers submit raw Tasks
directly through `Runtime / Tasks` (HTTP API, SDK or `/runtime/tasks`). A Scenario
is an optional productized form for a Project and may declare an exclusive business
input owner; when present, submit inputs through that owner's entry point.

Default goal: **express new execution requirements directly through existing
`Runtime / Tasks` whenever possible**, escalating in cost order only when a lower
layer cannot serve the requirement:

1. **Reuse an existing authorized Project + `Runtime / Tasks`**: check first whether
   a finite Task or prepared RPC channel can express the work with an installed
   Handler, allowed Worker selector and Item payload. If the caller can consume the
   Result/export directly, the workbench or a client program is the entire
   implementation—do not create a new Project for an experiment, and do not build a
   Scenario by default.
2. **Adjust grants/bindings or add a Worker Handler**: grant users access to the
   existing Project, update its Group/Pool/targeted bindings when resource scope
   changes, or implement a new `extension.*` Handler on the Worker Host when a new
   worker-side action is needed.
3. **Create a Project or add/extend a Scenario only for lasting product boundaries**:
   create a new Project only when a distinct, lasting business or authorization
   boundary is required; extend or add a Scenario only when users need a repeatable
   productized workflow (import, quote/billing, dedicated UI or business result
   interpretation).
4. **Change a platform mechanism last**: propose changes to Kernel, Pacer, Matching,
   Server or Transport only when a required execution guarantee cannot be expressed
   by existing `Runtime / Tasks`. State the exact operation and condition where the
   current path falls short, then follow the [responsible Owner](#authority-and-dispatch).

## Authority And Dispatch

| Module | Responsibility and detailed Owner |
| --- | --- |
| [Kernel](kernel_jvm/README.md) | Mechanical scheduling state, Scores, resources, execution admission and exact claims |
| [Pacer](kernel_pacer_jvm/README.md) | Kernel scheduling policy, bounded rounds, retry/recovery decisions and lifecycle |
| [Matching](worker_matching_jvm/README.md) | Worker/Platform Properties, query functions, indexes, Pool maintenance and candidate stock |
| [Server](server_jvm/README.md) | Runtime API, validation, identity/Binding, cross-owner use cases, routing and assembly |
| [Java Runtime client](runtime_client_jvm/README.md) | Caller-side API for identity, managed RPC and finite Batch Checks over HTTP |
| [Server Boot](server_boot_jvm/README.md) | Sole production main, Boot JAR, production YAML and explicit profiles |
| [Transport](transport/README.md) | Adapter routes/delivery; Worker-local Event Handlers and execution evidence; Java and Android SDKs |
| [Frontend](frontend/README.md) | Runtime observation, scenario pages, finite Task files, Direct Debug and public Mock demo |
| Distribution | [Server Runtime and Preview](distribution/server/README.md), [Worker SDK](distribution/worker-sdk/README.md), [Worker Simulator kit](distribution/worker-simulator/README.md): packaging existing owners |

Matching selects bounded candidate evidence; Kernel decides whether the current
Worker and Item can be assigned. Server routes an
already-owned command or result; Transport delivers it and invokes a local
handler. Neither Server nor Transport selects replacement Workers or decides
scheduling eligibility.

## Main Paths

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

## Active Surfaces

[SMS Reception](scenarios/sms-reception-jvm/README.md),
[Message Campaigns](scenarios/message-campaigns-jvm/README.md) and
[Batch Checks](scenarios/batch-checks-jvm/README.md) validate realistic business
workloads: number leases/latest SMS results, message delivery/later receipts, and
one-shot lookups with assignment-window observations. Each owns its business
state and assertions; these validation surfaces do not commit to separate product
deployments. [Boot](server_boot_jvm/README.md#platform-and-preview) owns their
shared Preview assembly, and [Coexistence](integrations/scenario-coexistence/README.md)
owns the shared-Worker business proof. The independent
[Worker Simulator](worker_simulator_jvm/README.md) and
[Android Host](xa-android/README.md) exercise real Worker SDK capabilities and lifecycle.

[Server](server_jvm/README.md#projects-and-explicit-rpc-tasks) rejects the retired `default` Project ID. Administrators
can manage non-exclusive host Projects when the control-plane database is enabled.
RPC channels require explicit preparation. Projects do not partition Kernel
scheduling or Matching stock. For an overall handoff, read Scenario workloads
after the platform mainline to distinguish business state from scheduling and
delivery truth.

## Runtime And Deployment

Use [Boot](server_boot_jvm/README.md) for main, profiles and page/Scenario assembly;
[Server Distribution](distribution/server/README.md) for artifacts, prerequisites
and delivery commands; and [Preview](distribution/server/PREVIEW.md) for the
Server/Simulator launcher. Worker SDKs are [published separately](distribution/worker-sdk/README.md), and
external users run the published [Worker Simulator kit](distribution/worker-simulator/README.md).
Server never starts Worker processes. AgentForge consumes release artifacts and
public APIs. Within one Redis scope, only one Server may enable Pacer; the
[Pacer lifecycle contract](kernel_pacer_jvm/doc/application-assembly.md#lifecycle) defines this boundary.

For local work, `python run_local_runtime.py` starts the business Preview;
`--profile default` starts the plain platform and `--profile consumer` selects
Server/Adapter with Batch Checks and Messages enabled by default. Consumer deployments
supply their business configuration and resources; they start no Worker process.
SMS retains the Preview assembly. The linked delivery documents own the complete
build, configuration and launch procedures.

The [public UI demo](https://frontend-kylerrun-s-projects.vercel.app) uses Mock
data. Real Runtime observation requires a running Server; its live API
reference is `/scalar`, while the demo's static reference cannot send requests.

The [human architecture guide](doc/guide/architecture.md) projects the same
behavior model and Owner boundaries into the shared documentation site.
