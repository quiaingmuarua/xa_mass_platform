# XA Mass 4.12 release and upgrade contract

Status: current 4.12 release input. 4.12.0 is published and its retained-scope
GCP upgrade (with the breaking Project 2D bindings cutover and
`control-plane.sqlite` `v1` → `v2` in-place migration) completed on 2026-12-07;
temporary upgrade-material cleanup was confirmed at 17:00 UTC. Published
artifacts remain immutable. Actual host installation state belongs to the host
records reached through the
[Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.12.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.12.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof (covering all 15 Proof CI jobs including SMS
Reception Preview), then promotes those same three Runtime/SDK/Simulator ZIPs
and their three SHA256 sidecars. Manifest schemas are 6/1/3. Published
candidates are not relabeled or rebuilt on GCP. Publication and deployment are
separate recorded facts.

## 4.12.0 Project 2D bindings, control-plane management and single-Pool RPC channels

4.12.0 delivers:

- **Single-Pool RPC channels & restricted TargetPool admission (`#192`)**:
  - Enforces single-Pool homogeneity per raw RPC channel (`poolKey = "pool:<poolName>"`
    or `"none"` for empty `refill: []`) with active 4-tuple
    `(projectId, ownerUserId, workerGroupId, poolKey)` slot tracking in
    `TaskRpcChannelRegistry`.
  - Enforces zero-Redis-I/O supply-consumption consistency at `items:call`
    admission (restricted `TargetPool` channels forbid `workerId` bypass and
    require query dimensions to be covered by the channel's `RefillTarget`s).
- **Runtime Tasks exploration workbench & Project Topology / 3-tab Workers (`#193`, `#194`, `#195`)**:
  - Refined `/runtime/tasks` as the pre-Scenario exploration and verification
    workbench (two-column RPC / finite creation layout and live slot summary).
  - Introduced `/runtime/projects` dedicated Project topology page and
    streamlined `/runtime/workers` into 3 tabs (`Worker 观察`, `Group 管理`,
    `Pool 观测`) plus the shared `WorkerGroupPolicyDrawer`.
  - Scoped frontend-only CI paths cleanly in `proof-paths.yml`.
- **Breaking Project 2D resource bindings: Pool-first `poolBindings` + unpooled `targetedBindings` (`#196`)**:
  - Retired the flat `xa.mass.project-assembly.projects[*].worker-group-ids`
    startup configuration key (strict allowlist rejects it at startup).
  - Projects now declare access across two orthogonal dimensions:
    1. **Pool-first `poolBindings`**: `poolName` narrowed to explicit
       `workerGroupIds` or opt-in `allPoolGroups: true` (resolved via
       `WorkerMatchingCatalog.groupsForPool`).
    2. **Unpooled `targetedBindings`**: scheduled non-pool selectors such as
       `workerId` / `worker.phone` that execute through Kernel scheduling and
       leases (distinct from bypass-scheduling `/direct-calls`).
  - `/api/v1/projects/{projectId}/worker-groups` scopes `matching.pools` and
    `matching.functions` per Project; all Task/RPC admission paths enforce
    Project Pool and Targeted authorization with zero extra Redis I/O.
- **Runtime `/runtime/projects` Create & Edit management backed by `control-plane.sqlite` v2 (`#197`)**:
  - Upgraded `ControlPlaneDatabase` schema from `user_version=1` to `2` with
    lossless in-place migration adding `cp_projects(project_id, ordinal, definition_json)`
    while preserving existing `cp_roles`, `cp_users` and `cp_user_projects`.
  - When `control-plane.sqlite` is enabled, empty `cp_projects` bootstraps
    `xa.mass.project-assembly.projects` once atomically; administrators may
    create (`POST /api/v1/projects`) and edit (`PUT /api/v1/projects/{projectId}`)
    non-module, non-exclusive Projects (no deletion; edits apply immediately to
    subsequent requests without terminating running Tasks or RPC channels;
    hot-path reads stay zero-SQLite-I/O on the volatile snapshot).
  - Updated Staging Nginx ingress `ADMIN_OPERATIONS` to allow
    `POST /api/v1/projects` and `PUT /api/v1/projects/{projectId}` while
    denying `DELETE /api/v1/projects/{projectId}`.
  - Added `ProjectEditorDrawer` to `/runtime/projects` with Pool-first and
    Targeted rule editing, read-only guards for Scenario/module Projects and
    disabled SQLite deployments, and best-effort discovery of runtime-registered
    WorkerGroups.

4.12.0 was published from merged commit
`133eb46bd8ed23186410dd44a560bc051c989179` through
[complete manual Proof 47868039082](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47868039082),
attempt 1, with all 15 jobs successful, including SMS Reception Preview.
[Promotion 47872094866](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47872094866)
promoted those exact Proof ZIPs to
[Release 4.12.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.12.0)
(Release ID `472615701`, Runtime Asset ID `846513892`).

| ZIP | SHA256 |
| --- | --- |
| `xa-mass-server-runtime-4.12.0.zip` | `3935898e136af220d567936a800a260f636ff4f43402a0926bb7de86db5c0a74` |
| `xa-mass-worker-sdk-4.12.0.zip` | `6f7c022a691138c4ebab2d8f976744625b5ed3d37c03c70b26fa52f1a801c2ff` |
| `xa-mass-worker-simulator-4.12.0.zip` | `a2d173d89dbeee2f6a74f2065c1139665846332b2d365a557b9c3527cc67c200` |

### Breaking upgrade constraints from 4.11.0 (Release Preview cutover)

Upgrading an existing 4.11.0 Release Preview Runtime to 4.12.0 retains the
existing Redis scope (`profile_long_preview_4_4`), SQLite finite Task history
database (`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite
control-plane database (`/var/lib/xa-mass/control-plane.sqlite`, upgraded in
place from schema `1` to `2`, WAL), credit accounts, gateway credentials,
standing Worker Hosts (`persistent-workers` + `staging-java-workers`), and the
existing `staging-rpc` canary RPC channel
(`rpc-ef87e9061fab4770a1df557a3d18afcb`). Because 4.12.0 retires the flat
`worker-group-ids` Project key, apply these host updates during the upgrade
window:

1. **Host configuration Project 2D cutover (`/etc/xa-mass/runtime.yaml`)**:
   - Replace the retired flat `worker-group-ids` lists under
     `xa.mass.project-assembly.projects` before activating 4.12.0, preserving
     file ownership and permissions:
     - `staging-rpc`: declare `pool-bindings` for `staging-batch-target` (and
       `any` if enabled on `staging-java-workers`) on `[staging-java-workers]`
       plus `targeted-bindings` on `[staging-java-workers]`.
     - `performance-consumer`: declare `pool-bindings` for `any` on
       `[performance-a, performance-b]` plus `targeted-bindings` on
       `[performance-a, performance-b]`.
   - On first startup of 4.12.0, `ControlPlaneDatabase` migrates
     `/var/lib/xa-mass/control-plane.sqlite` from `user_version=1` to `2` in a
     single transaction and `SqliteProjectDirectoryStore` bootstraps those host
     Projects once into `cp_projects` without touching existing user/role rows.
2. **Nginx staging ingress re-render from the 4.12.0 Runtime ZIP**:
   - `upgrade_host.py` automatically renders `/etc/nginx/nginx.conf` from the
     immutable 4.12.0 archive's `examples/staging-ingress` (adding
     `POST /api/v1/projects` and `PUT /api/v1/projects/{projectId}`), verifies
     zero `nginx -t` warnings and reloads Nginx.
3. **Post-upgrade smoke, control-plane, fleet & canary verification**:
   - Run `verify_upgrade.py` (loopback readiness/Prometheus, public SPA & auth
     boundaries, `worker-pools/summary`, dual SQLite `PRAGMA quick_check=ok`,
     standing fleet convergence `persistent-workers >= 1000` /
     `staging-java-workers >= 200`, and zero `nginx -t` warnings).
   - Confirm `control-plane.sqlite` `PRAGMA user_version=2`, `GET /api/v1/runtime-view/worker-groups/bindings`
     reports `projectDirectoryWritable=true` with `staging-rpc` / `performance-consumer`
     (`source="control-plane"`, `editable=true`) and `batch-checks`
     (`source="module"`, `editable=false`), and verify `DELETE /api/v1/projects/staging-rpc`
     is denied by Nginx (`404`).
   - Trigger and confirm `staging-hourly-canary.yml` passes against live 4.12.0
     (reusing `rpc-ef87e9061fab4770a1df557a3d18afcb` on `staging-rpc` +
     `batch-checks` `staging-target-registration`), then run
     `upgrade_host.py cleanup` to remove retired `v4.11.0` and temporary backup
     files.

### Accepted deployment and closeout (2026-12-07)

The 2026-12-07 GCP Release Preview upgrade (`upgrade-4.12.0-20261207T165724Z`)
migrated `/etc/xa-mass/runtime.yaml` (`root:xa-mass 640`) from the retired flat
`worker-group-ids` lists to explicit 2D `pool-bindings` + `targeted-bindings`
for `staging-rpc` (`staging-batch-target` + `any` + targeted on
`staging-java-workers`) and `performance-consumer` (`any` + targeted on
`performance-a`, `performance-b`), then activated immutable Runtime 4.12.0
(`PID 1793505`) via `/opt/xa-mass/bin/upgrade_host.py` while retaining
`profile_long_preview_4_4`, `/var/lib/xa-mass/task-history-4.4.sqlite`
(`PRAGMA quick_check=ok`, WAL), `/var/lib/xa-mass/control-plane.sqlite`
(migrated in place to `PRAGMA user_version=2`, `PRAGMA quick_check=ok`, WAL,
8 existing users preserved, `cp_projects` bootstrapped with
`["staging-rpc", "performance-consumer"]`), and standing Ali Cloud Worker Host
fleets (`persistent-workers`: `1000/1000 activeHot`, `staging-java-workers`:
`200/200 activeHot`, automatic reconnect with 0 `xa-mass-server` warnings or
errors). Nginx staging ingress validated cleanly from the 4.12.0 archive
(`nginx.conf` SHA256
`c827d28b3804dda9c125b52674ed6b68055cf240280d7777384ce2c942fb5af4`, 0 `nginx -t`
warnings).

Post-start verification:
- `verify_upgrade.py`: `passed=true` (`readiness=200`, loopback Prometheus `189`
  `xa_mass_*` lines, public `/actuator/prometheus=404`, SPA pages `/batch-checks`,
  `/runtime/workers`, `/runtime/tasks`, `/storage/tasks` `200`, unauth
  `worker-groups=401`, retired `rpc:prepare=404`, unauth `worker-pools/summary=401`,
  admin `worker-pools/summary=200` with `processLocal=true`, `poolCount=7`,
  `containsExpectedScore=false`).
- Public `/runtime/projects` & control-plane boundaries (`https://staging.xamass.net`):
  `GET /runtime/projects=200`, unauth `POST /api/v1/projects=401`, unauth
  `PUT /api/v1/projects/staging-rpc=401`, `DELETE /api/v1/projects/staging-rpc=404`
  (denied by Nginx), admin `GET /api/v1/runtime-view/worker-groups/bindings`
  confirmed `projectDirectoryWritable=true` with `staging-rpc` /
  `performance-consumer` (`source="control-plane"`, `editable=true`) and
  `batch-checks` / `messages` (`source="module"`, `editable=false`), admin
  `PUT /api/v1/projects/batch-checks` returned `409/18012`, and admin
  `POST /api/v1/projects` duplicate `staging-rpc` returned `409/18012`.
- [Staging Hourly Canary Run 47872955793](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47872955793):
  passed in 57.24s against live 4.12.0 as least-privilege `operator` `canary` —
  reused RPC `rpc-ef87e9061fab4770a1df557a3d18afcb` verified 300/300 targeted
  `staging-batch-target` `CN/wifi` results across all 49 eligible executors;
  Batch Checks `task-086377b2ec9449f1aac0db5b547b9650` verified 1,000/1,000
  complementary `US/5g` raw results & CSV exports (`matched=479`,
  `unmatched=521`) across all 20 eligible executors (`1,000` credits charged,
  `9,912,000` remaining).
- Post-acceptance cleanup (`upgrade_host.py cleanup` at `2026-12-07T17:00:42Z`):
  removed retired `/opt/xa-mass/releases/v4.11.0`, temporary backup
  `/var/tmp/xa-mass-backup-v4.12.0-20261207T165724Z`, and `/var/tmp/stage-v4.12.0`.

## Published Worker consumers

Worker SDK (`schemaVersion=1`) and Worker Simulator (`schemaVersion=3`) carry no
wire-protocol breaking changes relative to 4.11.x; existing standing 4.4.2
Worker Hosts continue reconnecting without replacement.

## Earlier contracts

- [4.11 release and upgrade contract](RELEASE-4.11.md)
- [4.10 release and upgrade contract](RELEASE-4.10.md)
- [4.9 release and upgrade contract](RELEASE-4.9.md)
- [4.8 release and upgrade contract](RELEASE-4.8.md)
- [4.7 release and upgrade contract](RELEASE-4.7.md)
- [4.6 release and upgrade contract](RELEASE-4.6.md)
- [4.5 release and upgrade contract](RELEASE-4.5.md)
- [4.4 release and upgrade contract](RELEASE-4.4.md)
