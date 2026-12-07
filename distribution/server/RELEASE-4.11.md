# XA Mass 4.11 release and upgrade contract

Status: current 4.11 release input. 4.11.0 is published and its retained-scope
GCP upgrade (with the breaking `default` Project retirement and `staging-rpc` /
`staging-batch-target` RPC cutover) completed on 2026-12-07; temporary
upgrade-material cleanup was confirmed at 07:50 UTC. Published artifacts remain
immutable. Actual host installation state belongs to the host records reached
through the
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

4.11.0 was published from merged commit
`e3b10b8e376ea6beee837912b79ccacd3546c990` through
[complete manual Proof 47771765715](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47771765715),
attempt 1, with all 15 jobs successful, including SMS Reception Preview.
[Promotion 47774129107](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47774129107)
promoted those exact Proof ZIPs to
[Release 4.11.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.11.0)
(Release ID `471954270`, Runtime Asset ID `844453866`).

| ZIP | SHA256 |
| --- | --- |
| `xa-mass-server-runtime-4.11.0.zip` | `3c1448178b18e588bb7b5ddfb2871dc09e1fc686786b6ff62a7e1ed5a7e463f7` |
| `xa-mass-worker-sdk-4.11.0.zip` | `1640c303301142377f6c9439d301e9a7f4fcdaf3df26ea4b7a69eb71564ab1b7` |
| `xa-mass-worker-simulator-4.11.0.zip` | `5a666ebab1d4f07d086a85d7ae507a97564833556fb3a95715e42c57739ab57d` |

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

### Accepted deployment and closeout (2026-12-07)

The 2026-12-07 GCP Release Preview upgrade (`upgrade-4.11.0-20261207T074701Z`)
completed the breaking `default` Project retirement cutover in
`/etc/xa-mass/runtime.yaml` (replacing `- project-id: default` /
`worker-group-ids: []` with `- project-id: staging-rpc` /
`worker-group-ids: [staging-java-workers]`, retaining `performance-consumer`),
then activated immutable Runtime 4.11.0 (`PID 1767304`) via
`/opt/xa-mass/bin/upgrade_host.py` while retaining `profile_long_preview_4_4`,
`/var/lib/xa-mass/task-history-4.4.sqlite` (`PRAGMA quick_check=ok`, WAL),
`/var/lib/xa-mass/control-plane.sqlite` (`PRAGMA quick_check=ok`, WAL), and
standing Ali Cloud Worker Host fleets (`persistent-workers`: `1000/1000
activeHot`, `staging-java-workers`: `200/200 activeHot`, automatic reconnect
with 0 `xa-mass` warnings/errors). Nginx staging ingress validated cleanly from
the 4.11.0 archive (`nginx.conf` SHA256
`ce02824de8862183445fb94c7ad171e0f4196ecb82fc4b3fea1a34d24df10148`, 0 `nginx -t`
warnings).

Post-start cutover & verification:
- Admin User Directory API updated operator `canary` Project grants from
  `["default", "batch-checks"]` to `["staging-rpc", "batch-checks"]`.
- Admin `POST /api/v1/tasks/rpc` provisioned the restricted TargetPool raw RPC
  channel `rpc-ef87e9061fab4770a1df557a3d18afcb` (`projectId="staging-rpc"`,
  `workerGroupId="staging-java-workers"`, `ownerUserId="canary"`,
  `staging-batch-target` `refill` for `CN/wifi` count `20` and `US/5g` count
  `20`), and `STAGING_CANARY_RPC_TASK_ID` in `release-preview-load` was updated
  accordingly.
- `verify_upgrade.py`: `passed=true` (`readiness=200`, loopback Prometheus `269`
  `xa_mass_*` lines, public `/actuator/prometheus=404`, SPA pages `/batch-checks`
  and `/runtime/*` `200`, unauth `worker-groups=401`, retired `rpc:prepare=404`,
  unauth `worker-pools/summary=401`, admin `worker-pools/summary=200` with
  `processLocal=true`, `poolCount=9`, `containsExpectedScore=false`).
- [Staging Hourly Canary Run 47774797670](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47774797670):
  passed in 56.54s against live 4.11.0 as least-privilege `operator` `canary` —
  RPC `rpc-ef87e9061fab4770a1df557a3d18afcb` verified 300/300 targeted
  `staging-batch-target` `CN/wifi` results across all 49 eligible executors
  (0/151 decoy leaks, total 5.75s across 3×100 rounds); Batch Checks
  `task-327359ebe2404e84b1f8eeb6d490e298` verified 1,000/1,000 complementary
  `US/5g` raw results & CSV exports (`all=1000`, `matched=515`, `unmatched=485`)
  across all 20 eligible executors (0/180 decoy leaks, 1,000 credits charged).
- Post-acceptance cleanup (`upgrade_host.py cleanup` at `2026-12-07T07:50:57Z`):
  removed retired `/opt/xa-mass/releases/v4.10.0`, temporary backup
  `/var/tmp/xa-mass-backup-v4.11.0-20261207T074701Z`, and `/var/tmp/stage-v4.11.0`.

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
