# XA Mass 4.9 release and upgrade contract

Status: current 4.9 release input. 4.9.0 is pending complete manual Proof,
Release promotion and retained-scope GCP upgrade. Published artifacts remain
immutable. Actual host installation state belongs to the host records reached
through the [Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.9.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.9.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof, including SMS Reception Preview, then promotes
those same three Runtime/SDK/Simulator ZIPs and their three SHA256 sidecars.
Manifest schemas are 6/1/3. Published candidates are not relabeled or rebuilt on
GCP. Publication and deployment are separate recorded facts.

## 4.9.0 WorkerPool observation, App Checks mapping & archive workspace, and standardized upgrade tooling

4.9.0 delivers:

- **Read-only bounded WorkerPool observation across Matching, Server, Ingress and Console (`#171`)**:
  - `worker_matching_jvm`: added O(1) `CandidateBudget.Snapshot` (`snapshot()`)
    and pure read-only, zero-Redis-I/O `WorkerCandidatePool.summarize` /
    `observe` (`maxBuckets <= 50`, `maxSamples <= 50`), never calling
    `discardExpired()`, never mutating `CandidateBudget`, and never exposing
    opaque `expectedScore`.
  - `server_jvm`: added admin-only (`runtime.view`) endpoints
    `GET /api/v1/runtime-view/worker-pools/summary` (`200/401/403`) and
    `POST /api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe`
    (`200/400/401/403`), enriching fixed-window Pools with `WorkerGroupBindings`
    rules, Platform Properties and Feedback metadata; refreshed OpenAPI snapshot
    and `ServerArchitectureBoundaryTest` allowlists.
  - `distribution/server/staging_ingress/renderer.py`: added both endpoints to
    `ADMIN_OPERATIONS`.
  - `frontend`: added the **Pool 观测** (`?view=pools`) tab under
    `/runtime/workers` with strict manual refresh (zero auto-polling), explicit
    process-local and idle-zero (`60s` TTL) disclosure, and one-click jump from
    sampled `workerId` to **Worker 观察** (`?view=workers&group=...&worker=...`).
- **Batch Checks (`app-checks`) high-density workspace, archive integration & 4-stage capability mapping (`#169`, `#170`)**:
  - Redesigned `app-checks` workspace with scenario-native archive history
    integration and hardened action/export dialogs.
  - Upgraded `/app-checks?view=configuration` with a 4-stage raw-capability
    mapping panel, 3 constraint tiers, and read-only host `WorkerGroupBindings`
    consistency diagnostics.
- **Automated Staging Canary & Nightly 1k Scenario Proof (`#164`–`#168`)**:
  - Added nightly 1k-worker `app-checks` scenario & retention lane and hourly
    least-privilege `operator` public-HTTPS canary (`staging_canary.py` +
    `staging-hourly-canary.yml`), retiring the expired 7-day external
    observation workflow.
- **Standardized host upgrade & verification tooling**:
  - Added pure-stdlib `distribution/server/upgrade_host.py` (`preflight`,
    `upgrade --dry-run`, `upgrade`, `cleanup`) with `operations.log` lock checks,
    WAL-safe `sqlite3` online backup, default Nginx re-render with unified diff
    and `nginx -t` validation, atomic symlink/`start-runtime` switch, and
    automatic `release.json` / `deployment.json` / `operations.log` updates.
  - Added `distribution/server/verify_upgrade.py` for structured JSON
    post-upgrade smoke verification (loopback readiness/Prometheus, dual SQLite
    `quick_check`, public SPA/401/403/404 boundaries, new WorkerPool summary
    endpoint, standing WorkerGroup convergence, and `nginx -t` zero-warning
    check) and `.github/scripts/prepare_release.py --check` preflight.

### Retained-scope upgrade constraints from 4.8.1

Upgrading an existing 4.8.1 Release Preview Runtime to 4.9.0 reuses the existing
Redis scope (`profile_long_preview_4_4`), SQLite finite Task history database
(`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite control-plane user
directory (`/var/lib/xa-mass/control-plane.sqlite`, schema 1, WAL), credit
accounts, Task/request identities, business configuration, gateway credentials
and standing Worker Host (`persistent-workers` + `staging-java-workers`). It
requires no Redis scope reset, SQLite schema migration or Worker Host/SDK
replacement.

Apply these 4.9.0-specific host updates via `distribution/server/upgrade_host.py`
during the stopped-Runtime maintenance window:

1. **Mandatory Nginx staging ingress re-render from the 4.9.0 Runtime ZIP**:
   `upgrade_host.py` automatically renders `/etc/nginx/nginx.conf` from the
   immutable 4.9.0 archive's `examples/staging-ingress` using
   `/etc/xa-mass/ingress/deployment.json`, verifies zero `nginx -t` warnings and
   reloads Nginx so public HTTPS admits
   `GET /api/v1/runtime-view/worker-pools/summary` and
   `POST /api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe`.
2. **Post-upgrade smoke & fleet verification via `verify_upgrade.py`**:
   verify loopback `/actuator/health/readiness=UP` and `/actuator/prometheus`,
   public `/actuator/prometheus=404`, dual SQLite `PRAGMA quick_check=ok`,
   `GET /api/v1/runtime-view/worker-pools/summary` (`401` unauth / `403`
   operator / `200` admin with `processLocal=true` and zero `expectedScore`),
   standing fleet convergence (`persistent-workers >= 1000`,
   `staging-java-workers >= 200`), and 0 `nginx -t` warnings.
3. **Interactive Console & hourly Canary verification**:
   verify `/runtime/workers?view=pools`, `/app-checks?view=configuration`, and
   `/app-checks` workspace in a live browser on `https://staging.xamass.net`,
   and confirm the hourly `staging-hourly-canary.yml` workflow passes against
   4.9.0 before deleting the temporary upgrade backup and retired 4.8.1 directory
   via `upgrade_host.py cleanup`.

## Published Worker consumers

Worker SDK (`schemaVersion=1`) and Worker Simulator (`schemaVersion=3`) carry no
wire-protocol breaking changes relative to 4.8.x; existing standing Worker Hosts
continue reconnecting without replacement.

## Earlier contracts

- [4.8 release and upgrade contract](RELEASE-4.8.md)
- [4.7 release and upgrade contract](RELEASE-4.7.md)
- [4.6 release and upgrade contract](RELEASE-4.6.md)
- [4.5 release and upgrade contract](RELEASE-4.5.md)
- [4.4 release and upgrade contract](RELEASE-4.4.md)
