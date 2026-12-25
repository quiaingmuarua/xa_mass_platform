# Messages with the Android local channel

These are opt-in deployment examples, not automatically loaded Spring configuration.
`messages-runtime.yaml` and `worker-groups.json` are packaged from the XA Android
consumer's configuration sources. Consumer enables Messages and Batch Checks by
default; this Messages-only sample explicitly disables Batch Checks. The first enables the Messaging
Pool/query for `android-demo-workers`; the second registers its declared events.
Messages contributes its own Project. Registration does not install a Handler,
connect a Worker or prove that stock is available.

Copy the inputs outside the extraction before editing. Messages alone needs no Batch Checks seed.
Provision PostgreSQL 17 using `tools/POSTGRESQL.md` in the [Runtime package](../../DEPLOY.md#prepare-one-environment)
(packaged as `frontend/dist/docs/distribution/server/POSTGRESQL.html`).
Set the migrator connection variables and choose a stable deployment ID. Prepare
a private users seed with the required Project grants. For a **new, empty database
only**, run the following from the extracted Runtime root.

```powershell
$env:XA_MASS_REDIS_SCOPE = 'profile_android_messages'
python tools/xa_mass_db.py init 'D:/deploy/users.json'
if ($LASTEXITCODE -ne 0) { throw 'Database initialization failed' }
```

For startup and restart, use the same database URL, deployment ID and bound
Redis scope with the restricted `xa_mass_runtime` login and its own password file.
Supply the trusted root certificate for remote database connections.
Set `XA_MASS_REDIS_URL` for the existing Redis service.

```powershell
$runtime = (Resolve-Path '<extracted-runtime-directory>').Path
$inputs = (Resolve-Path '<copied-messages-input-directory>').Path
$yaml = ([System.Uri](Join-Path $inputs 'messages-runtime.yaml')).AbsoluteUri
$env:XA_MASS_GROUPS_JSON = Get-Content (Join-Path $inputs 'worker-groups.json') -Raw -Encoding utf8
$manifest = Get-Content -LiteralPath (Join-Path $runtime 'manifest.json') -Raw | ConvertFrom-Json
java -jar (Join-Path $runtime $manifest.serverJar) `
  --spring.profiles.active=consumer `
  "--spring.config.additional-location=$yaml" `
  '--xa.mass.worker-assembly.group-config-json=${XA_MASS_GROUPS_JSON}' `
  "--spring.web.resources.static-locations=$(([System.Uri](Join-Path $runtime 'frontend/dist/')).AbsoluteUri)" `
  --server.port=19182 `
  --xa.mass.worker-delivery.adapter.instances.runtime-websocket.listen-port=19183 `
  --xa.mass.worker-endpoints.endpoints.runtime-websocket.public-uri=ws://127.0.0.1:19183/api/v1/worker-delivery/websocket `
  --xa.mass.redis.scope=profile_android_messages
```

The source launcher uses the same two inputs and Runtime database settings.
Use `--redis-url` for the same service and `--redis-scope profile_android_messages`
with `run_local_runtime.py --profile consumer --runtime-config <absolute-yaml> --groups <absolute-json> --server-port 19182 --adapter-port 19183 --android-count 1`.
It starts the selected Android Lab App and restores touched ADB mappings on exit.

Build the Android Demo from the **same verified Runtime/SDK ZIP candidate**. No
Simulator server is used. The App publishes `messaging.enabled="true"`, `country=CN`
and a simulated sender phone, and installs `extension.worker.message.send`.
Open `/messages`, select **Android 本地消息演示**, import recipients, and explicitly
approve the finite Task. `SENT` means the App's local demo channel accepted the
message; it is not real SMS delivery.

In the Android Demo, **本地消息演示** opens the recent inbox. Opening a message
reports READ; the in-app reply and notification quick reply report REPLIED through
the original Worker run. Notifications require user permission and only the most
recent message gets a notification. Notification publication does not report DELIVERED.
Tasks finish without waiting for interaction. Original-run receipts remain
best-effort and cannot cross stop/start or process replacement.

Acceptance is process-local and bounded to 1,000 messages / ten minutes; optional
Reporter associations are limited to 256, and the inbox shows at most 100.
Reporter exhaustion does not prevent confirmed sending. A process restart loses
local acceptance/associations; retained Server results follow normal finite
retention. No cross-device or durable exactly-once claim is made.

The ordinary Messages page supplies bounded business previews. Complete terminal
success JSONL is available through the existing Runtime viewer / Task export API;
there is no separate Messages CSV format.
