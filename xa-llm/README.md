# XA LLM · Model resource scheduling

XA LLM schedules model requests across trusted resources. A client sends
[Anthropic Messages](#native-messages-gateway). XA LLM checks access and translates
the model into an Item query. XA Mass selects and claims one eligible Worker.
Its Handler calls the configured Provider, and the API verifies the execution
receipt before delivering success.

## Start here

| Goal | First stop |
| --- | --- |
| Take ownership or plan a change | [Owner review](AGENTS.md) · [design decisions](#design-decisions) · [choose evidence](#verification) |
| Use a model | [Python SDK](#native-messages-gateway) · [Claude Code](#personal-development-session) · [Playground](#console-workspace) |
| Add a model to the catalog or change admission | [Runtime overlay](deployment/README.md#native-messages) · [catalog](chat-api/src/main/java/com/xa/mass/shortsse/ModelController.java) · [Messages admission](chat-api/src/main/java/com/xa/mass/shortsse/MessagesController.java) |
| Change scheduling requirements | [Shared capacity](#shared-model-capacity) · [Item selector and refill](chat-api/src/main/java/com/xa/mass/shortsse/ChatResources.java) · [execution path](#data-path-and-execution) |
| Add a Provider or machine | [Host setup](#standalone-worker-host) · [replica lifecycle](worker-host/src/main/java/com/xa/mass/worker/javase/ChatWorkerHost.java) · [packaging](worker-host/packaging/chat_host_release.py) |
| Change resource views or conversations | [Workspace](web/src/LlmWorkspace.vue) · [Playground](web/src/chat/ChatPage.vue) |
| Reproduce a workload | [Two local models](#run-both-real-models-locally) · [Compose](providers/compose.yaml) · [isolated tool use and code repair](acceptance/README.md#released-coding-workload) |

## Design decisions

| Choice | Why it fits | Revisit when |
| --- | --- | --- |
| Independent consumer | XA LLM owns admission, integration and evaluation while sharing Boot and Console authentication. | Separate builds or rollouts would solve a demonstrated deployment problem. |
| Native Messages | Existing clients own history and tools. One interface serves the SDK, coding clients and Playground. | A concrete client workflow cannot be expressed through this contract. |
| [One RPC Task](chat-api/src/main/java/com/xa/mass/shortsse/ChatChannel.java) | Each Item selects a model. Catalog and grant changes leave the shared refill declaration stable. | Workloads need distinct scheduling policies or lifecycles. |
| Shared Worker slots | A Provider configures an upstream. Its `maxParallel` replicas each support its entire model set, so adding capabilities creates no extra slots. | The replica count cannot represent the actual shared resource constraint. |
| [Streaming TASK](../transport/worker-delivery-contract/README.md#streaming-task) | The SDK handles connections and execution control. XA LLM interprets the upstream response. | A reproducible delivery requirement exceeds the public SDK. |
| Fixed Qwen pair | Stable local models exercise real inference, contention and isolation without paid keys. | A required reproducible case exceeds that workload. |

The standalone [Java 21 build](worker-host/build.gradle) also supplies the
`chatWorkerJar` recipe for `:scenarios:chat-jvm`. Distribution packages the
Preview and release artifacts.

## Personal development session

Check [model access](#native-messages-gateway) first. Use this example only
with access to the coding resource and an authorized subscription. Keep the
client's own User-Agent and stable session header. Tool access and API usage
are subject to the account's permissions and budget.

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

For ordinary SDK traffic choose a model that accepts general requests.
The [Python example](#native-messages-gateway) sets its own model explicitly.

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

Enable the [deployment overlay](deployment/README.md#native-messages). The Consumer
needs `chat.use`, the `chat` Project and access to the requested model. Set
`XA_MASS_API_KEY` privately. Worker registration and upstream credentials stay on the Host.

- Read `GET /api/v1/llm/catalog` with `Authorization: Bearer <XA Mass access key>`.
  `models` lists allowed IDs, including any coding-only resources. Choose from
  `playgroundModels` for a general SDK call. Check live supply separately.
- Use the Console origin plus `/api/v1/llm` as the base URL. Clients append
  `/v1/messages` for inference. Automatic `GET /v1/models` discovery and inbound
  `x-api-key` authentication are outside this interface.
- The [coding client](#personal-development-session) can use a coding-only model
  with the required client identity. For Python, the example below assumes
  authorized, billable `deepseek-flash` access. For the local reference overlay
  use its origin and `qwen3-0.6b`. A past acceptance budget grants no new calls.

```python
import os
import anthropic

client = anthropic.Anthropic(
    base_url="https://runtime.example.com/api/v1/llm",  # replace with your deployment
    auth_token=os.environ["XA_MASS_API_KEY"],
    max_retries=0,
)
with client.messages.stream(
    model="deepseek-flash",
    max_tokens=256,
    messages=[{"role": "user", "content": "Review this Python function: def add(a,b): return a-b"}],
) as stream:
    for text in stream.text_stream:
        print(text, end="", flush=True)
```

Each Messages request creates one Item on the shared service-owned Channel.
Only the client runs local tools. Sending tool results starts a fresh request. The application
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

Follow [Preview launch](../distribution/server/PREVIEW.md#console-chat). A default
Preview uses a controlled Messages endpoint with the `preview-chat` model.
Use `--chat-upstream-config` or `--chat-reference-config` for one or two local servers.
The normal Runtime enables XA LLM via `xa.mass.scenarios.llm.enabled`. No Qwen
image is needed for a standalone HTTPS deployment.

## Console workspace

Open `/llm`. Model resources, scheduling and read-only configuration share
`GET /api/v1/llm/catalog` and `GET /api/v1/llm/configuration`. Configuration and
existing Runtime observation APIs require `runtime.view`. A declared model may have
no connected Workers. The UI groups bounded samples by membership in `chat.models` and keeps
unmapped Workers separate. A connection or refill target alone cannot prove free capacity.
Ordinary consumers can read the model list and open the Playground at
`/llm?view=chat` (also linked from `/chat`). No observation creates the RPC Task.

## Shared model capacity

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

| Change | Where to act |
| --- | --- |
| Admit a new model | Update the [Runtime catalog and grants](deployment/README.md#native-messages) and restart the Runtime. Keep the Group, Pool and candidate count stable. A trusted Provider must also declare the model. |
| Supply an admitted model | Edit `models` or add a Provider in `worker.json` and restart that Host. Keep existing replica registration keys. No Runtime or Channel change is needed. |
| Add a machine | Install the [same Host kit](#standalone-worker-host) with a distinct `hostKey` and authorized Worker credentials. Verify its IDs, capabilities and a fresh dispatch. |

Use one Provider for a shared budget. When splitting an upstream across Hosts
or Providers, allocate parallelism explicitly. Trust each Host with consumer input.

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
grants and issues an access key. [Consumer grants](#native-messages-gateway)
are independent. Example display names are `llm-provider` and `llm-consumer`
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
Provider. Each replica uses the [standard Java streaming Worker](../transport/java-worker/README.md#streaming-worker).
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
four-argument launcher shares the same assembly. The application build checks the Host source
boundary and verifies that its JAR embeds the SDK and Handler without the old socket implementation.

Give each concurrently connected Host its own `hostKey` within the Runtime scope and Group.
Keep that key, Provider IDs and replica order across restarts. Registration keys default to
`<hostKey>/<providerId>/<ordinal>`, starting at one. Preview supplies its existing per-replica
`clientWorkerKeys` to preserve registered IDs. Runtime returns the ID and current endpoint at
every Prepare. The atomic `statusFile` records each key, model list, ID and local connection state.
`socket_open` means the SDK locally accepted Identify on the open socket. `disconnected`
records observed physical loss. Verify admission and model properties independently on the Runtime.
Removing this file leaves identity intact.
File paths resolve relative to the configuration. Keep that directory private. `apiKeys` can be
one bearer string or one string per replica in order. Omit it on unauthenticated loopback origins. These model keys never authenticate Worker registration. Separate machines can
share a supply user with distinct Host keys. Use separate users for independent revocation.
Within a scope and Group, a Provider user's registration keys preserve IDs across restarts
and key rotation. Another user or a change from Basic to Provider uses a separate identity
namespace. No historical Worker records are rewritten.

## Conversations and turns

The Playground keeps per-login drafts and conversations in tab memory.
Each POST carries the model, explicit bounded completed history and the current question.
Stopping closes the reader and retains the visible prefix. Only completed pairs enter
subsequent history, even when the next request selects a different model.

## Data path and execution

One lazy service-owned RPC Channel `project-rpc-llm-inference` uses exact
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

| Question | Evidence |
| --- | --- |
| Are execution control and cancellation correct? | [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary) covers the standard SDK and six Short SSE lifecycle cases. |
| Does the packaged application dispatch correctly? | [Chat Provider and release consumer](../doc/testing/proof-registry.md#chat_provider) check verified artifacts, Worker identity, upstream work and Redis privacy markers. See [SDK evidence](acceptance/sdk_evidence.py). |
| What worked on a specific deployment? | [Dated public acceptance](acceptance/README.md#public-deployment-evidence) · [Playground walkthrough](acceptance/README.md#browser-checks) for switching, continuation and Stop |
| What load can this path serve? | [Local streaming capacity](acceptance/capacity/README.md) separates measured saturation from the fixed engineering target. |
| Did the task succeed and at what cost? | [Hourly and controlled evaluation](acceptance/README.md#interpret-a-report) separate stream delivery, independent scoring, usage coverage and observed Worker transitions. |
| Is a passing run hiding a regression? | [Review comparable evidence](../doc/guide/verification.md#如何审查看似正常的运行) against a fixed baseline and recent runs. Use a matched A/B when needed. |
