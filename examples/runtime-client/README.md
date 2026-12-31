# Java Runtime client example

This Java 21 application consumes the SDK from the workspace Maven repository. Run the PowerShell commands from the repository root.

```powershell
.\gradlew.bat :runtime_client_jvm:publish
.\gradlew.bat -p examples/runtime-client installDist
```

## Batch Checks on local Preview

Follow the [local prerequisites](../../doc/guide/quick-start.md). The example
assumes a local deployment initialized with `init development preview`. Start
Preview in one terminal and keep it running while you inspect the Task.

```powershell
python run_local_runtime.py --profile preview
```

Open a second terminal at the repository root. These access keys belong to the local development directory. Use the origin printed by the launcher if you changed the port. The administrator funds the operator, who owns the Task.

```powershell
$example = '.\examples\runtime-client\build\install\runtime-client-example\bin\runtime-client-example.bat'
$env:XA_EXAMPLE_RUNTIME = 'http://127.0.0.1:18500'
$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1000'
$fundId = [guid]::NewGuid().ToString('D')
& $example me
& $example fund 1001 $fundId 0.000003

$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1001'
& $example me
$requestId = [guid]::NewGuid().ToString('N')
$created = & $example create $requestId
if ($LASTEXITCODE -ne 0) { throw 'Task creation was not confirmed' }
$task = $created -replace '^taskId=', ''
$task
$seedFile = Join-Path $PWD 'examples/runtime-client/build/seeds.txt'
[IO.File]::WriteAllText($seedFile, "hello`ntest`n你好`n", [Text.UTF8Encoding]::new($false))
& $example import $task $seedFile
& $example quote $task
```

Read the import receipt and quote before approving. With the shipped Preview seed, these three inputs produce one Item and cost 0.000003 积分.

```powershell
$items = Read-Host 'itemCount from the import receipt'
$seeds = Read-Host 'seedCount from the quote'
$amount = Read-Host 'amountPoints from the quote'
$debitId = [guid]::NewGuid().ToString('D')
& $example approve $task $debitId $items $seeds $amount
& $example quote $task $debitId
& $example status $task
```

When `status` reports `state=terminal`, export the results. With the shipped MD5 prefix check, `test` matches, while `hello` and `你好` do not. Use the printed Task ID to find the same Task in the Batch Checks console. If approval is unconfirmed, use the original Task and debit request IDs to read its status.

```powershell
& $example export $task '.\examples\runtime-client\build\results.csv'
```

## Raw RPC on an existing Any-enabled Project

The [platform fixture](../../integrations/worker_proof_support/platform-runtime.yaml) authorizes the `any` Pool for Project `scenario-workers` and Group `scenario-string-utils-workers`. Its Group enables `worker.any` and declares the string MD5 event. The Simulator [Lab configuration](../../worker_simulator_jvm/config/lab.json) supplies Workers with that Handler. Preview's `messages` Project grants the `messaging` Pool.

**Terminal 1.** Use a development deployment with the [PostgreSQL Runtime
settings](../../distribution/server/POSTGRESQL.md#provisioning) and its bound
`XA_MASS_REDIS_SCOPE`. The example uses the public development identities.
Start the plain platform with the fixture below. On an existing deployment,
check the stored Project and its bindings in the Console. Restarting does
not import a replacement directory from YAML.

```powershell
$scope = $env:XA_MASS_REDIS_SCOPE
if (-not $scope) { throw 'Set the Redis scope bound to the development database' }
$work = (New-Item -ItemType Directory -Force "build/$scope").FullName
python run_local_runtime.py --profile default --runtime-config integrations/worker_proof_support/platform-runtime.yaml --work-dir $work `
  --java-config worker_simulator_jvm/config/lab.json --java-count scenario-phone-number-workers=0 `
  --java-count scenario-string-utils-workers=4 --server-port 19480 --adapter-port 19483 `
  --redis-url redis://127.0.0.1:6379/15 --redis-scope $scope
```

In the Console, sign in as the local administrator and grant operator `1001`
access to `scenario-workers` if needed. Check that the Group and Any Pool
are available before preparing the channel.

**Terminal 2.** After the launcher prints `Ready`, open another PowerShell
at the repository root. The administrator prepares the operator's channel,
then the operator calls it.

```powershell
$example = '.\examples\runtime-client\build\install\runtime-client-example\bin\runtime-client-example.bat'
$env:XA_EXAMPLE_RUNTIME = 'http://127.0.0.1:19480'
$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1000'
& $example me
$prepared = & $example prepare-rpc scenario-workers scenario-string-utils-workers 1001
if ($LASTEXITCODE -ne 0) { throw 'RPC preparation was not confirmed' }
$rpcTask = $prepared -replace '^taskId=', ''
$rpcTask

$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1001'
& $example me
$messageId = [guid]::NewGuid().ToString('N')
& $example call $rpcTask $messageId 'hello'
```

A verified call prints `status=succeeded` and `digestVerified=true`. Keep the original Task and message IDs when reconciling an unconfirmed call.

Stop the launcher in **terminal 1** with Ctrl+C. Keep the deployment database,
Redis scope and Worker inventory together for the next run.

For another deployment, use its Runtime origin, issued access keys, existing Project/Group coordinates and authorized owner ID. If the operator already has a prepared Any channel, pass its Task ID directly to `call`.
