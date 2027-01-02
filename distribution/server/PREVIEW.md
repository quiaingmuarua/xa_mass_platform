# Shared Scenario Preview

Status: current shared scenario launch and archive owner.

The default Preview launches the Runtime, the Worker Simulator, one Java Chat Host
with two logical Workers, and a loopback fake model. [Boot](../../server_boot_jvm/README.md#platform-and-preview) owns its
profile and Scenario composition. This document owns Preview paths, source/ZIP
delivery and cleanup; [local composition](README.md#source-launch) owns shared
argument resolution and process lifecycle. The
[production Runtime ZIP](README.md#runtime-archive) excludes Host.

## Source launch

From the checkout root:

Before starting, [initialize PostgreSQL 17](POSTGRESQL.md) with the same Redis scope
as the launcher. Reuse the configured services and work directory across restarts.
See the [launch example](../../doc/guide/operations/deploy.md#从源码启动).

```powershell
python -m pip install -r distribution/server/requirements-preview.txt
python run_local_runtime.py --profile preview
```

From this directory, use `python run_preview.py --build`. Build requires Java 21,
Node 22.19+ below 25, Corepack/pnpm 11.9.0 and the existing Gradle wrapper. The
frontend build uses Corepack when available, otherwise pnpm on PATH, with the
versions declared in `frontend/package.json`; missing tools or a failed build
are reported without retrying through another package manager.

Run requires Java 21, Python 3.11+ and external Redis 7. The launcher does not
manage Redis. Its default URL is `redis://127.0.0.1:6379/15`; use `--redis-url`
to override it. Source and packaged entries share
[local options and precedence](README.md#source-launch). Their Java selection
uses quantity counts; coordinate and scheduled-stop plans belong to the
standalone [Simulator Host](../../worker_simulator_jvm/README.md#embedded-startup-plan)
or explicit proof fixtures. `run_preview.py` rejects positive `--android-count`;
use the checkout's `run_local_runtime.py` for Android or mixed composition.

The default Console is `http://127.0.0.1:18500`, documentation is `/docs/`, and
the Host is `http://127.0.0.1:18504/lab`. Use the
[quick start](../../doc/guide/quick-start.md) for login and user steps,
[Frontend](../../frontend/README.md#access-key-login-and-access) for page behavior,
and [Boot page mappings](../../server_boot_jvm/README.md#pages-and-configuration)
for serving configuration. Business contracts remain in
[Messages](../../scenarios/message-campaigns-jvm/README.md),
[Batch Checks](../../scenarios/batch-checks-jvm/README.md) and [Chat](../../xa-llm/README.md).

## Inventory and process lifecycle

The default Java input is `worker-simulator/config/products.json` in the ZIP,
or `worker_simulator_jvm/config/products.json` in the checkout. The launcher
writes resolved Runtime URL, absolute inventory path, Host port and the selected
configuration to one run-local `worker-simulator.json`, then supplies only
`--config` to Simulator Main. It does not evaluate templates or repair country
quotas. Quantity inventory growth and subset selection belong to the
[Simulator](../../worker_simulator_jvm/README.md#persistent-worker-lab).

Default inventory is `<preview-root>/data/scenario-workers`. An explicit
`--work-dir` selects `<work-dir>/data/scenario-workers`; without it, an explicit
Java configuration may retain its file-relative inventory. Batch Checks reads
the saved PostgreSQL configuration independently of the work directory.
For a fresh local Preview, follow [database setup](POSTGRESQL.md#provisioning)
with `init development preview`. Existing deployments retain their configured
scope and [saved checks](../../scenarios/batch-checks-jvm/README.md#模块内配置存储).

`<run-output>/run.json` records `profile`, `scope`, `temporaryScope`, Server `url`,
Host `host`, `adapter`, `adapterPort`, `javaCounts`, `androidCount`, `seed`, process
`pids`, `workDir`, `sandboxRoot`, `runtimeConfig`, `groupsFile` and artifact
fingerprints. `javaCounts` is the resolved quantity map, `{}` when no Java Host
is selected, and `null` for a proof's non-quantity startup plan.
`batchChecksConfiguration` records the launcher's default Scenario path; an explicit
Runtime YAML path takes precedence. This record does not certify country
distribution, installed business capabilities or Matching eligibility.

Public HTTP and Adapter ports are independent values in `1..65535`. Without an
explicit Java configuration, the Host port defaults to Server +4 and must be
valid and distinct. Occupied ports fail without stopping an existing service.
The Server readiness gate precedes Host launch; Worker readiness checks selected
RUNNING identities and actual Adapter routes. Shared
[HTTP client behavior](README.md#local-http-client) and the public-development-key
limitation apply equally to source and ZIP.

Scenario proofs use Python `Preview` with their own pre-materialized inventory,
explicit coordinate plans and Adapter +3 / Host +4 fixture offsets. They share
`LocalRun` staging, readiness and cleanup without converting proof counts or fault
timing into the public quantity interface. Each proof owns its exact fixture and
reuses its private inventory/configuration paths for restart. The coexistence fixtures explicitly enable their own workloads. Chat runs in its
separate Preview acceptance.

Ctrl+C stops only owned processes. A child exit ends the run without automatic
recovery. Local development keeps the deployment database and Redis scope on exit.
A hard-killed launcher may leave owned processes requiring explicit cleanup.

## Console Chat

The default executable Preview uses the standard loopback TLS gateway and needs
Nginx with HTTP/2 and auth_request, OpenSSL and JDK keytool on PATH. Use a Linux
shell or WSL. Use the printed `Preview Console` and `Preview XA LLM` addresses
on the same `http://127.0.0.1:<server-port>` origin. One tab can switch applications,
manage authorized resources, issue personal keys and use Playground. The local
Messages base is `http://127.0.0.1:<server-port>/api/v1/llm`. Use only local test
credentials. Never expose this listener through a tunnel or a public proxy.

The HTTPS Console remains available as `consoleHttps` in `run.json`. Switching
origins requires a separate login. Keep certificate trust local to the run.
Supplier Prepare and Worker connections still use HTTPS and WSS. The local
exception leaves [public admission](src/main/dist/examples/staging-ingress/README.md)
and outbound model access unchanged.

Preview creates a dedicated `supply01` supplier with `workers.provide`, no
Projects and only the `chat-workers` grant. The protected Supplier credential and the selected mock port
stay in `<work-dir>/data/preview-supplier` for restart with the same database.
Keep that directory private. If a grant or credential changes, reconcile it with
the administrator. The launcher does not rotate an existing user's credential.
It uses each loopback endpoint's reviewed channel configuration and independent
credential files. The Simulator uses the gateway's separate Basic groups.
The executable configuration uses the Preview topology with definitions, personal
consumption, qualified matching and remote management enabled. Assembly-only
catalog previews retain the original profile. For a new database, assign a
consumption group and issue a personal key to exercise Playground.
With the controlled simulator, member creation and [Project enrollment](../../server_jvm/README.md#project-enrollment)
are enabled in the executable Preview. For a configured external upstream,
opt in with `xa.mass.scenarios.llm.member-creation-enabled: true`. An explicit
Runtime YAML setting takes precedence. Manage supplier and agent accounts
in Console. Supply requires an independent login, no business Project and
separate inference and management Group grants. Chat agents approve a short
code and an authorized group. Only the original applicant receives the new
login key. HTTP and HTTPS use the same permissions.

Preview flags describe individual upstream endpoints with a single `model`.
The launcher writes one-element `models` arrays and one private credential file per authenticated instance.
For a Provider with shared slots across models, use the [standalone Host](../../xa-llm/README.md#shared-model-capacity).


Open [XA LLM](../../xa-llm/README.md#console-workspace) at `/llm` with a Preview account granted the `chat` Project and `chat.use`. Select **Playground** or use the existing `/chat` link.
By default the launcher starts one loopback Messages fixture on an ephemeral port.
It creates a distinct random bearer key for each Java Chat Worker (alpha and
beta) and passes the fixed endpoint, model and key through private per-run
Host configuration. The fake model checks the actual key on each request and
streams a deterministic reply using only that turn's messages. For example,
ask it to remember a color and then ask which color you named. This text fixture
accepts strings and native text blocks. For tool use select a channel with a
tool-capable upstream. [Playground](../../xa-llm/README.md#browser-playground)
calls the public API with an explicitly supplied personal Key. The tab restores
visible history and drafts after refresh. Supply the secret again to continue.

`run.json` records the aliases and actual Worker IDs in `chatWorkers`.
Readiness checks the verified WebSocket routes. Normal shutdown and partial
startup cleanup stop the Chat processes and remove their private files.
Preview gives each Provider a diagnostic ID in its private Host configuration. The bundled
fixture uses `preview-fixture`, the single external configuration uses `preview-local`,
and the reference configuration uses `provider-a` and `provider-b`. The Playground displays the verified Worker ID when available.
`--no-java-workers` runs the Server without the Simulator and Chat Workers. For standalone
dual-model use, set the model declarations from the XA LLM overlay in `--runtime-config` and
start the [Host](../../xa-llm/README.md#standalone-worker-host) yourself. A workerless
Preview honors the explicitly configured public WebSocket URI while binding locally.
Setting `xa.mass.scenarios.llm.enabled=false` in the Runtime YAML disables
the Chat scenario and its Preview workers.

To exercise real inference, start a loopback Provider such as the
[Qwen3 test image](../../xa-llm/acceptance/README.md#local-provider). Save its coordinates
in a private JSON file and pass `--chat-upstream-config <file>` to `run_local_runtime.py` in the
checkout or `run_preview.py` in the extracted Preview. Both Java Chat Workers use that configuration.

```json
{"endpoint":"http://127.0.0.1:8080/v1/messages","model":"qwen3-0.6b","apiKey":"local"}
```

The explicit file requires enabled Preview Chat Workers and a loopback Messages endpoint.
The launcher manages one Worker Host process and its private configuration. The caller owns
the external Provider and the original configuration file. Omit apiKey for a local Provider without authentication.

For the two-model Reference Workload, start the [Compose Providers](../../xa-llm/acceptance/README.md#local-providers)
and pass `--chat-reference-config <file>` in place of the single Provider argument. Save the same
upstream fields under the two fixed model IDs in a private file.

```json
{
  "qwen3-0.6b": {"endpoint":"http://127.0.0.1:8080/v1/messages","model":"qwen3-0.6b","apiKey":"local"},
  "qwen3-1.7b": {"endpoint":"http://127.0.0.1:8081/v1/messages","model":"qwen3-1.7b","apiKey":"local"}
}
```

```powershell
python run_local_runtime.py --chat-reference-config .\chat-reference.json
# From an extracted Preview
python run_preview.py --chat-reference-config .\chat-reference.json
```

`alpha` and `beta` share the 0.6B configuration. `gamma` uses the 1.7B endpoint. With
`--chat-reference-config`, the Preview launcher waits up to 30 seconds for all three Worker
connections during startup. The [independent Host](../../xa-llm/README.md#standalone-worker-host)
waits for each Provider separately, so a healthy Provider can serve while the other starts.
Keep the configured scope and its deployment identity together across restarts.
Running a second incompatible topology requires a separate deployment.

## Archive delivery

```powershell
.\gradlew.bat :distribution:server:previewZip
.\gradlew.bat :distribution:server:verifyPreviewArchive
```

The ZIP contains the Server JAR, Host classpath in `worker-simulator/lib`, the
four Simulator examples in `worker-simulator/config`, the executable `chat-worker/llm-worker.jar`
and its credential-free `worker.example.json`, the fake `chat_upstream.py`, unified frontend with
`/docs/`, configuration, Python entry and requirements. The output is
`distribution/server/build/distributions/xa-mass-scenario-preview-0.1.0-preview.zip`.
After extraction, run from its root:

The packaged launcher also uses configured PostgreSQL and Redis. Task retention still applies.

```text
python -m pip install -r requirements.txt
python run_preview.py
```

No Node or Gradle is needed. The manifest identifies versions, HEAD, the fixed
Scenarios and SHA-256 fingerprints of binaries, frontend, launcher and deployment
configuration. Preview version `0.1.0-preview` is independent of the platform
version; its tasks require no release version or Runtime ZIP staging.

Source staging uses `build/preview/server`, `build/preview/host`, `build/preview/chat-worker`,
`build/preview/config` and `build/preview/frontend` in this distribution, including
the current documentation site and diagnostic dictionary. All inputs use the
same Gradle graph as the ZIP; a running installation is not reused or overwritten.

[Canonical Preview YAML](../../server_boot_jvm/src/main/resources/application-preview.yaml)
is packaged in the Boot JAR and copied to source `build/preview/config` and ZIP
`config`. Verification compares the external copy with the JAR resource, checks
all three Boot configurations, rejects application configuration in nested
platform/Scenario libraries and all test configuration, and compares frontend
bytes and manifest fingerprints. The archive includes seeds, never materialized
Scenario configuration, lock files or temporary state.

## Verification

Business runners remain in the checkout. `--build` uses source staging;
`--root <extracted-directory>` loads only the packaged launcher, HTTP client and
artifacts, without checkout fallback or ZIP-local builds. When Proof CI selects
Product Coexistence or full manual Proof, **Candidate Preview Archive**
builds and verifies one ZIP for that run. It takes the independently built XA LLM Host from
the same run's SDK consumer and records both producer identities. Source staging delegates to
the same Host recipe with the platform Java SDK project. Each selected product downloads its
producer's artifact, checks its SHA256 and manifest commit, and extracts its
own copy. Its Actions summary and artifact receipt identify the ZIP and
producer attempt. Re-running a consumer reuses the successful producer's
attempt. A standalone manual small run produces the same ZIP in its own run.
Proof scripts and run
evidence are not packaged. Private process metadata/logs live beneath `build/runs`;
CI publishes bounded safe summaries. The private Server access log records only
HTTP method, path and status for independent Prepare counts.

[Scenario Coexistence](../../integrations/scenario-coexistence/README.md) and
[Batch Checks](../../scenarios/batch-checks-jvm/README.md#装配与证明) own their workloads,
fixtures and assertions. [TESTING](../../TESTING.md) owns proof selection/commands.
Run launcher tests with `:distribution:server:previewLauncherTest`, including the
root entry tests; the archive verifier is `python -m distribution.archive_tools preview`.
Ordinary Gateway PRs build the Host directly from the candidate SDK. A job
that selects Preview must use its verified Host even when rerun.

## Task result history

Local Preview uses a previously initialized PostgreSQL database and its fixed Redis scope.
The proof runner owns temporary infrastructure for isolation, restart and failure tests.
[Server retention](../../server_jvm/README.md#finite-task-retention) owns expiry,
history and Runtime/Storage semantics; the
[workbench guide](../../doc/guide/usage/workbench.md) explains user operations.

Worker inventory and Scenario configuration are independent retained inputs.
