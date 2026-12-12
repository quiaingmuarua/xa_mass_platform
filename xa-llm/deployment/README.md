# XA LLM on a shared XA Mass Runtime

Use two independently installed components. The platform runs one Server JVM with
the Console, Chat API and Worker Adapter. A separate machine runs the Java Host
and two loopback model containers. It connects directly to the platform Worker
origin for HTTPS Prepare and WSS. The model ports need no public ingress.

## Platform machine

Verify and extract the standard server Runtime ZIP. Use Java 21, Redis 7+ and
the packaged staging ingress instructions. Keep writable inputs and state
outside the extraction. The commands below run from the extracted Runtime root.

1. Follow `examples/consumer-business/README.md` to copy its three inputs into
   `/etc/xa-mass/business-inputs`, set the private users seed and absolute data
   paths, and supply the existing Messages and Batch Checks configuration.
   Keep the existing Redis scope, data paths and other groups on upgrades.
2. Copy the XA LLM overlay and add the Chat group to the group initializer.
   The overlay owns `scenarios.chat`, `chat-model-target`, the `chat-workers`
   target binding and the Provider group. Stop if your base already defines any of
   these with conflicting values. The public URI must point to the shared
   `runtime-websocket` Adapter on the same Worker origin as Prepare.
3. In the deployment JSON for `examples/staging-ingress`, keep `example-workers`
   and other trusted groups in `worker_groups`, and set `provider_group` to
   `chat-workers`. Keep the two sets disjoint. Set the external HTTPS names,
   ports, certificate, existing Basic password file and TLS settings for your
   environment. Render and validate the configuration with the packaged tool.
   If another group already uses Provider access, preserve it. For trusted
   Basic access remove the entire `worker-provider` section from the copied
   overlay and add `chat-workers` to the Basic list instead. Switching modes
   changes Worker identities. Never replace an active group's credential policy.

```sh
set -eu
runtime=$PWD
inputs=/etc/xa-mass/business-inputs
data=/var/lib/xa-mass
cp examples/xa-llm/runtime.yaml "$inputs/llm.yaml"
# Review the copy as above. Merge separate JSON objects without overwriting keys.
groups=$(python3 - "$inputs/worker-groups.json" examples/xa-llm/worker-groups.json <<'PY'
import json, sys
def unique(pairs):
    obj = {}
    for k, v in pairs:
        if k in obj:
            raise ValueError("Duplicate group or field " + k)
        obj[k] = v
    return obj
groups = {}
for name in sys.argv[1:]:
    with open(name, encoding="utf-8") as f:
        obj = json.load(f, object_pairs_hook=unique)
    if not isinstance(obj, dict) or groups.keys() & obj.keys():
        raise ValueError("Conflicting group files")
    groups.update(obj)
print(json.dumps(groups))
PY
)
jar=$(python3 -c 'import json; print(json.load(open("manifest.json"))["serverJar"])')
export XA_LLM_WORKER_WSS=wss://workers.example.com/api/v1/worker-delivery/websocket
export XA_MASS_REDIS_SCOPE=shared_business_example
java -jar "$runtime/$jar" --spring.profiles.active=consumer \
  --spring.config.additional-location="file:$inputs/runtime.yaml,file:$inputs/llm.yaml" \
  --spring.web.resources.static-locations="file:$runtime/frontend/dist/" \
  --xa.mass.worker-assembly.group-config-json="$groups" \
  --xa.mass.task-retention.database-path="$data/task-history.sqlite"
```

The sample uses the consumer ports 18182 and 18183. Supply the deployment's
Redis URL through `XA_MASS_REDIS_URL`. Run one Pacer per scope. The Runtime
starts even when the Host is offline. Sign in through the existing Console.
Give the consumer `chat.use` and Project `chat`. Grant the supply user
`workerProvider` without Project grants. Issue separate keys using XA Mass.
Use the Console origin for `/llm`, `/chat`, `/api/v1/me` and `/api/v1/chat/**`.
Open `/llm` for model resources. The [observation views](../README.md#console-workspace) additionally require `runtime.view`.
The configured model catalog alone cannot establish current capacity.

## Resource machine

Use a Host kit supporting Provider authentication and both matching image
archives with verified checksums. The published v4.19.0 kit supports Basic only.
From the unpacked kit on a Linux amd64 machine with Java 21, Python 3, systemd
and Docker Compose v2, set an environment-specific stable unique Host name.
Provide a private UTF-8 file containing the supply user's key.

```sh
sudo python3 install.py --assets ../assets --runtime https://workers.example.com \
  --host-key llm-host-01 --provider-access-key-file /secure/provider.key
```

For Basic deployments use `--gateway-credential-file /secure/gateway.json` instead.
For an independently managed Host use `java -jar llm-worker.jar --config worker.json`.
Keep model endpoint credentials on this machine. The Host owns its local
configuration, Qwen3 0.6B on 127.0.0.1:8080 with two slots and 1.7B on
127.0.0.1:8081 with one. It needs no Redis access or Runtime installation.

Match the three IDs in `/run/xa-mass-llm-worker/status.json` to the Runtime's
verified connections and model properties. Use `xa-llm infer --model qwen3-0.6b
--prompt "Hello" --trace` with the consumer key, then repeat for 1.7B.
Check the bound ID, stream terminal and the selected model's inference counters.
On restart keep the same user, Host key, provider IDs and replica order.
