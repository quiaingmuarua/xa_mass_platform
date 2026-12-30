# XA Mass v5.6.0 · One member account across Projects

The forward-upgrade baseline is v5.5.0. Use the verified Runtime ZIP and its
DEPLOY.md. Keep the PostgreSQL 17 binding, Redis scope, secrets, existing Host
identities and original recovery point.

PostgreSQL V17 converts operator accounts to member in place and raises the
minimum Runtime contract to 10. Earlier binaries cannot serve the upgraded
database. Restore the original recovery point if recovery requires the old
version. Sign in again after the restart.

- Use member in new account requests and initialization seeds. The operator
  role ID is retired. An empty Project list grants no business access. A
  chat-only member can use XA LLM within the existing application policy.
  Other Projects admit their own operations within the platform template.
- Before maintenance, run deploy --dry-run. Remove the operator entry from
  users.role-permission-grants-json in the target host configuration. Keep
  the installed runtime.yaml intact. Review requiredMemberGrants and supply
  the exact eligible user IDs in users.member-permission-grants-json for
  runtime.view, batch-checks.configuration or batch-checks.diagnostics.
  Upgrades from before V10 include the supplier split in this check.
  XA LLM member creation requires chat.use on the member template. Resolve
  any conflicts and repeat the preview before switching.
- Read effectivePermissions on saved users and the current role on /me.
  /roles describes templates. Changing a member's Projects preserves the
  account, login methods, wallet, customer relationships and Key history.
  Application groups, individual Key revocations and usage limits still apply.
  A role change on a named member returns HTTP 409 code 18031. Apply the
  removal of the named host grant first. Suspension and revocation remain
  available. Console groups restricted roles under 高级角色.
- Check the installation receipt, business acceptance and reopened ingress.
  Resume the same operation after interruption. Never repeat an uncertain
  inference or wallet action. See tools/POSTGRESQL.md for recovery.
