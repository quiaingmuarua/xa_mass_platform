# XA Mass Server Runtime distribution

This module owns Runtime and Scenario Preview ZIP delivery, frontend and
documentation-site builds, diagnostic dictionaries, Preview process assembly
and archive verification.

Start with [release operations](#release-operations) and the target ZIP's
[DEPLOY.md](src/main/dist/DEPLOY.md). For XA LLM also check the
[External Host handoff](#external-host-handoff).
Use the historical `RELEASE-*.md` files only for their own versions.
The [standalone Chat Host](../../xa-llm/acceptance/README.md#standalone-candidate)
uses the verified Preview JAR.
The Release publishes the Runtime, Worker SDK, Worker Simulator and standalone Chat Host
with two fixed reference Provider images.
Use the [Release Preview guide](../../doc/guide/operations/deploy.md#release-preview)
for GCP's role, deployment cadence and environment handoff rather than inferring
a permanent compatibility obligation from one release's upgrade procedure.
That environment handoff is not a reading or validation prerequisite for ordinary
source changes; use local fixtures and the selected CI proofs for development.
Distribution consumes the sole Boot JAR produced by
[Server Boot composition](../../server_boot_jvm/README.md). It has no Java
entrypoint, Spring composition, application services or platform Owner operations.

The Runtime archive packages the Boot JAR, unified Console, documentation site at
`/docs/` and current-build diagnostic dictionary. It excludes the independent Worker Simulator, Python
runtime, wheels and virtual environments. Redis remains external; the JAR
embeds no separate business frontend.
The compiled frontend also carries the committed, Server-verified OpenAPI
snapshot at `frontend/dist/reference/openapi.json`; unlike the diagnostic
dictionary, that snapshot is generated explicitly and tracked in source.

The [Frontend Owner](../../frontend/README.md#documentation-site) owns VitePress
and Mermaid integration using its existing pnpm lock. `pnpm build`,
`pnpm build:demo` and `pnpm build --outDir <path>` all include `docs/` inside
their selected output directory. Distribution uses that custom-output build
and packages the resulting tree; it does not copy or rewrite Owner Markdown
into a second documentation source. `pnpm --dir frontend docs:build` and
`pnpm --dir frontend docs:check` build and verify the site independently.

Boot owns [profiles and Project/Group/Scenario composition](../../server_boot_jvm/README.md#platform-and-preview)
and [page forwards and production configuration](../../server_boot_jvm/README.md#pages-and-configuration).
Distribution consumes that composition without creating platform Owners or
another maintained YAML default.

## Source launch

The default XA LLM Preview uses the [loopback Provider gateway](PREVIEW.md#console-chat)
with Nginx, OpenSSL and JDK keytool. Open Console and XA LLM on the launcher's
shared HTTP loopback address. Supply accounts use explicit WorkerGroup grants.
Deployment upgrades preserve their prior scope via the [database migration](POSTGRESQL.md#workergroup-grants).

`run_local_runtime.py` owns one local Server/Adapter and its optional Java and
Android Workers. Install `distribution/server/requirements-preview.txt` once.
The default `preview` keeps the five Batch Checks capabilities, Chat and Messages,
60 Demo Workers and 20 Workers in each App Group. `consumer` starts Server/Adapter
with Batch Checks and Messages enabled, requiring external business and resource
configuration; it starts no Worker by default. `default` starts the plain platform.
Selecting a profile never installs Worker Handlers.

First [initialize PostgreSQL 17](POSTGRESQL.md) and export the Runtime connection
settings and matching Redis scope. Reuse these services for local development.

```powershell
python run_local_runtime.py --profile preview
```

For a local consumer demonstration, first copy
`xa-android/config/messages-runtime.yaml` or
`distribution/server/examples/mixed-runtime.yaml` to your input directory. These
samples require a previously [initialized PostgreSQL deployment](POSTGRESQL.md).
The local Worker examples assume development identities.

```powershell
python run_local_runtime.py --profile consumer --runtime-config .runtime/inputs/messages-runtime.yaml --groups xa-android/config/worker-groups.json --android-count 1
python run_local_runtime.py --profile consumer --runtime-config .runtime/inputs/mixed-runtime.yaml --groups distribution/server/examples/mixed-groups.json --java-config distribution/server/examples/mixed-java-workers.json --java-count local-java-workers=5 --android-count 3 --work-dir .runtime/mixed
```

The launcher's Worker connection check currently uses the public development
administrator key and has no private-key option. A directory containing only
For optional GitHub and Google workbench login, follow the [provider and recovery instructions](src/main/dist/DEPLOY.md#browser-login). Existing deployments default to platform key login.

Initialize private deployments with operator-supplied user and Batch Checks inputs.
Use [one role and explicit scope](../../server_jvm/README.md#capability-roles)
for each login. Private administrators require `allProjects: true`. A
supplier receives only `workers.provide` and explicit Group grants. Use
[account preflight and recovery](POSTGRESQL.md#account-permission-cutover)
before upgrading an existing deployment.
See the
[combined consumer example](src/main/dist/examples/consumer-business/README.md),
start the Runtime without local Worker options, and connect Workers independently.
API user keys, Worker gateway credentials and Worker identities have separate roles;
see the [Server access-key boundary](../../server_jvm/README.md#access-key-front-door).

Java and Android are independent options on the same environment. Counts mean
Worker instances, not JVM threads or emulator counts. Android uses the existing
Lab1/2/3 APKs on one connected device; select `--android-device <serial>` if more
than one device is available. The source entry builds the checked Runtime/SDK ZIP
pair and independent consumer. An unchanged source tree/commit and matching ZIP
bytes reuse the candidate pair, avoiding timestamp-only Maven republication.
Launcher builds use Gradle's single-use mode so they leave no new build daemon.
Android runs use the verified Runtime ZIP itself; the existing consumer remains
the sole archive-format validator. It verifies cached APKs by build inputs and bytes, installs
only selected changed APKs and starts them. It creates no emulator, clears no App
data, changes no freezer setting and takes over no already running App.

Common parameters are `--server-port`, `--adapter-port`, `--redis-url`,
`--redis-scope`, `--work-dir`, `--runtime-config`, `--groups`, `--java-config`,
repeatable `--java-count GROUP=N`, `--no-java-workers`, `--android-count` and
`--android-device`. Default HTTP/Adapter pairs remain Preview 18500/18503 and
Consumer 18182/18183; the plain platform uses HTTP 18082 without a default Adapter.
Java Host details, properties/templates, events and seed stay in its JSON.
There are no business example selectors or additional profiles.

The local CLI uses only quantity startup. Without a supplied `startupPlan`, each
configured Java Group needs an explicit `count` or `--java-count GROUP=N`; it does
not infer a count from retained inventory. A supplied plan may contain only
`workerCounts` and is passed
through without CLI count overrides. Coordinate and scheduled-stop plans belong
to the standalone [Simulator Host](../../worker_simulator_jvm/README.md#embedded-startup-plan)
and explicit proof fixtures. Quantity startup preserves retained inventory,
grows it through the Simulator when necessary, and selects a subset when counts
shrink; zero starts none. Counts are integers in `0..15000`, and `newEnvironment`
rebuilds must be performed separately. `--no-java-workers` selects no Java Host.
These controls do not add a Simulator business mode or change Group resources.

Precedence is explicit CLI, then the selected file, then profile defaults.
Unset CLI options do not overwrite file values. Local coordinates must be
literal values; the local YAML must not hide them behind imports or profile
switches. Runtime YAML still belongs to Spring for resource and Scenario
validation; the launcher reads only process coordinates. Files are captured
before launch, CLI paths become absolute and Java relative paths resolve against
the Java file. An explicit work directory supplies `data/scenario-workers`.
PostgreSQL retains application configuration and history across work directory
changes. `--groups` supplies the complete registration object.

The Server command, readiness, Java Runtime URL, APK Runtime URL and ADB mappings
use one resolved coordinate set. Resource initialization and dependency validation
remain inside Server before Adapter startup. Choosing a Worker never enables a
Pool or registers a capability. The startup gate proves Worker identity and
connection, not qualification, installed business Handlers or successful execution.

The local entry ignores inherited business variables, including `SERVER_PORT`,
`PREVIEW_*`, `XA_MASS_*`, Spring environment overrides and JVM injection options.
OS/toolchain discovery such as PATH, JAVA_HOME and Android SDK locations remains.
`XA_MASS_LOCAL_REDIS_URL` is an explicit parent-to-child secret transport set by
the launcher, never an input read from the shell. Frontend builds explicitly use
API mode and do not write `.env.local`; distribution output is staged separately
from developer `frontend/dist` and each running instance gets private artifacts.

Exit stops owned Workers before Server and restores touched ADB mappings. APKs,
configuration, inventory, PostgreSQL and Redis data remain. Task retention still
applies. Cleanup failure identifies remaining resources. There is no automatic
restart or task submission.
The [Preview delivery](PREVIEW.md) and portable [Android consumer](../../xa-android/README.md)
retain their artifact-specific entrypoints and use these existing owner boundaries.

### Local HTTP client

The shared launcher/proof HTTP client reuses one connection per thread and
endpoint while requests remain less than five seconds apart. It closes an idle
connection before the next request; failed or uncertain mutations are surfaced
without automatic replay. Optional headers belong to each request and are not
retained on the connection. For `/api/` requests without explicit `Authorization`,
the client supplies the public development administrator Bearer key, authenticated
through the normal Server directory. The local Worker connection check uses this
default and has no private-key override; see the source-launch limitation above.

## External consumer workbench deployment

The [XA LLM checklist](src/main/dist/examples/xa-llm/README.md) and optional
[custom topology](../../xa-llm/deployment/README.md) are delivered under
`examples/xa-llm`. Combine the overlay with the existing consumer-business inputs
to enable Chat in the same JVM. No model service or secret ships in the archive.
The [built-in option](../../xa-llm/deployment/README.md#built-in-host) runs the
Handler in the Runtime. The independent Host can supply the same pool from a
resource machine.
The verified Preview remains the source of the Host JAR for candidate packaging.

Consumer enables Batch Checks and Messages by default, without starting Workers.
The [combined example](src/main/dist/examples/consumer-business/README.md) supplies
both businesses, Group registration and a check seed from one packaged source.
Missing enabled-business configuration fails startup; no Preview fallback is used.
Existing raw consumer deployments must explicitly disable both businesses before
upgrading. Single-business deployments disable the other one.

Messages-only deployments use external Runtime YAML and Group JSON and explicitly
disable Batch Checks.
The [Messages guide](src/main/dist/examples/messages/README.md) is packaged with
the canonical Android sample files under `examples/messages`. It uses the existing
consumer launch parameters and requires neither a Scenario store nor Simulator.
The archive verifier checks this example set without loading it as default config.

Batch Checks-only deployments explicitly disable Messages. Initialize the
database with the users seed and check configuration. See the
[Android Pool example](../../xa-android/README.md#batch-checks-through-an-android-pool).
Use new candidate bytes containing this addition; do not modify released archives.

The [three-file deployment guide](src/main/dist/examples/batch-checks/README.md)
provides source and extracted-ZIP commands. Runtime ZIPs ship that guide and the
three canonical Android configuration inputs under `examples/batch-checks`.
They are opt-in examples, never automatically loaded profiles or writable state.
Copy them to a deployment directory. PostgreSQL holds saved checks and finite
Task archives. The effective checks determine `batch-checks` Project membership.
Host Pool bindings remain independent.
The unchanged Preview entry is the built-in multi-Scenario demonstration.


[XA Android](../../xa-android/README.md) supplies the portable dual-ZIP reference entry, explicit initialization and real RPC business example.

The `consumer` profile supplies Server/Adapter coordinates but no host Project or
Group bindings. Enabled business modules contribute their Projects from external
configuration. For raw-only use, explicitly disable both businesses and supply
an explicit Project declaring `pool-bindings` and/or `targeted-bindings` (the special `default` Project
ID and flat `worker-group-ids` key are retired). The name need not equal the profile. The Console accepts any declared
Project, including an environment whose only Project is `agentforge`.

Use an existing Project with the appropriate bindings and grant the intended caller access.
A platform administrator can manage host Project bindings
in `/runtime/projects`; configuration-only deployments load them at startup.
Register the Group descriptors through Runtime `group-config-json` or `/api/v1/worker-groups/{id}:register`,
connect Workers with the required Handlers, then prepare/call RPC Tasks or create/import/
approve finite Tasks in the Project workbench. Registration alone
creates no Task. The capabilities page distinguishes an unregistered Group from
an empty Pool configuration; `workerId` accepts a JSON string and needs no Pool.
An old registration report is not evidence for a different Redis scope or process.

The Runtime Distribution proof checks a caller-supplied AgentForge Project with
four Group bindings, empty resources before registration, explicit registration
and RPC preparation, finite creation/close, and direct workbench page routes in a
fresh extracted archive. It retains the platform fixture and empty-resource
assertions; it does not prove Android capability behavior. Runtime Boundary owns
real Worker traversal; a desktop acceptance may additionally run a JVM test Worker
against source and extracted Runtime, identified explicitly as a test capability.

For an already running consumer, building this repository does not replace its
locked installation. A local candidate ZIP is acceptance output, not a published
Release. Formal delivery separately follows the [target release contract](RELEASE-4.22.md):
publish immutable artifacts, update the consumer's exact version/commit/checksums,
resolve into a separate installation, and switch deliberately. Apply the target
release's configuration and data instructions; when it requires a fresh Redis scope,
register Groups and prepare required Tasks there. Keep the
old installation/scope for rollback, and do not overwrite a running consumer's
`.runtime` directory or restart its Server as part of local acceptance.

## Diagnostic dictionary

The projection is produced from an explicit three-owner allowlist rather than
a repository-wide scan:

```powershell
.\gradlew.bat :distribution:server:generatePlatformDiagnosticCodes
.\gradlew.bat :distribution:server:verifyPlatformDiagnosticCodes
```

The build reads compiled `ServerErrorCode`,
`WorkerDeliveryAdapterErrorCode`, and `WorkerErrorCode` enums through an
isolated ClassLoader. It writes only under
`distribution/server/build/generated/reference` and adds the JSON to
`frontend/dist/reference` during local or archive assembly. Scenario Workers,
Integrations, Android Capabilities, Frontend/Distribution-local exceptions and
downstream Extensions are deliberately outside this lookup. Kernel currently
has no unified numeric ErrorCode catalog and is not represented. The generated
file is not committed and is not a compatibility contract.

## Runtime archive

The same archive carries Console at `frontend/dist/index.html` and the
[XA LLM site](../../xa-llm/README.md#console-workspace) at
`frontend/dist/llm/index.html`. Keep shared static assets together. See
[member migration](POSTGRESQL.md#ordinary-member-cutover) and
[XA LLM enrollment](../../xa-llm/deployment/README.md#member-creation)
before enabling delegated accounts.

Build an explicit release version:

```powershell
$runtimeVersion = Read-Host "Candidate SemVer (major.minor.patch)"
.\gradlew.bat :distribution:server:distZip "-PxaMassVersion=$runtimeVersion"
```

The archive is written under `distribution/server/build/distributions`. After
extracting it on a machine with Java 21, run from the extracted Runtime root:

```powershell
$manifest = Get-Content -Raw .\manifest.json | ConvertFrom-Json
$serverJar = Join-Path (Get-Location) $manifest.serverJar
java -jar $serverJar `
  --spring.profiles.active=default `
  --spring.web.resources.static-locations=file:frontend/dist/ `
  --xa.mass.redis.url=redis://127.0.0.1:6379/15
```

Select `consumer` with the required external business configuration and Groups;
the [combined deployment commands](src/main/dist/examples/consumer-business/README.md)
use the manifest's JAR and the same three inputs as the source entry. For a raw-only
consumer, make the business disablement explicit in its Runtime YAML:

```yaml
xa:
  mass:
    scenarios:
      batch-checks:
        enabled: false
      messages:
        enabled: false
```

Only profiles listed in the schema-v6 Runtime manifest are supported. Redis
lifecycle remains with the caller. The archive contains no Pacer policy file or
per-field policy tuning; the checked Boot profile selects its fixed preset.
Use the [Preview archive](PREVIEW.md#archive-delivery) when delivery must include
Host and the finite two-process launcher; it requires no platform release version.

Endpoint overrides retain the [Server Endpoint contract](../../server_jvm/README.md#endpoint-defaults-and-polling-evidence).
Scenario composition needs no data rebuild. Deployments crossing incompatible
historical Worker Binding storage must follow the stopped, exact-scope
[Worker rebuild procedure](../../kernel_jvm/doc/runtime-redis/worker-runtime-redis-shape.md#scope-rebuild);
there are no compatibility aliases or reads.

## Archive verification

Distribution's component verifier, `python -m distribution.archive_tools`, provides
the `runtime`, `sdk`, `simulator` and `preview` subcommands. Candidate and release
tools import its verification functions directly. The `sdk` command checks the
archive by default. Passing `--consumer-project` also builds the Android consumer.
In Proof CI, Preview checks the Runtime archive from the SDK producer attempt
against the selected digest, version and commit. Its `xaMassRuntimeFrontend`
input is the extracted `frontend/dist` including the diagnostic dictionary.
The Preview archive verifier compares the packed content with that input.
Standalone Preview continues to build its own frontend.

In Proof CI, Android APK Assembly tests and builds that consumer against the
candidate SDK. Independent Runtime Consumer builds the external Java Caller and
Worker from the candidate SDK and runs them against the matching Runtime ZIP.

The archive verifier requires the diagnostic JSON and checks its version and
full Git commit against `manifest.json`, plus the exact Server, Adapter and
Worker Core owner order. It also requires the OpenAPI 3.1 snapshot, rejects a
request-derived `servers` field or non-`/api/v1/**` paths, and checks the stable
four-Tag navigation order.
It requires the three canonical Boot resources (base, Consumer and Preview),
excludes the external platform proof fixture, and rejects application configuration
in nested platform/Scenario libraries and all test configuration.
It also requires exactly the deployment README and three Batch Checks example files;
saved configuration, lock files and temporary state are rejected in the sample directory.
Preview adds [external-profile and packaged-launch checks](PREVIEW.md#archive-delivery).
The Runtime proof verifies that the platform fixture starts with zero Tasks and
zero Workers in both declared Scenario Groups. It prepares one RPC channel
without a refill argument and checks the saved `any` default (1,000 with an empty
target). The separate AgentForge fixture verifies an empty refill for its
directed-only Group. Dynamic business registration and execution belong to
[Independent Runtime Consumer](../../doc/testing/proof-registry.md#independent_consumer).

## Trusted staging ingress

The opt-in [staging examples](src/main/dist/examples/staging-ingress/README.md)
provide two HTTPS/WSS Nginx entrypoints: an administrator host that forwards only
well-formed Runtime access keys, and a Worker host behind a shared Basic gate, with
positive route/method lists and bounded connection admission.
Ordinary HTTP requests can negotiate HTTP/2 over TLS with HTTP/1.1 fallback;
Worker WebSockets retain their HTTP/1.1 Upgrade contract. Upstream proxying stays HTTP/1.1.
They are delivered with the Runtime ZIP but are never auto-loaded. The renderer
is available from the checkout as `python -m distribution.server.staging_ingress`
and from the extracted example directory as `python -m staging_ingress`.
The archive admits only the three named configuration-renderer Python files in
that example; it still rejects Python runtime launchers, environments and proofs.
Rendering is an explicit preparation step, not a Runtime dependency or service.

Gateway credentials do not replace TaskCaller or establish Worker ownership.
Backend/Redis listeners and internal Adapter APIs remain private. The current
slice supports an external Java Host; Android SDK credential transport is tested,
but Android App provisioning is a separate slice. Secrets remain outside archives.

The [full Linux distribution suite](../../doc/testing/proof-registry.md#runtime_distribution)
runs the Nginx/TLS contract and the packaged Runtime on separate gateways.
It uses the same-build Worker Simulator kit as the external Java Host.
Finite rounds use a member scoped to the fixture Project with an explicit
`runtime.view` grant for fleet diagnostics. For local ingress checks add
`--staging-ingress --simulator-home <extracted kit root>` to the
[Runtime proof runner](../../.github/scripts/run_runtime_distribution_proof.py).
Install HTTP/2-enabled Nginx 1.19.7 or newer, OpenSSL, htpasswd and JDK 21.
The installation subset and ordinary Windows launch checks omit Linux ingress.

The [Release Preview guide](../../doc/guide/operations/deploy.md#release-preview)
owns the distinction between CI evidence, a published Release and actual GCP
deployment acceptance. The gateway example does not decide when to deploy.
## Standard Linux deployment

Read the [5.0 release contract](RELEASE-5.0.md) for the first PostgreSQL upgrade,
including storage compatibility, approvals and restart verification.

The [bundled operator guide](src/main/dist/DEPLOY.md) and
[deployment template](src/main/dist/templates/deployment.yaml) are the supported
entry for a dedicated single-host installation. Verify the target ZIP externally
first. Its `payload.sha256` covers every other file, including the launcher,
tools, Boot JAR, frontend, examples and [database operations](POSTGRESQL.md).
The archive verifier requires the packaged model reference tool
`tools/xa_llm_reference.py` even for offline installations. Only an explicit
reference refresh uses the network during Prepare.
It also resolves the local Markdown links in DEPLOY.md, the database guide and
the example guides inside the ZIP. Keep these instructions usable without Git.
A local hash index detects drift within a verified package. It cannot authenticate
a download. The raw launch examples above are for independent consumers.

The transient `xa-mass-deploy.service` holds a local nonblocking file lock.
The Runtime separately holds its PostgreSQL session lock and run marker.
Probe and Prepare reconcile the binding, history, inputs and exact installed
bytes. Drain restricts ingress and waits for service shutdown. Backup, Database,
Install and Configure prepare verified bytes and only the required database changes.
Start checks the actual command, readiness and database ownership. Verify checks the
enabled capabilities. Page checks send the reproducible ZIP modification date
as `If-Modified-Since` and require fresh HTML with `200` and `no-store`.
Verify also reads the Console and enabled XA LLM entry scripts over the installed gateway.
Complete records the deployment and tests the local public gate. For separate browser acceptance,
keep the previous release open on `/` and, when enabled, `/llm/keys`.
Refresh normally without clearing the cache. Confirm that the application
or its login page appears and that the entry modules load successfully.
A stopped or ambiguous owner requires reconciliation. A crash after a confirmed
migration reuses the bound recovery point. Keep the database closed to other
writers until the operation finishes.

Deployment files belong to root. Keep the Runtime unprivileged and its active
credentials in systemd credentials. For managed LLM supply, systemd can expose
a root-owned credential through an ACL whose group mask appears as 0440. The
launcher in that case copies only the master key into a service-owned 0700 RuntimeDirectory
on /run at startup with mode 0400. systemd removes this directory on stop.
Keep the HTTP and adapter ports on loopback.
Only the dedicated ingress unit owns the two public listeners. The server checks
its certificate and configuration revision over TLS after a reload. The host must
not expose any second application listener that bypasses this boundary.

`deployment-operation.json` records intent before side effects. `release.json`
records the installed payload, `deployment.json` the approved binding and checks,
and `operations.log` the operation history. Installation cleanup must preserve
recovery points. The legacy `upgrade_host.py` is reserved for old unmanaged records.
It shares the deployment lock and cannot mutate a managed installation.

### External Host handoff

For Release Preview set `applications.llm.refresh-model-reference: true` in
deployment.yaml. Follow [Usage storage](../../xa-llm/deployment/README.md#usage-storage)
to check the installed snapshot and preserve its identity across retries.

Release Preview has one XA LLM path. Platform accounts sign in and manage the
workspace. Members select one channel per maker on each key within their user group's grants.
The remote process uses the supply user's access key for Worker registration,
including its Manager Worker when enabled. Inference channels require approval.
The deployment name `hostKey` grants no access. Keep the existing
users, group assignments, private stores, Runtime scope and registration coordinates.

With environment authorization, check the [live records](../../doc/guide/operations/deploy.md#release-preview)
and the configured capabilities before switching. Complete the explicit offline
import before first takeover. Keep existing Host IDs, service addresses, application
grants and the separate master key. Reconcile the source and imported data with
`verify-import` while stopped. No implicit user seeding or credential conversion
occurs on an upgrade.

On the restricted channel, check both application sites and the operator's actual
controls. Compare each intended Host's inventory and current Worker IDs with the
[standing fleet](#hourly-staging-canary). A managed provider needs an enabled,
installed instance with a configured credential. Remote supply needs approved
channel evidence and a matching connected Worker. Remote management additionally
needs registered Managers and an authenticated DESCRIBE of their live provider inventory.
Check approval and management separately.
A Host name alone grants no authority.

For automatic verification follow the bundled [Agent handoff](src/main/dist/DEPLOY.md#agent-handoff).
A root-only input authorizes one exact Native and one streaming Playground call.
The target identifies old and new releases, checks standing fleet coverage and
compares database binding and applied migration history with the recovery point.
The application checks an existing accepted call when available. Batch Checks
owns its V12 conversion and the effective catalog check.
Before the member calls it waits for all previously connected, approved chat
Workers. Without a strict manifest it records existing offline identities
separately and rechecks only missing connections during reconnect.
The same [member calls](../../xa-llm/acceptance/member_calls.py) drive CI and
on-host verification. The target supplies its HTTPS transport, operation state
and authorized identity. Reuse committed receipts in the current operation.
Read by call ID again only on resume, after restart or for explicit diagnostics.
[Forward Upgrade](#forward-upgrade-proof) owns application data comparisons,
pricing and live vs durable Usage parity on controlled data. The installer
does not enumerate business tables. An application feature that leaves
infrastructure, migration and core availability unchanged needs no installer change.
The member must be dedicated, initially disabled and unassigned. The tool
restores that state and checks both revoked credentials. Response loss is
resolved from committed Usage under the exact Message or private temporary Key.
A call with an unresolved send intent never runs again automatically.
An interrupted operation reports the actual recorded stage. A running installer
indicates that the operator should wait. A stopped operation with outstanding
calls returns RECONCILE_CALLS and the original command arguments. A recorded
failure takes precedence over a general suggestion to resume.
Read `status --details` for an explicit historical and fleet check. A normal
NO_CHANGE reads login and storage health without touching admission, accounts,
model requests or recovery points.

For manual verification use an explicitly authorized ordinary member. Issue a temporary personal key,
check its Native discovery against the group's grants, then complete one Native
call and one streaming Playground call. Rerun deploy while both live receipts
remain available. Verify looks for one pair in the latest 100 completed calls
in the default seven-day window and checks delivery, channel grants and committed
history. Review the returned models, times and Message ID digests. Confirm with
`--accept-calls CODE`, bound to the operation, activation and both persisted call IDs.
For an ambiguous or older pair select `--accept-calls NATIVE_ID PLAYGROUND_ID`
explicitly. A matching operation's private calls.json still counts as explicit
input. No discovery result can open ingress without confirmation.
Use the optional restart check from DEPLOY.md for the first PG cutover.
Compare the full inventory, including recovery identities. On a shortfall check
the per-Host counts and supplier digests in the report. Revoke the temporary key and verify rejection even on
failure. Review the remaining operator tasks in the [application guide](../../xa-llm/deployment/README.md).
An unchanged healthy activation can subsequently reuse its verified historical
calls. An uncertain result never authorizes another model request.

### Hourly staging canary

During initial setup, bind the TargetPool `staging-batch-target` and its query
`worker.staging.batch-target` to `staging-java-workers`. The two Worker Properties
dimensions are `country` and `networkType`. Register the `staging-target-registration`
check with the installed `extension.worker.app.registration.check` event and
`simulated-registration-v1` contract. Once the host dependencies are available,
save and activate the check. The canary reads the effective Catalog before using it.

The hourly job in [Public Runtime Acceptance](../../.github/workflows/independent-runtime-nightly.yml)
runs one Java 21 caller through the Runtime SDK with the pre-funded `canary`
member (`STAGING_CANARY_ACCESS_KEY`) and a separate read-only fleet account
(`STAGING_CANARY_OBSERVER_KEY`) in `release-preview-load`. Only the member owns
RPC, creates Tasks and approves charges. Give the observer `runtime.view` (also
implies `console.view`) with no Project or WorkerGroup grants. Do not pass an
administrator credential to the job. Its [configuration](staging-canary.properties)
locks the RPC channel to the explicit non-exclusive `staging-rpc` Project,
`staging-java-workers` Group, restricted `staging-batch-target` TargetPool,
`extension.worker.app.registration.check` event and `worker.staging.batch-target`
selector. `staging-rpc` shares `staging-java-workers` alongside `batch-checks`
(which keeps `exclusiveInputOwner = batch-checks`), and its pre-provisioned raw
RPC channel (`POST /api/v1/tasks/rpc`) declares explicit `staging-batch-target`
`refill` targets for both `CN/wifi` and `US/5g`.

Each run reads the Task designated by `STAGING_CANARY_RPC_TASK_ID` and verifies
its Project, owner, Group, raw input ownership, parked disposition and explicit
dual-target `staging-batch-target` `refill` (rejecting missing, wildcard or
`any` downgrade) before submitting RPC Items. RPC Items target the complementary
cohort of the current UTC hour's Batch Checks target (`CN/wifi` vs `US/5g`), so
every single run exercises both cohorts without competing for the same bucket,
and consecutive slots in each 2-hour UTC pair swap them so both paths cover
both targets. Passing `--min-persistent-hot 0` skips observing
`persistent-workers`. Each run also creates a fresh finite Batch Checks Task.
For every raw Result on both RPC and Batch Checks, the reported executing Worker
must appear in the live `staging-java-workers` sample and in the reviewed target
cohort. Before submission, the observer compares the entire set of Worker IDs
and checks the configured minimum of connected, active-hot Java Workers.
The canary requires live positive and negative witnesses for each target.

The observer cannot read private country/network properties. On setup or any
profile change, the operator must review the complete Group preview on the
trusted Runtime host. Capture all 200 records for Preview with no unreadable
rows or missing dimensions. Rebuild the `STAGING_CANARY_COHORTS` environment
variable as a JSON object keyed by lowercase SHA-256 of each UTF-8 Worker ID.
Use the exact `country/networkType` pairs `CN/wifi` and `US/5g`, and `other` for
every other verified pair. Compare the first run with a fresh privileged read.
The hourly report includes the snapshot digest. It detects missing or replaced
IDs, but cannot detect a changed private profile under the same ID.

The Canary configuration selects `app-checks/v1` for the installed
4.4.2 Worker's registration outcome. The 4.10 Runtime derives phone Item IDs and
Task salts in `batch-checks/v1`.

Run `./gradlew :runtime_client_jvm:test :distribution:server:stagingCanaryTest`
to check the SDK and Canary contracts locally. To exercise the workflow entry
against a local Runtime, set `RUNTIME_API_URL`, both credentials, the reviewed
cohorts and `STAGING_CANARY_RPC_TASK_ID` for that environment and pass a local `--config`
matching its existing channel and installed Worker kit.

## Finite Task history

Runtime carries pgJDBC and validates the existing Flyway history without running DDL.
The separate offline importer contains SQLite JDBC. See [PostgreSQL operations](POSTGRESQL.md)
for setup, backup, import and rollback. API history reads remain separate from Runtime reads.

Local environments reuse the initialized deployment and scope. See
[Preview history](PREVIEW.md#task-result-history) and
[Server retention](../../server_jvm/README.md#finite-task-retention) for 1h/7d/30d policy,
backup, and independent historical expiry. Packaging adds no maintenance process.

## Release operations

Use Python 3.11+ and an authenticated GitHub CLI in a trusted checkout.
Use the version from [the release metadata](../release.json). Set `version`
and the earlier deployed stable tag `upgradeFrom` with the corresponding
`RELEASE-MAJOR.MINOR.md` notes in a reviewed PR. The release command never
merges a PR. Version-only edits run the fast publication and docs checks.
Implementation and workflow changes keep their normal lanes.

```sh
VERSION=$(python3 distribution/release_metadata.py)
python3 .github/scripts/release.py status --version "$VERSION"
python3 .github/scripts/release.py prepare --version "$VERSION" --wait 3600
```

The read-only command reports a JSON stage and next action. Preparation can
dispatch full Proof on main, create its exact tag and finish the verified Draft.
With explicit publication authority run the following command directly or
continue the same Draft. Use an operator credential able to trigger the tag
workflow. Never copy that credential to a Runtime host.

```sh
python3 .github/scripts/release.py publish --version "$VERSION" --wait 3600
```

Both `5.5.0` and `v5.5.0` select the same version. When crossing shell
boundaries, pass the exact tag from the reviewed release directly. A fresh
`status` after publication returns the original Proof run, attempt and upgrade
source from the verified public receipt. Releases without a receipt retain
their original sidecar checks. A partial Draft with mismatched existing bytes
stops before restarting the upload job. Preserve the conflicting evidence.

Omit `--wait` to return when waiting on a remote operation. Exit 0 indicates a
verified Draft or publication, 2 indicates pending work and 3 a conflict.
Use `--repository OWNER/REPO` for a different authorized repository. Retain
`commit` and `proofRunId` from the result. A fresh operator can select these
with `--commit SHA --run-id ID` before a tag exists. The latest manual Proof
for the commit wins, including failures. A release-named run or existing tag
also pins the target when main advances. Review a failed Proof at its original
run. An uncertain GitHub response requires a status read before any retry.
Resume a partial Draft with the same command, preserving all matching assets.
Never move an existing tag to a different commit.

Full Proof includes the [previous-release upgrade](#forward-upgrade-proof).
Promotion requires its receipt, the exact published baseline, the same candidate
producer attempt and the exercised deployment results. The immutable assets include the six tested archives, a machine-readable
`xa-mass-release-VERSION.json` receipt and checksums for each. The receipt
binds the source, producer attempts, full Proof and archive hashes. Verify
the returned publication from any client with `status`. Published releases
through v5.4.0 retain their original six archives and checksum pairs. An
installation or a standing-fleet check is a separate operation.

### Forward upgrade proof

Use the [Proof CI job](../../.github/workflows/proof-ci.yml) on a disposable
Linux systemd host. The source archive and its compatible Host come from the
immutable release in `distribution/release.json`. The target comes from the
candidate producer. The job runs on affected changes and every full manual
Proof. Promotion uses only a matching receipt in that run.

The proof compares old single-protocol definitions to their normalized
target routes. On a legacy Host it also verifies that adding a protocol is
blocked while old Workers can still serve their original grant. Preserve
the original Worker identities and Redis scope. See the
[shared text upgrade](POSTGRESQL.md#shared-text-channels).

For a selected source run the same job commands locally from a checkout.
Add `--from-tag v5.5.0` to `.github/scripts/forward_inputs.py` for that baseline.
Keep the networked acquisition step separate. Run
[forward_upgrade.py](forward_upgrade.py) under `sudo unshare -n` with the
downloaded source manifest, both ZIPs and hashes, old Host JAR, target commit,
producer attempt and output path as shown in the job. Use `--cut-after-native`
to interrupt the owned test deployer between initial delivery and local confirmation.
The optional `--handoff DIR` expects an absent path on the isolated proof host.
It creates target.json for an independent operator and waits up to 30 minutes
for the harness owner to signal completion with DIR/done. Give that operator
only namespace access, target coordinates, checksum, configuration path and
explicit authority for the synthetic pair. The proof checks original identities,
billing, actual requests and a repeated run before removing its fixture.
The [Usage reporting migration](POSTGRESQL.md#usage-reporting-cutover) retains
old call evidence and verifies final metering on both new deliveries. The
previous client must reject a database above its Runtime contract.
The v5.5.0 transition includes empty, disabled, single and multi-Project
operators, restricted roles, original keys and synthetic GitHub and Google
bindings. The harness seeds external identities only with the isolated
source stopped and reads them back through its cold directory. It tests a
missing named grant before drain and an invalid grant during a later
configuration-only preview. A blocked role edit preserves the member's key
through another cold start. Before the source fixture makes its one paid
call, the harness checks both live connections and the expiry of the prior
HOT deadlines on the same Worker sample within the original startup budget.
Only the actual receipt establishes delivery. After switching, it compares
the preserved opening balances with the database, checks historical
purchases remain undated and verifies refusal by the old binary. See
[ordinary member cutover](POSTGRESQL.md#ordinary-member-cutover) and
[wallet reconciliation cutover](POSTGRESQL.md#wallet-reconciliation-cutover).
A separate v5.3.0 price investigation uses `--legacy-prices`. None of these
tests need a production credential, real upstream or SSH connection.
