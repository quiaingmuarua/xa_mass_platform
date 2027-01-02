# XA LLM deployment and acceptance

Start with [DEPLOY.md](../../DEPLOY.md). Use the verified Runtime package and the
site's deployment.yaml. The YAML and JSON examples next to this guide illustrate
custom topologies. A standard installation needs no extra overlay.

## Choose the supply mode

For an upgrade keep the existing application flags. For a new site choose the
row matching the resources you will actually install. The template enables all
three checks. Set any unused flag to false.

| Resources | managed-supply | remote-supply | remote-management |
| --- | --- | --- | --- |
| Built-in only | true | false | false |
| Independent Host | false | true | false |
| Both, managed on their own machines | true | true | false |
| Both, with a remote Manager Worker | true | true | true |

Use `applications.llm.enabled`, `personal-consumption` and `usage` for member access.
Keep the original master key for managed supply. Remote management also requires
`management.enabled` on participating Hosts and a supplier grant for `llm-host-managers`.
External inference only needs `chat-workers`. Never disable a required check to open traffic.

## Video service

The native Seedance API is assembled with managed supply, PostgreSQL, Usage and personal
consumption. It shares `chat-workers`. In `deployment.yaml` set
`applications.llm.candidate-count` for your fleet. Provide the following
through `runtime.host-config`, merging the complete pool declaration with
your existing topology. Keep the existing `channel-id` and physical Task
registrations. The `video` block below is optional and only sets capacity.
Old `video.users` entries no longer grant or limit access.

```yaml
xa:
  mass:
    scenarios:
      llm:
        video:
          max-pending: 32
          max-request-bytes: 4194304
    worker-assembly:
      target-pools:
        pools:
          chat-model-target:
            function-name: worker.chat.model
            cooldown-until-property: llm.cooldownUntil
            dimensions:
              - {name: model, source: worker, property-key: chat.models, required: true, multi-value: true}
              - {name: apiProvider, source: worker, property-key: llm.qualifiedApiProvider, required: true}
              - {name: messagesModel, source: worker, property-key: chat.messages.models, required: false, multi-value: true}
              - {name: responsesModel, source: worker, property-key: chat.responses.models, required: false, multi-value: true}
              - {name: host, source: worker, property-key: llm.hostKey, required: true}
              - {name: provider, source: worker, property-key: llm.providerId, required: true}
        groups:
          chat-workers:
            pools:
              chat-model-target: {}
```

The installer fills in both optional collection dimensions for older
configurations. All six dimensions are used when Host affinity is enabled.
A template can include Messages, Responses and Seedance together. When
creating an account on a mixed reference specify `modelsByProtocol` for
text or for Seedance alone. Use distinct accounts for the two kinds.
Remote Hosts can install only the text routes. The group video switch
applies only to generation and leaves granted text access intact.

Check the required Host and provider properties on existing Workers before
changing pool dimensions. Authorize groups in the workspace.
The maximum encoded request can be set up to 8 MiB. Incomplete submissions
and active work share a configurable 1–4,096 task limit. The default shared
stock of 32 cannot guarantee coverage of a rare account. Size it to cover
the active fleet and configure an explicit model or channel refill target.
In one controlled setup, 112 shared candidates covered 100 chat and
11 video replicas. This is a topology example, not a capacity guarantee.

In **模型服务** choose Seedance Native, a fixed public HTTPS target and
Bearer. CheAPI uses `https://cheapi.cc/doubao/api/v3`, model catalog
verification and individual task lookups. Install the supplier credential
only in the account editor. For
Beijing Ark use `https://ark.cn-beijing.volces.com/api/v3`. For Krill use
`https://api.kbsfdxc.net/api/v3`. Do not interchange credentials. The
connection check validates list access only. After enabling the account,
select the channel in **用户组**. Review pricing, billing mode, models,
members and existing Keys before enabling **允许本组提交视频任务**. The
change takes effect online. Pausing preserves accepted work. Clients use
`https://CONSOLE_HOST/api/v1/llm/ark/v3` and their own personal Key.
Observe the account's outstanding tasks before decommissioning. Stop new
orders first and retain the original account for lookup. Emergency disable
also suspends lookup. An offline account cannot renew download links.

Video generation incurs upstream costs and requires explicit authorization.
It is never part of a normal install, upgrade, or hourly smoke check.
Paid tasks reserve points on acceptance and settle from confirmed generation
tokens. **使用情况 → 视频任务** shows holds, receipts and outstanding reviews.

## Reach the restricted console

Use an existing trusted operator network or an SSH tunnel to the Runtime host.
During acceptance a public 503 is expected. For a console on port 443 run the
following from the operator machine, substituting the actual SSH destination and
console hostname. Keep the tunnel open in a separate terminal.

    ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:18443:127.0.0.1:443 USER@RUNTIME_HOST
    curl --connect-to CONSOLE_HOST:443:127.0.0.1:18443 https://CONSOLE_HOST/llm/

For the browser use a fresh Chromium profile with
`--host-resolver-rules="MAP CONSOLE_HOST 127.0.0.1:18443"` and open
`https://CONSOLE_HOST/llm/`. Retain the original TLS name, certificate
verification and trusted sources. Use a different local port if 18443 is busy.

## Configure supply

On an existing installation check these settings without recreating them.

1. Sign in as the platform administrator. Check 模型库 for the actual model
   and API 渠道 for its channel and upstream model mapping.
2. For managed supply, open Provider 管理 → 内置供给. Add or check an enabled
   account with the intended model, credentials and parallelism. Keep upstream
   secrets out of deployment.yaml. Confirm installed Workers before testing.
3. For a remote Host, use the independent Worker Host ZIP and its README on the
   resource machine. Keep its existing supplier, Host key, worker.json, instance
   IDs, replica order and secret files. Check `java -jar llm-worker.jar --config
   worker.json --check --channel-review` there. In 用户管理 → Worker 授权 verify
   the supplier's groups. In API 渠道 → 远程渠道审批 check the exact supplier,
   Host, local channel and approved revision. Only approve reviewed inputs.
4. In Provider 管理 → 远程 Host, an approval alone gives no connection or
   capacity evidence. Expand a full sample when needed. On a connection shortfall,
   check the reported Host's `statusFile` and its actual unit, for example

       systemctl status xa-mass-llm-worker.service
       journalctl -u xa-mass-llm-worker.service --since "10 minutes ago" --no-pager

   Reconnecting replicas can recover without intervention. For exhausted replicas,
   confirm the Runtime is ready, check connectivity and any in-flight work, then
   restart only the affected Host service if authorized. For rejected replicas
   check the supplier key and group grant. Rerun deploy to read current evidence.
   The independent Host needs its own JAR upgrade to adopt new retry behavior.
   When updating an installed Host, use **Upgrade an installed Host** in
   the standalone Host ZIP's README. Leave an already compatible, healthy
   Host running. A colocated Worker Simulator has a separate service.

## Check a strict Worker inventory

Reuse the reviewed inventory on routine upgrades. To create or revise it, first
collect the old site's registrations as an administrator. POST the JSON number
`1000` to `/api/v1/runtime-view/worker-groups/chat-workers/workers:preview`.
Stop if the sample is full, any rows are unreadable or the returned count differs
from the sampled count. Compare each active identity with the built-in account
list or the matching remote Host's status file and reviewed channel settings.

Use the lowercase SHA-256 of the UTF-8 Worker ID without a newline
(`printf %s "$WORKER_ID" | sha256sum`, first column). Each value is the Host,
instance, replica as text, local channel, global definition, revision as text,
sorted model IDs and registered supplier ID (`null` for built-in). Example shape

    {
      "workers": {
        "WORKER_ID_DIGEST": ["lab", "p1", "1", "local", "direct", "2", ["flash"], "supplier"]
      },
      "recovery": ["OLD_ID_DIGEST"]
    }

Use `recovery` only for previously documented legacy IDs that are still
`unassociated` and in the `recovery` scheduling state. Check the latter with
`POST /api/v1/runtime-view/worker-groups/chat-workers/workers:scheduling-observe`
using arrays of up to 100 original Worker IDs. Never reclassify missing or
disconnected Workers to make the counts match. Preserve the previous file and
review changes before using a new private inventory.

## Prepare an acceptance member

**Automated upgrade.** Use the two commented sections under acceptance in
[the template](../../templates/deployment.yaml). Reserve a direct member with
only chat, disabled, no login or linked providers, no personal Keys and no
group. Use a separate enabled observation-only group that grants both exact
models on the selected global channel. When creation is explicitly allowed
set create-if-missing to true and review createMember in the input. An account
created by deploy stays disabled after cleanup. Keep the existing account
for the next upgrade. No administrator, supplier or third-party account is
a substitute. Follow the [target launcher](../../DEPLOY.md#agent-handoff).
A channel substitution or an extra call requires a new decision.

For other WebSocket groups declare worker-groups as a map of group name to
minimum connected and hot Workers (1 to 1000). The optional private
worker-group-inventory-file maps those group names to lists of lowercase
SHA-256 digests of the exact UTF-8 Worker IDs. The installer checks membership
and observes the IDs in batches of 100. At the 1000 preview limit, matched
proves coverage of the reviewed IDs only. Additional registrations beyond
the sample are unknown. Keep chat-workers in the strict inventory above.

**Manual verification.** The steps below apply when no automated member is configured.

On an existing site complete this check **before maintenance**. On a new site
use the restricted console after initialization. Use the console HTTPS name
even from the Runtime host. The platform rejects direct HTTP management
requests to the deployed Runtime with HTTP 403 (code `18023`).
Use the [tunnel above](#reach-the-restricted-console)
and retain certificate verification.

| Credential | Who uses it | Where |
| --- | --- | --- |
| Platform login | Administrator or member with separate credentials | Use a platform key or a linked GitHub or Google account in the browser. Deployment automation uses its own authorized key |
| Personal API Key | The designated ordinary member | Native models and Messages. Choose the same key in Playground |
| Provider Access Key | Supply user | Host registration. The upstream model secret is separate and stays on the resource machine |

1. In Console → 用户管理 check the designated member. The user must differ
   from the verifier. Check `GET /api/v1/users` for `enabled: true`
   and `chat` in `projectIds`. Look up the account's single role in
   `GET /api/v1/roles`. It must grant `chat.use` without management, delegated
   enrollment, customer reporting or supply rights. Check the admitted
   permissions using the member's own `GET /api/v1/me`.
2. In XA LLM → 用户组 and 成员管理 verify membership in an enabled group
   granting the actual channel and both test models. If no suitable
   member exists and account creation is authorized, use 成员管理 →
   创建成员, select the reviewed group and keep an acceptance-only
   member direct (no agent). Save the one-time login key privately.
   Never rotate another user's key to perform this check.
3. Sign in as that member in a separate browser profile. Check that
   个人 API Key offers the expected channel for each model maker.
   Confirm authorization to issue a temporary personal key and perform
   the two calls. Check model discovery before submitting a request.
   Keep the login method, personal key and membership valid until deploy
   accepts the pair. Follow the restart instruction if configured.
4. After verification, revoke the temporary personal key, confirm that
   its model discovery is rejected and close the member session. For a
   temporary account only, remove its test group access and use Console
   → 用户管理 → 停用账号. Check that the old login is refused.
   Retain an existing designated member's normal grants and login.

## Verify member access

1. In 用户组 and 成员管理 check that an approved ordinary member belongs to
   an enabled group granting the chosen channel and models. Sign in as that
   member in a separate browser profile. In 个人 API Key check the selected
   channel for each model maker. The platform login key is for the workspace,
   the member's personal key is for inference and the supplier key is for Workers.
2. Check 接入指南 and model discovery at `GET /api/v1/llm/v1/models` on
   the console origin. A missing model or 403 calls for checking group grants,
   Key selection and model restrictions before inspecting Worker connectivity.
3. **Only with authorization**, submit two requests to
   `POST /api/v1/llm/v1/messages`. Use `stream: false` for JSON, then
   `stream: true` for SSE. Playground in text mode can supply the SSE call. Use the same personal Key and the authorized
   channels. After an interruption inspect 使用情况 first. Never resend an
   uncertain request. Manual verification only reads existing calls.
4. Rerun the original deploy command. For `CONFIRM_CALLS` compare the two
   response formats, models and UTC start times against 使用情况. Append
   `--accept-calls CODE` using the returned confirmation only for the intended
   pair. If several calls match, use `--accept-calls JSON_ID SSE_ID`
   with the two Message IDs from call details. A call ID is a different identifier.
   The final check requires both live receipts and committed history.
5. Follow [acceptance and restart instructions](../../DEPLOY.md#accept).
   Check status, public access and one unchanged deploy. Revoke only temporary
   acceptance credentials and verify their rejection. Close the test tunnel.
