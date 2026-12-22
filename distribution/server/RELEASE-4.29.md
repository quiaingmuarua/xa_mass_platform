# XA Mass v4.29.0 · Distributed Model Supply & Host Management

分布式模型供给、远程实例管理与流式执行

## What changed

- XA LLM organizes model access by group. Each member has one group.
  Personal keys inherit its explicit models and per-maker channels. The
  workspace separates consumption records from operator traces.
- Administrators can discover and manage participating remote Hosts through
  targeted Task RPC. The Host keeps its credentials, upstream targets and
  account creation local. Stop and drain an account before editing its
  model subset or shared capacity. Enable it explicitly after saving.
- The workspace adds an offline model catalog, Magpie onboarding, instance
  cooldown and optional quota protection. Review upstream access and
  observation separately from granting authority to change capacity.
- Inference Tasks can rotate on a single active Runtime. Streaming Worker
  Managers bound concurrent starts on virtual threads. An optional dedicated
  Runtime profile enables virtual HTTP threads, 2,048 sessions and a 4 MiB
  aggregate output queue. Review memory, gateway limits and shared
  applications before enabling it. A managed 100-slot Host needs at least
  101 Worker WebSocket connections.
- The independent Java Messages client and two-Host proofs cover native
  delivery, tool history, channel isolation, borrowing and verified receipts.

## Promotion

Run the full manual Proof CI on the final main commit. Require every job
including Chat Provider and Chat Release Consumer. Run
`.github/scripts/prepare_release.py --check` before pushing the exact tag.
Check the Draft against the tested Runtime, Worker SDK, Worker Simulator,
LLM Worker Host, both reference image archives and six checksum sidecars.
Deploy only published assets. The standalone Java Host needs Java 21.

## Upgrade from 4.28

This path keeps existing platform login and trusted external Basic Hosts.

1. Read the operation log and run this tag's `upgrade_host.py preflight`.
   Verify release and configuration fingerprints, activation, SQLite and
   both inventories. Resolve pending acceptance first. For a passed prior
   upgrade verify its archived evidence before running its scoped cleanup.
2. Keep users, login credentials, scope, data directories, Worker identities,
   TARGET dimensions, inference channel, inventory target, model names,
   permissions and upstream credentials. Back up private definitions and
   managed supply including their local keys. Quiesce inference. Run one
   active Runtime per scope. Leave both external Host binaries in place.
3. Use the published Runtime ZIP, checksum, release and Proof coordinates
   with `upgrade_host.py upgrade --chat-external-host --dry-run`. Omit
   `--llm-config`. Inspect the ingress changes, validate Nginx using its
   actual service parameters and apply the same upgrade without dry run.
   Do not combine model renames, group conversion, quota enforcement,
   remote management or capacity tuning with this switch.
4. Keep the recovery point. Reconcile installed Runtime pins. Run
   `verify_upgrade.py --llm-deployment /etc/xa-mass/deployment.json --check-nginx`
   with the existing administrator and fleet expectations. Check both
   sites, login, discovery, the disabled Manager entry, protected supply
   and both verified Worker inventories. Exercise self-hosted Messages
   and Playground, correlate Usage by Message ID and run the standing
   fleet canary. Record acceptance only after all checks succeed.
5. If activation or verification fails, keep traffic quiescent, use the
   pending upgrade's rollback, restore matching protected directories
   where changed, reconcile pins and recheck the previous service. Never
   clear the retained scope. After successful acceptance archive redacted
   evidence, update the Hourly baseline and use only scoped cleanup.

## Separate opt-ins

- If personal consumption was already enabled, back up the user directory,
  definitions and the full protected consumption directory before switching.
  Existing v1 grants or keys block personal access until an explicit
  `xa.mass.scenarios.llm.consumption.retire-legacy-access=true` cutover.
  This retires those grants and personal keys, preserves remote approvals
  and leaves platform login intact. Remove the flag, assign groups and
  issue fresh keys before reopening. Restoring v1 can reactivate old keys.
- Remote management requires matching Host software and Provider
  authentication on both groups. Basic identities do not transfer.
  Retain trusted Basic operation until a separate identity cutover.
- Consult the packaged XA LLM deployment guide before adopting Host-local
  channels, cooldown settings, rotation or the high-concurrency overlay.
  Back up the protected store and its master key before first adoption.
  Restore the matching store and Runtime together on downgrade.
