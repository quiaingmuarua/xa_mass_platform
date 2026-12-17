# XA LLM · Model resource scheduling

XA LLM schedules model work across trusted resource providers. A caller requests
a model through [Anthropic Messages](#native-messages-gateway). An operator
declares supported models and shared parallel capacity on an independent
[Worker Host](#standalone-worker-host). XA Mass matches each request to an
eligible Worker and tracks execution. The [resource workspace](#console-workspace)
shows declared supply and scheduling observations. Its Playground is one client.

The application owns the catalog, model access and Provider integration while
sharing Boot and Console with XA Mass. The two fixed Qwen3 models give the
platform a reproducible [reference workload](#run-both-real-models-locally).
See the [application change contract](AGENTS.md) for ownership and fault triage.

[XA LLM Hourly](acceptance/README.md#quality-and-cost) reports verified task
outcomes, standardized cost per success, token-weighted cache reads and actual
Worker transitions. Read its JSON summary before interpreting the workflow status.
Use the [local streaming experiment](acceptance/capacity/README.md) to compare
execution capacity and resource cost under controlled generation times.
The [fixed-rate Nightly](acceptance/capacity/README.md#fixed-rate-challenge)
measures verified short streams on main at up to 1,000 planned arrivals/s.
Use the [manual source sweep](acceptance/capacity/README.md#scale-exploration)
to vary admission, resources and dispatch settings independently of the Nightly.

## Personal development session

Query `GET /api/v1/llm/catalog` using the XA Mass bearer token. The caller's
`models` list includes coding resources. Only `playgroundModels` are offered by the
browser. The two lists may differ. The inspection view shows the deployment
catalog and this caller's access, without exposing user lists. Use an authorized
Consumer token, never the Worker or inference provider credential.

For an isolated [Claude Code session](https://code.claude.com/docs/en/llm-gateway-connect)
start a fresh PowerShell child with an existing private `XA_MASS_API_KEY` environment
variable. Exit the child when done. Its changes do not affect the parent shell.
Use a trusted workspace. A token carries all rights of its XA Mass account.

```powershell
# In the new pwsh -NoProfile session
Remove-Item Env:ANTHROPIC_API_KEY, Env:CLAUDE_CODE_OAUTH_TOKEN -ErrorAction SilentlyContinue
$env:CLAUDE_CONFIG_DIR = Join-Path $HOME ".claude-xa-llm"
$env:ANTHROPIC_BASE_URL = "https://staging.xamass.net/api/v1/llm"
$env:ANTHROPIC_AUTH_TOKEN = $env:XA_MASS_API_KEY
$env:ANTHROPIC_MODEL = "claude-haiku-5-5"
$env:ANTHROPIC_DEFAULT_HAIKU_MODEL = $env:ANTHROPIC_MODEL
$env:ANTHROPIC_DEFAULT_SONNET_MODEL = $env:ANTHROPIC_MODEL
$env:ANTHROPIC_DEFAULT_OPUS_MODEL = $env:ANTHROPIC_MODEL
claude
exit
```

Keep the coding client's own User-Agent and stable Claude Code or OpenCode session
header. For ordinary SDK traffic use the same Base URL and bearer token with
`model="deepseek-flash"` in the [Messages example](#native-messages-gateway).
DeepSeek usage can be billed. The manual acceptance budget applies only to that
run. Qwen remains the default for the reference deployment.

## Start here

For a reproducible cross-Worker tool round trip or a real code repair with
released artifacts, start with the [isolated coding workload](acceptance/README.md#released-coding-workload).
The default path performs local verification only.

For inference use the [native Messages endpoint](#native-messages-gateway).
The Console Playground and the official Python SDK call the same endpoint.
Use a Consumer key with `chat.use`, access to Project `chat` and permission
for the requested model. Catalog membership alone does not establish live supply.

To supply model resources, use Java 21 and `java -jar llm-worker.jar --config worker.json`.
The [Host setup](#standalone-worker-host) describes the Worker gateway address, private
Provider key and local inference endpoints. It requires no Consumer key.

| To change | Source |
| --- | --- |
| SDK evidence and HTTP/SSE acceptance | [acceptance](acceptance/sdk_evidence.py) |
| Quality, cost and actual Worker transitions | [Evaluation report](acceptance/README.md#interpret-a-report) |
| Streaming throughput and resource cost | [Local capacity experiment](acceptance/capacity/README.md) |
| Messages API, catalog, model selection and stream sessions | [chat-api](chat-api/src/main/java/com/xa/mass/shortsse/MessagesController.java) |
| JVM Host, replica lifecycle and model calls | [worker-host](worker-host/src/main/java/com/xa/mass/worker/javase/ChatWorkerHost.java), [Host packaging](worker-host/packaging/chat_host_release.py) |
| Workspace, resource and scheduling views, read-only configuration | [web](web/src/LlmWorkspace.vue) |
| Conversations and Playground diagnostics | [Chat](web/src/chat/ChatPage.vue) |
| Pinned Qwen3 images, Compose and the controlled Fake | [providers](providers/compose.yaml) |
| HTTP/SSE verification, diagnostics and dated receipts | [acceptance](acceptance/README.md), [staging baselines and pending issues](acceptance/README.md#public-deployment-evidence) |

The application owns its [Java 21 Host build](worker-host/build.gradle). In the platform checkout
`:scenarios:chat-jvm` builds the API and delegates `chatWorkerJar` to that same Host recipe
using the source Java SDK. The Console builds the UI with its existing pnpm installation. Boot enables Chat,
Matching supplies candidates, Pacer schedules and Kernel claims the execution.
Distribution packages the Preview and the release artifacts.

## Deploy on two machines

Follow [the shared Runtime and resource Host guide](deployment/README.md), also shipped
at `examples/xa-llm` in the standard Runtime ZIP. The platform runs the Messages API in its
existing JVM with Messages and Batch Checks. The Web UI shares the Console login and
Project checks. The independent Host connects to the Server for Prepare and the Adapter
for WSS. Only the resource machine needs the model containers or the Host installation.
The Runtime can serve its application catalogs before that machine comes online.

## Run both real models locally

Start from this directory, including in a copy outside the platform checkout. Select a candidate
Worker SDK ZIP and its `candidate.json` from the same Candidate Distribution Archives producer.
Set `SDK_ZIP` and `CANDIDATE` to those paths. Use a candidate SDK with
`JavaWorkerManager.Builder.streamingReplica` and batched `CLIENT_KEY` preparation.
Verify the candidate by commit and archive digest.
Building takes Python 3.11+, Java 21, the Gradle
wrapper shipped in the selected SDK and ordinary third-party Maven dependencies.

```sh
python run_consumer.py build-host --sdk-zip "$SDK_ZIP" --candidate "$CANDIDATE" --work-dir build/consumer
```

This runs the Host tests. `build/consumer/host/llm-worker.jar` can be copied and run
with Java 21. `build/consumer/build-host.json` identifies the SDK commit and ZIP digest,
the three resolved XA Mass JARs, the gateway fixture and the built Host. No Android SDK,
platform checkout, Runtime, Redis or Docker is needed for this step.

For dispatch verification on Linux or WSL2, also install Docker, Nginx and OpenSSL.
Use Python 3.11+ with pip and venv. Set `RUNTIME_ZIP` to the standard Server archive
and `RUNTIME_CANDIDATE` to the matching distribution `candidate.json` (the same as
`CANDIDATE` when using one build). Production deployment inputs come from this ZIP.
Local development can choose a Runtime built at a different commit from the SDK.
Release Proof requires the same commit and original artifact producers.

```sh
python3 -m venv build/venv
. build/venv/bin/activate
python -m pip install 'redis>=5,<8' 'psutil>=6,<8' 'PyYAML==6.0.3'
python -m pip install -r acceptance/requirements-sdk.txt
docker build --target qwen3-0.6b -t xa-mass/chat-provider:qwen3-0.6b providers
docker build --target qwen3-1.7b -t xa-mass/chat-provider:qwen3-1.7b providers
python run_consumer.py verify-host --work-dir build/consumer \
  --runtime-zip "$RUNTIME_ZIP" --candidate "$RUNTIME_CANDIDATE"
```

The runner uses private accounts, isolated Redis, the packaged ingress renderer and
the SDK's local TLS fixture. It observes the shared Console before connecting the
three replicas. The official Anthropic SDK uses the Console HTTPS origin. The Host uses the separate
Worker origin. For Preview regression replace the last line with
`--preview-zip "$PREVIEW_ZIP" --preview-receipt "$PREVIEW_RECEIPT"` from the
Candidate Preview Archive (`archive-verification.json`). Supply exactly one pair.

Read `build/consumer/reference/summary.json`. Check `anthropicSdk`, `runtime`,
`hostJarSha256`, `modelByWorkerId` and `turns`. Per-model records carry the HTTP
response identity, timing, text digest and stop reason. The digest covers visible text
only. The Gateway verifies the separate internal receipt over its ordered data before
emitting message_stop. Compare model IDs to verified Worker properties and
`providerPromptTokens` deltas. A client close provides no final stream verdict.
The [quick single-model run, controlled Fake and browser walkthrough](acceptance/README.md)
remain available.

## Native Messages Gateway

Enable the [deployment overlay](deployment/README.md#native-messages) and use the official
Anthropic Python SDK or Claude Code. The two keys on the Host stay separate from this
caller’s XA Mass Bearer key. The caller needs `chat.use` and Project `chat`.

### Desktop gateway and discovery

In [Claude Desktop's Gateway setup](https://claude.com/docs/third-party/claude-desktop/gateway)
select Static API key, use the XA Mass Consumer key with Bearer authentication,
and enter the HTTPS application base URL ending in `/api/v1/llm`. Enable discovery
and leave the manual model list empty. Test connection can make a billable one-token
inference. Apply and restart, then check the selected model before sending data.
Desktop filters IDs it does not recognize. [Windows 19.28495.1](acceptance/observations/2026-12-16-desktop.md)
showed Sonnet 5 even with a different display name. Name the profile after
the actual model and make the route clear to every user before activation.

`GET /api/v1/llm/v1/models` and `client.models.list(limit=1000)` return authorized
declarations in order, with each model followed by its exact aliases. Coding-only
entries require the same eligible client headers as inference. No Worker or Task
is needed. Use `limit` (1–1000, default 20) and one of `before_id` or `after_id`.
The epoch denotes an unknown release date. This API does not claim availability.

An explicit example for **an isolated deployment serving DeepSeek Flash only**:

```yaml
xa:
  mass:
    scenarios:
      llm:
        enabled: true
        default-model: deepseek-flash
        models:
          - id: deepseek-flash
            allowed-user-ids: ["1000"]
            aliases: [claude-sonnet-5]
```

That route sends data to **DeepSeek Flash** and consumes its allowance even if
Desktop labels the selection Sonnet. Do not enable it without explaining the
actual destination, capabilities and price to users. Leave aliases unset for
ordinary deployments. Names are exact and unique across the catalog. No chains,
wildcards, separate grants or extra Worker declarations are allowed. Defaults
and Playground choices use the actual ID. See the model access table for aliases.

An alias replaces only the original top-level JSON `model` token before
private handoff. Both input sizes must fit admission. `X-XA-Requested-Model`
and `X-XA-Resolved-Model` identify mapped requests. The native upstream response
model is left intact. All names for a model share its admission, matching and
optional Provider preference. The gateway never retries a submitted call.
Client retries and auxiliary calls are independent requests.

### Standard SDK without session headers

Choose an admitted general-purpose model. The reference deployment offers
`qwen3-0.6b`. A coding-only model has separate client eligibility rules.

```sh
export ANTHROPIC_BASE_URL=https://runtime.example.com/api/v1/llm
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL=qwen3-0.6b
```

```python
import anthropic, os
client = anthropic.Anthropic(base_url=os.environ["ANTHROPIC_BASE_URL"],
                             auth_token=os.environ["ANTHROPIC_AUTH_TOKEN"], max_retries=0)
with client.messages.stream(model=os.environ["ANTHROPIC_MODEL"], max_tokens=256,
        messages=[{"role": "user", "content": "Review this Python function: def add(a,b): return a-b"}]) as stream:
    for text in stream.text_stream:
        print(text, end="", flush=True)
```

The SDK example needs no session header. Send the history on each turn, including
the assistant's original content blocks and correlated tool results. The upstream
decides whether a cacheable prefix can be reused. Use returned cache-read and
cache-creation usage as evidence. A stable session ID neither enables nor proves a hit.
For Claude Code with a coding-only model use the [separate launch example](#personal-development-session).

Run in a clean client environment without other account keys. Clients append `/v1/messages`
to the base URL. A Messages request creates one Item on the shared service-owned Channel.
Each tool result starts a new request. Only the client runs local tools. The application
keeps system instructions, tool definitions, content blocks and generation options in the
original JSON. Only after verified binding does the Host receive it. Messages uses the
existing streaming Handler and receipt even for a single JSON reply. The first ordered
fragment carries HTTP status and optional request ID. Subsequent fragments carry UTF-8.
The [Server Result probe](../server_jvm/README.md#managed-task-call) batches
consumption by Task, using write notices and periodic checks. The application
registers one observation per reserved session. Data, termination and Result
handoff wake just that session's writer. The single HTTP writer decodes and
verifies the receipt before sending JSON or the final SSE message_stop.
An uncertain Result take ends the observation. Closing the session stops
observation independently of Worker release.
Upstream HTTP errors retain their status with a sanitized error. A broken committed stream
ends with a Messages error when writable. No automatic retries or fallback are made by XA LLM.

### Messages input admission

Each Runtime shares two byte limits across JSON and SSE. Under `xa.mass.scenarios.llm`,
`max-request-bytes` defaults to 262144 and accepts 1 through 2097152.
`max-inflight-input-bytes` defaults to 16777216 and must cover one maximum request,
up to 268435456. The read-only Configuration shows both effective values.
Reserve a known length before reading, or charge each bounded chunk before retaining
it. Oversize requests return 413. Budget exhaustion returns 429 before Item
submission. Ownership follows private input through the one-shot verified route send
or earlier cleanup. Execution slots stay charged until the writer exits.
Budget UTF-8 entity bytes separately from heap, HTTP buffering and the escaped
Command. Nested JSON quoting can substantially amplify temporary allocations.

Each pending SSE record or JSON response is bounded to 1 Mi
UTF-16 code units in addition to the transport queue bounds. Use `X-XA-Message-Id` and
`X-XA-Worker-Id` to correlate a call with the verified route and receipt diagnostics.
The application waits up to five seconds to bind and then follows the Command deadline.
Failure before a binding does not imply the model ran. Retain the existing
[consumer disconnect contract](#data-path-and-execution).

## Interactive Preview

Follow [Preview launch](../distribution/server/PREVIEW.md#console-chat). A default
Preview uses a controlled Messages endpoint with the `preview-chat` model.
Use `--chat-upstream-config` or `--chat-reference-config` for one or two local servers.
The normal Runtime enables XA LLM via `xa.mass.scenarios.llm.enabled`. No Qwen
image is needed for a standalone HTTPS deployment.

## Console workspace

Open `/llm` from the application switcher or Scenarios. The model catalog
shows the Gateway Base URL, model IDs, exact aliases and client restrictions.
Select a model to open the Playground or its integration guide. The guide
uses credential placeholders and only offers eligible examples. The Console
and XA LLM share a build, sign-in and theme.

| Destination | Link | Additional reads |
| --- | --- | --- |
| Models | `/llm` | Catalog, plus configuration for observers |
| Integration guide | `/llm?view=guide&model=…` | Uses the authorized catalog |
| Playground | `/llm?view=chat` or `/chat` | Messages only on explicit send |
| Providers | `/llm?view=providers` | Configuration, Worker sample, network and scheduling |
| Scheduling | `/llm?view=scheduling` | Provider observations and candidate stock |
| Configuration | `/llm?view=configuration` | Configuration and platform bindings |

The last three destinations require `runtime.view`. Restricted links return
consumers to Models without management reads. Providers shows one row per
reported Host and Provider pair. Host filters and search reuse the same
sample of up to 100 Workers. A Worker contributes one channel even if it serves
multiple models. Missing coordinates, conflicting ordinals and inconsistent
capabilities remain visible. Refresh replaces the sample. Connection counts
cannot establish configured parallelism, spare capacity or upstream health.

Provider edit and delete views are interaction previews. They accept no secrets,
discard drafts on close and cannot change the Host. Model access and client
restrictions come from the application catalog and configuration independently
of the observed supply.
No observation creates the RPC Task. See [local preview](../frontend/README.md#xa-llm-workspace).

## Shared model capacity

Set `xa.mass.scenarios.llm.max-active-sessions` at startup (default 64, range
1–4,096). It limits reservations across all models and callers on one Runtime.
Both JSON and SSE hold a slot until the HTTP writer exits or a failed submission
releases it. At capacity the application rejects new calls with HTTP 429.
Check `maxActiveSessions` on the read-only Configuration page or through
`GET /api/v1/llm/configuration`. The setting leaves Worker count, per-Provider
parallelism, stream buffers and the RPC supply declaration unchanged.
The separate `candidate-count` (default 32, range 1–1,000) belongs to the shared
Channel declaration. Use a fresh test scope for changes to that declaration.

Use exact, case-sensitive IDs up to 128 characters. Each slash-separated segment
contains letters from the ASCII alphabet, digits, underscores, dots or hyphens.
Empty segments, `.` and `..` are invalid. The full ID (for example
`google/models/gemini-flash-lite-latest`) goes into the query and the original
Messages body. A different name reported by an upstream remains visible in the
Playground and does not establish model equivalence.

Each Provider declares a nonempty `models` array of up to 100 distinct model IDs.
Replace the old Host field `"model": "id"` with `"models": ["id"]` even for a
single model. Every replica advertises the same canonical JSON array string in
`chat.models`. The Host checks the actual request model before invoking the origin.
The Runtime overlay enables [TARGET collection matching](../worker_matching_jvm/README.md#target-collection-dimensions)
for the `model` dimension. Upgrade both configurations together.

For example, two Workers supporting A and B plus one supporting B and C give A
two eligible Workers, B three and C one. There are three slots in total. The shared empty-target refill maintains one inventory goal. No model has a reserved share.
Individual model rows can include the same Worker. Check the distinct sampled
Worker count and the truncation notices before interpreting stock.

Use one Provider for a shared budget. When splitting the same upstream across
Hosts or Providers, allocate parallelism explicitly. Change the model set and
restart the Host without changing registration coordinates. Within the existing
catalog, this requires no Runtime or Channel reconfiguration. The Host must
remain trusted with consumer input.

## Standalone Worker Host

Download only the versioned Host ZIP and checksum for a Java 21 machine with
an existing Messages origin. Follow the [kit instructions](worker-host/packaging/chat_host_assets/README.md)
and copy the [remote example](worker-host/packaging/chat_host_assets/worker.example.json)
to a private `worker.json`. Choose a stable unique `hostKey` and one Runtime access
mode. Keep the [two-Provider example](worker-host/worker.example.json) for the optional
Qwen deployment under `reference/`.

```sh
java -jar llm-worker.jar --config worker.json --check
java -jar llm-worker.jar --config worker.json
```

The offline check prints the Host key, authentication modes, Provider IDs, models
and slot counts. It reads local credential files without writing status or making
network calls. In the resource tab, switch to Host / Provider to inspect declared
source coordinates and individual Worker states. Missing coordinates stay unknown.
Duplicate coordinates are flagged and retain each distinct Worker ID.

| Mode in the status snapshot | Host configuration | Runtime |
| --- | --- | --- |
| `local` | Omit both credential fields | Loopback HTTP Preview |
| `basic` | `gatewayCredentialFile` points to the private Basic JSON | Trusted HTTPS Worker gateway |
| `provider` | `providerAccessKeyFile` points to a private UTF-8 text file with one XA Mass key, optionally ending in LF or CRLF | HTTPS Worker gateway with Provider admission |

For Provider mode set `runtimeApiBaseUrl` to the Worker origin (for example
`https://workers.example.com`) and `providerAccessKeyFile` to `./provider.key`.
An administrator grants the supply user `workerProvider=true` with no Project
grants and issues an access key. The consumer separately needs `chat.use` and
the `chat` Project. Example display names are `llm-provider` and `llm-consumer`
with valid user IDs `provider` and `consumer`.

In a dedicated Chat deployment set Runtime `xa.mass.worker-provider.group-id`
and ingress `provider_group` to `chat-workers`. Exclude that Group from the Basic
`worker_groups` list. This deployment supports a single Provider Group. Keep
other deployments' existing Group and credentials intact. See the
[Server admission contract](../server_jvm/README.md#external-worker-providers) and
[Worker ingress](../distribution/server/src/main/dist/examples/staging-ingress/README.md).
Both remote modes authenticate HTTPS Prepare and each same-origin WSS connection.
The Host reads the credential once at startup. Replace the file and restart after
rotating the key. Revocation applies to new requests and physical connections.

Each replica opens one
connection and admits one upstream attempt at a time. Set `maxParallel` to the number of slots
dedicated to the Provider. The local Compose helper reads these counts from the same file.
Host configuration uses the Java Simulator's maximum of 15,000 inventory entries as a guard
before expanding replica lists. The exercised reference topology contains three replicas.
Use a loopback `http://127.0.0.1:<port>/v1/messages` or configured HTTPS endpoint.
Uncredentialed HTTP is restricted to that loopback path. Remote models require
`apiKeyFile` and explicit `bearer` or `x-api-key` authentication.
Set `awaitHealth: true` to wait for a local Provider's initial health check.
The default is false. A later outage affects requests on that
Provider. One [Java Worker Manager](../transport/java-worker/README.md#replica-definitions)
per Host shares SDK resources. The Host prepares ready Providers independently in waves
of up to 100 stopped replicas. Allow both `workers:prepare-batch` and WSS at the Worker
gateway. Size its connection limits for actual replicas. Each replica has one physical
connection and an independent streaming slot.
Transient loss cancels the old attempt. The SDK reconnects to the prepared Endpoint without a
second Prepare. Explicit cooldown schedules a fresh start after the Runtime deadline. The Host
retries temporary Prepare failures within the default finite budget. Rejection or exhaustion
stops that replica. No second reconnect loop runs in the Host.
A Host process failure disconnects all its replicas.

The streaming SDK uses a 20-second WebSocket Ping interval. This protects idle
connections independently of the configured execution window.
See [connection liveness](acceptance/README.md#connection-liveness) for the
gateway experiment, its evidence and the limits of local connection state.

The [Chat Handler](worker-host/src/main/java/com/xa/mass/worker/javase/ChatStreamingHandler.java)
registers the current HTTP Call's cancel action and emits response metadata and the native Messages body.
Replicas sharing a Provider use one HTTP client and separate one-shot calls. For the current
loopback endpoints, the client keeps zero idle connections. Each inference opens a fresh
connection so it cannot inherit a socket that expired between turns. An ambiguous submission
is never replayed. Cancelling one call leaves concurrent calls on the same client running. The SDK
owns the physical Worker connection, the execution deadline, sequence and receipt. The
four-argument launcher uses the same Handler on a standalone Worker. The application build checks the Host source
boundary and verifies that its JAR embeds the SDK and Handler without the old socket implementation.

Give each concurrently connected Host its own `hostKey` within the Runtime scope and Group.
Keep that key, Provider IDs and replica order across restarts. Registration keys default to
`<hostKey>/<providerId>/<ordinal>`, starting at one. Preview supplies its existing per-replica
`clientWorkerKeys` to preserve registered IDs. Runtime returns the ID and current endpoint at
every Prepare. The atomic `statusFile` records each key, model list, ID and local connection state.
Changes coalesce at approximately one second intervals. Under `providers`, each Provider
reports `maxParallel`, `socketOpen` and local HTTP counters since process start.
`startedCalls` equals `activeCalls` plus `completedCalls`, `cancelledCalls` and
`failedCalls`. `peakActiveCalls` is the local high-water mark. `upstream429` counts
observed HTTP 429 responses separately. Completion means HTTP 200 read to the end.
Only Runtime can verify an execution receipt. Cancellation records a local observation
at Call exit and cannot establish when a remote supplier freed capacity.

`socket_open` means the SDK locally accepted Identify on the open socket. `disconnected`
records observed physical loss. Verify admission and model properties independently on the Runtime.
Removing this file leaves identity intact.
File paths resolve relative to the configuration. Keep that directory private. `apiKeys` can be
one bearer string or one string per replica in order. Omit it on unauthenticated loopback origins. These model keys never authenticate Worker registration. Separate machines can
share a supply user with distinct Host keys. Use separate users for independent revocation.
Within a scope and Group, a Provider user's registration keys preserve IDs across restarts
and key rotation. Another user or a change from Basic to Provider uses a separate identity
namespace. No historical Worker records are rewritten.

## Session Provider affinity

A Host manages one or more Providers. A Provider is identified by
`(hostKey, providerId)` within the trusted Group. Its Workers share one model
set and one concurrency budget. Sharing an upstream account across Hosts
does not merge Provider identity, quota or cache state. Each model request
is one independent TaskItem. While the client runs a tool or the user thinks,
the Session holds no Worker lease.

Every Messages call uses ready-stock weighting by default. A trusted deployment
can [enable affinity](deployment/README.md#resource-machine) for all admitted
models through its existing TARGET declaration. Verify equivalent usage, billing
and data access terms for each interchangeable supply. The application still
checks Project, user and coding-client restrictions first.

| Request | Choice among model-qualified candidates |
| --- | --- |
| No affinity or no session | Weighted draw without saving a preference (`independent`) |
| First request for a session and model | Random by ready candidate count (`initial`) |
| Preferred Provider has ready inventory | Any of its Workers (`reused`) |
| No ready preference | Weighted draw from remaining eligible stock in the same take (`borrowed`) |

[Matching](../worker_matching_jvm/README.md#target-item-ordering) weights eligible
buckets by ready entries and keeps FIFO within each. The model-only deployment
can group Workers from several Providers into one bucket. With the Provider
dimensions, two Providers with one and two ready entries have a 1:2 draw
ratio regardless of configured capacity. Bounded refill can hide supply.
Borrowing alone cannot establish upstream saturation.

Use the native Claude Code or OpenCode session header, or send an optional
`X-XA-Session-Id` with the SDK. Playground generates one per conversation.
The local header stays at Runtime and never satisfies coding-only admission.
The application keys affinity by caller, Project, client header, session and
requested model. Up to 4096 keyed digests including pending first calls are
held in access order in one Runtime. Idle expiry is 30 minutes. Eviction and
restart forget the preference. The first verified success with a native stop
reason flushed to the consumer wins. Concurrent later completions, temporary
borrowing, failed writes and detached writers cannot replace it.

`X-XA-Selection` describes the decision before the terminal receipt.
Callers with `runtime.view` also receive `X-XA-Provider` and, when applicable,
`X-XA-Preferred-Provider` in `percent-encoded-hostKey/providerId` form.
The Host supplies the same pair used for registration in the receipt-covered
metadata. These fields describe trusted declarations on a verified Worker
connection. They confer no access and prove no upstream cache savings.

## Conversations and turns

The Playground keeps per-login drafts and conversations in tab memory.
Each POST carries the model, explicit bounded completed history and the current question.
Stopping closes the reader and retains the visible prefix. Only completed pairs enter
subsequent history, even when the next request selects a different model.

## Data path and execution

One lazy service-owned RPC Channel (default `project-rpc-llm-inference`) uses exact
`worker.chat.model` queries in `chat-model-target`. The Group, Project, event and
Worker keys retain their existing identity. Each Item has a one-use opaque reference.
Only a verified physical route can receive the private input in its Command copy.
A detected reader departure requests cancellation. A silent disconnect may be
observed only on a later write. A Worker terminal still uses the ordinary Report path.
Transport evidence and consumer lifecycle follow the [streaming TASK contract](../transport/worker-delivery-contract/README.md#streaming-task).

## Turn evidence

Use the [Messages headers](#native-messages-gateway), response status, text timing,
usage and native stop reason. The application sets `X-XA-Message-Id` in the
admission callback before submission finishes. It supports correlation. To
establish execution, check the actual Worker binding, receipt and origin activity
where available. A complete stream still needs an independent task verdict.
No prompt, response text or Key belongs in Redis or proof summaries.

## Verification

The frontend covers model selection, the logged-in conversation store and incremental response
handling. The [Chat Provider proof](../doc/testing/proof-registry.md#chat_provider) drives the
verified Preview and standard Runtime ZIP over HTTP/SSE with controlled matching and real inference. Its isolated
Redis command witness checks the synthetic input marker and test credentials. Use the
[development walkthrough](acceptance/README.md#browser-checks) for conversation
switching, cross-Worker continuation and Stop. The six deterministic transport and lifecycle cases
run in [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary).
