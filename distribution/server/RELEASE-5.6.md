# XA Mass v5.6.0 · Unified members, wallet reconciliation and metering evidence

The forward-upgrade baseline is v5.5.0. Use the verified Runtime ZIP and its
DEPLOY.md. Keep the PostgreSQL 17 binding, Redis scope, secrets, existing Host
identities and original recovery point.

PostgreSQL V17–V19 convert operator accounts to member in place (contract 10),
add platform wallet period reconciliation (contract 11), and add unified LLM
usage metering and per-instance daily rollups (raising the minimum Runtime
contract to 12). Earlier binaries cannot serve the upgraded database. Restore
the original recovery point if recovery requires the old version. Sign in again
after the restart.

- **V17 unified members:** Use member in new account requests and initialization
  seeds. The operator role ID is retired. An empty Project list grants no
  business access. A chat-only member can use XA LLM within the existing
  application policy. Other Projects admit their own operations within the
  platform template.
- **V17 pre-maintenance check:** Before maintenance, run deploy --dry-run.
  Remove the operator entry from users.role-permission-grants-json in the target
  host configuration. Keep the installed runtime.yaml intact. Review
  requiredMemberGrants and supply the exact eligible user IDs in
  users.member-permission-grants-json for runtime.view,
  batch-checks.configuration or batch-checks.diagnostics. Upgrades from before
  V10 include the supplier split in this check. XA LLM member creation requires
  chat.use on the member template. Resolve any conflicts and repeat the preview
  before switching.
- **V17 account behavior:** Read effectivePermissions on saved users and the
  current role on /me. /roles describes templates. Changing a member's Projects
  preserves the account, login methods, wallet, customer relationships and Key
  history. Application groups, individual Key revocations and usage limits still
  apply. A role change on a named member returns HTTP 409 code 18031. Apply the
  removal of the named host grant first. Suspension and revocation remain
  available. Console groups restricted roles under 高级角色.
- **V18 wallet reconciliation (contract 11):** Confirm the effective Usage
  reporting zone (default Asia/Shanghai) before first startup and preserve one
  stopped recovery point covering wallet and application tables. After
  switching, platform wallet managers can inspect 钱包对账 to verify opening
  balances and activation time without replaying charges.
- **V19 unified metering evidence (contract 12):** Drain the Usage Writer before
  migrating and preserve existing call history. Older calls retain their
  recorded prices and unknown final counters; background rollup rebuild
  publishes recent dates first and exposes progress under 使用情况 → 业务对账
  and `/api/v1/llm/usage/storage`. No manual repricing or extra live test
  purchase is needed.
- **External Worker Hosts:** Compatible v5.5.0 independent LLM Host JARs require
  no replacement when unchanged; confirm original fleet reconnection after the
  Runtime switch.
- Check the installation receipt, business acceptance and reopened ingress.
  Resume the same operation after interruption. Never repeat an uncertain
  inference or wallet action. See tools/POSTGRESQL.md for recovery.
