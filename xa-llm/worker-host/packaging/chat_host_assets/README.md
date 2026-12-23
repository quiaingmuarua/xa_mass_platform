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
   the approved process. Obtain approval for the Provider account, Host,
   local channel, definition and fingerprint before starting the Host.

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

The supplied example uses an inline Provider and remains read-only. For
editable accounts put the destination, authentication and model mapping
in `apiProviders`. Each account references its channel by `apiProvider`
and uses the default replica identities with `apiKeyFile` or an explicitly
unauthenticated local channel. Inline `apiKeys` make the entire file read-only.

The extra Manager Worker remains available with all inference instances
stopped. Administrators can disable, drain and edit eligible existing
instances, then explicitly enable them. Changes to the model subset and
shared capacity replace the local file. Only the Host operator can add an
account, change its destination or replace credentials. Stop the Host
before manual changes. Preserve its latest revision and disabled accounts.
Restore the previous compatible file and JAR together to roll back.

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

An exported channel can additionally carry both `definitionId` and positive
`definitionRevision`. Upgrade the Host before introducing these fields.
Keep the complete local endpoint, explicit authentication and mapping in the
file. The Host validates this snapshot offline and never fetches definitions.
Two local channel names can reference the same definition at different ports.
For a linked channel each instance must have its own `apiKeyFile` with
`bearer` or `x-api-key`, including authenticated loopback HTTP. Explicit
`none` requires HTTP at `127.0.0.1:PORT/v1/messages` and forbids credentials.
Legacy unlinked channels retain their existing authentication rules.

For an update, confirm ID, prior revision, target and authentication locally.
Replace the entire modelMapping and only listed instance model arrays together
in a copy. Preserve keys, budgets and registration IDs. Check the whole copy,
drain, stop, install, restart and compare the new detailed summary. A fragment
cannot start a Host. Neither the reference nor an offline summary authenticates
a remote deployment.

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

Use stable actual IDs in `models` and on the left of `modelMapping`.
They may be registered before publication. The Gateway catalog controls
discovery, aliases and access independently of Host configuration.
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
