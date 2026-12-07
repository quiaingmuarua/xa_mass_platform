# XA Mass 4.12 release and upgrade contract

Status: current 4.12 release input. 4.12.0 is pending publication from `main`
and retained-scope GCP Release Preview upgrade. Published artifacts remain
immutable. Actual host installation state belongs to the host records reached
through the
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
