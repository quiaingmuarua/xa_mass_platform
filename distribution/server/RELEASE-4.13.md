# XA Mass 4.13 release and upgrade contract

Status: pending 4.13.0 release input. Not yet published or deployed. Published
artifacts remain immutable. Actual host installation state belongs to the host
records reached through the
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
