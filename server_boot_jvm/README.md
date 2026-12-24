# Server Boot composition

Status: current executable Server and business Scenario composition owner.

This module owns the sole production `com.xa.mass.server.XaMassServerApplication`
main, explicit Boot auto-configuration and Boot JAR. It imports the complete
[Server library](../server_jvm/README.md), shared Console page forwards and a
profile-gated preview. It owns no application service, Redis resource, scheduling
policy or Worker process.

The platform library is also Spring-based. This module owns executable Boot
composition; `server_jvm` retains the complete platform implementation.

## Platform and preview

Messages is independently selected by `xa.mass.scenarios.messages.enabled`.
Consumer and Preview enable it by default; the base/default profile leaves it off.
Consumer supplies applications and Matching enablement through external YAML and
registers Groups separately.
Disabled composition contributes no Messages service, Project or qualified-country
definition. The strict properties object also validates the enable switch.
See [Messages deployment](../distribution/server/src/main/dist/examples/messages/README.md).

Batch Checks is independently selected by the strict Boolean
`xa.mass.scenarios.batch-checks.enabled` (enabled by consumer and Preview; off in the base/default profile). Boot binds its properties
but imports the Scenario only when enabled. It requires explicit
`configuration.path` and `configuration.seed`. Consumer supplies these through
external YAML and may explicitly disable Messages for a checks-only composition.
Neither Scenario starts a Worker process. No profile is added. See the
[Android Pool example](../xa-android/README.md#batch-checks-through-an-android-pool).

For deployment, use external Runtime YAML, Group registration JSON and the Scenario
configuration document. Source and ZIP instructions are owned by
[Distribution](../distribution/server/README.md#external-consumer-workbench-deployment).
Neither the launcher nor this profile adds Group/Pool bindings from check names.
Batch Checks contributes its Project from the effective check configuration; do not
repeat that Project in host YAML. Preview's built-in Groups remain demonstration data.


The base/default profile loads no business Scenario Controllers or jobs. `consumer`
loads Messages and Batch Checks using required external configuration; either can
be disabled explicitly. Missing enabled-business configuration
fails startup instead of borrowing Preview bindings. `preview` enables
[Message Campaigns](../scenarios/message-campaigns-jvm/README.md),
[Batch Checks](../scenarios/batch-checks-jvm/README.md) and
[Console Chat](../xa-llm/README.md). Chat is selected by
`xa.mass.scenarios.llm.enabled`, on in Preview and off in the base and Consumer
configurations. Its programmatic Project owns turn submission and requires the
Chat event and the Group's enabled Pool and query function. Preview delivery
starts the independently configured Chat Workers and the local fake upstream.

The inference composition imports [local streaming RPC](../server_jvm/README.md#local-streaming-rpc)
with a single private definition for `chat-workers`. Set the optional startup path
`xa.mass.scenarios.llm.built-in-host-file` to install [built-in Providers](../xa-llm/deployment/README.md#built-in-host)
with the same private definition. Only the enabled application reads this file.
A Spring BeanRegistrar supplies one [Worker declaration](../server_jvm/README.md#built-in-adapter)
per Provider. Invalid file credentials fail startup. The instance must
reference a registered channel with a compatible mapping.
Alternatively enable [managed supply](../xa-llm/deployment/README.md#managed-supply)
with `xa.mass.scenarios.llm.managed-supply.enabled`, `host-key` and `directory`.
The two modes are mutually exclusive. A managed Host can start empty.
[Magpie discovery](../xa-llm/deployment/README.md#magpie-gateway)
also requires the global definitions directory. It adds no startup calls.
[Quota-driven supply](../xa-llm/deployment/README.md#quota-driven-supply)
is separately opt-in under `xa.mass.scenarios.llm.supply-policy`. File bindings read local observations. Built-in official reads additionally
require `official-enabled: true`, an interval of at least 60 seconds and
an explicitly opted-in instance. Credentials stay with the Host.
For inference, enable [global definitions](../xa-llm/deployment/README.md#global-definitions)
and [personal consumption](../xa-llm/deployment/README.md#personal-consumption)
with separate absolute private directories and the required `apiProvider`
dimension. The model library can start empty. Administrators register models,
makers and aliases online. The `preview-models` setting is limited to a
catalog-only preview. Boot rejects it with personal consumption, built-in
supply or remote management. If either protected store fails verification,
installed Workers alone cannot authorize delivery.
No shipped profile enables built-in supply by default. The independent Short SSE proof imports the same
Server configuration in its own process. Base Boot does not install either
definition or scan for optional applications.

The [XA LLM deployment overlay](../xa-llm/deployment/README.md) explicitly enables
Chat and its model TargetPool on the consumer profile. It uses the shared
`runtime-websocket` Adapter and the same Console and user directory as the
other Projects. No external Host is needed for Boot readiness. Registration
and dispatch are exercised separately through the standard Runtime archive.
XA LLM's `channel-id` identifies the logical inference channel. See
[inference Task rotation](../xa-llm/deployment/README.md#inference-task-rotation)
for the lifecycle of its physical Tasks.
The strictly bound `xa.mass.scenarios.llm.usage-enabled` defaults to true.
The independent `xa.mass.scenarios.llm.member-creation-enabled` defaults to
false. Boot supplies the XA LLM role presets and the enrollment setting.
Model access comes from [user group membership and personal key selections](../xa-llm/README.md#personal-api-keys).
See [member creation](../xa-llm/deployment/README.md#member-creation).
The [application observer](../xa-llm/README.md#usage) and its read endpoint
share one instance. Disabling collection keeps the authorized endpoint and
opens no historical database. With collection enabled Boot separately
assembles the [XA LLM usage store](../xa-llm/deployment/README.md#usage-storage)
with its own path, lock and reporting zone.

The [combined consumer example](../distribution/server/src/main/dist/examples/consumer-business/README.md)
supplies both businesses without repeating their enabled defaults. Existing raw
consumer deployments must explicitly set both switches to `false`; single-business
deployments disable the other one. This startup-default change does not deploy GCP
or change the default profile recorded in the Runtime archive.

Preview's host configuration and enabled module declarations form this topology:

| Project | Groups | Declared events and Matching resources |
| --- | --- | --- |
| `chat` | `chat-workers` | `extension.worker.chat.turn` with `chat-model-target` and `worker.chat.model` |
| `messages` | `demo-sim`, `app-a-sim`, `app-b-sim` | `extension.worker.message.send`; Group-isolated Messaging Pool and `worker.messaging.available` |
| `batch-checks` | `app-a-sim`, `app-b-sim`, `demo-sim`, derived from checks | App A/B registration uses `batch-check-target` and `worker.batch-check.target`; Demo carrier, prime and MD5 checks use `any` and `worker.any` |

The Host enables several Pools on `demo-sim`. Each Project can use only its authorized
bindings there. The Demo Batch Checks use Any.
Messages contributes the existing
`QualifiedCountryDefinition`; Worker qualification remains `messaging.enabled="true"`
and the two-letter `country` field. Its Phone function declaration is retained by
that basic contract but `worker.messaging.phone` is not enabled in Preview.
`xa.mass.scenarios.messages.applications` explicitly binds ordered application IDs,
labels and Groups. One module-owned Project and its batched resource requirement
use those same Groups. There is no default application or old single Group alias.
New API creation requires an application;
only Messaging Pool selection is used. Simulator App Workers install both Messages
and Batch Checks, with explicit nonoverlapping phone ranges and country Properties.

The Preview checks use the `batch-check-target` Pool on each App Group. Batch Checks loads
its initial Project bindings, resource requirements and Catalog from its saved configuration.
Host bindings own the Pool's dimensions and window and the associated feedback projections.
Boot passes `xa.mass.scenarios.batch-checks.configuration.path` through
`XA_MASS_BATCH_CHECKS_CONFIG_PATH`, and `configuration.seed` through `XA_MASS_BATCH_CHECKS_SEED`
(default `classpath:batch-checks/preview-configuration.json`). The seed contains App
A/B plus Demo checks and is used only for a missing configuration file. Host window bindings own the 60000 ms/10 limits.
Generic Matching Group binding still holds only enablement. Boot does not read or write the scenario file;
ordinary platform composition does not instantiate the scenario store.
Batch Checks derives and unions event/refill/query dependencies per Group from the JSON document keyed by checkId.
App A/B retain their registration checks. Demo exposes one original-carrier check and the uint32-prime/MD5-prefix demonstrations through explicitly enabled Any; these events do not enter the registration window observation. Other checks can also select Any without a window entry. Any remains available to
explicit callers, without a default Group-wide window gate. The old Group-level
`assignment-window-pool` path and `max-assignments` field have no aliases. The
scenario saves the check configuration separately from its effective Catalog.
Administrators can [activate the saved configuration](../scenarios/batch-checks-jvm/README.md#模块内配置存储)
once its host dependencies are available. New host YAML resources require host
configuration and restart. Changing the window length requires a new Redis scope.
Matching provides `workerId` in every Group. A scheduled Item can use it only
when the Project authorizes that unpooled Targeted function for the Group;
Messages API creation no longer exposes directed sending. Matching owns the
[query and index contracts](../worker_matching_jvm/README.md#identity-and-phone-query-functions).
Server initializes host Groups and validates module dependencies before Adapter
startup. Project bindings create no Tasks. Chat prepares its service-owned RPC channel on the first authorized turn.
The [XA LLM workspace](../xa-llm/README.md#console-workspace) reads the personal
catalog with Chat access. Observers with `runtime.view` can also inspect
`GET /api/v1/llm/configuration` without starting inference.
Boot strictly binds `xa.mass.scenarios.llm.max-active-sessions` (1–4,096, default 64)
when XA LLM is enabled. Each Runtime owns its admission limit independently of
the refill and Worker configuration. JSON and SSE share the
[application reservation lifecycle](../xa-llm/README.md#shared-model-capacity).
The same strict declaration binds [input byte budgets](../xa-llm/README.md#messages-input-admission)
and the [Provider affinity contract](../xa-llm/README.md#session-provider-affinity).
Enable affinity by declaring both required Worker scalars on the inference
TargetPool. Boot rejects partial and mismatched declarations.
For XA LLM, `max-queued-output-bytes` controls the aggregate [Server stream queue](../server_jvm/README.md#local-streaming-rpc)
budget (262144–8388608 bytes, default 262144). It is independent of input
admission. The [dedicated Runtime example](../xa-llm/deployment/README.md#high-concurrency)
opts into virtual HTTP threads and a larger output queue.
The synchronous writer also occupies an HTTP thread. Raising the application
limit alone leaves the connector and buffer settings unchanged.
Messages and Batch Checks create finite business Tasks, and
the Runtime Tasks workbench prepares raw RPC channels through Server, which assigns
their Task IDs. Scenarios consume the current Project snapshot. Registering and
amending Worker Groups remain separate host operations. A declaration is not evidence
that the real Worker installed those handlers.

Boot assembles each scenario to start after the platform lifecycle is ready; a scenario
startup failure fails the context. The
[Server Scenario boundary](../server_jvm/README.md#worker-and-scenario-assembly)
owns permitted service calls, partial-initialization cleanup and closing business
admission/submission/observation before platform resources.

Boot configuration lives outside the platform's package scan. Server tests use
their own bootstrap. Boot exports the OpenAPI reference from its platform
assembly plus the annotated XA LLM controllers with test collaborators.
The Boot contract test compares the complete generated document with the
committed snapshot and checks the Chat response schemas.

## Pages and configuration

Boot forwards [XA LLM routes](../xa-llm/README.md#console-workspace), including
`/llm`, `/llm/` and the old `/chat` entry, to `/llm/index.html`. It forwards `/messages`,
`/messages/tasks/{taskId}`, `/batch-checks` and `/batch-checks/tasks/{taskId}`
to the shared Console, including trailing slashes, in platform and preview
instances. Server's generic page controller also forwards `/runtime/tasks` and `/storage/tasks`,
including their trailing slashes, to the same Console. These routes enable no Project or API capabilities.
The root `/` serves development login and `/?view=users` serves admin user management.
The documentation site at `/docs/` is a static frontend artifact packaged by
[Distribution](../distribution/server/README.md), with source content in the
[repository documentation](../doc/README.md). It does not require a Scenario
profile or add application Controllers; Frontend owns its rendering and navigation.
Boot supplies XA LLM's protected definitions to Server even with enrollment off
so existing directories remain readable. Only explicit enrollment initializes
a missing pair. Server validates [custom roles](../server_jvm/README.md#capability-roles)
and publishes effective permissions from the current directory.

`xa.mass.users.seed` selects the Server user directory seed, and optional
`xa.mass.control-plane.database-path` (`XA_MASS_CONTROL_PLANE_DATABASE`, blank by default)
enables the Server-owned WAL control-plane SQLite database (`control-plane.sqlite`,
schema `user_version=6`, upgrading `v1` through `v5` in place). Users bootstrap from
`xa.mass.users.seed` and host Projects from `xa.mass.project-assembly.projects`.
The Project import records `cp_project_bootstrap` so deleting the last Project
preserves an empty directory across restarts. Server replays dynamic Pool definitions
from `cp_pools` into Matching before resolving the stored Project bindings.
Directory reads use in-memory snapshots.
Before scheduling starts, Server restores the [managed refill policy](../server_jvm/README.md#managed-refill)
for the explicitly enrolled inference service. Without a database the startup
declaration is read-only. Preserve a compatible database backup before upgrade.
Administrators create non-exclusive control-plane Projects with `POST /api/v1/projects`,
edit bindings with `PUT /api/v1/projects/{projectId}`, and remove unused Projects with
`DELETE /api/v1/projects/{projectId}`. Module Beans and Projects with an exclusive input
owner are read-only through these APIs. Without the control-plane database configured, host Projects and
classpath user directories remain read-only and a `file:` user directory persists
successful edits across restarts with process-exclusive locking; see the
[user-directory contract](../server_jvm/README.md#user-directory-and-access-keys) and
[Projects contract](../server_jvm/README.md#projects-and-explicit-rpc-tasks).
Catalog observation controls feature
availability; static assets never enable business. Unknown API and asset paths
remain errors. The [Frontend Owner](../frontend/README.md) owns page data and
polling lifetimes. The static OpenAPI snapshot includes platform operations and
the annotated Chat endpoints. Live OpenAPI lists the controllers enabled in that
Runtime.

All production `application*.yaml` files live in this module's `src/main/resources`.
The Server library supplies binding, validation and lifecycle implementation;
it contributes no application YAML to the classpath. Tests do not inject these
resources into the Server library. External configuration continues through Boot's
standard environment, command-line and `spring.config.additional-location` inputs.

`XA_MASS_WORKER_PROVIDER_GROUP_ID` selects one registered Group for [Provider access](../server_jvm/README.md#external-worker-providers).
Leaving it empty keeps Provider admission disabled. Use a loopback Adapter behind the Worker TLS gateway in this mode.

| Profile | Configuration | Default deployment |
| --- | --- | --- |
| Default | `application.yaml` | Server 18082, Redis `redis://localhost:6379/15`, scope `profile_default`, DEFAULT Pacer, no Adapter or Group seeds, built-in development users |
| `consumer` | `application-consumer.yaml` over the base | Server 18182, `runtime-websocket` Adapter 18183, scope `profile_consumer`, DEFAULT, Batch Checks and Messages enabled; no Group seeds; requires user and enabled-business configuration |
| `preview` | `application-preview.yaml` over the base | Server 18500, `products-websocket` Adapter 18503, required `XA_MASS_REDIS_SCOPE`, DEFAULT, Messages, Batch Checks and Chat, built-in development users |

The built-in development users carry public access keys (`xak_dev_<userId>`) and are
for local runs only. `consumer` sets `xa.mass.users.require-configured-seed`, so an
external host refuses to start until it names its own users file; a `file:` seed is
then persisted by that Server. See [Server user directory](../server_jvm/README.md#user-directory-and-access-keys).

The external [platform proof fixture](../integrations/worker_proof_support/platform-runtime.yaml)
retains the `scenario-workers` test Project, three Groups, original Adapter and
SCENARIO_LAB settings. Runners explicitly load that fixture before lane overlays;
it is not a production profile or packaged application resource.
External consumers register their own Groups through host initialization or the public API;
enabled-business dependencies must exist before startup validation. The profile embeds
no Group bindings or Worker capabilities. Raw RPC preparation uses the request's
explicit `refill`. When omitted, supply comes from the Group's
`xa.mass.task-rpc.refill-by-worker-group` default, or is empty if none is configured.
Empty supply requires Targeted access on the Group. Each call then requires
Project authorization for its non-pool selector, such as `workerId`.

[Preview delivery](../distribution/server/PREVIEW.md#archive-delivery) copies the
preview profile from this source and verifies it against the packaged resource.
External overrides do not create a second maintained default configuration.
Consumer and Preview inherit shared retention settings and the Adapter remote
base URL from `application.yaml`. The remote URL follows the resolved `server.port`,
including an explicit external override.

Boot includes `micrometer-registry-prometheus` and exposes `GET /actuator/prometheus`
alongside `health` on the configured loopback Server surface by default
(`MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` overrides the list, and public staging
ingress still allowlists only `GET /actuator/health/readiness`). Key request, RPC wait,
Direct Call and Pacer timers enable compact Prometheus histogram SLO buckets; no external
collector or dashboard component is deployed by Boot.

## Report ingress budget

The `consumer` profile keeps its 1,000-Report per-lane default. A deployment
that admits a larger simultaneous Worker disconnect wave must explicitly size
`xa.mass.worker-delivery.adapter.instances.<adapterId>.report-queue-capacity`
for that wave. For example, the bounded 10k connection closeout uses:

```yaml
xa:
  mass:
    worker-delivery:
      adapter:
        instances:
          runtime-websocket:
            report-queue-capacity: 20000
```

This changes the four finite ingress budgets, not the 100-Report HTTP append
limit, Server/Kernel handoff capacity, retry semantics or scheduling preset.
The [Adapter Owner](../transport/netty-adapter/README.md#result-ingress-loop)
defines admission and loss boundaries. A larger configured Worker fleet needs
its own budget and complete downstream validation; 20,000 is not a platform
capacity claim. Standard external configuration applies at Runtime startup.

## Run

Start the Java Runtime API from the repository root. Server selects the
checked `DEFAULT` policy preset, constructs the one `KernelPacerRuntime`, and
its Spring adapter starts that Runtime before later lifecycle components:

```text
./gradlew :server_boot_jvm:bootRun
```

Select another checked profile explicitly, for example:

```text
./gradlew :server_boot_jvm:bootRun \
  --args="--spring.profiles.active=consumer --spring.config.additional-location=file:/absolute/business-inputs/runtime.yaml"
```

Supply Group registrations and user configuration as described in the combined example.
This starts the selected Server composition, without a Worker Host. Server
readiness does not depend on that Host. Use Distribution's
[source launcher](../distribution/server/README.md#source-launch) for the complete
local Preview, and its [Runtime archive instructions](../distribution/server/README.md#runtime-archive)
for repository-independent deployment.

## Build and verification

```powershell
.\gradlew.bat :server_boot_jvm:bootJar
.\gradlew.bat :server_boot_jvm:test
.\gradlew.bat :server_boot_jvm:scenarioCompositionIntegrationTest
```

[ScenarioArchitectureTest](src/test/java/com/xa/mass/serverboot/ScenarioArchitectureTest.java)
checks that the XA LLM application consumes Server services and shared query
inputs without reaching into scheduling, storage or delivery internals.
[ScenarioCompositionIntegrationTest](src/test/java/com/xa/mass/serverboot/ScenarioCompositionIntegrationTest.java)
tests real TARGET admission, startup rejection and zero-Worker readiness
with the inference Task still absent.

The composition tests build their frontend locally by default. Product CI
passes `-PxaMassPreviewFrontend=<extracted Preview>/frontend/dist` to run the
same tests against the verified candidate's static files.

The Boot JAR retains the external `xa-mass-server-jvm` name. [Runtime distribution](../distribution/server/README.md)
owns ZIP delivery, frontend builds, diagnostic dictionaries and archive proof.
This executable owns JVM composition proof: platform/preview resource isolation,
startup/close ordering, application-service calls with Task HTTP blocked, uncertain
submission and late observations. ConsumerBusinessIntegrationTest uses the
same caller and request ID in two Projects. It checks separate Task identities,
replay, one debit, terminal exports and the retained reply after restart.
ProjectWorkerRequirementsVerifierTest covers missing Groups, events, Pools and
functions. Boot keeps startup failures that distinguish resource declaration,
registration side effects and whether the Adapter opens.
[Scenario Coexistence](../integrations/scenario-coexistence/README.md)
owns the real shared-Worker business witness. Scale is governed by [TESTING](../TESTING.md).

Deployment tests use these classpath profiles directly. Consumer, Lab Group
seeds and the Loaded Recovery overlay are executable configuration contracts;
pure binding and invalid-input tests remain with Server. Platform/preview
composition tests never load a source YAML through an additional file location.
Server tests and OpenAPI export use their explicit test fixtures, with disabled
Pacers and unreachable Redis unless the real boundary proof supplies its own
connection, unique scope and endpoints. Distribution owns
[archive configuration checks](../distribution/server/PREVIEW.md#archive-delivery);
[Worker Dynamic Matching](../integrations/worker-dynamic-matching/README.md) owns the
cross-process dynamic Matching and Host restart identity proof.

## Project topology

Every Project explicitly declares non-empty `pool-bindings` and/or
`targeted-bindings`; the special `default` Project ID and flat `worker-group-ids`
key are retired and rejected at startup. Plain platform and Consumer
have empty host Project lists by default; no implicit `default` Project, Group, Pool
or Worker is created.


Production profiles can declare `xa.mass.project-assembly.projects` as a list
using Pool-first `pool-bindings` (explicit `worker-group-ids` or opt-in
`all-pool-groups: true`) and/or unpooled `targeted-bindings` (scheduled
non-pool selectors such as `workerId` or `worker.phone`, distinct from
bypass-scheduling `/direct-calls`):

```yaml
xa:
  mass:
    project-assembly:
      projects:
        - project-id: example
          pool-bindings:
            - pool-name: any
              worker-group-ids: [demo-sim]
          targeted-bindings:
            - worker-group-ids: [demo-sim]
              functions: [workerId, worker.phone]
```

List overlays replace configuration-owned Projects only. Module `ProjectDefinition`
Beans contribute additional Projects through the same immutable directory; duplicate
IDs across either source fail even when their Group lists match. Preview therefore
declares Messages, Batch Checks and Chat through their modules. Existing
external configurations must remove the `messages` and `batch-checks` list entries and explicitly set
`xa.mass.scenarios.messages.applications`; neither the old single Group path nor
the shared String Bean is a fallback.
Changing the list does not disable an imported module. Module selection remains
explicit static Configuration assembly, with no new production profile or switch.

Change host Project bindings at their source: the startup configuration in
read-only mode, or the Project management API for editable SQLite-backed Projects.
Each enabled Scenario owns its declared bindings. Its dependencies may use an
already registered Group whose capabilities satisfy its requirements.
To reuse a raw RPC channel, prepare the same Project, owner, Worker Group and Pool
key with equivalent configuration. Server returns the existing Task ID. A request
for another Group uses a separate slot.
Default and Consumer have empty host Project lists. Enabled consumer businesses
contribute their own Projects from their configuration; raw-only consumers explicitly
disable both businesses and provide their own Groups and Projects before preparing RPC Tasks. An external
Group registration and Project declaration are independent of Task creation.
The Console workbench consumes this directory directly: use `/runtime/tasks?project=agentforge&tab=rpc` for a deployment that
declares `agentforge`. The profile name does not select or create a Project.
A null Group descriptor means registration is still required in the current scope;
it does not mean the Project binding was omitted. Register through the existing
WorkerGroup API, refresh capabilities, then explicitly prepare a Task. Groups with
only `workerId` use directed calls with empty supply; no Any Pool is inferred.

## Assignment batch ceiling

`xa.mass.kernel-pacer.assignment-batch-limit` binds
`XA_MASS_KERNEL_PACER_ASSIGNMENT_BATCH_LIMIT`, defaults to 100 and permits 1..1000.
Server passes it to the Pacer assembly for admission before resource creation.
It bounds each Task's Item check and each Group's demand-driven candidate read;
it is not a requested inventory size. No hot reload or per-Task override exists.
Other Owner budgets, preset intervals and HTTP limits remain independent.

Messages sending/receipt separation is verified by Scenario Composition using real
Redis, HTTP and Worker execution: text sends finish Tasks despite bounded optional
Reporter admission, and short Host windows release capacity without Worker restart.
The default ten-minute windows and explicit lab-json mode belong to the Simulator
Host configuration, not Boot YAML, Kernel Item retention or Messages input versions.

## RPC Result configuration

`xa.mass.task-rpc.result-idle-ttl` defaults to 7d. Only actual RPC Result writes refresh the HASH lifetime. Finite Task Results use their own retention policy. There is no TTL backfill.

## Finite Task retention configuration

The base `application.yaml` provides inherited `xa.mass.task-retention` defaults: 1h grace, 7d
Runtime retention, 30d history retention, 1h maintenance interval, and `./data/task-history.sqlite`. Enablement defaults
to the resolved Pacer enablement and can be overridden with
`XA_MASS_TASK_RETENTION_ENABLED`; `XA_MASS_TASK_HISTORY_DATABASE` selects the SQLite history file. The separate history-retention default is 30d; Runtime retention remains 7d.
Only one instance per scope runs maintenance. The implementation belongs to Server,
not Boot; Kernel continues to own Task finality and mutation fences. The local database
must survive restarts for retained history. The first SQLite deployment has one Runtime writer.
Preview assigns a private database per generated scope. No old scope is migrated.

### RPC terminal Item retention configuration

The same `xa.mass.task-retention` block adds `rpc-item-retention-enabled=false`,
`rpc-input-retention=1h` and `rpc-terminal-retention=24h`. Both durations must be
positive and input retention must be shorter; the parent retention enablement
must also be true. Source/Release installation does not opt a deployment in.
The [Server policy](../server_jvm/README.md#rpc-terminal-item-retention) owns raw
RPC qualification, Score-coordinate age, finite replay/observation retention and
shared maintenance budgets. Boot only binds explicit configuration; it adds no
Pacer callback, remote control or cleanup thread.

### Named WorkerGroup window bindings

Preview declares the registration TargetPool and query under `xa.mass.worker-assembly.target-pools`.
App A/B bind its assignment-window and failure-cooldown feedback separately under `feedback-projections`.
Server expands the strict host startup input; Boot owns values and packaging, not qualification or projection execution.
Batch Checks JSON stores only common/checks and must not contain poolGroups. Default/Consumer without bindings create none.
See [Server bindings](../server_jvm/README.md#named-window-pool-and-feedback-bindings) for paired Pool/query/feedback binding,
Group overrides, startup errors and the read-only Group interface. A registered Group alone installs no Worker Handler or Pool stock.

`fixed-window.groups.<group>.pools.<pool>` enables the named window, query and required `pools.<pool>.feedback` together.
Project Group membership is independent Task admission and cannot enable a resource. Retired Project expansion and independent feedback
binding fields fail strict configuration binding. The Android consumer's `window-pool-runtime.yaml` demonstrates this without a Scenario;
its default workbench consumes the enabled Group Pool.

## Local launch composition

The source launcher composes one Server/Adapter and optional Java/Android Workers.
It passes explicit process coordinates and resource files; Boot retains the same
resource initialization and validation order. No business profile, Boot startup
receipt or Worker process owner is added. The local launcher isolates inherited
business environment overrides; direct production `java -jar` still uses normal
Spring configuration. See [local launch](../distribution/server/README.md#source-launch).
