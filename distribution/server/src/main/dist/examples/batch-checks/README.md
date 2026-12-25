# Batch Checks external deployment

This is an explicitly loaded Android digest example, not a production default.
The `consumer` profile enables Batch Checks and Messages by default, requiring
external configuration. This checks-only sample explicitly disables Messages.
The profile provides no Group bindings.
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

Copy these files to a deployment-owned directory. PostgreSQL holds the saved
configuration and finite Task archives. After initialization, edit checks on
the configuration page, save and activate the saved fingerprint. Verify the
effective Catalog with a new Task. Existing Tasks keep their execution snapshot.
Editing the seed does not update the deployment. A new scope for a window-length
change needs its own database binding.

## Extracted Runtime ZIP: PowerShell

Use Java 21 and Redis. Provision PostgreSQL 17 using `tools/POSTGRESQL.md` in the [Runtime package](../../DEPLOY.md#prepare-one-environment)
(packaged as `frontend/dist/docs/distribution/server/POSTGRESQL.html`).
Set the migrator connection variables and choose a stable deployment ID. Prepare
a private users seed with the required Project grants. For a **new, empty database
only**, run the following from the extracted Runtime root.

```powershell
$env:XA_MASS_REDIS_SCOPE = 'checks_deployment'
python tools/xa_mass_db.py init 'D:/deploy/users.json' 'D:/deploy/checks-inputs/batch-checks-configuration.json'
if ($LASTEXITCODE -ne 0) { throw 'Database initialization failed' }
```

For startup and restart, use the same database URL, deployment ID and bound
Redis scope with the restricted `xa_mass_runtime` login and its own password file.
Supply the trusted root certificate for remote database connections.

```powershell
$runtimeRoot = (Resolve-Path '<extracted-runtime-directory>').Path
$inputs = (Resolve-Path 'D:\deploy\checks-inputs').Path
$dataRoot = [IO.Path]::GetFullPath('D:\deploy\checks-data')
$manifest = Get-Content -LiteralPath (Join-Path $runtimeRoot 'manifest.json') -Raw | ConvertFrom-Json
$yaml = ([uri](Join-Path $inputs 'batch-checks-runtime.yaml')).AbsoluteUri
$env:XA_MASS_GROUPS_JSON = Get-Content -LiteralPath (Join-Path $inputs 'worker-groups.json') -Raw -Encoding utf8
$env:XA_MASS_ADAPTER_PORT = '19183'
$env:XA_MASS_REDIS_SCOPE = 'checks_deployment'
$env:XA_MASS_REDIS_URL = 'redis://127.0.0.1:6379/15'
java -jar (Join-Path $runtimeRoot $manifest.serverJar) `
  --spring.profiles.active=consumer `
  "--spring.config.additional-location=$yaml" `
  "--spring.web.resources.static-locations=$(([uri](Join-Path $runtimeRoot 'frontend/dist/')).AbsoluteUri)" `
  '--xa.mass.worker-assembly.group-config-json=${XA_MASS_GROUPS_JSON}' `
  --server.port=19182
```

The literal Spring placeholder passes Group JSON without shell quote conversion.
The packaged default profile stays `default`; placing examples in the ZIP does
not activate them. Read the resulting Catalog and Runtime resource bindings to
verify the effective deployment before admitting business work.

## Source checkout

Reuse the initialized deployment above. Set `$checkout` to the checkout root.
The source launcher reads the host YAML and Group definitions from the copied
inputs. Only initialization consumes the configuration seed.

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
both `--runtime-config` and `--groups`. The Scenario derives its Project bindings
from the active checks. Server imports host Project declarations once and
subsequently loads the persisted directory.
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
