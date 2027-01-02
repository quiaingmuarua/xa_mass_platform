# XA Mass PostgreSQL operations

Full Runtime deployments use PostgreSQL 17 and Redis. SDKs, independent Worker Hosts and offline Worker configuration checks require neither PostgreSQL access nor a database password. Each application owns its PostgreSQL schema. Runtime admission, Worker identity and scheduling state remain with their runtime owners.

## Provisioning

Use one deployment per database. Have the database administrator provision the roles once per cluster. Set login secrets outside command history. Keep the owner non-login. Grant only the two designated login roles access to this database. An example for a dedicated installation follows.

```sql
CREATE ROLE xa_mass_owner NOLOGIN;
CREATE ROLE xa_mass_migrator LOGIN;
GRANT xa_mass_owner TO xa_mass_migrator;
CREATE ROLE xa_mass_runtime LOGIN;
CREATE DATABASE xa_mass OWNER xa_mass_owner;
REVOKE ALL ON DATABASE xa_mass FROM PUBLIC;
GRANT CONNECT ON DATABASE xa_mass TO xa_mass_migrator, xa_mass_runtime;
```

From the extracted Runtime root, configure the migrator in a private shell. Use a CA file for remote servers. The JDBC URL accepts a single host, port and database without query parameters. The password file contains one password. Never put a password in a URL, argument or manifest.

```sh
export XA_MASS_DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/xa_mass
export XA_MASS_DATABASE_DEPLOYMENT_ID=example
export XA_MASS_REDIS_SCOPE=profile_example
export XA_MASS_DATABASE_USERNAME=xa_mass_migrator
export XA_MASS_DATABASE_PASSWORD_FILE=/run/secrets/migration-password
# Remote deployments also set XA_MASS_DATABASE_ROOT_CERTIFICATE.
```

For a fresh installation, return to DEPLOY.md now. The deployment command initializes the empty database. The following manual alternative applies only to separately managed installations.

```sh
python3 tools/xa_mass_db.py init /private/users.json /private/batch-checks.json
python3 tools/xa_mass_db.py verify
```

Omit the last input for a deployment without Batch Checks. Only an explicitly local installation should use `init development preview`, which installs publicly known development accounts and Preview checks. In a checkout, the equivalent operation is `java -jar <server-jar> db init development preview`. Never run initialization over existing data. The normal launcher connects to an existing deployment and does not start another PostgreSQL or Redis service.

Switch to the restricted login for the Server process. Do not pass the migrator password to Runtime, Worker or SDK processes.

```sh
export XA_MASS_DATABASE_USERNAME=xa_mass_runtime
export XA_MASS_DATABASE_PASSWORD_FILE=/run/secrets/runtime-password
export XA_MASS_REDIS_URL=redis://127.0.0.1:6379/15
java -jar "$(python3 -c 'import json; print(json.load(open("manifest.json"))["serverJar"])')"
```

For XA LLM managed supply, set `xa.mass.scenarios.llm.encryption.key-file` to an absolute, private, independently backed-up file with 32 random bytes. Keep key version 1 outside the database. The offline importer reads the same key from `XA_MASS_LLM_MASTER_KEY_FILE`. Back up the key separately. Loss of this key prevents recovery of upstream credentials.

## Offline import

The importer maps legacy business users to `member` after separating
Worker suppliers. Each source account needs a declared role. Resolve
duplicate presets or a legacy model member with a Project other than `chat`
before conversion. Only the historic `llm-member` identity supplies that
legacy customer fact. General platform membership grants no customer relationship.

Stop admissions, drain in-flight calls, the Usage writer and history publication, stop the previous process, and checkpoint the sources. Keep a private recovery point. Work on verified copies. Treat SQLite WAL and journal sidecars as part of the source until checkpointed. Check which user directory and built-in supply were actually active. Do not combine overlapping sources. Use absolute paths in a private JSON manifest. Explicit nulls mean the source was absent.

```json
{
  "deployment": "example",
  "scope": "profile_example",
  "controlPlane": "/offline/control-plane.sqlite",
  "users": null,
  "history": "/offline/task-history.sqlite",
  "batch": "/offline/batch-checks/configuration.json",
  "usage": "/offline/usage/xa-llm-usage.sqlite",
  "llm": {
    "definitions": "/offline/definitions",
    "consumption": "/offline/consumption",
    "hostKey": "builtin",
    "supply": "/offline/managed"
  }
}
```

The offline importer compares validated instance model IDs in the same canonical order
used by the Worker and PG writer. Duplicate or missing IDs still fail. The review digest
continues to cover the original encrypted bytes. The first 5.0.0 importer can report
a supply mismatch for otherwise valid unsorted model lists. Preserve that source
and the unready database. Use a verified corrected importer on a fresh target.

Provide `XA_MASS_REDIS_URL` for the stopped source scope. The reviewed digest includes the sorted set of registered supplier IDs. Mixed supplier and business accounts or missing owners block the import. For file-backed users supply the active JSON path in `users`. For file-managed built-ins replace `supply` with `fileSupply` pointing to the old declaration. The imported configuration stays read-only. Require explicit global channel references. The import accepts no Remote Host directory. Remote Hosts keep their local secrets.

For v4.29.0 set `usage` to null and add `llm.legacy` with the complete original `models` array, including aliases, user restrictions and coding flags, and the old `default-model`. An explicit reviewed `policy` may split a group to preserve different per-user allowlists. Keep all previous group IDs, membership identities and the recommendation. Use selected grants only. Dormant references to registered but previously unlisted models must be omitted from these grants. The converter still validates the original channels, mappings and makers, and compares each active scope and key before import. An unprovable assignment blocks the operation. Resolve discrepancies on the source copy and repeat review. No missing approval fingerprint is invented. Remove the pending approval and explicitly approve the checked Host declaration before restoring trust.

```sh
python3 tools/xa_mass_db.py inspect-source /private/migration.json
python3 tools/xa_mass_db.py plan-import /private/migration.json
python3 tools/xa_mass_db.py import /private/migration.json "$REVIEWED_DIGEST"
python3 tools/xa_mass_db.py verify-import /private/migration.json "$REVIEWED_DIGEST"
```

Review version and inventory before supplying the digest. Both import and verify-import compare the user and authorization fields, canonical checks and fingerprint, and the complete local channel definition including its adopted revision, endpoint, authentication, address mode and model exits. Verify-import runs before new writes. A failed import leaves an unready target. Preserve the failure and use a fresh empty target. After import, isolate old data files and check the same login keys, permissions, pending and published history, original Worker registration, channel constraints, retired identities, standard price snapshots and consumption evidence. Runtime performs no SQLite fallback. The SQLite driver and old decoders belong exclusively to the import JAR.

## WorkerGroup grants

V5 adds `platform.user_worker_groups`. Before switching, the installer captures the
prior verified Runtime Provider group list in the operation record. For a manual
stopped upgrade with legacy suppliers, set `XA_MASS_PREVIOUS_PROVIDER_GROUPS`
to a JSON array from the **previous** deployed `xa.mass.worker-provider.group-ids`
(or the single `group-id`). Use `[]` only for a confirmed empty list. If unknown,
reconcile the old configuration before migration. Offline imports with a legacy
Supplier require the same array in `previousProviderGroups` in the reviewed manifest.
The migrator expands old grants once and clears the old booleans in the same
transaction that confirms the schema. A restart never expands grants.
V6 marks an old approved LLM route pending when the old supplier flag had
already been withdrawn. It only interprets that flag before the first V5
conversion. Later WorkerGroup changes govern registration only. For an old
identity that must lose all reconnect access, revoke its platform key. The
offline importer applies the same approval rule. Review the new digest.

If Flyway committed but the grant conversion did not, rerun the same deploy.
Only the stopped Database stage may continue from its recorded backup with
the same deployment, verified migration prefix and prior group list. Normal
startup and backup checks still reject an unconfirmed rank.

Old binaries cannot represent subsets. The retained column disables legacy supply
on rollback. Keep external admission closed and compare every assignment with
the rollback deployment before restoring any supply access. If the older version
cannot preserve those boundaries, use the matching pre-upgrade recovery point.
Do not reset booleans to true to restore partial grants.

## Group pricing cutover

V7 is a Release Preview compatibility boundary. Preserve a recovery point
and use the target Runtime and tools together. Contract 1 writers would
replace a channel grant without preserving its price. Upgrade, initialization
and offline import at V7 set `minimum_runtime_contract` to 2. An older binary cannot
take ownership after this migration. Never lower that minimum to force a
rollback. If interrupted after V7 commits, repeat the original deploy command.
It checks the recovery point, ordered Flyway history, packaged checksums,
runtime compatibility and validated migration position before proceeding.

Existing groups get independent UUIDs and each existing grant starts at
10,000 units (1×). Group creation, deletion and recreation are separate
lifetimes. No history row is rewritten. SQLite import verifies the original
columns and requires all six new consumption fields to be null. After a
restore, compare group identities, multipliers, standard and consumption
amounts, including unknown records, before admitting traffic.

## Customer assignment cutover

V8 adds `llm.customer_agents` keyed by the immutable customer ID, with a
reverse index for the assigned agent. It raises `minimum_runtime_contract`
to 3 because earlier account writers can change protected customer roles.
Upgrade the tools and Runtime together using the standard deployment command.
Keep a verified recovery point. The migration refuses a pre-existing custom
`llm-agent` role. Resolve a conflict explicitly before proceeding. Never
reinterpret it as a customer grant.

The table starts empty. Existing group terms, credentials, Usage values and
revocations stay in place. The Runtime can select and insert assignments.
There is no online update or delete. V10 replaces the old role presets while keeping these rows.

If the deployment uses XA LLM customer reporting, check that the platform
administrator can open `/llm/agents` and that existing members are direct.
With an authorized agent login, open `/llm/customers`. Compare the customer
list, successful point amount and CSV against the administrator's view filtered
to that agent. An agent with no assignments should see an empty list. The
model catalog and global Usage must remain inaccessible to that login.
Use existing evidence. These checks require no inference or credential rotation.

After restore compare assignments, account roles and key revocations as well
as the V7 checks above. A contract 2 binary must refuse this database.

## Usage reporting cutover

V9 adds `llm.usage_user_day` and `llm.usage_rollup_state` without copying
calls during migration. After refreshing grants, verify that the Runtime
role can select and insert `llm.usage_calls` and cannot update or delete it.

V19 raises the minimum Runtime contract to 12. Stop admission, drain the
Writer and keep one recovery point before migrating. The nullable final output,
pricing reason and conditional rate fields leave existing calls untouched.
Contract 11 writers could lose these facts and reset the new projection format.
Never restore only one of the Usage tables or run an older writer after cutover.

When Usage is enabled, the background consumer publishes the latest 62 report
dates first, then earlier complete dates. User and actual instance day totals
share one checkpoint. No ledger scan runs during migration. Check the writer and
the separate `rollup` status at `GET /api/v1/llm/usage/storage` over HTTPS.
While totals are building, verify an existing receipt by Call ID or Message
ID in the workspace. Wait for the checkpoint to catch up before comparing
counts and point amounts. During backfill `rollup.coveredFrom` is the earliest
complete date. A ready checkpoint without that boundary covers the retained history.
Wallet catch-up has its own progress and can run during this rebuild.

Keep calls, prices, write-gap markers, daily rows and progress together in
one database backup. If only the derived totals need rebuilding, stop the
Runtime and preserve a recovery point. As the migrator remove only the
singleton from `llm.usage_rollup_state`, restart and check progress.
Rebuilding does not reissue requests or change historical prices.

## Account permission cutover

V10 requires Runtime contract 4. Run the target package's `deploy --dry-run`
while the old Runtime is serving. On this transition, dry run and deploy
both check the deployment binding, account grants and registered owners
before Drain. A mixed supplier and business identity blocks the upgrade
with `ACCOUNT_CONFLICT`. An unavailable check blocks it with
`ACCOUNT_PREFLIGHT_UNAVAILABLE`. Resolve these before maintenance.
The live read-only snapshot is advisory. The stopped migration repeats
the check under the exclusive lock. For manual migration, stop admissions
and writers after the live check. Use the previous deployment's Redis URL and scope. The installer takes the original
PostgreSQL, configuration and scoped Redis recovery point before migration.
For a manual upgrade also preserve the Runtime configuration and private key
files separately. Review `python3 tools/xa_mass_db.py plan-accounts` with the
migrator login. The migration repeats this read-only inspection while holding
the deployment lock. The installer saves its private `account-plan.json` at
the recovery point. It contains account IDs, permission and resource evidence,
login presence and proposed assignments. It excludes credential material and
registration keys. Only a successful V10 entry in Flyway history marks
this migration as applied. If V10 objects exist without that entry, the
preflight stops before adopting any unverified permissions or enrollments.

Only explicit platform scope grants global management. V9 administrators
retain it. Ordinary operators keep their business grants. Restricted members
retain chat-only access, delegated creators keep their limited permission
and old read-only agents receive chat reporting without enrollment. Existing
customer records include direct members with no group and no calls. A
supplier can be identified by its old flag, Group grants, approved channels
or a retained registration even after withdrawal of the last grant.

Resolve every reported conflict before retrying. Reserve the original
supplier ID for its registered Workers and provision independent credentials
for the other use. If this would reassign existing customer data, stop and
reconcile ownership with the operator. Never move registration fields, copy
credentials or relabel historical Usage. Confirm both accounts independently.
A name collision with a protected preset requires explicit source review.

`backup-scope` reads only the chosen `xa_mass:<scope>:` prefix and preserves
absolute expiration times. Protect the file like a database dump. Recovery
requires a stopped, matching PostgreSQL deployment and an empty isolated
destination for that exact Redis scope. Use the V10 tool with
`restore-scope /private/runtime.scope <reviewed-sha256>`. It refuses
another deployment, a changed file or a nonempty target. Do not merge a
partial restore into a live scope. Rehearse recovery with the matching prior
binary and private configuration before reopening admissions. Recheck
revocations, ownership, consumption and independent Worker reconnection.

## USD account upgrade

V11 advances the minimum Runtime contract to 5. Existing calls keep unknown historical
debits and all groups start in observation mode. Back up platform.credit_accounts,
platform.credit_adjustments, llm.usage_calls and their policy together with the database.
Wait for paid batches to settle before a planned cutover. Verify the restored balances
against the applied adjustments and committed application debits before opening admission.
An older binary cannot enforce charging and must not replace the upgraded Runtime.

## Shared text channels

V25 requires Runtime contract 18. Keep a matching database, configuration,
credential and Redis scope recovery point. The offline transaction moves
each existing channel to one row in `llm.api_provider_protocols` and copies
its mappings into `llm.protocol_model_mappings`. The channel and actual-model
relation still anchors `group_channel_models`. Adopted Host targets are
copied independently into `llm.builtin_channel_protocols`. Each existing
`instance_models` selection is keyed by its adopted protocol. Single-route
approvals, instance credentials, registration identities, consumer choices,
video tasks, Usage and wallets remain in place. There is no channel merge.

Check the original counts and grants before adding a second protocol.
Roll back across this boundary only by restoring matched recovery points
and programs. An older Runtime cannot use the new contract.

## Native Responses channels

V24 requires Runtime contract 17. One offline Flyway transaction replaces
the V16 protocol check with the same choices plus `openai_responses`. The
targeted Squawk exception covers the old constraint removal in that transaction.
Existing channel IDs, mappings, Host approvals, personal Keys and bills keep
their original values. No model reimport is needed. Verify with the upgraded
binary before reopening admission. Restore the matching database and release
together if reverting across this contract boundary.

## Unified model access

V23 requires Runtime contract 16. During the offline upgrade the migration
retires the client-type restriction. Before switching, review the affected
model IDs and channel grants on the previous version. Every existing grant
to a chat model will also allow ordinary Messages clients and Playground.
If a subscription cannot support that use, withdraw the affected grant
before upgrading. Keep the matching pre-upgrade database recovery point.
No IDs, aliases, channel assignments, pricing records or credentials are
rewritten. The previous binary cannot use the upgraded directory.

## Model profiles

V22 requires Runtime contract 15. It adds nullable `llm.actual_models.profile`
and a separate `llm.settings.profile_revision` starting at zero. Existing
registrations keep their stable IDs, names, aliases and intended use.
No data import, reapproval or grant change is required. The minimum contract
protects the two-version write check from older directory writers. Use the
normal migration, verification and recovery process. After the upgrade, use
`GET /api/v1/llm/supply/definitions/model-library` as a chat administrator
and check the registered models and their profiles in the returned `document`.

## Video settlement cutover

V21 requires Runtime contract 14. It adds active `platform.credit_holds`,
the group-channel generation switch, nullable evidence on `llm.video_tasks`,
append-only `llm.video_receipts` and read-only customer and wallet projections.
It never rewrites the Messages heap. Preserve all prior tasks as unbilled,
including in-flight tasks. Existing group grants and stable Key assignments
remain saved with generation paused. Use the group editor to open a channel.
The target migration owns its indexes and grants. Resume `db migrate` and
verification with the same archive if interrupted before validation.

Restore the entire database at one consistent recovery point, including the
wallet, active holds, application receipts, Key meters and pending task
identities. Preserve the encryption key and the matching Redis Runtime state.
After any new operation, repair forward. Never restore a balance, hold or
video table independently. Review uncertain work on its original account.
Restoration and verification do not require a billable call.

## Service points cutover

V20 requires contract 13. Upgrade the matching Console, XA LLM, JVM client and
Batch Checks consumers together. Preserve the wallet, invitation amounts, budgets,
Key limits, and all prior usage and task receipts at their exact numeric values.
The original USD reference remains on old Messages calls. A nullable currency on new calls identifies the cutover without updating the old heap.
Historical references remain in the USD aggregates. New `service_points` sums use
the unchanged price numbers and the current group-channel multiplier only affects
consumption. Check original receipts, limits, open quotes and daily balances.
Resume validation with the same package and recovery point.

## Wallet reconciliation cutover

V18 raises the minimum Runtime contract to 11. Stop and drain the old owner, retain
the normal recovery point and run the packaged migration. It freezes existing
balances, including debt. The first wallet startup before admission pins the
effective Usage reporting zone (default Asia/Shanghai), activation time and
highest existing Usage sequence. Verify the target zone during preflight. Later
Usage configuration changes do not change the pinned calendar. A stopped upgrade
before this first startup may have an empty calendar only if it has no new wallet
activity. Verify grants, schema rank and the original binding after interruption.

Only post-activation movements on the cutover date are covered. Older balances
start from the preserved baseline. Keep the calendar, accounts, daily balances,
manual adjustments, Batch Checks purchases, invitation receipts, Usage, credit
date boundaries, totals and progress in a single database recovery point.
Never restore a balance or receipt table alone. Use a compatible Runtime after
new postings and reconcile operations since the recovery point before resuming.
To rebuild **only** the financial projection, stop the owner, preserve a backup
and delete the singleton in `llm.credit_progress` as migrator. The existing Usage
consumer clears derived rows in batches and rebuilds from the activation floor.
Do not remove `llm.credit_dates`. A disabled application retains its historical
evidence. Re-enable its consumer for an outstanding rebuild.

## Batch Checks cutover

V12 sets minimum Runtime contract 6. A dry run calls `db plan-points` against the
bound Redis scope and PostgreSQL in read-only mode. A pre-review Batch Checks Task,
an unconfirmed point debit or an invalid record blocks cutover. Reconcile the attempt
on the previous version. Never delete the intent to force a migration.

The installer saves a stopped scope backup. The migration repeats inspection under
the deployment lock. Before confirming the new schema rank it archives complete old
account fields in `platform.legacy_points` and preserves the previous Batch Checks
configuration in `batch_checks.legacy_configuration`. The Runtime role cannot read
these archives. A failed import needs the same unchanged source and recovery point.
The original Redis ledger is left untouched. The new system does not read it at startup.
Old points never add funds. Old tasks cannot start new purchases.
For enabled Batch Checks follow “Agent handoff” in the Runtime ZIP's DEPLOY.md.
The target launcher lists affected checks before Drain. It rechecks the previous configuration after
stop and activates the authorized prices through the API. A saved price survives
an interrupted activation. Funding remains a separate operator decision. Back up `batch_checks.task_charges` with
the shared account and model usage. No automatic conversion, refund or downgrade is available.

## Ordinary member cutover

V17 raises the minimum Runtime contract from 9 to 10. Start with the target
ZIP and its DEPLOY.md. Keep the existing service configuration, PostgreSQL
binding, Redis scope, recovery files and master keys together. Preserve the
installed `runtime.yaml` until the upgrade has completed. An upgrade from
before V10 checks the members remaining after the supplier split against V17
before the first migration. Resolve both kinds of conflict in the same preview.

1. In the **target** host overlay remove `operator` from
   `xa.mass.users.role-permission-grants-json`. Retain any permitted `admin`
   grants. Run `deploy --dry-run` while the previous Runtime serves traffic.
2. Check `accountPreflight` for ordinary accounts. Empty and chat-only
   operators lose platform access. Other members keep their eligible
   business access within the previous template. The installer compares
   extra permissions from the stored template and installed configuration
   with `xa.mass.users.member-permission-grants-json`. For `ACCOUNT_CONFLICT`
   review `actual.accounts`. Each `requiredMemberGrants` list gives the exact
   permissions for that user. An empty list means remove that entry. Resolve
   incompatible role shapes, scope or unsupported configuration on the source
   before maintenance. Never substitute a shared role grant.
3. Repeat the preview. The stopped migration rechecks the accounts under
   the exclusive lock. A changed account or mismatched grant set blocks
   conversion. Inspect the recovery point's `account-plan.json` for reported
   differences. Direct `db plan-accounts` and `db migrate` callers must pass
   the installed role map as `XA_MASS_PREVIOUS_ROLE_GRANTS` and the reviewed
   member map as `XA_MASS_TARGET_MEMBER_GRANTS` when configured. Set
   `XA_MASS_TARGET_MEMBER_CREATION_ENABLED=true` when the target enables
   XA LLM member creation. The default is `false`. The installer supplies
   these values from the installed and resolved target settings.
4. V17 changes role references in place and removes the old preset in one
   transaction. It preserves user IDs, credential hashes and revocations,
   external identities, Project and WorkerGroup bindings, wallets, Tasks,
   customer assignments, personal Keys, video and Usage records. It creates
   no customers. A restart ends in-memory browser sessions.
5. If interrupted, resume the same operation with the verified ZIP and
   original recovery point. The committed Flyway history, validation rank
   and deployment binding govern retry. An older Runtime cannot take over
   contract 10. Recover the original configuration and database together
   if returning to the prior version.

For an empty database, `db plan-accounts <user-seed>` checks the initial
directory and target member settings without creating tables. The installer
runs this check before recording an operation. `db init` repeats it under
lock before Flyway. On an installed V17 schema, a Runtime change or the
first takeover of a verified import checks the current preset and named IDs.
This account check needs neither the previous host file nor the Redis URL.
Apply the same target member settings to
direct `db verify` or `db compatible` calls. Named grants may be deliberately
changed after migration. Suspended members and members without eligible
Projects remain valid targets, with the grants dormant.

## Invitation enrollment and external identities

V16 raises the minimum Runtime contract to 9. Existing models and API channels
retain their chat defaults. It adds the persistent stop-new-video flag and
one XA LLM task table for ownership, upstream correlation and confirmed
status and usage. Keep that table with the original instance configuration,
master key and account directory when restoring. Its indexes are created on
the empty table in the same Flyway transaction. No existing writer can access
it, and PostgreSQL disallows concurrent index creation inside this transaction.
A restored unresolved create must be reconciled with its supplier. Never repeat
a creation on the basis of a restored snapshot.

V15 adds one invitation per source and immutable successful enrollment receipts
in llm. No existing account, grant or customer is backfilled. Minimum Runtime
contract 8 is unchanged. Earlier programs cannot offer invited signup.
Restore invitations, receipts, current links, directory, customers, groups
and wallet balances from one recovery point. Reconcile grants since the
backup and rotate any superseded link before reopening traffic. A pending
browser confirmation does not survive restart.

V14 raises the minimum Runtime contract to 8. A user with no legacy
`access_key_sha256` stays disabled. After migration `platform.users.enabled`
governs access independently of that credential. Restore it and the unique
`platform.external_identities` associations with the rest of the directory.
A restore requires fresh browser sign-in. Provider client secrets remain
external to backups. Verify an enabled platform manager with a key before
the upgrade. Earlier runtimes cannot enforce account suspension.

## Personal Key controls

V13 raises the minimum Runtime contract to 7. Older binaries cannot enforce
pause, expiry, concurrency or debit thresholds. Existing credentials and routes
survive, with unrestricted settings. `llm.key_spend` starts at migration
or explicit legacy import, with no historical backfill. New Keys create the
row alongside the credentials. The Usage transaction updates only newly
inserted billable calls, grouped by Key, alongside wallet debits. Deleting a
Key removes only its active meter and credentials. Pending facts and wallet
debits still commit. An active Key missing its meter fails the debit transaction.
Restore the wallet, Key rows and Usage in the same database. Reconcile
revocations and rotations since backup before opening traffic. Check each
affected Key's tracking start and limits from its owner's workspace.

## Migration compatibility

The SQLite and file cutover requires offline import. GCP currently runs Release
Preview. Until the reseller and pricing contracts settle and a Production baseline
is declared, Preview upgrades may require the new program and tools together.
Document incompatible changes, verify the forward migration and retain the
pre-change recovery point. Preserve existing data, credentials and revocations.
Append a versioned SQL file for every change. Never edit,
rename, delete or repair an applied migration. The PR check also protects
all versions already on the target branch, including unreleased ones.

Once Production is declared, default to compatible changes and use separate
expansion and cleanup releases. Add structures that previous
readers and writers can tolerate, migrate data, then deploy code that no longer
uses the old structure. Before a destructive migration record the minimum
compatible release, actual Production upgrade evidence and recovery point.
Only after Production has crossed that release may a new migration raise
`minimum_runtime_contract` and remove the obsolete structure. Raise the binary
contract in the earlier compatible release. A release tag alone provides no
evidence of deployment.

The offline migrator validates every migration with Flyway before recording
`validated_rank`. Runtime validates its known prefix and permits later successful
versions only with a matching confirmed rank and compatible minimum contract.
A failed migration or an unconfirmed rank blocks restart. Treat any anomaly as
an upgrade failure. Keep admissions closed until the operator verifies recovery.

For changed SQL the existing Proof Gate compares committed file names and Git
blob identities, then runs Squawk 2.75.0 against PostgreSQL 17. Initial V1–V4
created on an empty database produced 68 findings in five categories. The
bootstrap exception covers 42 fail-on-existing-object statements, 12 bounded
integer fields, 6 indexes built before traffic and 8 timeout warnings covered
by the migrator connection settings. These exceptions do not extend to later
SQL. Static inspection cannot prove that old business operations remain valid.

For Preview, exercise affected upgrades with the target program on a disposable
copy. The first PostgreSQL release also uses the offline cutover proofs.
After declaring a Production baseline, run its Runtime and corresponding
journey against a disposable upgraded copy. Include an old write, a new write, an old read and
update, and a cold restart. Check that new fields survive. Never point a proof
at Production. The latest nightly journey covers the current checkout only.

## Upgrades and recovery

The installer reuses the stopped backup manifest. It checks the original
deployment ID, Redis scope, migration rank and applied history prefix against
the running target. XA LLM can additionally confirm the identity of a previous
accepted call using its indexed history API. The V10 account conversion and
V12 price cutover have their own prerequisites. Application migration proofs
and restore rehearsals verify business data. The deployment report covers
the listed checks only and cannot establish row-by-row preservation.

Use the migrator with the intended deployment identity and scope. Record the release, schema, database identity, Redis scope, access changes, external key version and the corresponding Worker and ingress settings. Close admissions and stop the previous process for a cutover. Check that the current run marker was cleared.

```sh
python3 tools/xa_mass_db.py check
python3 tools/xa_mass_db.py plan-accounts
python3 tools/xa_mass_db.py backup /private/recovery-001
python3 tools/xa_mass_db.py backup-scope /private/runtime.scope
python3 tools/xa_mass_db.py migrate
python3 tools/xa_mass_db.py verify
```

The backup command takes a PostgreSQL custom dump, checks its archive directory and records a checksum. The recovery manifest includes the ordered Flyway history and checksums, validated rank, minimum Runtime contract, deployment and scope. Restore compares these fields and runs the packaged Java verifier against the restored database. A retained run marker remains subject to explicit reconciliation. A verification failure leaves the target closed to traffic for inspection. A dump alone covers only PostgreSQL. Test recovery against a separate empty target using the same logical deployment identity and key version. Set the target URL before running `python3 tools/xa_mass_db.py restore /private/recovery-001`. Never connect the restore rehearsal to the original live Redis scope. Verify access revocations and real business operations before opening ingress.

A dedicated session holds the deployment advisory lock alongside a durable run ID. A normal close stops admission and the business pool, clears its own run ID and waits for PostgreSQL to confirm the session lock release. This permits immediate restart without waiting for socket cleanup. Uncertain ownership closes new admissions and initiates shutdown. A crash or an online backup can leave a marker. Confirm that the original process cannot resume, check the stored ID and verify all bindings before using `python3 tools/xa_mass_db.py release <stopped-run-id>`. Never use this to force a live takeover. This is single-process protection with bounded detection time, without cross-host fencing.

Before admitting real traffic a stopped installation may return to its verified original recovery point. Once traffic or configuration changes have been accepted, prioritize forward repair. Keep ingress closed if returning to a previous program or backup would resurrect revoked credentials, lose usage or invalidate current Redis or supply identities.

## Reproducible checks

Run `python3 distribution/server/postgres_proof.py <server-jar> <private-log-dir>` in a Linux test environment with PG 17 tools and local Redis. The proof owns an ephemeral PG cluster to terminate a session and restore into an empty database. Its only Redis writes use a unique test scope. The standard XA LLM proof accepts `--import-from` with the verified #345 Runtime archive. `postgres_legacy_proof.py` accepts `--release` with the published v4.29.0 archive. Both run inside the existing private network proof with synthetic upstreams.

## Development evidence

The first PG 17.12 rehearsal on WSL Ubuntu used Java 21, a local Linux temporary
data directory and the migration branch under development. The tested ZIP preceded
the final packaging and documentation edits. These component results do not attest
to the final PR artifact or to a live deployment.

| Workload | Observation |
| --- | --- |
| One million synthetic calls over 90 days, 100 users | 709,574,656 bytes including indexes |
| 200 calls/s for 30 s then 1,000 calls/s for 30 s | 36,000 observed, no drops, 429 ms visibility P99 |
| Per-user 7 / 30 days, 20 queries each | 10 / 24 ms P95 |
| Global 7 / 30 days, 20 queries each | 437 / 1,910 ms P95 |
| Global 90 days | 4,491 and 5,082 ms |

The call table occupied 455,114,752 bytes. The message and user/time indexes
were the two largest at 88,596,480 and 72,146,944 bytes. Keep their point
lookup and scope filters in view when considering another index. This study
used the application writer and query code. It does not measure model throughput.

The initial concurrent expiry proof found a missing row after authorization
under read committed. The repeatable-read fix passed the original counterexample.
The v4.29.0 proof rejected an ambiguous additional channel. The first reapproval
attempt conflicted with an existing pending approval. After explicit removal
and review, a request issued immediately at reconnection returned 504. The
successful run waited for the original Worker IDs, connection and observed
scheduling eligibility. This does not establish an immediate recovery deadline.
