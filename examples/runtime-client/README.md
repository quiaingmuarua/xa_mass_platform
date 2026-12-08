# Java Runtime client example

This Java 21 application consumes the SDK from the workspace Maven repository. Run the PowerShell commands from the repository root.

```powershell
.\gradlew.bat :runtime_client_jvm:publish
.\gradlew.bat -p examples/runtime-client installDist
```

## Batch Checks on local Preview

Start Preview in one terminal using the [local prerequisites](../../doc/guide/quick-start.md). Keep it running while you inspect the Task.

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
& $example fund 1001 $fundId 3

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

Read the import receipt and quote before approving. With the shipped Preview seed, these three inputs produce one Item and cost three credits.

```powershell
$items = Read-Host 'itemCount from the import receipt'
$seeds = Read-Host 'seedCount from the quote'
$amount = Read-Host 'amount from the quote'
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

**Terminal 1.** From the repository root, create an isolated local work directory and grant the existing operator `1001` access to `scenario-workers` in a private copy of the development seed. The launcher passes the selected YAML to the Server. The commands use Redis database 15, localhost ports 19480/19483 for the Server/Adapter and 18086 for the Lab.

```powershell
$scope = 'test_sdk_md5_' + [guid]::NewGuid().ToString('N')
$work = (New-Item -ItemType Directory -Force "build/$scope").FullName
@'
from pathlib import Path
import json, sys, yaml
work = Path(sys.argv[1])
users = json.loads(Path("server_jvm/src/main/resources/users/development-directory.json").read_text(encoding="utf-8"))
operator = next(user for user in users["users"] if user["userId"] == "1001")
operator["projectIds"].append("scenario-workers")
seed = work / "users.json"
seed.write_text(json.dumps(users), encoding="utf-8")
config = yaml.safe_load(Path("integrations/worker_proof_support/platform-runtime.yaml").read_text(encoding="utf-8"))
config["xa"]["mass"]["users"] = {"seed": seed.as_uri()}
(work / "runtime.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
'@ | python - $work
if ($LASTEXITCODE -ne 0) { throw 'Local fixture setup failed' }
python run_local_runtime.py --profile default --runtime-config "$work/runtime.yaml" --work-dir $work `
  --java-config worker_simulator_jvm/config/lab.json --java-count scenario-phone-number-workers=0 `
  --java-count scenario-string-utils-workers=4 --server-port 19480 --adapter-port 19483 `
  --redis-url redis://127.0.0.1:6379/15 --redis-scope $scope
```

**Terminal 2.** Once the launcher prints `Ready`, open another PowerShell at the repository root. The administrator prepares the operator's channel, then the operator calls it.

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

Stop the launcher in **terminal 1** with Ctrl+C. After it exits, run the following in that same terminal to clean the example's explicit Redis scope.

```powershell
python .github/scripts/cleanup_redis_test_scope.py --redis-url redis://127.0.0.1:6379/15 --scope $scope
```

For another deployment, use its Runtime origin, issued access keys, existing Project/Group coordinates and authorized owner ID. If the operator already has a prepared Any channel, pass its Task ID directly to `call`.
