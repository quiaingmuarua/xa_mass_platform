# XA Mass 4.17 public runtime acceptance

The candidate Runtime, Worker SDK and Simulator ZIPs come from a complete
manual Proof CI on the release commit. Android applications are built from
that commit against the verified SDK. Each run records its actual endpoint
and APK identity.

Scenario activation and startup validate required Pool and selector names
against the current Matching catalog. A Pool registered online can therefore
serve an activated Batch Checks check and is visible on the next startup.
Registered Group events and host feedback dependencies keep their existing
Owners.

## Retained-scope upgrade

Use the existing [Release Preview upgrade procedure](../../doc/guide/operations/deploy.md#release-preview)
and the published Runtime ZIP/checksum pair. Record the previous deployment pin,
ingress, Group metadata, active Batch Checks fingerprint and RPC coordinates.
Back up the current runtime configuration and SQLite databases before switching
the service. Keep the existing data scope, Provider admission Group, users,
credentials and channels. The 4.17 acceptance uses the existing schema.
Retain the previous installation and recovery point through public acceptance.
Run `upgrade_host.py upgrade --dry-run` with the verified archive and its
published digest first. For the deployment supply the active
`--batch-checks-config`, the successful manual `--proof-run-id`,
`--proof-attempt` and `--proof-job-count`. Retain both deployment records
and the Batch Checks document in the recovery point.

## One-time setup

Use an administrator to run the packaged external caller's
`configure-registration` against the existing Provider Group. Preserve its
attributes and invoice event; add `extension.worker.provider.registration`.
Register the `provider-registration` TARGET Pool with the Worker dimension
`checkProfile`. Save the new `provider-registration` entry using the current
Batch Checks document fingerprint and activate that saved document. It uses
`registration-v1`, one number per Item and unit price 1. Confirm the operator
can see its effective Group, Pool, selector and event. Resolve any unrelated
pending configuration before applying the change. The invoicer's sole
`staging-rpc` grant and the canary's funded Batch Checks account retain their
existing roles.

## Public cutover

1. Verify the deployed release, service readiness, Provider endpoint and
   standing fleets. Pin the protected deployment record to that release and
   commit. Keep the existing invoice Task ID and blue/amber Worker aliases.
2. Dispatch **Public Runtime Acceptance** once in hourly mode and twice in
   nightly GCP mode on separate runners. Compare Task, Pool and Worker
   identities. Both nightly runs must show new finite Tasks, the restricted
   Items outstanding while ordinary work completes, and the same Android
   identity completing those original Items after restart. Verify each
   original debit and all three exports for each Task.
3. Switch both schedules together after the manual receipts pass. Record
   one actual scheduled hourly and one actual scheduled nightly receipt.
   To revert to 4.16, pause new mixed submissions and let accepted Tasks
   finish. While 4.17 is serving, remove only the new check from the current
   document using the observed fingerprint and activate it. Verify the standing
   checks and original invoice channel. The 4.16 startup verifier cannot admit
   the dynamically registered Pool as a Scenario dependency. Then restore the
   matching installation, deployment pin and previous schedule. Keep Task
   history and credit transactions that were written during acceptance.
