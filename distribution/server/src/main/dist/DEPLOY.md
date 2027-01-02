# XA Mass single-host deployment

**Existing installation** — From the verified target package, use the site's
original configuration and start at [Agent handoff](#agent-handoff).
**New installation** — Prepare the dependencies below and create one initial
administrator. For XA LLM, [choose the supply mode](examples/xa-llm/README.md#choose-the-supply-mode)
before copying the [template](templates/deployment.yaml).

This guide travels with the Runtime. No checkout or package registry access is needed at deploy time. The target is one dedicated Linux installation with systemd with LoadCredential, /run on tmpfs, Java 21 at /usr/bin/java, Python 3.10+, PostgreSQL 17 client tools, Redis CLI, unzip, and Nginx with HTTP/2, TLS, geo and auth_request support. Basic Worker Groups additionally require the www-data system user. Provide a dedicated non-root Runtime user, a PostgreSQL 17 database, Redis, available ports, real DNS names and certificates. The installer does not provision cloud infrastructure.

## Get the target

Obtain the Runtime ZIP and trusted SHA-256 from the selected Release. Check its checksum before extracting as root into a new root-owned directory. Use unzip to preserve the executable bit. Place the package and installed releases on a filesystem that permits execution, typically under /opt. Work from that directory. Keep the package separate from installed releases and outside temporary directories. Check the full version and commit in manifest.json. Never mix tools from different releases.

## Prepare one environment

Use templates/deployment.yaml as the starting point. Replace all examples. Provision the database and logins following tools/POSTGRESQL.md. The runtime and migrator password files each contain one password. For a remote PG server set database.root-certificate. Supply one Redis URL including the database number in redis.url-file. Bind the database to exactly one profile_ scope. Set a unique, stable deployment ID. The Runtime uses a dedicated systemd account. Give the administrator a private directory for secrets. Use restrictive permissions (0600), separate backups and a 32-byte random master key for managed LLM supply. Keep certificates, secrets and installed content outside /tmp and /var/tmp. The service user and Nginx workers must be able to traverse the configuration root. Store private inputs in separate 0700 subdirectories. Provide both ingress names in the certificate and pin a private issuer using ingress.trust-file.

Start with applications.llm.enabled set to true only when deploying XA LLM. To omit the application, use just `llm: {enabled: false}` with no supply flags. Select managed supply, remote supply or both. Remote management requires remote supply. An enabled managed installation needs a configured running instance for acceptance. Prepare the independent master key once, store its backup securely, and never regenerate it on upgrade. The launcher uses an owner-only systemd credential directly. Where systemd presents the credential through an ACL with a group mask, the launcher creates a private 0400 copy in its 0700 RuntimeDirectory under /run. This copy disappears on stop. Keep the source private. When upgrading a host with a local v5.0.0 credential override, retire that override during the stopped maintenance step and verify the effective unit before starting.

For Messages and Batch Checks copy examples/consumer-business/runtime.yaml and worker-groups.json to private operator inputs. Point runtime.host-config and runtime.groups-file to them. Set the application flags and supply initialization.batch-seed only for first initialization of Batch Checks. Declare any Basic Worker groups explicitly with their separate htpasswd file. Preserve the previous service Task declaration on takeover, including candidate count, Pool dimensions, affinity, lease and Worker addresses. Use the host overlay for custom topology. It may contain worker-assembly, worker-matching, project-assembly, kernel-pacer, task-rpc, task-retention, users.role-permission-grants-json, users.member-permission-grants-json, the runtime-websocket adapter report queue capacity and scenarios under xa.mass. Avoid a second copy of settings owned by deployment.yaml.

In the Host tab, remote inference and remote control have separate status.
For control, enable `applications.llm.remote-management` on the Runtime and
`management.enabled` on each participating Host. Grant the supplier
`llm-host-managers` for Manager registration. Existing inference needs no Manager.
For a built-in Host, `applications.llm.upstream-access` defaults to `public-only`.
Use a fixed public HTTPS channel for public services. Only opt into `private`
for a trusted private destination, or `private-http` for cleartext inside a
trusted network. The setting is host-wide and does not change personal Key grants.

For XA LLM on GCP Release Preview set `applications.llm.refresh-model-reference: true` in deployment.yaml. Allow HTTPS to models.dev during Prepare. A failed download or validation stops the upgrade before Drain. Preserve the versioned models-*.catalog under the configuration root with its operation record. Check the date in the model library after switching. The default for offline installations is the reference shipped in the Runtime.

For a first install use a new empty installation root. For an upgrade keep both roots and the original deployment ID. The verified package directory must be separate, owned and writable only by trusted administrators. Reserve the selected systemd unit names and both listener ports. Retain all active releases and backups independently.

For a new installation create the initial administrator once. The parent directory must already exist. This creates a private directory with users.json and administrator.key and refuses to overwrite it.

    ./xa-mass admin-seed --output /etc/xa-mass/bootstrap

Set initialization.administrator-seed and acceptance.administrator-key-file to those files. For an existing installation use an authorized existing administrator key. Never put secret values in the YAML. The deployer passes only runtime credentials to the service.

### Ordinary member upgrade

The platform uses `member` for ordinary accounts with zero or more Projects.
New requests and seeds reject `operator`. For V17 keep the installed runtime.yaml
untouched. In the target overlay retain only `admin` under role-permission-grants-json.
Run `deploy --dry-run`. Review `actual.accounts` for `ACCOUNT_CONFLICT` and
transfer only the listed `requiredMemberGrants` to exact member IDs. For example,
an installation where only `ops01` has a platform Project and a previous
runtime observation grant uses this host overlay.

```yaml
xa:
  mass:
    users:
      member-permission-grants-json: '{"ops01":["runtime.view"]}'
```

The only other supported exceptions are `batch-checks.configuration` and
`batch-checks.diagnostics` for members granted `batch-checks`. Reconcile every
conflict and repeat the preview before maintenance. The installer compares
both sources again after stopping the service. See tools/POSTGRESQL.md for
contract 10 and interrupted migration recovery. After startup verify the
member's `/api/v1/me` and saved `effectivePermissions` in `/api/v1/users`.

XA LLM member creation requires `chat.use` on the member template. If the
preview reports a narrow template, keep member creation disabled or reconcile
the template with the source owner. Enabling the feature grants no new access
to the template. A Runtime configuration change on V17 checks this setting
and every named member ID before drain and again before starting. The same
account check runs on the first takeover of a verified V17 import.

For a fresh install the installer checks the initial directory before creating
an operation or a schema. If `INITIAL_ACCOUNT_PREFLIGHT` appears, check the
empty database, the initial seed and the named accounts, then repeat the dry run.

An account named by a grant remains a member even when disabled or without
Projects. For HTTP 409 code 18031 remove its entry in the host overlay, apply
that change through `deploy` and then change the role. You can immediately
remove Projects, disable login or revoke a key.

## Browser login

Existing deployments can omit `authentication`. To offer browser login to
existing users, use one HTTPS Console origin for both workbenches. Keep an
enabled platform administrator's `xak_` available for recovery.

1. Register a GitHub OAuth App or Google web client privately. With the example
   host, the exact callback is `https://console.example.com/api/v1/auth/github/callback`
   or `https://console.example.com/api/v1/auth/google/callback`. Include any
   non-default HTTPS port. Keep Worker and Console domains separate.
2. In the template set `authentication.public-origin` to that Console origin
   without a path. Set `enabled: true`, `client-id` and `client-secret-file`
   under each selected provider. Use a private, absolute, one-line secret file
   per client. The unit passes it through systemd credentials. Neither the
   installer nor the disabled providers need internet access. Live login needs
   outbound HTTPS to the selected provider's authorization, token and user
   or signing-key endpoints. Keep the system clock accurate.
3. Run the normal dry-run and deploy. The installer reads `GET /api/v1/auth/providers`
   without a Bearer token and checks the enabled names, including an empty set.
   `LOGIN_PROVIDERS_MISMATCH` reports the expected and observed names.
   For `LOGIN_PROVIDERS_UNAVAILABLE`, check the local endpoint and ingress.
   A new activation stays restricted until verification passes. A failed
   login-list check on an already accepted, otherwise healthy installation
   reports the problem and preserves traffic. Fix the cause and rerun the
   same command. Keep callback query strings out of proxy logs.
4. Sign in with the existing platform key. In **登录方式**, choose **绑定 GitHub**
   or **绑定 Google**, authorize, verify both accounts and select **确认绑定**.
   Sign out, sign back in with the provider and check the original ID, Project
   and wallet. Ordinary login never creates an account.
5. Before disabling a provider check accounts relying on it and provide an
   alternate login. A restart ends browser sessions. If login fails, verify
   origin, callback, enabled client, credentials and clock. Use the emergency
   key for recovery. For a lost confirmation response, inspect **登录方式**
   before repeating anything. Never copy a callback, cookie or token into logs.

## Invite customers

Enable XA LLM consumption and member creation, and configure at least one
browser provider above. Upgrading creates no enabled invitation. In the XA LLM
customer view, a Project manager can create **直营邀请** for a free Playground
or observation-only group. For an agent, authorize a group in **可发放方案**.
The agent opens **邀请客户** and chooses a gift from their own shared wallet.
Optional limits count all successful signups and points sent across link rotations.
Verify /llm/invite through the HTTPS console origin. Keep the fragment private.
A blocked grant requires available funds and remaining budget. After a lost
response sign in with the same identity and check the workspace before retrying.

## Preserve the installation

Set `ingress.limits` to the reviewed listener limits. The template shows the supported keys. Count external Workers across all Basic and Provider groups and include Manager connections. Supply both required-worker-connections and required-per-credential to catch insufficient limits before stopping services. Account for both sides of proxied connections, open files and reconnection bursts. Keep any existing ACME webroot and update the certificate renewal hook to test and reload the dedicated ingress unit. Keep non-LLM Provider group IDs under `ingress.provider-groups`. The application supplies its own chat group IDs. Preserve the existing Basic credential contracts.

Keep the existing reviewed `acceptance.worker-inventory-file` for a strict upgrade. If the deployment has changed, [reconcile it against the old site](examples/xa-llm/README.md#check-a-strict-worker-inventory) before switching. A bounded read can confirm up to 999 registered identities. Scheduling and network reads use batches of at most 100.

## Model library upgrade

V25 requires Runtime contract 18. The offline upgrade preserves each old
channel and its adopted targets as a separate single-protocol definition.
Preserve the Redis scope. Review the Worker inventory and custom dimensions
before draining. The text Pool needs two optional collection dimensions
in addition to model, qualified channel and any affinity dimensions. Keep
the total within six. Upgrade legacy Hosts before adding a protocol.
Review the affected groups and Keys, install the desired mappings, approve
each new remote target and verify the instance scope and Worker count.
Use one Key for both clients where both mappings are granted on one channel.
The installer still verifies public Messages in JSON and SSE modes.
No extra paid Responses call is part of the upgrade.

V24 introduced Responses-only channels under Runtime contract 17. Their
existing identities and approvals are retained.

V23 requires Runtime contract 16. Review existing chat model grants before
switching. Authorized Keys can use the same chat models from any Messages
client and Playground. Withdraw incompatible grants on the old deployment
before the standard offline upgrade. Keep existing IDs and channel mappings.
Client session headers continue to provide optional Provider affinity.

V22 requires Runtime contract 15. Run the standard database upgrade before
starting this Runtime. New profile fields are optional. Existing models,
channels and prices need no operator input. Retain both model definitions
and profiles in the same database recovery point.

## Check Credits before switching

For a first V11 upgrade keep existing groups in observation mode until funded. Before any
later switch, compare the installed model reference with the candidate for paid groups.
Check changed prices, missing offers and zero multipliers with the Project administrator.
Drain paid usage before backup. Verify balances, adjustment receipts and the last paid calls
after a restore. Contract 5 prevents returning to binaries that do not charge.

V21 requires Runtime contract 14. Managed XA LLM with qualified supply and
Usage includes the [video service](examples/xa-llm/README.md#video-service).
Existing video grants initially pause new generation. Review eligible models,
group members, Keys, multiplier and charge mode before opening each group
in the workspace. No restart or deployment user list is required. Historical
video tasks remain unbilled. Restore wallet, holds, Keys and application
receipts from the same database point. Keep original provider identities
for accepted tasks. Do not generate a video as an upgrade check.

V20 requires Runtime contract 13. Preview balances, adjustments, limits and existing charges
keep their numeric values as service points. Deploy the matching clients with the server.
One point represents CNY 1 of service. All model price numbers are used directly as
point prices. Historical USD reference values retain their source currency.
Confirm the wallet value and Key limits without adding funds for this cutover.

V19 requires Runtime contract 12. Preserve call history and drain the Usage
Writer before upgrading. Resume with the same package and recovery point if
migration committed before validation. The background report rebuild publishes
recent dates first. Check **使用情况 → 业务对账** for coverage and missing evidence.
Older calls keep their recorded prices and any unknown final counters.
No manual repricing or live test purchase is needed.

V18 requires Runtime contract 11. Confirm the effective Usage reporting zone
before first startup (default Asia/Shanghai). This fixes the site wallet
calendar. Drain paid work and preserve a single stopped recovery point for all
wallet and application tables. After switching, a platform wallet manager can
inspect **钱包对账** to verify opening balances and activation time. The first
date covers only new entries since activation. Check original receipts after
uncertain responses. Never use a pre-V18 writer on this database or replay a
charge to repair report coverage. Resume an interrupted migration with the
original package, operation and recovery point.

When crossing V13, drain the previous Runtime before migration. Existing personal
API Keys keep their credentials and grants. Daily and total debit tracking starts
at upgrade. Keep the Usage reporting zone unchanged for a normal restart.
V13 requires Runtime contract 7. V14 raises the minimum to 8. Check Key status and spend
after restoration and reconcile rotations and revocations before reopening traffic.

When crossing V12, run the dry run with the previous Runtime online.
Finish or close pending Batch Checks Tasks there. Resolve any unconfirmed charge by
its original request ID. Take a stopped recovery point including the bound Redis scope.
The installer checks the old point ledger and archives it without converting the retired ledger into new balances.
For enabled Batch Checks enter each approved positive unit price in service points as a decimal
string in the proposed input. Use at most six fractional digits. The installer applies
only those fields, checks the configuration fingerprint and confirms the live catalog.
It does not fund any wallet. Funding and approving a Task each require separate authority.
Do not start an older binary after this migration.

V14 marks legacy accounts with an existing platform key as enabled and
leaves accounts without one disabled. It creates empty external identity
bindings. Check recovery access before maintenance. A pre-V14 executable
cannot enforce independent account status and cannot reopen this database.

## Agent handoff

Use the verified target directory and the **existing absolute configuration path**.
The commands below run on the target Linux host as root. Replace CONFIG once.
The target owns the operation even if the SSH client disconnects.

    VERSION=$(python3 -c 'import json; print("v" + json.load(open("manifest.json"))["version"])')
    CONFIG=/etc/xa-mass/deployment.yaml
    ./xa-mass status --config "$CONFIG"

1. Compare deploymentId, installedVersion, runningVersion and targetVersion.
   A new target can show an older installed version. Check incomplete and operationId first.
2. **incomplete is true**. Read stage, code, nextAction, acceptance.requests
   and recoveryPoint. DEPLOYMENT_RUNNING means wait for the original service.
   RECONCILE_CALLS, RESUME_CLEANUP and RESUME_DEPLOYMENT include nextCommand,
   an argument list for the original operation. Review the approved scope and
   [resume the recorded operation](#recover). If blocked, resolve the stated
   conflict first. Do not create a second input or repeat member calls.
3. **NO_CHANGE on the intended version**. Check traffic and installedVersionBinding.
   This invocation is finished. Old business receipts are evidence of installation.
   Use status --details only when a fresh fleet or receipt investigation is needed.
4. **New operation**. Continue below. Stop for a different deployment, an unexpected
   install or takeover, or missing business authority. No history or checkout is required.

## Install or upgrade

    ./xa-mass deploy --version "$VERSION" --config "$CONFIG" --dry-run

Check kind, databaseAction, plannedChanges, requiredInputs and ready. A read-only
dry run can exit successfully while still waiting for decisions. Resolve known
account, group, registration or configuration differences before maintenance.

For a new operation, present the installed and target versions, migration,
restart and ingress changes together with the outstanding decisions. Use
requiredInputs and inputTemplate for this request. Include any required
prices and the exact member, creation flag, group, channel, models and call
limits. Confirm costs and cleanup with the operator. The top-level acceptance
can describe the previous installation. Its verified calls grant no authority
for the next operation.

After a pause, check status first. Resume an existing operation with its
recorded decisions. If none started and the site may have changed, repeat
the dry run and use its new template. Reconfirm any changed scope.

- If ready is true and no decision is requested, run the command below.
- If ready is false, copy **only inputTemplate** to a new root-owned 0600 JSON
  file outside the package. Keep the deployment, source operation, target version,
  payload digest, approved group and model definition digest, business
  identities and request limits intact. Review all
  entries against the authority for this deployment. Fill only approved prices
  and set acceptance.authorized to true only for the exact two approved calls.
  Do not put passwords, keys or executable instructions in the file.
- The dry run checks the dedicated account, observation-only group and approved
  external supply on a running installation with the current account contract.
  For missing prerequisites see [member setup](examples/xa-llm/README.md#prepare-an-acceptance-member).
  External Host JARs remain on their own machines. A Host version marked
  not_observed requires separate evidence if a Host update is in scope.

Run **one** command according to the plan.

    ./xa-mass deploy --version "$VERSION" --config "$CONFIG"

When the plan requested inputs, use this form with the path of the reviewed file.

    ./xa-mass deploy --version "$VERSION" --config "$CONFIG" --inputs /run/xa-upgrade.json

The installer stores accepted decisions under one operation ID. Remove the private
input after the operation takes ownership. Never use an old input to authorize a
later upgrade. The database backup and receipts remain on the host.

For a v5.0.0 PostgreSQL deployment the installer reads the previous Provider groups from the installed runtime.yaml. Keep this file intact. See tools/POSTGRESQL.md for the one-time V5 and V6 conversion. You can turn off acceptance.verify-after-restart after the first PostgreSQL cutover. No new admin seed or legacy import is required.

V8 adds immutable customer assignments and requires Runtime contract 3. Review the customer assignment cutover in `tools/POSTGRESQL.md` before upgrading. Use this package's tools and Runtime together. No existing member is assigned automatically. Create agent accounts in Console and assign their offerable groups in XA LLM after deployment.

When upgrading across V10, inspect `accountPreflight` in the dry run. The
same check covers [V17 grants](#ordinary-member-upgrade) for accounts that
remain members after separating suppliers. If
`ACCOUNT_CONFLICT` lists a mixed account, preserve the registered supplier
ID and separate its business access before stopping the Runtime. If the
check is unavailable verify access to the bound PG and Redis. Repeat the
same dry run. The installer rechecks before Drain and again after stop.
For the account permission cutover, review the account plan and keep the
matching Runtime configuration, credentials, database and Redis recovery
point. The installer requires read access to registrations and scoped Redis
DUMP and PEXPIRETIME operations while stopped. Review any blocked mixed
accounts before resuming. See the account permission cutover in `tools/POSTGRESQL.md` for V10 and Runtime contract 4.

For an upgrade run these commands from the newly verified package with your existing configuration. Preserve the database, service name, roots, master key and scope. An unchanged deployment retains its PID, live grants, usage and recovery points. The host owns one Runtime unit and a dedicated service-name-ingress unit. Keep other listeners off these ports.

## Accept

Until the requested checks pass, the console is limited to loopback and configured trusted source networks. Keep 127.0.0.2 free for the admission probe. Reach the configured hostname over a trusted local tunnel with its original TLS name. Worker endpoints keep their own authentication. The normal member origin returns 503 during maintenance.

A new operation uses `acceptance.llm.json-model` and `sse-model` on the selected
channel. Both calls have Usage entrypoint `native` and distinct Message IDs.
Check `streaming=false` for JSON and `streaming=true` for SSE. Finish a pending
operation using its original release and receipts before changing installer inputs.

**Automatic member verification** runs only with the configured acceptance.member
and acceptance.llm and this operation's authorization. The target uses the real
HTTPS entry for member login, discovery, one Messages JSON request and one Messages SSE
request. The console does not need a remote browser. The installer
checks the committed records, revokes the temporary personal Key, removes the
temporary membership and disables the login. Expect acceptance.verified true,
two distinct callIds and cleanup done. A group in observation mode does not debit
Credits, but the selected upstream can still cost money. Successful delivery
requires the intended identity, model, channel, execution receipt, terminal
result and committed record without a debit. Missing optional usage data on
this observation-only check does not block service. Release Proof verifies
pricing and metering on controlled inputs.

**Manual verification** applies to sites without that configured pair. Follow the
[XA LLM checklist](examples/xa-llm/README.md) for restricted access and member calls.
Only with authorization, complete one Messages JSON call and one Messages SSE call
using the same ordinary member and personal Key after activation. Keep the member's
grants in place for verification. In this mode deploy only reads existing calls.

Run deploy again. It checks up to 100 recent completed calls, live receipts and committed Usage. If `CONFIRM_CALLS` describes the intended pair, replace CODE with `actual.confirmation` and run

    ./xa-mass deploy --version "$VERSION" --config "$CONFIG" --accept-calls CODE

For ambiguous results, append `--accept-calls JSON_ID SSE_ID` instead, using two distinct Message IDs from 使用情况. If persistence is catching up, reread the existing calls. Never resubmit an uncertain request. If the SSH session disconnects, use status to retrieve the last result.

Only existing file-based automation needs `calls.json`. Use mode 0600 in `acceptance.evidence-directory`. A file with this operation's ID explicitly confirms the selected pair on the next deploy.

    {"operationId":"CURRENT_OPERATION_ID","json":"JSON_MESSAGE_ID","sse":"SSE_MESSAGE_ID"}

For Worker shortfalls compare actual.hosts with the reviewed inventory. Check
externalHosts and standingWorkers for observed counts and sample coverage.
Automatic upgrades wait for approved chat Workers connected before maintenance.
Without a strict inventory, an already offline registration remains a separate
exception. A successful test call alone cannot certify recovery on another Host.
The management check reads the live provider inventory from each registered
Manager. It cannot verify a remote JAR.

For the first PG transition enable `acceptance.verify-after-restart` before starting deployment. The first accepted pair returns `RESTART_VERIFICATION_REQUIRED` with traffic still restricted. If manual, revoke the temporary key and confirm the rejection. Then restart the configured Runtime unit once with systemctl, wait for the original fleet, then run the same deploy command. It requires a different systemd invocation and PG run identity and compares the stored calls and inventory to the saved digests. No inference is issued. After verification, deploy opens normal traffic. With the option off, acceptance opens traffic directly.

A completed deployment reports ACCEPTED and traffic open (loopback on private installs).
Check installedVersionBinding and continuity. During a restart upgrade,
continuity reports the database binding and migration history. verifiedUsageId
appears only if a previous acceptance call was available and verified again.
Keep the operation ID and recovery point.
A repeat returns NO_CHANGE with the same PID and no new calls or backup. In manual mode
revoke the temporary Key and check that discovery rejects it. Verify public reachability
separately. Scheduled monitoring does not gate installation.

## Recover

    ./xa-mass status --config "$CONFIG"
    ./xa-mass deploy --version "$VERSION" --config "$CONFIG"

Check deployerActive before resuming. During verification, not_sent describes
an unused request, sent_or_unknown requires receipt reconciliation, and verified
means the installer already accepted the call. Use the returned nextCommand
only in the stated environment. Never substitute another personal Key when
resuming a pending request or reconciling an unknown result.

An active operation recovers its approved decisions on the target. If no operation
exists yet, use the dry run first. Never infer permission from the previous version.
The launcher reconciles existing services and skips confirmed work. A sent_or_unknown
call is resolved by the original Message ID or dedicated Key and entrypoint.
No unique receipt means wait or investigate the original call, never resend it.
A failed delivery or unexpected credential requires explicit reconciliation.
Use acceptance.cleanup and remaining to check temporary privileges. If protected
files were lost on reboot, verify the dedicated account and any surviving Key
before taking action. Never replace another user's credentials. An ordinary diagnostic
error during NO_CHANGE keeps the established admission state.

**Failed automatic verification only.** The ordinary manual instructions
under Accept do not apply here. For a recorded HTTP 4xx or 5xx in
acceptance.calls, inspect the original
attempt and resolve the cause with the service owner. Even a 504 can follow
upstream execution. The original authority is spent. Keep traffic restricted.
Only when cleanup is done and no request is unresolved can the owner separately
authorize a new manual pair. Use the same dedicated member, unchanged group,
models and channel, one new personal Key, public Messages JSON and SSE.
After recording the Message IDs, revoke that Key, remove the membership and
disable the login again. Confirm the existing calls without an inputs file.

    ./xa-mass deploy --version "$VERSION" --config "$CONFIG" --accept-calls JSON_ID SSE_ID

This checks only the new committed evidence after cleanup. It preserves the
original failure and records acceptance.confirmedMessages. An ambiguous send, mismatched
receipt or unfinished cleanup does not allow this exception.


Exit 0 indicates a successful command. Inspect status and traffic before concluding the service is open. Exit 2 indicates an in-progress operation or pending business evidence, 3 a blocked operation, 4 a failure. For interrupted work, status shows the last recorded obstacle after verifying the current deployment identity. Correct the indicated problem and rerun the same command. Use journalctl for the deployment unit xa-mass-deploy.service or your configured Runtime and ingress units. Never clear a live ownership marker, remove an installation to force a retry or reset the database.

For a legacy deployment stop writes and follow the explicit offline import and verification procedure in the packaged PostgreSQL guide first. Supply initialization.import-manifest and initialization.confirmation from that reviewed operation. Use clean installation paths and stop conflicting legacy units. No deploy command performs legacy conversion. Keep source recovery copies private and inaccessible to the Runtime.

Use tools/xa_mass_db.py backup and restore for separate operational backups. A restore requires a new empty database and review of all bindings and revocations. A compatible program downgrade uses its matching verified package against the current PG state. No automatic downgrade, restore or rollback occurs.
