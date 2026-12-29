# XA Mass v5.5.0 · Independent upgrade handoff

Use the verified Runtime ZIP, its DEPLOY.md and the existing host configuration.
The forward-upgrade baseline is v5.4.0. Retain the PG 17 deployment binding,
Redis scope, all original secrets, Host identities and recovery points.
No new schema migration is required for this change.

- Run the target launcher with deploy --dry-run. Read the proposed changes,
  operating baseline and any required inputs before entering maintenance.
- To request automatic member verification configure a dedicated disabled
  member, an observation-only group, approved channel and both exact models.
  Review the operation-specific JSON template. Supply a private --inputs file
  only after obtaining explicit authorization. Keep manual verification for
  existing installations without that configuration.
- Rerun the original target after interruption. Do not repeat an uncertain
  inference or wallet action. Check the persisted receipt and cleanup state.
- Check saved and effective Batch Checks configuration. The HTTPS gateway
  accepts the explicit activation endpoint. Deferring first Key creation opens
  the model workspace. Existing login and invitation choices are preserved.
- On normal completion check the reported binding, acceptance and open ingress.
  Verify public reachability independently. The standing-fleet job and periodic
  operational reports are independent of release installation.

This release includes a machine-readable receipt and matching checksum.
The release and package metadata identify the exact source and target artifacts.
