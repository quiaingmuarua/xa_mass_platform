# XA Mass v4.28.0 · Model Access & Personal API Keys

全局模型定义、个人消费密钥与多渠道模型接入

## What changed

- Register model makers, actual models and API channels independently of
  Host deployment. A Host can reference a channel and explicitly adopt a
  mapping revision. A definition alone neither publishes a model nor
  supplies a Worker.
- In optional personal consumption mode, grant users access to channels.
  Each personal key selects one channel per chosen maker. Requests require
  both the authorized actual model and a qualified route for that channel.
  A busy or unavailable channel cannot redirect prompts to a different one.
- Set up model discovery and Messages with the workspace guide. Optional
  Desktop mappings give each maker a separate client namespace. Existing
  Native aliases remain independent. Check client compatibility and model
  permissions before relying on a mapping.
- The workspace guides administrators through Provider onboarding and lets
  users choose, configure and revoke their own personal keys. Revocation
  prevents new use and leaves historical Usage intact.

## Promotion

Run full manual Proof CI on the final main commit. Require every job,
including the independent Chat Release Consumer, to succeed. Run
`.github/scripts/prepare_release.py --check` for this tag and commit.
Verify the four ZIPs, two Provider image archives and six SHA-256 sidecars
in the Draft against the tested artifacts. Deploy published assets only.

## Upgrade from 4.27

The default upgrade preserves platform login for inference. Global
definitions, personal consumption and managed supply are separate opt-ins.

1. Read the host operation log and run this tag's `upgrade_host.py preflight`.
   Check the installed release, configuration fingerprints, recovery point,
   external inventories and verified Worker identities. Retain the scope,
   SQLite data, users, model permissions, input limits and credentials.
2. For the existing external Basic installation keep both external Hosts
   and the current TARGET dimensions. Run `upgrade_host.py upgrade` with the
   published Runtime, checksum, Proof coordinates, `--chat-external-host`
   and `--dry-run`. Omit `--llm-config`. Review the rendered ingress for
   `/llm/keys`, management, Playground and Desktop routes. Validate Nginx,
   then apply the same upgrade without the dry-run flag. Run one Pacer per
   scope and keep the rollback point.
3. Reconcile installed release pins. Run `verify_upgrade.py --llm-deployment`
   with the deployment record and `--check-nginx`. Verify both site entries,
   discovery with existing credentials, external connections, self-hosted
   model calls, Playground, personal Usage and the standing fleet canary.
   On failure roll back the pending activation and reconcile the pins.
   After acceptance archive redacted evidence and update the Hourly baseline.

## Optional personal consumption cutover

Plan a separate maintenance window. Enable global definitions on one
Runtime, assign makers and explicitly adopt references on participating
Hosts. Use matching Host and ingress releases. Remote qualification requires
an authenticated Provider WebSocket and administrator approval of the
provider account, Host and local channel. Basic connections do not qualify.

Drain calls before adding the required `apiProvider` dimension. Use a fresh
isolated scope for that TARGET schema and retain the prior state for rollback.
Platform keys still sign in to the workspace. External discovery and Messages
now require personal keys. Grants start empty. Migrate clients and automation,
then verify the selected channel and the denial of cross-channel delivery.

Back up each private store with its matching key while stopped. First
activation locks existing maker assignments. Saving Desktop mappings
upgrades the definitions document to v2. Older readers reject v2 even after
all mappings are cleared. To roll back, restore compatible configuration,
scope and definition files together. Reconcile grants and revoked keys before
restoring any authorization state. See `xa-llm/deployment/README.md` at this tag.
