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

> **Data retention warning:** the default launch uses a temporary Redis scope.
> Normal shutdown deletes its Tasks, Results, credit data and other scoped Redis
> state, plus this run's private Task archives. To retain runtime data, supply
> `--redis-scope <stable-name>` and reuse the same `--work-dir` from the first launch.
> A work directory alone does not disable cleanup. See the
> [retained launch example](../../doc/guide/operations/deploy.md#从源码启动).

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
Java configuration may retain its file-relative inventory. Batch Checks defaults to
`<work-dir>/data/batch-checks/configuration.json`, with the Preview directory as
the default work directory. An external Runtime YAML's absolute configuration
path takes precedence. Choosing a separate Java inventory does not move this
Scenario file. The launcher preserves configuration and inventory on shutdown;
the Scenario owns [configuration storage and hot/restart activation](../../scenarios/batch-checks-jvm/README.md#模块内配置存储).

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
recovery. After successful process cleanup, a generated `test_products_<UUID>`
scope is removed with SCAN/UNLINK of that exact scope; explicit scopes remain.
Both public entries print the temporary-scope warning before build/start and
describe retention in `--help`. A hard-killed launcher may leave owned processes
and data requiring explicit cleanup.

## Console Chat

Preview flags describe individual upstream endpoints with a single `model`.
The launcher writes one-element `models` arrays into the private Host file.
For a Provider with shared slots across models, use the [standalone Host](../../xa-llm/README.md#shared-model-capacity).


Open [XA LLM](../../xa-llm/README.md#console-workspace) at `/llm` with a Preview account granted the `chat` Project and `chat.use`. Select **Playground** or use the existing `/chat` link.
By default the launcher starts one loopback Messages fixture on an ephemeral port.
It creates a distinct random bearer key for each Java Chat Worker (alpha and
beta) and passes the fixed endpoint, model and key through private per-run
Host configuration. The fake model checks the actual key on each request and
streams a deterministic reply using only that turn's messages. For example,
ask it to remember a color and then ask which color you named. The browser
keeps the conversation in tab memory. The [Chat Scenario](../../xa-llm/README.md)
owns the message, stream and cancellation contract.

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
The default temporary Preview scope keeps this workload independent. When preserving data across runs, use
a scope dedicated to the two-model profile so its Channel and the single-model Channel draw
from independent scheduling state.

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

> **The packaged default also deletes runtime data on normal exit.** Supply
> `--redis-scope <stable-name>` and reuse `--work-dir` to retain it. Server retention
> still applies to retained scopes.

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
Product Coexistence, Preview-related Chat checks, reference images or full manual Proof, **Candidate Preview Archive**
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

For a generated temporary scope, the launcher supplies
`--xa.mass.task-retention.database-path=<run-output>/task-history.sqlite`.
An explicit scope defaults to `<work-dir>/data/task-history.sqlite`; external
Runtime YAML may supply its own absolute database path.
[Server retention](../../server_jvm/README.md#finite-task-retention) owns expiry,
history and Runtime/Storage semantics; the
[workbench guide](../../doc/guide/usage/workbench.md) explains user operations.

After successful owned-process shutdown, cleanup removes only the generated
scope's private database and its `-wal`/`-shm` sidecars. Explicit scopes and
external database paths remain. Worker inventory and Scenario configuration are
independent retained inputs.
