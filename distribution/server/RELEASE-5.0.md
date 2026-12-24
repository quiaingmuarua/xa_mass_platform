# XA Mass v5.0.0 · PostgreSQL and reproducible deployment

平台业务数据统一迁入 PostgreSQL 17，首次升级需要停机导入和逐项核对授权。完整 Runtime ZIP 提供部署、验收与恢复工具。升级前请阅读随包 DEPLOY.md 和 tools/POSTGRESQL.md。

**Breaking storage upgrade.** Every full Runtime now needs PostgreSQL 17 and Redis.
The first cutover from 4.29.0 requires a stopped, explicitly verified import.
Allow a maintenance window. Do not point a 5.0 Runtime at old data paths or
initialize accounts over an existing deployment.

## What ships

- PostgreSQL holds platform users, grants, Projects, dynamic Pools and refill
  policies, finite Task archives, Batch Checks configuration, XA LLM definitions,
  groups, personal keys, approvals, built-in supply, prices and Usage.
- Redis keeps the original scope, registrations, active execution and credit
  state. Scheduling, Worker claims and private input delivery keep their existing
  authority. Independent Workers, Hosts and SDK clients need no database login.
- XA LLM records one asynchronous historical fact per call and aggregates it on
  demand. Prices are optional USD reference values per million tokens. No balance,
  purchase cost, payment, agent account or historical price backfill is included.
  The old process's in-memory Usage does not become durable history.
- Platform-held upstream credentials use an independent 32-byte master key.
  Remote credentials stay on the original Host. New personal keys select authorized
  channels. A model price change does not revise access or recalculate old usage.

## Get the verified assets

Check all six SHA-256 sidecars against the corresponding Runtime, Worker SDK,
Worker Simulator and independent LLM Worker Host ZIPs and two Qwen reference
image archives. Promote exactly the full manual Proof bytes and verify the
standalone and reference consumer receipts. The two images are only required
for the reference installation. A compatible existing Host with verified
channel and delivery evidence can stay installed.

Extract the Runtime ZIP into its own directory with unzip. Follow DEPLOY.md,
templates/deployment.yaml and tools/POSTGRESQL.md in that directory. The
standard target is one dedicated Linux installation with systemd, Nginx,
Java 21, Python 3.10+, PostgreSQL 17 client tools and Redis CLI. Installation
needs no Git checkout or package registry.

    ./xa-mass deploy --version v5.0.0 --config /etc/xa-mass/deployment.yaml --dry-run
    ./xa-mass deploy --version v5.0.0 --config /etc/xa-mass/deployment.yaml
    ./xa-mass status --config /etc/xa-mass/deployment.yaml

For a new empty installation provision the independent database, roles and
secrets and create the administrator seed once. An upgrade uses existing
credentials. Never regenerate the master key on upgrade.

## First cutover from 4.29.0

1. Record service identities, ingress limits and ACME renewal, current task
   channels, affinities, candidate counts, leases, effective roles, Projects,
   Pool bindings, Worker identities, Host declarations and key scopes. Stage
   dedicated clean service names, installation and configuration roots. Stop
   scheduled callers, restrict traffic and drain work. Keep authenticated
   management available for acceptance. Verify the previous process is stopped
   and retain consistent recovery copies, including Redis recovery evidence
   and independently protected keys.
2. Checkpoint the old SQLite sources. Keep the effective user source, saved
   Batch Checks document, definitions, consumption and managed supply together
   in the private offline inventory. Provide the full original static model
   list with its aliases, allowed users, usage constraints and default model.
   Use null for absent persistent Usage. Use the packaged inspect-source,
   plan-import, import and verify-import commands in order with the reviewed
   digest and a new empty database. Preserve Pending history without publishing it.
3. Require exact per-user and per-key model and channel equivalence. If a
   static allowlist restricted only some group members, supply an explicitly
   reviewed split policy. Keep the group identities and recommendation, use
   selected grants, omit dormant model references from grants and retain the
   original declarations in the recovery point. Stop on any unprovable change.
   Never reissue credentials to get past an import failure.
4. Retain the reviewed offline copies for the installer's takeover verification.
   Keep the original scope, Group admission, endpoint addresses, capacity and
   Service Task coordinates. Supply the reviewed Worker inventory and enable
   verify-after-restart. Run deploy from the verified package. Keep old paths
   private and outside the new service's access.
5. Pending approvals convey no access. Where required, stage the independent
   5.0 Host on its original machine. Preserve Host and instance IDs, provider
   login, secrets, model exits and replica order. Validate strict definitions
   locally with --check --channel-review. Review only the intended channels
   using the authenticated deployment identity. Remove a superseded pending
   approval before confirming the verified replacement. Reconnect with fresh
   properties. Check every intended Manager separately where enabled.
6. While public access is restricted, check original accounts, roles, Provider
   grants, Groups, historical exports, Batch Checks, Messages, instance states
   and exact active and recovery identities. Use an authorized ordinary
   member for one Native stream and one browser Playground stream on the
   same temporary personal key. Never replay an uncertain submission. Check
   both terminals, channels and historical facts. Revoke the temporary key
   and verify refusal. Reconcile any temporary acceptance account with its
   original state before reopening.
7. Rerun deploy with the two Message IDs and operation ID in the private
   evidence file. At RESTART_VERIFICATION_REQUIRED restart only the new Runtime
   unit. Recheck identity, PG ownership, configuration and Worker recovery.
   Rerun deploy to verify the original committed records and open traffic.
   Confirm a no-change run, public authentication and the standing fleet
   canary. Update deployment pins separately from independent Host and kit
   versions. Refresh hourly evidence offline before any authorized resumption.

## Recovery

Before new writes, an operator may restore an explicitly verified stopped
recovery point after confirming the old process and data identities. Keep
the failed target intact. After configuration or traffic changes, prioritize
forward repair. An old copy could restore revoked access or lose real calls.
Do not automatically restore, downgrade PG, clear Redis or run two owners.
For disaster recovery use a fresh database, validate ordered migration
checksums and the deployment binding, and test the independent master key.
Do not run a second Runtime against the live scope. Preserve applied migrations
forever and require deployment evidence before retiring a compatibility contract.
