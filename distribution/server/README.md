# XA Mass Server Runtime distribution

This module owns Runtime and Scenario Preview ZIP delivery, frontend and
documentation-site builds, diagnostic dictionaries, Preview process assembly
and archive verification.

For the current XA LLM upgrade start with [External Host handoff](#external-host-handoff).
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

`run_local_runtime.py` owns one local Server/Adapter and its optional Java and
Android Workers. Install `distribution/server/requirements-preview.txt` once.
The default `preview` keeps the five Batch Checks capabilities, Chat and Messages,
60 Demo Workers and 20 Workers in each App Group. `consumer` starts Server/Adapter
with Batch Checks and Messages enabled, requiring external business and resource
configuration; it starts no Worker by default. `default` starts the plain platform.
Selecting a profile never installs Worker Handlers.

> **Data retention warning:** the default Preview command below uses a temporary
> Redis scope. Normal shutdown deletes its Tasks, Results, credit balances and
> transactions, other scoped Redis state, and this run's private Task archives.
> Configuration files and Worker inventory remain; they do not preserve that runtime data.
> For retained development data, supply `--redis-scope <stable-name>` and reuse
> the same `--work-dir` from the first launch. A work directory alone does not disable cleanup.

```powershell
python run_local_runtime.py --profile preview
```

For a local consumer demonstration, first copy
`xa-android/config/messages-runtime.yaml` or
`distribution/server/examples/mixed-runtime.yaml` to your input directory. These
samples omit the required `xa.mass.users.seed`. Set it explicitly in the copy;
the Worker launch examples below use `classpath:users/development-directory.json`
with the public local development keys. For example, after preparing the copies:

```powershell
python run_local_runtime.py --profile consumer --runtime-config .runtime/inputs/messages-runtime.yaml --groups xa-android/config/worker-groups.json --android-count 1
python run_local_runtime.py --profile consumer --runtime-config .runtime/inputs/mixed-runtime.yaml --groups distribution/server/examples/mixed-groups.json --java-config distribution/server/examples/mixed-java-workers.json --java-count local-java-workers=5 --android-count 3 --work-dir .runtime/mixed
```

The launcher's Worker connection check currently uses the public development
administrator key and has no private-key option. A directory containing only
private keys cannot pass that check when local Java or Android Workers are selected.
For private-user deployment, prepare an explicit `file:` users seed using the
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
before launch, CLI paths become absolute, Java relative paths resolve against
the Java file, and external business storage paths/seed file URIs are absolute.
An explicit work directory supplies `data/scenario-workers`, default scenario
configuration and archives; explicitly configured business file paths remain
owned by that configuration. `--groups` supplies a complete registration object,
not a merge with demonstration resources.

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
configuration and inventory remain. Explicit scopes remain; only Preview's own
fresh `test_products_*` scope and private archives are removed. Cleanup failure
identifies remaining resources. There is no automatic restart or task submission.
Both source and packaged Preview entries print the temporary-scope data warning
before building or starting processes; `--help` explains how to retain the scope.
Task retention still applies when the launcher preserves the scope.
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

The [XA LLM overlay](../../xa-llm/deployment/README.md) is delivered under
`examples/xa-llm`. Combine it with the existing consumer-business inputs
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

Batch Checks-only deployments explicitly disable Messages and use external host
configuration and a separate writable Scenario document. See the
[Android Pool example](../../xa-android/README.md#batch-checks-through-an-android-pool).
Use new candidate bytes containing this addition; do not modify released archives.

The [three-file deployment guide](src/main/dist/examples/batch-checks/README.md)
provides source and extracted-ZIP commands. Runtime ZIPs ship that guide and the
three canonical Android configuration inputs under `examples/batch-checks`.
They are opt-in examples, never automatically loaded profiles or writable state.
Copy them to a deployment directory; retain actual Scenario configuration and Task
archives outside the immutable installation. The Scenario's check configuration
derives its `batch-checks` Project membership; host Pool bindings remain independent.
The unchanged Preview entry is the built-in multi-Scenario demonstration.


[XA Android](../../xa-android/README.md) supplies the portable dual-ZIP reference entry, explicit initialization and real RPC business example.

The `consumer` profile supplies Server/Adapter coordinates but no host Project or
Group bindings. Enabled business modules contribute their Projects from external
configuration. For raw-only use, explicitly disable both businesses and supply
an explicit Project declaring `pool-bindings` and/or `targeted-bindings` (the special `default` Project
ID and flat `worker-group-ids` key are retired). The name need not equal the profile. The Console accepts any declared
Project, including an environment whose only Project is `agentforge`.

Use an existing Project with the appropriate bindings and grant the intended caller access.
With a writable control-plane database, an administrator can manage host Project bindings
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
[role migration and rollback](../../xa-llm/deployment/README.md#member-creation)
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

The existing Runtime Distribution Linux lane runs the actual Nginx/TLS contract
proof and a packaged Runtime with the same-build Worker Simulator kit as its external Java
Host; its finite rounds run the kit's shipped round command as a Project-scoped operator. Use
`--staging-ingress --simulator-home <extracted kit root>` on the existing proof runner;
HTTP/2-enabled Nginx, OpenSSL, htpasswd and JDK 21 must be installed. The same
gateway proof checks JDK stream limits, POST receipt across GOAWAY and HTTP/1.1 fallback;
these mock transport checks establish no Runtime throughput. The normal Windows Runtime proof
still checks its original boundaries; it does not pretend to prove Linux ingress.
The [Release Preview guide](../../doc/guide/operations/deploy.md#release-preview)
owns the distinction between CI evidence, a published Release and actual GCP
deployment acceptance. The gateway example does not decide when to deploy.
For authorized Release Preview host upgrades, `distribution/server/upgrade_host.py`
standardizes single-operator `operations.log` lock checks, SHA256/manifest verification,
WAL-safe SQLite online backups, default Nginx staging-ingress re-rendering with diff and
`nginx -t` validation, atomic symlink/`start-runtime` switching, and structured updates to
`release.json`/`deployment.json`/`operations.log` (with `--dry-run` and post-acceptance
`cleanup`).

### External Host handoff

Release Preview has one XA LLM path. Platform accounts sign in and manage the
workspace. Members select one channel per maker on each key within their user group's grants.
The remote process uses the supply user's access key for Worker registration,
including its Manager Worker when enabled. Inference channels require approval.
The deployment name `hostKey` grants no access. Keep the existing
users, group assignments, private stores, Runtime scope and registration coordinates.

**1. Check eligibility.** With explicit environment authorization, read the
[operation records](../../doc/guide/operations/deploy.md#release-preview).
Run the scripts from the target tag with `chat_reference.py` alongside them.
For an unfinished operation use its original tools and recovery point.

```sh
python3 upgrade_host.py preflight
```

Require `canUpgrade` and the expected installation, PID, hashes and scope.
Resolve any `llmUpgradeBlocker` before proceeding. Every site needs definitions,
personal consumption, Usage and the required model and qualified channel
dimensions. Compare the reported `llmChecks` with the intended deployment.
Stop if an intended capability is missing. Activation pins these checks in
`deployment.json` for verification and acceptance.

| Check | Expected evidence |
| --- | --- |
| `managed-supply` | The built-in account API can read the protected configuration. An empty account list is valid. |
| `built-in-file` | The effective configuration contains the file-based supply declaration. |
| `remote-supply` | The ingress and Runtime admit the inference group through Provider authentication. Check reviewed channels and the actual Worker inventory. |
| `remote-management` | The management group has Provider admission. Check registered Managers, then read each intended management target live. |

A deployment can use built-in or remote supply or both. Check remote management
only when configured. Check the Manager through a live read. Use the approved
channel and call receipts to verify inference.

For an older deployment use the
[Host cutover](../../xa-llm/deployment/README.md#cut-over-a-host) separately.
Verify each Host binary, channel review and approval. Back up the protected
LLM directories with their corresponding keys and the private Host files.
The Runtime switch preserves the existing configuration and does not migrate
those stores, change login credentials or install remote binaries.

**2. Activate.** Use the recorded pins, service Nginx parameters and umask 022.
Review the dry run for personal consumption and the same `llmChecks`. Repeat without `--dry-run` only after review. Save the
returned `backupDirectory` as `$backup`.

```sh
python3 upgrade_host.py upgrade --tag "$tag" --zip "$zip" --sha256 "$sha" \
  --release-id "$release" --asset-id "$asset" --proof-run-id "$proof" \
  --proof-attempt "$attempt" --proof-job-count "$jobs" \
  --actor "$actor" --reason "$reason" --dry-run
```

Check [offline catalog migration](../../xa-llm/deployment/README.md#retiring-legacy-personal-access)
before changing an existing LLM site. Keep the protected store pairs, host
identities and matching recovery materials together. An empty directory does
not verify a previously active deployment.

**3. Verify the installed product.** Keep acceptance pending while these
checks are incomplete. Use an authorized test member, an approved upstream
and an explicit call budget. Record only sanitized results.

- As administrator, open user groups, member assignments and registered channels.
  Exercise the configured supply and management checks above. Reconcile the actual
  inference Worker identities
  against the Host inventory and the [standing fleet result](#hourly-staging-canary).
- As an ordinary group member, issue one temporary personal key. Check Native
  discovery against that key's channel choices and its group's scope. Complete one Native Messages call and one
  streaming Playground call with this key. Compare both Message IDs, routes
  and receipts in Usage and tracing. Revoke the temporary key even on failure
  and confirm discovery rejects it.
- Run the read-only verifier before the two recent Usage records expire.
  Use the actual standing groups and database paths. The verifier uses the
  administrator login file and the two IDs. It never issues a key or calls
  a model. The page checks alone cannot establish menu visibility or live
  Manager execution.

```sh
python3 verify_upgrade.py --llm-deployment /etc/xa-mass/deployment.json \
  --llm-calls "$native_id" "$playground_id" --check-nginx --admin-key-file "$key_file" \
  --expect-group "$group1=$minimum1" --expect-group "$group2=$minimum2" \
  --sqlite "$control_db" --sqlite "$history_db" > "$backup/verify.json"
```

**4. Accept or recover.** Missing features, missing approval or insufficient
evidence leave the operation pending. Retain the backup and resume, or run
`python3 upgrade_host.py rollback --backup-dir "$backup" --actor "$actor"`
and reconcile the protected stores, Hosts, users and Workers separately.
Rollback restores the switch files. It does not rewind application data.

Use `--business-verified` only after the browser, applicable Worker checks and canary.
Acceptance binds the report to this activation. Repeating it requires identical
evidence. Archive sanitized evidence before cleanup.

```sh
python3 upgrade_host.py accept --tag "$tag" --commit "$commit" --backup-dir "$backup" \
  --verify-report "$backup/verify.json" --verified-workers "$count" --business-verified \
  --canary-run-id "$canary" --actor "$actor"
python3 upgrade_host.py cleanup --keep-tag "$tag" --backup-dir "$backup" --actor "$actor"
python3 upgrade_host.py preflight
```

### Hourly staging canary

During initial setup, bind the TargetPool `staging-batch-target` and its query
`worker.staging.batch-target` to `staging-java-workers`. The two Worker Properties
dimensions are `country` and `networkType`. Register the `staging-target-registration`
check with the installed `extension.worker.app.registration.check` event and
`simulated-registration-v1` contract. Once the host dependencies are available,
save and activate the check. The canary reads the effective Catalog before using it.

The hourly job in [Public Runtime Acceptance](../../.github/workflows/independent-runtime-nightly.yml)
runs one Java 21 caller through the Runtime SDK with the pre-funded `canary`
operator in `release-preview-load`. Its [configuration](staging-canary.properties)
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
must belong to `staging-java-workers` and match both target dimensions in the
pre-task Runtime View sample. That sample records the observed properties at
read time. The Canary configuration selects `app-checks/v1` for the installed
4.4.2 Worker's registration outcome. The 4.10 Runtime derives phone Item IDs and
Task salts in `batch-checks/v1`.

Run `./gradlew :runtime_client_jvm:test :distribution:server:stagingCanaryTest`
to check the SDK and Canary contracts locally. To exercise the workflow entry
against a local Runtime, set `RUNTIME_API_URL`, `STAGING_CANARY_ACCESS_KEY` and
`STAGING_CANARY_RPC_TASK_ID` for that environment and pass a local `--config`
matching its existing channel and installed Worker kit.

## Finite Task history

Runtime carries the SQLite JDBC implementation used by Server's finite history Owner.
The database, WAL and SHM files belong outside immutable installations and are never
packaged. `xa.mass.task-retention.database-path` selects the local database; the old
archive-directory property has no alias. API history queries are explicitly separate
from Runtime reads.

A fixed local environment preserves its database across restarts. Generated temporary
Preview scopes instead own a database under their run output and remove only that file
and its sidecars after the owned Server has stopped successfully. Explicit external
paths are not temporary cleanup targets. See
[Preview history](PREVIEW.md#task-result-history) and
[Server retention](../../server_jvm/README.md#finite-task-retention) for 1h/7d/30d policy,
backup, and independent historical expiry. Packaging adds no maintenance process.
