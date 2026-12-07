# XA Mass 4.11 release and upgrade contract

Status: current 4.11 release input. Published artifacts remain immutable. Actual
host installation state belongs to the host records reached through the
[Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.11.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.11.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof (covering all 15 Proof CI jobs including SMS
Reception Preview), then promotes those same three Runtime/SDK/Simulator ZIPs
and their three SHA256 sidecars. Manifest schemas are 6/1/3. Published
candidates are not relabeled or rebuilt on GCP. Publication and deployment are
separate recorded facts.

## 4.11.0 Batch Checks hot activation, default Project retirement and TargetPool Staging Canary

4.11.0 delivers:

- **Batch Checks live configuration hot activation (`#187`)**:
  - Saving Batch Checks configuration through `/api/v1/batch-checks/configuration`
    now verifies host dependencies (registered `WorkerGroup`, declared `eventCode`,
    and enabled Pool/Query capabilities) and atomically hot-activates the updated
    `Catalog`, `ProjectDirectory` Group bindings and `WorkerMatching` route
    snapshot in memory without requiring a Runtime restart.
- **Breaking retirement of the `default` Project and `workerGroupSource` (`#188`)**:
  - Retired the hardcoded `"default"` Project ID and `workerGroupSource` across
    Server, Kernel/Pacer/Matching contracts, frontend, tests and examples;
    `ProjectDefinition` rejects `projectId == "default"` and empty
    `workerGroupIds` at startup.
  - Migrated the Staging Hourly Canary from Python to a standalone Java 21
    Runtime SDK client (`distribution/server/src/stagingCanary*`, `#186`, `#188`).
- **Restricted TargetPool RPC Staging Canary (`#189`)**:
  - Switched the Staging Hourly Canary RPC path directly to the explicit
    non-exclusive `staging-rpc` Project sharing `staging-java-workers` and the
    restricted `staging-batch-target` TargetPool alongside `batch-checks` (which
    retains `exclusiveInputOwner = batch-checks`), enforcing explicit dual-bucket
    `refill` (`CN/wifi` and `US/5g`), complementary cohort routing against Batch
    Checks, and independent `workerId` + registration oracle verification on
    every RPC Result.
- **CI hygiene (`#185`)**:
  - Removed an invalid matrix reference in `worker-loaded-recovery.yml`.

### Breaking upgrade constraints from 4.10.0 (Release Preview cutover)

Upgrading an existing 4.10.0 Release Preview Runtime to 4.11.0 retains the
existing Redis scope (`profile_long_preview_4_4`), SQLite finite Task history
database (`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite
control-plane user directory (`/var/lib/xa-mass/control-plane.sqlite`, schema 1,
WAL), credit accounts, gateway credentials and standing Worker Hosts
(`persistent-workers` + `staging-java-workers`). Because 4.11.0 retires the
`"default"` Project ID and empty `workerGroupIds`, apply these host updates
during the upgrade window:

1. **Host configuration Project cutover (`/etc/xa-mass/runtime.yaml`)**:
   - Replace the retired `- project-id: default` (`worker-group-ids: []`) entry
     under `xa.mass.project-assembly.projects` with the explicit non-exclusive
     `- project-id: staging-rpc` entry declaring `worker-group-ids: [staging-java-workers]`,
     while retaining `performance-consumer` (`performance-a`, `performance-b`)
     and preserving file ownership and permissions.
2. **Nginx staging ingress re-render from the 4.11.0 Runtime ZIP**:
   - `upgrade_host.py` automatically renders `/etc/nginx/nginx.conf` from the
     immutable 4.11.0 archive's `examples/staging-ingress` using
     `/etc/xa-mass/ingress/deployment.json`, verifies zero `nginx -t` warnings
     and reloads Nginx.
3. **Post-start operator grants and TargetPool RPC channel cutover**:
   - Existing `control-plane.sqlite` rows containing historical `"default"`
     grants do not block Runtime startup; after Runtime readiness, update the
     `canary` operator's Project grants via the admin User Directory API to
     `["staging-rpc", "batch-checks"]`.
   - Provision the raw RPC channel via `POST /api/v1/tasks/rpc` with
     `projectId="staging-rpc"`, `workerGroupId="staging-java-workers"`,
     `ownerUserId="canary"`, and explicit `staging-batch-target` `refill`
     targets for both `{"country": ["CN"], "networkType": ["wifi"]}` and
     `{"country": ["US"], "networkType": ["5g"]}`.
   - Update the `release-preview-load` GitHub Environment variable
     `STAGING_CANARY_RPC_TASK_ID` to the newly minted `taskId`.
4. **Post-upgrade smoke, fleet & canary verification**:
   - Run `verify_upgrade.py` (checking loopback readiness/Prometheus, public
     `/batch-checks=200`, `401`/`403`/`404` boundaries, `worker-pools/summary`,
     dual SQLite `PRAGMA quick_check=ok`, standing fleet convergence
     `persistent-workers >= 1000` / `staging-java-workers >= 200`, and zero
     `nginx -t` warnings).
   - Trigger and confirm `staging-hourly-canary.yml` passes against live 4.11.0
     (both `staging-rpc` `staging-batch-target` RPC and `batch-checks`
     `staging-target-registration` on complementary `CN/wifi` and `US/5g`
     cohorts) before running `upgrade_host.py cleanup` to remove retired
     `v4.10.0` and temporary upgrade backup files.

## Published Worker consumers

Worker SDK (`schemaVersion=1`) and Worker Simulator (`schemaVersion=3`) carry no
wire-protocol breaking changes relative to 4.10.x; existing standing 4.4.2
Worker Hosts continue reconnecting without replacement (`staging-canary.properties`
retains `registrationHashDomain=app-checks/v1` while the 4.4.2 Simulator kit
remains installed on staging).

## Earlier contracts

- [4.10 release and upgrade contract](RELEASE-4.10.md)
- [4.9 release and upgrade contract](RELEASE-4.9.md)
- [4.8 release and upgrade contract](RELEASE-4.8.md)
- [4.7 release and upgrade contract](RELEASE-4.7.md)
- [4.6 release and upgrade contract](RELEASE-4.6.md)
- [4.5 release and upgrade contract](RELEASE-4.5.md)
- [4.4 release and upgrade contract](RELEASE-4.4.md)
