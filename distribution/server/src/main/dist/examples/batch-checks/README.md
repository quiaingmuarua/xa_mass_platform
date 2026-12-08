# Batch Checks external deployment

This is an explicitly loaded Android digest example, not a production default.
The `consumer` profile enables Batch Checks and Messages by default, requiring
external configuration. This checks-only sample explicitly disables Messages.
The profile provides no Group bindings, and SMS retains the Preview assembly.
No Simulator is started. The Android App must install and expose the existing
digest Handler; Group registration alone does not prove that it can execute.

## Three inputs

| File | Owner and purpose |
| --- | --- |
| `batch-checks-runtime.yaml` | Host: selects Batch Checks-only by disabling Messages and enables the Group's Any Pool/query. |
| `worker-groups.json` | Host: Group attributes and event declarations, registered through the existing initializer. |
| `batch-checks-configuration.json` | Scenario seed: the check, saved execution settings, grouping and price. |

Batch Checks derives its own `batch-checks` Project Groups from its effective checks.
Do not declare that Project again in host YAML. A check references resources; it
does not enable them. Pool Group membership remains independent of Project scope.

Copy these three files to a deployment-owned directory before editing. Keep the
Runtime ZIP extraction immutable. The writable Scenario document and finite Task
archives belong in a separate data directory that survives restarts. The seed is
used only when the writable document is absent; editing the seed does not update
an existing deployment. On the configuration page, save the change and activate
the saved fingerprint. Check the effective Catalog with a new Task. Offline edits
to the saved document are loaded at the next startup. Existing Tasks retain
their first execution snapshot. Window-length changes still require a new Redis
scope. Do not put runtime state or lock files back in this examples directory.

## Extracted Runtime ZIP: PowerShell

Use absolute paths for the installation, configuration and data. Replace the
example locations and Redis scope deliberately. Prepare a private users file and
set `xa.mass.users.seed` in the copied YAML to its absolute `file:` URI; the sample
does not ship credentials. Java 21 and Redis are required.

```powershell
$runtimeRoot = (Resolve-Path '<extracted-runtime-directory>').Path
$inputs = (Resolve-Path 'D:\deploy\checks-inputs').Path
$dataRoot = [IO.Path]::GetFullPath('D:\deploy\checks-data')
$manifest = Get-Content -LiteralPath (Join-Path $runtimeRoot 'manifest.json') -Raw | ConvertFrom-Json
$env:XA_MASS_BATCH_CHECKS_CONFIG_PATH = Join-Path $dataRoot 'batch-checks/configuration.json'
$env:XA_MASS_BATCH_CHECKS_SEED = ([uri](Join-Path $inputs 'batch-checks-configuration.json')).AbsoluteUri
$env:XA_MASS_GROUPS_JSON = Get-Content -LiteralPath (Join-Path $inputs 'worker-groups.json') -Raw -Encoding utf8
$env:XA_MASS_ADAPTER_PORT = '19183'
$env:XA_MASS_REDIS_SCOPE = 'checks_deployment'
$env:XA_MASS_REDIS_URL = 'redis://127.0.0.1:6379/15'
java -jar (Join-Path $runtimeRoot $manifest.serverJar) `
  --spring.profiles.active=consumer `
  "--spring.config.additional-location=$(([uri](Join-Path $inputs 'batch-checks-runtime.yaml')).AbsoluteUri)" `
  "--spring.web.resources.static-locations=$(([uri](Join-Path $runtimeRoot 'frontend/dist/')).AbsoluteUri)" `
  '--xa.mass.worker-assembly.group-config-json=${XA_MASS_GROUPS_JSON}' `
  "--xa.mass.task-retention.database-path=$(Join-Path $dataRoot 'task-history.sqlite')" `
  --server.port=19182
```

The literal Spring placeholder passes Group JSON without shell quote conversion.
The packaged default profile stays `default`; placing examples in the ZIP does
not activate them. Read the resulting Catalog and Runtime resource bindings to
verify the effective deployment before admitting business work.

## Source checkout

Use the same three inputs, but replace the copied YAML's Scenario environment
placeholders with the explicit absolute configuration path and absolute `file:`
seed URI. Keep the explicit user-file URI there too. The local launcher does not
inherit the preceding deployment environment variables. With this repository as
`$checkout`, launch from any working directory:

```powershell
python (Join-Path $checkout 'run_local_runtime.py') --profile consumer `
  --runtime-config (Join-Path $inputs 'batch-checks-runtime.yaml') `
  --groups (Join-Path $inputs 'worker-groups.json') --server-port 19182 --adapter-port 19183 `
  --work-dir $dataRoot --redis-url redis://127.0.0.1:6379/15 --redis-scope checks_deployment
```

The launcher builds only frontend and Server unless Worker options are selected.
Its HTTP port precedence is `--server-port`, then literal Runtime YAML, then `18182`;
it passes the same resolved port to Server and readiness. Inherited business
environment variables do not override the local entry. Adapter coordinates use
the corresponding CLI, Runtime YAML and profile defaults.
It never adds Projects, enables Pools, tops up credit or submits Tasks.

## Worker and business acceptance

Configure the real Android consumer against this Server/Adapter using the same
verified candidate Runtime/SDK pair. For its dual-ZIP launcher, explicitly supply
both `--runtime-config` and `--groups`. This example loads its host Projects
from YAML. Deployments with control-plane SQLite import those declarations once,
then load the stored Project directory on restart.
An already built App must target these API/Adapter coordinates. An emulator may
use explicit ADB reverse mappings; retain and restore pre-existing mappings.

In the console, select the Android MD5 check, import text, review the actual seed
quantity and approve after an administrator explicitly funds the caller. The
sample price is 1 point per persisted seed. Compare raw Item/Result evidence and
CSV against independent MD5 vectors; do not infer execution from a declared event
or enabled Pool. Saved configuration and Task data survive the documented restart.

To add another Group using the same protocol, provide its registration JSON,
enable its Pool/query in host YAML, and apply those host changes through the deployment procedure.
Once the Group and resources are available, save and activate the check on the configuration page.
Different input/result protocols require an existing or new pure Scenario contract.

The product name (Batch Checks / 批量检查) and technical identifiers (`batch-checks`,
its Project ID, HTTP routes, and console page prefixes) are unified.

For the unified source launcher, copy the Runtime YAML and replace the two
Scenario configuration environment placeholders with an explicit absolute path
and absolute `file:` seed URI before using `--runtime-config`. Select Redis and
ports through the local CLI or literal YAML values. The portable direct-Java
examples above use explicitly supplied deployment values; they are not inherited
inputs to `run_local_runtime.py`.
