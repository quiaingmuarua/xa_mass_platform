# XA Mass v5.1.0 · WorkerGroup grants and XA LLM operations

从 v5.0.0 升级时复用 PostgreSQL 17、Redis Scope 和原部署配置。安装器将供给用户的注册资格按原部署开放的 WorkerGroup 转换。工作台区分历史登记、当前供给和远程管理，说明模型调用被拒绝的具体原因。建议在维护窗口内使用目标包的 DEPLOY.md 完成升级。

## What changes

- Administrators grant Worker registration by WorkerGroup. Existing registered
  Workers retain their identity. Withdrawing a group stops new preparation.
  Revoke a platform key to deny new authenticated connections, or withdraw
  the specific XA LLM approval to end trust in a channel.
- The Provider workspace separates unassociated registrations from current
  supply. A Host can serve inference with remote management off. The workspace
  distinguishes missing access, disabled management and an empty Manager list.
  Model admission diagnostics identify Key, group, channel and client constraints.
- Simplified model and supply management, a deployment snapshot for model
  reference prices, and fresh HTML entry pages support routine upgrades.
  New calls use the selected snapshot. Old Usage records keep their recorded
  values. Unknown rates remain unpriced. Estimates do not charge accounts.
- The Runtime ZIP includes the installer, maintenance tools, templates and
  DEPLOY.md. The Worker SDK, Simulator, external LLM Host and both reference
  Qwen images are separate assets. No coordinated external Host upgrade is
  required for an existing compatible v5.0.0 Provider installation.

## Upgrade an existing v5.0.0 deployment

1. Verify the Runtime ZIP against its trusted SHA-256 and check the version
   and commit in manifest.json. Unzip to a new, executable package directory.
   Preserve the existing service names, installation and configuration roots,
   database, independent master key, Redis scope and Worker coordinates.
   The 4.x offline import and initial administrator seed do not run again.
2. Confirm the old operation is complete. Check the old Runtime configuration,
   the actual Provider groups, supply identities, previous calls and ingress.
   Keep a recovery copy of the configuration and any local service overrides.
   Follow DEPLOY.md for the one-time v5.0.0 systemd credential override.
   For Preview, enable applications.llm.refresh-model-reference to fetch and
   pin the validated models.dev snapshot before Drain. Offline installations
   use the bundled snapshot by default.
3. Run from the verified package. Substitute your existing configuration path.

       CONFIG=/etc/xa-mass/deployment.yaml
       ./xa-mass deploy --version v5.1.0 --config "$CONFIG" --dry-run
       ./xa-mass deploy --version v5.1.0 --config "$CONFIG"
       ./xa-mass status --config "$CONFIG"

   V5 creates per-group grants. The installer uses the previous deployment's
   groups and clears the legacy boolean on confirmation. V6 preserves prior
   withdrawals by returning those old channel approvals to pending review.
   Do not grant new groups on the assumption that a Host name proves identity.
4. For XA LLM expect pending_acceptance while normal traffic is restricted.
   Check administrator login, both Provider panes, actual Worker connections,
   expected approvals, groups, model access and existing Usage. Use an
   authorized member and the same personal Key for one Native request and
   one streaming Playground request. Store the two Message IDs and the current
   operationId in the private calls.json described in DEPLOY.md. The installer
   issues no inference. Never replay a request with an uncertain result.
5. Rerun the same deploy to confirm the live receipts and committed history.
   Follow the optional restart check only when explicitly enabled. Verify
   the public sites, revoke temporary credentials, and repeat deploy to check
   NO_CHANGE with a stable process and no additional calls.

## If an upgrade stops

Read the status, correct the reported cause and rerun the same command.
An interrupted grant conversion can continue against the same stopped source
and verified recovery point. Keep admission restricted if a check is missing.
Preserve the database and Redis scope. A v5.0.0 binary cannot represent
per-group grants. Prefer a forward fix and never restore previous permissions
over new revocations or overwrite newly recorded Usage. See tools/POSTGRESQL.md
for database operations and the limits of a recovery point.
