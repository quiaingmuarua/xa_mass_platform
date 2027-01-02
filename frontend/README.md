# XA Mass Console

The Scenario product name is Batch Checks／批量检查. Its `batch-checks` routes,
API identifiers and source directory remain technical names; current Group bindings
are deployment-owned configuration and do not replace saved Task execution values.

Vue 3 console for Worker and unified Runtime Task observation/management (RPC calls, finite Tasks and cross-Project global scheduling), Scenario pages and public Demo. It is derived from Pure Admin Thin 6.2.0.
The workbenches share [browser login](../server_jvm/README.md#browser-login)
and support explicit platform keys in independent tabs. Server resolves each caller against the directory
and checks Project grants and Task ownership across task entrypoints.

The public [invitation landing page](../xa-llm/README.md#invited-customers)
under /llm/invite handles first-time members before the ordinary workspace
grant check. Keep the opaque fragment out of router return URLs. The same
tab retains the invitation only across the provider redirect. Confirm the
reviewed terms explicitly and use the existing Key editor after success.

## Access-key login and access

Open **登录方式** after signing in to bind or remove GitHub or Google.
Explicit key tabs ignore the browser cookie. Other tabs pin their browser
session instance on requests, recheck it on focus and receive logout notices.
A stale page must sign in again or explicitly choose the current account.
A key logout clears only that tab. Browser logout can clear an expired local
session. **退出所有浏览器登录** requires HTTP 204 from the Server. If the login
has expired, sign in again and explicitly repeat that operation. Other
devices may still be signed in until the Server confirms revocation.
**刷新用户** reloads users, roles, Projects and the enabled login providers.
If the provider list is unavailable, retry the refresh before removing a key
or restoring an externally linked user.
Reloading after a Runtime restart requires a new browser login.
[Console identity](src/console-identity.ts) uses `/api/v1/me` for the current
caller, permissions and Project scope. Login works with the management directory offline.
Only platform-wide managers with `users.manage` can fetch the [directory](src/user-directory-source.ts)
from `/api/v1/users` and `/api/v1/roles`. Opening **用户管理** loads the editor
on demand. It reuses the current login's pending or completed Project read
from the Console session. A failed Project refresh blocks scoped edits until
retry. A denial clears the Project snapshot. Grant lists and owner pickers
share the user and role read for this login. A failed read leaves dependent
edits unavailable. Worker and Batch Checks views can display stable IDs while
names load. Changing the login discards the directory and any pending reads.
A directory refresh cannot overwrite a confirmed edit or grant the caller new permissions.
Server owns the user directory. Its built-in development
directory includes `1000` (管理员), `1001` (用户 A) and `1002` (用户 B) with public keys
`xak_dev_<userId>` for local runs only. Admin manages users at `/?view=users`: userId,
name, role, Project grants and access keys. In **用户管理 → Worker 授权**, an administrator
selects a supplier with `workers.provide` and assigns one or more deployment-enabled WorkerGroups.
Search or filter the Supplier list, or open a user's grant summary directly. Closed groups
remain removable. Clear the selection and confirm to revoke all new Worker registration rights while keeping
the account and its key. Existing Worker IDs can still reconnect under the original
owner and receive work. Only this tab writes group membership. A failed write reloads the directory.
A supplier has no business Projects. A supplier login from either application
opens **我的供给** using `workers.provide` and the same tab credential. Console
rechecks the login without putting the key in the URL. The page lists granted Groups and requests a bounded sample of the supplier's own registered Worker IDs and scheduling states on demand. POST `/users`, PUT `/users/{userId}`
and the `access-key` operations persist through the Server directory; a built-in
classpath directory is read-only and reports that. User IDs cannot be changed after creation; the
currently logged-in user's profile is read-only to avoid changing an active caller;
its independent credit account can still be adjusted by an administrator.
[Role policy](src/access-policy.ts) applies the Server-provided labels, permissions,
Task scope, Project scope and home route. In **用户管理 → 角色管理** a platform administrator
sees `admin`, `member`, `agent` and `supplier` under **常用角色**. Switch to
**高级角色** to inspect restricted templates or add a
[capability role](../server_jvm/README.md#capability-roles). Both groups
reuse the loaded directory. A role's group has no effect on authorization.
Choose zero or more Projects for **普通成员**. The editor applies the same
Project bindings as Console navigation to the saved `effectivePermissions`.
The count and labels reflect the saved scope until the Server confirms a change.
For HTTP 409 code 18031, remove the account from the host's named member grants
and apply that configuration before changing roles. This conflict preserves
the original login methods.
The Console header identifies simulated data or the Runtime API on account
and wallet pages. Narrow screens keep the signed-in user and logout action
on a separate row.
Adding or removing a Project preserves login methods. Role and platform scope
changes invalidate previous keys and browser sessions. Withdrawing `chat`
stops new model use while preserving personal Keys and past usage.
Only the Mock projects member permissions locally. Its versioned demo state
starts afresh when moving from the previous directory format.

One account has one role. The administrator preset starts with assigned
scope. Only an explicit `allProjects` grants platform-wide scope. An empty
list grants no assigned Projects. Project managers enter **我的项目**, can
configure their own applications and cannot read cross-Project fleet data
or change shared resources. Ordinary users can create and operate their own
Messages and Batch Checks Tasks in authorized Projects. Model use still
requires its application grants and a personal Key.

The Console uses the [Server's Project discovery scope](../server_jvm/README.md#capability-roles)
for the directory and bound Groups. Mock resolves the same scope from the current
shared directory on each read. A denied Project read clears the affected
snapshot. A transient failure can retain the last successful result as stale.
Changing logins clears Project and Group snapshots and discards late responses.

Route metadata, navigation and
operation controls consume the same permission policy; Catalog availability is a
separate prerequisite. The Batch Checks configuration view declares its permission
alongside the route, without a path-regex allowlist.

[Login state](src/console-identity.ts) starts anonymous. The selected session or tab key (`xak_…`) resolves through `GET /api/v1/me`. Model-only users go directly to XA LLM. Observers land on Workers.
The effective permission set controls the home and application switcher. Only explicit key login stores a credential in the current tab's
`sessionStorage` under `xa-mass.console-access-key`; userId, role and label are never
trusted from storage and are re-resolved on reload. A rejected (`401`) or cleared key
returns to login and removes the stored key; other failures show an explicit retry and
never substitute Mock users. The old `xa-mass.console-user` value grants nothing.
Storage failure still permits an in-memory login.
Anonymous deep links lead to login and return to the permitted internal target;
otherwise admin lands on `/runtime/workers`. Operator prefers `/batch-checks`, then
`/messages` according to its Projects; without an admitted business entry it sees
the empty console at `/?view=home` with logout available.
The existing Server root mapping serves login on direct visits and reloads; no
new backend page mapping or `/login` compatibility route is added.
User management also uses that root mapping. Project grants control console
navigation and routing and are also enforced by Server task admission.

The top bar displays the current user, role and logout. Logout forgets the key
and unmounts the entire user console, releasing observations, Pinia state, filters
and local input. New login instances are distinct even for the same user ID.
Issued writes retain their original caller and may finish on the server; late
responses cannot update another login or initiate chained import/write requests.
Logout does not retry uncertain submissions. Reload and logout discard local
input; persisted Tasks are found through the shared Task API.

User management persists edits through the configured Server user directory and
issues or clears another user's key. An issued key appears once in a dialog with a
copy button and is not retained by any store; the current user's row has no key or
edit actions. A directory refresh that detects a change to the signed-in role,
its permissions or its scopes ends the session and prompts for a fresh login.
Name and assigned Project changes still take effect in the UI on re-entry.
A 401 on a role, user or key write clears only the login that issued it.
A 403 or 409 keeps the session. Server checks every new request independently.

Mock business sources live for the application, independently from the console's
login lifetime. Logout keeps created Mock Tasks available to the next authorized
user, while clearing page state. Mock operations resolve the explicit caller through the same application-lifetime
Mock directory used by login and user management, capturing its current role and
Project grants before business work. A changed directory governs the next operation; API and Mock return their admitted Task window. Pages apply
business display filters without another role-based ownership filter.
The explicit Mock directory uses [frontend-only fixtures](src/development-users.ts):
built-in users log in with the public keys `xak_dev_<userId>`, and issued Mock keys
are random. The shared demo retains its directory and business configuration in
the current tab across reloads. Reset from either login page or the authorized
workspace toolbar clears both applications and exits the login. API mode has
no built-in user fallback.

Task and Scenario methods take an explicit immutable caller snapshot captured at
login. The snapshot carries that login's key as a non-enumerable property, so
[callerHeaders](src/task-caller.ts) sends `Authorization: Bearer <key>` for the
captured login even after another login, while copies and serialization never contain
it. Read-only views and Direct Call without a captured caller use the current session
key. List query `userId` remains a target-owner filter. The RPC cURL example shows a
`Bearer <access key>` placeholder and never the real key. Unauthenticated UI cannot
issue protected operations.

Batch Checks list, detail, configuration and submission recovery capture a TaskCaller
for source operations. The separate ConsoleUser profile supplies display, permissions
and login-change comparisons; it carries no access key and is not an API caller.

Server supplies `metadata.userId` from the caller. Operator lists select the
caller's range before limiting and reject an explicit other owner; admin may
filter by user. Known Task reads, counts, input, results, approval, closure and
export continue using the shared Server policy. A 403 is a definite rejection,
never an unconfirmed mutation or a reason to substitute Mock. It prompts browser
refresh or logout/login; it never retries a write or changes the caller.

## User credit accounts

Open **我的钱包** for personal service points, or **用户管理 → 钱包** for a directory user.
Platform Wallet is shared by the user across authorized applications. It shows available and settled funds, unconfirmed spend and manual adjustments.
Use **核对调整** and **确认调整** to fund a directory account. Never invent a new
request ID after losing a reply. Use **查询原结果** first. Account data is scoped to
the current login. Project permissions alone never grant cross-user access.
While the wallet reports an unconfirmed balance, adjustment history and original
receipt lookup remain available. The panel hides stale balances and pauses new edits.

All customer balances and limits use points. Source currency labels describe the original reference only.
Platform wallet managers can open **钱包对账** or **期间对账** in a user's wallet.
Select up to 62 site dates. The overview includes every wallet in its totals even
when filtering the user list. Choose **存在差异** or **证据不足或待确认**, open a
user and select a day and source. A dash marks amounts that cannot be established.
Check the cutoff shown on each view. The receipt panel refreshes the entire posting
day's breakdown with every page. The live available balance can include later
changes. Select XA LLM to check raw debits
against the projection or choose the completion-date view to investigate late
settlement. Refresh manually. The Mock has no authoritative database evidence.
See [the report contract](../server_jvm/README.md#wallet-reconciliation).

The Batch Checks editor takes `unitPricePoints` as a decimal string. An empty migrated
price means that creation is disabled. Set a positive price to at most six decimal
places and activate the saved settings. Creating a Task fixes its price. Before
approval the dialog loads the actual seed count, amount and account availability.
The original attempt remains available when approval is interrupted.
The mock Console and Batch Checks use one shared account per user and store integer
millionths of a point for the demonstration. Live balances can have up to 16 decimal places.

## Requirements and local run

- Node 22.19 or newer, below Node 25
- pnpm 11.9 or newer, below pnpm 12

The checked `packageManager` and CI still execute pnpm 11.9.0; `engines` only
describes the supported local and hosting range.

- A [Server runtime](../distribution/server/README.md#source-launch) on `127.0.0.1:18082` for API mode

```text
pnpm install --frozen-lockfile
copy .env.example .env.local
pnpm dev --host 127.0.0.1
```

The default data source is the real API. Vite proxies relative `/api` requests
to `VITE_RUNTIME_PROXY_TARGET`; Server CORS is not enabled. Explicit Mock mode
is available through `pnpm dev:mock` and never activates as a fallback.
For live business pages, start [Scenario Preview](../distribution/server/PREVIEW.md#source-launch)
and set `VITE_RUNTIME_PROXY_TARGET=http://127.0.0.1:18500` before starting Vite.
The same `/api` proxy carries Runtime and business requests.

The documentation site has a separate development process. Run
`pnpm docs:dev --host 127.0.0.1` in a second frontend terminal alongside
`pnpm dev` (or `pnpm dev:mock`). VitePress listens on port `5174`; the Console
development server proxies `/docs` to it. Both processes are needed when
following the Console's documentation link during development.

The Code Dictionary is a current-build projection, so generate it before a
local Vite session. The OpenAPI Reference is a committed build-time projection;
regenerate it whenever the public Server API changes:

```powershell
.\gradlew.bat :distribution:server:generatePlatformDiagnosticCodes
.\gradlew.bat :server_jvm:exportOpenApiSnapshot
Set-Location frontend
corepack pnpm dev
```

Vite serves only the exact
`/reference/platform-diagnostic-codes.json` path from that build output. It
returns `404` when the projection is missing and never exposes the surrounding
Gradle build directory. Mock mode does not fabricate a dictionary.

The public Vercel deployment is built with `pnpm build:demo` and uses the same
XA LLM fixtures as `pnpm dev:llm`. `/messages` opens Console message tasks.
Use the application switcher or `/llm/login` for the model workspace.
Both applications run in explicit Mock mode. Platform Task and Direct Debug mutations remain disabled,
and no request is proxied to a local or remote Server. Real Runtime data is
served only by the frontend bundled with the Server Runtime on the same origin.
The public `/api-reference` (and Vercel-only `/scalar` alias) renders the
committed `/reference/openapi.json` snapshot with request execution disabled.
The live Server continues to own `/scalar` and `/v3/api-docs`.

Routes:

```text
/?view=users
/runtime/workers
/runtime/tasks?tab=rpc
/runtime/tasks?tab=finite
/runtime/tasks?tab=global
/storage/tasks
/api-reference
/reference/error-codes
/messages
/messages/tasks/:taskId
/batch-checks
/batch-checks/tasks/:taskId
```

The same navigation is available in a drawer on narrow screens.
The sidebar also links to the current origin's `/scalar` and `/docs/`.
On Vercel, the SPA maps `/scalar` to the same static API Reference; on the Java
Server, its MVC Scalar route takes precedence and stays live. The OpenAPI
snapshot is committed at `frontend/public/reference/openapi.json`. The
dictionary JSON is available at
`/reference/platform-diagnostic-codes.json`. The
[architecture guide](../doc/guide/architecture.md) introduces the project through
the same repository Owner documents used by Agents. Generated frontend,
documentation-site output and dictionary content are not committed.

## Build ownership

`pnpm build` writes the unified console to `dist`; `pnpm build:demo` writes
`dist-demo` for public hosting. Both also place the documentation site under
their output's `docs/` directory. `pnpm build --outDir <path>` does the same
for a custom output directory, including Distribution staging. There is one
frontend dependency graph.

Proof CI checks the site once in Docs Contract. Each consuming build verifies the
archive digest, then checks pages, commit identity and local references again
before publishing its own copy. `XA_MASS_CHECKED_DOCS` is set only for those CI
builds. The API build runs the type checker for both modes. Standalone commands
retain their own type check and site build.

The console owns navigation and page layout. Runtime and the task workbench share
a console-session provider for their directory, call history and drafts, while
each surface owns independent read snapshots and request generations. Invalid
Runtime configuration blocks only Runtime/workbench pages; Messages and Reference
remain independent of that configuration. No background reads are started by
the session provider.

Both built HTML entries inline [a small recovery script](entry-recovery.js)
that can run even when the application bundle is missing. A failed module or
lazy import offers a manual reload. After 15 seconds without a Vue mount,
the user can keep waiting or reload. The notice leaves an already mounted
application intact. [Boot](../server_boot_jvm/README.md#pages-and-configuration)
serves the current HTML for each network navigation and caches versioned assets.

## Documentation site

Frontend owns the VitePress presentation, local search, Mermaid rendering and
build integration at `/docs/`. It uses VitePress `1.6.4` and Mermaid `12.2.0`
from this module's existing `pnpm-lock.yaml`; there is no second package or lock.
[Documentation entrypoints](../doc/README.md) own reading routes, while mechanism,
configuration, API and proof content remains in its existing Owner Markdown.
The site renders those sources without maintaining copied mechanism narratives.

```text
pnpm docs:dev --host 127.0.0.1
pnpm docs:build
pnpm docs:check
```

`docs:build` builds the static site into `.vitepress-dist` and validates its
output. Run `docs:check` afterwards for documentation tests and another check of
that output and its links. Console builds include the site for API, Mock and custom-output
artifacts. [Distribution](../distribution/server/README.md) packages those assets
alongside the Console; the running Server serves them as static content.
The site neither calls Runtime APIs nor interprets a current deployment's state.
Documentation checks remain separate from the behavioral lanes in
[TESTING](../TESTING.md).

For the Vercel project with Root Directory `frontend`, keep **Include source
files outside of the Root Directory in the Build Step** enabled and automatic
unaffected-project skipping disabled. The repository's `ignoreCommand` owns
the skip decision: current Markdown anywhere in the repository, guide assets
and frontend inputs trigger a build; an absent or unavailable previous commit
also builds. These project settings allow the repository-level documentation
inputs to reach that decision. See the
[Vercel monorepo guidance](https://vercel.com/docs/monorepos/monorepo-faq).

The orphan `perf-lane-data` branch contains reports rather than application source.
Its publication step maintains its own `frontend/vercel.json` with
`git.deploymentEnabled=false`; the main/PR application configuration above remains
independent. The application `ignoreCommand` cannot handle that branch because its
application files are absent. See the
[performance report publication](../integrations/worker-call-performance/README.md#trend-and-ab).

## Messages business pages

`/messages` is the desktop Task workbench for users admitted to the Messages Project:
one loaded list, one operation menu per
row and a 760px result preview drawer. `/messages?view=create` is a single creation
page. `/messages/tasks/:taskId` opens the same drawer over the list; adding
`?view=create` opens it over the retained draft. Opening/closing previews does not
reload the list or discard its filters, table position or focus. Browser history
and direct links use the same routes; no new Server forwarding path is needed.

The business list excludes managed Tasks without fetching replacements. It retains
ordinary Tasks with missing metadata and shows unavailable values. The current
loaded batch is capped at 100; state tabs, application/country/date filters and
counts only describe that window. Both running bands display as sending, while
unknown states appear only in All. Tables scroll within bounded areas, with no
pagination, infinite loading or automatic polling.

### Applications and API boundary

`MessageTaskSource` supplies application choices. API consumes the ordered
Catalog `applications` list; Preview and Mock provide Demo (`demo-sim`), App A
(`app-a-sim`) and App B (`app-b-sim`). A deployment may expose a subset; one choice
is read-only. Invalid/missing Catalog data blocks creation, never selecting Mock.

New creation explicitly serializes appId, requestId, name, recipientCountry,
senderCountry and body. It rejects unlisted applications before submission and
never sends senderPhone or a client workerGroupId. New Tasks use inputVersion=3;
labels require the saved appId and actual Group to agree with Catalog. Historical
Tasks without appId show their Group without inventing an application identity.
Preview has no historical input-version or senderPhone compatibility path.

### Creation, import and management

Names are automatic, include application and sender/recipient country and time,
and never depend on imported count. Applications/countries and optional recipients
and Template content are the ordinary inputs. Template content is submitted
unchanged as `body`; the frontend checks only nonblank text and the existing
4096-character bound, without interpreting JSON or expanding template variables.
New drafts start with empty content. The generic hint states that the selected
application's Worker interprets the unchanged text. Lab JSON guidance is folded
and explicitly applies only to Workers configured as `lab-json`; there is no
frontend JSON parser or automatic receipt behavior inferred from the body.
Preview defaults to text sending. Creation acceptance is still separate from
Worker execution and external delivery. Mock examples use ordinary text and
later receipt progression remains an explicit demonstration action.

Empty creation and create-then-import both stop in review. UTF-8 TXT/paste uses a
browser worker, optional `+` normalization, duplicate skipping, country-prefix
validation and whole-input rejection on errors. The Catalog limits remain
100,000 unique recipients / 10 MiB per import. No CSV or number-detail table is
added. Independent import reuses the same editor. Only the latest confirmed import
receipt/source summary is retained in the console session, never persisted.

The draft captures the logged-in caller on opening. Requests retain that caller
through submission and reconciliation. Logout clears the local console and stops
chained imports; it neither cancels an already-issued server write nor replays it.

Request identity, application, generated name and wire payload freeze at first
submission. A definitive creation rejection before any known Task unlocks the
same draft for correction, retaining recipients, file source and the unused request
identity. Identity conflicts keep their original request for explicit resolution.
Creation uncertainty requires explicit reconciliation with the original
request; reconciliation never auto-imports or approves. A rejected reconciliation
keeps the earlier uncertainty and frozen input. Once a Task ID is known, import
failure cannot create another Task. Explicit re-import and refreshed actual
count recover the existing Task. Ending an attempt clears local input only. Drafts
survive local navigation within the console session; reload loses them. Numbers
are never stored in localStorage or other persistent browser storage.

Review menus offer import, count-confirmed approval and cancellation. Running menus
offer preview/closure; ended and unknown Tasks offer preview. Managed or incomplete business Tasks cannot
be mutated. Every management entry reads a fresh Task first; approval confirms that
observed count. Conflict requires a new read/confirmation. Closure preserves partial
progress and later receipts. Busy/stale state disables mutation, with independent
list/drawer reads and generation/focus guards against late responses.

### Preview and Mock evidence

Review Tasks show actual recipient count and read-only Template content directly;
empty execution metrics are hidden. Approval also displays the latest retrieved
template unchanged as text, with bounded keyboard-accessible scrolling for long
content. Other Tasks show at most 100
produced Results with preview-local number/status filters, explicit truncation and
matching counts. Whole-Task counts come from the source, never those rows. Sent,
delivered, read and replied are cumulative stages, not disjoint quantities. Terminal
scheduling is explicitly separate from later receipt updates; replies show the
latest content, without fabricating a reply history. Failures, malformed content,
missing business answers and empty previews remain distinct.

Task/Worker identities, actual sender phone and original configuration are collapsed
technical details. Missing import history is stated as unavailable. No operation
history, Messages export, pause/resume, copy-configuration or mobile redesign is
introduced. Read failures retain the previous snapshot/time; first failure offers
retry. Only initial reads, explicit actions and manual refresh make API requests.

Mock uses the same views and bounded windows with zero platform, product, Lab or
export requests. Its three application bindings are immutable per created Task and
part of request comparison. Explicit controls in the technical area advance sending,
finish scheduling, deliver/read/reply after terminality or fail the next read.
Refreshing itself never advances simulation, and no background timer is installed.

```powershell
cd frontend
pnpm dev:mock --host 127.0.0.1 --port 18501
```

Real multi-application assembly follows the
[Messages startup contract](../scenarios/message-campaigns-jvm/README.md#worker-供给与装配).
Mock behavior is not proof of real assembly, environment migration or Worker delivery.

### Shared Task observations and operations

Messages and Batch Checks compose `/projects/{projectId}/tasks` or its point-read
with `/projects/{projectId}/tasks:stats`; the latter sends at most 100 Task IDs.
Their `/{scenario}/tasks/{taskId}/results` response is only `{taskId, results,
truncated}`. Shared client code captures one caller for the composed request, maps
Score tags to display counts and preserves the bounded window. Result previews never
supply whole-task business-verdict statistics. Raw Result/Item-state reads remain
independent. The common finite client submits approval as `{expectedItemCount}`.
Scenario routes retain creation, import, business results and configuration/CSV.

Raw creation has a business requestId independent of `X-Request-Id`. Drafts retain
their original caller and request identity through parsing, submission and explicit
reconciliation; ending a raw attempt allocates a new requestId. New reads use the
current identity, old list/detail snapshots are invalidated on identity change, and
late preparation/call responses stay attached to their original operation.

## XA LLM workspace

[Seedance video](../xa-llm/video-api/README.md) adds a separate model filter,
SDK guide and task history. Enter through the model or personal Key. Personal
history can request temporary media links for its owner. Global account
tracing exposes no customer media. The Preview uses synthetic task rows only.
In API mode under **用户组**, review the mapped video prices, multiplier, affected users and
Keys before activating a channel. Permission withdrawal preserves accepted
work and saved Key selections. **视频接入指南** quotes an owned Key on demand.
**视频任务** separates the original reservation from the confirmed charge and
can filter unresolved tasks. Managers can recheck the original account. Only
a platform wallet manager who also manages chat can record a waiver.
Show video reservations within reserved points and Key occupancy. Customer
lists, exports, trends and agent months separate Messages and video pricing,
generation counts and actual debits. A video's tokens never enter text totals.

In a [local Preview](../distribution/server/PREVIEW.md#console-chat), use the printed
HTTP origin for both workspaces in the same tab. The integration guide uses the
current origin and keeps credentials out of URLs. The existing Vite proxies on
`127.0.0.1:5173` and `127.0.0.1:4173` preserve that browser's Host and Origin.
Platform error `18023` identifies an entry refusal. Keep the login, distinguish
permission failures from transport errors, and show unavailable grant information
as unknown. Never retry an unconfirmed write automatically.

The [customer workspace](../xa-llm/README.md#customer-operations) is a third
landing path alongside consumption and runtime observation. A login with
`chat.customers.view` enters `/llm/customers` directly, including from the
Console login. Navigation exposes only **客户概览**, **客户列表** and **消费明细**.
The shell skips catalog and runtime reads. The shared transport validates
CSV completion and the customer views check strict response shapes, cancel
stale reads and discard the previous login's data. Browser history may keep
filters. No login key or snapshot is placed in the URL.

Select a customer before opening history. History and call tracing use
the latest committed facts independently of the delayed daily report.
**核对本次累计** pins a detail page to a report. Request per-model or
per-channel analysis explicitly. The account directory loads before the
monthly report, so a busy report leaves management actions available.

Manage account credentials in **Console → 用户管理**. In XA LLM, chat
Project managers use **代理商管理** to assign offerable groups. The
[applicant's original tab](../xa-llm/README.md#customer-operations) keeps
the claim secret in memory. An agent sees only the code supplied by the
applicant and the permitted group choices. Customer history and export use
the same owner scope. An interrupted claim requires a status check.

**高级管理 → 配置观测** requests `configuration?include=lifecycle` with
the existing runtime observation grant. It shows the maintenance snapshot
and local users of each physical Task. It cannot switch or delete Tasks.
The development preview offers synthetic states for the same view.
Authorized call traces can include the original Task ID after cleanup.
See [inference rotation](../xa-llm/deployment/README.md#inference-task-rotation).

In **模型服务**, open an instance and choose **查看冷却** to inspect current
coverage. No membership query runs while just following a detail link.
[Scheduling cooldown](../xa-llm/README.md#instance-scheduling-cooldown) acts
on the confirmed replicas, including those beyond the display sample. Use
the local preview to set and clear a simulated deadline without a network call.

The brand switcher and **Scenarios → XA LLM** navigate to `/llm/`.
One Vite build emits `index.html` and `llm/index.html`. The [site](../xa-llm/README.md#console-workspace)
owns login, routing and Playground lifetime. **模型广场** at `/llm/` shows
the user's group or selected personal Key in card and list views. Open a model
to inspect its specifications, aliases and applicable channels. **模型库**
uses the same presentation for registered models. Text prices show the official
input and output reference per million tokens. A selected Key's channel quote
is separate. Video models have their own specifications and guide.
The member view never reads the administrator's full reference. Missing
specifications stay unknown. Cards show structured facts and capability tags.
The [consumption group demo](../xa-llm/web/README.md#消费组体验仅前端-mock)
shows group prices on each model card and the official reference in its
details. Local Qwen has a zero channel base price. **开始对话** supports
Messages and Responses for the selected model on the Key’s own channel.
The Claude Code and Codex guides open Playground with their respective
protocols. A different Key cannot silently change that choice.
Video has a separate guide.
Provider management groups built-in accounts by service and remote
instances by Host. Usage shows each model spelling, response time and token
consumption. The site shares the current tab key
and theme. A site page change preserves drafts and streams. Leaving the
document stops execution. The same login can restore its visible history
and drafts from the current tab but must supply the personal secret again.

The maker view accepts namespaced IDs. Filter the channel mapping suggestions by
maker and check the outgoing model name before reusing a model. In the preview,
the 经济组 fixture offers `claude-haiku-4.5` via `aggregator`.
Pi uses that ID. Usage shows the outbound `copilot/claude-haiku-4.5` separately.
Follow the [model identity rules](../xa-llm/README.md#actual-model-identity)
when adding more supply.

Run `pnpm dev:llm` from `frontend` and open
`http://127.0.0.1:18510/llm/login`. Both sites offer the same four demo
logins. Connect simulated supply as **供应商**, grant a group as **管理员**,
then start a customer application. The demo can switch to **代理商** in the
same document, approve the code and return to the applicant after logout.
Activate, sign in and issue a personal Key. A completed Playground turn appears
in that agent's customer summary. **重置演示数据** clears the tab's demo state.

`dev:mock` and `build:demo` use the same versioned, tab-local directory and
business state. Issued logins are checked against digests. Only a mock
session reference crosses documents. Never enter real credentials. Mock
streams, drafts, claim secrets and pending requests stay out of business
storage. The API build authenticates against the Runtime and has no demo
fallback. Development-only fixtures include `?preview=empty`,
`?preview=fleet`, `?preview=consumer` and `?preview=guide`.

Open `/llm/providers?tab=api-providers&preview=admin` for [global definitions](../xa-llm/deployment/README.md#global-definitions).
Administrators use **模型库** (`tab=actual-models`) to maintain deployed
models by maker. Registration immediately makes the model available for channel mapping.
Use **导入 JSON** to paste or upload a [v1 document](../xa-llm/README.md#model-library-json).
**导出 JSON** saves the maintained entries. Open one model and choose **编辑 JSON**
for a focused patch. **添加模型** combines the reference picker with pasted
IDs for one maker. This quick list skips duplicates and existing registrations.
The v1 document accepts several makers and rejects duplicate IDs.
Both paths show **核对变更** before one atomic save. **重新核对** reads the
directory and recomputes the changes after a conflict or lost response.
Only explicit confirmation writes remaining changes. Channel, Provider and
Magpie setup use this batch API for missing models and makers. They preserve
existing entries and commit registration before provisioning the channel.

**添加账号** opens channel setup directly when no fixed service exists.
Otherwise select a saved channel, or use **为此渠道添加账号** on a fixed
channel's detail page. Check the target, key, model subset and shared
capacity. Usage type is in **高级设置**. The footer summarizes shared concurrency as the selection
changes. Self-service setup uses the account’s selected model and protocol
pairs. Verify the actual Provider in Usage after delivery. Changing channels clears
the temporary credential and destination confirmation. To use a new
service, choose **添加 API 渠道** from the account form or the API channel list.
The channel form opens directly. Fill it manually or choose a named preset
when a common channel has not yet been registered. Verify the protocol and
final request address derived from the Base URL. Both entry points use one
channel editor.
Switching services retains each unsaved draft. A new service selects no
models. Search **全部候选**, choose the exact exits and review **已选择**.
Bulk selection skips ambiguous variants. **核对并扩展渠道模型** returns
to the account with its non-secret choices. Check the target again and
enter the credential again. Installed versions require separate Host adoption.
Under **按厂商添加模型**, select multiple makers to bring their eligible
library models into the draft. Remove or restore individual models and
review the outbound names. Each selected model shows its actual ID and any
different upstream request name. A new mapping that sends an ID such as
`team/flash` unchanged opens the mapping editor for review. A slash is valid,
and the editor never strips it. Only the resulting model mappings are saved.
Later additions to a maker do not change the channel. Only exact catalog
associations can supply model details. Manually entered IDs may need registration.
Review the generated channel ID under **高级设置**.
Only the global channel list offers **由 Host 提供** for file deployment.
Saving a channel never submits an account credential. Choose Anthropic Messages
or OpenAI Responses for chat. Choose Seedance Native for video, including the CheAPI main site at
`https://cheapi.cc/doubao/api/v3`. The Ark guide hides unsupported cancellation
and deletion for the selected Key. For eligible 2.5 models, **视频接入指南**
can switch its Python and cURL examples to a 480p draft without making a
request. The video history labels supplier-confirmed drafts. Client
instructions live in **接入指南**.

The model library lists the current upstream name per channel. In chat call
details the names and HTTP status come from the recorded exchange. A Gateway
404 alone cannot establish an upstream failure. For a confirmed upstream 404,
check the address, outbound name and account access before retrying. Only
authorized project managers get links from these details to the current model
and channel definitions.

Neither definition list needs a Worker sample or managed Host read.
Existing `tab=model-providers` links open the same list with maker details
when requested. Both this list and **API 渠道** (`tab=api-providers`)
work independently of managed Host availability. Compare
local references at `tab=channels`. The editor can replace a mapping and
the affected instance subsets together. The Mock keeps a tab-scoped business
snapshot. Real definitions persist only after explicit save.
**API 渠道** holds channel definitions and remote approvals. In API mode **用户与授权**
groups the user group, membership and enrollment views. A delegated creator only sees the enrollment actions they hold.
Only personal mode enables groups and remote approvals. Membership management
requires `chat.use`, access to `chat` and `projects.manage` on that Project. These
managers can inspect a call's Host and Provider Instance. Raw Worker and internal
Task IDs require `runtime.view`. Platform account administration remains separate.
Agents see customer data only for customers assigned to them.

Open `/llm/providers?tab=overview&preview=admin` for coverage and issues.
**模型服务 → 内置供给** groups accounts by service. Only a managed
built-in Host offers online onboarding. Choose a reviewed preset or paste a
[portable channel template](../xa-llm/deployment/README.md#provider-setup-presets).
**添加账号** reuses the adopted reference. Check the actual destinations before
supplying a key. Text protocols share one budget. Video has its own account.
File-based built-in supply uses **生成供给配置**. In **远程 Host**, use
**生成远程配置** for a browser-local draft or **导入校验摘要**
to compare an independent Host's version 1 or 2 declaration (up to 4 MiB).
The [deployment workflow](../xa-llm/deployment/README.md#supply-configuration)
also works in production for platform administrators with chat and runtime
inspection access. Only the explicit copy and download actions export addresses.
The workspace never posts drafts or imported files. Leave the editor to discard
the draft. Reloading or signing out also clears imported declarations.
Production supplies the effective built-in snapshot on the configuration
read. The development editor separately changes synthetic resources.

Open `/llm/providers?tab=hosts&preview=fleet` to exercise **远程 Host** with
30 remote Hosts, 200 instances and a sample capped at 100 registered Workers.
The initial page shows up to 20 collapsed Hosts. Expand a Host to see its
instances. Search `subscription-01` across Hosts or combine terms such as
`east-node-07 deepseek-pro` to narrow the results. **需要关注** focuses the
comparison on discrepancies. **内置供给** keeps a separate search. Follow
the instance or channel link to inspect details, then return to the same list.
Per-Worker connection and scheduling observations belong to **调度观测**.

The preview starts with shared maker and model definitions and the fixed
OpenCode Go, DeepSeek Official and Anthropic Official channels. These
fixtures grant no channels and install no accounts. The Haiku 5.5 fixture shares one actual ID across channels.

In API mode under **用户与授权 → 用户组**, grant a whole channel or restrict it to a subset.
Members can select among multiple channels for a maker. Defaults preselect
new keys only. Use **成员管理** to create and assign a member in one operation.
Review every key's coverage separately under **个人 API Key**. A provider
removed from the grant requires a new selection even if authorized again.
A channel may serve several makers and a model may appear on several channels.
Group totals count distinct actual IDs.

For a first-run walkthrough open `/llm/providers?tab=services&preview=empty`
in the development build. Choose **DeepSeek Official**, select Flash,
a simulated credential and a budget of 4. Save, then enable. The **我自己** path
lets the administrator create a fixed model subset, review membership separately
and issue a personal Key. **开放给团队** can create a group or extend one after
review. Check retained channel grants and price factors before saving. A second
account can start with the same model and capacity choices. Select its own
credential and adjust the subset before saving. A new account starts disabled.

Open `/llm/?preview=consumer` for a member without personal keys. Try
`deepseek-pro`, choose a consumption group and save the one-time demo token.
The original model and credential should be selected without sending a prompt.
To trace one client, open **API Key → 查看消费明细**. Clear
the Key to return to all of your calls. See the [query scope](../xa-llm/README.md#historical-usage-and-standard-value).
In API mode open **使用情况** after the first delivery. The main row includes the result,
route, duration and value. Expand token and speed details on demand.

For [online supply](../xa-llm/deployment/README.md#managed-supply) the same
administrators have a separate managed panel. Review the fixed HTTPS target
before saving a password-field key, checking an instance or enabling it.
Only explicit creation and replacement send the secret. Clear it on completion
and discard it on exit. The browser stores no upstream credentials. A check
can be billed even if the response is lost. Refresh after uncertain results.
An idle save preserves enabled intent. On a busy conflict, stop intake and wait
for the current executions to drain before editing. Reload to inspect the
current state. The preview uses synthetic credential choices and simulated
drain and verification results. It never sends management requests.
Use `preview=viewer` for a read-only observer. Only observers load supply samples.
Local rows show scheduling without issuing network probes. Retained
registrations and paused rows provide no guarantee of available capacity.

To exercise the document-local preview, open Hosts, pick a Host and create a
channel with a synthetic Messages endpoint and an explicit model mapping.
Add two instances using separate simulated credentials. Follow a model into
supply, try it in Playground, then open the linked Usage entry.
A model registered before supply shows a simulated binding timeout.
Log out and choose a member in the same document to verify the catalog and
personal visibility. Use **重置演示数据** to restore the fixtures. Never enter a real key or private endpoint. There
is no Host connection, scheduling simulation or persistent resource write.

Open `/llm/usage?preview=admin` for the simulated wallet after making a call.
**调用明细** opens individual records and offers administrators a global scope.
Use `preview=consumer` for personal access. Append `&usage=off`, `empty`,
`partial` or `error` to exercise the corresponding view. The [usage
contract](../xa-llm/README.md#usage) defines coverage, retention and access.

In API mode a chat manager opens **使用情况 → 业务对账** to compare all user, agency
and actual instance totals. Select a row and day to check the original calls.
Follow **进入钱包对账** with wallet permissions to carry the user and dates
into Console. [Business reconciliation](../xa-llm/README.md#business-reconciliation)
describes the two calendars, historical gaps and observation cache.

**使用情况** defaults to [persistent reports](../xa-llm/README.md#historical-usage-and-standard-value).
Time filters, value, Token totals, rankings, and service metrics cover the
same committed records as the paged details. **本次运行与近期样本** retains
the bounded, process-local measurements used for recent diagnostics. Expand a call to copy its
Message ID or compare model names. **高级管理 → 调用追踪** is an independent
view at `/llm/scheduling?tab=traces` for chat managers and runtime viewers.
It starts with personal calls. Managers of chat can select global calls.
Search by exact Message ID or filter by Host and instance. Raw Worker
and Task IDs, Worker filters and scheduling require `runtime.view`.
From a service account, **查看全局调用** applies both filters to the next
history view. This explicit choice stays in the current login and is consumed
once. Reloading and opening a shared link both start with personal calls.
In the current-process view expand **按 Provider 对比** to compare instances within the current sample.
Tracing reads the Usage endpoint without polling scheduling or Worker APIs.

### Magpie onboarding

In the admin preview open `/llm/providers?tab=instances&preview=admin`
and choose **接入 Magpie**. The simulated catalog includes the same Gemini
model on Copilot and Gemini CLI. Choose both, confirm the shared actual
model and review separate budgets. The local-only scenario selector also
simulates a denied directory and a lost response after the first instance
save. Close, refresh and repeat the selection to verify reuse.

In a deployed workspace, [Magpie onboarding](../xa-llm/deployment/README.md#magpie-gateway)
requires managed supply and global definitions. The dialog keeps one
transient secret and clears it on exit. Review and creation reuse the
existing definitions, reference and instance flows. An error stops the
remaining steps without retry. No discovery data is saved in the browser.

### Quota-driven supply

In the admin preview visit
`/llm/providers?tab=instances&host=runtime-main&instance=direct-01&preview=admin`.
Choose **查看冷却 → 模拟额度变化**. Consume a simulated allowance, recharge,
then advance the preview clock. The sample shows a same-channel borrowing
example. Only the local preview has these controls. In a deployed workspace
[quota details](../xa-llm/README.md#quota-driven-supply) come from the existing
manual refresh and require supply administration access.

For the built-in official presets, open
`/llm/providers?tab=instances&host=runtime-main&instance=go-demo&quotaDemo=1&preview=admin`.
Use **额度设置** to switch modes, then **查看冷却** to simulate subscription
consumption, query failure and recovery. Choose `balance-demo` to inspect
DeepSeek balances and the optional reference. All preview inputs are local.

## Chat conversations

In [personal mode](../xa-llm/README.md#personal-api-keys), open **个人 API Key**
at `/llm/keys`. Only issuance or reset displays a token. Playground
accepts that secret by explicit handoff or paste and uses a personal Bearer. Changing keys
after a turn starts a new conversation. Usage shows the historical selection and
qualified delivery. Administrators assign groups under **用户与授权** and approve remote
bindings under **高级管理 → API 渠道**.

### Fixed consumption groups in the local demo

Run `pnpm dev:llm` from `frontend` and open the printed origin at `/llm/`.
Use **管理员** and **普通用户** in the same tab. The demo gives each consumer
100 simulated points. Its [group rules](../xa-llm/web/README.md#消费组体验仅前端-mock)
apply only to the Mock transport. A real deployment still uses the API
contract above.

1. Under **消费组**, create or copy a group. Assign one channel per maker,
   select the models, and review the prices. **渠道基价** changes a channel's
   rate for every group using that model. Confirm membership separately
   under **成员授权**. Assign Alice two groups with different DeepSeek routes.
2. Sign in as **普通用户**. Compare both prices on DeepSeek Flash. Choose
   **配置 Codex** in the group with Responses, create a Key and save its
   one-time token. Choose **带入 Playground 验证**. Check that Responses
   is already selected, send once and follow **查看本次调用**. Match
   the model, group, channel, delivery and debit. Return to Codex and verify
   the same Key. No CLI or upstream is invoked in this demo.
3. Select another group's Key or create one to use its service. Each Key
   keeps its original group for life. **消费总览** groups actual simulated
   debits by model, group or Key. Open **调用明细** for the historical prices.
   In **Playground → 视频生成**, quote a 480p, 4-second, 16:9 text request.
   Only confirmation creates a task and holds funds. Refresh to recover
   the same task. Check the settled debit, then cancel another queued task
   and verify release. **查看任务详情** opens the exact task even when
   both used the same Key. The preview and download use a fixed silent sample.
4. Change the DeepSeek route as administrator. Alice confirms the destination
   once for this maker in this group. Other makers and groups remain usable.
   Remove and re-add Alice. Restore one Key and check that its siblings
   still require individual confirmation.

Reload preserves the tab's business snapshot and the current login's visible
history and drafts. Secrets, tool data and running tasks are never restored. Use the explicit
demo reset to start over. Replacing an incompatible earlier snapshot requires
confirmation.

For the multi-key development fixture, open `/llm/guide?client=pi&preview=guide`.
Compare the generated Pi configuration for one maker with the full selection.
A custom Pi selection stays in document memory. An empty selection suppresses export.

In personal mode `/llm/guide` accepts an owned `keyId`, a visible `model`, an
optional `maker` and `channel`, and a client from `claude`, `codex`, `desktop`,
`sdk`, `pi` or `http`. For HTTP, `protocol=responses` selects the streaming
Responses example. The default is Messages. The guide preserves explicit
targets through authorization and Key issuance. Examples read
`XA_LLM_API_KEY` from the client environment. A Key ID only selects a record.
Follow the [workspace contract](../xa-llm/web/README.md#从选模型到核对交付)
for manual receipt checks and the two confirmations for administrator self-service.

The catalog exposes enabled Desktop names by authorized model via
`desktopAliases`. Under **高级管理 → API 渠道** create or edit one channel.
Select a registered model or enter a new ID. To use a new ID on the
compatibility path, select its maker and confirm registration. This separate
save survives canceling the channel draft and grants no access.
For a new custom channel, select **配置客户端请求名** to expand the optional
client names. The outbound name defaults to the actual ID and remains editable.
**添加名称** opens that same
row. Client names apply to the maker's Messages compatibility path used
by Claude Desktop. Native aliases remain independent. **入口地址与开关**
shows the path and the shared activation state. **兼容入口设置** opens
the full maker editor, including names outside any one channel. Old
`tab=desktop` links open this drawer under API channels.
The [Desktop mapping contract](../xa-llm/deployment/README.md#desktop-mappings)
explains activation and rollback. Revoking a key clears its selection in
open conversations. Choose another explicitly. Usage preserves past details.

Select **Playground** or follow `/chat` to `/llm/playground`. Choose a personal
Key and an authorized protocol. [Browser Agent](../xa-llm/web/README.md#playground)
runs locally using the public Messages or Responses API. Enter a prompt for
one call or opt into tools for a multi-step task. Check each Message ID in
personal Usage. **停止接收** preserves visible text and stops subsequent steps.
The browser cannot infer Worker termination from cancellation.
**管理 Key** returns to the selected model and protocol. Starting separately
with a multi-model Key opens model selection. **复制诊断信息** reports the
browser result and per-request delivery separately, without private content.

**清除数据** removes the current dataset, tool arguments and results and
native tool history. Visible answers and drafts can still contain excerpts.
Delete that conversation to remove those local copies.
The tab keeps drafts and visible history across refresh. Enter the personal
secret again to continue. Logout clears this login's records. Each turn uses
up to eight preceding complete turns, a question up to 64 KiB and a 256 KiB context.
These text limits apply to Playground. The [Messages API](../xa-llm/README.md#messages-input-admission)
counts the complete JSON request and defaults to 4 MiB per request and 32 MiB in flight.
For local UI development run `pnpm dev:chat` in `frontend` and open
`/chat-mock.html` on port 18509. Its local Messages fixture covers completion,
HTTP 503 and dropped streams.

## Batch Checks Task workspace

The Batch Checks workbench (technical module and route: batch-checks) is the first business Task workflow sample. It keeps
the existing Console theme/navigation and does not change the Tasks, Messages
or Chat workspaces. Its Catalog probe independently controls availability:
an initial 404 means disabled; transient errors allow explicit retry.

The desktop workspace provides unified top navigation tabs: **当前任务** (`/batch-checks`),
**历史归档** (`/batch-checks?view=history`, when a history source is available) and
admin-only **检查配置** (`/batch-checks?view=configuration`), with an admin secondary link
to the cross-Project platform history view at `/storage/tasks?project=batch-checks`.
One JSON document covers all checks alongside an interactive capability-mapping overview table,
a guided check-composition editor drawer (create, edit, duplicate, and delete checks by reusing
existing host WorkerGroups from `/api/v1/runtime-view/worker-groups/bindings`, registered events,
and enabled TargetPool/fixed-window/basic Pools including optional capability-pinned TargetPool
dimensions, with live 4-stage alignment preflight, one-click save-and-hot-activate, save-only,
or write-to-JSON-draft),
and a 4-stage mapping detail panel (business entry & billing, contract/parameter mapping with
`typeDefaults` vs item override provenance, target Group/Event binding, and scheduling
Pool/Selector plus read-only host TargetPool/fixed-window/Platform Properties/Feedback alignment
diagnostics loaded from `/api/v1/runtime-view/worker-groups/{groupId}/bindings`); the raw JSON
editor and toolbar **立即热生效** action remain available for staged or advanced multi-field edits.
Task creation (`/batch-checks?view=create`) also reads `catalog.checks[].targetDimensions` and displays
an optional multi-dimension Worker routing selector (`workerTarget`, independent from phone seed `country`),
preserving saved `workerTarget` in task detail configuration views.
Opening configuration or history directly does not load Runtime Tasks. Switching tabs keeps the Task
table mounted, preserving filters and scrolling without another list request.
Task drafts and the JSON editor text survive navigation within the current login.

The Task workspace combines a compact running-task board (dual-color success/failure progress),
a dense bounded table with a direct 1-click primary action beside the shared action menu,
and a 780px result-preview drawer with a summary header and tabs (**结果预览**, **配置与导入**,
and admin **技术诊断**). `/batch-checks/tasks/:taskId` opens that drawer over the
list or creation draft, and `/batch-checks?view=history&historyId=...` opens the same drawer
in read-only archive mode over the scenario history list; there is no separate detail workspace.
Full-page creation remains `/batch-checks?view=create`, so existing Boot page forwarding is sufficient.
Known Task links in submission recovery add `?view=create` to the Task path,
keeping the draft mounted behind the drawer. Opening, closing and navigating
between previews retain the background, filters, scroll position and draft,
without reloading the list. Closing restores the trigger's focus; closing a
direct Task link returns to the list. A Task read by known ID is not appended to
the loaded collection or counted in its state tabs. The Console context retains
drafts and filters for the current session; refreshing the application clears
them. Seed inputs are not persisted to browser storage.

### List and creation

The list shows finite business Tasks from the existing bounded 100-Task response.
Search, seed-format/capability/country/date filters and state-tab counts operate only on
this loaded set, never the whole Project. The table has bounded scrolling, a fixed
header and a fixed action column. Truncated reads are marked explicitly; scrolling
never loads additional Tasks. The header shows the last successful read time;
failed refreshes retain that time and mark the snapshot stale. Refresh replaces the snapshot. There are no page
controls, cursors or history traversal. Internal managed Tasks and entries
without business metadata remain outside this workspace. State tabs show all,
pending review, processing and ended Tasks; unavailable state belongs only to
all. Dates sit in collapsed advanced filters, with an active-filter marker.
List and drawer share one action menu: pending review can start or cancel,
processing can preview or stop, and ended Tasks can preview or export. Unknown
state offers preview only. Clicking a Task name opens the same preview.
Pending-review Tasks also allow additional seed imports using their saved type and options. Startup, cancellation and stopping require confirmation with check type, execution configuration, applicable country and
execution Item count. In-flight actions reject duplicate submission; failures retain
the observed state. Unsupported API operations show their unavailable reason.

Creation supplies the current identity through caller headers. The userId and role
are frozen alongside the request on first submit; the JSON
body contains no creator field. The single page selects phone/text seed format and then one effective check capability. There is one carrier choice; App A/B remain separate registration targets. An empty seed category stays explicit without automatic fallback. Group, event, Pool, selector and implementation type are read-only collapsed details. Only phonenumber shows country and CSV options. There is one submit
action. Names are generated by the server at first creation without an input-count dependency; there is no editable name or separate review step. Mock startup
confirmation remains a separate action after creation. Successful creation
returns to the list, refreshes its bounded snapshot and preserves filters. A
visible new Task is highlighted; a dismissible success notice also links its
preview when the current filters or read range exclude it.
For phonenumber, UTF-8 TXT, CSV and pasted lines share existing number/country validation. CSV
supports BOM, escaped quotes and quoted newlines, with explicit header/column
selection. Text accepts only TXT or paste, removes a leading BOM and surrounding ASCII spaces/Tabs per line, skips empty lines and deduplicates exact normalized strings; case, Unicode and internal content stay intact. It does not parse JSON or infer a domain. A dedicated module Web Worker performs parsing and validation; new
inputs and leaving the page cancel old work. Switching the input-method tab does
not replace the current numbers: the source label always names the actual file or
pasted content. Reading/revalidating replacements blocks submission; invalid input
never submits a valid subset. Creation displays counts, an estimated precharge
hint (final charge still confirmed at startup), and up to five concise
invalid-line samples on whole-batch rejection, with no seed-detail table or
problem-file export. Changing seed format or capability revalidates unsubmitted input without silently converting it.

Empty lines and surrounding whitespace are removed, and duplicate numbers are
automatically collapsed. A leading '+' is optional in Batch Checks input:
plain country-code digits and their '+'-prefixed form deduplicate to one number.
Validation and submission retain the canonical '+'-prefixed string used by the
existing JSON API and Worker protocol; no country code is guessed or added.
Templates and input examples omit '+'. The summary shows read count, duplicates and final
submission count. Any invalid format or country-prefix mismatch rejects the
whole batch with an error count and first physical error line; no valid subset
is submitted. Users correct and re-import the source. The server still performs
its own admission validation. Original input coordinates remain available only
during validation; accepted Mock import history stores the source file and summary,
without copying raw rows or retaining an input-detail browsing path.
Rejected file replacement preserves the previous content, which must be
revalidated before use.

API and Mock now share independent creation/import/approval boundaries. The
create request contains requestId, checkId and country only for phone seeds, with no name, seeds or
execution parameters. The server resolves the effective check once and saves its
type, seed type/options, names, event, refill, selector and normalized parameters into the Task.
A compact creation summary shows the effective Group, event and Worker query from Catalog, with the full read-only execution binding collapsed, plus import limits and a configuration link.
First submission freezes the caller and request. An explicit check of an unconfirmed
creation reuses them without automatically importing or approving; configuration
changes do not cause a different Task or reinterpret a saved Task.
The UI creates once, retains the returned Task ID, then uploads a
normalized UTF-8 seed file (`text/plain`) to seeds:import for server validation and bounded
append. Catalog supplies the per-import 100,000-seed/10 MiB limits. Grouping is configured
only in JSON configuration and saved in each Task (inputVersion 5); creation cannot
override it. Import summaries distinguish unique seeds, assembled Items and added/existing
Items. Lists, progress, approval and recovery quantities count execution Items. The UI
never derives a whole-Task seed total from these counts. Results and CSV remain per seed;
row identity is the unambiguous messageId/seed tuple, so several rows can share an Item.
A malformed group has no partially valid export. Preview is capped at 100 expanded rows.
Mock preserves complete ordered group identities, tail groups, overlaps and frozen grouping. A failed
import never creates another Task. Pending-review menus allow additional imports;
existing whole ordered seed groups are skipped and older input-version Tasks explain why import is
unavailable. Starting sends the quantity shown in the confirmation dialog; the
server rejects a changed/empty quantity and active imports.

Unknown creation freezes its original request payload and known Task link.
Unknown import retains the target Task and offers explicit re-import of the same
numbers; neither action retries automatically. The recovery panel reads the known
Task independently. Users may close the local draft after acknowledgement;
association records retain only request/Task identities and input summaries for
the current session, never another phone-list copy. A later draft starts empty.
Successful import receipts and source summaries are likewise session-only; after
refresh the UI reports unavailable history rather than reconstructing it from
execution counts. Shared Messages and finite Task file limits are unchanged.

The Scenario owns business input. Host Pool definitions load at Server startup. A check can bind an already enabled Pool through [configuration activation](#application-configuration-storage-and-activation).

### Preview drawer, management and results

The drawer displays a compact summary card (status, explicit Runtime vs archived-history source badge,
copyable Task ID, dual-color progress and counts, timestamps, refresh, direct primary action and shared action menu)
above tabs separating **结果预览**, **配置与导入** and admin **技术诊断**.
Result filtering uses counted segmented controls (all/matched/unmatched/error) alongside seed search.
For `RELEASED` Runtime Tasks carrying a `historyId`, `BatchCheckTaskSource.loadTask` / `exportTask` stay strictly Runtime-only
while the drawer and CSV export dialog explicitly read `/api/v1/storage/batch-checks/tasks/{historyId}/results` and `results:export`
with an explicit **已归档历史快照** provenance banner and independent error/retry handling.
Import summary and activity remain lazy-loaded expandable sections inside **配置与导入**.
Task state, Item Score counts and Result content remain independent. Matched and unmatched answers are both successful execution.
The result view exposes `seed`, `matched` and type-specific `details`; registration retains `details.registered` and the explicit 已注册/未注册 answer. Carrier results retain the carrier or normal negative reason. Execution failure
and invalid content share the check-error filter, with distinct reasons and no verdict. Closing a Task does not force progress to 100%.

Entry/manual refresh reads snapshots; no automatic polling is added. Failed
refreshes preserve known data, visibly mark it stale and disable state mutations.
Navigation invalidates late detail/import/verification responses and prevents old
detail reads from stealing focus in the newly opened Task. Mock and API
both show at most 100 Results returned by the current `loadTask` snapshot in a
bounded scrolling table. Result filters are computed locally from that snapshot;
there is no separate result-query method or pagination. The UI shows preview and
matched counts beside the result filters, honors the truncation flag, and scopes empty searches to the
preview. Task progress and counts still come from Task observations, independently
of preview filters. Refresh replaces, rather than accumulates, Results.

Import information contains only the source file, read count, duplicate count and
submitted count. Missing summaries are unavailable and are never reconstructed
from Task counts or Results. API exposes no extrapolated whole-Task business-verdict
totals or fabricated import/activity history. Known creation time remains visible.

The collapsed **本次任务配置** section uses only the Task response: saved check type and execution configuration,
actual Group, seed type/options, event, refill, Worker selector and parameters. A link opens the current check
configuration; browser Back restores the original drawer and background context.
Current Catalog values never overwrite saved Task values. Unavailable or malformed
configuration is shown locally and does not block result preview or management.

Technical information retains Task/Worker identities. Only simulated-registration-v1
shows salt and manual Web Crypto SHA-256/BigInt verification of up to 100 snapshot Results. It compares
business answers, Group and configured delay, not scheduling or attempts. Missing
evidence is unavailable; verification is invalidated by refresh. There is no
remote hashing fallback.

The workspace is titled **批量检查**. The original-carrier check reuses the number
Worker protocol; valid=false is an unmatched answer, not an execution error.
Its Mock provides explicit examples without copying libphonenumber. Worker and delay
diagnostics are read from details. Results without a usable verdict are never
presented as a fourth business category.

### Application configuration storage and activation

The guided check editor and the advanced JSON textarea edit the same saved document. Its structure is
`common.typeDefaults`, `checks` (a checkId-keyed object containing label, checkType, Group,
event, Task refill and Item selector), as defined by the
[Batch Checks configuration contract](../scenarios/batch-checks-jvm/README.md#模块内配置存储).
Check parameters replace the named default object as a whole; there is no recursive
merge. A collapsed reference shows
registered contracts and examples, read-only countries/import limits, and the current
effective document.

In the advanced editor, edit, format, save, cancel and reread operate on raw session text. This editor validates
only JSON syntax and an object root; the server validates semantic fields and returns
paths/reasons. `PUT /api/v1/batch-checks/configuration` uses `expectedFingerprint` and
whole-document replacement. Invalid JSON/fields, content-fingerprint conflict and uncertain saves
preserve the exact text; rereading never silently replaces a dirty draft. Uncertain
saves retain the submitted text/base fingerprint for explicit comparison, without automatic
retry. In-flight saves remain locked across remounts; late responses cannot steal focus.

The scenario stores one UTF-8 JSON configuration file, without format/revision counters.
The Server is its single writer while running; manual file edits require stopping it.
The editor retains its text after a write failure or uncertain save and supports readback without automatic retry.
API fingerprints are opaque SHA-256 content tokens carried unchanged by the client.
Object key order and formatting do not change the token; array order and string content do.
Catalog checks use stable checkId order, independent of JSON key order. Saving persists the document
atomically. **立即热生效** submits the saved fingerprint to
`POST /api/v1/batch-checks/configuration:activate`. When host dependencies pass,
new Tasks use the activated Catalog. **保存并立即生效** runs save and activation in
order. If activation fails, the saved draft remains on disk and the previous
Catalog stays effective. Newly required host YAML resources must be configured
and loaded before they can pass activation.
The complete JSON may add, delete or rename checks,
and change an existing checkId's type or Group. At least one valid check must remain; parameters and execution
must fit the selected contract. No enabled flag, replacement mapping or automatic conversion is added.
Deleting, renaming or rebinding uses a new Redis scope and request identities; no cross-change old-data migration is provided.
Several checks may use the same Group. Host Group/events/Matching enablement and actual Handler
installation are separate startup dependencies; saving does not provision them.
Window parameters are host-owned and shown in Runtime Workers; changing their window length requires a new Redis scope.
An unsubmitted creation draft remembers its selected contract. If a refreshed Catalog removes that check
or changes its type, the input remains and submission is blocked until explicit reselection/revalidation.
Changing seed format is explicit, even when the same checkId now accepts another format. Frozen requests
and known Tasks retain their original caller, request and saved input context.

Mock uses the same document and five effective capabilities (App A/B registration, carrier, uint32 prime and MD5 prefix), content-fingerprint comparison and explicit
**模拟重启生效**. It has no service requests or runtime registration. Created Mock Tasks
capture their own execution configuration; changes apply only to later creations.
Mock policy values (priority 50, three retries, 365-day validity) are demonstration
data. Task refill is shown from the saved Task. API policy fields not returned by its
view remain **当前接口未提供**; there is no scan or local default substitution.
The window is an observation filter for a single Worker in a Pool/Group, not a strict
quota or predicted throughput. registration-v1 results have no simulated delay and
do not offer hash recomputation. The text demos expose prime answers and full MD5 digests. Mock uses declared fixed input/answer samples, fails other sample executions explicitly, and is not an algorithm oracle. Real uint32 validation occurs during complete Server import, before any Item append. Preview has no city/DNS/stock dependency.

CSV filters are all/matched/unmatched. Shared columns are seed, verdict, check type and execution configuration; phone adds country and types supply business columns (including registration status). Export uses the full valid-result stream, independently of the 100-row preview. Errors never become unmatched or fabricated missing Results.

Manual Catalog refresh retains the workspace and previous data while reading.
A failed refresh preserves the last successful timestamp and marks the snapshot
stale, independently of Task read/mutation status. Configuration reads do not reset
drafts, frozen requests or Task snapshots; late reads and drawer close callbacks
cannot steal focus after navigation. No polling or persistent number storage is added.

### Explicit Mock product prototype

Mock supports 100,000 numbers/10 MiB, separate creation and startup confirmation,
cancellation before startup, and stopping after startup. Stopping preserves
results and unfinished counts; only Mock metadata supplies completion,
cancellation and stop reasons. Terminal Tasks cannot restart. There is no
pause/resume or configuration-copy capability.

Demo controls live inside the drawer's collapsed technical section: advance a
batch, finish remaining queries, and observe one previously started execution
only for stopped Tasks with unfinished Items. Nothing progresses on a
timer. The task list and result preview use the same 100-record read bounds as
API. Complete local results remain private to demo execution and export. Recent
actual Mock operations (up to 100) and available import summaries appear on the
expanded drawer sections without continuation.

Terminal-only CSV exports accept `all`, `matched` and `unmatched`; old registration
filter names are rejected. Contract code owns extra CSV columns; the original-carrier
check adds carrier name and identification reason. The dialog reads complete local counts, generates a
file and exposes its download link. Export excludes failures, invalid content
and missing answers, uses the complete fixture independently of preview size,
search or filters, and protects spreadsheet text cells.

The API source connects approval, closure and CSV export to the Batch Checks
application endpoints. Export has no separate full-count request: its dialog
shows that the count will be known after generation, then reads X-Export-Count
from the completed download response. It does not derive counts from preview or
Task Score. API imports use server-validated counts in their receipt; original
CSV line/duplicate counts are explicitly local input summaries. API ending reasons
and persisted operation history remain unavailable. Mock alone supplies demo
controls, concrete ending reasons and local operation records; its whole workflow
still makes zero service requests. Neither mode falls back to the other.

Persistent import/activity history and explicit backend ending reasons remain
follow-up work. Published finite Task snapshots already support explicit
[Storage browsing](#finite-task-retention-views), including paginated historical
inputs/states and saved results. These snapshots do not reconstruct import receipts
or activity history, and Runtime lists remain bounded and unpaginated.

## API Reference

The API Reference uses the official Scalar Vue component in a top-level lazy
route, outside the Runtime Viewer layout. It loads only
`/reference/openapi.json`, hides request execution and developer tools, and
does not load with the Worker Runtime first screen. The snapshot is a checked
documentation projection rather than Runtime truth: use a running Server's
`/scalar` when the current live schema or request debugger is required.

## Diagnostic Code Dictionary

The page validates schema v1 with Zod and then searches the current Server,
Netty Adapter and Worker Core enum projection by code, symbol, meaning or
owner. Owner namespaces remain independent, so the same number may appear on
multiple rows. This reference does not bind an API operation to a code and is
not a cross-version compatibility promise. Loading, missing-file,
schema-incompatible and empty-search states remain explicit; no Pinia or
Runtime truth is created.

## Worker observation

The Workers route requires `console.view` and `runtime.view`. A delegated
observer sees cross-Project resource and scheduling metadata. Server hides
arbitrary properties, Group attributes and bucket dimensions, and supplies
sample-local bucket labels. Group management and exact bucket lookup require
platform access and their existing operation permissions.

The Worker page first obtains a bounded, unstable WorkerGroup preview and then
loads Workers only for the selected Group. Adapter Network and Kernel Worker
Score remain separate observation axes:

```text
connected != bound != schedulable != executing
```

Worker and Task preview limits default to 100 and can be set to `1..1000`
before refreshing. The choice remains in the current browser session. A Worker
sample larger than 100 is observed in sequential batches of at most 100 per
status axis; Network and Scheduling still progress independently. WorkerGroup
Preview keeps its separate 100-Group request.

Network values are `connected`, `disconnected`, or `unknown`. Scheduling values
are bounded projections such as `hot-score-overdue`, `held-hot`, `paused`,
`recovery`, `cold`, or `missing`; the browser never receives raw Score. Each
axis refreshes independently and preserves only its own last successful value
as stale evidence. Neither Group nor Worker preview promises totals,
completeness, stable ordering, history, or complete matching.

With both `platform.use` and `runtime.view`, the list and detail drawer show
[registered supply identities](../server_jvm/README.md#runtime-views-and-scheduling-control).
The supplier selector matches the exact User ID in the loaded Group sample.
Text search intersects that selection and includes the ID and any name from
the already authorized directory. Built-in, unassociated and unknown rows
are separate filters. Unknown rows are counted even when filtering by user.

User management links to `/runtime/workers?view=workers&providerUserId=…`
even for former suppliers. Switching Groups or finding zero rows preserves
the user selection until cleared. Refresh or adjust the sample limit to
check again. There is no pagination, cross-Group scan or extra owner fetch
when opening a row.

The Worker table and detail drawer expose a single-target `Direct Debug` action
in API mode. Its searchable Event selector opens the current WorkerGroup Event
catalog while still accepting a custom full Event Name; the catalog remains an
input suggestion rather than an authorization list. Requests and responses are
shown as a compact chat and the latest 20 calls per Worker live only in the
current Pinia/browser memory. Closing the drawer or changing routes preserves
that diagnostic history, while a browser refresh clears it; no browser or
Server storage is used. Direct Debug remains best-effort, bypasses Kernel
scheduling, creates no TaskItem or Worker lease, and never proves that a Worker
is schedulable or executing. Mock mode disables this mutating action and does
not fabricate a response.

### WorkerGroup management, Project topology, and offline Worker cleanup

The **Project 配置与资源拓扑** page at `/runtime/projects` shows each Project's
source, Scenario ownership, `poolBindings` (`allPoolGroups` or selected Groups)
and unpooled `targetedBindings`. It includes operator-grant summaries for
administrators and links to `/runtime/tasks` or the Scenario workspace.
Administrators can create Projects with
`POST /api/v1/projects` and edit non-exclusive control-plane Projects with
`PUT /api/v1/projects/{projectId}` in the `ProjectEditorDrawer`. To delete one,
revoke its explicit user grants and wait for retention to clear its hot Task directory.
Type the exact ID to confirm `DELETE /api/v1/projects/{projectId}`.

The `/runtime/workers` workspace has three tabs, **Worker 观察** (`view=workers`),
**Group 管理** (`view=groups`), and **Pool 观测与管理** (`view=pools`), plus a shared
**Group 策略与资源绑定** drawer opened via `?bindings=<workerGroupId>` (legacy
`/runtime/workers?view=bindings&group=...` links continue opening this drawer
without mounting Worker observation).

The **Pool 观测与管理** tab combines two manual-refresh (zero auto-polling) sections:

- **Pool 实例目录** (`GET /POST /DELETE /api/v1/pools`): lists startup (`deletable: false`)
  and control-plane dynamic (`deletable: true`) Pool Instances alongside quota (`64`) and
  supported Pool Types (`ANY`, `WINDOW`, `TARGET`, `QUALITY`). Administrators can open `PoolEditorDrawer` to instantiate any supported Pool
  Type bound to registered WorkerGroups (with collapsible `POST /api/v1/pools` JSON preview)
  and safely remove unused dynamic Pools (`409/18020 POOL_IN_USE` surfaces a direct jump to
  `/runtime/projects` to unbind first).
- **全局 `(WorkerGroup, Pool)` 实时库存与抽样观测**: pure read-only, process-local snapshot
  of `CandidateBudget` capacity counters and per-`(WorkerGroup, Pool)` definitions/inventory
  (including `target_pool` dimensions, `quality` Pools, cooldown properties, and cumulative
  `qualification` diagnostics including `skippedQualityThreshold`) via
  `GET /api/v1/runtime-view/worker-pools/summary`, plus bounded Bucket and Worker
  sampling (decoded tuple `dimensions` only with `platform.use`)
  (`POST /api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe`,
  up to 50 buckets / 50 samples, without exposing opaque `expectedScore` or triggering Redis I/O).
  It explicitly notes that `0` resident candidates is normal when no active `RUNNING` Task declares
  `refill` for that Pool (60s in-pool TTL) and lets administrators click a sampled `workerId` to jump
  straight to **Worker 观察** (`?view=workers&group=...&worker=...`) or open the Group policy drawer.

The **Group 管理** tab traverses the complete registered Group directory via
paginated `GET /api/v1/worker-groups`, showing each Group's source
(`startup_seeded`, `startup_bound`, or `dynamic`), referencing Projects, deletion protection reasons,
and O(log N) Kernel Worker state counts. Administrators can register Groups, edit
`attributes` and `eventCodes` metadata on any registered Group (explicitly scoped
to Catalog metadata without altering live Worker Handlers), inspect effective
Matching/TargetPool/feedback policies in the shared drawer, and remove a Group
by typing its exact `workerGroupId`. Deletion requires `deletableByConfig == true`,
zero active Workers and zero non-terminal Tasks, including parked channels. A startup
configuration, a Project binding or a dynamic Pool referencing the Group blocks deletion
with `409/18016`, even when the Pool has no Project binding.

In **Worker 观察**, the Worker detail drawer Overview tab provides an administrator-only
**移除离线节点** action enabled for offline Workers (`cold` / offline `paused`),
which delegates atomic inactive verification and Runtime cleanup to
`DELETE /api/v1/worker-groups/{workerGroupId}/workers/{workerId}` while retaining
Identity mappings.

### WorkerGroup effective resource bindings

Group policy inspection lives in the shared drawer on `/runtime/workers?view=groups&bindings=...`
(also accessible from **Pool 观测**, `/runtime/projects`, and legacy
`/runtime/workers?view=bindings&group=...` URLs). The default `/runtime/workers`
tab remains Worker observation. The binding directory endpoint lists Groups from startup
Matching/window configuration and the current Project bindings without Redis access. Known-ID
lookup remains available inside the drawer, including identities outside this list. Direct drawer entry never starts random Worker sampling.
The detail shows independent Project scope (linking to `/runtime/projects`), declared events, Pool/query relations, paired windows, and separated read-side TargetPools (`targetPools`) and write-side Tracepoint projections (`feedbackProjections`).
Read and write property fields are explicit; feedback is event-selected allocation observation, not Pool consumption accounting.
Missing registration, unavailable reads and stale snapshots stay visible. There is no claim of installed Handlers, online Workers or stock.
An explicit observation link point-checks the selected Group and samples its Workers even outside the random Group sample.
Directory, detail and sample state are separate; late responses do not change current selection. Refresh is manual.
The raw finite form shows the query/Pool relation and supply separately and reads matching event feedback when its auxiliary summary is expanded;
summary failure does not reset drafts or replace existing submission admission. Batch Checks links current bindings separately from
saved Task values, only within existing Runtime UI permissions. Mock shares one scope fixture and independent Group capabilities.

### Worker connection cooldown

The detail drawer's **接入控制** tab is an explicit administrator operation,
separate from Network, scheduling PAUSE and Pool qualification. The session
requires platform-wide `platform.manage` and `runtime.view` before
reading or showing controls. GET/PUT target one known Group/Worker at
`/api/v1/worker-groups/{groupId}/workers/{workerId}/connection-control`.
Polling and nonlocal/stopped Adapters show the Server's unsupported reason.
No row-wide scan, automatic refresh or automatic write is added.

Setting or changing cooldown confirms the exact target, absolute deadline and
immediate disconnection consequence. An admitted Handler may finish; the page
does not promise cancellation or undone effects. Release only restores admission,
not scheduling or Pool eligibility. A returned control decision is labeled with
its Server read time and does not replace the independently refreshed Network
observation. The browser does not locally advance Server status when a clock expires.
The control panel imports its confirmation dialog and styles locally, and mounts
the dialog under the document body so the surrounding Worker drawer cannot clip it.

Writes freeze request ID, revision, deadline, reason and the login caller. A
timeout, 503 or unrecognizable success retains that exact input and blocks a new
intent. Readback can confirm stored policy, but cannot confirm a previously
uncertain route revocation; that remains an explicit same-request retry. Release
readback can confirm release because it has no disconnection step. A newer
revision fences the old request without claiming it never ran. Conflicted and
superseded requests remain visible with their original identity/content, and
cannot be replayed. After a fresh read the administrator may explicitly discard
that local reconciliation and edit against the current revision; this does not
undo Server state or assert the old operation never ran. Read failure retains
text and the previous snapshot/time and disables dependent writes. There is no
automatic merge, overwrite or replay.

Each login owns a per-Worker control workspace. Closing/reopening the drawer
preserves pending input; other Workers and late responses cannot replace it.
Logout disposes the workspace, aborts reads and does not start follow-up writes.
Mock uses the same application-lifetime directory and models conditional saves,
expiry, release and lost responses without network requests. Its management
state never edits Mock Network/Score observations or simulates scheduling.

## Runtime Tasks

`/runtime/tasks` requires `console.view`, `platform.use` and `runtime.view`. It combines
Project-scoped Task management (`tab=rpc`, `tab=finite`, defaulting to `tab=rpc`) and
cross-Project Runtime scheduling observation (`tab=global`, also reached from legacy
`view=global`). Those observation permissions expose the full Project directory
through `GET /api/v1/projects`. Project Task reads still require grants and ownership.
Manual refresh reads the current 100-Task Redis batch without pagination or polling.

A single Project renders as a read-only label. Multiple Projects use a selector.
Without a `project` query the console selects the last session choice if still
visible, otherwise the first directory entry. An explicit ID missing from the
current directory stays unavailable until the user chooses another Project or
switches to `tab=global`. An empty directory leaves the global tab available.

The workbench reads `/api/v1/projects/{projectId}/worker-groups` for the selected Project.
For each bound Group, Server filters Matching's Pools and functions through the current
Pool and Targeted bindings. The finite form uses the selected query's Pool to suggest
supply. Applying the suggestion keeps the Item query intact. Mock displays the
`pool-validation` Project and its Android `device-window` binding in both the
capabilities view and Runtime binding details. Mock disables raw writes and does not simulate window scheduling.

`tab=global` keeps its independent cross-Project Score window (`POST /api/v1/runtime-view/tasks:preview`, 1..1000 coordinates in Owner order, not creation time). Search, Group and finite/managed filters operate only on the loaded collection; scrolling never fetches more data. Missing descriptors and Score bands remain unavailable, and refresh failures retain the last snapshot and successful read time. Its read-only drawer exposes original configuration, retention notice, whole-task JSONL export for terminal finite Tasks, and an in-route link to open the Task in its Project's `tab=rpc` or `tab=finite` view.

Raw Item append is enabled only for `server.inputOwner=raw`; business Tasks keep their Scenario import conversion. Generic approval is disabled for credit-confirmed Batch Checks Tasks (`server.inputOwner=batch-checks`), which link to `/batch-checks/tasks/:taskId` for credit confirmation; approval for other finite Tasks and closure for all finite Tasks use the shared Task client. Terminal finite Tasks in every Project retain raw successful-Result JSONL export, reading the whole-task source independently of preview/filter state and requiring a fresh terminal snapshot (Mock never exports).

For finite Tasks (`tab=finite`), active running Tasks (`running-initial`
and `running_visible`) appear in a top progress board showing completion ratio and
non-zero outcome counts, while pending-review and terminal Tasks appear below in a
flat single-purpose table with separate columns for task identity, concise status
(`待审核`/`已完成`/`部分失败`/`已失败`/`已终止`, deriving objective terminal states
from `scoreBand` and `/tasks:stats` without fabricating ending reasons, with raw
`scoreBand` in tooltips and drawer details), Task Size, non-zero outcomes, Group,
created time, terminated time (`retention.terminatedAtMillis`) and total elapsed span.
Finite details organize configuration, result previews (with local status/ID filtering
and extracted `eventCode`/`workerSelector` context), append inputs (`view=append` opens
directly on the append tab) and raw JSON into drawer tabs. RPC tasks (`tab=rpc`) use a
symmetric layout: active serving channels (`running_visible` and `running-initial`)
appear in a top channel board with one-click Task ID copy, retention-window usage stats
(in-flight `tag 1`, window succeeded `tag 6..9` and window failed `tag 5`, explicitly
scoped to the current Redis retention window rather than permanent cumulative totals)
and actions to debug an RPC batch or inspect channel configuration. Pending-review and terminal RPC Tasks appear
below in a flat table with separate in-flight and window-outcome columns. RPC
configuration drawers pair the window stats summary and `POST /api/v1/tasks/{id}/items:call`
endpoint preview with structured supply/Group capability mappings, and batch debug
results display per-batch status counts and request-to-result `eventCode`/`executorName`
correlation. Mock fixtures populate representative active, pending-review and terminal
`stats`/`retention` snapshots for both finite and RPC tasks while keeping all raw writes
disabled.

RPC uses a Task list at `project=...&tab=rpc`, content-area creation at
`view=create`, a read-only configuration drawer at `taskId=...`, and one JSON
debug page at `view=debug&taskId=...`. The current Project batch is filtered for
PARK_WHEN_IDLE Tasks; missing descriptors remain unavailable and no refill read
is made to fill the list. This is not a complete or latest RPC history. Known IDs
can be point-read outside that batch. Runtime links open configuration first.

Creation is administrator-only; an explicit `ownerUserId` selects a Project-granted
owner, otherwise the authenticated administrator owns the channel. A `user` query
parameter does not grant authority to select an owner. Server generates
`rpc-<32-hex>` and ensures one active raw channel per
`(projectId, ownerUserId, workerGroupId, poolKey)`. All entries in a channel's `refill` name the same Pool. An explicit `[]`
reserves the no-Pool slot and requires a Targeted binding on the Group.
The browser's session key retains the creation request.
The creation views for both RPC and finite raw tasks share a two-column
exploration workbench layout (step cards on the left; sticky status/summary,
request preview or conversion preview, and Group capability reference on the
right) and reuse the shared supply editor (`TaskSupplyEditor`) with inline
target JSON validation. RPC creation selects a registered Group, directory or
custom `ownerUserId`, optional name, and single-Pool (or empty `[]`) supply,
showing live 4-tuple slot occupancy and a copyable `POST /api/v1/tasks/rpc`
request preview; finite creation adds a file dropzone, query JSON quick-fill,
and current-Group multi-event JSONL sample insertion while keeping drawer-based
Item appending compact. Target `{}` and count 100 are editable initial values,
not guaranteed eligibility, concurrency or exclusive Worker quotas. Priority 0
and maxRetryTimes 3 remain read-only on RPC channels.

Only explicit administrator creation or resumption calls `POST /api/v1/tasks/rpc`; route changes, reads
and calls never prepare Tasks. In the RPC detail drawer, administrators can explicitly close an active
raw `PARK_WHEN_IDLE` channel via `POST /api/v1/tasks/{taskId}/close` (after confirmation), releasing its
active channel slot immediately while scheduling purge-only Redis cleanup. The workbench always sends `refill`, including
empty supply, and freezes its caller, owner and full request on first preparation.
Active-slot configuration conflicts cannot update a Task. Unconfirmed preparation
retains that request for manual reconciliation; PRE_REVIEW can be explicitly
prepared, terminal Tasks cannot reopen. Existing raw Tasks can also be opened
by their actual ID. Scenario-owned RPC Tasks remain read-only in this workbench.

Web debugging submits the existing `{items, waitTimeoutMillis}` request as JSON.
Each request holds 1..100 Items; one Item uses the same editor and adapter. There
is no chunking, automatic replay, synthesized message ID on submission or implicit
Task creation. Example insertion generates a visible ID before submission.
Worker queries accept bounded non-null JSON, including `workerId` strings.
Matching normalizes each selector. Server checks every original Item against
the current Project bindings and the channel's `refill` before submission.
An empty-refill channel accepts authorized unpooled functions. A single-Pool
channel accepts selectors for its Pool and may also use an authorized unpooled
function, except on a TargetPool channel. TargetPool channels require a same-Pool
selector covered by at least one refill target. The editor flags duplicate IDs
before submission, and Server keeps the last input for each admitted ID.

The adapter checks the full deduplicated response identity set. Each message
independently shows succeeded, failed or not_observed with original Worker output.
Uncertain HTTP outcomes and rejected requests are separate from Item execution
failure; non-2xx does not prove no work occurred. Manual `results:take` reads use
original IDs and caller snapshots, including batches entered without browser
history. Successful and failed receipts remain in session history; follow-up takes
target unresolved IDs, while explicit known-ID takes can obtain later values.
Empty results do not erase earlier receipts. Failed reads preserve the previous
results and successful read time. Consumption can commit before an HTTP response
is lost. The UI never automatically resends; same message IDs are not an exactly-once
promise. The default example waits 3000ms; omission follows the Server default.

A Task keeps 20 browser-session request records and its JSON draft. Project list
filters, scroll and creation drafts remain separate. Late responses update only
their original Task/session. Request and POSIX cURL examples use current API paths
and a `Bearer <access key>` placeholder; no SDK or persistent invocation journal is added.
Mock includes static mixed batch observations and disables preparation/calls/reads;
API never falls back to Mock.

Finite tasks use `project=...&tab=finite`, `taskId=...` for details and `view=create`
for the content-area creation page. The selected Project collection excludes PARK_WHEN_IDLE
descriptors without fetching replacements. Unknown descriptors
remain visible and cannot be mutated. Create, append, approve and close use
fresh Server state, so reloading the browser does not lose the ability to manage
existing tasks. Mutations require matching Project attribution and a fresh legal
lifecycle state; approving or closing from a list row first opens that Task's detail,
then confirms against its fresh snapshot. Terminal export shares the viewer's download
implementation.

Finite filters, scroll positions, drafts and submission receipts belong to their
Project; append drafts additionally belong to a Task. RPC Group selection is
remembered per Project, while call records remain keyed by actual Task ID.
Switching Projects closes the current drawer. Accepted submissions retain their
captured caller, Project, Group and inputs and may finish original batches, but cannot
navigate or write into the newly selected context. Finite writes keep one shared
in-flight gate; an uncertain receipt freezes only its own Project's submission.
No drafts, numbers or receipts are persisted to browser storage.

The creation page separates execution configuration, raw input and submission
summary. Group/Event/function/Pool choices come from the capabilities response.
Functions expose their actual nullable Pool binding; applying a supply suggestion
is explicit, starts at target `{}` and count 100, and never overwrites edits on
refresh. Complete refill JSON remains available and supply/query may differ.
Priority 50 and retry 3 remain under advanced settings.

Payload JSONL is the default: each object is a raw payload using the selected
Event/query. TXT maps each physical line, including empty lines, to an explicit
field. Complete Item JSONL retains its own identity, Event, query and optional
priority/TTL. All support UTF-8 file or paste, 1 MiB/10,000 physical lines and
whole-input validation before creation. JSONL ignores blank lines while preserving
physical error/identity coordinates; duplicate Item identities fail. Payload/TXT
content is not deduplicated; extra imports use a fixed submission prefix. Only
three examples are rendered. Matching remains the semantic parameter validator.

Project reads return `poolBindings`, `targetedBindings` and `workerGroupIds`.
Server derives the Group list from both binding sets, including the Groups
resolved for `allPoolGroups`. RPC and finite selectors use the capabilities endpoint.
Failed capability refresh keeps the old snapshot and disables dependent writes.

Finite detail exposes GET `tasks/{id}/results:preview`: at most 100 raw Results,
with truncation, refresh time and stale snapshot feedback. It does not interpret
business answers. JSON formatting is optional; copying and terminal successful
JSONL export preserve original strings. Preview/filters do not bound export.
Mock demonstrates the same shapes with zero service calls while raw writes and
export remain disabled.

Append batches remain at most 100. Rejection or uncertainty stops further
batches while retaining confirmed, rejected, unconfirmed and unsubmitted counts.
The browser never automatically retries creation, replays Items or approves.
The business requestId identifies creation for the captured caller; HTTP
`X-Request-Id` remains diagnostic. Ending the
local submission clears its input without closing the Server Task. A structured
503 may include the known Task ID; the recovery button explicitly calls
`directory:ensure`, without replaying creation, importing Items or approving.
Batch Checks also offers an ID-based open action for Tasks outside the current batch.
Mock selects score/Task ID batches before display sorting, matching this boundary.

Viewer/workbench navigation retains filters, table scroll, RPC drafts/history
and finite input drafts in the current console session. Create and append drafts
are isolated by target. No numbers, files or call records are persisted in browser
storage; reload clears them. Drawer close restores focus only while its route
is still current. Lists, RPC and finite details have independent request slots,
so late reads and submission continuations cannot replace another context.

## Finite Task retention views

Runtime and Storage remain separate data sources. Existing Project windows remain bounded
and unpaginated. After payload release (`RELEASED`), Runtime `loadTask`/`exportTask` methods
never request Runtime Results or silently fall back to Storage; detail retains counts and a
`historyId`. In `/batch-checks`, the UI composes the injected `TaskHistorySource` explicitly:
`RELEASED` rows with a `historyId` stay directly previewable and CSV-exportable inside the
scenario with explicit **已归档历史快照** source labeling, and `/batch-checks?view=history`
renders a scenario-native **历史归档** tab (50 rows per page, project-locked to `batch-checks`)
reusing the scenario columns, preview drawer and CSV export dialog.

The Console route `/storage/tasks` requires `console.view`, `platform.use` and
`runtime.view`. Server requires an administrator for unscoped lists and checks
Project access and ownership for scoped history. This page lists permitted
published finite histories in the
current scope, with optional Project ID, creator ID and exact Task ID filters; it needs
no live Project directory or Worker capability read. Filters, cursor and selected
historyId are URL state. RPC and unpublished/expired histories are not a Task backup catalog.
Runtime and administrator cross-Project links target `/storage/tasks`; `messages` operators
retain their Project-bound `view=history` entrypoint reusing the common workspace.
The common historical workspace reads `/api/v1/storage/tasks` for current-scope lists,
saved descriptors and paginated inputs/states; Scenario Storage controllers supply
business preview/CSV using saved contracts. History is read-only, does not consult the
current Group catalog and never provides Task lifecycle actions. Its list is 20 rows
per page and result preview remains bounded to 100; full exports are independent.
Raw input/result reads remain available when a saved business contract is unavailable.
The read-only drawer separates summary, results, inputs and technical data. Its business
view is selected from saved input ownership, not the current Catalog. Execution totals,
saved inputs and observed Results remain independent quantities.
Only an explicit administrator “查看 Runtime 记录” action reads the current Task
through the existing Project client. Task/Project/creation time and any saved
creation association must match before navigation. Missing identity, mismatches and
read failures keep the historical view; a failure is never treated as proof of deletion.

Retention shows first termination, freeze/publication time, Runtime expiry (default 7d)
and history expiry (default 30d), after the default 1h grace window. Missing Results
are not fabricated business answers. Reads do not renew deadlines. Permissions and
Bearer credentials use the captured TaskCaller; operator routes are not expanded into
Runtime management. List/detail request identities, stale timestamps, cursor routes,
scroll and login-scoped state prevent late responses from replacing another view.

MockTaskRetention and MockTaskHistorySource retain the same separation in session memory:
maintenance publishes frozen historical members/results, Runtime cleanup removes live
records, and history expiry removes saved snapshots. Shared Mock user admission still
applies before pagination and known-ID reads. No network, filesystem, timer, SQL engine
or execution recovery is simulated. Example history is explicitly labelled as Mock.

## Verification

Lazy business pages import product-specific Element Plus components themselves.
Messages and Worker connection-control tests register only the production shell's
component set and submit through visible buttons, so global test registration cannot
hide a missing production form, pagination component or confirmation dialog.

```text
pnpm lint
pnpm typecheck
pnpm test
pnpm build
pnpm build:demo
```

The frontend owns no Task, Worker identity, scheduling, result, or file-storage
truth. It only composes public Runtime API calls and downloads the response
stream selected by the user.

## Online refill

Open Worker Runtime → Pool 观测与管理 and select 应用默认 or 运营管理 on the
chat-workers / chat-model-target inventory row. Enable 运营管理, adjust
共享水位 and add optional targets. Use the global API channel and actual
model together to cover a scarce model within a channel. A channel-only
rule covers any model in that channel. Remove the channel to cover a model
across channels. Each candidate can satisfy multiple rules and is taken once.
Coverage is local stock at the indicated time. It cannot establish provider
health, exclusive capacity or a dispatch deadline.

Save and manually refresh to check the latest adoption revision and competing
Task demand. Equal conditions use the maximum. Lowering a target or removing
a rule leaves existing inventory alone. A disabled rule never revokes access.
With no active inference Task, configured targets do not independently refill.
Turn off 运营管理 to resume the application declaration. After a conflict
or lost response, reload the saved revision before changing it again.
