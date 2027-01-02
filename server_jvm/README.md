# XA Mass JVM Runtime API Server

Status: current Runtime API, application admission and Server resource assembly.

## Responsibilities and API Reference

Within the [global behavior loop](../doc/kernel/scheduling-overview.md#system-behavior-model),
Server owns `/api/v1` admission and error mapping, browser and access-key authentication, user/credit/Project
directories, external Worker Identity, Endpoint defaults, Worker Prepare, Task/Direct Call waiting,
finite retention/history, and Spring provider, Pacer and Adapter assembly. It never selects candidates,
interprets Matching queries, acquires Worker leases, claims Items, retries execution, recovers Workers,
decides Task finality, routes physical connections or executes Worker Handlers.

`server_jvm` is an importable Java library (`XaMassServerConfiguration`) with no production `main`,
Boot auto-configuration or Scenario dependency. [Server Boot](../server_boot_jvm/README.md) owns the
sole production `main`, Boot JAR and host profiles. Scenarios consume only approved Server application
services and DTOs; business rules and Scenario-owned storage stay in their Scenario Owners.

Read by use case:
[Storage and Runtime Data Ownership](#storage-and-runtime-data-ownership),
[Projects and Tasks](#projects-tasks-and-results),
[Workers and Properties](#worker-preparation-and-properties),
[Delivery and Direct Calls](#delivery-and-direct-calls),
[Assembly](#assembly-boundaries),
[Configuration](#configuration), and
[Verification](#verification).

The generic frontend controller forwards `/runtime/projects`, `/runtime/workers`, `/runtime/tasks` and `/storage/tasks`
(including trailing slashes) to the Console entry. Project selection is frontend context; Server
independently checks caller permissions and stored ownership. Unknown API and asset paths are not forwarded.

### Runtime Shape

```text
HTTP -> AccessKeyFilter -> Controller -> Server use case -> Kernel / Matching Owner
Pacer -> bounded Server observation handoff -> application projection
Boot -> Server providers/lifecycles -> configured Groups -> dependency validation -> Adapters -> scenarios
```

Kernel owns Task/Item data, Scores and delivery resources; Matching owns Properties, query admission
and candidate pools; Server owns external Identity HASHes, immutable Endpoint/Project/User directories
and instance-local Direct Call FIFOs/waiters. Redis operations stay in their Owner providers; missing
operations fail explicitly without HTTP fallbacks or a Server scheduler.

<a id="storage-split-hot-vs-cold"></a>

### Storage and Runtime Data Ownership

Use the [platform storage principles](../README.md#storage-principles) to classify
each fact. Identify its writer and the operation that must remain atomic. For
example, granting Worker Provider access changes a platform account. Registering
a Worker records a distinct identity under the Redis Group, even if the same
Worker returns years later.

| State | Authoritative location | Owner and consistency boundary |
| --- | --- | --- |
| Accounts, roles, Access Key hashes, grants, external Projects, dynamic Pool definitions, refill policies and deployment binding | PostgreSQL 17 · `platform` | Server validates changes, commits and publishes snapshots. Explicit initialization seeds accounts. Host Project bootstrap runs once. |
| Service points, adjustments and daily balances | PostgreSQL · `platform` | Server applies deltas in the same transaction as the charging application. The Runtime keeps only current balances and pending amounts. |
| Frozen finite Task archives | PostgreSQL · `history` | Server preserves raw rows, publishes a verified archive and rechecks publication before allowing Redis release. Pending rows stay private. |
| Saved checks | PostgreSQL · `batch_checks` | Batch Checks saves the validated document and fingerprint. Activation checks live dependencies separately. |
| Models, routes, approvals, groups, personal Key hashes, managed instances, [video tasks](../xa-llm/video-api/README.md), per-call prices and Usage | PostgreSQL · `llm` | XA LLM owns its relations. The deployed reference supplies new estimates independently of authorization. A bounded writer appends completed calls asynchronously. |
| Scores, leases, active Tasks, Items, Results, delivery queues, Group and Worker state, registration, Matching facts and indexes, cooldown and Batch Checks approval intents | Redis · deployment scope | The existing Runtime Owners retain their atomic operations and lifecycle rules. Restart persistence does not transfer authority to SQL. |
| Pool candidates, live observations and published snapshots | Process memory | Matching maintains bounded stock. Each application rebuilds its own snapshots from committed records. |
| Startup topology, connection settings, TLS and independent keys | Deployment | The deployer protects database credentials and the LLM master key separately. Seed files are explicit initialization inputs. |
| Remote Host settings, upstream credentials and temporary inputs or exports | Supplier or operation that created them | Remote secrets stay with the supplier. Temporary data follows the producing operation's access and cleanup rules. |

The platform manages one database per deployment, bound to one Redis scope.
Owners share transaction facilities and the migration, backup and recovery
process. A cross-schema change such as member enrollment uses one transaction
with each Owner writing its own rows. Platform-managed upstream credentials
are encrypted in `llm.instance_credentials`. Login and consumption keys are
stored as hashes.

One Runtime holds a dedicated session and a durable process marker. The shared
pool defaults to 12 connections. The owner probe runs once per second. Evidence
older than six seconds cannot authorize new admission. Loss of the control
session triggers a stop. Only an operator who has verified the old process is
gone may clear a stale marker. See [PostgreSQL operations](../distribution/server/POSTGRESQL.md).

Authentication, execution, matching, dispatch and refill use in-memory or Redis state.
SQLite JDBC and legacy decoding belong to the offline import tool.

### API Reference and Response Contract

Routes, DTO fields and schema bounds live in the [committed OpenAPI snapshot](../frontend/public/reference/openapi.json).
After changing a Controller, DTO, Tag or OpenAPI description, regenerate it via
`./gradlew :server_jvm:exportOpenApiSnapshot`. Server tests check the platform API
contract. [Boot](../server_boot_jvm/README.md) assembles the public reference and
compares it with the committed snapshot.

| Reference | Route |
| --- | --- |
| Live Scalar / OpenAPI (`/api/v1/**` only; telemetry & external fonts off) | `/scalar`, `/v3/api-docs` |
| Static committed snapshot UI / JSON | `/api-reference`, `/reference/openapi.json` |
| Documentation site | `/docs/` |
| Diagnostic dictionary UI / JSON (generated by [Distribution](../distribution/server/README.md)) | `/reference/error-codes`, `/reference/platform-diagnostic-codes.json` |

After [HTTP ingress](#http-ingress), each non-exempt `/api/**` request passes the [access-key front door](#access-key-front-door).

| HTTP status | Meaning |
| --- | --- |
| `200` | Completed, including idempotent no-op and bounded partial observation (Delivery exceptions: point poll `200`/`204`, report append `202`) |
| `204` | Editable Project was deleted or is already absent |
| `400 + ApiErrorResponse` | Input, business absence, precondition or state rejection (no `422`) |
| `401 + ApiErrorResponse` | Missing, malformed or unknown access key (`WWW-Authenticate: Bearer`), returned before routing |
| `403 + ApiErrorResponse` | Authenticated caller lacks permission, Project grant or Task ownership |
| `404 + ApiErrorResponse` | Credit target absent (framework `404/405/415/500` stay coarse without XA codes) |
| `409 + ApiErrorResponse` | Credit balance/limit/idempotency conflict, read-only/externally edited user directory, read-only/module-owned/duplicate/in-use Project write, declared WorkerGroup delete (`18014`–`18016`), or read-only/startup/duplicate/in-use Pool write (`18018`, `18020`) |
| `429 + ApiErrorResponse` | Admission capacity exhausted for Direct Call or enrollment |
| `503 + ApiErrorResponse` | Owner or required dependency temporarily unavailable |

- Success bodies stay direct (scalars, collections, Maps, or named DTOs); never add generic response envelopes.
- `ActionOutcome` expresses shared mutations (`applied | unchanged`); per-Item rejections remain map entries.
- `ApiErrorResponse` exposes only `{code, message, requestId}`—never Owner reasons, Redis data or internal exception text. Public error codes belong to Server; Adapter/Worker codes remain producer-local.

## Projects, Tasks and Results

For Task-ID routes, a missing Task returns `400/12002` and the wrong Task type returns `400/12008`.

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| Project directory / lookup / create / edit / delete | [Project discovery scope](#capability-roles) for reads. Platform managers write non-exclusive control-plane Projects in PostgreSQL. | Reads use the in-memory snapshot. Create and edit validate bindings against Matching. Delete checks explicit user grants and the Project's Redis Task directory. Writes commit PostgreSQL before publishing the snapshot. | Delete returns `204` when removed or already absent. Explicit grants return `409/18014`, retained directory entries `409/18015`, and read-only or conflicting writes `409/18012`. Invalid requests return `400/18011` and storage failures return `503`. | [Projects](#projects-and-explicit-rpc-tasks) |
| Project Group capabilities | [Project discovery scope](#capability-roles) and current Project bindings | Filter Matching capabilities to the Project. Only `platform.use` callers trigger descriptor reads, in batches of up to 100 bound Groups. | A hidden or missing descriptor is null. An inconsistent descriptor identity or a failed required read returns `503`. Reads are separate observations. | [Projects](#projects-and-explicit-rpc-tasks) |
| Project Task list / detail | Configured Project; `limit=1..1000` | Read bounded Project/user Task batch or known Task attribution + Score | Ownership checks precede reads; missing projections stay null; corruption fails | [Task directory](#task-attribution-and-directory) |
| Task create | Business `requestId`, caller, declared Project & registered Group, valid supply | Create finite `CLOSE_WHEN_IDLE` descriptor + creation correlation | Validate before writes; unknown commit retains generated ID | [TaskCreationService](src/main/java/com/xa/mass/server/task/TaskCreationService.java) |
| RPC channel create / reuse | Administrator only; declared Project, registered Group, optional `ownerUserId` & single-Pool (or empty `[]`) `refill` | Server mints `rpc-<32-hex>` per active `(project, ownerUserId, group, poolKey)` slot (`TaskRpcChannelRegistry`), creates & approves `PARK_WHEN_IDLE` Task; identical config returns existing `taskId` | Non-admin `403/12013`; mixed-pool `refill` `400`; conflicting active slot `400/12006`; `503` retains reserved slot | [Projects](#projects-and-explicit-rpc-tasks) |
| Approve / close | Admitted caller; finite Task (`approve` requires `{expectedItemCount}` > 0); `close` also supports admin-only raw `PARK_WHEN_IDLE` RPC channels | Apply shared lifecycle transition (`ActionOutcome`); closing a raw RPC channel releases its `TaskRpcChannelRegistry` slot immediately and evicts its cached descriptor | Missing/wrong-type `400`; non-admin RPC close `403/12013`; Owner failure `503` | [TaskLifecycleService](src/main/java/com/xa/mass/server/task/TaskLifecycleService.java) |
| Ordinary Item append | Finite Task with `server.inputOwner=raw` | Persist admitted Items without releasing idle park | Query rejection is per Item; whole-request error is non-2xx | [TaskDataService](src/main/java/com/xa/mass/server/task/TaskDataService.java) |
| Item Call | Managed Task; all original queries admitted | Group-commit submit once, then consume Results within wait bound | Commit may precede response loss; timeout/capacity yields `not_observed` | [Managed Task Call](#managed-task-call) |
| Result load / take | `load`: finite or managed; `take`: raw RPC, 1..1000 IDs | `load`: non-consuming read; `take`: atomic consume | `take` response loss can lose consumed content; no resubmission | [Result observation](#result-and-item-state-observation) |
| Item states | Finite or managed Task | Read decoded Score independently of Results | Missing Items return null; Owner failure `503` | [Item Score Owner](../kernel_jvm/doc/score/task-item-score-band-scheduling.md) |
| Result export | Finite Task; observed Task Score `TERMINAL` | Stream successful content as NDJSON via bounded Owner pages | Nonterminal `400/12010`; concurrent generation `400/12009` | [Result Owner](../kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md#taskitem-result-projection) |

### HTTP ingress

[Boot](../server_boot_jvm/README.md#local-launch-composition) installs
[HttpIngressFilter](src/main/java/com/xa/mass/server/api/HttpIngressFilter.java)
after request identification and before access-key resolution. An entry refusal returns
`403/18023`, a request ID and `Cache-Control: no-store`. No controller runs. An admitted
request can still fail authentication (401) or resource authorization (403).

- The [public edge](../distribution/server/src/main/dist/examples/staging-ingress/README.md)
  terminates TLS and overwrites forwarded headers. Server accepts its configured HTTPS
  origin from a loopback peer on a loopback listener with a single consistent set of
  forwarded fields. Native TLS also works. A protocol header alone grants no access.
  The deployment trusts local processes on the Server machine.
- The [Preview launcher](../distribution/server/PREVIEW.md#console-chat) also admits
  direct IPv4 loopback HTTP at the selected port and the two loopback Vite origins.
  Browser API calls must match their own origin. Cross-site reads and writes are
  rejected. Non-browser callers need no synthetic browser headers.
- The exact Worker and internal Adapter routes below, the local Provider session
  subrequest, health probes and metrics scrape keep their own admission contracts. A transport
  exception never grants a caller identity. Application controllers own capability,
  scope, input and output checks and do not interpret proxy headers.

### Access-key front door

- An optional application credential resolver admits its own Bearer prefix only for exact operations. The filter resolves an active account from Server's current directory and attaches an opaque key ID to the request. No application credential changes the machine exemption table or carries a cached role. Clearing login access suspends these credentials.
- For explicit credentials, `AccessKeyFilter` requires exactly one `Authorization: Bearer <access key>` header; missing, malformed or unknown keys return `401/18008` with `WWW-Authenticate: Bearer` before routing (so unknown `/api/**` paths also return `401`).
- Trusted Host Prepare and Prepare batch can omit the user key outside the configured Provider Group. Prepare requests carrying Authorization are authenticated; [Provider admission](#external-worker-providers) requires Bearer. The enrollment request, status and claim POSTs also accept anonymous applicants with separate possession checks. The remaining exact machine exemptions are `commands:poll`, `workers/{workerId}/results`, `commands:consume`, and `results:append`. Static pages, `/docs`, `/reference` and actuator sit outside `/api`.
- Each admitted login resolves one immutable per-request `TaskCaller` snapshot (role policy + Project grants) handed to controllers via MVC argument resolver. No request can declare a user, role, grant or service identity. The browser flow below uses no password or token refresh.
- Directory updates apply to subsequent requests; admitted work retains its snapshot (including already-issued writes), and user/role/Project/key edits never rewrite Task attribution or creation correlation.

### User directory and access keys

[UserDirectory](src/main/java/com/xa/mass/server/user/UserDirectory.java) binds
one role per account. Boot loads validated PostgreSQL rows into immutable
snapshots. A credential lookup does no SQL. Each request uses the effective
permissions and grants in one snapshot. A change becomes visible after commit.
Identity and directory reads (me, users, roles and available Provider groups)
return `Cache-Control: no-store` so a client cannot reuse stale grants.
Directory writes validate the next snapshot in proportion to directory size.
A per-directory reentrant lock covers the write through commit and publication.
The enrollment order is application policy, definitions, then directory. Keep
these JDBC sections free of Java 21 monitors so a pool handoff cannot occupy
all virtual thread carriers. Identity reads remain lock-free.
An empty database requires explicit initialization.

Login keys contain `xak_` and 32 random base64url bytes. Only the lowercase
SHA-256 hash is persisted. A missing hash prevents access through that credential.
The plaintext appears once in an uncached issuance response. Never log it.
Administrative self-edit and ID reuse are forbidden. Role and platform scope
changes clear the key and revoke sessions in the same directory edit. With
no usable external login the account becomes disabled. Ordinary Project and
WorkerGroup changes take effect on the next request. Keep at least one
enabled platform manager with an access key.

| Operation under `/api/v1` | Admission and effect |
| --- | --- |
| `GET /me` | Any authenticated account. Single effective role, Project IDs and WorkerGroup grants. |
| `GET /users` and `GET /roles` | Platform-wide `platform.manage` and `users.manage`. Users include key presence, scope, enabled state and `effectivePermissions`. Roles list templates. |
| `POST /roles` | Same management grant. Define a restricted role once. Duplicate and reserved IDs return 409. |
| `POST /users` and `PUT /users/{userId}` | Same grant. Create without credentials or update another user. Set `allProjects: true` explicitly for a platform administrator. |
| `POST` and `DELETE /users/{userId}/access-key` | Issue a fresh key and enable the account. DELETE requires a different, configured login method. |
| `POST /users/{userId}/enabled` | Explicitly stop an account, or restore it if a configured provider remains linked. Stopping clears the platform key, revokes all browser sessions and suspends new personal Key calls. Data, external links, balances and application grants remain intact. |
| `GET /worker-provider-groups` and `PUT /users/{userId}/worker-groups` | Same grant. Replace a supplier's grants as a set. Use `expectedWorkerGroupIds` to detect stale writes. |
| `GET /me/worker-groups/{workerGroupId}` | Active supplier with this Group grant. Inspect only scheduling states for caller-owned Workers among up to 100 sampled descriptors. The sample cannot prove total inventory or liveness. |

Both account views include sorted `workerGroupIds` and a derived `workerProvider`
flag. Attempts to set supply through the flag return 400/18022. A temporarily
closed Group remains visible and removable. Rotation preserves assignments.

### Browser login

Browser sessions and programmatic keys resolve the same platform user. The
directory publishes `enabled` independently of `hasAccessKey`. The only durable
external identity is a unique GitHub numeric ID or Google subject per provider,
linked to a stable user, including a member created at invitation confirmation.
Display labels are informational. There is no
email lookup, automatic registration, claim-based permission grant or token store.

A same-origin POST starts login, linking or an invitation proposal. The Server holds at most 4,096
single-use flows for ten minutes, binding the provider, state, S256 challenge
and verifier, browser cookie and intent. Google ID tokens require a matching
signature, issuer, audience, authorized party, time and nonce. GitHub identity
comes from the authenticated user endpoint. Only these server-to-server
exchanges use provider networking, limited to 16 simultaneous exchanges.
Callback navigation is restricted to the two workbenches. A link requires
a second confirmation from the original account, login and tab. If the
response is lost, inspect `GET /me/identities` before starting again.

The opaque `__Host-xa-mass-session` cookie is Secure, HttpOnly, host-only,
SameSite=Lax and rooted at /. `GET /auth/session` supplies a browser login
instance and CSRF value. Send `X-XA-Login` for all session operations and
`X-XA-CSRF` plus the configured HTTPS Origin on writes. Cookie presence alone
does not select a caller. An explicit Bearer may arrive with cookies, but
combining it with a session marker fails. Invalid marked enrollment cannot
become anonymous. Worker authentication and model clients keep their own
credentials. No session lookup occurs for those paths.

Sessions expire after seven days or on Runtime restart. A new login replaces
the browser's previous session. At ten sessions per user the oldest is
revoked. At 50,000 across the Runtime new logins fail after expired entries
are reclaimed. Reads use the in-memory index. Revocation visits only the
owner's sessions. Unlinking removes that provider's sessions. Logging out
everywhere leaves platform and personal keys intact. Configuration changes
take effect on restart. See [deployment](../distribution/server/src/main/dist/DEPLOY.md#browser-login).

### Capability roles

The four everyday roles are administrator (`admin`), ordinary member (`member`),
supplier (`supplier`) and commercial agent (`agent`). The platform requires a
member template even when no application offers enrollment. New seeds and
account writes must use `member`. The retired `operator` ID is reserved.
See the [V17 upgrade](../distribution/server/POSTGRESQL.md#ordinary-member-cutover).

[MemberAccess](src/main/java/com/xa/mass/server/user/MemberAccess.java) binds
each member to own Tasks and assigned Projects while building the directory.
Each distinct permission combination is shared inside that snapshot. The
template caps ordinary access. An independent consumer can declare only
`platform.use`. Enabling XA LLM member creation requires `chat.use` in the
template. The [database preflight](../distribution/server/POSTGRESQL.md#ordinary-member-cutover)
checks the same rule as directory startup. The standard template projects the following permissions.

| Assigned Projects | Effective member access |
| --- | --- |
| None | Sign in, manage login methods and apply to a supported Project. No business permissions. |
| `chat` alone | `chat.use` and the XA LLM home. Application policy controls model use and personal balance. |
| A Project other than `chat` | `platform.use`, `console.view` and `credits.view` for the member's own wallet. |
| `messages`, `batch-checks` or `chat` in a set | Add `messages.use`, `batch-checks.tasks` or `chat.use` respectively for each granted Project. |

`GET /me` returns the current effective role. Each saved `UserView` includes
the permissions projected from the same directory snapshot. For a Project
administrator, intersect those capabilities with the requested Project.
Check `enabled` separately for account suspension. Project edits preserve credentials and
bindings. Applications check their own membership and revocations on use.

Console groups other directory definitions under advanced roles. Persisted customer
readers retain only `chat.customers.view`. Delegated issuers are ordinary restricted
roles. Neither requires a special login path. Operation
checks use effective permissions, target scope and ownership. An empty Project
list gives no assigned access. The administrator template with assigned scope
retains Project management and observation plus applicable business permissions,
with own Task scope. Only explicit platform scope retains global management.
The Server keeps Group and Pool changes, scheduling controls and platform
property writes behind platform management. The same login cannot combine
Worker supply, customer agency and business access.

MVC requires at least one permission declared on the matched operation.
`platform.use` admits ordinary platform operations without a declaration.
It never bypasses declared permissions. Raw fleet views require `runtime.view`,
which spans Projects. A Project administrator uses application-owned
observations within their assigned Projects.

`GET /api/v1/projects`, its single-Project lookup and its `worker-groups`
lookup require `platform.use` or `projects.observe`. The directory preserves
the order of the caller's visible Projects. Ordinary callers see assigned
Projects only, even when using `platform.use`. Platform managers and callers
with both `platform.use` and `runtime.view` see all definitions. Only platform
managers receive the directory's `agentEnrollment` indication. Access to
definitions grants no Task or management rights. Project membership and
Task ownership are checked independently.

Both point reads reject out-of-scope IDs with `403/12013` before looking up
the Project or its resources. An in-scope ID absent from the directory
returns `400/12001`. Observers without `platform.use` receive the authorized
Matching bindings with `workerGroup: null` and skip the shared descriptor read.
Clients that previously enumerated unrelated Projects using `platform.use`
alone must restrict discovery to their grants. Upgrades add no observation grants.

`xa.mass.users.role-permission-grants-json` allows additional reviewed
permissions on `admin` only. Use `xa.mass.users.member-permission-grants-json`
for exceptions by exact member ID. `runtime.view` requires a platform
business Project. `batch-checks.configuration` and `batch-checks.diagnostics`
require `batch-checks`. Revoking the prerequisite Project removes the
capability on the next request. A disabled login cannot exercise a grant.
A named grant binds the account to `member` even while dormant. A role change
returns HTTP 409 with code 18031 before any write or credential invalidation.
Remove the entry from the host configuration and apply the configuration
before changing roles. Project removal, suspension and credential revocation
remain available immediately. Startup rejects unknown accounts, non-member
targets, duplicate entries and unsupported permissions. No override changes
a persisted template or applies to other members.

Create a role with `POST /api/v1/roles` and a JSON object like this.

```json
{"id":"model-reviewer","label":"Model reviewer","permissions":["chat.use","runtime.view"],"home":"/llm/"}
```

IDs match `[a-z][a-z0-9-]{2,47}`. The label has 1–80 characters.
Choose at least one capability. Server fixes task scope to `own`, Project
scope to `assigned` and Worker supply to false. It accepts only these combinations.

| Capability | Scope and dependencies |
| --- | --- |
| `chat.use` | Assign exactly Project `chat`. Catalog, discovery, Messages and personal usage remain subject to application and model admission. |
| `chat.members.create` | Requires `chat.use` and enabled enrollment. Grants creation of a new ordinary member only. |
| `runtime.view` | Adds `console.view` automatically. Pure observers have no Projects. Worker, Group, Pool and scheduling metadata span **all Projects**. No Task preview, business bodies, arbitrary Worker or platform properties, Group attributes, bucket values, global usage or management writes. |

The default home is `/llm/` for model users and `/runtime/workers` for pure
observers. A combined role may select either. Role definitions are append-only.
The `platform.roles` transaction publishes before the effective
snapshot changes. Back up the directory before adding custom roles. Restoring
a binary that accepts only fixed roles also requires the matching backup.

### Invited membership

[XA LLM invitations](../xa-llm/README.md#invited-customers) use the existing
browser authorization with purpose `invite`, a link token and a tab-bound
`X-XA-Binding`. The unlinked callback keeps a verified identity for the
remaining login-flow lifetime. Ordinary login still returns unlinked.
Only the matching browser, tab and invitation may confirm. An already linked
identity signs in as its original user. An explicit key or session must
authenticate as supplied and is rechecked inside the directory write lock.

The Server chooses a new member ID, enables the account, links the provider
and grants chat in the same transaction as application membership and any
transfer. No platform key is issued. An existing consumer keeps their other
grants, identity and account. A lost response can be checked with the original
request ID after login. Session establishment follows commit. If it fails,
sign in normally with the verified identity. The older request-code flow
below remains available for assisted onboarding without gifts.

### Project enrollment

The anonymous `GET /api/v1/projects/{projectId}/enrollments/availability` returns
only `enabled`. Platform management sees `agentEnrollment: true` on enabled
entries from `GET /api/v1/projects`. Only those Projects can be added to
an agent account. Existing grants remain removable. An enabled `member`
outside the Project may apply even without any Project grants. The application
checks first-time eligibility separately, including previous customer
relationships and activity. Activation adds the Project to an existing account
without changing its other grants, issuing another key or replacing its wallet.
Revocation preserves the original identity, application bindings and history.

`POST /api/v1/projects/{projectId}/enrollments/request` returns a 15-minute
code and a separate claim secret. Only the requester keeps the secret in
memory. A signed-in ordinary user can join another Project with the existing
account. Missing Project support, a mismatched caller or an invalid supplied
credential fails closed. A request cannot take over an existing login.

An agent with `customers.create` in that Project reads `GET /offers` and
sends the code, selected offer and its revision to `POST /confirm` under
the same prefix. The Server binds the authenticated agent. For an existing
account, the confirmation transaction rechecks eligibility and rolls back
on conflict without revealing customer history. Claim rechecks again before
publishing any membership or credential. Confirmation
does not create an account or return credentials. The applicant uses the
code and secret with `POST /status` and explicitly accepts the reviewed revision
with `POST /claim`. Only a new account receives a key. If delivery is uncertain,
check status before doing anything else. For an activated account with no key,
use the trusted platform recovery flow. The protocol establishes browser
possession and makes no assertion about a person's real-world identity.

[Enrollments](src/main/java/com/xa/mass/server/user/Enrollments.java) limits
requests, confirmations and reads, and expires rows on subsequent requests.
The application checks current agent access, group identity and revision.
Conditional single-use consumption, account, grants and application writes
commit together. A stale grant or concurrent claim cannot publish an extra
user or key. The integration uses [ProjectEnrollment](src/main/java/com/xa/mass/server/user/ProjectEnrollment.java).
Only [chat](../xa-llm/README.md#customer-operations) implements it.
Existing delegated member creation remains separate and requires
`chat.members.create`. It confers no access to the customer's ledger.
See [account cutover](../distribution/server/POSTGRESQL.md#account-permission-cutover).

### Invitation transfers

Only trusted application code can move an exact amount between two distinct
wallets with a unique business receipt. The directory takes its write lock
after the application policy and definition locks. Wallet controls follow in
stable user ID order. Reserve from available funds, insert the account and
application evidence and apply equal and opposite deltas under the same
Runtime owner and PostgreSQL commit. No new per-inference work is involved.
Zero gifts use the same publication boundary without wallet locks.
A rollback releases the reservation. An ambiguous directory commit fences
admission until the existing owner recovery procedure reloads durable state.
Inspect the original receipt before taking further action.

### User credit accounts

**Platform Wallet** gives each stable user ID one wallet. Credits represent service
entitlements, expressed as a single shared point balance. A missing row starts at zero.
The platform owns issuance, adjustments, available funds and exact balance updates.
Each authorized application owns its pricing, timing and consumption receipts.
A wallet operation accepts a user and amount. It does not interpret Tokens, seeds,
products or discounts. The application makes its consumption record idempotent and
commits the debit with that record. Sharing Credits grants no new application access.
There are no separate pools of funds or application-specific entitlements in this version.
`GET /api/v1/credits/accounts/{userId}` reads point decimal strings, settled and pending amounts
and current availability. Self reads require `credits.view`. Cross-user reads and writes require
platform management and `credits.manage`. The XA LLM self projection requires a login with
`chat.use` in chat. Customers and Project managers cannot inspect another user's shared funds
through application scopes.

POST `/adjustments` under the account with a canonical UUID requestId, kind (topup, grant,
return or correction), amountPoints (at most six decimals), reason and optional reference.
Only corrections allow a negative amount, subject to available balance. GET the same path
with a requestId suffix to reconcile the outcome, or without a suffix for a descending page.
Replay the original input after response loss. A rejected correction stays rejected.
A return is a manual adjustment and does not change original receipts.

Amounts are integers in units of 10^-16 points. Each application identifies the rows its transaction
actually inserted and passes the corresponding positive debit totals by user to
`PlatformWallet.debit`. The connection, commit and reconciliation belong to that application.
Never save an absolute cached balance. Manual adjustments and prepaid purchases share a
per-user reentrant lock. Inference only locks the in-memory balance briefly and never
waits for that lock across database I/O. A settlement transaction
checks the current deployment and holds a shared lock on its run marker until completion.
Startup claims that marker before reading balances. Wallet admission distinguishes
an uncertain operation on one user from loss of Runtime ownership. Applications keep
these diagnostics within the caller's scope and control their own metering pauses. Uncertain commits must be reconciled before
resuming charges. Recovery reads the pinned calendar and current accounts. Opening funds plus signed
adjustments and net invitation receipts less committed application debits give closing funds.

For adjustments and prepaid purchases, `RuntimeDatabase.inTransaction` distinguishes
failures by when they occur. If acquiring the connection or running the SQL fails
before COMMIT, the wallet releases its reservation. Retry with the original request ID.
An acknowledged COMMIT still publishes its result if returning the connection fails.
An ambiguous COMMIT raises `UnconfirmedCommit`. Preserve that exception across the
application transaction boundary. A potentially changed wallet reports
`reconciling=true` and withholds its available balance. Check the original receipt,
verify the sole Runtime owner and reload committed balances on a controlled restart.
Connection loss during COMMIT can also close Runtime admission under the existing
ownership contract. Never regenerate a request ID to resolve an uncertain result.

Every user keeps one wallet. One point represents CNY 1 of service.
V20 preserves the numeric value of all existing Preview balances, receipts and limits.
Applications use each reference price as the point tariff. The wallet processes exact
amounts and never interprets currencies, model Tokens or multipliers.

#### Durable application holds

A stable application and business ID identify one `platform.credit_holds` row.
Admission subtracts pending spend, transient reservations and live holds
from settled points. `reservedPoints` includes `heldPoints`. Never subtract
both fields from the displayed balance. No hold or release writes a day row.
Creation commits alongside the application intent. Confirmation removes the
hold, posts the full amount even when it exceeds the hold and records the
application receipt in one transaction. On replay the application must read
the original receipt and reject conflicting identity or disposition. Only
the owner of an active hold can finish it. The separate account control lock
never spans an upstream call. No database operation holds the inference monitor.
Restart restores settled balances and live holds only. A lost commit reply
keeps the account fenced until recovery from durable facts.
See [video pricing and settlement](../xa-llm/video-api/README.md#video-pricing-and-settlement).

#### Wallet reconciliation

For a committed posting, the Server locks the batch in stable user order and takes
one database wall-clock reading after the last lock. The calendar is fixed at first
activation in the configured Usage zone (default Asia/Shanghai). An admitted
transaction can post before midnight and become visible after midnight. Personal
Key daily limits and service completion reports retain their own date rules.

The account row keeps the cutover balance and its latest activity day. A signed
change increments the account version and the corresponding positive incoming
or outgoing total. On the next active day the same transaction inserts the previous
opening, both gross totals, actual closing and version interval into
`platform.credit_days`. Adjacent records check continuity without changing either
recorded balance. Empty dates carry the preceding close only when both balances
and versions connect. Otherwise the report leaves the gap's balances and gross
flows unknown and includes the wallet in the incomplete filter. No midnight
process is required. The application receives the posting day before committing its receipt.
Rejected corrections, replay, reservations and zero gifts produce no activity.

All three GETs under `/api/v1/credits/reconciliation` require platform management,
`credits.manage` and `credits.view`. Omit both dates for month to date or give
inclusive `from` and `to` (1–62 dates through today). The root returns full totals
and a page of users filtered by optional `userId` and `filter` (all, difference or
incomplete). Append `/{userId}` for daily figures and a separate live balance.
Append `/{userId}/receipts?day=YYYY-MM-DD` to inspect original receipt IDs.
`source=llm` selects posted Messages and Responses, `source=video` selects posted videos
and `source=finished` selects both by completion date. Only Messages have a
derived daily debit projection to compare with raw calls. Videos use original
receipts through `platform.credit_videos`. A cursor is scoped to the caller and selection. Every read uses
a new read-only repeatable-read snapshot. Each posting-day page returns the full
`dayAmounts` for that user and day from the same snapshot, across all sources and
pages. The completion-date view omits this summary. For fixed-offset calendars
`period.fixedSeconds` supplies the signed UTC offset. Replace totals on refresh or pagination.

Compare each account/day before summing the period. Positive and negative
adjustments are separate, transfers contribute equal opposite amounts, and each
application supplies its own confirmed debit evidence. Differences are wallet
minus receipts. An equal shift between two debit sources cannot be proven by
wallet totals. Original application evidence remains available to investigate.
Known Usage gaps, missing evidence, pending recovery and partial history are
independent of differences. When aggregation cannot catch up within the bounded
tail, omit unproved totals and deltas. See [wallet upgrade](../distribution/server/POSTGRESQL.md#wallet-reconciliation-cutover).

#### Batch Checks purchases

For a finite Batch Checks Task, Server stores the operator's approval intent in the
deployment's Redis scope and removes it at Task cleanup. The application
checks its identity and reads the PostgreSQL receipt on replay. A confirmed debit
can continue approval with no further balance mutation. The user ID comes from the Task.
The application revalidates the exact seed count and the Task's unit price in points.
The account reserves that amount only if it fits after all pending model charges.
The application uses the same PostgreSQL transaction for its immutable decision in
`batch_checks.task_charges` and the shared balance delta. Only a confirmed purchase
can proceed to Kernel approval. A single Task can have several rejected attempts
and at most one successful debit. An interrupted approval uses the existing intent
and original receipt. Closing a Task does not refund a purchase. Retention removes
the transient intent and leaves the PostgreSQL receipt intact.

There is no conversion between the retired Redis ledger and the current wallet. For a previous installation
follow the [V12 cutover](../distribution/server/POSTGRESQL.md#batch-checks-cutover).

### Projects and explicit RPC Tasks

- **Dynamic Pool Instances (`/api/v1/pools`, [PoolInstanceDirectory](src/main/java/com/xa/mass/server/pool/PoolInstanceDirectory.java))**:
  - Separates Java-implemented **Pool Types** (`ANY`, `WINDOW`, `TARGET`, `QUALITY`) from declarative **Pool Instances** persisted in PostgreSQL (`platform.pools`, capped at `64` dynamic instances). At startup, `PoolInstanceDirectory` replays `platform.pools` into `MatchingComposition` before `ProjectDirectory` resolves persisted `poolBindings`.
  - `GET /api/v1/pools` (`runtime.view`, zero PostgreSQL/Redis I/O) lists both startup (`deletable: false`) and control-plane (`deletable: true`) Pools plus `supportedTypes`.
  - `POST /api/v1/pools` (admin only, requires writable PostgreSQL) validates Pool/function names (`functionName` defaults to `pool.<poolName>`), verifies every `workerGroupId` exists in `WorkerResourceCatalog`, dry-runs `MatchingComposition.validateDynamicPool`, writes `platform.pools`, and atomically hot-swaps Matching's `CatalogSnapshot` without disturbing existing Pool stock.
  - `DELETE /api/v1/pools/{poolName}` (admin only) rejects startup Pools (`409/18018`). The in-use check covers Project `poolBindings` and the `refill` declarations of non-terminal Task descriptors (`409/18020`). It reads Task descriptors without scanning Item selectors. Successful deletion removes the `platform.pools` row, swaps the Matching snapshot and closes the removed `WorkerCandidatePool` to reclaim its candidate budget. An absent Pool returns `204`. Invalid input returns `400/18017`, and an unconfirmed check or storage failure returns `503/18019`.
- **Bindings.** Host configuration and Scenario Beans share `ProjectDefinition(projectId, poolBindings, targetedBindings, exclusiveInputOwner?)`. Each Project declares at least one binding. A Pool binding names one Pool and either specific Worker Groups or `allPoolGroups: true`. The latter resolves against Matching's configured Groups for that Pool and fails if there are none. A Targeted binding names Groups and optionally restricts their enabled **non-pool** functions, such as `workerId` or `worker.phone`. These Items still use Kernel scheduling and leases. The Project view exposes both bindings and the derived Group union.
- **Startup and persistence.** Restore dynamic Pools before binding Projects. The platform records completion of initial host Project bootstrap, including an intentionally empty directory. Scenario-owned definitions remain application declarations.
- **Management.** An administrator with writable control-plane PostgreSQL can create a Project with `POST /api/v1/projects` and replace its Pool and Targeted bindings with `PUT /api/v1/projects/{projectId}`. These APIs manage control-plane Projects without an exclusive input owner. Module Beans remain under their Scenario's authority. An exclusive Scenario can call `replaceProjectBindings` in-process after verifying its live dependencies.
- **Deletion.** During maintenance, quiesce new grants and Task creation for the target Project, revoke explicit user grants and let retention clear its Redis Task directory. `DELETE /api/v1/projects/{projectId}` checks those two references before deleting an editable Project. It returns `204` if the ID is already absent. Archived finite Tasks retain their original Project and owner in the PostgreSQL history schema.
- **Effects of an edit.** Admissions read the current snapshot. Raw Task creation and RPC preparation verify Group registration and the allowed supply. Subsequent finite appends/imports and RPC calls authorize each Item selector against the current bindings, including on existing Tasks. Editing the Project leaves saved Task descriptors, accepted Items and RPC channels in place. User Project grants and Task ownership are checked independently. `/projects/{projectId}/worker-groups` returns only the Matching Pools and functions authorized for that Project.
- **`TaskRpcPreparationService`**:
  - External `POST /api/v1/tasks/rpc` (`ensureRawChannel`, administrator-only) enforces single-Pool homogeneity (all `refill` entries must share one `poolName` → `poolKey = "pool:<poolName>"`, or `[]` → `poolKey = "none"`; mixed-pool `refill` is rejected with `400`), checks Project Pool authorization (`requirePool`) for pooled channels or Targeted scheduling authorization (`requireTargetedAccess`) for empty `refill: []` channels, reserves one active Redis slot `(projectId, ownerUserId, workerGroupId, poolKey)` in `TaskRpcChannelRegistry` (`xa_mass:<scope>:server:rpc-channel:<sha256>`), mints `rpc-<32-hex>`, and creates & approves a `PARK_WHEN_IDLE` Task (priority `0`, `maxRetryTimes=3`). Explicit `refill` (max 100, `[]` = empty, `null` = invalid) is normalized by Matching and replaces host Group defaults; omission resolves `xa.mass.task-rpc.refill-by-worker-group`. Identical normalized config returns the existing `taskId`; conflicting config on the same 4-tuple slot is rejected with `400/12006`.
  - At Item Call admission (`TaskCallSubmissionService`), Server enforces zero-Redis-I/O Project authorization (`requirePool` for pooled selectors, `requireTargetedFunction` for non-pool selectors) plus supply-consumption consistency against `descriptor.refill()` and `WorkerMatchingCatalog.capabilities(groupId)` / `targetPoolMeta(poolName)`: cross-Pool queries are rejected with `400`; empty-`refill` channels accept only authorized non-pool selectors (e.g. `workerId`); restricted `TargetPool` channels unconditionally forbid `workerId` bypass and require each Item's normalized query dimensions to be covered by at least one `RefillTarget` on the channel (`{}` covers all valid dimensions, otherwise every constrained dimension in a refill entry must be present in the query with subset values). Non-TargetPool channels (e.g. `any`) allow `workerId` targeted queries only when the Project also authorizes `workerId` under `targetedBindings` on that Group.
  - The Registry generates an in-memory candidate ID and slot key before reservation. Server constructs the complete Descriptor, including stamped attribution and channel metadata, before the first persistent slot write; invalid input cannot reserve an unreachable channel. The single-active slot is a raw management policy, not a Kernel/Group invariant, cumulative resource quota or Scenario channel identity.
  - In-process Project Scenarios (such as Chat) use JVM-only `prepareServiceChannel(serviceCaller, inputOwner, taskId, request)` requiring `caller.isService()`.
  - Serializes per Task via `OperationGuard.taskMutation`. Separate Owner commits: slot reservation → Kernel creation → Server directory confirmation → Kernel approval (subject to the 100 `RUNNING`+parked soft limit, which can leave a re-preparable `PRE_REVIEW` Task). Only confirmed approval returns `200 {taskId}`; `503` retains the reserved slot for explicit retry.
  - A matching current raw slot can resume Kernel creation when the Descriptor is missing, the Project directory has no member, and Score is absent or `PRE_REVIEW`. Other Score bands, an existing directory member or an uncertain read remain unavailable. Service channels need their own confirmed PREPARING reservation for Score-only recovery. Existing Descriptors still require stored ownership and complete configuration equality before directory confirmation and approval.

### Rotating service Tasks

[ServiceTaskRotation](src/main/java/com/xa/mass/server/task/call/ServiceTaskRotation.java)
binds at most one in-process service per Project and Worker Group on one active Runtime.
The original bind retains its Project-wide storage coordinate. Additional
groups use bindGroup with independent registrations. Each service has a
distinct logical name. A reserved service Group rejects other Project bindings
and public Direct Calls. Its service-owned Task input and results are private
to the application.
It verifies the service caller, Project and input owner, Group, normalized
refill and channel declaration. The Project service has no user attribution.
The ordinary raw RPC slot and public approval/close rules remain unchanged.

The Server owns one HASH under `xa_mass:<scope>:server:rpc-service:<digest>`
per registration. The original service uses Project and input owner as before.
Additional registrations qualify the owner coordinate with the Worker Group.
The stored Task attribution remains the original Project. A fingerprint binds the logical
channel, Project and fixed Task declaration. The record holds a revision,
current Task ID, other Task ID and phase. A conditional write compares all
previous fields. Reserve a fresh physical ID in PREPARING before creation.
Approve and check it before publishing the replacement. RETIRING keeps the
previous ID through the entire purge. SINGLE keeps only the serving ID.
Read back uncertain writes. Never retry a business submission during recovery.
An absent first registration can adopt the exact configured legacy identity.

The local intake lock couples selection with a per-Task use count spanning
submission, the receipt and final consumer output. Provisioning and retirement
are serialized outside this lock. Only the recorded other Task with zero uses
can reach the [Kernel retirement operation](../kernel_jvm/doc/score/task-score-band-scheduling.md#terminal-retention-observation).
Confirm idle park, valid service ownership and no ACTIVE Item. An ordinary
close or a delay alone cannot establish these conditions. The gate removes
the immutable submission cache entry and calls the same closed RPC maintenance
under the existing Task operation guard after the configured grace. This
targeted work is authorized by the service registration independently of
the global scheduled sweep. It writes no PostgreSQL history. Confirm absence of
the descriptor, Score and directory member before releasing the other slot,
including after an interrupted PURGING operation. Keep the surviving record
when rotation is turned off. See [XA LLM deployment](../xa-llm/deployment/README.md#inference-task-rotation).

### Task attribution and directory

- `TaskUserId` strips whitespace and requires `^[1-9a-z][0-9a-z]{3,8}$` (uppercase, leading zero and other lengths are rejected, not aliased).
- Server stamps immutable `userId`, `server.projectId`, `server.inputOwner` and `server.createdAtMillis` on first external creation; stored metadata is authoritative (known-ID Project detail reads validate descriptor attribution without requiring or writing the directory).
- `TaskDirectory` opens/closes its own connection from the shared `RedisClient` and owns one ZSET per Project: `xa_mass:<scope>:server:task-directory:<Base64URL(projectId)>`, member = `taskId`, score = `Base36(userId) * 64` (max `6,499,837,226,778,560`, exact in IEEE 754 double; `0` when unattributed; low 6 bits reserved zero). No status/count/result copies, per-user keys or TTLs exist; terminal Tasks retain membership until retention purge.
- Creation confirms stored descriptor + Score before calling a single-key Lua script that registers a missing member and rejects score mismatch as corruption (`503` with known `taskId`).
- `POST /api/v1/tasks/{taskId}/directory:ensure` idempotently confirms missing index membership under `OperationGuard.taskMutation` (`applied | unchanged`) using saved truth only.
- `GET /api/v1/projects/{projectId}/tasks?limit=...&userId=...` selects `1..1000` (+1 for `truncated`) in ascending score/member order (or `[u*64, u*64+63]`), loads projections in batches of 100, and sorts by `createdAtMillis DESC, taskId ASC`. Missing projections stay null; personal queries omit unverified ownership; descriptor/index disagreement fails rather than repairs. `GET` never repairs.

### Task Admission

- Finite creation generates `task-{UUID}` (default priority `50`, retry budget `3`). Optional `refill` defaults to `[]` (`null` invalid); Matching normalizes and MAX-merges equal Group/Pool targets before immutable Kernel write.
- Supply watermarks are shared hints, not private quotas; finite Task Item queries name Matching functions independently (see [Matching Owner](../worker_matching_jvm/README.md#item-queries-and-pool-maintenance)), while raw RPC channels additionally enforce single-Pool and restricted `TargetPool` refill coverage at call admission. Neither raw finite Tasks nor raw RPC channels restrict Items within a Task to a single `eventCode`. Raw RPC Tasks expose admin-only `POST /api/v1/tasks/{taskId}/close` (never public approve/append); Scenario-owned RPC Tasks cannot be closed over HTTP.
- Server stamps Item creation/expiry and normalizes each Item's `WorkerQuery` against the Task's Group without consuming candidates or triggering refill; missing/invalid selectors reject that finite Item (see [TaskDataService](src/main/java/com/xa/mass/server/task/TaskDataService.java) and [TaskCallSubmissionService](src/main/java/com/xa/mass/server/task/call/TaskCallSubmissionService.java)).

### Request-correlated creation and finite import

- `TaskCreationService.createForRequest` (shared by HTTP and Scenarios) requires business `requestId` (1..128 chars, distinct from `X-Request-Id`) and atomically reserves a generated `taskId` under `xa_mass:<scope>:server:task-creation:<SHA256(projectId, caller.identityKey, requestId)>` storing `{taskId, fingerprint, inputOwner}` (`server.creationKey` links back). External identity keys are `user:<normalized-id>` (role excluded); internal service keys are `service:<project>`, so different callers never collide on `requestId`.
- Matching inputs return the same Task across restarts and can resume incomplete `PRE_REVIEW` creation; mismatched inputs conflict. Final purge conditionally removes the key by old `taskId`.
- Finite approval compares actual Item count against `{expectedItemCount}` under `OperationGuard.taskMutation` (`400/12009` on mismatch; already-approved returns `unchanged`; terminal never reopens).
- `OperationGuard.taskMutation` serializes instance-local file import, append, approve, close, export generation and retention per Task (reentrant on owning thread; concurrent thread conflicts; no distributed lock).
- `TaskDataService.importFiniteTaskItems` admits up to 100 Items to a `PRE_REVIEW` Task, skips identical complete identities without rewriting them, rejects content conflicts, and on re-import uses the stored Item to initialize a missing Score (a Score without Item data is unavailable, never reconstructed).
- `GET /api/v1/tasks/{taskId}/results:preview` returns up to 100 bounded entries (`messageId`, nullable `item`, `result`) plus `truncated`. `TaskResultsExportService` streams sequential Runtime Results/Inputs for common NDJSON and Scenario CSV export; Scenarios never access Redis or PostgreSQL directly.

### Finite Task retention

- Server owns finite Task archival to the PostgreSQL history schema and retention policy; Kernel owns the `OPEN -> FROZEN -> RELEASED -> PURGING` fences. `freeze`/`release` remain strictly `CLOSE_WHEN_IDLE`-only; `begin`/`purge`/`finish` also reclaim closed `TERMINAL` `PARK_WHEN_IDLE` Tasks via purge-only Redis cleanup (zero PostgreSQL rows written) after `xa.mass.task-retention.grace` (default `1h`) or immediately via admin `POST /api/v1/tasks/{taskId}/retention:run` (active RPC Tasks are rejected with `400/12009`).
- `xa.mass.task-retention` defaults: `grace=1h`, `retention=7d`, `history-retention=30d`, `interval=1h` (`0 <= grace < retention <= history-retention`, positive interval). All deadlines count from first termination (never renewed by reads/retries); one maintenance instance runs per scope.
- **Archival (after `grace`)**: freeze in Kernel → traverse Item and Result HASHes (`HSCAN COUNT` is a hint; SQL uniqueness catches duplicates) and batch-read Item states (≤100) → write pending PostgreSQL rows (invisible until published; Task counts come from Owner, not row counts) → short PostgreSQL publish transaction after confirming unchanged `FROZEN` phase → release Redis payloads (`RELEASED`). Retries reuse the scope/Task/freeze-derived `historyId` and compare content; SQL transactions never span Redis reads.
- **Runtime purge (at `retention`)**: if still within `history-retention`, complete publication is required first (failure defers that Task without blocking others); then purge Redis payloads/Scores, `TaskDirectory` membership, `TaskCreditStartStore`, conditional creation correlation, descriptor and terminal Score. At `history-retention`, missing history is no longer backfilled and expired PostgreSQL rows (published or pending, across all scopes in the DB) are hidden immediately and deleted in bounded batches with no Redis scan.
- `POST /api/v1/tasks/{taskId}/retention:run` enforces admin permission (`tasks.retention.manage`): finite Tasks obey configured age checks (cannot force early deletion); closed `TERMINAL` `PARK_WHEN_IDLE` Tasks perform immediate purge-only Redis cleanup (zero PostgreSQL rows; active RPC Tasks are rejected with `400/12009`). After `RELEASED`, Runtime payload/preview/export reads return `400/12014`; during `PURGING`, `400/12015`. Runtime queries never fall back to PostgreSQL.

### RPC terminal Item retention

- Opt-in branch on the retention executor (`xa.mass.task-retention`: `rpc-item-retention-enabled=false`, `rpc-input-retention=1h`, `rpc-terminal-retention=24h`; requires parent retention enabled and `0 < input < terminal`) for active parked RPC Tasks; closed `TERMINAL` RPC Tasks are reclaimed as whole Tasks by the retention purge-only branch above.
- Applies only to parked `OPEN`/`PARK` raw-input RPC Tasks with valid Server attribution (business owners skipped). Based on the 100ms Score time coordinate in terminal tags `2..9` (a higher tag may carry an earlier time, so this is not a guarantee from first completion or last Redis write), the `24h` stage runs **before** `1h` input-only release and can reclaim Score-only identities without input; `ACTIVE` tag 1 is never reclaimed.
- Bounded pass budget: `120s`, `2,000,000` visited Item rows, `1,000` Task candidates with process-local cursors (no global Redis scan or whole-Task lock; continuously busy Tasks without parked windows have no reclamation SLO). Reclaimed Score ends same-ID dedup; late Result writes cannot recreate a missing Score and still release their Worker lease. Disabling the feature stops sweeps while preserving those writer guards.

### Finite Task history API

- `/api/v1/storage/tasks` is a read-only current-scope PostgreSQL history API (`limit` default 20, max 100; filters: `projectId`, `userId`, `taskId`; ordered by `terminated_at DESC, history_id DESC`). `projectId` and ownership predicates apply before `LIMIT`; `TaskCaller` checks apply to saved descriptors (unfiltered listing and unattributed Tasks are admin-only).
- Sub-routes: `/{historyId}` (snapshot + counts), `/items` (cursor uses DB-owned per-history ordinal to avoid URL-length limits on opaque `messageId`s), `/results` (preview ≤100), `POST /results:export` (all successful raw Results as NDJSON). Errors: `400` missing/invalid, `403` denied, `503` storage failure. Scenario Storage endpoints ([Batch Checks](../scenarios/batch-checks-jvm/README.md), [Messages](../scenarios/message-campaigns-jvm/README.md)) reuse pure interpretation over saved raw rows.
- Task history retains the serialized representation. Each export or paged read uses one read-only repeatable-read transaction so concurrent expiry cannot separate authorization from the content read. Export fetches 100 records at a time.

### Managed Task Call

- An in-process consumer uses `TaskRpcCallService.submitObservedItem` for one fresh
  Item. Its admission callback installs a closeable handle in an independently
  bounded application slot after Task, input and selector checks and before Kernel
  submission. Only confirmed submit-only calls activate a probe. Closing sooner
  prevents activation. Retain the original message ID on uncertain submission.
- Each registered Item shares the ordinary due queue, write notices and per-Task
  Result take. HTTP waiter and pending limits count only HTTP waiters. The probe
  captures the exact local recipient before taking. Close before that point excludes
  its request. A close during Redis I/O drops local delivery without blocking on
  Redis or passing the value to a replacement. An uncertain take or shutdown
  completes a live local recipient with `not_observed` once. Ordinary HTTP
  waiters keep their own observation retry. The receiver may only hand off the
  small result and signal a reader. Business parsing, writes and cleanup run outside
  the probe. See the [short SSE Scenario](../scenarios/short-sse-jvm/README.md).
- `TaskCallSubmissionService` caches immutable Task descriptors (bounded, reset at capacity; missing Tasks are not cached) and uses a per-Task group commit: an idle call submits immediately; concurrent arrivals queue and batch up to 100 Items in arrival order without splitting a call, starting a **new batch before any call that repeats an earlier call's `messageId`** so repeated IDs preserve sequential semantics. One batch performs one Kernel submit + immediate Result take **only** for callers requesting observation (submit-only IDs are never consumed by another call in the batch); whole-batch failure fails every call in the batch as if submitted alone.
- Consuming probe threads wake immediately on Pacer's best-effort `ResultObservation` (after TASK success or Dispatch-terminal failure; fallback probe intervals `50/100/250ms`). Before each Redis take, the Registry captures active waiters and acquires their fair completion gates in registration order outside its monitor: timeout first leaves the Result in Redis for a later consumer; take first delivers obtained entries before timeout marks the remainder `not_observed`. An in-flight take may delay that waiter's timeout callback until Redis returns/fails, while unrelated admissions/wakeups/timeouts never block on it; no new take starts for an already-expired waiter.
- Accepted submission returns `200` with per-ID `succeeded | failed | not_observed` (timeout, observation saturation or shutdown mark only unresolved IDs `not_observed`, never `429`). A Dispatch-terminal failure completes its waiter without a payload; duplicate `messageId`s within one request use the latest Item and return one entry; empty takes never retract prior content. Call remains at-least-once: if submission returns `503`, retain original `messageId`s and check `results:take`.

### Built-in Adapter

A trusted Java application can declare [BuiltInWorkers](src/main/java/com/xa/mass/server/delivery/adapter/builtin/BuiltInWorkers.java)
as Spring beans in a Server JVM. Keep the Group, Event, Project, Matching functions,
Pool, refill and caller checks used for remote Workers. One Group can supply the
same Pool through both Netty and the built-in Adapter. Selection is by capability.
Pacer publishes the decided Command to the bound Endpoint's existing mailbox.

```java
@Bean BuiltInWorkers echoWorkers() {
    return BuiltInWorkers.of("echo", "mixed-workers", 16,
            ordinal -> Map.of("capability", Jsons.toJson(List.of("A"))),
            WorkerEventDefinition.extension("echo", WorkerEventParameterResolvers.string(),
                    input -> input));
}
```

Declare `extension.worker.echo` in the Group. For streaming, declare a
`WorkerStreamDefinition` with `BuiltInWorkers.streaming` and import the
[streaming RPC assembly](#local-streaming-rpc). A private Group stays dedicated
to its stream event across both Adapters. See the compiled [mixed example](src/test/java/com/xa/mass/server/integration/BuiltInAdapterRuntimeBoundaryTest.java)
and [local-only example](src/test/java/com/xa/mass/server/integration/BuiltInLocalRuntimeBoundaryTest.java).

- Each declaration has a unique stable name, a positive count, a non-sensitive
  Properties function and thread-safe shared Handlers. Keep the name and Group
  stable across restarts. One-based ordinals supply a reserved registration key
  in the existing Group identity store. Never reuse external client keys.
  Registration batches of up to 100 keep existing Binding, PAUSE and lease rules.
  An incompatible Binding fails startup. Partial registration can leave reusable
  identities. Local routes and full Properties precede readiness evidence.
- `system-builtin` is an internal Endpoint Manager ID. It has no public URI,
  listener, Prepare transport, Direct Call target or remote Adapter batch access.
  Network observation returns `unknown`. Serviceability uses its existing route
  transitions and probes for installed Handler availability. Inspect Binding,
  scheduling and actual task receipts separately.
  Only the KERNEL connection snapshot reaches the built-in Probe. It shares
  [Adapter input checks and evidence](../transport/EVENTS.md) with Netty.
  An installed current binding answers CONNECTED, an absent one UNKNOWN.
  Only observed transitions generate availability reports.
- One reader consumes Worker Commands and Serviceability probes using the
  existing delivery service with bounded idle backoff. Dispatch by Worker ID
  to the shared dispatcher or stream definition. Each call runs on a virtual
  thread. The Adapter cannot select another Worker, retry business work, or
  release a Worker. Report loss leaves recovery to the existing lease.
- A removed ordinal can still receive a TASK if shutdown evidence was lost.
  A missing route never receives a replay on later installation. The reader keeps
  only the Worker ID, opaque forward and deadline until actual expiry, then
  offers the [two delivery reports](../transport/EVENTS.md) in independent
  TASK and KERNEL batches. The existing Serviceability policy can move a
  stale Worker to recovery. Neither a disconnect nor a Handler failure is
  inferred. Busy routes, uncertain sends and stream rejections stay separate.
  The reader defers at most 100 entries and allows another 100 already due
  from a read. Overflow, shutdown and failed publication can lose evidence.
  This correction requires a running reader and a Command reaching it.
- Only a non-private streaming route returning `PASS` continues ordinary
  dispatch. An unsupported event gets the standard `3302` failure on the
  original Worker and forward. `SENT`, `REJECTED` and private routes never
  fall through to ordinary dispatch.
- Shutdown stops admission, requests stream cancellation and gives the Handler
  executor five seconds to drain before interruption. Late output is rejected.
  An unclean shutdown blocks same-JVM reuse of the affected identities until
  the old executor terminates. Uncooperative code may require process restart.
  Handlers share Runtime memory and failure exposure. Use remote Workers for
  isolation. Existing Bindings and registered identities survive removal.
- An optional [BuiltInWorkerHost](src/main/java/com/xa/mass/server/delivery/adapter/builtin/BuiltInWorkerHost.java)
  can install and withdraw named streaming declarations for the configured
  Group and Event. Installation shares the batch path above. The first install
  starts the reader. Prior declarations also start it to observe late delivery.
  A failed installation closes partial routes and releases their local resources.
  A successful idle-only withdrawal checks local occupancy and stops intake
  under the same per-installation lock. A busy conflict leaves admission open.
  Explicit withdrawal stops new TASK intake and reports unavailable routes.
  Existing DATA, abort and terminal paths remain bound through the last
  executor callback. Release follows drain, including the terminal send after
  WorkerStreams clears its active slot. Handler code and I/O stay outside
  the admission lock. No automatic PAUSE, resume, new claim or replacement selection.
  Reinstalling a known declaration sets a local monotonic lower bound on
  stream admission. Server rejects earlier Sessions before transferring private
  input, including Sessions created during withdrawal. New declarations,
  static routes and remote connections keep normal binding semantics.
- With neither a declaration nor a Host the built-in reader and executors are absent. Existing Runtime profiles keep
  their remote supply. No additional Worker SDK process or plugin loader is required.

### Local streaming RPC

A prepared RPC Task can deliver zero or more ordered UTF-8 fragments for a single
Item. The ordinary consuming Result is the final [execution receipt](../transport/worker-delivery-contract/README.md#streaming-task).
Each fragment lives only in memory. The application decides what constitutes a
complete business response and when it has finished writing it.

Import [TaskRpcStreamConfiguration](src/main/java/com/xa/mass/server/task/call/TaskRpcStreamConfiguration.java)
with one fixed `TaskRpcStreamService.Definition` in the application assembly.
Private stream definitions may supply a route qualification policy. A full observation
on the verified route can contribute one reserved Worker property to Matching.
A patch or disconnect clears local authority. The input guard checks that same
route generation before encoding and again before send. On mismatch release
the input, signal failed delivery and never fall through to ordinary execution.
The application owns qualification semantics. Server keeps correlation and
the Adapter owns physical delivery.

Declare the extension event, verified Worker Group, private delivery requirement,
active call limit (1–4,096), binding wait and optional overall limit. Supply
a local WebSocket Adapter with a [Java streaming Worker](../transport/java-worker/README.md#streaming-worker),
a matching [built-in declaration](#built-in-adapter), or both.
Without the import there is no streaming route or deadline scan. The declaration
does not register a Group, grant Project access or prepare a Task.

1. Prepare or reuse the authorized RPC channel. Give each call a fresh Item
   message ID and call UUID. The Item carries its normal selector, priority and
   TTL. Server supplies the reserved `streamId`. The execution caller and input
   owner authorize submission. The authenticated consuming caller owns cancellation.
2. [TaskRpcStreamService](src/main/java/com/xa/mass/server/task/call/TaskRpcStreamService.java)
   uses the [managed submission](#managed-task-call) above. Admission installs
   the local binding before dispatch. Its ID callback may run before submission
   confirmation. Reconcile an uncertain outcome by that ID without replay.
   Duplicate live call IDs conflict (12016), exhausted reservations reject (12017).
3. Use try-with-resources around both `execution.consume((sequence, text) -> ...)`
   and application finalization. The callback runs serially on the calling thread.
   Normal return accepts that fragment and releases its charge. An exception
   cancels unfinished work and propagates. One consumer may call `consume` once.
   Its return requires the exact Worker, sequence, byte count and digest to agree
   with the observed Result. Failure or an uncertain take cannot produce success.
4. `cancel()` stops delivery. A separate authorized endpoint may use
   `cancel(callId, caller)`. Closing an unfinished execution requests cancellation.
   Closing after completion only releases the reservation. A blocked callback
   retains its slot and bytes until it unwinds. The original verified route alone
   accepts an exit report after cancellation. Lost exit evidence leaves recovery
   to the execution lease. Consumer exit never releases a Worker directly.

Local DATA delivery and private receipt checks may wait for the same Server
ingress lock as the consumer. [Worker output](../transport/worker-core/README.md#streaming-execution)
and [route attempts](src/main/java/com/xa/mass/server/task/call/StreamRoutes.java)
use separate reentrant locks so these waits can release a Java 21 virtual
thread's carrier. Each attempt serializes start, success, cancellation and
disconnect. Accepting a verified success and detaching its consumer happen
together. Cancellation and disconnect detach once before sending the control
or notifying the Session. Session cleanup calls the route after releasing
the ingress lock.

The binding wait starts at submission preparation. After binding, use the remaining
Command lifetime capped by any overall limit measured from the same start.
Neither limit changes Item TTL or the execution lease. A single 25 ms scan checks
active deadlines. Disconnect checks the bounded active routes. The per-fragment
limit is 32 KiB, with 64 bytes of additional queue charge, 64 KiB per call and
a default of 256 KiB across calls, including in-progress callbacks. A streaming
Definition may set its aggregate queue budget from 256 KiB to 8 MiB. The
budget limits the sum of charged UTF-8 frame bytes and entry charges, with
no preallocated per-session buffers. It changes neither the per-call bound
nor Worker delivery. Overflow ends the affected call and returns its charges
as the writer unwinds.
Applications must also bound their own storage. The consumer acknowledgment is local.

The [Short SSE consumer](../scenarios/short-sse-jvm/README.md) uses durable,
non-sensitive fields. A well-formed Result may precede local delivery of its tail.
The reader waits for the exact prefix. For [private delivery](../xa-llm/README.md#data-path-and-execution),
require an empty Item payload and a dedicated Group. Supply ephemeral fields
and a non-blocking release action at admission. Only the verified Command copy
gets those fields once. A rejected or abandoned handoff releases them too.
Before persistent admission Server checks the original route, canonical
data-free receipt and digest against received data. A failure carries only
`null` and code `3303`. Uncorrelated results from the private Group are dropped.
No application input, fragments or trace belong in a Result.

Server binds the [Group execution lease map](../kernel_pacer_jvm/doc/application-assembly.md#production-configuration)
without interpreting model names or lane policy.

### RPC Result consumption and idle reclamation

- `POST /api/v1/tasks/{taskId}/results:take` atomically consumes 1..1000 `messageId`s from a raw RPC Task; `results:load` stays non-consuming.
- `xa.mass.task-rpc.result-idle-ttl` (default `7d`) is refreshed only by actual RPC Result writes and expires the whole Result HASH when idle (not a per-field TTL or Item/Task cleanup).
- A committed `take` may precede response loss; `not_observed` does not distinguish pending, consumed or expired. No ACK, replay or automatic resubmission exists.

### Result and Item State Observation

- `items:call`, `results:take` and `results:load` deduplicate IDs; failed entries carry no Worker payload/reason; late success may supersede an earlier failure. Result reads and `items:states` (decoded Score: `active`=tag 1, `terminal`=tags 2..9) are independent read-time views—Server never reconciles them.
- During `OPEN`, retained Items accept valid later observations after Task completion/closure until the finite retention freeze fence.
- Finite NDJSON export streams deduplicated successful `{messageId, opaqueResultPayload}` lines through a per-Task overlap guard (`400/12009` on concurrent generation; released after temp-file generation so response transfers may overlap) using temporary files deleted on stream close.

### Later Task Outcomes

- A Handler may retain `WorkerOutcomeReporter` after returning its execution Result (execution still finishes and releases its Worker lease immediately).
- `platform.worker.task-outcome.observed` (`WORKER -> TASK`) carries original opaque `forward` and `{tag (6..9), observedAtMillis, opaqueResultPayload?}` (extra fields rejected; Kernel verifies correlated Worker identity).
- The [Result Owner](../kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md#execution-and-observation-calls) advances Score before optional content, orders content by `(tag, observedAtMillis)`, retains content at equal timestamps, and never erases content on state-only updates. `items:call` waits only for the first observed Result and never blocks on later outcome tags.

### Task-backed Messages reads

- Scenarios call Server application services directly (`TaskCreationService`, `TaskLifecycleService`, `ProjectTaskQueryService`, `TaskDataService`, `TaskRpcCallService`, `TaskRpcStreamService`) using standard DTOs. Controllers, Redis providers and Pacer policy stay outside application consumption.
- Scenarios own no HTTP waiters, Direct Call registries or Redis clients; business tag interpretation, pricing, local caches and CSV projections stay in their respective Owners ([Messages](../scenarios/message-campaigns-jvm/README.md), [Batch Checks](../scenarios/batch-checks-jvm/README.md)).

## Worker Preparation and Properties

### WorkerGroup And Worker Preparation

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| WorkerGroup directory | Admin caller; numeric cursor, `limit=1..100` | Scan Group HASH pages with startup references, Project and dynamic Pool bindings, and O(log N) Kernel state counts | Corrupt rows counted in `unreadableCount`; Owner failure `503` | [WorkerGroupManagementService](src/main/java/com/xa/mass/server/worker/group/WorkerGroupManagementService.java) |
| WorkerGroup register | Admin caller; create-only `attributes` and `eventCodes` | Create declaration (`already_registered` if identical) | Different declaration `400/15006` | [WorkerGroupRegistrationService](src/main/java/com/xa/mass/server/worker/group/WorkerGroupRegistrationService.java) |
| WorkerGroup metadata update | Admin caller; existing Group in Runtime | Replace `attributes` and `eventCodes` in Catalog (never alters Worker Handlers); startup seed skips existing Runtime descriptors on restart | Missing Group `400/15001` | [WorkerGroupManagementService](src/main/java/com/xa/mass/server/worker/group/WorkerGroupManagementService.java) |
| WorkerGroup safe delete | Admin caller, `deletableByConfig == true`, zero non-terminal/parked Tasks and zero active Workers (`activeHot + pausedActive + recovery == 0`) | Remove Catalog entry → drain offline Bindings before Scores → unlink Identity & cooldowns → purge Matching (PostgreSQL history untouched) | A startup reference, Project binding or dynamic Pool binding (`pool:<name>`) blocks deletion with `409/18016`. Active Tasks/Workers return `400/15009`. A missing or partially removed Group continues idempotent cleanup and returns `deleted`. `removedWorkers` counts only this request. | [WorkerGroupManagementService](src/main/java/com/xa/mass/server/worker/group/WorkerGroupManagementService.java) |
| Offline Worker delete | Admin caller; Binding absent or in requested Group; Score inactive (`COLD` or offline `PAUSED`) or absent | Remove Score atomically first → remove Binding, cooldown and Matching state (retains Identity mapping for deterministic reconnect UUID) | Active Worker `400/15009`; Binding in another Group `400/15008`; missing Worker continues exact-coordinate cleanup and returns `deleted` | [WorkerGroupManagementService](src/main/java/com/xa/mass/server/worker/group/WorkerGroupManagementService.java) |
| Prepare / Prepare batch | Existing Group; valid identity coordinates; one kind & transport per batch | Resolve Identity HASH → Kernel Binding → absent `COLD` Score | Only complete ordered response is `200`; completed stages survive failure | [WorkerPreparationService](src/main/java/com/xa/mass/server/worker/preparation/WorkerPreparationService.java) |

Group/Worker deletion is quiescent administrative maintenance: stop the target
controller and automatic reconnect/Prepare first, with no in-flight registration
or Task creation/approval for that Group. The active-state guards prevent observed
unsafe deletion; Catalog removal is not a cross-owner admission lock. Retry the
same DELETE coordinates after partial failure, including when Catalog/Binding and
Score are already absent. No deletion receipt or global orphan discovery is used;
concurrent re-registration is outside this maintenance contract.

- Group `attributes`/`eventCodes` are directory metadata, not Matching facts or per-Worker Handler proof.
- `workerKind` defaults to `CLIENT_KEY` (requires nonblank `clientWorkerKey`); `SCENARIO_LAB` derives its key from string `labInventoryKey + labInventoryLine` (`1..100`; rejects numeric line and `clientWorkerKey`). Both kinds share one Group identity HASH via typed non-aliasing fields. Batch shape and all coordinates are validated before any side effect, followed by one Group read and default Endpoint resolution (command budget: WebSocket Prepare = 4 identity/Binding + 1 Group-local cooldown read; Polling/Socket = 4; Catalog register = 2).
- Existing same-Group Binding wins over a changed default Endpoint; Prepare only initializes absent `COLD` Scores and never overwrites active leases, PAUSE, Platform Properties or Matching facts. Non-identity fields in `workerProperties` are never persisted as Matching facts; transparent reconnect reuses in-memory identity/Endpoint without re-preparing.
- Responses tag each entry `status=prepared` (`workerId`, `transport`, `endpoint`) or `status=cooldown` (`workerId`, `cooldownUntilMillis`, no endpoint); admission Redis errors return `503`. Identity/Binding resolution is independent of cooldown admission, so denial/failure does not promise zero registration writes. See [Worker Owner](../kernel_jvm/doc/runtime-redis/worker-runtime-redis-shape.md) and [Matching](../worker_matching_jvm/README.md#item-queries-and-pool-maintenance).

### External Worker Providers

An administrator grants individual WorkerGroups to a Supplier independently of Project grants.
The account needs `workers.provide` and has no business Projects. The Server persists one row per assignment in
`platform.user_worker_groups` and publishes the new directory snapshot after commit.
The deployment explicitly names supply Groups with
`xa.mass.worker-provider.group-ids`. A single legacy `group-id` is accepted.
Conflicting declarations fail startup. Provider Prepare checks the requested Group against both the deployment and the user's
assignment before allocating an identity, including for a whole batch. Each Group’s
single and batch Prepare endpoints accept Provider Bearer, `CLIENT_KEY` and
`WEBSOCKET`. The supplied credential resolves the user for the whole request.
For each client registration key the Server writes a namespaced mapping and
`owner:<workerId>` in the same Group identity HASH and Lua operation. Repeating
Prepare after an unconfirmed binding reuses that user's ID. Another Provider may
use the same client key. The [Worker Preview](#runtime-views-and-scheduling-control)
reads this registration independently of the current Access Key, supply
privilege, connection and Worker-reported properties. Removing an offline Worker preserves its identity;
deleting the Group removes all its identity fields.

On physical upgrade the trusted gateway authenticates the account key via
`GET /api/v1/worker-provider/session`. The Server compares the authenticated
user with the registered owner in its existing batch read and checks the
WorkerGroup, Endpoint Binding and cooldown. The supplier still needs `workers.provide` and an active login. Group grants
control new Prepare calls only. A valid key from another account cannot claim the ID.
Removing a grant stops subsequent single and batch Prepare requests, including
a process restart that prepares again. It does not revoke a registered identity,
disconnect routes or suspend authorized XA LLM channels. Existing Workers with
the owner's valid credential may reconnect and receive work. Clearing the key
blocks new authenticated connections. Existing connections keep their lifecycle.

### Worker connection cooldown

- Admin-only `GET/PUT /api/v1/worker-groups/{groupId}/workers/{workerId}/connection-control` manages WebSocket admission cooldown independently of scheduling `PAUSE` and Matching Pools. Only known WebSocket Workers bound to a running Adapter managed by this Runtime can be changed (Polling/Socket targets are rejected before mutation).
- Stored in `xa_mass:<scope>:server:worker-connection-control:<groupId>` (one current CAS-protected record per Worker with request ID, expected/committed revisions, absolute deadline or release, reason, actor, time). Same-request retries preserve the original deadline (even after expiry); release retains a revision to fence late old writes. Expiry does not itself reconnect/resume work, and releasing cooldown does not clear `PAUSE`.
- `PUT` serializes per Worker locally, validates bound running Adapter, persists the decision, then revokes route, pending verification and cached admission, and requests physical close outside the route lock (`409` conflict; `503` requires retaining the original request to reconcile/retry; only the latest receipt can reconcile a lost response).
- Every physical WebSocket admission rechecks Server (pending-channel identity fences late verification so old close callbacks cannot remove a resumed connection; Redis outage fails transiently as unavailable, never synthetic cooldown). Busy Workers disconnect immediately; running Handlers finish independently without cancelling side effects. Cooldown notifications are best-effort.

### Runtime Worker Properties Admission

During a channel upgrade, [WorkerPropertyQuery](src/main/java/com/xa/mass/server/worker/resource/WorkerPropertyQuery.java)
asks each Adapter for connected Workers matching the raw declared identity.
It checks the returned IDs against the Server-qualified facts before reporting
Hosts missing required capability properties. An incomplete observation
blocks the review. Registration alone cannot certify current support.
Application authorization still applies at private delivery.

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| Worker Properties observation | `ADAPTER -> SYSTEM platform.adapter.worker-properties.observed`; matching `adapterId`, empty `forward`, exact `{workerId, properties}` flat string map, ≤1,000,000 UTF-8 bytes | Collapse valid snapshots per Worker to last valid input in batch; verify Binding; replace Worker-owned Map via `WorkerProperties.upsertWorkerFactsBatch`; request Score invalidation only for `APPLIED` Workers | Mixed/malformed batch fails whole request; invalid items rejected per item; Facts infrastructure error `503` (SYSTEM drops batch) | [WorkerDeliveryService](src/main/java/com/xa/mass/server/delivery/application/WorkerDeliveryService.java) |
| Platform Properties PATCH | Existing Matching facts (Prepare alone is insufficient) | Patch Platform fields only (`null` deletes); request Score invalidation on `APPLIED` | Before first facts `400/15008`; Owner failure `503/15011` | [WorkerResourceCommandService](src/main/java/com/xa/mass/server/worker/resource/WorkerResourceCommandService.java) |

- Matching owns persistent facts and index maintenance ([Matching](../worker_matching_jvm/README.md#facts-writes-and-index-maintenance)); Server never merges snapshots with old facts or writes registration fields into Properties.
- `APPLIED`/`UNCHANGED` accepts all inputs collapsed into that Worker; `UNCHANGED` retries never replay Score invalidation. Facts commit before Score invalidation ([HOT lease protocol](../kernel_jvm/doc/score/worker-hot-acquire-lease-protocol.md#properties-and-network-evidence)): an execution acquisition winning in between keeps its future hold and result-release fence, and invalidation failure preserves the facts commit with an aggregate diagnostic. Concurrent batches have no timestamp/version fence (Adapter cache/baseline rules live in [Netty Adapter](../transport/netty-adapter/README.md#worker-properties-projection)).

The internal Worker property query obtains an installed local declaration
or queries the configured WebSocket Adapters. It cross-checks Group, endpoint,
provider ownership, matching facts and unique replica ordinals in pages of
100. The in-process result carries the single verified supplier ID when
present. Trusted identities have no supplier ID. Automation checks its
expected owner before acting. Missing baselines or ambiguous membership
prevent the write. A selection
is an observation, without a lock across connections. Bounded explicit
selection patches use the existing per-Worker platform mutation. Each page
requests candidate invalidation for confirmed writes, including unchanged
values, so an explicit repeat can repair a previously unconfirmed attempt.
A failed invalidation leaves facts committed and reports the affected page.
Individual property PATCH and all lease semantics remain unchanged.

### Runtime Views and Scheduling Control

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| Group batch-get / Preview | Explicit bounded IDs / one bounded sample | Read directory projections | Unreadable sampled rows counted & omitted; no completeness guarantee | [RuntimeViewService](src/main/java/com/xa/mass/server/runtimeview/RuntimeViewService.java) |
| Task Preview | Bounded top Score coordinates | Compose descriptor, supply and Score Band | Missing descriptor stays null; corruption `503` | [RuntimeViewService](src/main/java/com/xa/mass/server/runtimeview/RuntimeViewService.java) |
| Worker Preview | Named Group; bounded sample (batches ≤100) | Non-atomic join of Binding + Properties (no usable facts → empty Maps) | Missing Kernel descriptor counts unreadable. Required reads fail the request. Supplier lookup failures yield unknown | [RuntimeViewService](src/main/java/com/xa/mass/server/runtimeview/RuntimeViewService.java) |
| Scheduling observe | Bounded IDs; complete Owner result | Return decoded states + shared read time (no raw Score) | Owner failure `503`, never synthetic state | [WorkerSchedulingService](src/main/java/com/xa/mass/server/worker/scheduling/WorkerSchedulingService.java) |
| Pause / resume | Kernel-owned resource/state admission | Map `APPLIED`/`UNCHANGED` to `ActionOutcome` | `MISSING`/`CONFLICT` use `15008..15010`; Owner failure `503/15004` | [Pause/resume Owner](../kernel_jvm/doc/score/worker-hot-acquire-lease-protocol.md#pause-and-recovery) |

Worker Preview preserves existing platform access to Worker facts, including
fleet readiness for `platform.use` callers. Delegated observers with only
`runtime.view` receive the limited projection. Only callers with **both**
permissions receive `providerOwnerStatus`. For other callers the Server skips supplier
lookups and omits both supplier fields. The registered built-in endpoint
yields `built-in` directly. For other readable descriptors,
`WorkerIdentityService.providerOwners` joins by Group and Worker ID in
batches of up to 100, overlapping the facts read. All batches share one
500 ms deadline. A valid registration yields `registered` and
`providerUserId`, a successful lookup without a binding yields
`unassociated`, and invalid or unavailable evidence yields `unknown`.
Failed batches leave completed batches and descriptor counts intact.
No user directory or reverse index is consulted.

`hot-score-overdue` indicates only that a positive HOT Score precedes the current 10ms slot; it is weaker than Kernel's floor-aware candidate range.

## Delivery and Direct Calls

### Worker Delivery

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| Adapter Command consume | Valid bounded consume request | Destructively consume Commands (priority: Adapter Direct FIFO → Worker Commands → up to 100 coalesced Kernel Serviceability probes as 1 snapshot Command) | Consumed Commands are not retractable | [WorkerDeliveryService](src/main/java/com/xa/mass/server/delivery/application/WorkerDeliveryService.java) |
| Adapter Report append | Homogeneous destination batch | Route to `TASK`, `SERVER` (Direct Call), `KERNEL` (Serviceability) or `SYSTEM` (Properties) | Oversize/mixed/unsupported batch fails before writes; semantic errors per-item; `TASK`/`KERNEL` write failure `503` | [WorkerDeliveryService](src/main/java/com/xa/mass/server/delivery/application/WorkerDeliveryService.java) |
| Point Command poll | Verified Catalog Binding | Best-effort `worker-poll.observed` to KERNEL, then consume | Evidence failure does not affect poll result | [Polling](#endpoint-defaults-and-polling-evidence) |
| Point Report append | Verified Binding + matching `sourceId` + admitted `TASK` event | Append to Kernel `TASK` lane | Rejected items do not enter other lanes | [WorkerDeliveryService](src/main/java/com/xa/mass/server/delivery/application/WorkerDeliveryService.java) |

- **`dst=TASK` event mapping**: `WORKER + platform.worker.command.succeeded` → `EXECUTION_SUCCESS`; `WORKER + platform.worker.command.failed` or path-matching `ADAPTER + platform.adapter.command.delivery-failed` (`{"workerId":"...","reason":"DEADLINE_EXCEEDED"}`) → `FAILURE`; `WORKER + platform.worker.task-outcome.observed` → `OUTCOME_OBSERVATION` (after [strict admission](#later-task-outcomes)). Subsets append in order (`SUCCESS`, `FAILURE`, `OUTCOME_OBSERVATION`) without cross-lane rollback; Server never decodes opaque `forward`. `diagnosticCode` is required diagnostic text only and never controls routing/acceptance.
- **Polling vs Adapter-batch identity check**: Polling point reports verify the path Worker's Binding and require its identity in `sourceId`; Adapter-batch Worker execution Reports do **not** perform a Binding lookup or compare `sourceId` against the Worker encoded in `forward` (Kernel Result Routing decodes `forward` for execution evidence without comparing `sourceId`, whereas later outcome observations explicitly check that Worker identity match).
- **`dst=KERNEL`**: forwards all `ADAPTER -> KERNEL` Serviceability Reports (snapshots, route changes, delivery expiry) without parsing payloads or touching Worker Scores ([Serviceability policy](../kernel_pacer_jvm/doc/dispatch/worker-serviceability-scheduling.md)).
- **`dst=SYSTEM`**: routes only `platform.adapter.worker-properties.observed` to Properties admission; unknown events are rejected and never wake Direct Call waiters.
- **Route verification batcher**: one Server-owned bounded queue (default `100000`, `5s` timeout) drained by one virtual thread batches Catalog Binding reads (≤100) plus parallel per-Group cooldown and identity-owner reads for those IDs. Queue/timeout/Owner errors fail affected verifications without retry.

### Direct Calls and Network Observation

| Operation | Admission | State effect | Failure boundary | Reference |
| --- | --- | --- | --- | --- |
| Adapter Direct Call | Configured Adapter; top-level `opaquePayload` | Enqueue on instance-local FIFO and correlate reply | Capacity exhaustion `429` | [DirectCallService](src/main/java/com/xa/mass/server/delivery/directcall/DirectCallService.java) |
| Worker Direct Call | One Adapter + Group; 1..100 bound `workerId -> payload` | Offer non-overwriting Commands via `WorkerCommandRuntime` and correlate replies | `command-slot-occupied` rejects; timeout/cancel/shutdown ends wait without retraction | [DirectCallService](src/main/java/com/xa/mass/server/delivery/directcall/DirectCallService.java) |
| Network observe | One Adapter; bounded Worker IDs | Send `platform.adapter.worker-connections.snapshot` via Adapter Direct Call | Timeout/rejection/malformed payload `503`, never synthetic `unknown` | [WorkerNetworkObservationService](src/main/java/com/xa/mass/server/runtimeview/WorkerNetworkObservationService.java) |

- Adapter and Worker Direct Call modes are mutually exclusive; Server never partitions one call across Adapters or selects substitute targets. `messageType` and opaque payloads pass through unchanged (the internal reverse properties query is reserved from public Direct Calls; unknown events return Adapter `23005` or Worker `3302` failure events).
- Completion matches exact `src=SERVER` / `dst=SERVER` command success/failure replies (never Properties/connection observations); `observed` means a result arrived, not necessarily success. Worker Direct Commands may be overwritten by authoritative `TASK` Commands before consumption; in Adapter consume responses, only Worker Command map keys are `workerId` (Adapter and Kernel Command keys are response-local and opaque). Physical queues belong to Kernel ([delivery keyspace](../kernel_jvm/doc/runtime-redis/redis-keyspace.md)).

### Endpoint Defaults and Polling Evidence

Every configured transport type requires one explicit default; multiple addressable Endpoints of a type are allowed:

```yaml
xa.mass.worker-endpoints:
  defaults:
    POLLING: system-polling
    WEBSOCKET: adapter-a
  endpoints:
    system-polling:
      transport-type: POLLING
      public-uri: http://127.0.0.1:18082
    adapter-a:
      transport-type: WEBSOCKET
      public-uri: ws://127.0.0.1:18083/api/v1/worker-delivery/websocket
```

`WorkerEndpointDirectory` binds this immutable address model with no Redis connection; unknown or wrong-type defaults fail startup, and changing a default never migrates existing bindings.

Valid point polls verify Catalog Binding and best-effort append `platform.server.worker-poll.observed` (`SERVER/system-polling -> KERNEL`) before Command consumption; empty polls count, append failures never alter poll responses, and Adapter ingress rejects forged `SERVER` observations.

## Assembly Boundaries

Production packages separate HTTP adapters (`api.v1.controller`/`contract`), domain use cases,
`runtimeview` and `assembly` (`controlplane`, `kernel`, `matching`, `metrics`, `pacer`, `redis`, `runtime`).
Only `assembly` selects providers and imports `KernelPacerRuntime` ([application assembly Owner](../kernel_pacer_jvm/doc/application-assembly.md)).

### Kernel Providers

- Controllers and services depend only on `kernel_jvm` and `worker_matching_jvm` interfaces; `assembly.redis` owns connection and health only.
- `assembly.matching` registers one `MatchingComposition` lifecycle Bean exposing `WorkerMatchingCatalog` and `WorkerProperties` (with independent destruction disabled and one lazy Redis connection closed idempotently on shutdown; see [Matching Owner](../worker_matching_jvm/README.md#fixed-resource-composition)).

### Worker And Scenario Assembly

- Startup sequence: Pacer & observation consumer → create-only configured WorkerGroups (`ServerWorkerGroupInitializer` skips already-registered Runtime descriptors) → `ProjectWorkerRequirementsValidator` → Adapter ingress → Scenarios. Shutdown reverses order within bounded deadlines and never clears the Redis scope; failed initialization tears down created resources.
- Extension points for Scenarios (configuration/static bindings only; never Task services or Redis clients):
  - `ProjectDefinition` & `ProjectWorkerRequirements`: declare module Projects and per-Group required `eventCodes`/`pools`/`functions`. `ProjectWorkerRequirementsValidator` point-reads required Groups in batches of 100 and verifies required events as subsets of registered descriptors (missing dependencies fail startup before Adapter/Scenario start; no rollback of prior Group registrations).
    Startup verification and Scenario configuration activation read Pool and function
    availability from the current Matching catalog, including registered Pool
    instances restored from the control-plane directory. Startup feedback event
    declarations still come from the host's Worker Group bindings.
  - `FiniteTaskApprovalAdmission`: optional approval pre-check/billing hook bound by `exclusiveInputOwner`.
  - Matching Pool/function definitions (e.g. `QualifiedCountryDefinition`, TargetPool declarations): resolved with host window bindings before `MatchingComposition` creation.
- Server never manages Worker processes (owned by [Simulator Host](../worker_simulator_jvm/README.md)); [Boot](../server_boot_jvm/README.md#platform-and-preview) owns profile/scenario wiring and [Distribution](../distribution/server/README.md) owns packaging.

### Named Window Pool And Feedback Bindings

- `xa.mass.worker-assembly.fixed-window` retains existing paired fixed-window Pool qualification and allocation feedback under strict host startup config:
  - `pools.<name>`: `function-name`, `timestamp-property`, `count-property`, positive `window-millis`/`max-count`, and required `feedback.message-events` (observation event is always `worker.assigned`).
  - `groups.<group>.pools.<name>: {}`: enables the Pool, consumer function and feedback together (only `window-millis`/`max-count` may be overridden). Unreferenced definitions create nothing; collisions/duplicates fail startup.
- `xa.mass.worker-assembly.target-pools` (read side) and `xa.mass.worker-assembly.feedback-projections` (write side) decouple Pool qualification from Tracepoint feedback through `platformProperties`:
  - `target-pools.pools.<name>` declares `function-name`, orthogonal `dimensions` (`name`, `source=worker|platform`, `property-key`, `required`, optional `multi-value`), optional `fixed-window`, and optional `cooldown-until-property`; multiple TargetPools in one Group may share read-only `platformProperties` without coupling.
  - `feedback-projections.groups.<group>` declares `assignment-windows` (`worker.assigned` -> `AssignmentWindowProjection`, requiring `timestamp-property`, `count-property`, `window-millis`, `message-events`; read-side `max-count` lives exclusively on `target-pools`) and `failure-cooldowns` (`worker.execution.failed` / `worker.execution.succeeded` -> `FailureCooldownProjection`, supporting exact message event names or `"*"` wildcard). Overlapping write fields across projections in the same Group, or a `window-millis` mismatch between a Group's `target-pools.*.fixed-window` and `feedback-projections.*.assignment-windows` sharing the same window fields, fail startup.
- `WorkerGroupBindings` expands one immutable startup view (independent of `ProjectDirectory`). `AssignmentWindowProjection` increments in-window, resets on newer windows, retains max timestamp and ignores older windows (no timer/lifecycle; window-length changes require a new Redis scope; multi-seed Items still emit one allocation observation). `FailureCooldownProjection` tracks consecutive execution failures, sets `cooldownUntil` upon reaching `failureThreshold`, and resets the consecutive failure streak to `0` on execution success (while any active `cooldownUntil` expires naturally).
- `GET /api/v1/runtime-view/worker-groups/bindings` returns the union of configured Matching Groups and Groups in the current Project snapshot, together with each Project's bindings, source and editability, with zero Redis I/O; `GET /api/v1/runtime-view/worker-groups/{workerGroupId}/bindings` point-reads the Group descriptor and embeds `matching`, `fixedWindowPools`, `targetPools`, `feedbackProjections` and `projects`.
- [TARGET Item ordering](../worker_matching_jvm/README.md#target-item-ordering) applies only within the authorized hard query. A preference alone cannot satisfy a constrained RPC refill target. Matching validates the directive during admission.
- TARGET dimensions default to scalar values. Set `multi-value: true` at startup or `multiValue: true` in a dynamic dimension to match [collections](../worker_matching_jvm/README.md#target-collection-dimensions). Group bindings and Pool observation expose that flag. The flat Properties wire format stays unchanged.
- Both Pool observation endpoints require `runtime.view` and read process-local snapshots with zero Redis I/O. `GET /api/v1/runtime-view/worker-pools/summary` returns the shared candidate budget and per-(Group, Pool) stock and qualification counts. `POST /api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe` returns bounded bucket summaries, decoded TargetPool dimensions, qualification counters and sampled Workers (`bucketLimit` and `sampleLimit` default to `20`, maximum `50`). Both expose applicable `fixedWindow`, `targetPool` and `quality` metadata. Observation leaves stock and expiry untouched and keeps `expectedScore` private.

### Worker Allocation Observations

- Pacer emits `KernelPacerRuntime.WorkerObservation(workerGroupId, workerIds, observedAtMillis, messageEventName, observationEventName)` at `worker.assigned` (after Worker acquisition and Item claim, before Command publication) and at Result Convergence (`worker.execution.succeeded` / `worker.execution.failed` only for Workers whose active lease transitioned on release, carrying `messageEventName` from `ResultContextCodec`).
- `WorkerObservationConsumer` runs one consumer thread with a 256-batch queue (drain ≤16; full queue drops the incoming batch without delaying Dispatch/Result Convergence; no handlers → no thread/queue). Exact `(Group, messageEventName, observationEventName)` plus `"*"` message-event wildcard matching filters notices before queueing (unmatched notices do not increment enqueue/drop counts; registering the exact same projection instance twice in one selection fails assembly).
- One `PlatformPropertiesHandler` serves all startup-expanded `WorkerPropertyProjection` definitions: preserves chronological arrival order per Group/Worker within each drain (coalescing consecutive runs of the same projection into one call while preserving interleaving across stateful projections such as `worker.execution.failed` and `worker.execution.succeeded`), chunks `WorkerProperties` reads, and applies each run against the evolving local state. Later runs see preceding local patches and overwrite overlapping keys (`null` deletes; unreturned keys stay unchanged), issuing at most one `patchPlatformProperties` per Worker per drain (followed by best-effort Score invalidation on `APPLIED`). Missing facts/read/patch errors skip the affected Worker without rolling back other writes.
- Starts before Pacer, stops after Pacer before Matching teardown (5s join). Only the consumer mutates the shared running flag; `PlatformPropertiesHandler` checks it at read/Worker/write boundaries so a read returning after stop starts no new write. Optional `xa.mass.WorkerObservation` JFR events record cumulative enqueue/drop/failure counts; Micrometer meters additionally break down `xa.mass.worker_observation.enqueued`/`dropped` by `observation_event` and expose `xa.mass.matching.pool.qualification` by `pool`/`outcome`.

### Pacer Lifecycle

Result Convergence starts before Dispatch Convergence; Worker/Adapter assembly starts only after `RUNNING`. Shutdown reverses order within one shared deadline; failed start rolls back started components. Server delegates scheduling lifecycle to [KernelPacerRuntime](../kernel_pacer_jvm/doc/application-assembly.md#lifecycle).

## Configuration

Default application limits (host coordinates live in [Boot](../server_boot_jvm/README.md#pages-and-configuration)):

```text
Managed Task Call wait         30s default / 60s maximum
Task Call waiters              10000 maximum
Task Call observations         100000 pending waiter-message associations
Task Call Probe batch          256 due message IDs per round
DIRECT_CALL wait               3s default / 10s maximum
Adapter Direct FIFO capacity   1000 per Adapter
Pending Direct targets         10000 per Server
Serviceability probe requests  10000 per Adapter handoff
Serviceability evidence       10000 per Redis scope
```

- `xa.mass.redis` owns URL and `scope` (data boundary; see [Redis Keyspace](../kernel_jvm/doc/runtime-redis/redis-keyspace.md)).
- `xa.mass.kernel-pacer` binds `enabled`, `preset`, `shutdown-timeout` and `assignment-batch-limit` ([Pacer config](../kernel_pacer_jvm/doc/application-assembly.md#production-configuration); proof-only presets are rejected outside `test_*` scopes). Exactly one Server per Redis scope may enable Pacer (no distributed leader election).

### Outcome Names and Scope Compatibility

`TaskItemOutcomeProperties` (`xa.mass.task-item-outcomes.names`) names terminal tags `6..9` (default `6=succeeded`; `5=failed` is reserved; `2..4` remain unnamed legal terminal states). Names must be nonblank and unique. Changing outcome semantics requires a stopped exact-scope rebuild (`SCAN` + `UNLINK`).

### Run

Use [Boot startup commands](../server_boot_jvm/README.md#run) or [Runtime distribution](../distribution/server/README.md).

Health endpoints: `GET /actuator/health/liveness` (JVM process) and `GET /actuator/health/readiness` (Worker Matching, Result Convergence, Dispatch Convergence and Kernel Redis). Note: `KernelPacerHealthIndicator` currently reports `DOWN` when Pacer is disabled (e.g. API-only replicas).

### Runtime Metrics

Micrometer core meters are isolated in `com.xa.mass.server.assembly.metrics` (`ServerArchitectureBoundaryTest` enforces zero `io.micrometer` outside this package):
- Spring Actuator provides `jvm.*`, `process.*`, `tomcat.threads.*` and template-keyed `http.server.requests`.
- Passive lock-free views expose `xa.mass.api.errors`, `xa.mass.pacer.*`, `xa.mass.rpc.*`, `xa.mass.direct_call.*`, `xa.mass.worker_observation.*` and `xa.mass.lease_projection.*`.
- Tags stay strictly low-cardinality (enums, outcome names, URI templates—never IDs or payloads). `server_jvm` stays vendor-neutral; [Boot](../server_boot_jvm/README.md#pages-and-configuration) adds Prometheus export at `/actuator/prometheus`.

### Diagnostics

Opt-in `xa.mass.diagnostics.enabled=true` plus JFR settings emit fixed-stage timing/count events for Direct Call, Task Call submission/probe/waiters and servlet async completion (never Worker IDs, payloads or results; 1/64 stateless SHA-256 Task sampling; no extra Redis I/O or sampling thread). The servlet filter attaches its listener on `startAsync`, records initial execution separately, and emits at most one completion (distinct from client receipt); platform-pool metrics do not apply to virtual threads. See [Call Performance](../integrations/worker-call-performance/README.md#jfr-diagnostics).

## Verification

[TESTING](../TESTING.md#lane-index) owns lane commands and CI routing; [Proof Registry](../doc/testing/proof-registry.md) owns registered claims ([JVM Contracts](../doc/testing/proof-registry.md#jvm_contracts), [Redis Owner](../doc/testing/proof-registry.md#redis_owner), [Runtime Boundary](../doc/testing/proof-registry.md#runtime_boundary)).

| Boundary | Focused evidence |
| --- | --- |
| Architecture & hot/cold storage isolation | [ServerArchitectureBoundaryTest](src/test/java/com/xa/mass/server/ServerArchitectureBoundaryTest.java) |
| Control-plane PostgreSQL, Users & Projects | [RuntimeDatabaseTest](src/test/java/com/xa/mass/server/assembly/controlplane/RuntimeDatabaseTest.java), [UserDirectoryTest](src/test/java/com/xa/mass/server/user/UserDirectoryTest.java), [PostgresUserDirectoryTest](src/test/java/com/xa/mass/server/user/PostgresUserDirectoryTest.java), [ProjectDirectoryTest](src/test/java/com/xa/mass/server/project/ProjectDirectoryTest.java) |
| Credits & Task billing | [CreditHttpTest](src/test/java/com/xa/mass/server/credits/CreditHttpTest.java), [CreditAccountRedisIntegrationTest](src/test/java/com/xa/mass/server/credits/CreditAccountRedisIntegrationTest.java), [TaskCreditRedisIntegrationTest](src/test/java/com/xa/mass/server/credits/TaskCreditRedisIntegrationTest.java) |
| Explicit RPC preparation & Project queries | [TaskRpcPreparationServiceTest](src/test/java/com/xa/mass/server/task/call/TaskRpcPreparationServiceTest.java), [ProjectTaskQueryServiceTest](src/test/java/com/xa/mass/server/project/ProjectTaskQueryServiceTest.java) |
| WorkerGroup management & Prepare stages | [WorkerGroupManagementServiceTest](src/test/java/com/xa/mass/server/worker/group/WorkerGroupManagementServiceTest.java), [WorkerPreparationServiceTest](src/test/java/com/xa/mass/server/worker/preparation/WorkerPreparationServiceTest.java) |
| Call batching, timeout handoff & finite export | [TaskCallSubmissionBatcherTest](src/test/java/com/xa/mass/server/task/call/TaskCallSubmissionBatcherTest.java), [TaskRpcConsumptionHandoffTest](src/test/java/com/xa/mass/server/task/call/TaskRpcConsumptionHandoffTest.java), [TaskRpcHttpTimeoutTest](src/test/java/com/xa/mass/server/task/call/TaskRpcHttpTimeoutTest.java), [TaskResultsExportServiceTest](src/test/java/com/xa/mass/server/task/result/TaskResultsExportServiceTest.java) |
| Report admission & observation projections | [WorkerDeliveryServiceTest](src/test/java/com/xa/mass/server/delivery/application/WorkerDeliveryServiceTest.java), [WorkerObservationConsumerTest](src/test/java/com/xa/mass/server/assembly/pacer/WorkerObservationConsumerTest.java), [PlatformPropertiesHandlerTest](src/test/java/com/xa/mass/server/assembly/pacer/PlatformPropertiesHandlerTest.java) |
| Real-Redis runtime boundary & disconnect proofs | [RuntimeBoundaryIntegrationTest](src/test/java/com/xa/mass/server/integration/RuntimeBoundaryIntegrationTest.java), [DirectCallHttpExecutionIntegrationTest](src/test/java/com/xa/mass/server/integration/DirectCallHttpExecutionIntegrationTest.java), [OfflineTaskDeliveryRuntimeBoundaryTest](src/test/java/com/xa/mass/server/integration/OfflineTaskDeliveryRuntimeBoundaryTest.java) |

Ordinary Server unit tests disable Pacer and point Redis at an unreachable port so local Redis cannot mask accidental connections; named integration tests enable real Owners and Pacer in unique `test_*` scopes.

## Managed refill

GET and PUT at /api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy
address the single opted-in application service. Reading requires runtime.view,
platform.use, the application's permission and access to its Project. Only
administrators can read directory options and write with the current revision.
Only explicitly managed services can supply a replacement declaration. The API
selects no Task IDs. The PostgreSQL table `platform.pool_refill_policies`
stores configuration and revisions. Inventory and adoption evidence remain transient.

Write the complete configuration including enabled state, sharedCount and
at most 99 extra targets. Each target has an enabled flag, one count (1–1000)
and a non-empty condition with at most one value per supported dimension.
The application supplies legal combinations from its immutable catalog.
Matching validates and normalizes queries. Duplicate conditions are rejected.
After a successful transaction Server publishes the compiled snapshot for
[the next refill round](../kernel_pacer_jvm/doc/dispatch/assignment-dispatch-scheduling.md#managed-service-refill).
Saving never prepares a Task, forces a refill or shrinks inventory. On conflict
or uncertain response reload before writing. Disabling a policy retains its
rules for later use. A missing application leaves its row dormant. Incompatible
targets disable the whole override with a warning until corrected. Database
integrity and migration failures follow normal startup failure handling.
