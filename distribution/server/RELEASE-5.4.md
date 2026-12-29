# XA Mass v5.4.0 · Accounts, shared Credits and invited access

管理员可以在 XA LLM 配置模型服务、授权成员和管理邀请。客户可以使用已绑定的
GitHub 或 Google 账号登录，创建个人 Key，设置有效期、并发和消费上限。
代理商可从自己的平台钱包向首次开通的客户赠送通用 Credits。

**从 v5.3.0 升级前请先运行在线预检。** 本版迁移账号权限和旧积分。
Batch Checks 需要重新设置美元单价并为任务所有者提供余额。旧积分只归档。
迁移后不要直接运行旧版程序。

## What changes

- Platform administrators and scoped Project managers have distinct grants.
  Worker suppliers retain registration ownership. Existing users, customer
  attribution, personal Key IDs, revocations and usage history are preserved.
- XA LLM and Batch Checks share one USD-denominated Platform Wallet per user.
  Model charging is opt-in per group. Paid usage settles alongside the original
  call record. Personal Key limits stop new paid calls after the threshold.
  Already admitted calls can exceed it. Resetting a secret preserves spend.
- Browser sessions and platform keys share the same account. External login
  is optional and needs an HTTPS origin and configured provider credentials.
  An ordinary unlinked login cannot register. Invited users confirm their
  sponsor and terms before activation. Existing installations start without
  invitation links. Direct enrollment is free to open. A nonzero welcome
  grant moves existing Credits from the agent to the customer.
- The workspace explains unbilled completions and local metering pauses.
  A pause affects new paid requests for one model, channel and output mode.

## Upgrade from v5.3.0

1. Check the target ZIP against its SHA-256 sidecar and the manifest commit.
   Extract into a fresh directory. Read `DEPLOY.md`, `tools/POSTGRESQL.md`
   and `examples/xa-llm/README.md` in that package. Keep PostgreSQL 17,
   the Redis scope, host identities, grants, configuration and independent
   secrets. Check available space for a stopped recovery point.
2. While the previous version is running, verify the original Worker inventory,
   authorized ordinary acceptance member and trusted HTTPS path. Compare
   the installed Host JARs with the release. Leave compatible healthy Hosts
   running. Use the Host ZIP's in-place upgrade procedure if needed.
3. Run the target package's preflight before scheduling downtime.

       CONFIG=/etc/xa-mass/deployment.yaml
       ./xa-mass deploy --version v5.4.0 --config "$CONFIG" --dry-run

   Review the V10 account report. Resolve mixed supplier and application
   accounts explicitly. V12 requires the old Batch Checks tasks and points
   ledger to be settled. Preserve the original login and Worker identities.
   Never clear a Redis scope, an ownership marker or an uncertain debit.
4. Keep the old service drained and the original recovery point intact
   through migration. Run the same command after any confirmed repair.

       ./xa-mass deploy --version v5.4.0 --config "$CONFIG"
       ./xa-mass status --config "$CONFIG"

   V11 starts existing groups in observation mode. V12 archives the old points
   and check configuration. Set approved `unitPriceUsd` values, activate the
   catalog and fund task owners explicitly before approving new work. Check the
   quote and charge receipt. Update Batch Checks consumers to their USD API.
   V13 begins personal Key spend tracking at upgrade without repricing history.
   V14 separates account status from credentials, keeps keyless legacy accounts
   disabled and raises `minimum_runtime_contract` to 8. V15 adds invitation
   configuration and enrollment receipts. Do not downgrade the database.
5. Verify the expected external login providers, effective account privileges,
   application settings, historical data, wallet and supply inventory. For
   authorized model acceptance, use one temporary personal Key and the same
   ordinary member for Native and streaming Playground requests in separate
   sessions. Inspect committed usage and both delivery receipts. Rerun deploy
   with its returned `--accept-calls CODE` after confirming the exact pair.
   Do not repeat an uncertain request. Follow the configured restart check.
6. Revoke temporary credentials, remove temporary grants and disable any
   dedicated test account that was disabled before acceptance. Check public
   access, external Workers and a finite Task with its actual results. Repeat
   deploy and require `NO_CHANGE`, the same PID and no new model call or
   recovery point. Preserve the migration archive and deployment records.
