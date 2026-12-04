# Run the Java client against local Preview

This standalone Gradle build consumes `com.xa.mass:xa-mass-runtime-client` from the workspace Maven repository. Run these PowerShell commands at the XA Mass repository root.

```powershell
.\gradlew.bat :runtime_client_jvm:publish
.\gradlew.bat -p examples/runtime-client installDist
python run_local_runtime.py --profile preview
```

Use a second terminal for the example. The keys below belong to the built-in local Preview directory. Override the origin if Preview prints a different port. A fresh request ID identifies a fresh task or credit operation. Keep the original ID when checking an uncertain operation.

```powershell
$example = '.\examples\runtime-client\build\install\runtime-client-example\bin\runtime-client-example.bat'
$env:XA_EXAMPLE_RUNTIME = 'http://127.0.0.1:18500'
$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1000'
$runId = [guid]::NewGuid().ToString('N')
$fundId = [guid]::NewGuid().ToString('D')
& $example me
& $example fund 1001 $fundId 20
$rpcTask = ((& $example prepare-rpc 1001) -replace '^taskId=', '')
$rpcTask
```

This example uses Preview's `messages` Project, its `demo-sim` WorkerGroup and the string MD5 Handler. Operator 1001 has a grant for that Project. The administrator provisions the channel for that user. The example independently checks a successful Handler result against the input's UTF-8 digest.

```powershell
$env:XA_EXAMPLE_ACCESS_KEY = 'xak_dev_1001'
& $example me
& $example call $rpcTask "message-$runId" 'hello'
$task = ((& $example create "batch-$runId") -replace '^taskId=', '')
$task
```

Use the finite task ID returned by `create` for all remaining steps. This check groups seeds into Items. Read the import receipt and the quote before approving.

```powershell
$seedFile = '.\examples\runtime-client\build\seeds.txt'
[IO.File]::WriteAllText((Join-Path $PWD $seedFile), "hello`nworld`n你好`n")
& $example import $task $seedFile
& $example quote $task
$items = Read-Host 'Confirmed itemCount from the import receipt'
$seeds = Read-Host 'Confirmed seedCount from the quote'
$amount = Read-Host 'Confirmed amount from the quote'
$debitId = [guid]::NewGuid().ToString('D')
& $example approve $task $debitId $items $seeds $amount
& $example quote $task $debitId
& $example status $task
& $example export $task '.\examples\runtime-client\build\results.csv'
```

Export after `status` reports `terminal`. Keep Preview running to inspect the same task in the Batch Checks console. The [launcher guide](../../doc/guide/quick-start.md) describes scope lifetime and local prerequisites.
