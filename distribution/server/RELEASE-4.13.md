# XA Mass 4.13 release and upgrade contract

Status: current 4.13 release input. 4.13.0 is published and its retained-scope
GCP upgrade (`control-plane.sqlite` `v2` → `v3` in-place migration and Nginx
staging ingress update for `DELETE /api/v1/projects/{projectId}`) completed on
2026-12-08; temporary upgrade-material cleanup was confirmed at 05:53 UTC.
Published artifacts remain immutable. Actual host installation state belongs to
the host records reached through the
[Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.13.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.13.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof (covering all 15 Proof CI jobs including SMS
Reception Preview), then promotes those same three Runtime/SDK/Simulator ZIPs
and their three SHA256 sidecars. Manifest schemas are 6/1/3. Published
candidates are not relabeled or rebuilt on GCP. Publication and deployment are
separate recorded facts.

## 4.13.0 Project deletion, WorkerGroup delete guard convergence and onboarding proofs

4.13.0 delivers:

- **Administrator Project deletion & `control-plane.sqlite` v3 (`#201`)**:
  - Upgraded `ControlPlaneDatabase` schema from `user_version=2` to `3` with
    lossless in-place migration (from both `v1` and `v2`) adding
    `cp_project_bootstrap` so deleting all Projects preserves an empty directory
    across restarts without re-importing YAML seeds.
  - Added idempotent administrator-only `DELETE /api/v1/projects/{projectId}`
    (`204 No Content`) for editable control-plane Projects, guarded by O(1)
    checks on explicit user grants (`409/18014 PROJECT_HAS_GRANTS`) and
    `TaskDirectory` hot Tasks (`409/18015 PROJECT_HAS_TASKS`), with zero Kernel
    contract changes, zero hot-path locks and zero Redis keyspace `SCAN`.
  - Allowed `DELETE /api/v1/projects/{projectId}` in Staging Nginx ingress
    (`distribution/server/staging_ingress/renderer.py`), refreshed OpenAPI
    snapshot and added exact-ID confirmation deletion on `/runtime/projects`.
- **WorkerGroup deletion guard convergence (`#201`)**:
  - Added `target_pool` and `feedback_projection` checks to
    `WorkerGroupManagementService.inspectProtection`, set
    `deletableByConfig = reasons.isEmpty()`, and enforced hard rejection
    (`409/18016 WORKER_GROUP_DECLARED`) on `DELETE /api/v1/worker-groups/{id}`
    when the Group is still declared by any Project or startup configuration
    (matching the updated blocker UI on `/runtime/workers?view=groups`).
- **4.12+ Runtime docs alignment & live Project/WorkerGroup onboarding proof (`#200`, `#202`)**:
  - Aligned Runtime guides, SDK example (`examples/runtime-client`) and proof
    selection documentation with current 2D bindings and control-plane management.
  - Extended `RuntimeBoundaryIntegrationTest` to verify live Project creation,
    WorkerGroup onboarding and execution end-to-end.

4.13.0 was published from merged commit
`c3e0e7908f906aa9bbdd5f65e9ef122c582bcd46` through
[complete manual Proof 47994513202](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47994513202),
attempt 1, with all 15 jobs successful, including SMS Reception Preview.
[Promotion 47996637648](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47996637648)
promoted those exact Proof ZIPs to
[Release 4.13.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.13.0)
(Release ID `473288456`, Runtime Asset ID `848955512`).

| ZIP | SHA256 |
| --- | --- |
| `xa-mass-server-runtime-4.13.0.zip` | `78aef6f15142d3a896993cf5d6a7c8bfae36389e2db2e4bcc6f2462c88529ab6` |
| `xa-mass-worker-sdk-4.13.0.zip` | `6d096e4513d7fefd3d1c05b7fc6c1d447ea07411b2f282fd2eb30a0ee31d941f` |
| `xa-mass-worker-simulator-4.13.0.zip` | `1d169605e9edb9ad3b3d03bf7b05194087dcf4114d464fcff8b11344a0f68609` |

### Upgrade constraints from 4.12.0 (Release Preview in-place upgrade)

Upgrading an existing 4.12.0 Release Preview Runtime to 4.13.0 is a **non-breaking
in-place upgrade** that retains the existing Redis scope
(`profile_long_preview_4_4`), `/etc/xa-mass/runtime.yaml` (no YAML edits
required), SQLite finite Task history database
(`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite control-plane
database (`/var/lib/xa-mass/control-plane.sqlite`, upgraded in place from schema
`2` to `3`, WAL, automatically marking `cp_project_bootstrap` initialized for the
existing Projects), credit accounts, gateway credentials, standing Worker Hosts
(`persistent-workers` + `staging-java-workers`), and the existing `staging-rpc`
canary RPC channel (`rpc-ef87e9061fab4770a1df557a3d18afcb`).

1. **Runtime archive switch & Nginx staging ingress re-render**:
   - Run `upgrade_host.py` with the promoted `4.13.0` Runtime ZIP to install
     `/opt/xa-mass/releases/v4.13.0`, re-render `/etc/nginx/nginx.conf` from the
     immutable 4.13.0 archive's `examples/staging-ingress` (enabling
     `DELETE /api/v1/projects/{projectId}`), verify zero `nginx -t` warnings,
     restart the Runtime service and reload Nginx.
   - On first startup of 4.13.0, `ControlPlaneDatabase` migrates
     `/var/lib/xa-mass/control-plane.sqlite` from `user_version=2` to `3` in a
     single transaction, preserving all users, roles, grants and existing
     `cp_projects` rows.
2. **Post-upgrade smoke, control-plane lifecycle, fleet & canary verification**:
   - Run `verify_upgrade.py` (loopback readiness/Prometheus, public SPA & auth
     boundaries, `worker-pools/summary`, dual SQLite `PRAGMA quick_check=ok`,
     standing fleet convergence `persistent-workers >= 1000` /
     `staging-java-workers >= 200`, and zero `nginx -t` warnings).
   - Confirm `control-plane.sqlite` `PRAGMA user_version=3` and
     `cp_project_bootstrap` has `initialized=1`.
   - Verify live admin lifecycle on `staging.xamass.net`: create a temporary
     Project via `POST /api/v1/projects`, verify `DELETE /api/v1/worker-groups/staging-java-workers`
     is rejected with `409/18016`, delete the temporary Project via
     `DELETE /api/v1/projects/{tempId}` (`204`), and verify idempotent repeat
     `204`.
   - Trigger and confirm `staging-hourly-canary.yml` passes against live 4.13.0
     (reusing `rpc-ef87e9061fab4770a1df557a3d18afcb` on `staging-rpc` +
     `batch-checks` `staging-target-registration`), then run
     `upgrade_host.py cleanup` to remove retired `v4.12.0` and temporary backup
     files.

### Accepted deployment and closeout (2026-12-08)

The 2026-12-08 GCP Release Preview upgrade (`upgrade-4.13.0-20261208T055022Z`)
installed the immutable `v4.13.0` Runtime archive (PID `1829051`, commit
`c3e0e7908`), preserved `/etc/xa-mass/runtime.yaml` unchanged, re-rendered and
reloaded `/etc/nginx/nginx.conf` (SHA256
`1e8db2e566623f63c8c08c4e8b45180ac43ff828b7092ad4413200ac8a3bf59c`, adding
`DELETE /api/v1/projects/{projectId}`, zero `nginx -t` warnings), and upgraded
`/var/lib/xa-mass/control-plane.sqlite` in place from `user_version=2` to `3`
(`cp_project_bootstrap` initialized = `1`, retaining `staging-rpc` and
`performance-consumer`).

Post-upgrade verification confirmed:

- `verify_upgrade.py` passed (`2026-12-08T05:52:17Z`, zero failures): loopback
  readiness `200`, Prometheus `200` (`595` `xa_mass_*` lines), public SPA routes
  `200`, public Prometheus `404`, unauth `401`, operator `403`, admin
  `worker-pools/summary` `200` (`poolCount=7`, `resident=20`), standing fleet
  convergence (`persistent-workers=1000/1000`, `staging-java-workers=200/200`),
  both SQLite databases `quick_check=ok` in `WAL` mode, and `nginx -t` with `0`
  warnings.
- Live public admin lifecycle on `https://staging.xamass.net`:
  `POST /api/v1/projects` (`v413-acceptance-tmp`, `200`) →
  `DELETE /api/v1/worker-groups/staging-java-workers` blocked with
  `409/18016` (`WORKER_GROUP_DECLARED`) →
  `DELETE /api/v1/projects/v413-acceptance-tmp` returned `204` and idempotent
  repeat `204`.
- [Staging Hourly Canary 47997479907](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47997479907)
  passed in 1m35s against live `v4.13.0`.
- `upgrade_host.py cleanup` completed at `2026-12-08T05:53:23Z`, removing
  retired `v4.12.0`, `/var/tmp/xa-mass-backup-v4.13.0-20261208T055022Z` and
  `/tmp/xa-upgrade-4.13.0`; only `/opt/xa-mass/releases/v4.13.0` remains.
