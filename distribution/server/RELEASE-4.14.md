# XA Mass 4.14 release and upgrade contract

Status: current 4.14 release input. 4.14.0 is published and its retained-scope
GCP upgrade (`control-plane.sqlite` `v3` → `v4` in-place migration adding
`cp_pools` and Nginx staging ingress update for `/api/v1/pools`) completed on
2026-12-08; temporary upgrade-material cleanup was confirmed at 12:18 UTC.
Published artifacts remain immutable. Actual host installation state belongs to
the host records reached through the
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

4.14.0 was published from merged commit
`2667fc1b09eb2327fd27cc12c18391b6bd66abdc` through
[complete manual Proof 48054466440](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/48054466440),
attempt 1, with all 15 jobs successful, including SMS Reception Preview.
[Promotion 48057062466](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/48057062466)
promoted those exact Proof ZIPs to
[Release 4.14.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.14.0)
(Release ID `473682481`, Runtime Asset ID `850303335`).

| ZIP | SHA256 |
| --- | --- |
| `xa-mass-server-runtime-4.14.0.zip` | `0308ff775f8fe9ffd0ca1a15759399b64d57d8c3ec5111c2ee499b66894313cf` |
| `xa-mass-worker-sdk-4.14.0.zip` | `7c2d757f4033b254a7d06d7279c23292a9602d64c3ca1de855b5750c554248ed` |
| `xa-mass-worker-simulator-4.14.0.zip` | `fc57542f96b93b51c699f8bd22d661b6a4291629fc508cdd1bd6c82113030f54` |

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

### Accepted deployment and closeout (2026-12-08)

The 2026-12-08 GCP Release Preview upgrade (`upgrade-4.14.0-20261208T121537Z`)
installed the immutable `v4.14.0` Runtime archive (PID `1853549`, commit
`2667fc1b0`), preserved `/etc/xa-mass/runtime.yaml` unchanged, re-rendered and
reloaded `/etc/nginx/nginx.conf` (SHA256
`ef85b3e814b64654604d819ea7142434efcbced86939495e7cdd83cf2faf7059`, adding
`GET/POST /api/v1/pools` and `DELETE /api/v1/pools/{poolName}`, zero `nginx -t`
warnings), and upgraded `/var/lib/xa-mass/control-plane.sqlite` in place from
`user_version=3` to `4` (adding `cp_pools`).

Post-upgrade verification confirmed:

- `verify_upgrade.py` passed (`2026-12-08T12:16:29Z`, zero failures): loopback
  readiness `200`, Prometheus `200` (`190` `xa_mass_*` lines), public SPA routes
  `200`, public Prometheus `404`, unauth `401`, admin `worker-pools/summary`
  `200` (`poolCount=7`, `resident=0`), standing fleet convergence
  (`persistent-workers=1000/1000`, `staging-java-workers=200/200`), both SQLite
  databases `quick_check=ok` in `WAL` mode, and `nginx -t` with `0` warnings.
- Live public admin dynamic Pool lifecycle on `https://staging.xamass.net`:
  unauthenticated `GET /api/v1/pools` returned `401`; admin `GET /api/v1/pools`
  returned `200` (`writable=true`, `supportedTypes=[ANY, WINDOW, TARGET, QUALITY]`);
  `POST /api/v1/pools` created temporary `QUALITY` Pool `accept-414-quality-smoke`
  (`200`, `functionName=pool.accept-414-quality-smoke`), which immediately
  surfaced `quality={scoreProperty: "qualityScore", minScore: 80, maxScore: 100}`
  in `/api/v1/runtime-view/worker-pools/summary`, registered `9`
  `xa_mass_matching_pool_qualification_total` series on loopback
  `/actuator/prometheus`, and added `pool:accept-414-quality-smoke` to
  `staging-java-workers` protection reasons; `DELETE /api/v1/pools/accept-414-quality-smoke`
  returned `204` (idempotent repeat `204`) and removed all `9` Prometheus
  series (`0` remaining).
- [Staging Hourly Canary 48058006729](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/48058006729)
  passed in 1m29s against live `v4.14.0`.
- `upgrade_host.py cleanup` completed at `2026-12-08T12:18:49Z`, removing
  retired `v4.13.0`, `/var/tmp/xa-mass-backup-v4.14.0-20261208T121537Z` and
  `/tmp/xa-upgrade-4.14.0`; only `/opt/xa-mass/releases/v4.14.0` remains.
