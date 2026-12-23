# XA LLM on a shared XA Mass Runtime

The platform serves the XA LLM workspace and Anthropic Messages Gateway
alongside the Console. The independent Java Host connects to the Worker
origin for HTTPS Prepare and WSS. A built-in Host calls upstreams from the
Runtime itself. Both modes can serve the same model pool.

| Caller | Address | Credential |
| --- | --- | --- |
| Messages client | `https://<console>/api/v1/llm` | XA Mass Consumer key as Bearer |
| Worker Host | `https://<workers>` | Supply user's Provider key or the Group's Basic credential |
| Host's Messages Handler | Full upstream URL ending in `/v1/messages` | Origin credential held on the resource machine, if required |

Keep these credentials separate. A platform supply user authenticates Worker
registration. A Host's logical Provider declares models and shared parallelism.

## High concurrency

For a dedicated XA LLM Runtime the optional `high-concurrency.yaml` overlay
enables virtual HTTP threads and raises the shared application admission
limit to 2,048 sessions with a 4 MiB aggregate output queue. Append its absolute file URI **after** the normal
Runtime and LLM configuration in `spring.config.additional-location`. Keep
the overlay separate so removing it and restarting restores the previous
settings. Do not enable it globally on a shared installation without
checking the other applications. The HTTP executor changes for the entire
process. Review the effective `maxActiveSessions` on **配置观测**.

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
   an isolated Redis scope, the chat Worker Group and TARGET, a published
   catalog with a default model, and the two web entries. Enable
   [global definitions](#global-definitions), [personal consumption](#personal-consumption),
   [managed supply](#managed-supply), [member creation](#member-creation)
   and [cooldown](#instance-scheduling-cooldown) with their documented
   storage and access requirements. Publication, aliases, user allowlists
   and the default model are deployment choices. Registering a model in
   the workspace does not publish it. A ready site can have zero Workers.
2. **Connect the first subscription.** Sign in to Console, switch to
   XA LLM and open 模型库. Add Fiction Labs and the published IDs
   `lab-flash` and `lab-pro`. Under Provider 管理 choose 添加账号,
   then 添加 API 渠道. Register Subscription with the complete verified
   HTTPS Messages URL, Bearer authentication and the supplier names
   `fake-flash` and `fake-pro`. Check the address before entering
   the Pro B test credential. Select both models and four slots. Saving
   leaves supply disabled. Explicit verification submits one potentially
   billable request. Enable separately and check installed capacity.
3. **Invite a member.** In Console grant the trusted manager
   `llm-admin` and issue a login key. The manager opens 成员开通,
   creates Alice and privately delivers the one-time login key. In the
   administrator workspace create Developer under 模型分组, select both
   models under Subscription, review and confirm. Assign Alice under
   成员分组 and confirm the scope. The manager cannot grant that scope.
4. **Try the service as Alice.** Sign in separately at `/llm/`. Create
   and save a personal key. Use 接入指南 for the SDK base URL, select
   the key and Flash in Playground, then follow 查看本次调用 into personal
   Usage. Keep the platform key for login and the personal token for
   external inference. Check the model and Message ID.
5. **Operate.** Add another subscription to the existing channel with
   its own credential and shared capacity. To move a member between
   channels review the new destination before saving. Existing keys
   follow that change. Start a fresh conversation. When replacing a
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

## Qualified channels

For a new deployment choose a single global API Provider per execution
instance. Give direct OpenCode Go and Magpie-mediated OpenCode Go separate
definitions. For a Host-local gateway use `addressMode: host` with the
same authentication and exact mapping on each participating Host. Review
whether the gateway can route outside that source. If it can, register the
gateway itself. Discovery cannot verify an upstream account or its billing.
Manual Messages configuration follows the same rules.

Enable the following in the Runtime overlay. Keep the existing model
catalog and configured private storage paths when upgrading.

```yaml
xa:
  mass:
    scenarios:
      llm:
        require-qualified-channels: true
        definitions:
          enabled: true
          directory: /var/lib/xa-llm/definitions
        consumption:
          enabled: false
          directory: /var/lib/xa-llm/consumption
```

Add the required single-valued Worker dimension `apiProvider` backed by
`llm.qualifiedApiProvider` on the existing model TARGET Pool, as in
[personal consumption](#personal-consumption). Retain all other dimensions
and the Task's existing refill settings. Validate this composition before
admitting traffic. Missing dependencies or a wrong dimension prevent
startup. Unavailable protected state prevents qualified delivery. A worker
may still appear in a sample while prior inventory expires.

| Strict switch | Personal consumption | Admission |
| --- | --- | --- |
| Off (default) | Off | Existing model-only path, including legacy Basic and inline supply |
| Off | On | Existing personal channel and approval contract |
| On | Off | Platform credentials and model selection over qualified supply |
| On | On | Personal scope and the group's unique global channel for this maker, on qualified supply |

Approval storage shares the consumption directory and its lock. Enabling
only qualification leaves personal token authentication, group editing and
maker locking off. The independent manager group does not need a channel.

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
   For shared channels repeat the same complete mapping. Keep this file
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
   ingress and Runtime from Basic to [Provider access](#remote-instance-management)
   and enable strict qualification. Start with the application closed to users.
   Strict mode upgrades managed snapshots to v3 and consumption v2 to v3
   on open. It keeps prior ciphertext as a local recovery aid. Existing
   groups, memberships, personal key hashes and login accounts survive.
   The [v1 retirement contract](#retiring-legacy-personal-access) still
   applies. Withdraw and review old approvals with no fingerprint.
4. With platform administrator, chat Project, `chat.use` and `runtime.view`
   access, open remote approvals under API channels. Import only the JSON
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
   approvals and active account before handing off private input. Already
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

Default deployments use platform login for Messages. To cut a single
Runtime over to [personal API keys](../README.md#personal-api-keys), first
configure global definitions, publish models, assign each actual model to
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
          directory: /var/lib/xa-mass/llm-definitions
        consumption:
          enabled: true
          directory: /var/lib/xa-mass/llm-consumption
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
   Personal mode replaces platform credentials on the two external inference
   operations. It leaves workspace login unchanged. The first activation
   permanently locks nonempty maker relationships in the definitions store,
   including after switching back. Assigning a previously unknown maker
   remains possible. Use a new actual ID to change an existing attribution.
2. A platform administrator with `chat.use`, chat Project, `runtime.view` and
   `users.manage` selects actual models in **模型分组**, using one shared channel
   per maker. Review and confirm the change. Assign one group under **成员分组**.
   Membership starts empty. Changing the group changes subsequent calls from all
   the user's keys. Review prior destinations before opening existing conversations.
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

Keep `consumption.key` and `consumption.enc` together in a protected backup.
The lock enforces one local writer. The document holds token hashes, ownership,
model groups, membership and remote approvals. Keep its matching definitions and platform
accounts. Management verifies file integrity. Inference reads immutable memory
only. Loss or corruption detected at startup or during management closes
consumption until recovery and restart. Never restore a stale authorization
snapshot without reconciling withdrawn grants. Disable the feature only with
an explicit return to the original model-only policy and compatible pool
configuration. Other applications continue independently.

### Retiring legacy personal access

Consumption schema 2 replaces channel grants and per-key assignments. Before
upgrading, close external inference, drain requests and stop the old Runtime.
Back up the entire private consumption directory, definitions and corresponding
user directory. Keep rollback files private. Empty v1 grants and keys can upgrade
automatically. Existing grants or keys leave personal access unavailable until
an operator explicitly configures
`xa.mass.scenarios.llm.consumption.retire-legacy-access=true` for the cutover.
No fallback to platform inference occurs.

On initial conversion the exclusive writer keeps the original ciphertext in
`consumption.v1.enc` alongside the matching master key. A different existing
backup prevents conversion. It atomically installs an empty group directory
and personal credential set, preserving the remote approvals and their revision.
This retires **all** old personal tokens and direct grants. It leaves platform
login credentials, Host secrets, capacity and worker identity intact. Remove
the flag. A subsequent v2 restart never repeats conversion.

Verify approvals, create groups, assign users, issue fresh personal keys and
check discovery, actual delivery and Usage before reopening traffic. On
failure keep ingress closed, stop the new Runtime and restore the earlier
matching software and backed-up files. Reconcile old grants and revoked
credentials before enabling traffic because restoring the old snapshot can
reactivate old keys. Never delete a damaged directory to force initialization.

## Desktop mappings

Use a matched Gateway, ingress and workspace version. Back up the definitions
directory before the first edit. A v1 document starts with no mappings. Saving
the first one upgrades it to v2. Even clearing the last mapping keeps v2.
Older Runtimes reject v2. For rollback stop the Runtime and restore matching
definition files. Check changed authorizations and revoked keys before
restoring any old consumption snapshot.

1. Enable [personal consumption](#personal-consumption) for public access to
   the maker paths. Open **全局定义 → API 渠道** as a platform administrator
   with `chat.use`, chat Project and `runtime.view`. Use the same protected HTTPS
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
   save. Already saved entries remain in the directory. Changing just the
   upstream name leaves shared entries alone. The API uses the current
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

For a single Runtime, enable a separate, private, persistent directory.
Keep the usual valid Gateway catalog, default model, group and Streaming
assembly. No Host, managed supply or online Worker is required.

```yaml
xa:
  mass:
    scenarios:
      llm:
        definitions:
          enabled: true
          directory: /var/lib/xa-mass/llm-definitions
```

Default off. Use an absolute local path with a pre-existing private parent.
Keep this path disjoint from the managed Host directory. Follow the same
[local storage protections](#protect-and-recover-local-storage) for
`definitions.key`, `definitions.enc` and `definitions.lock`. The encryption
context is independent of any Host. Back up the matching files while stopped.
If verification fails, restore this directory separately. Do not delete it
to force initialization. Editing and new references stop. Existing installations retain their configuration. Qualified delivery stops
while the definition snapshot is unavailable. Catalog display uses the last trusted
in-memory definition or the startup declaration when none was loaded.

Sign in through the protected HTTPS workspace as a platform administrator
with chat Project access, `chat.use` and `runtime.view`.

1. Under **全局定义**, register makers and actual models. Select legacy
   catalog entries or enter new IDs. Registration grants no access. Stable
   IDs are permanent. This release allows additions and edits only.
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

The replacement procedure below applies to compatibility deployments only.
In [qualified mode](#qualified-channels), append new pairs, adopt under a
fresh local ID and add an instance. Existing mappings stay fixed.

Saving a global mapping leaves all installed copies intact. Inspect the
current and target versions under **内置供给 → 渠道详情**. Disable every instance
on that local channel and wait for verification, active work and terminal
sends to finish. Select replacement subsets in **查看差异与采用**. For
example, to switch from a Flash-only mapping to a Pro-only mapping send
`"modelsByProvider":{"subscription-01":["pro"]}` with the adoption.
Every unchanged subset must still be valid. The managed Host validates the
whole target snapshot, saves once and keeps instances disabled. Re-enable
them explicitly. Check scheduling readiness and a specific Message ID.

For a file Host, download the channel-link or channel-update fragment.
Confirm original ID, version, address and credentials. Work on a backup copy.
Merge the reference fields and replace the complete target mapping and only
the explicitly listed instance model arrays. Preserve every other field,
especially existing key paths and registration coordinates. For a legacy
unauthenticated loopback link explicitly record `none` after checking all
instances. Run the target Host's offline check before draining and stopping
the old process. Install the checked file, restart, then re-import its
summary. Revert to the saved complete file while stopped if needed.
No remote propagation or per-request directory lookup occurs.

## Provider setup presets

The workspace suggests these fixed Messages destinations and authentication
methods for new global definitions. Review them against the provider's
current instructions before entering any credentials.

| Service | Full target | Authentication |
| --- | --- | --- |
| [OpenCode Go](https://opencode.ai/docs/console/harnesses/claude-code/) | `https://opencode.ai/inference/go/anthropic/v1/messages` | Bearer |
| [DeepSeek](https://api-docs.deepseek.com/guides/anthropic_api) | `https://api.deepseek.com/anthropic/v1/messages` | Bearer |
| [Anthropic](https://platform.claude.com/docs/en/api/overview) | `https://api.anthropic.com/v1/messages` | x-api-key with a Developer API key |

The [service settings](../web/src/supply/references.ts) supply the reviewed
destination and authentication. Model candidates come from the
[bundled snapshot](../README.md#standard-model-reference). New channels start
with no selected models. Choose the intended exits before **保存渠道**. Resolve ambiguous
identities and purpose conflicts explicitly or exclude the affected entries.
Review maker registrations and possible changes to eligibility for existing
personal keys before saving. Every account, including the first, selects
its own subset. A channel mapping alone does not provision capacity.
Changing the reference list never updates a deployment.

Presets supply initial form values. They do not fetch vendor catalogs, test
keys, check balances, approve usage or update installed channels. Use
**自定义** for another target or **粘贴 JSON** for an explicit model list.
Selecting makers in the form adds explicit mappings from the current
library. It never subscribes a channel to future models. Check the channel's
actual support before saving, especially for coding subscriptions.
Confirm the upstream name for each actual ID and check the resource's
permitted users, data handling and use. Prefer an existing definition and
Host reference when appropriate. A matching display name alone proves nothing.

The Go preset accepts published coding-only IDs and unpublished supply.
Use dedicated coding IDs, retain the original coding client's session and
review [subscription conditions and balance settings](https://opencode.ai/docs/console/go/).
Before publishing staged supply, enforce the intended use in Gateway settings.
The preset does not add a Server policy. Skip the ordinary verification
request for coding-only service. For local Magpie or Qwen use the existing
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

1. In **Provider 管理**, choose **接入 Magpie**. Choose the public or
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
5. Enable each intended instance explicitly. Review catalog publication,
   coding restrictions and group grants separately. Original users,
   aliases, quotas and other channels are unchanged by discovery.

The admin-only POST `/api/v1/llm/supply/magpie/discover` accepts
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

Both managed and startup-file built-in Hosts use the installed Bearer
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

For a single Runtime with XA LLM enabled, choose either online management
or the startup file below. Independent Hosts can continue serving the pool.
Enable online access once in the deployment overlay. Give the Runtime user a
private persistent directory on a local filesystem with locking and atomic
rename. The parent must exist. The last directory can be created on first use.

```yaml
xa:
  mass:
    scenarios:
      llm:
        managed-supply:
          enabled: true
          host-key: runtime-main
          directory: /var/lib/xa-mass/llm-managed
```

Use a stable, unique Host key. Keep the directory outside the distribution,
static assets and log collection. Use owner-only permissions (0700 for the
directory and 0600 for files on POSIX). Do not share the directory across
Runtimes. No access key or initial Provider file is required for this Host.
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

1. Sign in over HTTPS as a platform administrator with Project `chat`,
   `chat.use` and `runtime.view`. Open **Provider 管理 → 内置供给**. Check the managed Host key.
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
   The installed mapping stays fixed until explicit adoption. Use
   a new channel and instance to change the destination.
4. Optionally confirm one potentially billable check of this disabled
   instance. Choose an authorized ordinary catalog model. The Host sends a
   fixed non-streaming Messages request with a budget of eight output tokens,
   a 15 s call timeout and a 64 KiB response limit. Only the check result and
   model evidence are shown. This direct check bypasses Task creation and
   Usage. It does not enable the instance. Do not repeat an uncertain request
   without checking with the supplier. Unlisted and coding-only supply can
   still be configured and enabled.
5. Confirm the address and enable. Compare installed routes, Worker samples
   and scheduling observations separately. Try Playground and follow the
   Message ID into Usage to identify the selected instance. Other instances
   for the same actual model remain eligible, including remote ones.

### Change or stop an instance

In compatibility mode, change a key, selected models, usage type or budget when
idle. A busy conflict keeps service running. To stop explicitly, disable
the instance, refresh until draining finishes and then edit. A running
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

Before first local adoption take a protected backup of the complete
directory. The first Host-addressed reference switches the encrypted
document to schema 2 and preserves the preceding ciphertext as
`supply.v1.enc`. Retain its matching key. To downgrade, stop the Host,
preserve the new state separately, restore the matching earlier directory
and Runtime together and check the original routes before reopening.
Never hand-edit the ciphertext or overwrite a different recovery point.
Policy changes leave the saved enable intent intact. On restart only
eligible instances install. Disable an affected instance explicitly if it
must stay stopped after the policy is restored.

An empty directory initializes an independent random key in `supply.key`,
an authenticated AES-256-GCM document in `supply.enc` and a file lock
`supply.lock`. The Host identity and format version are authenticated.
Transactions replace the encrypted file atomically. Protect the entire
directory. Anyone able to read both files or the running process may recover
credentials. Stop the Runtime to take a consistent protected backup, and
protect the key separately from the encrypted configuration.

Startup and management access check storage integrity. Ordinary inference
does no file polling. On detecting an invalid pair, permissions or ownership,
the Host stops accepting new work and rejects edits. Remote supply and other
applications can continue. Stop the Runtime, preserve the damaged directory,
restore the matching files and lock path under the original Host key and
owner, then restart and check enabled instances. A lost master key cannot be
reconstructed. If no backup exists, revoke affected credentials and provision
a fresh empty directory deliberately. Never clear a directory as a repair step.

## Supply configuration

From **Provider 管理**, use **内置供给 → 生成供给配置** for file-based built-in
supply or **远程 Host → 生成远程配置** for an independent Host. Choose a new Host or additions to a known
Host. Platform administrators need chat Project access, `chat.use` and
`runtime.view`. For a new Host choose the deployment, set the Host key and
add native Messages channels. Enter each actual model and its exact upstream
name, including identical names. Unlisted IDs are valid. Each instance selects
a subset and shares one budget across those models. Confirm equivalent terms
for all instances serving the same ID. Review the JSON and deployment notes
before downloading. Treat private addresses and model maps as sensitive.

For an existing Host use **生成新增片段**. To reference an existing channel,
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
or the trusted Basic JSON in `credentials/gateway.json`. Credential-free Runtime
access is for loopback HTTP development. Keep the generated status file
`worker-status.json` separate. Enable health waiting only for an origin that
implements the expected health endpoint. Never enter secrets in the file generator.

Run the [target Host's local check](../worker-host/packaging/chat_host_assets/README.md#offline-declarations)
on the complete staged file. Stop intake, drain active executions and stop
the process before installing the file. For built-in supply set
`xa.mass.scenarios.llm.built-in-host-file` and restart the Runtime. For remote
supply run `java -jar llm-worker.jar --config worker.json`. On failure restore
the previous file and matching credential references while stopped and restart.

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

Add this setting under the existing `xa.mass.scenarios.llm` section in the copy.
Leave it absent to keep external-only operation.

```yaml
built-in-host-file: /etc/xa-mass/llm/builtin.json
```

For a model listening locally, a minimal private `builtin.json` is

```json
{
  "hostKey": "runtime-main",
  "providers": {
    "local": {
      "endpoint": "http://127.0.0.1:18090/v1/messages",
      "models": ["qwen3-0.6b"],
      "maxParallel": 2
    }
  }
}
```

For a remote API, declare the models this instance supplies inside `providers`.
Publish the desired subset separately in the Gateway catalog.

```json
{
  "direct": {
    "endpoint": "https://provider.example.com/v1/messages",
    "models": ["model-a", "model-b"],
    "authentication": "bearer",
    "apiKeyFile": "secrets/direct.key",
    "maxParallel": 4
  }
}
```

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
within the Host. This example uses synthetic endpoints and three separately
provisioned keys.

```json
{
  "hostKey": "local-supply",
  "apiProviders": {
    "direct": {
      "endpoint": "https://direct.example.com/anthropic/v1/messages",
      "authentication": "bearer",
      "modelMapping": {"model-a": "origin-a", "model-b": "model-b"}
    },
    "gateway": {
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

Use this as a private built-in file, or copy both maps into the [external Host configuration](../worker-host/packaging/chat_host_assets/README.md)
while retaining its Runtime origin, registration credentials and status settings.
Stop admission, drain work and stop the affected process before changing files.
Retain the original Host and instance IDs, replica order and registration mode.
Changing to a channel reference alone preserves registration identity.

- Set at most 100 exact entries per channel. Every actual model needs an explicit
  upstream spelling, including identical names. Keys and values follow the
  [model ID rules](../README.md#shared-model-capacity). Lookup happens once,
  without wildcard matching, chaining or a default model.
- Each instance opts into a nonempty subset of its channel mapping through
  `models`. Missing mappings fail startup on both Host types. A valid model
  outside the Gateway catalog can register on either. Verify intended overlap
  by actual ID when publishing a model. Aliases apply only to client requests.
  A typo can leave the intended model without supply. Workers serving only
  unlisted IDs can still fill shared inventory, so check matching candidates
  for each published model. Keep Provider and Worker identities when changing
  only the catalog. Apply static configuration changes by restarting the
  affected process.
- Keep credentials on instances. Each HTTPS instance needs its own
  `apiKeyFile`. Additional keys use separate instances. Assigning the same
  key twice can overcommit a supplier budget. A reference and inline
  `endpoint`, `authentication` or `apiKeys` cannot coexist on one instance.
- Existing inline instances can coexist with references and keep identity
  mapping. The legacy per-replica `apiKeys` option stays limited to the
  external inline configuration. No file is rewritten during startup.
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

Verify and extract the standard server Runtime ZIP. Use Java 21, Redis 7+ and
the packaged staging ingress instructions. Keep writable inputs and state
outside the extraction. The commands below run from the extracted Runtime root.

1. Follow `examples/consumer-business/README.md` to copy its three inputs into
   `/etc/xa-mass/business-inputs`, set the private users seed and absolute data
   paths, and supply the existing Messages and Batch Checks configuration.
   Keep the existing Redis scope, data paths and other groups on upgrades.
2. Copy the XA LLM overlay and add the Chat group to the group initializer.
   The overlay owns `scenarios.llm`, `chat-model-target`, the `chat-workers`
   target binding and the Provider group. Stop if your base already defines any of
   these with conflicting values. For external model Workers the public URI must point to the shared
   `runtime-websocket` Adapter on the same Worker origin as Prepare.
3. For external Workers, in the deployment JSON for `examples/staging-ingress`, keep `example-workers`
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
Give the consumer `chat.use` and Project `chat`. For external Workers grant the supply user
`workerProvider` without Project grants. Issue separate keys using XA Mass.
Open `/llm` for the personal model catalog or `/chat` for Playground.
Management observations additionally require `runtime.view`. Verify the
consumer's model access before checking actual supply. Use the release's exact
ingress allowlist for the [application routes](../README.md#native-messages-gateway).

### Member creation

With XA LLM enabled, explicitly set
`xa.mass.scenarios.llm.member-creation-enabled: true` to allow
[member onboarding](../README.md#member-access). The default is false.
Check every model open to all chat users, including its billing and data
conditions. Explicit user allowlists reserve their IDs against delegation.
If every model has an explicit list, a newly delegated member starts with
zero usable models. Review the model scope shown before enrollment.
Before creating a [custom role](../../server_jvm/README.md#capability-roles),
take the same backup even on installations that already have both presets.
v4.26.0 cannot load a directory with additional roles.

1. Stop the instance and take a consistent backup of the user directory
   file or the entire control-plane SQLite database including any WAL state.
   Keep the backup private. A read-only classpath directory cannot enroll.
2. Start the upgraded Runtime. The Server validates old users and adds the
   [two fixed roles](../../server_jvm/README.md#llm-roles) together on first
   opt-in. An initialized SQLite directory is authoritative over its seed.
   Verify existing keys and grants before issuing any new credentials.
3. A platform administrator with user management assigns the application
   manager in Console. Disabling onboarding later keeps existing identities
   and restrictions. To revoke an account, clear its key in Console.
4. Before downgrading to a two-role binary, stop writes and restore the
   matching pre-upgrade backup. This loses subsequent directory changes
   and may restore older valid keys. Reconcile grants, key revocations and
   other control-plane writes before reopening access. Never delete role
   rows to force a downgrade.

### Resource admission

With XA LLM enabled, incompatible declarations stop the shared Runtime during
startup. No online Host, live candidate or upstream call is required. Compare
the reported Group, function and Pool with [runtime.yaml](runtime.yaml).

| Startup failure | Check under `xa.mass.worker-assembly.target-pools` |
| --- | --- |
| Missing or different TARGET | Enable `chat-model-target` in `groups.chat-workers.pools` and bind `worker.chat.model` to that Pool through its `function-name`. |
| Incorrect `model` dimension | Under `pools.chat-model-target.dimensions`, set `source: worker`, `property-key: chat.models`, `required: true` and `multi-value: true`. A scalar cannot represent the Host's model array. |
| Incomplete affinity | Supply both [Worker scalars](#optional-provider-affinity) or omit both. |
| Rejected model query | Leave `$order` available for weighted selection. A literal dimension of that name expects a list and conflicts with the application's ordering object. |
| Rejected refill | Verify that the Group enables the declared Pool and its shared empty-target refill. Check the application's `candidate-count` (1–1,000). |

Other compatible dimensions are allowed in any order. An extra required
attribute such as `region` can exclude every Worker that lacks it. Once Hosts
register, inspect actual capabilities and verify a model request separately.
A startup check cannot establish current supply or upstream health.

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
Omit both entries as in the supplied overlay for weighted model-only dispatch.
Session headers are optional for ordinary Messages calls in either deployment.
Pin Runtime and Host versions independently and verify the actual combination.

## Remote instance management

In [qualified mode](#qualified-channels) stop and drain before sending
`RESIZE` with only `maxParallel` plus the usual operation and target
coordinates. Both a strict Runtime and a strict Host reject the old
`CONFIGURE` operation. It remains available on compatibility deployments.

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
   independent Manager. Sign in as a platform administrator with chat access, chat.use and
   runtime.view, over the trusted HTTPS entry. Follow the [workspace
   steps](../README.md#remote-host-management). The Manager and inference
   Workers have independent lifetimes. A stopped provider releases its
   resources after draining. Each enabled provider in this mode owns one
   fixed JavaWorkerManager. Management-off Hosts retain their existing
   shared manager. Existing file snapshots remain the remote quota source.
4. The three admin endpoints under `/api/v1/llm/supply/hosts` discover
   registrations (GET, bounded to 1,000 identities, optional exact workerId),
   read one configuration page or one account (POST /observe) and submit
   an existing account change (POST /instances). Each operation addresses
   the authenticated owner, hostKey and one Manager ID. Later pages and
   changes also require the same process ID and revision. An unknown result
   requires readback. A successful save can precede successful installation.

Use file-backed credentials or explicit no-auth channels and default
replica IDs for editable instances. Inline providers and custom replica IDs
are read-only. Legacy inline keys make the entire document read-only.
Remote writes are limited to enabled, models and maxParallel. The endpoint,
authentication, credentials and mapping stay local. A sibling lock excludes
competing managers. Stop the Host before manual edits. Detected file drift
blocks further writes. Never overwrite an externally changed file to recover.

To roll back, stop management writes and inspect outstanding operations.
Stop the independent process, retain its latest file privately, then restore
the original compatible configuration and JAR. Reconcile enabled intent
first to avoid reactivating a stopped subscription. Keep inference identity,
routes and approval settings. Finish outstanding retirement before disabling
the management entry. Do not delete Redis keys or hand-edit service records.

## Resource machine

Pair the current overlay with a Host using `models` for every Provider. Before
upgrading, replace each legacy `model` field with a singleton array under
`models`. Keep Host keys and Provider IDs unchanged. The reference installer
checks the two pinned singleton sets. A standalone JAR can instead use multiple
admitted models per upstream as described under [shared capacity](../README.md#shared-model-capacity).


For an existing Messages gateway, download only the Host ZIP and SHA-256
sidecar. Verify the ZIP, unpack it and follow its root README. Check the
configuration with `java -jar llm-worker.jar --config worker.json --check`.
A gateway on the same machine can use `http://127.0.0.1:3425/v1/messages`
with a separate Gateway key file and `awaitHealth: false`. Use the exact
actual IDs in the Runtime model list and the chosen Worker subset. Map each
one to the exact gateway spelling in `apiProviders.<channel>.modelMapping`.
The model directory alone cannot confirm inference access.

### Exact client names

Configure [model aliases](../README.md#desktop-gateway-and-discovery) on the
Runtime and keep the canonical IDs in Host `models`. Use the matching release's
ingress renderer to allow GET on the discovery path, including pagination.
For an existing external Basic deployment with an explicit `channel-id`, the
upgrade operator accepts an aliases-only `--llm-config` input. List **all**
installed IDs in order with their desired `aliases` arrays, including empty
arrays to clear names. The following example assumes a single installed model.

```json
{"models":[{"id":"deepseek-flash","aliases":["claude-sonnet-5"]}]}
```

Check the dry run before activation. Existing grants, usage restrictions, Worker
properties and the shared inference Channel stay unchanged. Use a Runtime with
alias support. Older releases including 4.24.0 do not bind this field.

### Model ID cutover

This optional maintenance procedure covers **only** the following pair in an
installed external Basic deployment using platform credentials. Use a new,
verified Release with an operator supporting this input. No same-version
rewrite, provider-key migration or live switch is available.

| Host instance | Old ID and retained upstream request | New ID | Maker |
| --- | --- | --- | --- |
| `github-copilot` | `copilot/claude-haiku-4.5` | `claude-haiku-4.5` | Anthropic |
| `google-free` | `google/models/gemini-3.1-flash-lite` | `gemini-3.1-flash-lite` | Google |

1. Check the full installed catalog, exact versions, makers, destinations,
   aliases, grants and purposes. Confirm both makers in global definitions,
   including when the startup catalog omits the label. Check every Host
   locally. A sample of 100 Workers cannot exclude another supply source.
   Stop for an unknown maker, incompatible supply, existing target ID, or
   global channel or Desktop mapping still referring to an old ID. Review
   [eligibility](../README.md#actual-model-identity) independently of names.
   Keep Haiku 5.5 and coding restrictions separate.
2. Save private recovery copies of the Host files, Worker IDs and registration
   coordinates, and record the original definition labels. In the Host's
   private directory run the reviewed [operator helper](../../distribution/server/chat_reference.py)
   locally, with an absolute path to the helper if needed.

```sh
java -jar llm-worker.jar --config worker.json --check --supply-summary
python chat_reference.py migrate-model-ids --config worker.json --output worker.candidate.json
java -jar llm-worker.jar --config worker.candidate.json --check --supply-summary
```

Use a verified Host JAR supporting mappings and summaries. The helper creates
a new sibling file only. Secure the directory and check permissions. It opens
no key files. Normalize inline `apiKeys` separately before copying a deployment.
An affected inline instance gets its own unlinked channel with its instance
ID. A collision stops conversion. Preserve omitted authentication on unlinked
loopback HTTP without a key. Explicit `none` is reserved for a linked local
channel. An existing unlinked channel keeps the original outbound values.
Unknown mappings, linked target channels, unexpected instances and mixed
old/new capabilities require manual review. Compare both files locally for
identical endpoints, auth, file references, health options, all registration
keys in order, capacity and unrelated entries. Keep the check results private.

3. Pass exactly this file to the [upgrade operator](../../distribution/server/README.md)
   with `--chat-external-host --llm-config renames.json --dry-run` alongside
   the usual verified Release and Proof arguments. Check the installed hashes,
   summary, new default and planned pair before proceeding. Keep alias changes
   separate.

```json
{"modelRenames":[
  {"from":"copilot/claude-haiku-4.5","to":"claude-haiku-4.5"},
  {"from":"google/models/gemini-3.1-flash-lite","to":"gemini-3.1-flash-lite"}
]}
```

4. Register both new actual IDs under the verified makers through the
   workbench. Close external inference admission, drain requests and stop
   the affected Host. Run the same upgrade without `--dry-run`. Preserve
   the recovery point, Runtime scope, Group, Channel and inventory. Install
   the checked Host candidate in place and restart. Leave Redis and Worker
   registrations intact.
5. Before reopening, compare Worker IDs, properties, discovery, model count,
   grants, usage restrictions, route, credentials and capacity. Check JSON
   and streaming receipts against the retained upstream names. Each old
   client spelling must return HTTP 400 with zero origin calls. Update
   client model settings, Pi lists, scripts and pinned defaults. Start fresh
   sessions. There is no alias, history rewrite or affinity migration. Mark
   each unused old definition's display name `已停用 · 请使用 <new ID>`
   through the workbench. This label carries no access semantics.
6. On any mismatch, unexpected call or failed execution, keep admission closed.
   Stop the new Host, use the upgrade recovery point to roll back Runtime and
   Gateway, restore the original Host file and restart. Restore old display
   names with the normal definition editor. Verify the original catalog,
   permissions, identities and receipts before reopening. Unpublished new
   definitions may remain. Never edit protected definition storage directly.

### Optional Qwen reference installation

Use a Host kit supporting Provider authentication and both matching image
archives with verified checksums. The published v4.19.0 kit supports Basic only.
From the unpacked kit on a Linux amd64 machine with Java 21, Python 3, systemd
and Docker Compose v2, set an environment-specific stable unique Host name.
Provide a private UTF-8 file containing the supply user's key.

```sh
sudo python3 reference/install.py --assets ../assets --runtime https://workers.example.com \
  --host-key llm-host-01 --provider-access-key-file /secure/provider.key
```

For Basic deployments use `--gateway-credential-file /secure/gateway.json` instead.
For an independently managed Host use `java -jar llm-worker.jar --config worker.json`.
Keep model endpoint credentials on this machine. The Host owns its local
configuration, Qwen3 0.6B on 127.0.0.1:8080 with two slots and 1.7B on
127.0.0.1:8081 with one. It needs no Redis access or Runtime installation.

Match the three IDs in `/run/xa-mass-llm-worker/status.json` to the Runtime's
verified connections and model properties. Use the official Anthropic SDK to
send one request per declared model, then compare Worker IDs and provider metrics.

## Existing Basic Hosts

For the [4.28 to 4.29 Runtime upgrade](../../distribution/server/RELEASE-4.29.md#upgrade-from-428),
retain platform login, both Basic Host identities and the installed Task
declaration. Back up the protected definitions and managed supply directories
with their keys. Keep [remote management](#remote-instance-management) and
[personal consumption](#personal-consumption) separate from this cutover.

For the [4.27 to 4.28 Runtime upgrade](../../distribution/server/RELEASE-4.28.md#upgrade-from-427),
keep the current platform credentials, TARGET schema and external Basic
Hosts. Re-render the ingress and verify discovery and Messages with the
existing client identity. Schedule [personal consumption](#personal-consumption)
separately. Basic authentication cannot qualify a remote channel for personal keys.

For the [4.26 to 4.27 Runtime upgrade](../../distribution/server/RELEASE-4.27.md#upgrade-from-426),
retain the deployed Basic Hosts, their keys, the existing Channel and current
access policy. Omit `--llm-config`. Review [input budgets](#long-messages),
the ingress and the effective configuration after restart. Upgrading Runtime
alone leaves the Host binaries unchanged. Use the matching Host release for
new channel mappings, detailed CLI checks and the tested long-input path.
Enabling [managed supply](#managed-supply) is a separate operator decision.

For the [4.25 to 4.26 Runtime upgrade](../../distribution/server/RELEASE-4.26.md#upgrade-from-425),
keep both verified v4.24 Hosts and omit `--llm-config`. Check
[resource admission](#resource-admission) before switching and treat
[member creation](#member-creation) as a separate directory migration.
Check the entire connected inventory separately from the UI sample. Verify
the two Qwen calls against the actual message IDs in personal Usage.

For a 4.23 installation changing the shared inventory target, follow the
[4.24 cutover](../../distribution/server/RELEASE-4.24.md#upgrade-from-423).
Set `xa.mass.scenarios.llm.channel-id` once per deployment when a new Task
declaration is required. Keep it stable across catalog and Provider changes.
It defaults to `project-rpc-llm-inference`. A custom ID uses the prefix
`project-rpc-llm-` and 1–48 lowercase ASCII letters, digits or hyphens,
starting with a letter or digit. Preserve the previous idle Task for rollback.

Use the [4.23 upgrade](../../distribution/server/RELEASE-4.23.md#upgrade-from-422) for existing 4.22 Basic deployments. Keep the Basic Group out of provider_group.
Give each additional trusted Host a separate Basic login. Keep a private
`gatewayCredentialFile` containing keyId and secret next to its worker.json.
A generic Host needs the ZIP, its checksum and Java 21. Run the offline
check before enabling the packaged systemd unit. Check access to external
resources and effective consumer grants before making the supply available.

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

Use **运行观测 → 配置观测** or `GET /api/v1/llm/configuration?include=lifecycle`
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

Use `xa.mass.scenarios.llm` in the supplied overlay. The local example declares
two Qwen models. For a Gateway without local containers replace that list entirely
with the HTTPS models and run the JAR directly. A mixed deployment uses the union
of the declarations. Declare each model once. One candidate-count (1–1000, default 32) covers the Pool.
The default must be in the list. Keep the RPC Channel declaration stable in a
scope. Changing it requires explicit reassembly. Do not start a new Host against
the previous inference protocol. Migrate existing endpoint paths explicitly and
keep Worker keys and credential modes intact.

```yaml
xa:
  mass:
    scenarios:
      llm:
        enabled: true
        default-model: claude-haiku-5-5
        models:
          - id: claude-haiku-5-5
            allowed-user-ids: ["1000"]
            coding-only: true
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

Run the same candidate JAR on a separate machine with
`java -jar llm-worker.jar --config worker.json`. Use the real Worker origin
and keep the two single-line secrets in separate private files next to the
configuration. No model container or upstream health endpoint is required.

```json
{
  "hostKey": "llm-host-go-01",
  "runtimeApiBaseUrl": "https://workers.example.com",
  "providerAccessKeyFile": "./provider.key",
  "statusFile": "./worker-status.json",
  "providers": {
    "opencode-go": {
      "endpoint": "https://opencode.ai/inference/go/anthropic/v1/messages",
      "models": ["claude-haiku-5-5"],
      "apiKeyFile": "./upstream.key",
      "authentication": "bearer",
      "maxParallel": 1
    }
  }
}
```

Use `bearer` for the OpenCode Go origin or `x-api-key` for an upstream
requiring that header. Only the Host sets it. For personal Go coding tasks,
check current model access and disable Use balance before running. Pass the
original Claude Code or OpenCode User-Agent and matching native session header.
The optional SDK session header cannot establish coding-client eligibility. See the
[Go subscription conditions](https://opencode.ai/docs/console/go/).
