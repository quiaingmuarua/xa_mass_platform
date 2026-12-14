# Optional dual Qwen reference deployment

Download the Host ZIP, the two matching Provider archives and their SHA-256
sidecars from the same Release onto the Worker machine. Check the sidecars
with `sha256sum -c *.sha256`, then unzip the Host alongside the archives.
The machine needs Java 21, Python 3, Docker Engine, Compose v2 and systemd.

From the extracted directory choose the mode configured for the target Worker
gateway. Before the first install, set the shell variable `CHAT_HOST_KEY`
to a stable name reserved for this Host in the target Runtime scope and Group.
Each additional machine or concurrent CI Host needs its own name. Reusing a
name with the same Provider IDs and replica numbers prepares the same Worker IDs.
If the machine's short hostname is already unique and stable there, you can
omit `--host-key` and use the installer's default.

## Provider user

For a dedicated deployment, the Runtime's `xa.mass.worker-provider.group-id` and
the gateway's `provider_group` must both be `chat-workers`. Remove that Group
from the Basic `worker_groups` list in this deployment. Only one Provider Group
is supported. Use a user with `workerProvider=true` and no Project grants.
Save its issued access key in a private UTF-8 text file with one key and an
optional final newline. Keep credentials outside the downloaded kit.

```sh
sudo python3 reference/install.py --runtime https://workers.example.com \
  --host-key "${CHAT_HOST_KEY:?Set a unique stable Host name}" \
  --provider-access-key-file /secure/provider.key
```

The installer writes `providerAccessKeyFile` in `worker.json` and stores the key
in `/etc/xa-mass-llm-worker/provider.key` with mode 0640, owned by root and the
service group. Run the same command after a key rotation. The service restarts
and prepares the same IDs with the replacement key for that user. A different
user has a different Worker namespace, even with identical registration keys.
Withdrawal affects new Prepare calls and physical connections.

## Trusted Basic Host

For existing trusted deployments use a private Basic JSON file containing
`keyId` and `secret`. The original v4.19.0 kit supports this command.

```sh
sudo python3 reference/install.py --runtime https://workers-staging.xamass.net \
  --host-key "${CHAT_HOST_KEY:?Set CHAT_HOST_KEY to a unique stable name for this Host}" \
  --gateway-credential-file /secure/gateway.json
```

## Inspect or upgrade

Before upgrading an existing installation, edit the private `worker.json`.
Change each Provider's old `"model": "id"` into `"models": ["id"]`. Keep
the Host key, Provider IDs, replica counts and credentials unchanged. Pair it
with the Runtime overlay that enables collection matching on `chat.models`.
The bundled Compose installation requires the two singleton Qwen model lists
in the example. For independent HTTPS origins use the JAR directly with
`--config worker.json`. A Provider shares `maxParallel` slots across all
its models. Adding models does not create extra slots.


Either command starts two loopback Providers and one systemd service on this machine.
The Host registers directly with the Runtime over HTTPS/WSS. Use
`systemctl status xa-mass-llm-worker` for the process and
`/run/xa-mass-llm-worker/status.json` for its three replica IDs.
In this kit the SDK reports `socket_open` after local Identify submission and `disconnected`
during automatic reconnect. Check the Runtime for verified connections and model eligibility.
On `rejected` check the gateway credential and Group. On `exhausted` check availability
and restart the service after the underlying fault is resolved. Preserve registration keys.
After downloading a later Release, run `sudo python3 reference/install.py` in its
extracted directory. The configuration and registration keys in
`/etc/xa-mass-llm-worker/worker.json` are preserved.
On repeat installation you can replace the existing credential in the same mode.
The two flags are mutually exclusive. Switching between Provider and Basic requires
a separate identity transition and does not reuse the old Worker IDs. Model API keys
are independent and never grant Worker access.
