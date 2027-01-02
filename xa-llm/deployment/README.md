# XA LLM on a shared XA Mass Runtime

The platform serves the XA LLM workspace, Anthropic Messages and OpenAI Responses
alongside the Console. The independent Java Host connects to the Worker
origin for HTTPS Prepare and WSS. A built-in Host calls upstreams from the
Runtime itself. Both modes can serve the same model pool.

These deployment instructions use the public HTTPS gateway. For local development,
the [Preview launcher](../../distribution/server/PREVIEW.md#console-chat) provides
a same-origin HTTP workspace on IPv4 loopback. The [platform entry](../../server_jvm/README.md#http-ingress)
enforces transport and browser origin. This has no effect on Worker credentials,
WSS or `upstream-access`.

| Caller | Address | Credential |
| --- | --- | --- |
| Console or workspace | `https://<console>/llm` | Platform login for management and personal key issuance |
| Messages client | `https://<console>/api/v1/llm` | Personal API Key selecting a channel granted to an enabled user group |
| Codex client | `https://<console>/api/v1/llm/v1` | Personal API Key selecting a Responses channel |
| Worker Host | `https://<workers>` | Supply user's Provider key |
| Host's Responses Handler | Explicit URL ending in `/responses` | Bearer credential on the Host |
| Host's Messages Handler | Full upstream URL ending in `/v1/messages` | Origin credential held on the resource machine, if required |

Keep these credentials separate. A platform supply user authenticates Worker
registration. A Host's logical Provider declares models and shared parallelism.

For Release Preview follow the [single upgrade and acceptance path](../../distribution/server/README.md#external-host-handoff).
For a managed installation start from the verified Runtime ZIP's
[deployment guide](../../distribution/server/src/main/dist/DEPLOY.md). Select the required
supply modes and reference the independent master key. Configure models, groups,
personal keys, provider instances and approvals through the workspace. Keep Remote
Host credentials on the Host. The [dedicated member](../../distribution/server/src/main/dist/examples/xa-llm/README.md#prepare-an-acceptance-member)
can be managed by the installer with explicit per-upgrade consent. It checks
the approved external Workers for connectivity and scheduling eligibility.
Candidate stock belongs to failure diagnostics. Idle services can have an empty
pool. Normal deployment makes no candidate-pool requests. Only missing,
unattempted calls can run. Existing send intents use committed Usage. A completed
installation reuses the two receipt IDs and leaves the temporary member disabled.
[Member calls](../acceptance/member_calls.py) is shared with CI. The installed
client owns temporary authorization and receipt recovery. Supply checks read
the actual Host inventory. See [recovery](../../distribution/server/src/main/dist/DEPLOY.md#recover)
for independently approved evidence after a confirmed HTTP failure.
The catalog alone cannot serve requests. Configure [personal consumption](#personal-consumption),
[qualified channels](#qualified-channels) and the intended supply. Configure
[remote management](#remote-instance-management) only where needed. The
Provider user authenticates each Worker. The Host key identifies a deployment.

For the [Seedance service](../video-api/README.md), configure the
[qualified host dimensions and group access](../../distribution/server/src/main/dist/examples/xa-llm/README.md#video-service).
The personal client base URL is `https://<console>/api/v1/llm/ark/v3`.
Video uses managed built-in instances exclusively.

## Usage storage

Check [Service points](../README.md#service-points) separately from reporting freshness.
Stop new paid work and verify no reserved or waiting settlements before taking a release
recovery point. Confirm the deployed model reference and rates for each charging group.
Never refill a balance from a daily report or resend an inference to repair a missing receipt.

In **使用情况 → 存储与消费结算**, check global paid admission separately
from reporting health and individual metering pauses. The existing manager endpoint
GET /api/v1/llm/usage/storage shows the following.
- In-flight calls plus completed, unconfirmed calls share 2,048 places. The five-second
  age limit applies only to completed work. Queue pressure can independently stop admission.
  Check available Writer capacity, database latency and Run ownership as indicated.
- A local pause affects one actual model, channel and output mode. Refresh to check its
  remaining time. Use **查看相关调用** for the last 15 minutes. An instance on a receipt
  identifies where the call ran. It does not establish responsibility for missing prices.
- Compare the reported cache usage with the installed reference version. Correct a missing
  unit price through a reviewed reference deployment. For missing token evidence, inspect
  the provider response format and final stream usage. Reopening admission does not fix
  a missing price or guarantee a valid upstream response.
- The latest 20 combinations are shown. Recent diagnostics expire after ten minutes
  and retain at most 256 combinations independently of active protection. Inspect
  persisted call details for earlier events. No automatic provider changes occur.


For Release Preview enable **applications.llm.refresh-model-reference** in
deployment.yaml. A new release fetches the models.dev catalog once before
Drain. The installer validates and filters it, writes a versioned file outside
the release and pins the source digest, file digest and UTC date in the
operation. Retry with the same configuration after an interrupted download.
A resumed operation reuses its confirmed file. Preserve the file for rollback.
Other installations can use the bundled offline copy. Boot reads the selected
snapshot once at startup. There is no scheduled sync or inference-time lookup
over the network.

The [admission and pricing rules](../README.md#personal-api-keys) apply
to each authorized group and global channel in points. Before upgrading, see
the [V7 compatibility boundary](../../distribution/server/POSTGRESQL.md#group-pricing-cutover).
After migration check one existing grant at 1×, a known historical standard
amount and the absence of consumption values on pre-V7 calls. New calls
capture the group's effective multiplier. The model list and personal Key
editor can display eligible prices even with `usage-enabled: false`.
That switch still disables recording. Remote Hosts need no price settings.

The llm schema stores immutable per-call price and usage facts and a recovery marker. The bounded writer submits batches asynchronously.
[PostgreSQL operations](../../distribution/server/POSTGRESQL.md) describes initialization,
role separation and restoration. Keep the original deployment identity and master key.
```yaml
xa:
  mass:
    scenarios:
      llm:
        usage-enabled: true
        usage:
          reporting-zone: Asia/Shanghai
```

Do not expose the database login to a client or provider. Protect all backups as
private consumption data. Keep the master key in independent secret storage.

Check **使用情况 → 统计存储** for delays and incomplete periods. The writer
queues up to 8,192 records, batches up to 100 over 100 ms and retries a
batch by call ID. Queue exhaustion or a failed batch loses observations.
A Usage write failure alone leaves the in-memory observer and inference running.
Inspect free space, schema and deployment ownership. Loss of Runtime ownership
halts new admissions. If the last stop was unconfirmed, reopening marks the
potentially affected window.
A timestamp range does not measure the number of lost calls. Visible statistics
may lag a response. Refresh after commit. Monitor growth and free space.
There is no automatic purge.

V9 creates `llm.usage_user_day` and `llm.usage_rollup_state` without
rewriting calls. V19 adds final-output and conditional-price evidence, a
separate standard pricing reason, actual instance days and the historical
coverage boundary. Ordinary Usage reads the recent window. [Business
reconciliation](../README.md#business-reconciliation) can read any covered
62-day interval. An exact call or message ID can still search across dates.
Plan disk space for continued growth, WAL, temporary files and recovery copies.

One background consumer starts with the committed high sequence. It scans
the initial prefix in descending (finished, sequence) order and publishes
complete recent dates first. It alternates older batches with new sequence
ranges, including late completions. Both dimensions commit with their common
checkpoint. `rollup.coveredFrom` shows the earliest published day while older
dates are building. The wallet normally shares this batch. Its own checkpoint
can continue during a business rebuild or rollback. Check `rollup.walletThrough`
against wallet progress when diagnosing catch-up. The single writer
takes its state row before allocating sequences. Sequence gaps are harmless.
Each transaction merges up to 16,384 calls and advances its checkpoint.
Notifications coalesce until a second of quiet, 240 seconds or a batch.
Idle consumers sleep. A delayed writer takes priority. A rebuild or an
unavailable aggregate leaves raw history and inference independent.

Inspect `GET /usage/storage` with the administrative session. `status`
describes call storage and `rollup` describes the separate projection.
With a verified backup and stopped Runtime, a migrator can invalidate just
the derived checkpoint by deleting the singleton in `llm.usage_rollup_state`.
Restart rebuilds the projection, as does a change of reporting zone or
projection format. No call or rate is changed. Wait for the original
checkpoint to catch up before comparing counts and amounts at that boundary.

Stop new admissions and drain the writer for an upgrade recovery point.
Verify row counts, original price snapshots, call IDs and existing gaps after restoration.
A release without durable Usage contributes no historical facts. Disabling Usage
suppresses collection and leaves existing rows alone.

## High concurrency

For a dedicated XA LLM Runtime the optional `high-concurrency.yaml` overlay
enables virtual HTTP threads and raises the shared application admission
limit to 2,048 sessions with a 4 MiB aggregate output queue. Append its absolute file URI **after** the normal
Runtime and LLM configuration in `spring.config.additional-location`. Keep
the overlay separate so removing it and restarting restores the previous
settings. Do not enable it globally on a shared installation without
checking the other applications. The HTTP executor changes for the entire
process. Review the effective `maxActiveSessions` on **配置观测**.

The [mixed delivery Nightly](../acceptance/capacity/README.md#mixed-delivery-nightly)
uses its own limits for 400 Workers, a bounded load generator and a simulated
8 ms origin. It records the client and server refusals separately. Use the
same cold-start check before resizing a dedicated Runtime. More admissions can
increase binding waits when CPU or supply is already saturated. The example
overlay and the test budget leave the packaged defaults unchanged.

An admitted JSON or SSE request holds a session through response delivery.
Admission capacity does not provide Worker slots, candidate coverage or
memory. Keep the input and stream budgets independent. The overlay leaves
the Task's `candidate-count` and the platform's dispatch policy unchanged.
Use a fresh scope for a different candidate declaration. Test cold starts,
slow readers, insufficient supply and overlapping long requests before
sizing a deployment. Watch binding deadlines, stream overflows, successful
receipts, client completion, first text latency, open descriptors and memory.

Set `xa.mass.scenarios.llm.max-queued-output-bytes` to an integer from
262144 (the default) through 8388608. This [Server stream queue](../../server_jvm/README.md#local-streaming-rpc)
charges each pending or currently written frame its UTF-8 size plus 64
bytes. The limit applies to all streams together. The 32 KiB frame and
64 KiB per-stream limits stay in force. The example's 4194304 bytes
allow overlapping bursts such as 1,000 concurrent 2 KiB frames. There is
no upfront allocation. Object overhead and application buffers cost
additional memory. An overflow can interrupt a response after the upstream
has started. Do not automatically replay it.

For an example with five independent supply users, each running one
100-slot Remote Host with management enabled, merge the reviewed fields
of `high-concurrency.ingress.json` into the private **deployment JSON**
before rendering Nginx. This fragment changes only numeric limits. Keep
the site's own addresses, groups, TLS files and authentication. Review
the increased request rates for both origins, especially for shared NAT.
Use lower values where the traffic and restart burst permit.

| Budget | Example | How to size it |
| --- | ---: | --- |
| WSS per verified user | 128 | Sum enabled inference slots and one Manager per managed Host for this user, plus reconnect headroom |
| WSS across the Worker origin | 640 | Five times 101 connections, plus headroom and any other Worker groups |
| Nginx connections per process | 8,192 | Include both sides of proxied WSS and HTTP connections |
| Open files per Nginx worker | 8,192 | Also check the service and OS limits for the gateway, Runtime and Hosts |

More keys for one supply user do not split the per-user limit. A Manager
continues to need a connection with every inference instance stopped.
Re-render and validate the gateway when changing these settings. Retain
the original private configuration to reverse the change. These inputs
are starting points for measurement, not a throughput guarantee.

## Long Messages

The default [Messages input budget](../README.md#messages-input-admission) is
4 MiB per entity and 32 MiB total during admission and delivery. This admits
eight full-size inputs together when all other admission checks pass. Existing
explicit byte settings remain effective. If only the total is configured below
4 MiB, explicitly set a smaller per-request limit before upgrading.

For a dedicated long-context installation, the following optional overlay
allows a single 32 MiB request with the default total budget.

```yaml
xa:
  mass:
    scenarios:
      llm:
        max-request-bytes: 33554432
        max-inflight-input-bytes: 33554432
```

Apply at startup and check the effective values in Configuration. Re-render the
packaged ingress when upgrading. Its Messages path accepts up to 32 MiB.
Review any outer proxy limits and the actual upstream before increasing budgets.
The JSON wire envelope can expand substantially with quotes and backslashes.
Allow heap headroom on the Runtime and every eligible remote Host. Test one
representative request on each path before adding concurrency. The input budget
ends at handoff. It provides no bound on retained Worker-side requests.

For HTTP 413, check the gateway size error, whether XA LLM issued a Message ID
and any upstream status in Usage. Shorten history, compact tool output or remove
attachments. A local 429 before submission can indicate concurrent byte pressure
or occupied sessions. Token context, binding wait and output queues are separate.

## First day and continuing operations

Start with the standard Runtime ZIP and the packaged XA LLM deployment
example. For a repeatable, synthetic run see [Operator Journey](../acceptance/README.md#operator-journey).
The experiment builds a private HTTPS entry and a test supplier. The
example names below describe that isolated installation.

1. **Prepare the installation.** Configure a private administrator seed,
   an isolated Redis scope, the chat Worker Group and TARGET, and both
   web entries. Enable
   [global definitions](#global-definitions), [personal consumption](#personal-consumption),
   [managed supply](#managed-supply), [member creation](#member-creation)
   and [cooldown](#instance-scheduling-cooldown) with their documented
   storage and access requirements. A fresh installation can start with no
   models, supplied resources or user groups. Register models online.
2. **Connect the first subscription.** Switch from Console to XA LLM and
   open **模型服务 → 服务概览**. Choose **自定义服务** under the setup options.
   Set Subscription, the reviewed HTTPS Messages target, Bearer authentication
   and maker `fiction`. Map `lab-flash` and `lab-pro` to `fake-flash` and
   `fake-pro`. The channel form can register those models in one workflow.
   Review the target before providing the test credential. Select both models
   and four shared slots. Saving leaves the account disabled. A confirmed
   verification may incur one charge. Enable separately and check installation.
3. **Invite a member.** After enablement use **开放给团队** or open **用户与授权**.
   Create Developer with the intended model subset, review and confirm.
   For agent onboarding, authorize the Developer group and have Alice
   [activate from her own browser](../README.md#customer-operations).
   Only Alice receives her login Key. For direct enrollment, **开通新成员**
   issues a one-time login Key for private delivery. A delegated creator
   can only grant their own enabled group. Use **成员分组** for existing members.
4. **Try the service as Alice.** Sign in at `/llm/`. Choose Flash and **开始对话**,
   check the offered scope and issue a Key. Save the one-time token. Continue
   to Playground, check the channel, send and open **查看本次调用**. Match
   the model and Message ID. Use **接入应用** for client configuration.
5. **Operate.** Add another subscription to the existing channel with
   its own credential and shared capacity. When changing membership, check
   which selections each key will lose. A group default only preselects a
   choice. Alice must select a replacement for a removed channel on her
   own key. Start a fresh conversation after switching. When replacing a
   supplier key, stop intake, wait for drain, update and enable again.
   Check the next model call. For unclear writes reread the directory
   before any new attempt. Use [quota-driven supply](#quota-driven-supply)
   to inspect capacity and cooldowns. Manual holds require separate review.
6. **Resume and retire.** Stop the Runtime after active calls finish.
   Retain the original installation, private keys, directories and Redis
   scope. Restart once. Check previously stopped accounts stay stopped,
   enabled accounts resume, and an existing consumer key can still call.
   Usage and Session preferences start afresh. Remove membership to
   suspend access or permanently revoke a particular personal key.
   Verify the denied operation and an unaffected member separately.

For online supply changes use [Pool management](../../frontend/README.md#online-refill)
with a writable control plane. Keep the original candidate-count and logical
channel ID stable across restarts. Verify policy adoption and actual readiness
separately, including after a Task rotation.

## Responses supply

A single API Provider can expose any nonempty subset of Messages, Responses
and Seedance. Register
the chat model and its maker first. Read `GET /api/v1/llm/supply/definitions`,
then post to `/api/v1/llm/supply/definitions/channels` as a Project manager.
Substitute the current directory revision and reviewed upstream names.
The [DeepSeek Responses guide](https://api-docs.deepseek.com/guides/responses_api/)
describes the native tool and reasoning subset.

```json
{
  "operation": "create",
  "revision": 7,
  "id": "deepseek-direct",
  "displayName": "DeepSeek",
  "protocols": {
    "anthropic_messages": {
      "addressMode": "fixed",
      "endpoint": "https://api.deepseek.com/anthropic/v1/messages",
      "authentication": "bearer",
      "modelMapping": {"deepseek-flash": "deepseek-flash"}
    },
    "openai_responses": {
      "addressMode": "fixed",
      "endpoint": "https://api.deepseek.com/responses",
      "authentication": "bearer",
      "modelMapping": {"deepseek-flash": "deepseek-flash"}
    }
  }
}
```

Each protocol has its own mapping. Use the exact endpoint, for example
`https://api.openai.com/v1/responses` for OpenAI. For `addressMode: host`
omit that route's global endpoint and install its actual URL on the Host.
For **添加账号**, choose the channel and confirm the Host targets first.
If DNS resolution returns a synthetic proxy address, fix the executing
Host's resolver and recheck the adopted version. After an uncertain save
re-read before continuing. Use the saved reference for subsequent accounts.
A definition needs no live instances. Keep chat model IDs on the text
routes and video IDs on Seedance. One group grant, channel multiplier and
[personal Key](../README.md#codex-and-responses) cover both text protocols
for each granted model mapped to both. Generating video also requires
`videoEnabled` on the grant. Turning it off leaves text rights intact. Use separate
channels where accounts cannot safely exchange reasoning history.

### Share a text instance

On a standalone Host install the reviewed version under `apiProviders`.
The local channel name can differ from the global ID. For a fixed definition
copy the complete set of text routes into `protocols`. Omit Seedance from
standalone files and remote approvals. Set every Host-selected endpoint locally.
Use one key file and one budget for the whole instance.

```json
{
  "apiProviders": {
    "deepseek-local": {
      "definitionId": "deepseek-direct",
      "definitionRevision": 1,
      "protocols": {
        "anthropic_messages": {
          "addressMode": "fixed",
          "endpoint": "https://api.deepseek.com/anthropic/v1/messages",
          "authentication": "bearer",
          "modelMapping": {"deepseek-flash": "deepseek-flash"}
        },
        "openai_responses": {
          "addressMode": "fixed",
          "endpoint": "https://api.deepseek.com/responses",
          "authentication": "bearer",
          "modelMapping": {"deepseek-flash": "deepseek-flash"}
        }
      }
    }
  },
  "providers": {
    "account-01": {
      "apiProvider": "deepseek-local",
      "apiKeyFile": "account-01.key",
      "maxParallel": 100
    }
  }
}
```

This creates at most 100 Workers across both routes. Omitting
`modelsByProtocol` at creation selects the adopted mapping. To restrict
a text instance, specify e.g. `"modelsByProtocol": {"openai_responses":["deepseek-flash"]}`.
Only listed pairs are eligible. Supply at least one model for every
selected protocol and at most 100 distinct actual models across them.
A Host sharing one subscription among separate instances must budget their
combined concurrency. Check the configured replica count, actual connected
Workers, Ready inventory and simultaneous upstream requests independently.
Protocol coverage overlaps. Never add those coverage counts together.

### Mix text and video on one channel

Add a `seedance` entry to the same global `protocols` object after
registering a video model. For example, a fixed Ark mapping is

```json
{
  "addressMode": "fixed",
  "endpoint": "https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks",
  "authentication": "bearer",
  "modelMapping": {"film":"doubao-seedance-2-0-fast-260128"}
}
```

Adopt that version once on a [managed built-in Host](#managed-supply).
On a mixed reference the create request must include `modelsByProtocol`.
Pass a different account ID, credential and `maxParallel` for each instance.

| Instance | `modelsByProtocol` | Installed Handler |
| --- | --- | --- |
| A | `{"anthropic_messages":["deepseek-flash"],"openai_responses":["deepseek-flash"]}` | One text Handler per Worker |
| B | `{"seedance":["film"]}` | Seedance operations on the original managed account |
| C | `{"openai_responses":["deepseek-flash"]}` | Only Responses |

An instance cannot enable text and video together or change from one to the
other. Use a separate account for a new kind. Stop new video creates and
finish or resolve old tasks before retirement or adoption. Keep the original
credential available for status and cancellation. See the
[video recovery contract](../video-api/README.md#execution-and-recovery).
A remote Host can adopt only the text portion. A video operation consumes
a Worker during its HTTP exchange and releases it during generation.

### Extend safely

1. Keep each existing channel and Key assignment. The [database upgrade](../../distribution/server/POSTGRESQL.md#shared-text-channels)
   preserves old targets independently, including channels from the same maker.
   Existing single-route files and their Messages `v1:` and Responses `v2:`
   approvals continue to work. Use a new channel to change an existing
   endpoint, authentication method or model alias.
2. To add a protocol or mapping, post the complete proposed channel with
   `operation: update` to `/api/v1/llm/supply/definitions/channels/review`.
   Inspect `addedByProtocol`, affected groups, members and Keys, `upgradeHosts`
   and `reviewHosts`. An existing model on a new protocol can expand access
   even for a selected-model grant. Upgrade online legacy Hosts first.
   Check offline Host files separately. Submit the same request and
   `confirmation` to the channel write endpoint. On conflict read and review
   again. A flat single-route edit cannot replace a multi-protocol channel.
3. Adopting the global change is a separate decision on each Host. Old
   adopted versions and instance subsets cannot gain new routes implicitly.
   For a managed reference use `endpoints` keyed by Host-addressed protocol.
   Disable and drain affected text instances before changing their scope.
   Reconfigure `modelsByProtocol` explicitly and enable again. For files,
   review the exact version and pairs before replacing the installation.
4. Approve remote multi-protocol references against the `v3:` fingerprint.
   It binds definition ID and revision, sorted adopted text routes, actual
   endpoint digests, authentication and full mappings. A single installed
   text route retains its corresponding `v1:` or `v2:` format. Use the [qualified-channel checks](#qualified-channels).
   A previous approval cannot authorize a new credential destination. An
   old connection cannot reacquire permission by re-adding an approval.
5. On a disabled managed instance choose `protocol` and `model` for an
   optional verification. Each check can cost one upstream request.
   For real traffic verify each client's native receipt, Worker ID and
   Usage. No automatic retry or fallback protocol is available.

## Qualified channels

For a new deployment choose a single global API Provider per execution
instance. Give direct OpenCode Go and Magpie-mediated OpenCode Go separate
definitions. For a Host-local gateway use `addressMode: host` with the
same authentication and exact mapping on each participating Host. Review
whether the gateway can route outside that source. If it can, register the
gateway itself. Discovery cannot verify an upstream account or its billing.
Manual Messages configuration follows the same rules.

Enable definitions and consumption in the Runtime overlay. For deployments
with an older catalog or protected files, follow the [offline migration](#retiring-legacy-personal-access)
before starting the new Runtime.

```yaml
xa:
  mass:
    scenarios:
      llm:
        definitions:
          enabled: true
        consumption:
          enabled: true
```

Add the required single-valued Worker dimension `apiProvider` backed by
`llm.qualifiedApiProvider` on the existing model TARGET Pool, as in
[personal consumption](#personal-consumption). Retain all other dimensions
and the Task's existing refill settings. Validate this composition before
admitting traffic. Missing dependencies or a wrong dimension prevent
startup. Unavailable protected state prevents qualified delivery. A worker
may still appear in a sample while prior inventory expires.

Personal keys are the only client inference credentials. Platform keys
remain valid for login and authorized administration. [Playground](../README.md#browser-playground)
uses a personal Bearer with expected Key, channel and authorization on
each public text request. Without configured personal access a catalog may
be visible, but client discovery and inference are closed. XA LLM persists
approvals, group grants and personal Key assignments in the `llm` schema
and publishes validated authorization snapshots after commit. The independent
Manager Worker does not require a channel.

### Cut over a Host

1. Inventory all file and managed Hosts. Review service, models, destination,
   usage conditions, authentication and identity conflicts per instance.
   Back up the Runtime overlay, ingress configuration, private directories
   with matching keys, original Host files and credential references together.
   Keep the original binaries. Retain the Runtime scope and registrations.
2. On the resource machine, run the distribution helper from a protected
   directory. The first command reads the file without writing a candidate.

   ```sh
   python chat_reference.py migrate-provider-bindings --config worker.json --inspect
   python chat_reference.py migrate-provider-bindings --config worker.json \
     --bindings reviewed.json --output worker.candidate.json
   java -jar llm-worker.jar --config worker.candidate.json --check --channel-review
   ```

   A one-instance `reviewed.json` example follows. The keys of `providers`
   are **instance IDs**. Include every instance and every existing channel.
   For shared legacy channels repeat the same complete mapping. This
   one-way tool is for unbound single-protocol files. Inspect current
   multi-protocol files with the Host's `--check --channel-review`. Keep this file
   local because it includes the exact destination.

   ```json
   {
     "hostKey": "lab-a",
     "providerAccessKeyFile": "runtime.key",
     "enableManagement": true,
     "providers": {
       "p1": {
         "apiProvider": "coding",
         "definitionId": "magpie-opencode-go",
         "definitionRevision": 1,
         "addressMode": "host",
         "endpoint": "https://gateway.example.com/v1/messages",
         "authentication": "bearer",
         "modelMapping": {"glm-5.3": "opencode/glm-5.3"}
       }
     }
   }
   ```

   Omit `enableManagement` to keep existing management settings. Set it
   to true only to opt into management on an unmanaged file. Supply the
   Provider credential separately. The converter does not open secrets.
   It preserves instance subsets, existing key references and client
   coordinates, stops on inline secrets or ambiguous changes and writes
   exclusively to a new sibling. For an inline target choose an unused
   local name and its original identity mapping. File targets retain the
   HTTPS or exact loopback Messages restrictions. A fixed reference
   omits `addressMode` in the generated file. Use the Java check as the
   authoritative validation. A normal `--supply-summary` cannot approve
   access. For built-in managed resources use the administrator operations
   to link an exact unassociated target while stopped or replace an instance.
   Never edit the encrypted document.
3. Close public inference, drain, stop all affected Hosts, switch the
   ingress and Runtime to [Provider access](../../server_jvm/README.md#external-worker-providers)
   for external Workers, and enable personal consumption and channel qualification.
   Include the [management group](#remote-instance-management) only where configured. Start with the application closed to users.
   Convert legacy definitions and consumption together using the
   [offline retirement procedure](#retiring-legacy-personal-access).
   Review old approvals that have no fingerprint before admitting remote supply.
4. With `chat.use` and `projects.manage` on Project `chat`, open remote approvals under API channels. Import only the JSON
   produced by `--channel-review`. Check the authenticated Provider account,
   Host ID, local channel, global ID, adopted revision, auth method, mode,
   mapping and fingerprint against the supplier's reviewed target. Only
   the selected channel is submitted. Each new coordinate requires approval.
   The versioned SHA-256 fingerprint binds the ASCII URI digest and sorted
   full mapping. It excludes instance, key, credential path, capacity and
   model subset. Treat the digest as sensitive metadata. Trust still rests
   on the authenticated supplier. It cannot attest firmware or gateway routing.
5. Install the approved candidate on its original machine and reconnect.
   Only fresh complete properties acquire a grant. Re-approving an identical
   tuple cannot revive its old grant. The Server checks the current route,
   approvals before handing off private input. Supplier group grants govern new registrations only. Already
   dispatched calls can finish. Inspect actual Worker IDs and recheck Hourly
   authorization since Provider registration may assign new IDs. Check
   both success and refusal at the destination before reopening traffic.
6. On any mismatch keep traffic closed, stop candidate Hosts and Runtime,
   restore the matched binaries, ingress, Runtime settings, original Host
   files and pre-change private directories including their keys. Verify
   the original identities and a controlled request before reopening.
   Do not delete historical Worker records or clear scheduling storage.

### Maintain qualified instances

Use the channel editor to append a new model. Existing mapping entries
are read-only. A changed target, authentication or outlet requires a new
channel. Keep an older local reference while all its entries still match.
Create a second local reference at the new revision and add a stopped
account under it. Review a new remote reference separately. No new
approval is needed for a second account on an already approved reference.

Only capacity can be edited. Stop and drain a busy instance. The remote
Manager always requires a stopped instance for `RESIZE`. Upgrade older
Hosts before using this command. After a lost receipt re-read the Host
revision and last operation. Keep key rotation and quota configuration
separate. Rotate a key only for the same subscription and destination.
Reconfirm any affected Magpie protection. For a different subscription,
model subset or usage type, create a replacement with fresh credentials.
Avoid overlapping activation when sharing an external limit.

To permanently retire a managed built-in account, disable it and wait
until intake, outstanding sends and verification have finished. Enter its
exact ID. The protected document drops the instance, current credential
and quota binding, frees configured capacity and reserves that ID. Retired
IDs count toward the 16 MiB document limit. Local and offline backups
can still contain earlier secrets. Revoke supplier keys separately. For
remote resources the supplier retires the local instance on its own machine.

## Personal consumption

V13 initializes [personal Key controls](../README.md#personal-api-keys) for
existing and imported Keys. Inspect `spend.trackingSince` in the owner's list.
Keep the reporting zone stable. A deliberate change rebuilds the new current
day from retained debits since tracking began before service starts. Normal
restart restores one compact row per Key. Missing active rows require a storage
integrity check. Never fabricate a zero counter or rotate secrets as a repair.
Restore the Key configuration, spend rows, Usage and platform wallet together.
Check any withdrawals or rotations since the backup before reopening traffic.

Keep the platform login for administration. To cut a single
Runtime over to [personal API keys](../README.md#personal-api-keys), first
configure global definitions, assign each actual model to
its maker and explicitly adopt a global reference on each participating
Host. Plan client credentials and a maintenance window. Drain old calls and
use a fresh isolated runtime scope when changing the TARGET schema. Keep
existing state for rollback. Never flush a shared Redis.

Add the following settings to the existing enabled LLM overlay, using
separate absolute private directories outside the managed Host tree.

```yaml
xa:
  mass:
    scenarios:
      llm:
        definitions:
          enabled: true
        consumption:
          enabled: true
```

Append this scalar to
`xa.mass.worker-assembly.target-pools.pools.chat-model-target.dimensions`.
Keep the existing model dimension and any affinity pair.

```yaml
- name: apiProvider
  source: worker
  property-key: llm.qualifiedApiProvider
  required: true
```

1. Restart with matching Runtime, Host and [HTTPS ingress](../../distribution/server/src/main/dist/examples/staging-ingress/README.md).
   Members use personal keys for Native and Desktop discovery and inference.
   They keep their platform key for workspace login. The first activation
   locks the maker of every registered model. Use a new actual ID for
   a different maker. Edit aliases in the library. Instance `usageType` only describes the resource.
2. Under **用户与授权 → 用户组**, authorize whole API channels or fixed model subsets.
   Select optional defaults for makers with several channels. Each member can
   choose one of those channels per maker on each key. Removing authorization
   clears that selection. A disabled group retains selections for later use.
3. Built-in supply uses the installed reference, fixed target and authentication
   checks. For host-address channels the file owner controls the destination.
   For remote Workers use authenticated Provider WSS. Verify the real Host and
   destination out of band before approving the tuple (Provider user ID, Host
   Key, local channel ID) for one global ID under **远程渠道审批**. Reconnect to
   publish a full snapshot. Basic credentials, raw Worker labels and an offline
   summary alone cannot qualify a remote route. Approval delegates trust to the
   provider account. It cannot attest to the remote process or its outgoing HTTP.
4. Check the model and selected channel together. A linked Host advertises
   `llm.definitionId` and `llm.definitionRevision`. The verified route projects
   the reserved matching property. Only full snapshots qualify. An older applied
   version can still serve a model supported by both the current definition and
   the installed subset. The Host uses its adopted spelling. A patch invalidates
   this route's qualification until another full observation.
5. Verify with the exact key, an ordinary model and its Usage receipt. Inventory
   can retain stale registrations after approval withdrawal. A stale claim may
   fail delivery, but the Server checks the current approval and group route
   again before handing over input. It never retries on a different channel.

The membership, grant, approval and personal key tables share the deployment database.
Revocation removes the credential and the corresponding in-memory authentication entry.
Reconcile every subsequent revocation before restoring an older recovery point.

### Retiring legacy personal access

Use the [offline importer](../../distribution/server/POSTGRESQL.md#offline-import).
Review each prior key against the complete model and channel policy. Ambiguity blocks
conversion. Approvals without fingerprints remain pending until checked again.

## Desktop mappings

Use a matched Gateway, ingress and workspace version. Desktop mappings live
in the current definitions snapshot. For older documents follow the
[offline migration](#retiring-legacy-personal-access). Keep a matched
backup and reconcile grants and revocations before rollback.

1. Enable [personal consumption](#personal-consumption) for public access to
   the maker paths. Open **高级管理 → API 渠道** with `chat.use`
   and `projects.manage` on Project `chat`. Use the same protected HTTPS
   management entrance as for [global definitions](#global-definitions).
2. Create or edit a channel, or choose **添加名称** on a model row. Set
   **客户端请求名 → 实际模型 ID → 上游请求模型** together. The left field
   accepts comma-separated names on the maker's compatibility path. The
   right field belongs to the selected channel. For example, a local gateway
   might accept `copilot/gemini-example` for Google's `gemini-example`
   while a compatible client requests `claude-sonnet-example`. Confirm
   the actual names with the client and gateway before enabling them.
   Use **入口地址与开关** for the URL and activation settings.
   Each maker can have up to 100 exact names pointing to registered actual
   model IDs from that maker. Several names may refer to one model. The same
   name can mean something else under a different maker. Publication, workload,
   grants, channel support and inventory remain independent. This editor
   preserves names pointing to models outside the current channel. The
   enable switch affects the entire maker entry, including preserved names.
   Use **API 渠道 → 兼容入口设置** to edit all names for a maker,
   including those without a channel reference.
3. Check shared changes before confirming. The workbench saves a changed
   channel first, then each changed maker in sequence. If a write fails,
   **重新核对已保存内容** reads the directory back before the next explicit
   save. Already saved entries remain in the directory. To change an existing
   upstream name, use a new API channel. The Desktop API uses the current
   directory `revision`, `enabled` and the complete
   ordered `models` object for this maker. For example, under `deepseek` the
   object could be `{"claude-sonnet-5":"deepseek-flash"}`. Set `confirmChange`
   only after reviewing old and new targets for a change, removal or shutdown.
   Conflict responses require a reload. No wildcard, alias chain or implicit
   fallback is accepted. Disable with mappings retained to pause. Disable and
   submit an empty map to remove. Referenced models cannot change maker.
4. Give users the [client setup](../README.md#desktop-gateway-and-discovery).
   Review experimental non-Claude targets and notify users before a change.
   Existing authorized calls retain their resolved model. New turns resolve
   again. Start a new conversation after reassignment.

## Global definitions

Enable the catalog on the initialized deployment database. Retain the Worker
Group and streaming setup. A fresh library can start with no models, default
selection or connected supply.

```yaml
xa:
  mass:
    scenarios:
      llm:
        definitions:
          enabled: true
```

The catalog stores models, aliases and provider mappings in PostgreSQL.
[Model documents](../README.md#model-library-json) add structured facts to the
deployment and can update several makers together. Agents can download the
schema and review before applying. Reference prices never change model
authorization. Workers receive existing business properties only.

Sign in through the protected HTTPS workspace with `chat.use` and
`projects.manage` on Project `chat`.

1. Open **模型库** and register each actual ID with its maker. Set Native aliases and the optional default online. Stable IDs
   and the maker binding survive later edits. Registering a model alone
   grants no access and starts no Workers.
2. Create an API channel with a display name, authentication and 1–100
   explicit actual-to-upstream names. Register missing models first.
   For **固定公网** choose one trusted public HTTPS Messages URL on port 443.
   For **由 Host 指定地址** choose the destination at adoption on each Host.
   To change address policy, authentication or the public target use a new
   definition and explicitly provision its credentials.
3. Reference a channel from the managed Host. Confirm the target and
   add subscriptions under separate instance IDs. For a file deployment
   select **生成供给配置** or **生成远程配置** and choose a definition for each local channel.
   A Host can use the same definition under several names, for example
   `qwen-small` and `qwen-medium` on separate loopback ports. Confirm
   local access and provider data terms before installation. The managed
   Runtime stores only its own destination. Independent Hosts keep theirs
   in the deployment file. A global definition contains no Host-local URL.
4. Keep channel and instance IDs stable. To link an existing channel compare
   its full mapping, authentication and each credential flag. Managed targets
   must match exactly. An imported summary omits the address. Check the actual
   file on that machine before merging. A legacy channel mixing authenticated
   and unauthenticated instances must first be split by the owner.

### Adopting new mappings

A channel can add mappings for new models. Review whole-channel grants
before confirming. For example, adding Pro to a Flash channel expands a
whole-channel grant for keys already using that channel for the maker.
A group limited to Flash retains only Flash. Existing Workers still serve
their original models.

To serve Pro, create a new local reference at the new revision and a new
instance that includes Pro. Check the target and approve the remote
reference when applicable. An unchanged Flash instance can keep running.
For a different outlet on Flash, create a new global channel. See
[qualified instances](#maintain-qualified-instances).

## Provider setup presets

The workspace suggests these fixed destinations and authentication
methods for new global definitions. Review them against the provider's
current instructions before entering any credentials.

| Service | Full target | Authentication |
| --- | --- | --- |
| [OpenCode Go](https://opencode.ai/docs/console/harnesses/claude-code/) | `https://opencode.ai/inference/go/anthropic/v1/messages` | Bearer |
| [DeepSeek](https://api-docs.deepseek.com/guides/anthropic_api) | `https://api.deepseek.com/anthropic/v1/messages` | Bearer |
| [DeepSeek Responses](https://api-docs.deepseek.com/zh-cn/guides/responses_api/) | `https://api.deepseek.com/responses` | Bearer |
| [Ark Messages](https://console.volcengine.com/ark/region:cn-beijing/docs/choose-api) | `https://ark.cn-beijing.volces.com/api/compatible/v1/messages` | x-api-key |
| [Ark Responses](https://console.volcengine.com/ark/region:cn-beijing/docs/choose-api) | `https://ark.cn-beijing.volces.com/api/v3/responses` | Bearer |
| [Ark Seedance](https://console.volcengine.com/ark/region:cn-beijing/docs/video-generation-tutorial) | `https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks` | Bearer |
| [Anthropic](https://platform.claude.com/docs/en/api/overview) | `https://api.anthropic.com/v1/messages` | x-api-key with a Developer API key |

The [service settings](../web/src/supply/references.ts) supply the reviewed
destinations and authentication. Choose protocols before adding each model.
For Ark choose Seedance separately for a video ID. Only populated routes are
saved. A name absent from the [bundled snapshot](../README.md#standard-model-reference)
can be entered directly. Check account-specific availability explicitly.
New channels start
with no selected models. Choose the intended exits before **保存渠道**. Resolve ambiguous
identities and maker conflicts explicitly or exclude the affected entries.
Review maker registrations and possible changes to eligibility for existing
personal keys before saving. Every account, including the first, selects
its own subset. A channel mapping alone does not provision capacity.
Changing the reference list never updates a deployment.

Presets supply initial form values. They do not fetch vendor catalogs, test
keys, check balances, approve usage or update installed channels. Use
**自定义** for another target or **粘贴 JSON** for a legacy model list or
a channel document with `id`, `displayName` and `protocols`. On import the
workspace supplies the current revision and operation. Review the impact
before applying changes. Never include secrets or approval tokens.
Selecting makers in the form adds explicit mappings from the current
library. It never subscribes a channel to future models. Check the channel's
actual support before saving, especially for coding subscriptions.
Confirm the upstream name for each actual ID and check the resource's
permitted users, data handling and use. Prefer an existing definition and
Host reference when appropriate. A matching display name alone proves nothing.

Go and other presets reuse registered model IDs. Check the
[subscription conditions and balance settings](https://opencode.ai/docs/console/go/)
before granting a channel. Client recognition never narrows a grant.
For local Magpie or Qwen use the existing
Host-address definition and file deployment flow. Never move a local secret
into a public channel just to simplify setup.

## Magpie Gateway

[Magpie's gateway](https://github.com/yetone/magpie/blob/main/docs/integrating.md)
serves Anthropic Messages and lists enabled models by provider. For the
online wizard, enable both [global definitions](#global-definitions) and
[managed supply](#managed-supply). Use one participating upstream account
per Magpie provider and turn off cross-provider fallback there. The wizard
cannot verify these two conditions. Use a Gateway Key restricted to the
intended providers and models. Check data handling, permitted workloads
and billing terms before connecting.

1. In **模型服务 → 内置供给**, choose **接入 Magpie**. Choose the public or
   Host-addressed mode, confirm the scheme, host and port and enter a
   Gateway Key. The Runtime uses Bearer authentication. A public service
   requires HTTPS on port 443. For `http://magpie:20128` on a container
   network see [managed upstream access](#managed-upstream-access).
   Supply the root URL without user information, query or fragment.
2. Select specific models across up to ten channels, at most 100 per
   channel. Check the exact names. `gemini/…` and `google/models/…` are
   different targets. The provider prefix determines the channel, never
   the maker. Explicitly confirm the maker for an unknown actual model.
   Duplicate, malformed, non-chat, bare, inconsistent, `auto/` and
   `group/` entries are omitted. Missing entries do not remove supply.
3. Review each shared concurrency budget (one replica initially).
   Confirm the new definitions, Host references and accounts. The same
   key is stored encrypted per new instance. Replace it separately on
   each affected instance when rotating it. Existing accounts are skipped
   or flagged for review. Existing mappings are never silently edited.
4. A partial save keeps completed writes. On a timeout, conflict or
   disconnect refresh the directory and Host before continuing. Reopen
   the wizard with the same selection to reuse confirmed definitions and
   references. Review any incompatible mapping in **API 渠道**. To withdraw
   supply, disable the affected instance and let its executions drain.
5. Enable each intended instance explicitly. Review model registration,
   channel mappings and group grants separately. Original users,
   aliases, quotas and other channels are unchanged by discovery.

The Project management operation POST `/api/v1/llm/supply/magpie/discover` accepts
`gatewayUrl`, write-only `apiKey` and optional `addressMode` (`fixed` by
default, `host` for local access). It reads `GET /v1/models` once
without forwarding client credentials or following redirects. The response
contains the checked Messages endpoint, grouped provider and model IDs,
display names and the excluded row count. The request has a ten-second
client timeout and a 4 MiB or 10,000 row directory limit. One discovery
can run at a time on this Host, independently of the configuration writer.
Discovery never fetches account lists or quotas. Enable [instance observation](#magpie-subscription-observations) separately. Authentication, access, size and
format errors do not expose supplier bodies. The key stays transient until
the reviewed per-instance save. No background synchronization occurs.

## Instance scheduling cooldown

The example overlay and Preview set `cooldown-until-property: llm.cooldownUntil`
on `xa.mass.worker-assembly.target-pools.pools.chat-model-target`. Existing
deployments without this exact setting remain usable and reject cooldown
controls. Keep the field exclusive to these controls. A deployment already
using another cooldown property keeps that rule until explicitly migrated.

[Instance operations](../README.md#instance-scheduling-cooldown) project one
absolute deadline onto each confirmed Worker. Manual control needs no quota
source, inference probe or credential transfer. Check current
membership again after reconnects and resizing. Offline replicas outside
the snapshot and new registrations are outside the change. When a property
baseline is missing, wait for a fresh complete report and inspect again.
A shared quota spanning multiple instances requires separate actions.

A deadline farther than the candidate TTL skips admission. Within the TTL a
deferred entry can exist but cannot be drawn before its time. Expiry allows
normal refill and qualification. It guarantees no immediate capacity.
For rollback clear outstanding deadlines before removing the setting.
Removing the setting ignores retained values. Restoring it before expiry
can make them effective again.

## Quota-driven supply

Optional in the standard Runtime. Keep [TARGET cooldown](#instance-scheduling-cooldown)
enabled. Merge the following into the existing LLM configuration. Enabling
the policy requires that Pool property and at least one source. Configure
a local file binding, an approved [Magpie origin](#magpie-subscription-observations)
or [official reads](#official-quota-reads-for-built-in-supply). Each instance
uses a single source. The policy defaults to off and starts no polling thread
while disabled.

```yaml
xa:
  mass:
    scenarios:
      llm:
        supply-policy:
          enabled: true
          check-interval: 60s
          thresholds:
            - { remaining-percent: 20, capacity-percent: 50 }
            - { remaining-percent: 5, capacity-percent: 25 }
          instances:
            - host-key: lab-a
              provider-id: go-01
              built-in: false
              provider-user-id: supplier
              quota-file: /etc/xa-llm/quotas/lab-a-go-01.json
```

Bind one private absolute file to each selected instance. Use the actual
supplier ID for a Provider-authenticated remote Host. Omit it for trusted
identities and built-in supply. Set `built-in: true` for the latter.
A different or ambiguous current owner prevents automatic writes. Keep
the binding aligned with account and credential changes. The same Host
and instance ID cannot detect an account change under the same supplier.
Never share a budget across bindings by copying a snapshot.

A trusted publisher owns the directory. Only grant the Runtime read access.
Replace each regular file atomically, even during idle periods. Use UTC
timestamps, a fresh sample every interval, no credentials, and at most 64 KiB.
The following illustrates the format. Replace timestamps with current values.

```json
{
  "schemaVersion": 1, "hostKey": "lab-a", "providerId": "go-01",
  "observedAt": "2026-12-22T08:00:00Z",
  "windows": [
    {"id":"5h","limit":100,"remaining":18,"resetAt":"2026-12-22T10:00:00Z"},
    {"id":"weekly","limit":1000,"remaining":620}
  ],
  "balance": {"remaining":35,"reference":100}
}
```

Provide at least one window or a balance. Up to 16 unique windows may use
short alphanumeric IDs with hyphens or underscores. `balance` is reserved.
Amounts must be nonnegative, limits and reference positive, window remaining
at most its limit. A balance without reference only limits supply at zero.
A passed reset time, future or older observation, malformed file or age of
two intervals prevents renewal. A missing file permits startup. An overdue
or missing feed can let a depleted account resume after expiration.

File-only deployments support intervals of 1 second to 1 hour. One loop
reads each file in turn. Healthy accounts require no Worker lookup. For each
restricted instance, remote membership requires a bounded walk of the
configured Adapters' routes. Watch the last check time as instance count
grows. Each renewal can write one property per protected replica and
invalidate candidates by page. A one-second proof interval is expensive
for hundreds of replicas. Use the minute default for low-frequency checks.
When deadlines expire together, allow time for TARGET refill before
expecting an immediate first execution.

Use decreasing integer thresholds and capacities in 1..99. At or below
each threshold apply its capacity percentage. Take the smallest percentage
across signals and round the retained count up. Zero always retains zero.
Count existing holds first, prefer previously protected replicas and add
in stable Worker ID order. Each automatic deadline lasts three intervals.
Renew only confirmed deadlines with at most two intervals left. A manual
operation takes precedence and invalidates the previous automatic selection.
A subsequent check may protect the account again. Already claimed work
continues. Automatic checks can cover newly observed replicas on the next
round. Incomplete observations cannot initiate a write.

Only confirmed automatic ownership is remembered in-process. Recovery
stops renewals and lets old deadlines expire. On restart, existing deadlines
are respected without being adopted. To roll back, disable the policy and
leave TARGET cooldown configured. Allow the remaining automatic deadlines
to expire. Manual holds keep their deadlines.

### Local quota experiments

Use the [loopback simulator and exporter](../provider-simulator/README.md#local-xa-llm-supply)
in an isolated deployment. Put this under `xa.mass.scenarios.llm` and
replace the path with the absolute path of the exporter's file.

```yaml
supply-policy:
  enabled: true
  check-interval: 1s
  instances:
    - host-key: simulator-host
      provider-id: pro-a
      built-in: true
      quota-file: /absolute/path/to/build/simulator/pro-a.json
```

For the independent Host choose `built-in: false` and include its actual
`provider-user-id` when using Provider authentication. Simulator and Host
must share loopback. The publisher needs write access to the snapshot on
the Runtime machine. Use the short interval only for local file experiments.
Official polling limits and managed HTTPS admission are unchanged.

### Magpie subscription observations

Use a [managed built-in Host](#managed-supply) with a fixed HTTPS Messages
endpoint, Bearer authentication and an explicit provider prefix on each
upstream model. The account and every installed model must belong to the
same Magpie provider. Keep cross-provider fallback off. Configure this
under `xa.mass.scenarios.llm` with the existing TARGET cooldown property.

```yaml
supply-policy:
  enabled: true
  check-interval: 60s
  magpie-origins:
    - https://magpie.example.com
```

By default the list is empty. Each entry is an exact HTTPS origin with a
public DNS name and the default port. The Runtime accepts only that
origin's `/v1/messages` channel for this source. The separate
`official-enabled` switch still controls the fixed official readers.
HTTP checks require at least 60 seconds. Startup-file and independent
Hosts use the existing file binding for Magpie. Do not bind both sources
to one instance.

1. Restrict the Gateway Key to the intended supply. In Magpie give that
   key permission to see the corresponding quotas. Enable Magpie's own
   refresh at a cadence that produces a reading within two XA LLM check
   intervals. A key can serve Messages while refusing quota access.
2. Enable the instance. Save **额度设置 → 仅观察**. The existing configure
   operation takes `revision` and `quota` with `mode=observe` and
   `source=magpie`. No model is called and existing Workers stay installed.
3. Under **调度冷却** inspect the original sampling time, last check,
   five-hour, daily or weekly windows and suggested capacity. Refresh
   reads local observations only. If one enabled account covers all
   installed models, the admin view can return a scoped confirmation
   and candidate windows. Verify the actual account and plan in Magpie.
4. For **自动保护** explicitly confirm that all selected windows apply to
   all models on this instance. The configure body contains the current
   `revision`, the ephemeral `confirmation` from `protection.magpie`, and
   `quota` with `source=magpie`, `mode=protect` and nonempty
   `accountWindows` (a subset of `5h`, `daily`, `weekly`). The Host saves
   a one-way account and mapping binding in its existing protected store.
   The confirmation is scoped to this installed reader. Reload after an
   account change and confirm again. Credential or model replacement
   clears the prior confirmation. The most restrictive selected window
   sets the soft capacity target.
5. To stop, save `{"mode":"off"}` as the quota. Existing holds expire
   under their original deadlines. Removing an allowed origin stops
   further reads on restart. Disable the policy if removing its last
   source. Before downgrading, clear all Magpie settings with the new
   Runtime, remove the new YAML property and keep the original private
   backup. Keep TARGET cooldown enabled while holds drain.

Only two fixed GETs use the installed credential. One batch shares
`/v1/magpie/accounts?models=1` and
`/v1/magpie/quotas?kept=1&holds=0` across due instances on the same
origin with the same key. Each response is bounded to 4 MiB and 10,000
rows. No retries, redirects, upstream refresh, new account database or
inference-path lookups. A new or changed instance can join the next
scheduled batch. Include that delay when checking first observations.

Match one active visible account and one cached card by provider and
`pin`. A name, label, model maker, previous route or key budget cannot
establish identity. Use `readAt` as the observation time. A repeated
read of old data leaves its timestamp unchanged. Reject future,
regressing, expired or incomplete readings. A window marked
`notReadSince` awaits a real sample even if Magpie reports 100% left.
A subscription can be attached to a key's balance card. Window
percentages drive protection only after verification. Balances,
model-specific limits, shared pools, display text and additional credits
cannot independently trigger a hold. An unrecognized or missing selected
window stops calculation for the entire instance. Newly observed
accounts must be reviewed before they can inherit any restriction.

Missing permission, uncertain identity, sampling failures and stale
observations leave the model route unchanged and stop automatic renewals.
A cached observation does not prove that the supplier will accept an
inference. Account data, Gateway credentials and raw failure text are
never returned by the quota reader. Only supply administrators see the
sanitized summary. This feature cannot enforce a spending ceiling.

### Official quota reads for built-in supply

Enable the following under `xa.mass.scenarios.llm` only if the Runtime
may use installed account credentials for the fixed official reads.
Neither switch alone authorizes a request. The interval is shared with
any file sources and must be between one minute and one hour here.

```yaml
supply-policy:
  enabled: true
  official-enabled: true
  check-interval: 60s
```

Both managed and imported read-only built-in Hosts use the installed Bearer
credential. The actual HTTPS Messages URL must match the preset, with
the default port or explicit 443. Channel names never grant this access.

| Messages URL | GET on the same origin | Observation |
| --- | --- | --- |
| `https://api.deepseek.com/anthropic/v1/messages` | `/user/balance` | Availability and individual CNY or USD totals, grants and top-ups |
| `https://opencode.ai/inference/go/anthropic/v1/messages` | `/inference/go/v1/usage` | Rolling 5h, weekly and monthly subscription use and resets |

For managed instances use **额度设置** on the instance, or include
`quota` at creation. On an enabled instance a configure request containing
only `revision` and `quota` saves the mode without replacing Workers.
For a startup-file Host add the same `quota` object under its
`providers.<id>` entry and restart. Omit it for the default `off`.

```json
{"quota":{"mode":"observe"}}
```

Start with `observe` to see the proposed capacity without applying holds.
Choose `protect` for automatic writes using the thresholds above. DeepSeek
uses only `is_available=false` to stop supply by default. To compare the
total in one currency with an operator-defined reference use, for example,
`{"quota":{"mode":"protect","currency":"CNY","referenceBalance":100}}`.
A missing currency skips that comparison. Balances are never added across
currencies. Go uses the tightest remaining percentage. A `rate-limited`
window targets zero even with paid overflow enabled. A rounded 100% used
with status `ok` applies the lowest configured positive band. Checks and
holds are delayed and in-flight work continues. Disable paid overflow
at the supplier if additional charges must be prevented.

Each enabled account has at most one read in flight. Up to four accounts
are checked concurrently. The client uses public addresses, a five-second
call timeout and a 64 KiB response limit, without redirects or retries.
A failed check stops renewal. Only the last observation may remain for
display. Allow existing deadlines to expire when switching to observation,
turning checks off or replacing credentials. Disabling the instance stops
collection. Removing deployment permission leaves saved modes dormant.
Before rolling back to a Runtime without the quota field, restore a
compatible Host declaration and managed storage backup.

Independent Hosts continue to use local snapshots at the Runtime. Never
copy their secrets to the Runtime for quota checks. Do not combine a file
binding with a non-off official mode on the same built-in instance.

## Managed supply

Enable managed supply in the Runtime overlay. PostgreSQL stores the local
channels, instances, credential ciphertexts and retired identities. An existing
file declaration can be imported once as [read-only supply](#built-in-host).
Independent Hosts can continue serving the same Pool.

```yaml
xa:
  mass:
    scenarios:
      llm:
        managed-supply:
          enabled: true
          host-key: runtime-main
        encryption:
          key-file: /run/secrets/llm-master.key
```

Use a stable, unique Host key. Keep the independent 32-byte master key private.
Remote Hosts retain their own configuration and credentials.
Keep access to the Runtime listener local to the trusted gateway.

### Managed upstream access

Set `xa.mass.scenarios.llm.managed-supply.upstream-access` in the Runtime
overlay. Restart this Host to apply the policy. The management UI can
read this setting. Only the deployment owner can change it.

| Setting | Fixed public HTTPS on 443 | Loopback HTTP or HTTPS | Private HTTPS | Private HTTP |
| --- | --- | --- | --- | --- |
| `public-only` (default) | Yes | No | No | No |
| `private` | Yes | Yes | Yes | No |
| `private-http` | Yes | Yes | Yes | Yes |

Use **由 Host 指定地址** for a local service. Examples include
`http://127.0.0.1:11434/v1/messages`, `http://model-gateway:8080/v1/messages`
and `https://inference.internal.example:8443/v1/messages`. The service must
implement Messages. Loopback refers to the executing Host's network
namespace. In Docker use the service name on a shared network to reach
another container. Ordinary internal services can explicitly select
**免认证**. Omit `apiKey` in that case. HTTP sends prompts and any upstream
credential in clear text. Use it only on a trusted network.

Public names must resolve exclusively to public addresses. Private service
names must resolve to RFC 1918 or IPv6 unique-local addresses. Use an
explicit loopback literal or `localhost` for a loopback target. The Host
checks literals and all DNS answers at adoption and enforces the selected
range when connecting. Mixed answers, metadata endpoints, link-local,
multicast and reserved ranges are rejected. Keep network egress controls
in place and provision trusted TLS certificates. A local reference cannot
inherit official or public Magpie quota permission, even with the same name.

Diagnose a name in the executing Host's namespace with the same JDK and
resolver settings as the Runtime. In `jshell` run
`java.util.Arrays.toString(java.net.InetAddress.getAllByName("model-gateway"))`
for the intended service. If resolution fails, check container membership
and DNS search domains. For `198.18.0.0/15` check the proxy's Fake-IP mode
and use a resolver that returns actual destination addresses. Remove stale
`-Djdk.net.hosts.file` overrides from the service launch after validating
normal resolution. Do not publish internal names to external resolvers.

### Connect an instance

1. Sign in over HTTPS with `chat.use` and `projects.manage` on Project `chat`. Open **模型服务 → 内置供给**. Check the managed Host key.
2. Choose **添加账号** and select an existing API channel. If needed,
   use **添加 API 渠道** to open the channel form. Select a preset or
   **手动填写**. For a fixed service, enter a public HTTPS DNS name on port 443 and a
   complete path ending in `/v1/messages`. Choose Bearer or x-api-key and
   give each actual model its exact upstream name. Include identity mappings.
   The server checks the address at creation and checks all resolved addresses
   on connection. For an internal service enter the address on first Host
   adoption. A later account reuses that exact target. URL credentials,
   queries and fragments are rejected. Proxy use, redirects and
   automatic retries are disabled. Review the destination and the supplier's
   data terms yourself. Public reachability alone does not establish trust.
3. Add an instance on that channel. Confirm the full destination before
   entering a fresh upstream key when required, select its model subset and set one budget
   shared across those models. The Host limit of 15,000 counts all configured
   slots, including stopped instances. Save starts the instance disabled.
   The installed mapping stays fixed. Use a new channel and instance to
   change the destination.
4. On the disabled instance, optionally select one installed protocol and
   model for a direct check. Messages uses a non-streaming request with an
   eight-token output budget. Responses streams with `store=false` and
   `max_output_tokens=128`. Both may incur charges. Seedance uses a read-only
   GET and does not create a video. The Host allows 15 s and at most 64 KiB
   per check. Only the result and model evidence are shown. The check
   bypasses Task creation and Usage and leaves the instance disabled. Check
   with the supplier before repeating a request whose outcome is uncertain.
5. Confirm the address and enable. Compare installed routes, Worker samples
   and scheduling observations separately. Try Playground and follow the
   Message ID into Usage to identify the selected instance. Other instances
   for the same actual model remain eligible, including remote ones.

### Change or stop an instance

To add capacity with a second key, add another account on the same channel.
For an existing account, change the credential or capacity separately when
idle. A busy conflict keeps service running. To change a text account's
protocol and model selection, disable the instance, refresh until draining
finishes and then edit. Keep video on a separate account. A running
stream retains its old configuration through terminal delivery. A late
dispatch can fail during maintenance. Re-enable separately after a stopped
edit. Idle edits of an enabled instance restore service on success. Shrinking
keeps historical Worker IDs and manual pauses. Existing registrations can
outnumber installed routes. A stopped or disconnected route can remain a
candidate until availability evidence or lease recovery converges.

The server checks the displayed revision on each operation. Refresh after
conflicts and uncertain results. A saved enable intent can have a failed
installation. Check Group admission and storage, then explicitly retry enable
or disable the intent. Startup restores enabled instances without validation
calls. No background reconciler modifies the stored configuration.

### Protect and recover local storage

The platform encrypts built-in API credentials using JCA AES-GCM with fresh 96-bit nonces.
Authenticated context binds the deployment, usage, Host, instance, credential ID and key version.
Updates to concurrency leave unrelated instances and credential rows alone.
During a key change, persist the new ciphertext and quota binding changes together.
A failed post-commit Worker installation leaves the committed desired state available for repair.
Preserve permanent retirement IDs. Restore the deployment and the independently held
master key before admitting requests. Never derive historical authorization from a current Worker sample.

## Supply configuration

In **模型服务**, use **内置供给 → 生成供给配置** to prepare a declaration
for offline import or **远程 Host → 生成远程配置** for an independent Host.
Use online management for changes to managed instances. Choose a new Host
or additions to a known
Host. Managers need `chat.use` and `projects.manage` on `chat`. For a new Host choose the deployment, set the Host key and
select a registered API channel for each local reference. Check the complete
mapping, adoption revision and target. Each instance selects
a subset and shares one budget across those models. Confirm equivalent terms
for all instances serving the same ID. Review the JSON and deployment notes
before downloading. Treat private addresses and model maps as sensitive.

For an independent deployment start from **模型服务 → 服务概览 → 连接独立 Host**.
Only use the Worker HTTPS origin provided by the operator. The browser never
requests a supplier secret. Changing the target resets model selection, usage
type and health checks. An automatically generated ID and file path follow
the channel. Review custom IDs again before export and verify each file's
contents on the destination Host.

For a Remote Host file or an offline import source use **生成新增片段**.
To reference an existing channel,
first obtain its full declaration, then select **生成新增实例片段** in channel
details. With only Worker evidence, add a new channel explicitly. Back up the
private file and prepare a separate copy. Insert only absent members from
`builtin.additions.fragment.json` or `worker.additions.fragment.json` into
`apiProviders` and `providers`. Never replace an existing object or use a
fragment as a complete file. Preserve access mode, custom Worker keys, previous
credentials, health settings, status file and registration coordinates.
Check for collisions even on case-insensitive filesystems. The browser cannot
know every existing file or registration.

Place each HTTPS origin key in `credentials/upstream-<providerId>.key`
relative to the configuration file, readable only by the service account.
An unauthenticated local model uses `http://127.0.0.1:PORT/v1/messages`.
For a new remote Host put the Provider Access Key in `credentials/runtime.key`
and use the Worker HTTPS origin. Keep the generated status file
`worker-status.json` separate. Enable health waiting only for an origin that
implements the expected health endpoint. Never enter secrets in the file generator.

Run the [target Host's local check](../worker-host/packaging/chat_host_assets/README.md#offline-declarations)
on the complete staged file. Stop intake, drain active executions and stop
the process before installing a Remote Host file. Restart the Remote Host
through its existing local launcher. Retain the previous inputs privately.

In **Hosts** refresh the startup declaration or import the independent Host's
`supply-summary.json`. Check Host, channel, enabled models and replica ordinals.
Historical registrations may remain. No sample or connection count establishes
current candidate coverage. Check scheduling separately and verify one authorized
Messages call via Playground and its Usage record before relying on a new route.

## Built-in Host

For local delivery with no external model Worker, use the consumer inputs
and group merge below. In the private copy of `runtime.yaml` for XA LLM
omit the entire `worker-endpoints` block and skip the `XA_LLM_WORKER_WSS`
export. Keep the Group, target and access restrictions. Consumer's loopback
WebSocket Adapter can still serve other applications. A model Worker gateway,
supply key and external Host process are unnecessary for these local Workers.
For a mixed installation retain the Worker origin and ingress steps as well.

Enable managed supply with a stable Host key and a separate master key.
An existing file declaration may instead be supplied once to the offline
importer under `fileSupply`. Keep its credentials local to the operator.
The following source example requires a registered global channel named
`qwen-host` at revision 1. The instance chooses the subset served by the
local process.

```json
{
  "hostKey": "runtime-main",
  "requireQualifiedChannels": true,
  "apiProviders": {
    "local": {
      "definitionId": "qwen-host",
      "definitionRevision": 1,
      "addressMode": "host",
      "endpoint": "http://127.0.0.1:18090/v1/messages",
      "authentication": "none",
      "modelMapping": {"qwen3-0.6b": "qwen3-0.6b"}
    }
  },
  "providers": {
    "qwen-01": {
      "apiProvider": "local",
      "models": ["qwen3-0.6b"],
      "maxParallel": 2
    }
  }
}
```

For HTTPS origins see the [multi-instance example](#api-channels-and-resource-instances).

Use a unique, stable Host key (1–128 characters without slash or control
characters) and Provider IDs matching `[a-zA-Z0-9_-]{1,64}`. Declare 1–100
distinct actual model IDs per Provider. Aliases are resolved by the Gateway.
A positive integer `maxParallel` is shared by all those models. The Host
rejects totals above 15,000 before expanding identities. Keep interchangeable
Providers equivalent for data access, billing and acceptable use.

Only loopback HTTP at the exact path above permits a keyless upstream.
HTTPS requires `bearer` or `x-api-key` authentication and a trusted certificate.
Relative key paths resolve beside the JSON. Supply one private file per
credential (at most 4,096 bytes, printable ASCII without spaces, optional
final LF or CRLF). Disable inheritance on Windows and grant only the service
identity and deployment administrators access. On Linux use a private directory
and a service-readable mode 0600 file. Keep the files outside extracted
artifacts and static content. Never use Consumer or registration keys here.
Remote Host transport, per-replica key and health-wait fields are rejected.
A bad declaration fails startup. Startup sends no inference or health probes.

### API channels and resource instances

Both Host types accept the following fields alongside their existing Host settings.
A channel ID is local to this file. A Provider ID still identifies an instance
within the Host. The two fixed global definitions below use synthetic
endpoints. Replace the definition IDs, revisions, targets and mappings with
the reviewed values from your deployment. Supply three separate key files.

```json
{
  "hostKey": "local-supply",
  "requireQualifiedChannels": true,
  "apiProviders": {
    "direct": {
      "definitionId": "example-direct",
      "definitionRevision": 1,
      "endpoint": "https://direct.example.com/anthropic/v1/messages",
      "authentication": "bearer",
      "modelMapping": {"model-a": "origin-a", "model-b": "model-b"}
    },
    "gateway": {
      "definitionId": "example-relay",
      "definitionRevision": 1,
      "endpoint": "https://gateway.example.com/v1/messages",
      "authentication": "x-api-key",
      "modelMapping": {"model-a": "vendor/origin-a"}
    }
  },
  "providers": {
    "direct-01": {"apiProvider": "direct", "models": ["model-a", "model-b"],
      "apiKeyFile": "secrets/direct.key", "maxParallel": 2, "usageType": "pay-as-you-go"},
    "gateway-01": {"apiProvider": "gateway", "models": ["model-a"],
      "apiKeyFile": "secrets/first.key", "maxParallel": 1, "usageType": "subscription"},
    "gateway-02": {"apiProvider": "gateway", "models": ["model-a"],
      "apiKeyFile": "secrets/second.key", "maxParallel": 1, "usageType": "subscription"}
  }
}
```

Submit the file as `fileSupply` during offline import or copy the two maps into a
[remote configuration](../worker-host/packaging/chat_host_assets/README.md)
with `requireQualifiedChannels: true`. Retain the remote Worker origin,
Provider credential file and status path. Keep unchanged instances' IDs
and replica order. Approve each new remote reference before use.

- Set at most 100 exact entries per channel. Every actual model needs an explicit
  upstream spelling, including identical names. Keys and values follow the
  [model ID rules](../README.md#shared-model-capacity). Lookup happens once,
  without wildcard matching, chaining or a default model.
- Each instance opts into a nonempty subset of its channel mapping through
  `models`. Missing mappings fail startup on both Host types. Use the
  actual IDs registered in the model library. An offline check can validate
  local consistency. The Server verifies the reference against the current
  global definition. Client aliases belong at the Gateway.
- Keep credentials on instances. Each HTTPS instance needs its own
  `apiKeyFile`. Additional keys use separate instances. Assigning the same
  key twice can overcommit a supplier budget. A reference and inline
  `endpoint`, `authentication` or `apiKeys` cannot coexist on one instance.
- Migrate inline instances offline before starting the current Host. Prepare
  credential files separately. Serve only reviewed channel references.
- A channel ID uses the same format as a Provider ID. Optional `usageType`
  accepts `subscription`, `pay-as-you-go` or `self-hosted`. These labels
  describe the resource without changing selection, authorization or billing.
- Verify that **all** instances of one actual model are interchangeable for
  every authorized caller, including data handling, purpose and acceptable
  cost. For incompatible conditions use separate actual IDs with their own
  admission rules and separate instance model sets. Two IDs can explicitly
  map to the same upstream name. Client headers alone cannot enforce supplier
  permissions.

At startup check channel references, endpoint and authentication mode, mapping
coverage, credential paths and instance model declarations. A rejected declaration
requires a configuration correction. Passing those checks says nothing about
current capacity or the semantic equivalence of a supplier's model names.

### Changing a deployment

Keep configuration fixed throughout each Adapter run. Stop new requests,
let executions finish, stop the Runtime and confirm process exit before
replacing the files. Keep the previous private configuration for recovery.
Start one Runtime on the same scope, check readiness, deployment identities
and scheduling, then verify an authorized turn. If startup fails, correct the
file or restore the prior copy while stopped. A forced or unconfirmed shutdown
requires investigation of outstanding work before continuing.

Stable ordinals reuse their IDs. Lowering a count leaves the unused identities
registered. Check current routes and scheduling separately from sampled rows.
Registration is not evidence of a running Handler. No automatic pause, resume,
identity pruning or maintenance job runs on behalf of this file. Existing
administrative pauses survive restart.

## Platform machine

Verify and extract the standard server Runtime ZIP. Use Java 21, PostgreSQL 17,
Redis 7+ and the packaged staging ingress instructions. Keep private inputs
outside the extraction. The commands below run from the extracted Runtime root.

1. Follow `examples/consumer-business/README.md` to copy its three inputs into
   `/etc/xa-mass/business-inputs`. For a new deployment initialize the database
   with a private users seed and Batch Checks configuration. For an upgrade,
   preserve the existing database identity, scope and host groups. Follow the
   [upgrade procedure](../../distribution/server/POSTGRESQL.md#upgrades-and-recovery).
2. Copy the XA LLM overlay and add the Chat group to the group initializer.
   Configure the Runtime database credentials and required `apiProvider` dimension from
   [personal consumption](#personal-consumption) before starting inference.
   The overlay owns `scenarios.llm`, `chat-model-target`, the `chat-workers`
   target binding and the Provider group. Stop if your base already defines any of
   these with conflicting values. For external model Workers the public URI must point to the shared
   `runtime-websocket` Adapter on the same Worker origin as Prepare.
3. Use the packaged ingress for the Console even when all Workers run inside
   the Runtime. In the manual launch below set `XA_CONSOLE_ORIGIN` to the
   rendered HTTPS Console origin, for example `https://console.example.com`.
   Include a nonstandard port and omit the path. The deployment tool derives
   this value from `ingress` automatically.
4. For external Workers, in the deployment JSON for `examples/staging-ingress`, keep `example-workers`
   and other trusted groups in `worker_groups`, and set `provider_group` to
   `chat-workers`. Keep the two sets disjoint. Set the external HTTPS names,
   ports, certificate, existing Basic password file and TLS settings for your
   environment. Render and validate the configuration with the packaged tool.
   Keep the existing Provider policies of other groups. Move the Chat
   group off Basic during a stopped cutover. Recheck registration IDs.

```sh
set -eu
runtime=$PWD
inputs=/etc/xa-mass/business-inputs
# Use the restricted database login and XA_MASS_REDIS_SCOPE bound to this deployment.
cp examples/xa-llm/runtime.yaml "$inputs/llm.yaml"
# Before launching, apply the chosen Host settings to this private copy.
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
# External model Workers only
export XA_LLM_WORKER_WSS=wss://workers.example.com/api/v1/worker-delivery/websocket
: "${XA_MASS_REDIS_SCOPE:?set the scope bound to the initialized database}"
java -jar "$runtime/$jar" --spring.profiles.active=consumer \
  --xa.mass.ingress.portal-origin="${XA_CONSOLE_ORIGIN:?set the public HTTPS Console origin}" \
  --spring.config.additional-location="file:$inputs/runtime.yaml,file:$inputs/llm.yaml" \
  --spring.web.resources.static-locations="file:$runtime/frontend/dist/" \
  --xa.mass.worker-assembly.group-config-json="$groups"
```

The sample uses the consumer ports 18182 and 18183. Supply the deployment's
Redis URL through `XA_MASS_REDIS_URL`. Run one Pacer per scope. The Runtime
starts even when the Host is offline. Sign in through the existing Console.
Give the member `chat.use`, Project `chat` and an enabled user group with
the intended channel grants. The member issues a personal API key. For
external Workers grant the supply user `chat-workers` for inference and
`llm-host-managers` for management as needed. Supply requires `workers.provide` and no Project grants. Use that user's Access Key for Worker registration.
Open `/llm` for the personal model catalog or `/chat` for Playground.
Shared Worker observations require `runtime.view`. Verify the
consumer's model access before checking actual supply. Use the release's exact
ingress allowlist for the [application routes](../README.md#native-messages-gateway).

### Member creation

With XA LLM enabled, explicitly set
`xa.mass.scenarios.llm.member-creation-enabled: true` to allow
[member onboarding](../README.md#member-access). The default is false.
The platform creates the `member` preset independently of this switch.
The switch controls onboarding. A new customer gets only `chat` and retains
the same platform identity when further Projects are added.
Check the permitted groups before enrollment. A delegated creator can leave
the member unassigned or assign their own enabled user group. Commercial
conditions and destinations remain subject to the member's personal key.
Before creating a [custom role](../../server_jvm/README.md#capability-roles),
verify a recovery point that includes the current grants and key revocations.
For a legacy installation, complete the [offline migration](../../distribution/server/POSTGRESQL.md#offline-import)
before issuing new credentials.

Enable personal consumption and persistent Usage for [customer reporting](../README.md#customer-operations).
Manage the agent login, key rotation and Project grants in Console. In
**代理商管理**, a manager of Project `chat` selects the enabled groups an
agent may offer. Follow [customer activation](../README.md#customer-operations)
in separate browsers. The customer retains the claim secret and the agent
receives only the code. Confirm the roster includes a zero-usage customer.
Verify a second agent cannot read it. Revoking an agent leaves existing
customers and keys intact. Disabling enrollment preserves historical
assignments and read permissions. Check that the login application link and agent
confirmation action disappear when enrollment is disabled. Existing users
with prior calls should have their original service restored by a manager.

For [V10 cutover](../../distribution/server/POSTGRESQL.md#account-permission-cutover)
check the old restricted roles and retained supplier ownership before
opening admissions. A deployment must not reuse consumer or administrative
credentials for its Hosts. Grant the inference and management WorkerGroups
separately, then check actual channel approval. A rollback must preserve
revocations and account data. Never delete role rows to force a downgrade.

### Resource admission

With XA LLM enabled, incompatible declarations stop the shared Runtime during
startup. No online Host, live candidate or upstream call is required. Compare
the reported Group, function and Pool with [runtime.yaml](runtime.yaml).

| Startup failure | Check under `xa.mass.worker-assembly.target-pools` |
| --- | --- |
| Missing or different TARGET | Enable `chat-model-target` in `groups.chat-workers.pools` and bind `worker.chat.model` to that Pool through its `function-name`. |
| Incorrect `model` dimension | Under `pools.chat-model-target.dimensions`, set `source: worker`, `property-key: chat.models`, `required: true` and `multi-value: true`. A scalar cannot represent the Host's model array. |
| Missing protocol scope | For shared channels enable `messagesModel` from `chat.messages.models` and `responsesModel` from `chat.responses.models`. Both must be Worker collections (`required: false`, `multi-value: true`). The standard installer supplies them. |
| Missing qualified channel | Add the required scalar `apiProvider` from `llm.qualifiedApiProvider` for personal consumption. The Host-local channel label cannot qualify a Worker. |
| Incomplete affinity | Supply both [Worker scalars](#optional-provider-affinity) or omit both. |
| Rejected model query | Leave `$order` available for weighted selection. A literal dimension of that name expects a list and conflicts with the application's ordering object. |
| Rejected refill | Verify that the Group enables the declared Pool and its shared empty-target refill. Check the application's `candidate-count` (1–1,000). |

Keep at most six dimensions. Model, qualified channel, the two optional
protocol collections and both affinity fields use all six. Reconcile custom
dimensions before upgrading. Other compatible dimensions can appear in any order. An extra required
attribute such as `region` can exclude every Worker that lacks it. Once Hosts
register, inspect actual capabilities and verify a model request separately.
A startup check cannot establish current supply or upstream health.

After a disable, resize and enable cycle, a reconnect can retain a previous
[Worker hold](../../kernel_pacer_jvm/doc/dispatch/worker-serviceability-scheduling.md).
A connected socket alone does not prove immediate availability. Check
scheduling observation and actual receipt IDs independently. The binding
deadline remains five seconds. Never replay a request with an uncertain outcome.

### Optional Provider affinity

Enable [session affinity](../README.md#session-provider-affinity) on the
**platform machine** only for a trusted Group with equivalent usage, billing
and data permissions for each model. Hosts must provide `hostKey` and
`providerId` in their execution metadata. Keep the model dimension and add
both required scalars under `xa.mass.worker-assembly.target-pools.pools.chat-model-target.dimensions`.

```yaml
- name: host
  source: worker
  property-key: llm.hostKey
  required: true
- name: provider
  source: worker
  property-key: llm.providerId
  required: true
```

A partial or mistyped pair fails startup. Verify `providerAffinity` in the
read-only declaration and check the projected coordinates with `runtime.view`.
New Workers with qualifying properties participate without a Provider list.
Omit both affinity entries for weighted dispatch within the qualified channel.
Session headers are optional for ordinary Messages calls in either deployment.
Pin Runtime and Host versions independently and verify the actual combination.

## Remote instance management

In [qualified mode](#qualified-channels) stop and drain before sending
`RESIZE` with only `maxParallel` plus the usual operation and target
coordinates. The Runtime and Host reject `CONFIGURE`. Change a model subset by
replacing the instance on the resource machine.

This opt-in path needs a matching Runtime, Worker SDK and standalone JAR.
Keep the original software, group settings and a private backup of each
Host file. Use one active Runtime. Retain the same Redis scope, existing
inference channel ID, Provider account and Worker registration coordinates.

1. Keep the existing `chat-workers` group and add a group named
   `llm-host-managers` to the deployment's Worker Group JSON with
   `{"attributes":{},"eventCodes":["extension.worker.llm.host.manage"]}`.
   No Pool or refill is needed for management. Set
   `xa.mass.scenarios.llm.remote-management-enabled=true`. Replace
   `xa.mass.worker-provider.group-id` with
   `xa.mass.worker-provider.group-ids: [chat-workers, llm-host-managers]`.
   Match these in the rendered ingress using `provider_groups` instead of
   `provider_group`. Keep both groups out of the Basic list. Restart the Runtime.
2. Use one Provider Access Key file on the Host. Add
   `"management":{"enabled":true,"revision":1}` to the existing worker.json.
   Each provider can specify `"enabled":false` to start stopped. Omission
   keeps the original enabled intent. Even an empty providers object is
   valid in this mode. Keep the file and parent directory private, writable
   and on a filesystem supporting atomic replacement. Use one writer per
   configuration and a separate path for status. Run the existing offline
   check before starting the Host.
3. Check the [connection budgets](#high-concurrency) including the
   Manager Worker. Sign in over the trusted HTTPS entry with `chat.use` and
   `projects.manage` on Project `chat`. Follow the [workspace
   steps](../README.md#remote-host-management). The same process and Provider
   key serve both groups. Each enabled instance uses a JavaWorkerManager
   for its replicas and releases those resources after draining. The Manager
   Worker remains available for the next command. File snapshots remain
   the remote quota source.
4. The three admin endpoints under `/api/v1/llm/supply/hosts` discover
   registrations (GET, bounded to 1,000 identities, optional exact workerId),
   read one configuration page or one account (POST /observe) and submit
   an existing account change (POST /instances). The Server targets one
   Manager Worker ID and checks the registered supply user, client
   coordinate and `hostKey`. Later pages and
   changes also require the same process ID and revision. An unknown result
   requires readback. A successful save can precede successful installation.

Use file-backed credentials or explicit no-auth channels and default
replica IDs for editable instances. Custom registration coordinates keep an
instance read-only. Migrate legacy inline configurations offline before launch.
Remote writes are limited to `enabled` and `maxParallel`. Change a model set
by replacing the instance locally. The endpoint, authentication, credentials
and mapping stay local. A sibling lock excludes
competing managers. Stop the Host before manual edits. Detected file drift
blocks further writes. Never overwrite an externally changed file to recover.

To roll back, stop management writes and inspect outstanding operations.
Stop the independent process, retain its latest file privately, then restore
the original compatible configuration and JAR. Reconcile enabled intent
first to avoid reactivating a stopped subscription. Keep inference identity,
routes and approval settings. Finish outstanding retirement before disabling
the management entry. Do not delete Redis keys or hand-edit service records.

## Resource machine

Configure each instance with a reviewed local reference, a nonempty
`models` subset and one shared capacity. For an older file, follow the
[offline Host cutover](#cut-over-a-host) before launching the Worker JAR.

For an existing Messages gateway, download only the Host ZIP and SHA-256
sidecar. Verify the ZIP, unpack it and follow its root README. Check the
configuration with `java -jar llm-worker.jar --config worker.json --check --channel-review`.
Have an administrator approve the reviewed reference for the supply user.
A gateway on the same machine can use `http://127.0.0.1:3425/v1/messages`
with a separate Gateway key file and `awaitHealth: false`. Use the exact
actual IDs from the model library in the instance subset. Map each
one to the exact gateway spelling in `apiProviders.<channel>.modelMapping`.
The model directory alone cannot confirm inference access.

### Exact client names

Configure [model aliases](../README.md#desktop-gateway-and-discovery) on the
Runtime and keep the canonical IDs in Host `models`. Use the matching release's
ingress renderer to allow GET on the discovery path, including pagination.

### Model ID cutover

Treat a change of actual model ID as a separate maintenance operation.
Review permissions, use restrictions, group routes, aliases, Desktop names,
channel mappings and the inventory on every affected Host. Register the new
model, prepare replacement instances and approvals, drain old work and switch
the catalog and clients together. Compare real Worker identities, upstream
names and receipts. Restore the previous compatible snapshots and binaries
together on failure. Keep model changes separate from binary activation.

### Optional Qwen reference installation

Follow the [two-image kit](../worker-host/packaging/chat_host_assets/reference/README.md).
Review both local channels and their fingerprints before starting the service.
The kit provides inference without a Manager. For online management follow
[remote management](#remote-instance-management) separately.

## Existing Basic Hosts

Basic JSON and inline instances are offline [cutover inputs](#cut-over-a-host).
Use the original release tools to recover an unfinished old operation.
For the new deployment register with a dedicated Provider account, obtain
fresh approvals and recheck Worker identities and any Hourly allowlists.
Maintain separate recovery points for the protected stores and Host files.
Never count historical registrations as active capacity.

## Inference Task rotation

The optional policy bounds the number of managed Tasks for one logical
inference service on a **single active Runtime**. Default settings leave the
fixed Task in place. To enable rotation on the next boot, add these settings
to the existing XA LLM declaration.

```yaml
xa:
  mass:
    scenarios:
      llm:
        task-rotation:
          enabled: true
          interval: 6h
```

The default interval is six hours. Use at least one minute and, when enabled,
more than `xa.mass.task-retention.grace` (default one hour). A 60-second
fixed-delay maintenance check compares the persisted Task creation time
with the interval. An empty installation stays lazy. A wholly unused Task
does not force another generation. The first activation can adopt the
configured fixed Task only after verifying the complete service declaration.
Keep the same logical `channel-id`, Group, Pool, refill and Redis scope.
Unrelated older Tasks are outside the registration.

Allow room for a second RUNNING Task during the handover. Parked and paused
Tasks consume seats under the existing soft limit of 100. A failed approval
retains the current intake and the same preparation ID. Once the new Task is
published, existing calls retain the previous ID until they finish. The
[Server](../../server_jvm/README.md#rotating-service-tasks) waits for idle
retirement, then observes the close grace and purges the whole Task even if
the global background retention sweep is off. The sweep settings of other
Projects stay unchanged. No changes to the Worker Hosts are required.

Use **高级管理 → 配置观测** or `GET /api/v1/llm/configuration?include=lifecycle`
with chat access and `runtime.view` to compare the logical Channel, Tasks,
local uses and maintenance observation time. A due time is an estimate.
When maintenance is deferred, check client output, outstanding submissions,
ACTIVE Items, manual pauses, RUNNING seats and Redis health. Keep the current
service available where its identity is confirmed. Resolve ownership or
declaration conflicts before restarting. Never remove an individual Redis
key to force progress. The two-Task limit allows the serving Task to grow
while cleanup is blocked. Size memory using observed request rate, Item
size, drain time, grace and delayed memory release.

To stop future switches set `enabled: false`. Restart on the same scope.
The Runtime still restores the registered current identity and completes
outstanding retirement, including a previously reserved but unused Task.
An older binary cannot resume that registration. For a rollback close
ingress, drain and stop the service, preserve the deployment and registration
evidence, and restore a verified pre-rotation recovery point with the matching
fixed channel. If no safe recovery point exists, keep this version with
rotation disabled. Do not run two active Runtime processes against the same
service or restore a partial Redis snapshot.

## Native Messages

Register each model once under 模型库. Set aliases and
an optional default online. The deployment's candidate-count (1–1000, default 32)
covers the Pool. Keep the RPC Channel stable in a scope. Changing it requires
explicit reassembly. Do not start a new Host against
the previous inference protocol. Migrate existing endpoint paths explicitly and
keep Worker keys and credential modes intact.

```yaml
xa:
  mass:
    scenarios:
      llm:
        enabled: true
        candidate-count: 32
    kernel-pacer:
      execution-lease-by-group:
        chat-workers: 60s
```

The lease applies to every Worker in this Group, including Qwen. A missing
receipt can delay reuse for the full minute. Other Groups still default to five
seconds. Only grant Provider access to machines trusted with inference inputs.
At the Console origin check discovery with `GET /api/v1/llm/v1/models`.
Inference uses `POST /api/v1/llm/v1/messages`. Check the resolved model and
the [delivered result](../README.md#turn-evidence) separately from discovery.

For a separate resource machine, start from the
[standalone Worker example](../worker-host/packaging/chat_host_assets/worker.example.json).
For OpenCode Go, export your reviewed fixed channel, including its exact
mapping and revision. Choose the authorized models for this instance.
Keep the Worker Provider key and upstream key in separate private files.
Run [channel review](#cut-over-a-host), obtain approval and start the Host.

Use `bearer` for the OpenCode Go origin or `x-api-key` for an upstream
requiring that header. Only the Host sets it. For personal Go coding tasks,
check current model access and disable Use balance before running. Pass the
original Claude Code or OpenCode User-Agent and matching native session header.
Optional session headers affect Provider affinity only. See the
[Go subscription conditions](https://opencode.ai/docs/console/go/).
