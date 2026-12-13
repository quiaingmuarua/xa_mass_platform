# XA LLM · Model resource scheduling

XA LLM lets a caller request a model, use a matching Worker and see which
resource actually executed the turn and how its stream ended. Chat is the first
application interface. Two fixed Qwen3 Providers make shared capacity, model
matching and cancellation observable. The same application serves as a reference
workload for XA Mass and exposes a [native Messages Gateway](#native-messages-gateway). See the
[application change contract](AGENTS.md) for ownership and fault triage.

## Start here

To use an existing Chat-enabled Runtime, install the [Python client and CLI](client/README.md)
from this directory with `python -m pip install ./client`. Set `XA_MASS_BASE_URL` and
`XA_MASS_API_KEY` for a caller with `chat.use` and access to the `chat` Project.
Use `xa-llm models` and `xa-llm infer --prompt "你好" --trace`. Only the Runtime address
and consumer key are needed. Chat in the Console remains the interactive debugger.

To supply model resources, use Java 21 and `java -jar llm-worker.jar --config worker.json`.
The [Host setup](#standalone-worker-host) describes the Worker gateway address, private
Provider key and local inference endpoints. It requires no Consumer key.

| To change | Source |
| --- | --- |
| Python application calls, command line, SSE and receipt validation | [client](client/README.md) |
| Turn API, catalog, model selection and stream sessions | [chat-api](chat-api/src/main/java/com/xa/mass/shortsse/ChatController.java) |
| JVM Host, replica lifecycle and model calls | [worker-host](worker-host/src/main/java/com/xa/mass/worker/javase/ChatWorkerHost.java), [Host packaging](worker-host/packaging/chat_host_release.py) |
| Workspace, resource and scheduling views, read-only configuration | [web](web/src/LlmWorkspace.vue) |
| Conversations and the turn inspector | [Chat](web/src/chat/ChatPage.vue) |
| Pinned Qwen3 images, Compose and the controlled Fake | [providers](providers/compose.yaml) |
| HTTP/SSE verification, diagnostics and dated receipts | [acceptance](acceptance/README.md), [v4.21 staging baseline and pending issues](acceptance/README.md#public-deployment-evidence) |

The application owns its [Java 21 Host build](worker-host/build.gradle). In the platform checkout
`:scenarios:chat-jvm` builds the API and delegates `chatWorkerJar` to that same Host recipe
using the source Java SDK. The Console builds the UI with its existing pnpm installation. Boot enables Chat,
Matching supplies candidates, Pacer schedules and Kernel claims the execution.
Distribution packages the Preview and the release artifacts.

## Deploy on two machines

Follow [the shared Runtime and resource Host guide](deployment/README.md), also shipped
at `examples/xa-llm` in the standard Runtime ZIP. The platform runs the Chat API in its
existing JVM with Messages and Batch Checks. The Web UI shares the Console login and
Project checks. The independent Host connects to the Server for Prepare and the Adapter
for WSS. Only the resource machine needs the model containers or the Host installation.
The Runtime can serve its application catalogs before that machine comes online.

## Run both real models locally

Start from this directory, including in a copy outside the platform checkout. Select a candidate
Worker SDK ZIP and its `candidate.json` from the same Candidate Distribution Archives producer.
Set `SDK_ZIP` and `CANDIDATE` to those paths. Use a candidate SDK with
`JavaWorker.createStreaming`, `WorkerStreamExecution.tryTrace` and `Snapshot.connectionState`.
The 4.21 SDK includes these additions. Verify the candidate by commit and archive digest.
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
python -m pip wheel --no-deps ./client -w build/dist
docker build --target qwen3-0.6b -t xa-mass/chat-provider:qwen3-0.6b providers
docker build --target qwen3-1.7b -t xa-mass/chat-provider:qwen3-1.7b providers
python run_consumer.py verify-host --work-dir build/consumer \
  --client-wheel build/dist/xa_llm-*.whl \
  --runtime-zip "$RUNTIME_ZIP" --candidate "$RUNTIME_CANDIDATE"
```

The runner uses private accounts, isolated Redis, the packaged ingress renderer and
the SDK's local TLS fixture. It observes the shared Console before connecting the
three replicas. The Python client uses management HTTPS. The Host uses the separate
Worker origin. For Preview regression replace the last line with
`--preview-zip "$PREVIEW_ZIP" --preview-receipt "$PREVIEW_RECEIPT"` from the
Candidate Preview Archive (`archive-verification.json`). Supply exactly one pair.

Read `build/consumer/reference/summary.json`. The `client` field records the Python versioned
wheel and SHA-256. The `sdk` and `runtime` (or `preview`) fields identify both
inputs independently. Under `turns`, each model has its own
`trace.worker_bound.workerId`, `outcome` and `providerPromptTokens`. Compare the ID to
`modelByWorkerId` and the JAR digest to `hostJarSha256`. A completed turn has verified
sequence, UTF-8 byte count and SHA-256. For an incomplete turn inspect its `reason` and trace.
`providerIdleGaps` contains each model's [short-turn interval checks](acceptance/README.md#provider-http-connections).
Compare the requested and measured waits with the bound Worker, Provider counter delta and terminal.
`stage` and `failure` locate a failed check; `realConcurrency.outcome` records whether
overlap was observed. The five-second window is an observation condition.
The [quick single-model run, controlled Fake and browser walkthrough](acceptance/README.md)
remain available.

## Native Messages Gateway

Enable the [deployment overlay](deployment/README.md#native-messages) and use the official
Anthropic Python SDK or Claude Code. The two keys on the Host stay separate from this
caller’s XA Mass Bearer key. The caller needs `chat.use` and Project `chat`.

```sh
export ANTHROPIC_BASE_URL=https://runtime.example.com/api/v1/llm
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL=claude-haiku-5-5
export ANTHROPIC_DEFAULT_HAIKU_MODEL="$ANTHROPIC_MODEL"
export ANTHROPIC_DEFAULT_SONNET_MODEL="$ANTHROPIC_MODEL"
export ANTHROPIC_DEFAULT_OPUS_MODEL="$ANTHROPIC_MODEL"
claude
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

Run in a clean client environment without other account keys. Clients append `/v1/messages`
to the base URL. A Messages request creates one Item on a separate service-owned Channel.
Each tool result starts a new request. Only the client runs local tools. The application
keeps system instructions, tool definitions, content blocks and generation options in the
original JSON. Only after verified binding does the Host receive it. Messages uses the
existing streaming Handler and receipt even for a single JSON reply. The first ordered
fragment carries HTTP status and optional request ID. Subsequent fragments carry UTF-8.
The writer verifies the receipt before sending JSON or the final SSE message_stop.
Upstream HTTP errors retain their status with a sanitized error. A broken committed stream
ends with a Messages error when writable. No automatic retries or fallback are made by XA LLM.

The input limit is 256 KiB. Each pending SSE record or JSON response is bounded to 1 Mi
UTF-16 code units in addition to the transport queue bounds. Use `X-XA-Message-Id` and
`X-XA-Worker-Id` to correlate a call with the verified route and receipt diagnostics.
The application waits up to five seconds to bind and then follows the Command deadline.
Failure before a binding does not imply the model ran. Retain the existing
[consumer disconnect contract](#data-path-and-execution).

## Interactive Preview

Open **Scenarios → XA LLM** at `/llm` after logging in to the [shared Scenario Preview](../distribution/server/PREVIEW.md).
Use **Chat** to exercise the selected model. The old `/chat` link opens this tab.
Preview starts one Java Host with independent Worker connections and defaults to a local fake HTTP model upstream with
per-Worker credentials. To use a separately started local Provider, pass `--chat-upstream-config` to
the [Preview launcher](../distribution/server/PREVIEW.md#console-chat). Both upstreams use the
same incremental HTTP protocol. Workers read credentials from private per-run files.
The base and Consumer configurations leave `xa.mass.scenarios.chat.enabled` off by default.

The [4.19 standalone Host installation](../distribution/server/RELEASE-4.19.md)
uses a trusted Basic Worker gateway. Provider access requires a Host built with the
new configuration option. Use the [current installer instructions](worker-host/packaging/chat_host_assets/README.md)
for a kit that includes it. A local or CI Host connected to staging can receive
staging turns. PR proofs use private Runtime instances.
The [4.18 co-located installation](../distribution/server/RELEASE-4.18.md)
covers maintenance of Workers and Providers installed alongside that Runtime.

## Console workspace

The Console supplies the signed-in caller. Access requires `chat.use` and Project
`chat`. The workspace owns its tabs. `/llm` opens **模型资源** and
`/llm?view=chat` opens **Chat**. Consumers see the catalog and can choose a
model for their next turn. Leaving Chat keeps the current stream, conversation
and draft within the signed-in browser tab. Per-turn diagnostics stay in Chat.
The Python client and Chat use the same catalog and turn API.

With additional `runtime.view` access, the workspace reads
`GET /api/v1/chat/configuration` and existing Runtime projections. This endpoint
returns the [declaration](chat-api/src/main/java/com/xa/mass/shortsse/ChatResources.java)
used by the channel and model selector. It does not create a Task, open a
channel, request a refill or expose Host credentials or upstream addresses.

| View | What a refresh establishes |
| --- | --- |
| 模型资源 | A bounded sample of up to 100 Workers from the declared Group. Reference mode groups by the actual `chat.model`. Unmapped declarations stay separate. Single mode uses the Group with no model filter. Adapter Network and Kernel Scheduling are separate observations. |
| 调度观测 · `?view=scheduling` | The selected model's query, target and refill count, matched to an observed Pool bucket by its dimensions. Ready, Deferred and Expired Pending describe candidates in this process. The request bounds both buckets and samples at 50. Multiple entries may name one Worker. |
| 配置观测 · `?view=configuration` | Read-only comparison of the declaration with the catalog, Project, Group, event, enabled Pool, query and required model dimension. Follow the links to inspect the platform bindings. |

A configured model with no connected Workers remains in the catalog. Check
the Group sample and connection timestamps first. If connections exist, check
model declarations and bindings before inspecting the Pool. The first turn
creates the RPC channel lazily. A missing bucket can therefore be normal.
Unavailable or missing observations remain unknown. Neither connection counts
nor refill targets establish free capacity. Confirm an actual dispatch in
the turn receipt and independent Provider evidence.

## Standalone Worker Host

Run `java -jar llm-worker.jar --config worker.json` on Java 21. Start from the
[two-Provider example](worker-host/worker.example.json). Keep its `providers` object,
choose a stable unique `hostKey` and configure one Runtime access mode.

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
Provider endpoints use `http://127.0.0.1:<port>/v1/chat/completions` on the Host machine.

Each Provider independently waits for its first healthy `/health` response. Set `awaitHealth` to
`false` for a caller-managed endpoint without that API. A later outage affects turns on that
Provider. Each replica uses the [standard Java streaming Worker](../transport/java-worker/README.md#streaming-worker).
Transient loss cancels the old attempt. The SDK reconnects to the prepared Endpoint without a
second Prepare. Explicit cooldown schedules a fresh start after the Runtime deadline. The Host
retries temporary Prepare failures within the default finite budget. Rejection or exhaustion
stops that replica. No second reconnect loop runs in the Host.
A Host process failure disconnects all its replicas.

The streaming SDK uses a 20-second WebSocket Ping interval. This protects idle
connections independently of the current five-second execution window.
See [connection liveness](acceptance/README.md#connection-liveness) for the
gateway experiment, its evidence and the limits of local connection state.

The [Chat Handler](worker-host/src/main/java/com/xa/mass/worker/javase/ChatStreamingHandler.java)
registers the current HTTP Call's cancel action and emits text from the Provider's SSE.
Replicas sharing a Provider use one HTTP client and separate one-shot calls. For the current
loopback endpoints, the client keeps zero idle connections. Each inference opens a fresh
connection so it cannot inherit a socket that expired between turns. An ambiguous submission
is never replayed. Cancelling one call leaves concurrent calls on the same client running. The SDK
owns the physical Worker connection, the execution deadline, sequence and receipt. The
four-argument launcher shares the same assembly. The application build checks the Host source
boundary and verifies that its JAR embeds the SDK and Handler without the old socket implementation.

Give each concurrently connected Host its own `hostKey` within the Runtime scope and Group.
Keep that key, Provider IDs and replica order across restarts. Registration keys default to
`<hostKey>/<providerId>/<ordinal>`, starting at one. Preview supplies its existing per-replica
`clientWorkerKeys` to preserve registered IDs. Runtime returns the ID and current endpoint at
every Prepare. The atomic `statusFile` records each key, model, ID and local connection state.
`socket_open` means the SDK locally accepted Identify on the open socket. `disconnected`
records observed physical loss. Verify admission and model properties independently on the Runtime.
Removing this file leaves identity intact.
File paths resolve relative to the configuration. Keep that directory private. `apiKeys` can be
one bearer string or one string per replica in order. Omit it to send no Provider Authorization
header. These model keys never authenticate Worker registration. Separate machines can
share a supply user with distinct Host keys. Use separate users for independent revocation.
Within a scope and Group, a Provider user's registration keys preserve IDs across restarts
and key rotation. Another user or a change from Basic to Provider uses a separate identity
namespace. No historical Worker records are rewritten.

## Conversations and turns

New conversations, messages and drafts live in the current tab's logged-in Console memory.
Switching conversations or visiting another Console page preserves their contents. Each turn
captures the selected model. Changing the selection applies to the next turn with the same
bounded conversation context. Refresh,
logout or closing the tab clears them. One turn may generate at a time in each conversation.
The next turn includes at most eight completed question/answer pairs followed by one user message.
The UTF-8 limits are 4 KiB per user message and 32 KiB for the combined text. An incomplete or
stopped answer stays visible and its pair is omitted from subsequent requests.

The caller must have `chat.use` and access to the `chat` Project. `GET /api/v1/chat/catalog`
reports availability, model IDs and the default model. The browser calls `POST /api/v1/chat/turns/{turnId}`
with a fresh turn UUID, an optional `model` from the catalog, and `messages` containing only
alternating user and assistant plain text. Omitting `model` uses the default. Invalid or unknown
model values receive HTTP 400 before admission. The browser renders successive
`data` events and accepts completion only after the Server has matched the final receipt.
`DELETE /api/v1/chat/turns/{turnId}` cancels an active turn for its original caller.
EOF and error events leave the answer incomplete.

## Data path and execution

The two-model workload uses the `chat-workers` Group and `chat-model-target` TargetPool. Workers
publish `chat.model` from their startup configuration through the verified Worker Properties
snapshot path. Chat uses one service-owned RPC Task with separate model refill targets and turns
the requested model into an exact `worker.chat.model` query. `alpha` and `beta` share the 0.6B
Provider. `gamma` serves 1.7B through a separate Provider. The single-model Preview profile
offers `preview-chat` and uses its existing service-owned RPC Task and `any` Pool.
Redis stores ordinary scheduling identities and a one-turn opaque reference. The Server reserves
bounded memory for the request, authorizes submission, and transfers the messages only to a
WebSocket Command copy after checking the admitted Task, Item, Worker and current physical route.
An expired or reconnected Worker cannot claim the same turn again. Stop and a detected
HTTP write failure release the live consumer and request upstream cancellation on
the original connection. A silent HTTP disconnect may only be detected on a later write.

Text deltas travel on the live connection. Before a terminal Worker Report enters the TASK evidence
lane, the Adapter checks the receipt's exact fields, digest and length against received
events. A data-free failure ends a live turn and follows the ordinary execution
failure path even if the reader has already left. The [verified Adapter route](../transport/netty-adapter/README.md#connection-protocol)
retains just the delivery correlation for that decision. Detached consumers cannot verify
new success receipts or accept additional output. Missing evidence leaves the original
hold to expire. Follow the [streaming SDK upgrade order](../transport/worker-delivery-contract/README.md#streaming-task)
before deploying this receiver. The verified Chat Group rejects unmatched TASK and
SERVER replies, including late replies with damaged correlation.
The Server compares the bound token, sequence, UTF-8 byte count and SHA256 before acknowledging the
complete response. Neither chat text nor the upstream credential is a Redis input, result, or log field.
The default dispatch lease is five seconds from scheduling. Gateway deployments can override it for the entire Group. Preview exercises bounded short
responses and explicit interruption through the [short SSE proof](../scenarios/short-sse-jvm/README.md).
An unavailable upstream ends the affected live turn. Automatic fallback is deferred until the
execution contract accounts for attempt fencing, output already delivered and upstream cleanup.

## Turn evidence

The turn POST emits bounded `trace` SSE events on the caller's stream. The `atMs` field measures
elapsed time from Server session preparation using one Server clock. The browser measures HTTP
arrival, the first visible data and total elapsed time from its own request start.

| Stage | Evidence | Additional fields |
| --- | --- | --- |
| `admitted` | Server registered the authorized turn before submission. The HTTP stream opens after submission succeeds. | |
| `worker_bound` | The Adapter matched the issued stream, Task Item and Worker on its current verified route. | `workerId` |
| `upstream_started` | The bound Worker began its HTTP attempt. | `workerId`, `provider` when configured |
| `upstream_response` | The Worker read upstream HTTP headers. | `workerId`, optional `provider`, numeric `status` |
| `worker_failure` | The Worker reported an allowlisted cause such as `http_status`, `connect_failed`, `upstream_eof` or `execution_deadline`. | `workerId`, optional `provider`, `cause` |

The last three stages arrive as `platform.worker.stream.trace` Reports on the original verified
connection with the original command correlation and stream token. The Adapter consumes them
locally, accepts only the bounded schema and one observation per stage, and can discard unusable
diagnostics. The HTTP projection omits internal tokens, upstream URLs, response bodies and credentials.
Trace frames share the single SSE writer. They have their own fixed slots and are outside the data
sequence and digest. The `complete` receipt or `error` is still the stream terminal. Missing
observations stay unknown, including the outcome of any Matching round before a route bound.

The Console keeps reading after Stop long enough to observe `cancelled` or a completion that won the
race. DELETE's `204` is a response to the stop request. The cancelled upstream and availability
for subsequent work have independent witnesses in the Provider proof.

## Verification

The frontend covers model selection, the logged-in conversation store and incremental response
handling. The [Chat Provider proof](../doc/testing/proof-registry.md#chat_provider) drives the
verified Preview and standard Runtime ZIP over HTTP/SSE with controlled matching and real inference. Its isolated
Redis command witness checks the synthetic input marker and test credentials. Use the
[development walkthrough](acceptance/README.md#browser-checks) for conversation
switching, cross-Worker continuation and Stop. The six deterministic transport and lifecycle cases
run in [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary).
