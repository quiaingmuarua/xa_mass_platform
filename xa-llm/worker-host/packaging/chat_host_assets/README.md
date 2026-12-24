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
   `x-api-key`, and list the actual model IDs this instance can supply. For a
   same-machine gateway use `http://127.0.0.1:3425/v1/messages` and omit
   `awaitHealth` unless the origin serves `/health`. Distribute the available
   concurrency across Providers. Each shares `maxParallel` slots across its models.
4. Replace the example global definition ID, revision, authentication and
   exact model mapping with an administrator-reviewed reference. Use
   `addressMode: host` for a Host-selected endpoint. Keep
   `requireQualifiedChannels: true`. The application does not launch
   Basic or unbound files. Transfer only the channel review JSON through
   the approved process. Ask the administrator to approve the channel
   for this supply user, `hostKey`, local reference and fingerprint.
   Each Worker registers with the supply user's access key.

```sh
java -jar llm-worker.jar --config worker.json --check --channel-review
java -jar llm-worker.jar --config worker.json
```

The check validates local inputs only. Inspect the Runtime for verified connections,
model eligibility and execution receipts. Host and Provider labels in the Console
are declarations. Keep the same supply user, Host key, Provider IDs and replica
order to preserve registration coordinates across restarts.

## Optional remote management

Only opt in with a matching Runtime and ingress configured for both
`chat-workers` and `llm-host-managers` under Provider authentication. Back up
the private configuration, stop the Host and set
`"management": {"enabled": true, "revision": 1}` at the top level on first
activation. Keep the file and directory writable by the service user and
use a filesystem that supports atomic replacement. Check the file offline.

The extra Manager remains available while all inference instances are stopped.
Administrators can stop and drain an instance, resize shared capacity, then
enable it. Keep model subsets, usage type, endpoint, channel and mapping fixed.
Only the Host operator can rotate a key for the same resource, add a replacement
instance or retire an account. Stop the Host before manual changes. Preserve
the latest revision and disabled accounts. Restore compatible files and JAR
together on rollback.

## Offline declarations

```sh
java -jar llm-worker.jar --config worker.json --check --channel-review
java -jar llm-worker.jar --config worker.json --check --supply-summary > supply-summary.json
java -jar llm-worker.jar --config builtin.json --check --built-in
java -jar llm-worker.jar --config builtin.json --check --built-in --supply-summary
```

Use the JAR matching the target deployment. Both extra options require
`--check`. The check reads the actual local credential files. It starts no
Workers, health probes, network sessions or status writer. Boot still checks
its own project, group and target bindings. The ordinary remote check omits
upstream mappings. Only use redirected output after a successful exit.

The detailed JSON (schema version 1 for unlinked files, 2 with references) contains the Host key, deployment,
capture time, channel authentication modes and exact mappings, instance
subsets, usage types, budgets and credential presence. Inline instances carry
their authentication mode and use identity mappings. An unauthenticated
loopback route shows `none`. Private endpoints, key material, file names,
custom registration keys and user data remain local. Protect this administrative
file. Import only a remote summary, never a raw configuration. A summary is
unsigned and establishes neither current process state nor credential validity.

## Referencing global definitions

Each channel requires a global `definitionId` and positive `definitionRevision`.
Keep the complete local endpoint, explicit authentication and mapping in the
file. The Host validates this snapshot offline and never fetches definitions.
Two local channel names can reference the same definition at different ports.
For a linked channel each instance must have its own `apiKeyFile` with
`bearer` or `x-api-key`, including authenticated loopback HTTP. Explicit
`none` requires HTTP at `127.0.0.1:PORT/v1/messages` and forbids credentials.

Keep existing mappings when adding models to the global channel. Use a
new local reference with the new revision and a new instance to serve
them. Check the complete file offline and obtain separate approval for
the new reference. Existing instances keep their mappings and credentials.
A summary by itself cannot authenticate a remote deployment.

## Share a channel across credentials

Keep resources with different allowed uses on distinct actual IDs even when
the upstream names match. Before switching a candidate, run the offline check
on both files from the same private directory. Compare identity, model subsets,
mapping values, credential references and capacity. Keep the originals for
rollback. Never send the complete files or keys to the workbench.

The bundled example assumes the upstream accepts each actual ID
unchanged. For different spellings or a shared channel keep the Host
settings above and replace the `providers` section with both maps below.

```json
{
  "apiProviders": {
    "gateway": {
      "definitionId": "reviewed-gateway",
      "definitionRevision": 1,
      "endpoint": "https://provider.example.com/v1/messages",
      "authentication": "bearer",
      "modelMapping": {
        "claude-haiku-4.5": "copilot/claude-haiku-4.5",
        "gemini-3.1-flash-lite": "google/models/gemini-3.1-flash-lite"
      }
    }
  },
  "providers": {
    "account-01": {"apiProvider": "gateway", "models": ["claude-haiku-4.5", "gemini-3.1-flash-lite"],
      "apiKeyFile": "credentials/first.key", "maxParallel": 2, "usageType": "subscription"},
    "account-02": {"apiProvider": "gateway", "models": ["claude-haiku-4.5"],
      "apiKeyFile": "credentials/second.key", "maxParallel": 1, "usageType": "subscription"}
  }
}
```

Use registered actual IDs in `models` and on the left of `modelMapping`.
A channel can cover more models than this account supplies. The Gateway
checks the member's group and personal key separately from Worker capacity.
Declare each spelling explicitly, even when unchanged. Confirm the supplier
really offers that model and every eligible account can accept the same data
and workload. Keep each key with its instance. The Host rejects endpoint
and authentication overrides or inline key lists on a channel reference.
An offline check cannot validate the Runtime's catalog or supplier access.
The standalone JAR includes Jackson Core for token offsets. It uses the
same Messages implementation as built-in supply.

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
