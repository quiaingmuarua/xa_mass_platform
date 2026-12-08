# XA Mass 4.14 release and upgrade contract

Status: current 4.14 release input. Published artifacts remain immutable. Actual
host installation state belongs to the host records reached through the
[Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.14.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.14.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof (covering all 15 Proof CI jobs including SMS
Reception Preview), then promotes those same three Runtime/SDK/Simulator ZIPs
and their three SHA256 sidecars. Manifest schemas are 6/1/3. Published
candidates are not relabeled or rebuilt on GCP. Publication and deployment are
separate recorded facts.

## 4.14.0 Dynamic Pool Instance registration, QUALITY Pool Type, Pool Management UI and dynamic qualification metrics

4.14.0 delivers:

- **Unified `PoolRegistration` model & strategy TCK (`#207`)**:
  - Replaced `MatchingComposition`'s built-in strategy wiring with self-contained
    `PoolRegistration` units, `PoolAssemblyContext`, and `PoolRegistrations`
    adapters, guarded by `WorkerMatchingArchitectureTest` and parameterized
    `PoolStrategyContractTest`.
- **Dynamic Pool Instance registration & `control-plane.sqlite` v4 (`#209`)**:
  - Separated Java-implemented **Pool Types** from declarative **Pool Instances**
    persisted in `control-plane.sqlite` (`user_version=4`, lossless in-place
    migration from `v1`/`v2`/`v3` adding `cp_pools`, capped at `64` dynamic
    instances).
  - Introduced immutable volatile `CatalogSnapshot` hot-swap in
    `MatchingComposition` and `WorkerCandidatePool.close()` budget release so
    runtime registration/removal never disturbs existing live Pool stock.
  - Added administrator endpoints `GET /api/v1/pools`, `POST /api/v1/pools`, and
    `DELETE /api/v1/pools/{poolName}` (guarded against Project bindings and
    non-terminal Tasks with `409/18020 POOL_IN_USE`), added `pool:<name>`
    WorkerGroup deletion protection, and enabled `/api/v1/pools` in Staging Nginx
    ingress (`distribution/server/staging_ingress/renderer.py`).
- **`QUALITY` Pool Type & composable `TargetPool` quality threshold (`#210`)**:
  - Added `QualityThreshold`, `QualityPoolDefinition`, `QualityPoolPolicy`,
    `PoolKind.QUALITY`, and `PoolQualificationMetrics.skippedQualityThreshold`,
    evaluating external numeric scores strictly from `PlatformProperties`.
  - Enabled composable `quality` thresholds on `TargetPoolDefinition` and
    registered `QUALITY` as a supported `DynamicPoolType` (`ANY`, `WINDOW`,
    `TARGET`, `QUALITY`).
- **Pool Instance Management UI, dynamic Micrometer sync & observation quality metadata (`#211`)**:
  - Upgraded `/runtime/workers?view=pools` (`WorkerPoolView.vue`) with the
    **Pool 实例目录** card, guided `PoolEditorDrawer.vue` across all 4 Pool Types,
    guarded deletion with `18020 POOL_IN_USE` jump-to-Projects, and
    `pool:<name>` protection reason formatting in `WorkerGroupManagementView.vue`.
  - Added `MatchingComposition.QualificationMetricsListener` so
    `RuntimeMetricsBinder` dynamically registers and removes
    `xa.mass.matching.pool.qualification` Micrometer meters across dynamic Pool
    creation/deletion with zero leaked meters.
  - Surfaced read-only `QualityThreshold` metadata directly through
    `AssembledPool` → `CatalogSnapshot` → `WorkerPoolSummaryEntry` /
    `WorkerPoolObserveResponse` / `TargetPoolMetaView` and refreshed the
    committed OpenAPI snapshot (`frontend/public/reference/openapi.json`).
- **Runtime onboarding & value-layer documentation (`#205`, `#206`)**:
  - Clarified Runtime-first value layers, requirement escalation ladder, and
    streamlined execution entry points.

### Upgrade constraints from 4.13.0 (Release Preview in-place upgrade)

Upgrading an existing 4.13.0 Release Preview Runtime to 4.14.0 is a **non-breaking
in-place upgrade** that retains the existing Redis scope
(`profile_long_preview_4_4`), `/etc/xa-mass/runtime.yaml` (no YAML edits
required), SQLite finite Task history database
(`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite control-plane
database (`/var/lib/xa-mass/control-plane.sqlite`, upgraded in place from schema
`3` to `4`, WAL, adding `cp_pools`), credit accounts, gateway credentials,
standing Worker Hosts (`persistent-workers` + `staging-java-workers`), and the
existing `staging-rpc` canary RPC channel
(`rpc-ef87e9061fab4770a1df557a3d18afcb`).

1. **Runtime archive switch & Nginx staging ingress re-render**:
   - Run `upgrade_host.py` with the promoted `4.14.0` Runtime ZIP to install
     `/opt/xa-mass/releases/v4.14.0`, re-render `/etc/nginx/nginx.conf` from the
     immutable 4.14.0 archive's `examples/staging-ingress` (enabling
     `GET/POST /api/v1/pools` and `DELETE /api/v1/pools/{poolName}`), verify
     zero `nginx -t` warnings, restart the Runtime service and reload Nginx.
   - On first startup of 4.14.0, `ControlPlaneDatabase` migrates
     `/var/lib/xa-mass/control-plane.sqlite` from `user_version=3` to `4` in a
     single transaction, preserving all users, roles, grants, `cp_projects` and
     `cp_project_bootstrap` rows.
2. **Post-upgrade smoke, dynamic Pool lifecycle, fleet & canary verification**:
   - Run `verify_upgrade.py` (loopback readiness/Prometheus, public SPA & auth
     boundaries, `worker-pools/summary`, dual SQLite `PRAGMA quick_check=ok`,
     standing fleet convergence `persistent-workers >= 1000` /
     `staging-java-workers >= 200`, and zero `nginx -t` warnings).
   - Confirm `control-plane.sqlite` `PRAGMA user_version=4` and `cp_pools` table
     exists.
   - Verify live admin dynamic Pool lifecycle on `staging.xamass.net`: list
     `GET /api/v1/pools`, create a temporary `QUALITY` Pool via
     `POST /api/v1/pools`, confirm it appears in `GET /api/v1/runtime-view/worker-pools/summary`
     with `quality` metadata and in loopback `/actuator/prometheus`
     `xa_mass_matching_pool_qualification_total`, delete it via
     `DELETE /api/v1/pools/{tempPool}` (`204`), and confirm meter cleanup.
   - Trigger and confirm `staging-hourly-canary.yml` passes against live 4.14.0
     (reusing `rpc-ef87e9061fab4770a1df557a3d18afcb` on `staging-rpc` +
     `batch-checks` `staging-target-registration`), then run
     `upgrade_host.py cleanup` to remove retired `v4.13.0` and temporary backup
     files.
