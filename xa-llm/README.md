# XA LLM · Model resource scheduling

XA LLM serves Anthropic Messages, [OpenAI Responses](#codex-and-responses) and the group-authorized [Seedance video API](video-api/README.md)
over shared model resources.
Clients choose a model. XA LLM checks access and expresses the request's
requirements and optional Provider preference. XA Mass selects and claims
one eligible Worker. The client keeps its history and runs its tools.

## Start here

| Goal | Entry |
| --- | --- |
| Understand demand, definitions and distributed supply | [Business architecture](#business-architecture) |
| Use the Ark SDK for video | [Native video and task ownership](video-api/README.md) |
| Call a model | [Standard SDK](#standard-sdk-without-session-headers), [Claude Code](#personal-development-session), [Codex](#codex-and-responses) or [Desktop discovery](#desktop-gateway-and-discovery) |
| Find my models, copy client settings or send a test turn | [XA LLM workspace](#console-workspace) at `/llm` |
| Supply an existing model | [Built-in Host](#built-in-host) in the Runtime, [Standalone Worker Host](#standalone-worker-host) on Java 21. The Host needs no Consumer key or Qwen images. |
| Set up the first account, invite a member and resume service | [Operator walkthrough](deployment/README.md#first-day-and-continuing-operations) and [Operator Journey Nightly](acceptance/README.md#operator-journey) |
| Deploy the service | [Platform and resource machines](#deploy-on-two-machines) |
| Understand allocation | [Capacity](#shared-model-capacity), [optional affinity](#session-provider-affinity) and [execution](#data-path-and-execution) |
| Check an outcome | [Turn evidence](#turn-evidence), [client acceptance](acceptance/README.md#client-evidence) and [dated deployments](acceptance/README.md#public-deployment-evidence) |
| Change the application | [Implementation map](#implementation) and [review rules](AGENTS.md) |

## Business architecture

XA LLM connects consumer demand to distributed model supply. The Gateway
catalog and Provider instances share the actual model ID. A catalog entry
can exist before a Worker is available. Supplying a model gives no user
permission to call it. A [user group](#personal-api-keys) limits the available
models and channels. A key selects at most one channel per maker.
Members sign in with their platform account and use a personal key for inference.

The diagram shows how XA Mass dispatches inference and management tasks.
Green nodes are shared definitions. Dotted lines show local relationships.

```mermaid
---
config:
  flowchart:
    nodeSpacing: 36
    rankSpacing: 32
---
flowchart TB
    subgraph D["Demand · Consumer"]
        U["User and client"] --> C["Gateway catalog and access"]
        U --> N["Native ID or global alias"]
        U --> D1["Desktop · maker and compatibility name"]
        D1 -->|exact mapping within maker| C
        N --> C
        U --> K["Personal API key"]
        U -->|at most one| F["User group · whole channels or explicit subsets"]
        K -->|one chosen channel per maker| C
    end
    subgraph B["Definitions · Shared business identities"]
        MP["Model Provider"] -->|makes| M["Actual Model"]
        AP["API Provider"] -->|upstream model mapping| M
    end
    classDef definition fill:#e4f4ee,stroke:#398465,color:#153e35
    class MP,M,AP definition
    subgraph S["Supply · Execution resources"]
        H["Built-in or remote Host"] --> R["Host-local channel reference"]
        R --> I["Provider instance / Worker declaration"]
        I -. optional binding .-> V["Instance quota observation"]
        V --> L["XA LLM supply policy"]
        L --> CD["Worker cooldown deadline"]
        H -. remote process .-> WM["WorkerManager"]
        Manager["Manager Worker"] -. invokes when enabled .-> WM
    end
    C -->|authorized model| M
    M -->|selected actual IDs| F
    MP -->|lookup by maker| F
    F -->|allowed channels| AP
    R -->|references| AP
    I -->|declared model subset| M
    M -->|required model| Q["XA LLM · WorkerQuery"]
    K -->|selected global channel| Q
    A["Session affinity"] -->|preferred instance| Q
    Q --> X["XA Mass · Matching, Pacer and Kernel"]
    CD -->|TARGET eligibility| X
    Admin["Supply administrator"] -->|Task RPC by Manager workerId| X
    X -->|exact claim| T["Adapter"]
    T -->|management command| Manager
    T -->|inference command| W["Inference Worker"]
    WM -. starts and stops .-> W
    I -->|shared capacity| W
```

### Worker ownership and lifecycle

A Host is the deployment environment for the process, configuration and
upstream credentials. For external supply, the Server identifies the user through
[Worker registration and connection checks](../server_jvm/README.md#external-worker-providers).
The Host label `hostKey` helps identify registration coordinates, local
instances and reviewed channels. It grants no access and needs no separate
login. Several deployments can use the same supply account.

| Role | Responsibility in XA LLM |
| --- | --- |
| WorkerManager | Controls a defined set of replicas. The application uses the [Java Worker SDK](../transport/java-worker/README.md#managed-java-host) to create, start, stop and recover them. |
| Manager Worker | An ordinary Worker in `llm-host-managers`. Its Handler exposes the allowed lifecycle operations through [management RPCs](#remote-host-management). Reading status alone grants no control. |
| Inference Worker | Registers in `chat-workers` and receives its own Worker ID. XA Mass selects it for an eligible request and the Adapter delivers the command directly to its Handler. |

**Lifecycle control and task delivery are separate relationships.** A
WorkerManager needs actual control of the Workers it manages, wherever they
run. Inference requests bypass the Manager Worker.

In XA LLM, [RemoteHost](worker-host/src/main/java/com/xa/mass/worker/javase/RemoteHost.java)
starts the optional Manager Worker in the same process as the inference
replicas, using the same supply user's key. Disabling an instance stops new
intake. [ManagedChatHost](worker-host/src/main/java/com/xa/mass/worker/javase/ManagedChatHost.java)
stops idle replicas and lets active calls drain. The Manager can enable the
instance again even after all its replicas have stopped. XA Mass retains
authority over matching, leases and task completion throughout.

An internal **Federated TokenHub** is an architectural reference only.
Teams can share capacity through a common gateway while retaining their
upstream credentials and control of their Workers. XA LLM's current focus
is reliable gateway operation.

### Qualified supply

The [global API Provider](#global-definitions) (`definitionId`) specifies
the upstream spelling of each model. A Host adopts a snapshot under a local
channel ID (`llm.apiProvider`). Only linked instances qualify for inference.
An instance `(hostKey, providerId)` supplies a fixed subset of that mapping
under one shared concurrency budget. Register direct access and a named
Magpie source separately. Several Hosts can adopt one Host-addressed
definition. An ambiguous gateway needs its own aggregate definition.

Worker authentication establishes who supplies a remote Worker. To derive
`llm.qualifiedApiProvider`, the Server also checks complete Worker properties
against trusted built-in configuration or an active [remote channel approval](deployment/README.md#qualified-channels)
bound to the reviewed configuration. Self-reported labels and offline
summaries alone confer no channel rights. The Manager Worker needs no inference channel.

For each call the Gateway checks the member's model access and the channel
selected by the key. [Instance affinity](#session-provider-affinity) is a
preference among eligible Workers. Delivery rechecks access and the current
channel grant before sending private input. The [Handler](#data-path-and-execution)
uses the installed mapping without looking up definitions on disk or over the
network. [Turn evidence](#turn-evidence) describes the actual execution.

In **API 渠道** append a new model and preserve every old mapping. In
**模型服务** choose the registered channel, check the local target,
then create a stopped account. Use a new local reference for a new
mapping revision. Existing accounts keep their original adoption, models
and usage type. **调整并发** preserves these values. Rotate credentials
only for the original target and subscription. **创建替代账号** starts
without credentials. Disable the old subscription before overlapping use.
For managed built-in accounts, **删除账号** is available after disabling and
draining the account. It releases the configured capacity and removes the
credential, reserving the account ID for history. After removing the last
account, **删除空渠道** removes only this Host's local channel reference.
Any account, including one disabled or hidden by filters, prevents that
removal. The global API Provider and other Hosts remain unchanged. Inspect declarations, sampled properties and
actual execution separately. **调用追踪** shows requested and delivered
channels independently when known.

### Actual model identity

Use one stable ID for the catalog entry, Worker capability, model grant,
session preference and Usage grouping. Register the maker explicitly. In
**模型库**, select a maker once to register multiple models, including
namespaced IDs such as `organization/model` when they identify the model
itself. The picker and [model document](#model-library-json) use one review
and one transaction per batch. Channel, Provider and Magpie setup share
this registration path. They can add missing entries without altering
existing registrations. A separate channel or Host operation follows only
after successful registration. An uncertain response requires readback.
In **API 渠道**, filter registered models by maker and check
the actual and upstream names for each mapping. For example, Anthropic's
`claude-haiku-4.5` might use `copilot/claude-haiku-4.5` on one channel and
`vendor/haiku-45` on another. A client alias resolves on entry. The upstream
response supplies its own name for that call. A channel can describe an
official API, an aggregating gateway or a Host-local Messages service.
Open the channel to compare Desktop names, actual IDs and outbound names.
Desktop names belong to the shared [maker entry](deployment/README.md#desktop-mappings).

Only combine supply after confirming equivalent versions, permitted users,
client workloads, data destinations and commercial terms. Personal keys
require a model and a trusted global channel. A model can be mapped on several channels under the same stable ID.
Review supplier terms before granting access. Restrict
each instance to its own subset even if both use the same outbound name.
Subscription labels, name prefixes and affinity confer no access. A change
of ID requires a [coordinated deployment](deployment/README.md#model-id-cutover).

### Personal API keys

A member belongs to at most one user group. Under **用户与授权 → 用户组** authorize
API channels. A whole channel includes future models. A selected subset
remains fixed. The same maker may have several channels. **成员分组** assigns,
replaces or clears one membership. A recommendation only preselects a group.

Each grant carries one consumption multiplier for that group and global API
channel. **用户组 → 编辑 → 核对适用单价** compares the standard and effective
prices for a model. Set `multiplier` as an unsigned decimal string from `0`
through `100`, with at most four fractional digits. Zero explicitly makes
the channel free. A new or re-added grant defaults to `1.0000`. Omitting
the field on an existing grant preserves it, including during subset changes
or suspension. New models on a whole-channel grant inherit its multiplier.
The review lists channel price changes and counts each affected Key once,
separately from changes to model access and selections requiring repair.

Only the overall consumption revision advances for a price-only edit. Its
transaction updates the changed grants and publishes a new immutable
snapshot after commit. Existing Key credentials, choices, authorization
revision, defaults, channel adoption and approvals survive. Changes to
access and price in one edit commit together. The last submission check
captures the current group identity, ID, name, selected channel and factor.
An upload still pending at that point receives the new terms. Calls already
admitted retain their terms even if delivery or completion happens later.
Delivery still checks the current authorization. Session affinity, borrowing
and Worker selection have no price input and cannot change the quote.

**用户组** opens on enabled groups. Use the status filter to view or restore
disabled groups. To delete a group, first move or unassign its last member.
An empty group can be deleted while enabled, including a recommended group.
Both review and commit accept `deleteGroupId` with the current policy and
directory revisions. Commit requires the review confirmation. A new member
or changed revision prevents deletion. The group, its grants, defaults and
recommendation are removed together. Channels and personal keys remain.

With [personal consumption enabled](deployment/README.md#personal-consumption),
each key selects at most one authorized channel per maker. A single choice
is preselected. For conflicts, use the group's default, pick a channel or omit
the maker. Changing a default leaves issued keys unchanged. A whole-channel
grant includes newly mapped models for already selected makers. Adding a
maker requires editing the key. Offline supply never shrinks the grant.

Disabling a group suspends consumption. Removing a channel or moving a
member permanently clears selections no longer covered. Regranting a channel
requires the member to choose it again. Start a new conversation when changing
destinations. Playground isolates the original draft and history. Submitted
requests keep their original destination and are never replayed. The guard
rechecks that choice and model use before private delivery.

In **个人 API Key** give a key a name and check **模型及渠道**.
Save the `xllm_` secret immediately. Use it as the Bearer token only for
Messages discovery, Native or Desktop Messages, native Responses and the
[group-authorized video task operations](video-api/README.md). Use [browser login](../server_jvm/README.md#browser-login) or the platform
`xak_` key for the workspace. Keep supplier credentials on the Host. The SDK
example below reads the personal `xllm_` token from `XA_MASS_API_KEY`. Leave other SDK credentials
unset. The gateway rejects mixed credentials.

| Operation under `/api/v1/llm` with platform login | Effect |
| --- | --- |
| GET `/consumption` | Own group name, enabled state, eligible channels with per-model `modelsByProtocol` grants and multipliers, and `prices` by authorized actual model ID. A missing reference has revision 0 and no rates. No other groups or supply details. |
| GET / POST `/keys` | List saved assignments and lost makers or issue with `name`, `assignments` (maker to channel) and the current `authorization` from `/consumption`. Issuance returns the secret once. |
| POST `/keys/{keyId}/configure` | Send the current revision and changed fields. To change routes also send the complete assignments and current authorization. The credential and usage identity stay unchanged. |
| POST `/keys/{keyId}/enabled` | Send `revision` and `enabled` to pause or resume. |
| POST `/keys/{keyId}/reset` | Send `revision` to replace the secret. Save the new token immediately. |
| POST `/keys/{keyId}/revoke` | Send the current key revision with your platform login to permanently revoke one of your keys. Returns 204. |
| GET `/consumption/groups` | Managers of Project `chat` read groups, their immutable `groupIdentity`, multipliers, members, Key counts and policy and definition revisions. |
| POST `/consumption/groups/review` | Submit both revisions and either a group draft or a user ID and group ID. Empty group ID clears membership. Check `multipliers`, `priceKeys`, authorization changes and `reconfigureKeys` before applying. |
| POST `/consumption/groups` | Apply the identical request with the reviewed confirmation. Reload on conflict or uncertain result. |
| GET / POST `/supply/approvals`, POST `/supply/approvals/remove` | Administrators inspect, approve or withdraw remote channel bindings. |

The store supports 128 groups. Each grants up to 100 channels with up to 100 models per channel. Each member has up to 32 keys including paused or expired keys. Each key selects up to 100 makers.

In **个人 API Key → 编辑 → 消费保护** set optional limits. The same fields
work on creation. Omit unchanged fields when editing and send JSON `null`
to clear a restriction. New keys start enabled with no additional limits.

Renaming a key, changing limits or toggling it uses the key revision and the
confirmed write response. Its existing spend and active calls remain visible.
Changing destinations or creating a key also rechecks the current model grant.
Save the one-time secret immediately, even if a subsequent read fails.
If a reset is uncertain, refresh and check the revision and reset time before
explicitly requesting another reset. An earlier secret cannot be retrieved.

[Consumption](chat-api/src/main/java/com/xa/mass/worker/javase/Consumption.java)
prepares the immutable snapshot and publishes it after PostgreSQL confirms the
transaction. A single edit writes the known key and any changed assignments,
keeps the live spend object and reuses the approval index. Only credential
changes need a new authentication index. Approval changes reuse the key indexes.
Copying a map still costs work proportional to its size. Group-wide changes
continue to validate the affected configuration together.

| Field | Meaning |
| --- | --- |
| `expiresAt` | Absolute ISO instant. Discovery and admission close at this server time. Extend an expired key to use it again. |
| `maxConcurrency` | 1–1024 active calls across Native, Desktop and Responses. The shared charging group limit still applies. |
| `dailyLimitPoints` | Nonnegative point decimal string with up to six fractional digits. Resets at midnight in the Usage reporting zone. |
| `totalLimitPoints` | Same format, counted since `spend.trackingSince`. The first day for existing keys starts at upgrade. |

Limits use actual wallet debits including pending settlement, plus active video
reservations. `spend.reservedPoints` stays separate from daily and lifetime
debited points. Holds survive midnight and service restart. Zero blocks new paid
calls. Explicitly free and observation-only calls still require an enabled, unexpired
key, a concurrency slot and current grants. Each call counts on its completion day.
Already admitted work may take spending above either threshold. Pausing, expiry,
rotation and tighter limits leave that work running. The delivery check still
enforces permanent revocation and withdrawal of access.

Use **重置密钥** if a secret is lost. Update clients with the one-time replacement.
A bearer authenticated before rotation cannot enter execution after rotation.
Playground needs the new Bearer after a reset. Spend, assignments,
in-flight work, expiry and paused state survive rotation. If delivery of the new
secret is uncertain, reload the revision and `secretResetAt`. Rotate again
explicitly only when necessary. The server cannot recover the plaintext.

`X-XA-Access-Reason` distinguishes `key_paused` and `key_expired` (403),
`key_daily_limit_reached` and `key_total_limit_reached` (402), and
`key_concurrency_exceeded` (429). Check the affected Key before retrying.
An invalid or replaced bearer returns 401. For `settlement_unavailable` (503)
check wallet health and Key storage integrity. Use **查看消费明细** to inspect
today's facts by Key ID. Select the last 15 minutes for an over-budget query.
Earlier retained calls can predate tracking. Last use records admission in this
Runtime only.

Verified paused and expired Key denials remain searchable by their own stable ID. Unknown selectors and invalid credentials cannot claim an identity.
To retire a token, choose **永久撤销** and check the name, ID and affected
channels. The saved snapshot removes that credential, frees one slot and leaves
other keys and retained Usage intact. Editing a key keeps its secret. Account suspension blocks new calls.
Restoring the account preserves personal Key revocations and limits.

Revocation prevents new authentication, submission and private delivery
authorization. A send that passed the last delivery check may finish. If the
response is lost, reload the key list before taking further action. Restoring
an older authorization backup can undo withdrawals. Reconcile revocations
before reopening traffic.

Discovery and admission resolve the exact alias to an authorized actual ID,
check workload restrictions and use its registered maker. The key's channel
for that maker must cover the actual ID within the current group grant. Discovery needs no Worker.
Unknown model names return 400. An invalid credential returns 401. A denied
route returns 403 before submission. A failed protected store returns 503.
Missing capacity can reach the 504 binding deadline. There is no cross-channel
fallback. Session locality is scoped to the key ID and selected global channel
in addition to caller, session and actual model.

Recent Usage accepts `entrypoint`, `consumptionKeyId` and `apiProvider` (requested global
definition) filters. Totals keep their existing scope. Each admitted selection
captures the key ID, name, maker and requested definition at call time.
`actualApiProvider` and `appliedDefinitionRevision` identify the qualified
route that accepted the private send. Check the independent upstream and
terminal receipts for the outcome. Host-local provider details still require
`runtime.view`.

## Codex and Responses

Use one registered chat model, a personal `xllm_` Key and a group grant for a
[native Responses channel](deployment/README.md#responses-supply). When a channel maps the model for both
text protocols, use the same Key for Claude Code and Codex. Each Key still selects
one channel per maker. Separate channels still need separate Keys for
concurrent use. Supply can be offline without hiding a grant. `/v1/models`,
Desktop requires Messages. Playground offers each text protocol mapped for the
selected model and personal Key. A failed request never switches protocol.

In **模型广场**, open the model details and choose **配置 Codex**.
Select a personal Key or extend one that has no assignment for this maker.
After a request, choose **核对最近调用** to check the latest matching
deliveries in the last 15 minutes. Check task success in Codex itself.
`/llm/guide?client=http&protocol=responses` provides a streaming HTTP example.

Set `XA_LLM_API_KEY` in the client's environment. In a private Codex home use
the following `config.toml`, substituting the authorized model and portal.

```toml
model = "deepseek-flash"
model_provider = "xa-llm"
web_search = "disabled"

[shell_environment_policy]
exclude = ["XA_LLM_API_KEY"]

[model_providers.xa-llm]
name = "XA LLM"
base_url = "https://console.example.com/api/v1/llm/v1"
env_key = "XA_LLM_API_KEY"
wire_api = "responses"
supports_websockets = false
request_max_retries = 0
stream_max_retries = 0

[model_providers.xa-llm.capabilities]
remote_compaction = "unsupported"
```

Codex 0.180.0 can use a [local model catalog](acceptance/codex/models.json).
For a custom model, copy the fixture, change the slug to the authorized ID,
review its tool format and actual context limit, and set the top-level
`model_catalog_json` to the local path. This is client configuration only.
Local compaction can issue another ordinary, metered inference request.
See the [Codex settings](https://developers.openai.com/codex/config-reference/)
and [controlled coding proof](acceptance/README.md#consumer-repair).

`POST /api/v1/llm/v1/responses` requires Bearer authentication, `chat.use`,
Project `chat`, a selected `openai_responses` grant, `model`, text or item
`input`, `stream: true` and `store: false`. The client replays history, tool
outputs and opaque reasoning. The Gateway only rewrites the top-level model.
It rejects saved conversations, previous response references, background
execution, media and hosted tools. No protocol translation, account switching
across channels or automatic retry occurs.

The shared [input limits](#messages-input-admission) apply. Text can stream
immediately. From the first client tool item, retain the ordered tail until
`response.completed` and a verified XA receipt agree. The current record
and retained tail together have a 4 MiB UTF-8 limit per request and 32 MiB
per Runtime. Overflow, gaps, incomplete or failed responses, disconnection
and malformed terminals discard any unreleased tools. A single standalone
`data: [DONE]` record is optional after a validated `response.completed`.
Both the administrator probe and the consumer ignore this transport trailer.
It cannot complete a response, replace a receipt or release a tool. A second
trailer, a premature trailer or more business events fail the stream.
Once delivery starts,
a client disconnect can leave local effects unknown. Inspect files before
issuing another task.

Usage records `entrypoint=responses`. Subtract reported cache reads and
separate writes from total input. Output already includes reasoning.
Optional missing cache counts follow existing estimates. Contradictory
counters or unsupported tiered cache writes cannot debit the wallet.
The [normal settlement rules](#service-points) still require a successful
terminal write and pin prices and multipliers at admission.

## Native Messages Gateway

The logical inference Channel can span [successive physical Tasks](deployment/README.md#inference-task-rotation).
One Task receives new Items. A second may be preparing or draining. Both use
the same Group, Pool, model constraints and refill. A request holds its
physical identity through submission, private delivery, receipt verification
and final output. A switch preserves independent Message IDs, cancellation,
personal grants and session preferences. It never resubmits the prompt.
Usage keeps the physical ID for runtime observers within the existing in-memory
history limit, even after the Task itself has been purged.

**This entry uses Anthropic Messages.** Video uses the same Ark client with standard and [CheAPI](video-api/README.md#cheapi-native-supply) Seedance endpoints.
Use the deployed Base URL `https://<console>/api/v1/llm` or the
[local Preview address](#interactive-preview), your XA Mass
personal API key as a Bearer token and an authorized model ID. The caller needs
`chat.use`, Project `chat` and model access. Ordinary requests work without
a Session ID. Keep registration credentials and supplier keys on the Host.

| Relative to the Base URL | Contract |
| --- | --- |
| `GET /v1/models` | Authorized Messages models and exact aliases. Discovery requires no Worker or inference Task. |
| `POST /v1/messages` | One JSON or SSE inference request. The client supplies history, including tool results. |
| `GET /catalog` | Personal workspace catalog. `playgroundModels` lists Messages and Responses candidates. Check the selected Key separately. |
| `GET /configuration` | Deployment declarations and this caller's access flags. Requires `projects.observe` on `chat` or `runtime.view`. Managers of `chat` can request `?include=supply` for the effective built-in declaration. |

The first two routes serve Messages clients. The other two are XA LLM
application reads. A catalog entry establishes admission only. Check the
[execution evidence](#turn-evidence) separately.

### Standard SDK without session headers

Use a clean environment without other account keys. The SDK appends
`/v1/messages` to the Base URL. Replace the example URL and choose an
authorized chat model. The reference deployment offers `qwen3-0.6b`.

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
For Claude Code use the [separate launch example](#personal-development-session).

The [Java 21 consumer](acceptance/README.md#native-messages) runs from an
unpacked `xa-llm-check` ZIP with a Base URL, consumer key file and authorized
chat model. Use `check` for a complete streamed answer and `tools`
to test one tool round trip separately. Neither needs an administrator, a
Worker credential, Python, or a source checkout.

### Desktop gateway and discovery

In personal mode, select **接入指南 → Claude Desktop**. Pick your personal
key and model maker. Review the compatibility names and their actual targets
as a group. The URL segment is the global maker ID.
Use the exact case shown and omit the trailing `/v1`. For example, at
`https://runtime.example.com/api/v1/llm/desktop/deepseek` a profile can expose
`claude-sonnet-5` as a client name for `deepseek-flash`. Another maker can
reuse that client name. Each key selects its own channel within the granted scope.
Only names explicitly listed within this profile resolve.
The native provider response keeps its original model name.

| Under `/api/v1/llm` | Contract |
| --- | --- |
| GET `/desktop/{modelProvider}/v1/models` | Eligible compatibility names in configuration order, filtered before pagination. No Worker lookup. |
| POST `/desktop/{modelProvider}/v1/messages` | Personal Bearer key, the same authorization, input budgets, scheduling and JSON or SSE execution as Native. |
| POST `/supply/definitions/desktop/{modelProvider}` | Administrators replace a maker's mappings using the current directory revision. See [activation and rollback](deployment/README.md#desktop-mappings). |

**Non-Claude targets are experimental.** Explain the real model, channel,
data conditions and cost before use. A picker label implies no particular
tools, reasoning, cache behavior or context window. After changing targets,
start a new session. Old tool results and thinking signatures can be incompatible.
The [Windows controlled check](acceptance/README.md#desktop-gateway) distinguishes
client behavior from provider capabilities and direct TLS. A Desktop URL grants
no extra model access. Unknown mappings return 400, inaccessible models
return 403 and inactive profiles return 404 for authenticated requests.

#### Existing Native setup

In [Claude Desktop's Gateway setup](https://claude.com/docs/third-party/claude-desktop/gateway)
select Static API key, use the personal API key with Bearer authentication,
and enter the HTTPS application base URL ending in `/api/v1/llm`. Enable discovery
and leave the manual model list empty. Test connection can make a billable one-token
inference. Apply and restart, then check the selected model before sending data.
Desktop filters IDs it does not recognize. [Windows 19.28495.1](acceptance/observations/2026-12-16-desktop.md)
showed Sonnet 5 even with a different display name. Name the profile after
the actual model and make the route clear to every user before activation.

`GET /api/v1/llm/v1/models` and `client.models.list(limit=1000)` return authorized
declarations in order, with each model followed by its exact aliases. Discovery and inference use the same model and channel grants across clients. No Worker or Task
is needed. Use `limit` (1–1000, default 20) and one of `before_id` or `after_id`.
The epoch denotes an unknown release date.

In an isolated deployment, register `deepseek-flash` in **模型库** and add
`claude-sonnet-5` to its native aliases if the client needs that name.

That route sends data to **DeepSeek Flash** and consumes its allowance even if
Desktop labels the selection Sonnet. Do not enable it without explaining the
actual destination, capabilities and price to users. Leave aliases unset for
ordinary deployments. Names are exact and unique across the catalog. No chains,
wildcards, separate grants or extra Worker declarations are allowed. Defaults
and Playground choices use the actual ID.

An alias replaces only the original top-level JSON `model` token before
private handoff. Both input sizes must fit admission. `X-XA-Requested-Model`
and `X-XA-Resolved-Model` identify mapped requests. The native upstream response
model is left intact. All names for a model share its admission, matching and
optional Provider preference. The gateway never retries a submitted call.
Client retries and auxiliary calls are independent requests.

### Messages input admission

Each Runtime shares two byte limits across JSON and SSE. Under `xa.mass.scenarios.llm`,
`max-request-bytes` defaults to 4194304 (4 MiB) and accepts 1 through 33554432 (32 MiB).
`max-inflight-input-bytes` defaults to 33554432 (32 MiB) and must cover one maximum request,
up to 268435456 (256 MiB). The read-only Configuration shows both effective values.
The limit counts the full UTF-8 JSON entity including tool history, image encodings
and whitespace. It applies again after resolving a client alias. Catalog permissions
and upstream limits still apply. See [long requests](deployment/README.md#long-messages)
for sizing and migration.
Reserve a known length before reading, or charge each bounded chunk before retaining
it. Oversize requests return 413. Budget exhaustion returns 429 before Item
submission. Ownership follows private input through the one-shot verified route send
or earlier cleanup. Execution slots stay charged until the writer exits.
The gateway scans the JSON token stream with duplicate checks at every depth
and retains the original text for delivery. Budget UTF-8 entity bytes separately
from heap, HTTP buffering and the escaped Command. Nested JSON quoting can substantially amplify temporary allocations.

The writer buffers at most 1,048,576 UTF-16 code units per pending SSE
record or JSON response. The [aggregate queue budget](deployment/README.md#high-concurrency)
applies separately to in-progress and pending delivery frames across streams.
The application
waits up to five seconds for binding, then follows the Command deadline.
Use [turn evidence](#turn-evidence) to distinguish pre-binding failures
from an observed execution.

## Personal development session

Use the [workspace guide](#console-workspace) to select an authorized model.
The following staging example uses Claude Code and assumes separate
authorization for that upstream. Check the deployment and allowance first.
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

Claude Code and OpenCode can supply their native session headers for
Provider affinity. Model access remains independent of client identity.
Other clients can use the [standard SDK example](#standard-sdk-without-session-headers).

## Console workspace

Open `/llm/` directly or from the application switcher or Scenarios. The model catalog
shows the Gateway Base URL, model IDs, makers, aliases and capabilities.
Administrators can inspect the entire library. Members see the models covered
by their enabled user group. The selected personal Key determines the channel for each maker. All callers need an eligible key to use a model.
Select a model to open the Playground or its integration guide. The guide
uses credential placeholders and only offers eligible examples. The Console
and XA LLM share a build, theme and choice of browser session or current-tab key. The site has its own
login at `/llm/login`, router and conversations. It resolves the caller through
`GET /api/v1/me` without downloading users or roles. Existing `/llm?view=…`
links and `/chat` lead to the corresponding pages. Moving within the site
keeps streams and drafts. Leaving for Console prompts before discarding work.

From a model card, **开始对话** continues to Playground or targeted Key
issuance. **配置客户端** keeps the selected model in the first copyable command.
For Claude Code the launch command sets `ANTHROPIC_MODEL` to the actual ID.
Codex uses Responses. HTTP supports either native text protocol. Copying a configuration never starts an inference.
Without a target, the [model discovery](https://code.claude.com/docs/en/llm-gateway-protocol#model-discovery)
option queries the credential's scope. Discovery works without session headers. Pi uses a [static list](https://docs.pi.dev/latest/models-configuration)
of eligible chat models. Desktop retains its separate compatibility settings.

The guide and Playground check the user's
keys and authorized channels for the selected scope. A single eligible
key is preselected. With multiple matches the user chooses. A targeted
issuance checks coverage again before saving and returns to the chosen
client, maker scope and optional target after the user acknowledges the one-time token.
The separate **带入 Playground 验证** action makes the secret available in
this login’s memory. The guide and Playground carry the same protocol, Key and
channel through that verification. Reusing a Key across clients requires
access to both protocols. An invalid explicit Key or incompatible protocol
requires a new choice. Switching model, Key, protocol or observed channel
preserves a conversation with messages or a draft. A new conversation
starts empty unless the user asks to copy the unsent draft. Sending is explicit.

| Destination | Link | Additional reads |
| --- | --- | --- |
| Models | `/llm/` | Catalog, plus configuration and a Worker sample for observers |
| Integration guide | `/llm/guide?model=…` | Catalog, keys and authorized channels |
| Playground | `/llm/playground` | Public Messages or Responses using a personal Bearer, browser tools on explicit opt-in |
| [Usage](#usage) | `/llm/usage` | Personal by default, global and user summaries for managers of `chat` |
| [Member creation](#member-access) | `/llm/members` | Only when the caller's catalog includes `canCreateMembers: true` |
| Providers | `/llm/providers` | Host declarations, accounts and observed model supply |
| Call tracing | `/llm/scheduling?tab=traces` | Retained call evidence and comparisons by Host and Provider instance |
| Scheduling | `/llm/scheduling` | Provider observations and candidate stock |
| Configuration | `/llm/configuration` | Configuration and platform bindings |

The last four destinations use `projects.observe` on `chat` or `runtime.view`.
Project managers can read application declarations, lifecycle and service
configuration. Shared Worker, Pool and network samples require `runtime.view`.
Restricted links return
consumers to Models without management reads. Providers associates each
`(hostKey, providerId)` with its optional `llm.apiProvider` and `llm.usageType`.
The resource views join accessible declarations and one bounded observation of
up to 100 Workers. On Remote Host a full sample offers a one-time read of up
to 1,000 registrations. A normal refresh returns to 100. Administrators can
also see the existing channel approvals keyed by supplier and Host, even when
the sample misses every Worker from that supplier. An approval alone adds no
instances, model capacity, management rights or connection status. Each instance contributes its declared concurrency once across
all of its models. Observations identify undeclared instances and inconsistent
capabilities. A missing sample cannot establish that a Host is offline.
Only Scheduling reads individual connection and scheduling states.

Scheduling shows per-model candidates when the caller can read bucket
dimensions. Delegated observers without `platform.use` see the pool summary
and bounded samples across models. A truncated sample keeps its full-pool
totals. An empty pool shows zero and an unavailable read shows a dash.

The Models page offers cards, a compact list, maker and model type filters and a
detail view. A model may be authorized without a matching Worker. Playground
links to personal Usage by Message ID. A missing record can still be pending,
outside retention or outside the caller's scope. Refresh explicitly to retry.

When no return destination is provided, supply administrators land on
**模型服务**, observers on **资源总览**, consumers on **模型** and agents on
**客户概览**. Direct links retain their destination subject to access.
In **服务概览**, open a service to see its accounts or choose **接入服务**.
A declared subset belongs to that account. A sample cannot prove completeness,
installation or eligibility. Conflicting and unresolved accounts stay separate.
**内置供给** retains per-instance configuration. A working Manager is optional
for remote inference and necessary for remote online lifecycle operations.
**远程 Host** opens one collapsed row per Host. Expand to inspect instances
with their channels, model sets and shared budgets. Search by Host, instance,
channel or model to open matching rows across Hosts. For file deployments,
prepare a fragment and apply it on the target Host. Shareable links retain
their detail selectors and resolve to the corresponding list.

| Query | Scope and optional detail |
| --- | --- |
| `tab=actual-models` | Model library grouped by maker, with optional `definition` detail. |
| `tab=model-groups` | Manage user groups and review changes before saving. |
| `tab=consumer-grants` | Review and replace single-group membership. |
| `tab=remote-approvals` | Review remote inference channels for authenticated suppliers. |
| `tab=api-providers` | Global API channels. Select a `definition` to compare client, actual and outbound names. |
| `tab=api-providers&action=desktop` | Shared Messages compatibility settings. An optional channel `definition` limits editable targets. Earlier `tab=desktop` links open the full editor. |
| `tab=services` | Model services grouped by verified channel or declared reference. Onboarding depends on management availability. |
| `tab=overview` | Published model coverage and observed Hosts |
| `tab=models` | Union of catalog and sampled actual IDs, select `model` |
| `tab=channels` | Local channel detail, select `host` and `channel` |
| `tab=instances` | Built-in supply or instance detail, select `host` and `instance` |
| `tab=hosts` | Remote Host list or Host detail, select `host` |

Production resource views reuse one observation across tabs
and refresh on entry or explicit request. A missing row can be outside the
sample. A reported model or local channel name alone cannot prove
that the Worker currently qualifies for a request. Actual channel mappings,
credential configuration and concurrency budgets cannot be inferred from the
sample or Usage. Only explicit demo modes provide simulated editors.
No observation creates the RPC Task. See [local preview](../frontend/README.md#xa-llm-workspace).

From **模型服务**, users with `chat.use` and `projects.manage` on `chat`
can [generate deployable supply files](deployment/README.md#supply-configuration)
locally and compare declarations with observed Workers. The explicit configuration
read returns `builtInSupply` from imported read-only supply or installed managed instances,
and JSON null when no supply is installed. The default
response omits this field. Unsupported include values return 400 and insufficient
access returns 403. Detailed reads use `Cache-Control: no-store`. Remote summaries
stay in the importing administrator's tab until removal, logout or reload.
Use the model's scheduling view for candidate coverage and the Playground
Message ID for the exact Usage entry. Later changes to mappings leave historical
execution evidence intact.

### Global definitions

The [model library](deployment/README.md#global-definitions) owns actual IDs,
makers, display names, Native aliases and the optional
default model. A successful save publishes the validated snapshot immediately.
The library may start empty. Adding a model alone creates no group grant,
Worker or capacity. A running Host keeps its installed channel mapping.

The following operations under `/api/v1/llm/supply` require the same
administrator grants and [platform entry checks](../server_jvm/README.md#http-ingress) as managed instances. They can run with zero
Workers. Operations on Host references require managed built-in supply.

| Operation | Effect |
| --- | --- |
| GET `/definitions` | Read global definitions, `revision` and `profileRevision`. |
| GET `/definitions/model-library` | Export the [portable document](#model-library-json) and current versions. |
| GET `/definitions/model-library/schema` | Download the JSON Schema for that document. |
| POST `/definitions/model-library/review` | Validate and list additions, changes and unchanged entries. |
| POST `/definitions/model-library/apply` | Confirm the reviewed batch and publish the resulting directory. |
| POST `/definitions/model-providers` | Register a maker or edit its display name. |
| POST `/definitions/models` | Register a model with its maker. Edit its name, aliases or default selection. The maker is locked for personal consumption. Send revision, ID and operation=delete to remove an unused model. |
| POST `/definitions/channels/review` | Review the models added to whole-channel grants and the affected groups, members and keys. |
| POST `/definitions/channels` | Create a channel, rename it or append mappings. Existing pairs, target and authentication stay fixed. |
| POST `/channels/{id}/remove` | Remove an empty managed Host reference with the current Host revision and its local ID as confirmation. |
| POST `/channels/reference` | Install the selected definition. Supply `endpoint` only for the first adoption of a Host-addressed channel under this local name. |
| POST `/channels/{id}/link` | Associate a matching managed channel without reinstalling its instances. |
| POST `/channels/{id}/adopt` | Rejected. Create a new reference and instance for a new mapping. |

Definition edits send `operation` (`create` or `update`), stable `id`,
the directory `revision` and complete editable fields. Updates to an existing
maker or model also carry the `profileRevision` from the same read. If an
extension affects whole-channel groups, include the reviewed `confirmation`. A stale review
requires another read and review. Fixed subsets stay unchanged. Creating
a Host reference uses the Host revision, `definitionId` and `definitionRevision`.
Only mapping changes advance the execution version. Use the [API reference](../server_jvm/README.md#api-reference-and-response-contract)
for the individual bodies. A conflict requires a fresh read and confirmation.

### Model library JSON

Use **模型库 → 导入 JSON** or the management API with `chat.use` and
`projects.manage` on Project `chat`. **编辑 JSON** opens the selected
entry. **导出 JSON** downloads the whole deployment's maintained document.
It excludes inferred reference fields, credentials, prices and access policy.

```json
{
  "schemaVersion": 1,
  "modelProviders": [{ "id": "Lab", "displayName": "Lab" }],
  "models": [
    {
      "id": "lab-v1",
      "modelProvider": "Lab",
      "displayName": "Lab V1",
      "kind": "chat",
      "profile": {
        "family": "Lab",
        "inputModalities": ["text", "image"],
        "outputModalities": ["text"],
        "specifications": { "contextWindow": 32768, "maxOutputTokens": 4096 },
        "capabilities": { "toolCalling": true, "reasoning": false }
      }
    }
  ]
}
```

For an Agent, let `L` be `/api/v1/llm/supply/definitions/model-library`.

1. Read `GET L` and `GET L/schema`. Validate the portable `document` against
   the schema. Include a new maker in `modelProviders` or refer to an existing
   maker. A new model needs a display name. Its ID, maker and `kind`
   (`chat` or `video`) are stable in this API.
2. Send `{revision, profileRevision, document}` to `POST L/review`. Check
   each operation and changed field path. Review has no side effects.
   Invalid rows identify their zero-based path. Split large exports into
   batches of up to 100 makers and 100 models. Each HTTP body including
   confirmation must fit 128 KiB. Keep duplicates out of each batch.
3. Send the same body plus the returned `confirmation` to `POST L/apply`.
   The server rechecks both versions, validates the entire batch and
   publishes one PostgreSQL transaction. On conflict or a lost reply, read
   the library again and review against its current versions before deciding
   whether to submit. An unchanged batch writes nothing.

Omitted rows and fields survive. Arrays replace whole lists. Use `null` to
clear a local override, including `profile: null` for all local specifications.
Missing facts can fall back to a unique bundled match. Explicit `false` wins.
Use token counts for chat and resolutions, aspect ratios and duration in
seconds for video. Optional `source` contains an HTTPS `url` without credentials,
query or fragment and optionally `asOf` (`YYYY-MM-DD`). The Runtime never
fetches that link. The member catalog projects facts for visible models only.

A pure display change advances `profileRevision` and preserves the directory
revision used by pending Key authorizations. Adding definitions advances both
versions once per batch. Model registration alone grants no consumption and
does not install a protocol or a Worker. Manage aliases,
defaults and deletion in the existing model editor. The price snapshot,
channel and group terms remain independent.

### Standard model reference

Open an actual model to see its matching reference, release date, context,
output limit, text and image inputs, tools, reasoning and base rates when
known. The model can be deleted together with its native aliases and default
selection. Active or disabled Desktop mappings and append-only API channel
mappings block removal. The detail lists those references. Deletion does not
rewrite historical calls or remove an installed channel.

**模型库** lists the deployment's registrations. An empty library is valid.
**添加模型** and the custom API channel form share a picker backed by a
deployment snapshot of [models.dev](https://models.dev/). Select a maker and
search the full list. Confirm the maker before registering a new actual ID. A channel's full upstream
name and the deployment's actual ID remain separate. Review missing links,
variants and ambiguous local IDs explicitly. The
reference never authorizes consumption or changes installed routes.
For a quick entry in **添加模型**, use **粘贴 JSON 或模型 ID** with one maker and
model IDs, for example `{"modelProvider":"Anthropic","models":["claude-haiku-5-5"]}`.
The channel form can prepare a different upstream name and a public HTTPS
target in one draft, even before the model has been registered.

```json
{
  "name": "My relay",
  "baseUrl": "https://gateway.example.com",
  "modelProvider": "Anthropic",
  "modelMapping": { "claude-haiku-5-5": "copilot/claude-haiku-5.5" }
}
```

For a mixed channel, supply a `models` array with `id`, `modelProvider`,
optional `name` and optional `upstreamModel` per entry. Review the final
destination, authentication and mapping before saving. Leave keys out
of JSON. Enter them only in the subsequent account form.
Administrators without a group can start membership review from the personal
key form. Confirm the member's effective count before issuing a separate key.

For [GCP Release Preview](deployment/README.md#usage-storage), the installer refreshes
the snapshot at upgrade. For the bundled offline copy, run `python xa-llm/web/tools/catalog.py update`
only during maintenance, or pass `--input catalog.json --date YYYY-MM-DD`
for a saved source. Review removed models and changed associations in the
report and diff. Run `python xa-llm/web/tools/catalog.py check` offline
(optionally supply the same input to reproduce the snapshot), then
`python -B -m unittest discover -s xa-llm/web/tools`. Commit only the
filtered snapshot with its source digest and [license](web/src/reference/LICENSE.models.dev).
To roll back, rebuild with the last reviewed snapshot and matching generator.
Ordinary builds, sign-in and inference never fetch the public catalog.

### Connect Magpie

Open **模型服务 → 内置供给 → 接入 Magpie**. With both managed
supply and global definitions enabled, one Gateway Key can discover and
provision several [Magpie providers](deployment/README.md#magpie-gateway).
The wizard proposes one global API Provider and one disabled instance per
selected provider. A maker describes the actual model. For example, a
Google model may be mapped to both `copilot/<id>` and `gemini/<id>` on
separate channels. Keep the full upstream names and review the actual
ID and maker before saving. Only the channel selected on the key
can serve that maker. Platform credentials cannot submit inference.

The wizard registers confirmed models. It does not change groups, verify accounts or
enable Workers. Follow each saved instance to enable it separately.
Use the existing playground and Message ID to compare the requested
and applied channel and upstream model in Usage. Those fields cannot
establish which OAuth login Magpie used internally.

### Managed instance operations

Use **模型服务 → 内置供给 → 添加账号** on a managed Host with global
definitions. Select an existing channel. If it is missing,
choose **添加 API 渠道**. Choose **固定公网地址** for a public HTTPS service or
**由 Host 指定地址** for a local service under the deployment's
[network policy](deployment/README.md#managed-upstream-access). The optional
[quick fills](deployment/README.md#provider-setup-presets) populate the same form.
Use **核对并扩展渠道模型** to review a channel with a limited mapping.
Account model choices reflect the current Host and channel configuration.
The public reference cannot confirm a particular subscription's scope.
Use **API 渠道** to create a channel from a preset or paste the portable
[JSON template](deployment/README.md#responses-supply). **导出 JSON** omits
credentials and write confirmations. **更新模板** reviews new protocol/model
pairs and the existing grants they affect. A flat edit cannot replace a
multi-protocol template. The model library owns registration even when the
operator has no personal grant. Closing setup leaves completed writes intact.

For the first account, confirm the Host reference before entering a secret.
Check each adopted endpoint, authentication method and mapping. A mixed
channel requires separate text and video accounts. Choose a subset per
protocol under one shared capacity. **保存账号** leaves the account disabled.
Select one protocol and model for each optional, potentially billable probe.
Video probes only check read access. Enable separately and check delivery.

For another subscription choose **添加账号** on the same service and reuse
the installed reference. **高级设置** allows a new account ID and usage type.
Check the proposed subset, supply a new key and set the capacity. A version
difference needs explicit adoption or a separate local reference. Existing
accounts retain their selection. Edit text capabilities on a stopped, drained
account separately from a capacity or key change.

Choose a matching group or use the account subset to
create one. Review the full scope before assigning membership. Open the guide
with an eligible key or issue a new key. Save its one-time secret before leaving. In Playground, start an ordinary
turn and use the Message ID in Usage to check the actual channel and model.
Register any missing model
in the library and check the installed channel mapping.

With [managed supply](deployment/README.md#managed-supply) enabled, the same
Project managers can connect a new key from **内置供给**. The dedicated
management view exposes the installed destination to these administrators. The existing
configuration summary continues to omit addresses and credentials. All operations
require `chat.use` and `projects.manage` on Project `chat`.
The management view returns enabled intent, installed count, active slots,
drain and verification state independently of Worker sampling. `upstreamAccess`
describes the deployment policy. `restriction` on an instance explains a
policy block or failed installation. Search by Host, service domain,
channel, Provider ID, actual model or exact upstream name. A trace links to
the current account using both Host and Provider. Historical execution facts
never change with a later configuration edit.

| Relative path | Local effect |
| --- | --- |
| `POST /supply/magpie/discover` | Read the gateway chat catalog once. Requires global definitions. No local registration or model execution. |
| `GET /supply` | Read the managed Host and revision. Disabled management returns 404. |
| `POST /supply/channels` | Rejected. Reference a global channel. |
| `POST /supply/instances` | Save a disabled instance with one write-only upstream key. |
| `POST /supply/instances/{id}/verify` | Submit revision, model and protocol for one stopped account. Inspect passed and result even on HTTP 200. |
| `POST /supply/instances/{id}/enable` | Save enabled intent and install routes, or retry a failed installation. |
| `POST /supply/instances/{id}/disable` | Stop new intake. A 202 response means executions are still draining. |
| `POST /supply/instances/{id}/configure` | Change capacity, credential, quota or the protocol/model subset individually. For the subset, disable and drain the text account first. |
| `POST /supply/instances/{id}/retire` | Strict managed supply only. Send the current revision and the exact instance ID in `confirmation` once disabled and drained. |

POST bodies are JSON up to 128 KiB with the current `revision`. The single
writer rejects concurrent edits and stale revisions with 409. A verification
reserves only its instance during the network call. Refresh on conflicts,
storage or installation errors (503) and ambiguous outcomes. Explicitly check
whether the new intent was saved before taking any further action. No query
parameters or automatic retries. Keep the key out of diagnostic output.

### Instance scheduling cooldown

Open **Providers → instance details → 查看冷却**. The read checks the current
replicas even when Preview shows only a sample. A manager with
`chat.use` and `projects.manage` on `chat` can set, change or clear a
deadline. Workers stay connected. An execution that already acquired its
lease can finish. A session can borrow another eligible instance in its
authorized channel and later return to the preferred one.

Both operations use the platform management origin and return
`Cache-Control: no-store`. POST `/api/v1/llm/supply/cooldowns/observe` with
`hostKey`, `providerId` and boolean `builtIn` reads aggregate coverage,
active deadline range and a selection fingerprint. It requires chat and
runtime observation access. POST `/api/v1/llm/supply/cooldowns` adds that
`selection` and `cooldownUntil` (absolute Unix milliseconds or explicit null).
Refresh after a changed selection, partial write or lost reply. A successful
response confirms the selected property operations and candidate invalidation
attempts. It cannot retract decisions made concurrently before invalidation.

Scope is the verified current set, with one cutoff for every model on those
replicas. A new ID needs a fresh operation. The deadline stays attached to the
same Worker across reconnects and credential changes. Clearing it leaves
manual pause, instance configuration and other qualification rules intact.
See [configuration and limits](deployment/README.md#instance-scheduling-cooldown).

### Observe Magpie subscriptions

A managed built-in instance can use a deployer-approved Magpie Gateway as
its [quota source](deployment/README.md#magpie-subscription-observations).
Under **模型服务** open an enabled instance, choose **额度设置 → 仅观察**,
then use **查看冷却**. Check which account scope and windows are available.
For **自动保护**, select the windows covering every installed model and
confirm that scope. A valid subscription window can shrink concurrency
for this instance. The requested model and its permitted channel stay fixed.

The Gateway Key grants access to cached account readings independently
of inference. An unreadable, uncertain or stale result cannot start or
renew protection. Balance and model-specific information remain read-only.
Use the [four-channel lab](acceptance/README.md#magpie-subscription-lab)
to test recovery on synthetic subscriptions. In the local web preview,
open `/llm/providers?preview=admin&quotaDemo=1&tab=instances&host=runtime-main&instance=magpie-demo`
and expand **模拟额度变化** after viewing cooldowns.

### Local provider experiments

Start the [Provider Simulator](provider-simulator/README.md) with
`python xa-llm/provider-simulator/run.py`. Open its loopback console to
send synthetic Messages, adjust independent account limits or compare
two identical HTTP errors with different upstream debits. Use the
[quota exporter](provider-simulator/README.md#local-xa-llm-supply) to
exercise existing supply protection without contacting a supplier.
The simulator clock changes account windows only.

### Quota-driven supply

The optional [supply policy](deployment/README.md#quota-driven-supply)
uses the same instance lookup, property writer and TARGET qualification.
One account observation covers all models and consumers on that instance.
It changes eligible concurrency. The number of requests or tokens that can
be spent before the next check depends on actual traffic. Never use this
soft limit to enforce an invoice, a strict rate or an execution reservation.

Independent Hosts use explicitly bound local snapshots. For built-in
supply the deployer can additionally allow [official reads](deployment/README.md#official-quota-reads-for-built-in-supply).
An instance starts with checks off. Observation computes a target only.
Protection uses the same short-lived holds as file-driven supply.
DeepSeek reports availability and balances by currency. OpenCode Go
reports subscription windows. Both readers run outside Messages and
reuse the installed account credential inside the built-in Host.

Only a supply administrator sees the optional `protection` field on
`POST /api/v1/llm/supply/cooldowns/observe`. It contains the last check,
the bounded quota snapshot, limiting reason, percentage, target capacity
for the current verified set and the count of unconfirmed updates. Missing or stale data has no current target.
The ordinary cooling count still includes manual holds. Status can lag a
concurrent change. Refresh to read again without triggering quota collection.
Ordinary runtime observers receive the existing cooldown view.

With eight replicas the default target can move through 8, 4, 2 and 0.
A preferred instance without ready inventory can yield a borrowed turn.
After expiration normal qualification and refill can make that preference
available again. No retry, change to model access or cross-channel reroute
is performed. See the [two-Host proof](acceptance/README.md#quota-driven-supply).

## Member access

For an existing login, first enrollment requires no previous customer
relationship, group, personal Key or recorded call. Both application and
activation check the indexed call history. Activity in this Runtime also
counts before an asynchronous batch commits. Restore the previous service
for returning users. No historical amounts change owner.

Project withdrawal or a disabled account blocks new grants and calls. In
**用户与授权**, existing assignments stay visible and count toward deletion
checks. Managers can remove them without restoring access. Regranting the
Project does not recreate a removed assignment.

`GET /consumption/groups/options` reads enabled groups from the authorization
snapshot. Group administration adds `?includeDisabled=true` for disabled
groups and membership counts. Only the member editor loads the full
`GET /consumption/groups` directory with eligibility and personal Key counts.

Use [Project enrollment](../server_jvm/README.md#project-enrollment) for
customer activation. The platform authenticates the account. XA LLM owns
customer membership, agent affiliation and model grants. A platform `member`
may have no relationship with XA LLM. Existing members, including those
with only Messages or no Projects, can apply without `chat.use`. Approval
and activation must still pass the application's first-join checks. Revoking
`chat` suspends new model access and preserves group assignment, Key limits,
revocations, agent affiliation, video records and Usage. Restoring the Project
does not reopen a revoked Key or make the user eligible for a second welcome
grant. A new customer
starts with restricted `chat.use` on `chat`. A platform or Project administrator
also needs a separate group grant and personal Key to consume paid models.

The trusted **成员管理** flow remains available after [activation](deployment/README.md#member-creation).
`POST /api/v1/llm/members` requires `chat.use` and `chat.members.create`
in `chat`. Supply a unique 4–9 character lowercase alphanumeric `userId`
without a leading zero and a `displayName` of at most 80 characters.
`GET /members/groups` returns the enabled groups and current authorization.
A delegated issuer may choose their own enabled group or leave the account
ungrouped. A chat Project manager can choose any enabled group and may name
an existing agent. A 201 response contains the initial login key once.
Only use this path with a trusted issuer who can handle that credential.
Never replay a write after losing its response. Contact platform management
for login recovery.

A linked member needs no platform key to sign in, request membership,
select a personal Key in Playground or review the wallet. An enabled account
with the required Project, group and personal Key can keep using model clients
after the platform key is cleared. Disabling the account suspends new calls.

## Invited customers

**客户管理 → 直营邀请** is shared by chat Project managers. Select an enabled
group with at least one free or observation-only Playground route. Direct
enrollment sends no Credits. For an agent, grant a group under **可发放方案**.
An enabled agent with customer creation rights can use **邀请客户** to set
the offer and point gift per first enrollment, optionally capping total gifts
and successful signups. Share the copied link privately. Anyone with it may
apply. Rotate a leaked link or pause new signups. Edits and rotation retain
the cumulative totals and do not change existing customers. A changed offer
or re-grant requires the inviter to review and save the group again.

The invitation page shows the sponsor, models, charging mode and gift.
Sign in with GitHub or Google, or join with an existing platform login.
Review the sponsor's access to XA LLM consumption and explicitly confirm.
An eligible first join keeps other Projects and any previous balance.
A returning customer should enter the existing workspace. Contact the
operator for withdrawn grants. Opening someone else's link cannot transfer
a customer. The manual application-code option under **开通客户** remains
available without a welcome grant.

**创建第一把个人 Key** opens the existing assignment editor. Check the proposed
model and channel, issue the Key, save its one-time secret and continue to
Playground or the client guide. No model call is sent until requested.
A supply outage or a failed Key operation does not reverse enrollment.

Nonzero grants come from the agent's available Platform Wallet, including
pending consumption and reservations. Shared Credits can also pay for other
authorized applications. The agent sees their own available balance and the
customer's XA LLM consumption only. No matching wallet funds or budget means
no signup and no partial grant. Refill the wallet or change the terms, then
have the applicant review them again. Confirmed grants do not enter model
Usage or personal Key spend. Positive receipts keep application-specific
markers for the verified external identities present at signup. Unlinking
does not make a previously rewarded identity eligible again. Separate
identities are not proof of distinct people.

The management endpoint is `/api/v1/llm/invitations`. Use revision zero for
creation, the current revision for edits and the subpaths `enabled` and
`rotate` for lifecycle changes. Each source has one current link.
`POST /api/v1/projects/chat/invitations/preview` accepts the token in the body.
`activate` checks the pinned applicant, reviewed revision and request UUID.
Use authenticated `status` with that UUID to verify a lost response. Neither
a URL visit nor the login callback alone signs up a customer.

## Customer operations

1. A platform administrator creates an agent in **Console → 用户管理**,
   assigns Project `chat`, then issues the agent's own login key.
2. In **代理商管理**, a chat Project manager selects **可发放方案**.
   Select the enabled groups this agent may offer. A same-name replacement
   group gets a new identity and requires a new grant.
3. On **登录 → 申请开通模型服务**, the customer requests an account or
   supplies their existing platform login. Keep this tab open. Send the
   agent only the request code.
4. In **客户消费 → 开通客户**, the agent enters the code and selects an
   authorized group or **暂不分组**. The customer reviews the agent and
   entitlement in the original tab, activates, saves the login key and
   signs in. An existing account keeps its original login. The customer
   issues their own personal Key after receiving a model grant.
5. Check the first completed order in **客户列表** and **消费明细**.
   A group change affects subsequent calls. Revoking agency access preserves
   existing customers, their keys and the amounts recorded at admission.

The application records every customer in `llm.customers`, including
unassigned and zero-usage customers. A missing `llm.customer_agents` row
for a registered customer means direct enrollment. A customer has at most
one agent in this Project. Existing ownership cannot be transferred.
The platform directory alone never establishes customer status. Agents
need `chat.customers.view` on `chat` to read their roster and `customers.create`
on `chat` to approve applications. Neither grant allows model calls, supply,
platform account changes or issuance of customer credentials.

| Operation under `/api/v1/llm` | Result |
| --- | --- |
| `GET /agents` | Project directory with enabled state, enrollment ability and assigned counts. |
| `GET /agents/statistics?period=month` | Successful consumption in points, active customers and freshness by agent ID. |
| `GET` and `POST /agents/{id}/offers` | Inspect or replace offerable groups using the reviewed policy revision. The saved grant binds the group's stable identity. |
| `GET /customers/statistics` | Totals, daily trend and top 100 customers. A customer is active after at least one complete success in the period. Model analysis requires `user` and `view=analysis`. |
| `GET /customers` | Current customers including those without calls. Search by name or ID, filter `activity=active`, `unused` (no matching requests) or `unassigned`. Sort by `consumption`, `tokens`, `completed` or `recent`. Pages start at 1, default 50, maximum 100. |
| `GET /customers/history` | Choose one customer with `user`. Read completion time, actual model, service, metering, consumption, debit and outcome. Reuse `nextCursor` as `cursor`. |
| `GET /customers/export` | All filtered **customer totals** as UTF-8 CSV with BOM. Pass the current basic `snapshot` and filters without `page` or `limit`. The UI checks the row count and complete record boundary before saving. |

Customer totals include successful Messages and successful videos with a
final pricing receipt, grouped by service completion time. `consumptionPoints`
and `debitedPoints` are combined known amounts. `services` reports each part
separately, including video count, reported generation tokens and missing prices.
Message request counts and four token fields remain text-only. A video-only
customer is active. The CSV uses the same roster, sums, scope and cutoff as
the list. A late video receipt within that roster and period invalidates the
snapshot even when the Messages checkpoint is unchanged. Unfinished holds,
unpriced historical pilots and submitted requests with uncertain execution
never become customer charges. Personal video evidence stays in the
[video statement](video-api/README.md#video-pricing-and-settlement).
The agent receives no task identifiers, Key, supplier, tariff, hold or wallet
details. Messages reconciliation continues to use Messages alone.

An agent logs in at `/llm/` and lands on **客户概览**. The other views
are **客户列表** and **消费明细**. Agents with `customers.create` can approve
a pending application from **开通客户**. Each request starts from that authenticated
agent's rows in `llm.customer_agents`. A chat Project manager can inspect all
registered customers, choose `agentId` or filter `customerKind=managed` or
`direct`. The agent cannot supply either argument. A user filter only narrows
the result. Unrelated and missing IDs have the same response. Customer views
and exports omit Key identity, standard prices, multipliers, group names,
channels, providers, internal execution and message identifiers.

Customer CSV generation accepts at most 5,000 customers and 4 MiB of encoded
data. One download at a time can hold that buffer. The database transaction
and analysis permit are released before the first HTTP byte is sent. A
refused export never contains partial rows. Account operations load the
directory independently of the optional monthly report.

Saving offer permissions checks this agent's grant identities and the
currently selectable groups and their effective models. Unrelated personal
Key edits and other agents' updates leave the editor valid. Reauthorizing
a revoked offer creates a new identity.

Reports use the [Usage reporting window](#historical-usage-and-standard-value),
defaulting to seven days. Select a customer in **客户列表** for the latest calls.
With no customer selected, **消费明细** requests `GET /customers?view=directory`.
The picker returns only authorized IDs and display names, supports search
and pagination, and does not wait for a working daily report. Choose
**核对本次累计** on a single-customer overview to read calls at its cutoff.
Single-customer history and analysis accept `model`, `outcome`
(`completed`, `failed` or `interrupted`) and `consumptionPricing`. Refresh
after a roster change or restart. The snapshot binds the caller, roster,
time range, filters and corresponding committed sequence. The overview shows
the reported Token count for interrupted and failed calls and how many
supplied evidence. Successful calls alone
contribute to the main point total. Free calls show zero, unavailable amounts
stay blank, estimates and failed observations are separate. A gap warning
applies to both the view and export. These statistics do not issue charges,
convert currency, allocate supplier costs or settle commissions.

## Service points

XA LLM and Batch Checks share the same [Platform Wallet](../server_jvm/README.md#user-credit-accounts)
for each platform user. XA LLM determines the billable outcome and amount. The Usage Writer
commits the usage fact and wallet debit together. A customer usage permission never grants
access to another user's wallet or another application's receipts.

Groups default to observation only. To charge a group, verify the installed model references
and channel multipliers, fund the members in Console, then choose **从平台钱包扣款**
and confirm the affected people and Keys. The member reassignment dialog shows
changes to wallet charging and the per-user concurrency limit even when the channels
and multipliers stay the same. Changes apply to new calls. Already admitted calls
retain their terms. In charging groups the limit defaults to four concurrent calls per
user (1–1024), shared across personal credentials, Native, Desktop and Responses.
Free calls in those groups share the same limit. Observation-only calls do not apply
this billing limit. [Video submissions](video-api/README.md#video-pricing-and-settlement)
use the configured concurrency ceiling for all modes and release the submission
slot after the upstream create returns. Long-running video jobs have a separate
in-flight count and do not occupy text execution slots.
A zero multiplier permits free use without a positive balance. Paid admission checks the
current balance locally before submission. Already admitted work can finish below zero.
Missing prices block paid submission. An incomplete billable meter or unsuccessful delivery
does not debit. Missing cache counters alone allow an estimate from the reported counters.
A stream needs a final output count and native stop, along with the verified receipt and
successfully written terminal. A stream can be interrupted by a Worker disconnect,
shutdown or failed delivery. Interruptions remain visible in Usage and do not suspend
the member's other calls.

A completed delivery can be unbillable. It retains its reported tokens, price snapshot
and execution outcome with zero wallet and Key debit. The first blocking reason is
missing_input_tokens, missing_output_tokens, missing_final_usage, missing_cache_read_price,
missing_cache_write_price or amount_overflow, in that order. A positive reported cache
count needs the corresponding rate. Unknown counts remain unknown. Earlier rows without
a specific cause keep their original evidence.

Five consecutive unbillable deliveries in the last 60 seconds pause new paid calls
for 60 seconds on the same actual model, global channel and output mode (JSON or SSE).
Native, Desktop and Responses share this rule across members, Keys and instances.
A valid metered completion clears an unfinished streak. Errors, cancellations, explicitly
free and observation-only calls do not participate. A pause has a fixed deadline.
In-flight results still settle and cannot shorten or extend it. Admission reopens on
expiry without probing or replay. A restart forgets this temporary state. Neither
the deadline nor the count bounds total losses from outstanding or sparse calls.

The 503 response includes X-XA-Access-Reason metering_unavailable and
X-XA-Metering-Retry-After in whole seconds rounded up. The latter describes the
pause at rejection. It does not establish recovery of the underlying model or rates.
Check the [settlement panel](deployment/README.md#usage-storage) before retrying.

`GET /api/v1/llm/credits` shows the member's own balance and policy. An insufficient balance
returns 402. Exceeding the shared concurrency limit returns 429. Missing prices,
unavailable metering or paused settlement return 503. Inspect X-XA-Access-Reason. No rejected request switches channels or runs for free.
The Usage detail carries debitStatus and debitedPoints separately from consumptionPoints. Older calls
remain legacy. Customer reports expose only the scoped application debits.

A paid call reserves space, never money. The single writer commits the new call rows and
aggregated account deltas in one transaction. Admission pauses at 2,048 unsettled calls
(including active calls), five seconds of completed backlog, writer failure or no space.
An unresolved paid batch stays with the writer. A confirmed replay cannot debit twice.
Inspect settlement in /usage/storage. Daily reports can lag. After a crash only committed
funds are restored. The platform absorbs lost uncommitted work. Count and time thresholds
do not guarantee a maximum point exposure. No automatic historical repricing or deletion.

### Wallet posting evidence

The serialized Writer acquires the storage-state lock before assigning sequence
numbers. Only positive debits from new inserts participate in the batch wallet
posting. Its first new debit on a new wallet day establishes the immutable
`llm.credit_dates` lower bound in that transaction. A range ends at the next
boundary. Replayed IDs retain their earlier posting date and unused sequence
numbers carry no information. The activation floor excludes legacy calls.
Invitation grants use the separate enrollment receipt and the same posting day
for both accounts. Zero grants have no posting day.

`UsageRollup` reuses its incremental batch to derive `llm.credit_totals` by user,
posting date and completion date in the pinned wallet zone. The separate committed
`llm.credit_progress` survives a reporting-zone or format rebuild. Its catch-up
starts at the wallet floor, including older dates outside the normal Usage window.
An exact wallet read can combine this prefix with up to 16,384 subsequent Usage
rows from one snapshot. A raw day check compares the complete paid sequence range
with the projection. Neither read alters balances, pricing, routing or Key limits.
See [Server wallet reconciliation](../server_jvm/README.md#wallet-reconciliation).

## Usage

The [shared deployment database](../distribution/server/POSTGRESQL.md) stores XA LLM
business data in its own schema. Inference uses verified configuration and price snapshots.
Enrollment commits the platform user and application membership together.
Control-plane work acquires reentrant locks in [enrollment order](../server_jvm/README.md#user-directory-and-access-keys)
across offer validation, commit and snapshot publication. Inference does
not acquire these locks. Only built-in
credentials use the platform master key. Remote Host secrets stay with the supplier.

### Diagnosing access

Check the deployment switches in [DEPLOY.md](../distribution/server/src/main/dist/DEPLOY.md#prepare-one-environment)
before changing user permissions. An external Host may serve inference while remote management
is off. An administrator can set up the account and open group assignment even without
personal use of its models. Group membership and the personal Key selection still govern calls.

A local Messages or Responses rejection can return a fixed `X-XA-Access-Reason` code for the Key,
group, model or channel requirement. The same reason appears in Usage. A known
requested name can be retained before admission. No executed model, Worker or delivery
is inferred from it. Older `model_access` rows remain ambiguous. Check the submission
and upstream status before attributing a 403 to the Host.

### Historical usage and standard value

The workspace opens durable history by default. **本次运行与近期样本**
selects the separate process-local endpoint below. Both observe the same
Messages finish, including rejections observed before a Message ID exists.

**个人 API Key → 查看消费明细** opens today's details for that stable Key ID.
Changing the Key or clearing it updates the URL. History and analysis use `key`.
Recent calls use `consumptionKeyId`, cover the current Runtime sample and disappear
on restart. With a Key selected, the collapsed account totals still cover all
keys. Recent reads keep the model, requested channel, entrypoint and result.
Returning to history restores its dates, maker, actual channel, streaming and
pricing filters. Exact Call ID lookup stays in history. Changing to global scope
clears personal filters. Run **按模型或渠道分析** explicitly. If the candidate
budget is exceeded, narrow the window with **近 15 分钟** and keep the Key.

The append-only call table stores the rate snapshot for each call. The final
output evidence travels with the completed observation for every group. A
streaming start counter alone cannot establish the final quantity. A valid
cumulative output reported by a message delta can be zero. The same delivery
has the same standard valuation even in free and observation-only groups.
`pricingReason` explains incomplete valuation independently of delivery and
`debitStatus`. Only chargeable routes count toward a paid metering pause.
`price.conditional` preserves the admission-time condition flag. V19 leaves
unknown historical evidence unset. The recorded rate tuple disambiguates
two reference changes on the same date. Older price
records remain available for database compatibility. Operators do not fill in
prices. A release changes estimates for future calls only.

The [standard reference](#standard-model-reference) uses the model maker's
direct base rates per million text Tokens. Match the actual ID or canonical
maker/ID exactly. For existing IDs ending in `-coding`, a missing exact match can still resolve the base price. This pricing rule confers no access and registration never adds the suffix. When neither identity exists, the exact upstream
name in an official offer from the same maker can identify a single
canonical model. Multiple targets, conflicting prices or a collision with an
unpriced model stay unpriced. This lookup does not change model, route or
Worker identity. The model library distinguishes these cases in its price filter.
Conditional, tiered and multimodal charges can differ. Zero and an unknown
rate remain distinct. The date of the snapshot is stored as YYYYMMDD in
the existing price revision field for new priced calls.

A call captures the current price when admitted under its actual model.
The final observed values of the four disjoint Messages counters are
multiplied by their respective millionths of USD per million Tokens.
Sum those products as integer trillionths of USD. No per-call cent rounding.
Successful value includes `priced` and `estimated` calls. Without some cache
counters, price only reported fields and exclude incomplete inputs from the
cache ratio. `unpriced` means no applicable card. `incomplete` identifies
missing essential counters, missing prices for nonzero usage or overflow.
`not_applicable` covers unsuccessful attempts without usage evidence.
Failed and interrupted observations have separate amounts and counts.
Neither missing nor failed evidence implies zero supplier charges.
The four standard unit prices share one multiplier. For example, 10,000
ordinary input, 2,000 output, 90,000 cache reads and zero cache writes at
USD 1, 5, 0.10 and 1.25 per million give USD 0.029 in standard value.
The number on the price card is the point price. A reference of 0.029
gives 0.029 standard points. At 0.6× the customer consumes 0.0174 points.
Source currency describes the reference only. No currency conversion is applied.
Only a charging group can debit the wallet.
`price` retains the original reference and currency. `originalValue` is the
source amount. `valuePoints` uses the same number. `consumptionPoints` applies
the multiplier once in units of 10^-16 points, without any intermediate rounding.
`priorValueUsd` and its coverage splits contain only pre-V20 references.
Historical consumption and actual debits retain their original numeric values in points.
Aggregates use PostgreSQL exact sums. Prices and amounts on the wire are
decimal strings. `consumptionPricing` normally follows the standard status.
A zero multiplier gives `free` and known zero even with no reference or
incomplete successful usage. A known zero standard rate with a positive
factor stays priced. An unadmitted attempt or failed request with no
observed usage stays `not_applicable`. Missing counters remain unknown.
Completed calls with `priced`, `estimated` or `free` count towards consumption
coverage. Its denominator is all completed calls in the filter, including
`legacy` calls before pricing. A sum with no known amounts is unknown.
Failures and interruptions count towards neither successful amount.

History uses the saved terms even after group changes, Key revocation,
model reference updates or restart. The `group` dimension uses a UUID per
group creation, the most recent recorded name within the query and the
original business ID. Recreating an ID cannot merge the histories. The
`legacy` group contains pre-V7 rows and `unassigned` contains new attempts
without an admitted group. Personal responses include the historical name
and multiplier. Only the global scope can query or see stable group IDs.

Under `/api/v1/llm` the new endpoints are:

| Endpoint | Contract |
| --- | --- |
| `GET /usage/statistics` | Personal by default. Global requires `projects.manage` on `chat`. Basic totals and daily trends keep pre-cutover USD separate from service points. Global can rank the top 100 users or agents. Sort by `consumption`, `value` (standard), `tokens` or `requests`. |
| `GET /usage/history` | Latest committed page by default. Filter on requestedChannel and streaming=true or false to isolate SSE or JSON. Pass an optional statistics snapshot for page one, then nextCursor as cursor. Default 50, maximum 100. The opaque boundary binds the authenticated scope, execution visibility and filters. Refresh after restart. |
| `GET /usage/storage` | Storage state, last committed batch, backlog, known drops, potential gaps and bytes. Requires the same secure admin access as definitions. |
| `GET /supply/model-reference` | Administrator access. Read the installed reference used for model details and Usage. |

Global statistics also accept `groupBy=agent`. Each call goes into exactly
one bucket, `agent:<userId>`, `direct` for registered customers without an agent,
or `other` for platform and other accounts. The latter has no customer count.
Filter with `agentId` or `customerKind=managed|direct|other` in global statistics
and history. See [customer operations](#customer-operations) for roster and CSV.

**基础累计** uses one derived row per active reporting date and consuming user.
The response includes `freshness.status` and `updatedAt`. Latest history can
include later commits. **核对本次累计** uses the report snapshot. A new
checkpoint invalidates a previous daily report if its underlying scope
changed (`409 usage_snapshot_changed`). For customer paging and export the
sealed boundary also includes the request count for the bound roster and
dates. All appended calls increase that count, including late arrivals and
failures. A change outside this scope leaves it intact. Already issued call
cursors still work.
During rebuild the report returns `503 usage_building`. History stays independent.

**按模型或渠道分析** requests `view=analysis` explicitly. Global analysis
without a selected user starts with the last 15 minutes. Use a single
customer for a longer interval. Whole-day or whole-month platform
model or channel rankings can exceed the budget. This view also enables
the historical group, maker and Key dimensions, precise first-text P90 and
output speed P50. Use `period=15m` or narrow to one user. Up to 50,000
indexed candidates are allowed **before** sparse filters and percentile
sorts. Over-budget analysis returns 422 without a partial result. The
two-second deadline also applies to smaller inputs on a busy or cold disk.
For single-user analysis only, a [transaction-local setting](https://www.postgresql.org/docs/17/sql-set.html)
allows four concurrent [bitmap heap prefetches](https://www.postgresql.org/docs/17/runtime-config-resource.html#RUNTIME-CONFIG-RESOURCE-ASYNC-BEHAVIOR)
when PostgreSQL 17 reports its built-in default of one. An explicit setting
or a platform default of zero is preserved.
Bulk queries share one permit. Saturation returns 429 without queueing.
Two ordinary readers absorb short bursts with up to four requests waiting
at most 500 ms before borrowing a connection. History has an extra reserved
reader for indexed lookups and the latest completed receipts and bypasses
aggregation. A filtered page
can stop as soon as the requested rows and one lookahead match. If a
sparse filter would need to examine more than 50,000 candidates, the
request returns `422 usage_history_too_sparse`. Narrow the time range or
use the precise call or message ID where permitted. This check also
applies to a single customer's filtered history. The storage page reports peak waits.
Analysis and history filter by `consumptionPricing` independently of `pricing`. Global `group`
accepts a historical UUID, `legacy` or `unassigned`. Both reports require
current chat.use and chat Project access. Project managers and runtime.view
readers may filter by Host and instance. Worker and Task identities
require runtime.view. Exact messageId or callId
without a period searches across dates within that scope. Copy either ID
from a persisted call. In global trace the historical group choices come from
the current page, with distinct historical IDs for same-name groups. Model and Key filters
use historical identities even after revocation. Explicit from and to are ISO
local dates, end exclusive, within today and the preceding 61 report days.
This covers both the current and previous calendar month. Default 7 days. Filter scope, role
or time changes require a new boundary. Counts are by completion time. The
same projected snapshot underlies usage and independent call tracing.
First-text time includes waiting and delivery. Its split against total elapsed
time cannot identify network or upstream causes.

Runtime can read and append call rows. A reserved detail reader and a
separate storage probe keep bulk reporting out of the receipt verification
path. Optional size and age metrics can be absent during contention.

The application writes bounded scalar evidence only. It never persists
prompts, outputs, tools, session IDs, credentials or raw errors. See
[storage setup and recovery](deployment/README.md#usage-storage).

### Business reconciliation

Open **使用情况 → 业务对账** with `chat.use` and `projects.manage` on chat.
Reconciliation covers Messages and Responses. Select any retained period of up to 62 report days.
The inclusive end in the UI becomes the exclusive API end. Standard reference
value includes exact and estimated successful amounts. Each Token count has
its own sample count. Inspect missing rates, partial meters, legacy values,
failed observations and actual wallet debits separately. Historical amounts
stay at their original precision. A missing amount is unknown.

`GET /api/v1/llm/usage/reconciliation` defaults to month to date. Use `groupBy`
with `user`, `agent` or `instance`. Search, sorting, issue selection and paging
apply to the object list. Select one `user`, `agentId`, `customerKind` (direct,
other or unknown), `host` with `instance`, or `unassigned=true` for its daily
series. An agent selection lists the contributing customers. The write-once
customer affiliation and first-join checks allow attribution from user days.
Contradictory historical affiliation remains unconfirmed. The actual Host and
provider pair comes from each execution's metadata. Unattributed deliveries
remain visible even when the preferred instance was known. Existing customer
reports and supplier access keep their narrower scopes.

Every view uses full-period sums. Counts, known amounts and samples are
compared before rounding, by date and over the period. Agreement cannot prove
that the Writer captured every event or the upstream reported the right
identity. Check coverage, historical uncertainty and independent execution
evidence. A gap, pending settlement or a delayed projection remains distinct
from a disagreement. The same repeatable-read transaction includes up to
16,384 newer committed records after the published checkpoint. Larger tails
remain visibly pending. A changed period invalidates a previous report with
HTTP 409. An unrelated later period does not.

Pass `snapshot` when changing views, or the returned `cursor` with the same
list filters. For original rows pass the snapshot as `reconciliation` to
`GET /usage/history` with an optional subject, `day`, `issue` or the day's
opaque `example`. A sparse scan may return an empty page with `scanLimited`
and a continuation. Only the absence of a continuation ends that search.
Report and detail requests always check the current caller and visibility.
Use full wallet permissions for the linked [wallet reconciliation](../server_jvm/README.md#wallet-reconciliation).
Compare completed debits first across the two calendars, then compare the
wallet's completed and posted totals using out-of-period calls.

The workspace can opt into `observe=true` for a casual history first page.
A per-process cache coalesces identical authorized reads for up to five seconds
after loading, with at most 128 pages of at most 100 records. Its key includes
caller, effective visibility, resolved dates and filters. Exact receipts,
account operations, customer views, snapshots, paging, storage health and
business reconciliation bypass it. There is no refresh job or Writer callback.

### Current process observations

`GET /api/v1/llm/usage` reads one Runtime since observer initialization.
Set `xa.mass.scenarios.llm.usage-enabled: false` to install the no-op observer.
The authorized endpoint then returns `enabled=false`. Restart clears counts,
history and cursors. Every read requires `chat.use` and the chat Project.

| Query | Contract |
| --- | --- |
| `scope=me` (default) or `global` | Current caller or managers of `chat` for global. Managers of `chat` and runtime viewers can see delivered instances. |
| `view=recent` (default) or `users` | Newest completion first, or global user summaries in user ID order. Follow `nextCursor` as `cursor` with the same filters. Limit 1–100, default 50. |
| `entrypoint` | Filter recent rows by `native`, `desktop`, `responses` or historical `playground`. `desktopModelProvider` records the requested maker. The matched path identifies the entrypoint, independently of client software. |
| `model` | Filter totals and rows by the resolved model. Aliases share totals. Model counts settle on finish. Active and peak always span all models. |
| `messageId`, `outcome` | Exact filters on retained calls only. See the [public contract](../frontend/public/reference/openapi.json). |

Messages start counting after caller and Project checks, including invalid
input, access and capacity rejections. Admission assigns a Message ID before
submission confirmation. Worker binding, upstream metadata, verified receipt
and successful server flush are independent evidence. Missing upstream
metadata leaves actual provider work unknown. A completed request needs a
verified receipt and a flushed native terminal response with a stop reason.
A write failure can follow an upstream error. An HTTP 200 alone proves neither
completion nor client receipt. See [turn evidence](#turn-evidence).

For streamed responses, `nativeStop` records whether a parsed
`message_stop` was observed. A stop reason in `message_delta` alone
cannot establish completion. Pure SSE comments may follow a complete
message. A single standalone `data: [DONE]` record after a complete native
stop is consumed without forwarding. It cannot replace the native stop,
override an error or relax receipt verification. Repeated or unfinished
markers fail. Incomplete records, extra business data, mismatched event types
and malformed JSON have distinct failure reasons. The writer holds the
native terminal event until the ordered receipt is verified. It never
replays a request. A failed turn retains its observed tokens separately
and contributes no successful latency sample or affinity preference.

Personal calls retain `requestedApiProviderName` from the authorized group
snapshot at admission. The workspace shows that name on a delivered
channel only when its ID matches. Trace details keep the technical IDs.
The current account link is a lookup, independent of the historical label.

Each retained call distinguishes the client's `requestedModel`, the authorized
`model`, the Host's `upstreamRequestModel` and the native response's
`upstreamModel`. The Host reports the chosen upstream spelling with HTTP
metadata. Older Hosts and attempts without that evidence leave it unknown.
Only readers with `runtime.view` can also see `apiProvider`, `usageType`,
preferred instances, raw Worker and Task IDs. Delivered instances are also
visible to managers of `chat`. Customer reports exclude both levels. Only
actual model IDs form model totals.

Success and admission rates use finished requests. Submitted completion
uses confirmed submissions. Average duration covers completed requests.
First text measures the first flushed nonempty SSE text delta among calls
that produced one. Each native Token field keeps its last valid cumulative
value, sum and sample count. Partial calls have separate totals. Missing
values stay unknown. Counters skip unsafe additions and report lost coverage.
Neither cache savings nor billing can be derived from these fields alone.

The current-process view keeps Runtime counters separate from recent measurements.
For a recent query it follows the bounded cursors and pages the result locally.
Success rate counts completed calls over all matching retained calls. Three
measurements use completed calls with the corresponding evidence.

- First-text P90 uses the nearest rank on streaming calls with a text sample.
- Output speed P50 is the median of output tokens divided by positive
  end-to-end seconds per call, including waiting and delivery.
- Cache read share divides summed cache reads by summed ordinary input plus
  cache reads and writes. Each included call must report all three fields
  and have positive total input. A reported zero is a sample.

Call tracing uses the same records with independent filters. It groups by
the recorded Host and Provider pair, keeping calls without an instance
separate. A preferred instance, current declaration or Worker sample cannot
establish where a past input went. The observations do not measure individual
stage timings or explain candidate elimination.

The instance keeps at most 4,096 users, 1,024 global models and 16,384
user/model combinations. Coverage flags distinguish missing dimensions
from zero use. Existing counters survive history eviction. Each user keeps
up to 100 calls within a combined 10,000 references, with a separate global
window of 1,000. Retention depends on traffic. Read each scope's time bounds
and eviction count. No prompts, tool data, credentials or session IDs enter
history. Queries stay in memory. Check cross-scope totals after drain.

## Conversations and turns

### Browser Playground

After issuance choose **开始对话** to use the saved Key in this login, or paste an
existing personal secret for its selected ID. The [browser consumer](web/README.md#playground)
sends the personal Bearer directly to `/api/v1/llm/v1/messages` or
`/api/v1/llm/v1/responses`. These requests appear as `native` or `responses`
in Usage. A platform login can read personal history but cannot authorize inference.

Both public POSTs support optional request preconditions. Supply all three once
or omit all three. The browser always sends them.

| Header | Expected value |
| --- | --- |
| `X-XA-Expected-Key-Id` | ID of the authenticated personal Key |
| `X-XA-Expected-Channel` | Approved choice for this maker, model and protocol |
| `X-XA-Expected-Authorization` | Current `authorization` from the member's `GET /consumption` |

Partial, duplicate or inconsistent values fail before dispatch or charging.
These assertions grant no permissions and do not lock prices. Review changes
before a new request. Each Agent step has a separate admission, Message ID,
delivery receipt and settlement. Stopping a task preserves earlier charges.
The browser never resends a request to recover missing evidence. Use personal
Usage to reconcile the exact IDs, including after a connection failure.

## Shared model capacity

[Channel configuration](deployment/README.md#api-channels-and-resource-instances)
separates a Host's reusable API endpoint, authentication mode and model spelling
from each instance's key, model subset and parallelism. The model library
owns the [actual model identity](#actual-model-identity). Two accounts
using the same channel retain distinct `(hostKey, providerId)` coordinates.
An eligible personal key can discover a model while all its Workers are
busy or absent. A call may then reach the binding deadline.

Set `xa.mass.scenarios.llm.max-active-sessions` at startup (default 64, range
1–4,096). It limits reservations across all models and callers on one Runtime.
Both JSON and SSE hold a slot until the HTTP writer exits or a failed submission
releases it. At capacity the application rejects new calls with HTTP 429.
Check `maxActiveSessions` on the read-only Configuration page or through
`GET /api/v1/llm/configuration`. The setting leaves Worker count, per-Provider
parallelism, stream buffers and the RPC supply declaration unchanged.
The optional [high-concurrency overlay](deployment/README.md#high-concurrency)
also changes HTTP thread execution for a dedicated Runtime.
The separate `candidate-count` (default 32, range 1–1,000) belongs to the shared
Channel declaration. Use a fresh test scope for changes to that declaration.

Use exact, case-sensitive IDs up to 128 characters. Each slash-separated segment
contains letters from the ASCII alphabet, digits, underscores, dots or hyphens.
Empty segments, `.` and `..` are invalid. The full ID (for example
`organization/model-version`) goes into the query and private handoff.
After binding, the Handler checks the instance's model set and uses its channel
mapping to change only the top-level model string. An identical name sends the
original text, preserving escapes. With a different name the new token can grow
by at most 127 bytes in the outbound HTTP body. The Runtime still meters raw
and alias-resolved input before private handoff. A different name reported by an upstream remains visible in the
Playground and does not establish model equivalence.

One channel template can map any combination of Messages, Responses and
[Seedance](video-api/README.md#enable-a-video-channel). Text and video
use separate instances under that same channel ID. The video switch applies
only to video models. Pausing generation keeps existing tasks accessible
and leaves granted text models usable.

Each text instance holds one upstream credential and one `maxParallel` budget.
Its `modelsByProtocol` lists the actual models enabled on each native route.
Every replica advertises the same exact pairs as JSON arrays in
`chat.messages.models` and/or `chat.responses.models`. The Host derives
`chat.models` from their union (at most 100 distinct actual models).

[TARGET collection matching](../worker_matching_jvm/README.md#target-collection-dimensions)
requires the actual model in `chat.models` and the Server-qualified channel
in `apiProvider`. For a multi-protocol channel a text call also requires membership in
the requested `messagesModel` or `responsesModel` dimension. A Worker offering
Messages for Flash and Pro and Responses for Flash can never serve
Responses for Pro. Previously approved single-protocol Workers can continue
using their original model dimension. A protocol expansion requires an
upgraded Host. The Server checks the current grant and actual Worker again
before private delivery. The Host uses the specified route and checks the
instance scope before sending credentials. At startup XA LLM validates the
[query binding](deployment/README.md#resource-admission) and shared refill
target. The model library also validates queries on catalog updates.
Discovery and configuration reads leave the RPC Task
unprepared. A Host can register later. Registration advertises capabilities,
Matching qualifies candidates against the active constraints, and a verified
receipt provides evidence for one execution.

For example, suppose two Workers offer A and B and one offers B and C,
all on the same qualified channel. A can use two slots, B three and C one.
There are only three slots altogether. The shared refill target reserves
no slots for a model or channel. A full inventory can still omit a rare
model. The Providers page shows a separate, bounded Worker sample.

For authorized operators, [Worker Preview](../server_jvm/README.md#runtime-views-and-scheduling-control)
identifies the registered supplier independently of Host names and channel
approval. A registration without a bound user is not a second supplier.
Keep it in the raw sample and the overview's registration details, outside
instance and model supply. The built-in and remote management tabs only
surface reviews relevant to their own resources. When a Host name spans distinct registered suppliers or overlaps
built-in and external resources, review the individual Worker IDs and owners
before attributing capacity. Conflicting and unresolved rows stay separate
from confirmed instance rollups. The sample cannot establish total capacity,
Manager control or the supplier of a historical call. Keep deployment names
unique. The observation does not change registration, affinity or management
targets.

With personal consumption and global definitions enabled, the inference
service opts into [managed refill](../server_jvm/README.md#managed-refill).
The shared candidate-count remains the original service declaration.
Operators can adjust it and cover actual models, qualified global channels
or combinations from the [Pool console](../frontend/README.md#online-refill).
This leaves service rotation, Key choices and delivery checks unchanged.
The Manager channel has no Pool declaration and stays outside this policy.

Use one instance for a shared budget. When several instances draw on the
same subscription, allocate parallelism explicitly. To change the supported
models, create a replacement instance. Restarting an unchanged instance
preserves its registration coordinates.

## Session Provider affinity

A Host manages one or more Providers. A Provider is identified by
`(hostKey, providerId)` within the trusted Group. Its Workers share one model
set and one concurrency budget. Sharing an upstream account across Hosts
does not merge Provider identity, quota or cache state. Each model request
is one independent TaskItem. While the client runs a tool or the user thinks,
the Session holds no Worker lease.

Every Messages call uses ready-stock weighting by default. A trusted deployment
can [enable affinity](deployment/README.md#optional-provider-affinity) for all admitted
models through its existing TARGET declaration. Verify equivalent usage, billing
and data access terms for each interchangeable supply. The application still
checks Project access, identity, model and selected channel first.

| Request | Choice among candidates matching the model and channel |
| --- | --- |
| No affinity or no session | Weighted draw without saving a preference (`independent`) |
| First request for a session and model | Random by ready candidate count (`initial`) |
| Preferred Provider has ready inventory | Any of its Workers (`reused`) |
| No ready preference | Weighted draw from remaining eligible stock in the same take (`borrowed`) |

[Matching](../worker_matching_jvm/README.md#target-item-ordering) weights eligible
buckets by ready entries and keeps FIFO within each. Within a qualified channel, multiple instances can share a bucket. With the Provider
dimensions, two Providers with one and two ready entries have a 1:2 draw
ratio regardless of configured capacity. Bounded refill can hide supply.
Borrowing alone cannot establish upstream saturation.

Claude Code and OpenCode use their native session headers. Responses prefers `thread-id`, then `session-id`, then `X-XA-Session-Id`. Other clients can
send `X-XA-Session-Id`, which stays at Runtime. Playground generates one per conversation. The key includes the
authenticated caller, Project, personal Key, selected channel, protocol, client header kind, session and resolved model.
Aliases share one preference. One Runtime retains up to 4,096 keyed digests
in access order, including pending first calls. Entries expire after 30 idle
minutes. Eviction and restart forget the preference.

The first verified delivery wins. Messages needs a nonempty stop reason and, for SSE, a native message start and final stop. Responses needs the completed event. Concurrent later
completions, temporary borrowing, failed writes and detached writers cannot
replace the preference.

`X-XA-Selection` describes the decision before the terminal receipt.
With affinity enabled, callers with `runtime.view` also receive `X-XA-Provider` and, when applicable,
`X-XA-Preferred-Provider` in `percent-encoded-hostKey/providerId` form.
The protected call trace can identify the executing Host and account from
valid Worker metadata even when affinity is disabled. Independent calls
still carry no preference. An absent identity remains unattributed.
The Host supplies the same pair used for registration in the receipt-covered
metadata. These fields describe trusted declarations on a verified Worker
connection. They confer no access and prove no upstream cache savings.

## Data path and execution

| Step | Decision and evidence |
| --- | --- |
| Messages or Responses entry | Validate request shape and access. Resolve an exact alias to its configured model before selection. Preserve native system instructions, tools, content blocks and generation options. |
| XA LLM selection | Use the actual model, required global channel and optional Provider preference for one Item on the lazy service-owned RPC Channel (default `project-rpc-llm-inference`). Tool results travel in a subsequent client request. |
| XA Mass | Matching evaluates generic attributes in `chat-model-target`. Pacer dispatches, Kernel claims, Server binds the route. Only that verified route receives the private input in its Command copy. The Item holds a one-use opaque reference. |
| [Host Handler](worker-host/src/provider/java/com/xa/mass/worker/javase/ChatStreamingHandler.java) | [MessagesProvider](worker-host/src/provider/java/com/xa/mass/worker/javase/MessagesProvider.java) checks the actual model, resolves the channel spelling, applies the instance's credential and sends one HTTP request. The first ordered fragment carries private HTTP metadata, later fragments carry UTF-8 body data. Cancellation targets that Call. |
| HTTP writer | Interpret the native response and wait for Server receipt verification before flushing JSON, `message_stop` or the held Responses tail. HTTP errors retain the upstream status with sanitized content. A broken committed stream can emit an error only while writable. |

The [local Server streaming API](../server_jvm/README.md#local-streaming-rpc)
handles the connection, ordered fragments, cancellation and TASK receipt.
A private definition fixes the event and dedicated Group. Each Item has a
five-second TTL. The binding wait is five seconds, followed by the remaining
Command lifetime. The writer accepts fragments synchronously into bounded
application buffers and holds its reservation through final output.

The application interprets client headers, upstream HTTP and native completion.
Host, Provider and Worker identities, capacity and scheduling retain their
own meanings. JSON also uses the existing streaming execution and ordinary
terminal Report. The platform does not parse SSE.

The [Server Result probe](../server_jvm/README.md#managed-task-call) batches
observations by Task. Each reserved request has one observation. Write notices
accelerate periodic checks. Data, termination and Result handoff wake its writer.
An uncertain take ends observation. Detecting reader departure requests
cancellation, sometimes only on a later write. Closing the writer and returning
the Worker are independent. See the [delivery contract](../transport/worker-delivery-contract/README.md#streaming-task).

## Turn evidence

| Observation | What it establishes |
| --- | --- |
| `X-XA-Message-Id` | Correlation assigned during admission, before submission finishes. It does not prove binding. |
| `X-XA-Worker-Id`, selection and authorized Provider headers | The observed route and selection. Headers can precede a later stream failure. |
| Host `completedCalls` | Local HTTP 200 read to EOF. Check the origin separately for actual occupancy. |
| Runtime `Messages verified` | The writer verified the platform receipt. This log precedes final status, payload and write checks. It can exist for an upstream error or a failed final write. |
| Consumer JSON or complete SSE | Inspect the response, native stop reason, observed timing and returned usage. A prefix or HTTP 200 alone cannot establish success. |
| Task outcome, cache and cost | Check the result independently. Compare supplier usage and billing separately from Worker reuse or Provider affinity. |

Match the identifiers across available evidence. On Stop verify upstream
termination and a subsequent execution independently. Keep prompts,
responses, raw session identifiers and credentials out of Redis and proof summaries.

## Deploy on two machines

Follow [the shared Runtime and resource Host guide](deployment/README.md), also shipped
at `examples/xa-llm` in the standard Runtime ZIP. Boot hosts the inference API
alongside the separate Messages and Batch Checks applications. The site shares the platform identity and
Project checks. The independent Host connects to the Server for Prepare and the Adapter
for WSS. Only the resource machine needs the model containers or the Host installation.
The Runtime can serve its application catalogs before that machine comes online.

## Built-in Host

Use [managed supply](deployment/README.md#managed-supply) for a trusted Host in
the Runtime JVM. An existing [built-in declaration](deployment/README.md#built-in-host)
can be imported once as read-only supply. Both load from PostgreSQL on restart. Use a distinct stable Host key for each local and external
installation. Both deliver the same private inference event through the same
pool. Model queries and affinity have no Adapter preference. A local Provider
shares one HTTP client and streaming Handler across its Workers, even for
multiple models. Authentication and native HTTP execution come from
`worker-host/src/provider/java`, compiled by both builds. The independent Host
still builds from the standalone SDK. Boot has no dependency on its launcher.

The local Host shares process memory, credentials and failure exposure with the
Runtime. Choose a separate Host when the model requires machine isolation.
The built-in Adapter registers one-based ordinals under
`xa-llm/<hostKey>/<providerId>`. The configured count, installed routes,
retained registrations, scheduling eligibility and in-flight calls can all differ.
A sample can include older registrations. See the [controlled proof](acceptance/README.md#built-in-supply).

## Remote Host management

Enable [online management](deployment/README.md#remote-instance-management)
to expose the [local lifecycle controls](#worker-ownership-and-lifecycle).
[HostController](chat-api/src/main/java/com/xa/mass/shortsse/HostController.java)
checks the registered supplier, `hostKey` and client coordinate before
targeting the Manager's `workerId`. A matching deployment name cannot
redirect a command to another Worker.

Open **模型服务 → 远程 Host**. Expand the intended Host under its supplier
and Manager Worker ID. Registration and the latest scheduling observation
are separate from a successful RPC receipt. A newly reconnected Manager may
still be waiting for its previous scheduling hold to expire.

Choose **停用并调容** or **调整并发**. Models are read-only.
Wait for active streams and terminal sends to drain. Set
one shared concurrency budget. **保存修改** leaves the account disabled.
Choose **启用实例**, check the connection count, then use a permitted
Playground turn and Message ID to verify real execution. Closing the panel
does not reverse a stop. After a conflict or lost reply, **重新读取** replaces
both the model selection and capacity with the Host's current revision. Check
the result before editing again. **更新状态** keeps an unsaved draft only
within the same process and revision.
File declarations and sampled Workers remain available separately.

## Standalone Worker Host

Download only the versioned Host ZIP and checksum for a Java 21 machine with
an existing Messages origin. Follow the [kit instructions](worker-host/packaging/chat_host_assets/README.md)
and copy the [remote example](worker-host/packaging/chat_host_assets/worker.example.json)
to a private `worker.json`. Choose a stable unique `hostKey` and supply the
Worker Provider access key by file. Keep the [two-image installer](worker-host/packaging/chat_host_assets/reference/README.md)
for the optional Qwen deployment.

```sh
java -jar llm-worker.jar --config worker.json --check --channel-review
# Obtain channel approval for the supply user and reviewed configuration.
java -jar llm-worker.jar --config worker.json
```

The offline check prints the Host key, authentication modes, Provider IDs, models
and slot counts. It reads local credential files without writing status or making
network calls. Open [Providers](#console-workspace) with observation access to inspect
sampled channels grouped by Host and Provider. Missing coordinates stay
unassigned. Duplicate coordinates are flagged and distinct Worker IDs still
count separately. Use Runtime observations for individual Worker state.

| Mode in the status snapshot | Host configuration | Runtime |
| --- | --- | --- |
| `provider` | `providerAccessKeyFile` points to a private UTF-8 text file with one XA Mass key, optionally ending in LF or CRLF | HTTPS Worker gateway with Provider admission |

Set `requireQualifiedChannels: true` in the reviewed Host file. Set `runtimeApiBaseUrl` to the Worker origin (for example
`https://workers.example.com`) and `providerAccessKeyFile` to `./provider.key`.
In **用户管理 → Worker 授权**, grant the Supplier `chat-workers` for inference.
Grant `llm-host-managers` separately for remote management. A Host running both
needs both grants. Issue one platform access key. No Project grant or new role
is required. These grants alone do not authorize model consumption or a channel.

In a dedicated Chat deployment set Runtime `xa.mass.worker-provider.group-id`
and ingress `provider_group` to `chat-workers`. Exclude that Group from the Basic
`worker_groups` list. For [remote management](deployment/README.md#remote-instance-management)
use the two explicit Provider groups in the Runtime and ingress instead. Keep
other deployments' existing Group and credentials intact. See the
[Server admission contract](../server_jvm/README.md#external-worker-providers) and
[Worker ingress](../distribution/server/src/main/dist/examples/staging-ingress/README.md).
Provider credentials authenticate HTTPS Prepare and each same-origin WSS connection.
The Host reads credentials at startup. Remote edits validate the local files
again. Stop the Host before rotating its credentials and restart it afterwards.
Key revocation applies to new requests and physical connections. WorkerGroup
grant withdrawal only blocks subsequent Prepare. Registered Workers retain
the approved route until the channel approval or another routing fact changes.

Each replica admits one upstream attempt at a time. Set `maxParallel` to the number of slots
dedicated to the Provider. The local Compose helper reads these counts from the same file.
Host configuration uses the Java Simulator's maximum of 15,000 inventory entries as a guard
before expanding replica lists. The exercised reference topology contains three replicas.
For Responses use a [linked Bearer channel](deployment/README.md#responses-supply).
For Messages use a loopback `http://127.0.0.1:<port>/v1/messages` or configured HTTPS endpoint.
Uncredentialed HTTP is restricted to that loopback path. Remote models require
`apiKeyFile` and explicit `bearer` or `x-api-key` authentication.
Set `awaitHealth: true` to wait for a local Provider's initial health check.
The default is false. A later outage affects requests on that
Provider. By default one [Java Worker Manager](../transport/java-worker/README.md#replica-definitions)
per Host shares SDK resources. Online management uses one per enabled instance
to withdraw or rebuild its replicas independently, plus a separate management
Worker. The Host prepares ready Providers independently in waves
of up to 100 stopped replicas. Allow both `workers:prepare-batch` and WSS at the Worker
gateway. Size its connection limits for actual replicas. Each replica has one physical
connection and an independent streaming slot.
Transient loss cancels the old attempt. The SDK reconnects to the prepared Endpoint without a
second Prepare. The external Host retries temporary Prepare failures per replica. Both paths
use the same [stepped policy](../transport/worker-core/README.md#client-boundary) with separate
counters, including the Manager Worker. After failure `n`, the delay is
`500 ms × ceil(n / 5)`. Failures 1–5 wait 500 ms each and failures 96–99 wait 10 seconds
each. The 100th failure stops the replica. The 99 waits total 8 minutes 35 seconds
before request time and scheduling overhead. An open socket resets the Prepare count.
The SDK resets its count after 10 seconds of stable connection.
Explicit cooldown follows the Runtime deadline. Prepare rejection stops the replica immediately.
Endpoint exhaustion does not start another Prepare loop.
A Host process failure disconnects all its replicas.

The streaming SDK uses a 20-second WebSocket Ping interval. This protects idle
connections independently of the configured execution window.
See [connection liveness](acceptance/README.md#connection-liveness) for the
Worker tests and the scope of the installed dual-model idle check.

The [Chat Handler](worker-host/src/provider/java/com/xa/mass/worker/javase/ChatStreamingHandler.java)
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
File paths resolve relative to the configuration. Keep that directory private.
Move legacy inline credentials to protected per-instance files before migration.
Unauthenticated local services must be explicitly reviewed. These model keys never authenticate Worker registration. Separate machines can
share a supply user with distinct Host keys. Use separate users for independent revocation.
Within a scope and Group, a Provider user's registration keys preserve IDs across restarts
and key rotation. Another user or a change from Basic to Provider uses a separate identity
namespace. No historical Worker records are rewritten.

## Interactive Preview

Follow [Preview launch](../distribution/server/PREVIEW.md#console-chat). A default
Preview uses a controlled Messages endpoint with the `preview-chat` model.
Open `http://127.0.0.1:18500/llm/` on the Runtime machine, using the printed port if
overridden. The same origin serves personal Key management, Playground, Usage and
the local client base `/api/v1/llm`. The platform checks the request origin before
login. Model grants, member enrollment settings and upstream access rules still apply.
Use `--chat-upstream-config` or `--chat-reference-config` for one or two local servers.
The normal Runtime enables XA LLM via `xa.mass.scenarios.llm.enabled`. No Qwen
image is needed for a standalone HTTPS deployment.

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
the SDK's local TLS fixture. It observes both Web entries before connecting the
three replicas. The official Anthropic SDK uses the Console HTTPS origin. The Host uses the separate
Worker origin. For Preview regression replace the last line with
`--preview-zip "$PREVIEW_ZIP" --preview-receipt "$PREVIEW_RECEIPT"` from the
Candidate Preview Archive (`archive-verification.json`). Supply exactly one pair.

Read `build/consumer/reference/summary.json`. Check `anthropicSdk`, `runtime`,
`hostJarSha256`, `modelByWorkerId` and `turns`. Per-model records carry the HTTP
response identity, timing, text digest and stop reason. The digest covers visible text
only. The Gateway verifies the separate internal receipt over its ordered data before
emitting `message_stop`. Compare model IDs to verified Worker properties and
`providerPromptTokens` deltas. A client close provides no final stream verdict.
The [quick single-model run, controlled Fake and browser walkthrough](acceptance/README.md)
remain available.

## Implementation

| To change | Source |
| --- | --- |
| SDK evidence and HTTP/SSE acceptance | [SDK client](acceptance/sdk_evidence.py), [client checks](acceptance/README.md#client-evidence) |
| Admission and delivery | [Shared execution](chat-api/src/main/java/com/xa/mass/shortsse/InferenceGateway.java), [Messages](chat-api/src/main/java/com/xa/mass/shortsse/MessagesResponse.java), [Responses](chat-api/src/main/java/com/xa/mass/shortsse/ResponsesOutput.java) |
| Resource selection | [Catalog and queries](chat-api/src/main/java/com/xa/mass/shortsse/ChatResources.java), [Provider preference](chat-api/src/main/java/com/xa/mass/shortsse/ProviderAffinity.java) |
| JVM Host, replica lifecycle and model calls | [worker-host](worker-host/src/main/java/com/xa/mass/worker/javase/ChatWorkerHost.java), [Host packaging](worker-host/packaging/chat_host_release.py) |
| Workspace, resource and scheduling views, read-only configuration | [web](web/src/LlmWorkspace.vue) |
| Conversations and Playground diagnostics | [Chat](web/src/chat/ChatPage.vue) |
| Pinned Qwen3 images, Compose and the controlled Fake | [providers](providers/compose.yaml) |

The application owns its [Java 21 Host build](worker-host/build.gradle). In the platform checkout
`:scenarios:chat-jvm` builds the API and delegates `chatWorkerJar` to that same Host recipe
using the source Java SDK. The Console builds the UI with its existing pnpm installation. Boot enables Chat,
Matching supplies candidates, Pacer schedules and Kernel claims the execution.
Distribution packages the Preview and the release artifacts.

## Verification

[XA LLM Hourly](acceptance/README.md#quality-and-cost) measures task outcomes,
usage and cost per success. The [mixed delivery Nightly](acceptance/capacity/README.md#mixed-delivery-nightly)
measures complete task delivery and short stream throughput on main. Use [capacity and scale experiments](acceptance/capacity/README.md)
for focused resource questions. Keep these results separate from client acceptance.

The frontend covers model selection, the logged-in conversation store and incremental response
handling. The [Chat Provider proof](../doc/testing/proof-registry.md#chat_provider) runs a
[cross-Host repair](acceptance/README.md#consumer-repair) on the standard Runtime ZIP.
The Release Consumer verifies the standalone kit and both real models. The PR task’s isolated
Redis command witness checks the synthetic input marker and test credentials. Use the
[development walkthrough](acceptance/README.md#browser-checks) for conversation
switching, cross-Worker continuation and Stop. The six deterministic transport and lifecycle cases
run in [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary).
