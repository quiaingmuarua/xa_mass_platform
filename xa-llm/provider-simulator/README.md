# XA LLM Provider Simulator

Run synthetic Anthropic Messages and Seedance endpoints with a [local console](http://127.0.0.1:18090/)
from the repository root with Python 3.10 or later. Only the standard library
is needed. No Runtime, Redis, model, real credential or package installation
is required.

```sh
python xa-llm/provider-simulator/run.py
```

Use the printed IPv4 origin. The server only binds to 127.0.0.1. A busy
port fails startup. Use `--port 0 --status-file /path/to/new-status.json`
to allocate a port and atomically publish `port` and `baseUrl` in an existing
directory. Use a fresh file per launch. GET `/health` checks liveness.
Ctrl+C closes pending connections. All state is in memory.

## Try a request

```sh
base=http://127.0.0.1:18090
curl -sS -H 'Authorization: Bearer sk-fake-pro-a' "$base/v1/models"
curl -sS -H 'x-api-key: sk-fake-pro-a' "$base/v1/usage"
curl -NsS -H 'x-api-key: sk-fake-pro-a' -H 'Content-Type: application/json' \
  -d '{"model":"fake-flash","messages":[{"role":"user","content":"Hello"}],"max_tokens":64,"stream":true}' \
  "$base/v1/messages"
```

For a separate client with the [acceptance SDK](../acceptance/requirements-sdk.txt)
installed, use the origin without a trailing `/v1`. Disable retries when
measuring the number of executions.

```python
from anthropic import Anthropic

options = dict(model="fake-flash", max_tokens=64,
               messages=[{"role": "user", "content": "Hello"}])
with Anthropic(base_url="http://127.0.0.1:18090",
               api_key="sk-fake-pro-a", max_retries=0) as client:
    print([m.id for m in client.models.list()])
    print(client.messages.create(**options).content[0].text)
    with client.messages.stream(**options) as stream:
        print("".join(stream.text_stream))
        print(stream.get_final_message().usage)
```

Both header forms identify the same account. Missing, unknown or conflicting
credentials fail with 401. Only use the following **public test keys**.

| Key | Starting limits | Models |
| --- | --- | --- |
| `sk-fake-unlimited` | None | All |
| `sk-fake-pro-a`, `sk-fake-pro-b` | Each has 100 per 5h and 500 per week | All |
| `sk-fake-max` | 500 per 5h and 3,000 per week | All |
| `sk-fake-free` | 20 per day | Flash only |
| `sk-fake-balance` | 100 units, reference 100 | All |
| `sk-fake-exhausted` | 0 of 100 left per 5h, 500 per week | All |
| `sk-fake-invalid` | Always returns 401 | None |

| Model | First text delay | Interval | Default chunks | Units per turn |
| --- | ---: | ---: | ---: | ---: |
| `fake-flash` | 100 ms | 30 ms | 12 | 1 |
| `fake-pro` | 500 ms | 60 ms | 24 | 3 |
| `fake-reasoning` | 2 s | 100 ms | 32 | 5 |

Model access and quota are independent. A denied model returns 403.
All callers sharing a key debit the same limits. Each accepted turn checks
every applicable limit and deducts once under the same lock. Insufficient
units return 429 without a partial debit. The server waits and writes
outside the lock. It never contacts another provider.

## Seedance video

Use the **same process** with the Ark Python SDK. Install the optional
[client dependency](../acceptance/requirements-video.txt) for this example.
The simulator itself still uses only the standard library.

~~~python
from time import sleep
from volcenginesdkarkruntime import Ark

with Ark(base_url="http://127.0.0.1:18090/api/v3", api_key="sk-fake-pro-a") as sdk:
    tasks = sdk.content_generation.tasks
    job = tasks.create(model="fake-seedance", content=[{"type": "text", "text": "Demo"}])
    for _ in range(12):
        item = tasks.get(task_id=job.id)
        if item.status == "succeeded":
            print(item.content.video_url)
            break
        if item.status not in ("queued", "running"):
            raise RuntimeError(item.status)
        sleep(1)
~~~

POST and GET `/api/v3/contents/generations/tasks` create and list account-owned
tasks. GET and DELETE the same path plus `/{id}` to inspect or cancel a queued
task, or remove a terminal result. Running tasks cannot be deleted. Repeated
`filter.task_ids` select a batch. Free, exhausted and invalid test accounts
have no video access. Only use the fake credentials on loopback.

The CheAPI mount at `/doubao/api/v3/contents/generations/tasks` accepts
the same native POST and individual GET. List and DELETE return 405.
The main site's task IDs are isolated from the standard Ark mount.
Only `doubao-seedance-2-5-260628` on this path accepts `draft=true` and
explicit `resolution="480p"` together. Its receipt includes the draft flag.
The simulator rejects `draft_task` conversion requests.
Eligible accounts see the video models on Bearer `GET /v1/models`.
An Anthropic version or `x-api-key` keeps the Messages-only catalog.
Synthetic media does not establish actual supplier output quality or billing.

In the **Seedance 视频** panel choose an account, change the simulated outcome
or create a sample. Normal tasks are queued for two seconds and running
until six seconds on the existing experiment clock. The simulator projects
state on read with no active Worker or timer per video. Terminal results
are stable. Success returns synthetic usage and a fixed silent `/demo.mp4`.
Only safe options are retained, never prompts or media. The current process
keeps up to 4,096 tasks, reclaiming old terminal records first. Experiment
reset clears them. The panel reports the latest matching task among the last
20 submitted. Chat quotas and counters remain separate.

The [gateway proof](../acceptance/README.md#seedance-video) runs this same
task implementation behind isolated TLS with extra transport faults. Do
not point managed production supply at loopback or relax its HTTPS policy.

## Protocol and controls

POST `/v1/messages` accepts UTF-8 JSON with a Content-Length up to 2 MiB,
a known model, positive integer `max_tokens`, and a history ending in a user
message. Supply strings or text blocks. Replies contain fixed synthetic
text with a per-turn ID. Input tokens approximate request bytes divided by
four, rounded up. Each generated unit counts as one output token. Shorter
`max_tokens` truncates the reply without changing its charge.

With `stream: true` each SSE event is flushed. Metadata can arrive before
the first text. Successful streams end with the block stop, a cumulative
usage delta and `message_stop`. To exercise tools, enable the account's
tool option and declare `fake_lookup` with an object input schema. Return
the assistant's `tool_use` block in history and a user `tool_result` with
the matching `tool_use_id`. The next answer is text. Both requests cost
one model turn each. No supplied tool or code runs.

Open the console to copy a key, change an account, send a test request or
inspect the last 500 completions. Counters last until experiment reset.
Records contain timing, IDs, units and simulated token counts. They omit
request bodies, auth headers, tool arguments and response text. Refresh
runs every two seconds while visible. The control surface trusts other
local processes. Do not expose it through a tunnel or proxy.

GET `/control/state` is read-only. For writes, POST JSON with the exact
local Origin and Host. Use the account suffix such as `pro-a`.

| Path under `/control/` | Body fields and effect |
| --- | --- |
| `video` | account, mode (normal, queued, running, succeeded, failed, expired) |
| `window` | `account`, `window` (5h, 1d, 7d), integer `remaining` |
| `balance`, `recharge` | `account`, integer `amount` to set or add |
| `restore`, `defaults` | `account` to refill limits or restore its preset and behavior. Counters survive both. |
| `behavior` | `account` and selected overrides for `firstMs`, `intervalMs` (0–120000), `chunks` (1–256), `tool`, `fault`, `once`. Null timing fields restore model defaults. |
| `advance` | Positive integer `hours` for all accounts |
| `reset` | Empty object resets all clocks, accounts and observations. Active executions return 409. |

The simulator allows 64 executions plus 12 additional HTTP handlers.
A full execution budget rejects new turns with 503 before charging.
Execution waits are bounded to 180 real seconds. A request retains its
admitted behavior even if the account is edited during delivery.

| Fault | Observable result | Charged |
| --- | --- | --- |
| `unauthorized`, `rate_limit`, `before_error` | 401, 429, 503 | No |
| `after_error` | Same 503 body as before_error | Yes |
| `disconnect`, `timeout` | Drop or wait before the response | Yes |
| `missing_final_usage` | Keep the streamed content and normal stop, omit the final output count | Yes |
| `cache_read` | Report seven cache read tokens in the response or stream start | Yes |
| `stream_drop`, `stream_error` | Stop after one delta, silently or with a native error | Yes |
| `normal` | Disable fault injection | On admission |

A one-shot fault is claimed atomically on an eligible request. JSON
leaves stream faults armed. Aborts never refund a debit. Inspect the
simulator's execution record separately from the observed HTTP outcome.

## Clock and usage

The 5h, 24h and 168h windows start at launch or experiment reset. They
roll over on access using elapsed monotonic time plus manual advances.
The UTC observation remains real. Project each reset onto that observation
by adding the simulated time left. Reading repeatedly leaves the reset
instant stable while the wall clock runs normally. Advancing by five hours
renews the short window while an exhausted weekly limit can still deny a
request. It cannot accelerate HTTP delivery, policy polling or Worker cooldown.

A sample GET `/v1/usage` after a one-unit request follows.

```json
{
  "observedAt":"2026-01-01T00:00:01Z",
  "mode":"quota_limited",
  "rate_limits":[
    {"window":"5h","limit":100,"used":1,"remaining":99,"window_start":"2026-01-01T00:00:00Z","reset_at":"2026-01-01T05:00:00Z"},
    {"window":"7d","limit":500,"used":1,"remaining":499,"window_start":"2026-01-01T00:00:00Z","reset_at":"2026-01-08T00:00:00Z"}
  ]
}
```

The balance account returns `mode=balance`, `balance`, `remaining`,
`reference` and `observedAt`. Unlimited returns `mode=unlimited` and
the observation time.

## Local XA LLM supply

The [Operator Journey](../acceptance/README.md#operator-journey) starts a
fresh instance for the packaged workspace. In a private network namespace
its TLS endpoint forwards only Messages to the local simulator. Use the
journey's temporary HTTPS address for managed accounts. Keep the control
API and quota exporter on loopback. Production origin checks still apply.
Do not point the lab at a running preview, public gateway or real account.

For the standalone simulation, run the simulator and an
[independent Host](../worker-host/packaging/chat_host_assets/README.md) on
the same machine. Register the three canonical models and a Host-addressed
channel with the exact mapping and authentication below. This example assumes
`metered` revision 1. Use the actual approved ID and revision for your lab.
Follow the [quota requirements](../deployment/README.md#quota-driven-supply).
Keep both synthetic key files beside the Host configuration.

```sh
printf '%s\n' sk-fake-pro-a > pro-a.key
printf '%s\n' sk-fake-pro-b > pro-b.key
```

```json
{
  "hostKey":"simulator-host",
  "requireQualifiedChannels":true,
  "apiProviders":{
    "fake":{
      "definitionId":"metered", "definitionRevision":1, "addressMode":"host",
      "endpoint":"http://127.0.0.1:18090/v1/messages",
      "authentication":"bearer",
      "modelMapping":{"fake-flash":"fake-flash","fake-pro":"fake-pro","fake-reasoning":"fake-reasoning"}
    }
  },
  "providers":{
    "pro-a":{"apiProvider":"fake","apiKeyFile":"pro-a.key","maxParallel":8,"models":["fake-flash","fake-pro","fake-reasoning"]},
    "pro-b":{"apiProvider":"fake","apiKeyFile":"pro-b.key","maxParallel":4,"models":["fake-pro"]}
  }
}
```

Merge these fields into the independent Host's `worker.json`. Keep the
`runtimeApiBaseUrl`, `providerAccessKeyFile` and `statusFile` from its configured
example. Review and approve the Host's channel under the registered supplier
identity before testing. The supplier key authenticates to the Runtime.
The synthetic keys go only to the loopback endpoint. Keep managed HTTPS
restrictions unchanged.

From the repository root, with the key files next to the sample, start an
independent [exporter](../acceptance/export_simulator_quota.py).

```sh
python xa-llm/acceptance/export_simulator_quota.py --base-url http://127.0.0.1:18090 \
  --key-file pro-a.key --host-key simulator-host --provider-id pro-a \
  --output build/simulator/pro-a.json --interval 1
```

Omit `--interval` to run once. Only limited synthetic accounts on the
literal loopback origin are supported. A successful read atomically
replaces a schema-1 snapshot, mapping 1d and 7d to daily and weekly.
A failed read leaves the previous timestamps unchanged. Bind the file on
the Runtime machine as described in [deployment](../deployment/README.md#quota-driven-supply).
Start at 100%, then set Pro A to 20%, 5% and zero. Compare 8, 4, 2 and 0
eligible Workers on Flash. A session initially using A on Pro can borrow B.
Advance five hours and let existing cooldowns expire in real time.
See the [two-Host proof](../acceptance/README.md#provider-simulator) for
an automated run with two separate registrations.

## Magpie integration

For a same-machine custom Anthropic provider try the printed origin,
`sk-fake-pro-a` and balance URL `http://127.0.0.1:18090/v1/usage`.
Use a second entry with the B key if needed. Window names and fields
follow the [Sub2API reader](https://github.com/yetone/magpie/blob/main/internal/provider/sub2api_usage.go).
Units are fictional even if displayed as USD. A container with its own
network namespace cannot reach this origin. The [isolated Magpie lab](../acceptance/README.md#magpie-subscription-lab)
uses a real CLI with restricted test credentials and local refresh. It
configures Pro A and B and Free with the usage URL, plus a wallet with
the same URL and `balance.path=balance`. The latter is display-only.
It does not verify real supplier accounts or a public deployment.

Run the standalone regression suite with
`python -B -m unittest discover -s xa-llm/provider-simulator/tests`.
This development tool is outside the release assets.
