# XA LLM Worker Host

Use Java 21. Download the versioned Host ZIP and its matching SHA-256 sidecar.
Run `sha256sum -c <zip-name>.sha256` next to the ZIP before extracting it.
No model image or build tools are required for a remote Messages provider.

1. Copy `worker.example.json` to `worker.json` in a private directory. Choose a
   stable Host key, the Runtime Worker HTTPS origin and a unique status path.
2. Place the XA Mass Provider access key in `credentials/runtime.key` and the
   upstream Messages key in `credentials/upstream.key`. Restrict both files
   to the service user. Paths are relative to the configuration file.
3. Set the full upstream endpoint ending in `/v1/messages`, choose `bearer` or
   `x-api-key`, and list the exact model IDs admitted by the Runtime. For a
   same-machine gateway use `http://127.0.0.1:3425/v1/messages` and omit
   `awaitHealth` unless the origin serves `/health`. Distribute the available
   concurrency across Providers. Each shares `maxParallel` slots across its models.
4. Check the file offline and start the Host.

```sh
java -jar llm-worker.jar --config worker.json --check
java -jar llm-worker.jar --config worker.json
```

The check validates local inputs only. Inspect the Runtime for verified connections,
model eligibility and execution receipts. Host and Provider labels in the Console
are declarations. Keep the same supply user, Host key, Provider IDs and replica
order to preserve registration coordinates across restarts.

Allow batched Worker Prepare and the configured WSS capacity at the Runtime
gateway. The Host prepares up to 100 replicas of a ready Provider at a time.
The local status file coalesces changes. Its `providers` section shows local
open sockets, active and peak HTTP calls, outcomes and upstream 429 counts.
Counters reset on process restart. Check the Runtime separately for successful
execution receipts and the origin for actual provider occupancy.

For persistent Linux operation adapt the [systemd unit](systemd/xa-mass-llm-worker.service)
to your unprivileged account and paths. Place the JAR under `/opt/xa-mass-llm-worker`,
use a private configuration under `/etc/xa-mass-llm-worker` and set `statusFile` to
`/run/xa-mass-llm-worker/status.json`. The optional [Qwen reference deployment](reference/README.md)
uses this same JAR and the separately downloaded model archives.
