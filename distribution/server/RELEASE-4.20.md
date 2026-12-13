# XA Mass v4.20.0 · XA LLM workspace and independent model supply

The standard Runtime ZIP serves the XA LLM workspace at `/llm`. The original
`/chat` link opens the Chat tab. Consumers use the existing Console login or
the XA LLM Python client with a user key, `chat.use` and Project `chat`.
Worker observations and `GET /api/v1/chat/configuration` also require
`runtime.view`. Reading the declaration creates no Task.

The Release contains the verified Runtime, Worker SDK, Simulator and independent
LLM Host ZIPs, both Qwen3 CPU image archives and their SHA-256 files. Check the
Draft against the release SHA, current complete manual Proof and the original
archive, Preview, Host and release consumer attempts. Verify the downloads
against their sidecars and consumer evidence before publication.

## New installations

Follow the standard Runtime's `examples/xa-llm/README.md`. Install the Host ZIP
and two image archives on the resource machine only. Use Java 21, Docker with
Compose and the packaged installer. A Provider key requires the deployment's
single Provider Group. An existing trusted Basic deployment keeps its own group
and credential file. Changing authentication namespaces changes Worker IDs.

## Release Preview upgrade from 4.18

Run the operator from this tag with Python 3.11+, alongside `chat_reference.py`.
Keep one operator, the current consumer profile, Redis scope and data paths.
Check the live release and operation records, running units, actual configuration
and authorization store. Keep the full user directory, keys, role definitions,
Project grants, SQLite files and original Worker registration keys. During
the offline v4.20.0 external cutover, remove only the obsolete `sms.use`
permission from the stored roles. The Console validates the returned permission
names. Keep the previous grant lists privately for rollback and guard against
overwriting intervening permission changes. Preserve
retention settings. Remove retired SMS inputs from active configuration if present,
including its Project, Pool, event, queries, refill, cache and gateway entries.
Do not replay pending SMS or convert service-owned Tasks to raw Tasks.

The staging transition uses the existing independent 4.19 Host and three Basic
replicas. Verify all three IDs, connections, model properties and real execution
on each Provider before retiring local services. Keep any unrelated Provider
Group. The platform machine needs only the published Runtime ZIP.

1. Run `preflight`, then `upgrade --dry-run` with `--chat-external-host`, the
   published tag, ZIP, SHA-256, Release and asset IDs, Proof run, attempt and
   successful job count, actor and reason. Use global
   `--backup-parent /var/backups/xa-mass`. Verify the ingress diff and Nginx
   test. The 4.18 templates and rendered units must match the installed
   companion manifest. A conflicting topology stops the transition.
2. Repeat without `--dry-run` under umask 022. The operator saves private
   configuration, checked local Redis and online SQLite snapshots, stops the
   co-located units and checks both model ports are free. It keeps the application
   declaration independently of the local services. Admin and operator receive
   the deployment permission `chat.use`. Assigned-project checks still apply.
   One Runtime runs the Pacer. The external machine keeps its own services.
3. Verify readiness, ingress, standing fleet, `verify_upgrade.py`, an independently
   checked finite Task and the Messages and Batch Checks catalogs. Use the
   existing staging acceptance account with a temporary key, revoke it after
   use and preserve existing user keys. Check the workspace and old link,
   both model receipts, Stop, subsequent dispatch and Provider counters.
   Keep browser checks in development and public acceptance. Observe the
   real five-second outcome. Verify all complete receipts. Respect reconnect
   budgets and cooldowns. Record any manual Host recovery separately.
4. A failed switch restores the previous installation and service configuration.
   After activation, while public acceptance is pending, use
   `rollback --backup-dir <this recovery point>` with the same global paths if
   required. Recheck the prior services and Workers. Keep failure evidence.
   Binary rollback does not restore Redis or SQLite over new business data.
5. On success, record Worker identity digests, component hashes, results and
   `chatExternalHost.publicAcceptance=passed` in the installation record.
   Align the installed Runtime tag and commit for the existing canary.
   Run `cleanup --keep-tag v4.20.0 --backup-dir <this recovery point>` with
   the same global paths. Only the previous installation named by this recovery
   point and that recovery point are removed. Other versions and unrelated
   backups stay untouched.
