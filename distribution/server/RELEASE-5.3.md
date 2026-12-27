# XA Mass v5.3.0 · Group pricing, customer operations and Usage reporting

本版为 XA LLM 增加用户组渠道倍率、代理商只读客户运营和用户日累计。金额以美元展示，不产生扣款。
从 v5.2.0 升级会执行 V7、V8、V9。升级前确认恢复点可用。迁移后的数据库禁止直接切回 v5.2.0。
已有 v5.2.0 外部 LLM Host 可以继续使用。先核对供给和普通验收成员，再从目标 Runtime 包执行部署。

## What changes

- The group grant for each API channel carries a multiplier. New calls
  freeze their group, standard USD price and consumption terms at admission.
  Existing grants start at 1×. Old calls keep their original evidence and
  amounts. No balances, procurement charges or commissions are introduced.
- Administrators can create read-only agents and assign new customers at
  enrollment. An agent can inspect only assigned customers. Existing
  accounts remain unassigned. Model and channel access still comes from
  user groups and personal keys.
- Personal, global and customer totals use incremental user-day counters.
  Detailed calls stay available while totals catch up. Analysis and exports
  have separate limits. The CI concurrency settings do not change deployed
  defaults.

## Upgrade from v5.2.0

1. Verify the target Runtime ZIP, its SHA-256 sidecar and the manifest commit.
   Extract into a fresh directory. Read `DEPLOY.md` and the member checklist
   in `examples/xa-llm/README.md` **before** maintenance. Preserve PostgreSQL 17,
   the Redis scope, master key, service names, Worker registration coordinates,
   credentials, tenant data and the existing deployment configuration.
2. Confirm the original services and inventory, no competing operation, and
   capacity for a recovery point. Resolve any custom role named `llm-agent`
   before switching. Do not repurpose an existing role. Check access to the
   trusted HTTPS console and a designated ordinary member with a login key,
   chat access and an enabled group granting the acceptance models.
3. Compare installed Host JAR digests with the verified Host archive.
   Healthy v5.2.0 Hosts need no restart for this Runtime upgrade. If a
   Host update is needed, follow the Host ZIP's in-place procedure one
   machine at a time. Preserve Manager and channel approval settings.
4. Use the original deployment file. Review the dry run, including the
   target database, ingress, application flags and supply requirements.
   The Preview deployment refreshes its offline model reference during
   Prepare. Confirm the snapshot date and digest before and after switching.

       CONFIG=/etc/xa-mass/deployment.yaml
       ./xa-mass deploy --version v5.3.0 --config "$CONFIG" --dry-run
       ./xa-mass deploy --version v5.3.0 --config "$CONFIG"
       ./xa-mass status --config "$CONFIG"

5. Keep the verified recovery point. V7 adds grant and pricing evidence.
   V8 protects agent and customer roles and raises `minimum_runtime_contract`
   to 3. V9 creates the daily projection and its checkpoint. Once the
   compatibility floor advances, use the new tools and a compatible binary.
   Never lower the floor, discard new usage or restore revoked credentials.
6. While normal traffic is restricted, verify the existing users, group
   grants, agent administration, stored calls, managed supply and external
   Worker inventory. Check Manager responses when configured. Inspect
   `GET /api/v1/llm/usage/storage` as an administrator. Wait for the writer
   and `rollup` to catch up before comparing totals. The first build covers
   the latest 62 report dates. Earlier calls remain in storage.
7. With authorization, use the same ordinary member and temporary personal
   key for one Native request and one streaming Playground request in
   separate sessions. Inspect both receipts and committed Usage. Rerun
   deploy and confirm the intended pair using the returned
   `--accept-calls CODE` command. For an ambiguous pair use the two
   explicit Message IDs as described in `DEPLOY.md`. Never repeat an
   uncertain request. Follow any configured restart check.
8. Confirm public access, the original fleet and any required external
   consumer checks. Revoke temporary credentials and verify rejection.
   Repeat deploy and require `NO_CHANGE`, the same Runtime PID and no
   new model call or recovery point. Keep the operation and recovery records.

If an operation stops, inspect status, correct the reported condition and
repeat the same command. Keep admission restricted if evidence is incomplete.
Do not clear ownership markers or reset PostgreSQL or Redis.
