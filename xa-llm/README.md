# XA LLM · Chat Reference Workload

Chat exercises XA Mass Matching, scheduling, streaming and cancellation against fixed Qwen3 0.6B
and 1.7B workloads. The execution evidence gives a future independent LLM Gateway a reference for
resource selection, stream finality and Stop. Gateway API and routing policy belong to that project.

## Start here

| To change | Source |
| --- | --- |
| Turn API, catalog, model selection and stream sessions | [chat-api](chat-api/src/main/java/com/xa/mass/shortsse/ChatController.java) |
| JVM Host, replica lifecycle and model calls | [worker-host](worker-host/src/main/java/com/xa/mass/worker/javase/ChatWorkerHost.java), [Host packaging](worker-host/packaging/chat_host_release.py) |
| Console Chat, conversations and the turn inspector | [web](web/src/ChatPage.vue) |
| Pinned Qwen3 images, Compose and the controlled Fake | [providers](providers/compose.yaml) |
| HTTP/SSE verification, diagnostics and dated receipts | [acceptance](acceptance/README.md), [public Worker observation](acceptance/observations/2026-12-11-staging.json) |

Both Java source trees still belong to the root Gradle project `:scenarios:chat-jvm`.
The Console builds the UI with its existing pnpm installation. Boot enables Chat,
Matching supplies candidates, Pacer schedules and Kernel claims the execution.
Distribution packages the Preview and the release artifacts.

## Run both real models locally

From this directory on Linux or WSL2, use Java 21 (including `keytool`), Python 3.11+,
Docker, Nginx and OpenSSL. To build a Preview in this checkout, also use the
[repository's frontend toolchain](../frontend/README.md). These commands start an
isolated Runtime and a separate candidate Host with three Workers. They need no
staging address or credential. Only the runner's own containers participate in
the Provider outage check.

```sh
mkdir -p build
python3 -m venv build/venv
. build/venv/bin/activate
python -m pip install -r ../distribution/server/requirements-preview.txt
../gradlew -p .. :distribution:server:verifyPreviewArchive

archive="../distribution/server/build/distributions/xa-mass-scenario-preview-0.1.0-preview.zip"
receipt="../distribution/server/build/preview/archive-verification.json"
work=$(mktemp -d "$PWD/build/candidate.XXXXXX")
python acceptance/candidate_host.py --archive "$archive" --receipt "$receipt" --output "$work/host"
python -m zipfile -e "$archive" "$work/preview"
preview="$work/preview/xa-mass-scenario-preview-0.1.0-preview"

docker build --target qwen3-0.6b -t xa-mass/chat-provider:qwen3-0.6b providers
docker build --target qwen3-1.7b -t xa-mass/chat-provider:qwen3-1.7b providers
python acceptance/run_provider_proof.py --root "$preview" --candidate-host "$work/host" \
  --provider-image xa-mass/chat-provider:qwen3-0.6b \
  --secondary-provider-image xa-mass/chat-provider:qwen3-1.7b --output build/reference
```

If using a CI candidate, skip the Gradle step and set `archive` and `receipt` to the ZIP
and `archive-verification.json` from the same Candidate Preview Archive artifact.
The extraction checks its digest and commit. The Runtime runs without managed Chat Workers.

Read `build/reference/summary.json`. Under `turns`, each model has its own
`trace.worker_bound.workerId`, `outcome` and `providerPromptTokens`. Compare the ID to
`modelByWorkerId` and the JAR digest to `hostJarSha256`. A completed turn has verified
sequence, UTF-8 byte count and SHA-256. For an incomplete turn inspect its `reason` and trace.
`stage` and `failure` locate a failed check; `realConcurrency.outcome` records whether
overlap was observed. The five-second window is an observation condition.
The [quick single-model run, controlled Fake and browser walkthrough](acceptance/README.md)
remain available.

## Interactive Preview

Open **Chat** at `/chat` after logging in to the [shared Scenario Preview](../distribution/server/PREVIEW.md).
Preview starts one Java Host with independent Worker connections and defaults to a local fake HTTP model upstream with
per-Worker credentials. To use a separately started local Provider, pass `--chat-upstream-config` to
the [Preview launcher](../distribution/server/PREVIEW.md#console-chat). Both upstreams use the
same incremental HTTP protocol. Workers read credentials from private per-run files.
The base and Consumer configurations leave `xa.mass.scenarios.chat.enabled` off by default.

For a separate Worker machine, follow the [4.19 standalone Host installation](../distribution/server/RELEASE-4.19.md).
The Host connects to an existing Chat-enabled Runtime using its trusted Worker
Basic credential for HTTPS Prepare and same-authority WSS. A Console user's
access key grants access to the Chat API according to that user's permissions.
A local or CI Host connected to staging can receive staging turns. The PR
proof uses an isolated candidate Runtime and its own gateway credential.
The [4.18 co-located installation](../distribution/server/RELEASE-4.18.md)
covers maintenance of Workers and Providers installed alongside that Runtime.

## Standalone Worker Host

Run `java -jar llm-worker.jar --config worker.json` on Java 21. Start from the
[two-Provider example](worker-host/worker.example.json). Each replica opens one
connection and admits one upstream attempt at a time. Set `maxParallel` to the number of slots
dedicated to the Provider. The local Compose helper reads these counts from the same file.
Host configuration uses the Java Simulator's maximum of 15,000 inventory entries as a guard
before expanding replica lists. The exercised reference topology contains three replicas.
Provider endpoints use `http://127.0.0.1:<port>/v1/chat/completions` on the Host machine.

Each Provider independently waits for its first healthy `/health` response. Set `awaitHealth` to
`false` for a caller-managed endpoint without that API. A later outage affects turns on that
Provider. Each replica uses the transport's bounded reconnect policy, honors explicit Runtime
cooldown and prepares again after closing its old connection. Disconnect cancels the old attempt.
A Host process failure disconnects all its replicas.

Give each concurrently connected Host its own `hostKey` within the Runtime scope and Group.
Keep that key, Provider IDs and replica order across restarts. Registration keys default to
`<hostKey>/<providerId>/<ordinal>`, starting at one. Preview supplies its existing per-replica
`clientWorkerKeys` to preserve registered IDs. Runtime returns the ID and current endpoint at
every Prepare. The atomic `statusFile` records each key, model, ID and local connection state.
`socket_open` precedes verified Runtime admission. Removing this file leaves identity intact.
File paths resolve relative to the configuration. Keep that directory private. `apiKeys` can be
one bearer string or one string per replica in order. Omit it to send no Provider Authorization
header. A remote Runtime requires `gatewayCredentialFile`. Its Basic credential stays on the
same HTTPS/WSS authority. Keep both kinds of credentials outside evidence.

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
An expired or reconnected Worker cannot claim the same turn again. Cancellation and deadline
release references to the input and stop the Worker upstream request.

Text deltas travel on the live connection. Before a terminal Worker Report enters the TASK evidence
lane, the Adapter checks the receipt's exact fields, digest and length against received
events. A fixed failure code and empty result ends the live turn immediately and follows
the ordinary execution failure path. The verified Chat Group rejects unmatched TASK and
SERVER replies, including late replies with damaged correlation.
The Server compares the bound token, sequence, UTF-8 byte count and SHA256 before acknowledging the
complete response. Neither chat text nor the upstream credential is a Redis input, result, or log field.
The current dispatch lease is five seconds from scheduling. Preview exercises bounded short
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
verified Preview over HTTP/SSE with controlled matching and real local inference runs. Its isolated
Redis command witness checks the synthetic input marker and test credentials. Use the
[development walkthrough](acceptance/README.md#browser-checks) for conversation
switching, cross-Worker continuation and Stop. The six deterministic transport and lifecycle cases
run in [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary).
