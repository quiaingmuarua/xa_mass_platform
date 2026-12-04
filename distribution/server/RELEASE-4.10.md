# XA Mass 4.10 release and upgrade contract

Status: current 4.10 release input. 4.10.0 is published and its retained-scope
GCP upgrade (with the breaking `app-checks` → `batch-checks` cutover) completed
on 2026-12-04; temporary upgrade-material cleanup was confirmed at 08:37 UTC.
Published artifacts remain immutable. Actual host installation state belongs to
the host records reached through the
[Release Preview guide](../../doc/guide/operations/deploy.md#release-preview).

## Release preparation

`.github/scripts/prepare_release.py` reads this file for exact `v4.10.<patch>`
tags and supports `--check` preflight validation (`RELEASE-4.10.md`,
`proof-ci.yml` `XA_MASS_DISTRIBUTION_VERSION`, `main` ancestry and manual Proof
availability) before tagging. Each minor requires its own contract; promotion
has no major-version fallback. A candidate uses its exact version and merged
commit in complete manual Proof (covering all 11 PR Proof CI lanes including
SMS Reception Preview), then promotes those same three Runtime/SDK/Simulator
ZIPs and their three SHA256 sidecars. Manifest schemas are 6/1/3. Published
candidates are not relabeled or rebuilt on GCP. Publication and deployment are
separate recorded facts.

## 4.10.0 TargetPool routing, Batch Checks full-stack rename, guided configuration editor and consolidated Proof CI

4.10.0 delivers:

- **Decoupled TargetPool multi-attribute routing, failure cooldown & hardening (`#174`, `#175`, `#176`)**:
  - `worker_matching_jvm` & `kernel_pacer_jvm`: decoupled `TargetPool`
    multi-dimension refill/selection, deficit-only refill with `maxAccepted`,
    chronological `PlatformPropertiesHandler` run-length ordering,
    transitioned-only `WorkerExecutionResultEvents` observations, and
    `FailureCooldownProjection` + `AssignmentWindow` cross-checks.
  - `server_jvm` & `scenarios/batch-checks-jvm`: integrated TargetPool
    capability-pinned dimensions and operator per-task `workerTarget` overrides
    with live merged `refill` / `workerSelector` preview (`#177`).
- **Breaking full-stack rename `app-checks` → `batch-checks` (`#178`, `#179`)**:
  - Renamed module, Java packages/classes, YAML configuration keys
    (`xa.mass.scenarios.batch-checks.*`), Project ID (`batch-checks`), HTTP
    routes (`/api/v1/batch-checks/...`, `/api/v1/storage/batch-checks/...`),
    frontend routes (`/batch-checks`), Nginx staging ingress routes, and
    `staging_canary.py` / `staging-hourly-canary.yml` with zero legacy
    compatibility shims.
- **Guided visual Extension configuration editor (`#180`)**:
  - Upgraded `/batch-checks?view=configuration` with a 5-section visual editor
    drawer (`新增检查能力`, per-row `编辑` / `复制` / `删除`), reusing existing
    host `WorkerGroup`s, `eventCode`s, `TargetPool` / `fixedWindow` / basic
    pools, capability-pinned dimension chips, live 4-stage host-alignment
    preflight, and lossless fallback to the raw JSON editor while keeping
    `expectedFingerprint` optimistic concurrency and restart-to-activate
    semantics.
- **Java Runtime client SDK, Batch Checks functional proof & high-density Proof CI (`#182`)**:
  - Added standalone Java 21 HTTP client module `runtime_client_jvm` and
    consumer example `examples/runtime-client`.
  - Replaced Python Batch Checks acceptance with Java `functionalProof`
    (`ConfiguredCheckProof` + `NoEligibleWorkerProof`) proving configuration
    save, `409` stale fingerprint conflict, restart activation, `400`
    capability-pinned override refusal, TargetPool intersection isolation and
    no-eligible-worker recovery, independent oracle/ledger/CSV checks, and Demo
    vectors.
  - Consolidated PR Proof Gate to 11 high-density lanes (absorbing graceful
    Host restart identity retention into parameterized 200-Worker
    `worker_dynamic_matching`, moving `worker-convergence-health` and 1k
    dynamic matching into nightly `worker-loaded-recovery.yml`, and removing
    source/ZIP duplication in `product-coexistence.yml` and
    `sms-reception-preview.yml`).

4.10.0 was published from merged commit
`91d13d48c5cafe0bf0c06263d66e5837dfcea511` through
[complete manual Proof 47295399652](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47295399652),
attempt 1, with all 15 jobs successful, including SMS Reception Preview.
[Promotion 47298232749](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47298232749)
promoted those exact Proof ZIPs to
[Release 4.10.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.10.0)
(Release ID `468876775`, Runtime Asset ID `831219868`).

| ZIP | SHA256 |
| --- | --- |
| `xa-mass-server-runtime-4.10.0.zip` | `67d6260349d762b4fdd92e62b5147f7823d2997b15c483ebea1471d2d2221ae1` |
| `xa-mass-worker-sdk-4.10.0.zip` | `d6103afb5c9c01cf8339b6fb7993083ed7e53cfba12c0bb23c16aceb02a3db3a` |
| `xa-mass-worker-simulator-4.10.0.zip` | `2885c3322c17b1b8dcf075b0adae8581bd7bca1f50565bea87f40268401cb659` |

### Breaking upgrade constraints from 4.9.0 (Release Preview cutover)

Upgrading an existing 4.9.0 Release Preview Runtime to 4.10.0 retains the
existing Redis scope (`profile_long_preview_4_4`), SQLite finite Task history
database (`/var/lib/xa-mass/task-history-4.4.sqlite`, schema 1), SQLite
control-plane user directory (`/var/lib/xa-mass/control-plane.sqlite`, schema 1,
WAL), credit accounts, gateway credentials and standing Worker Hosts
(`persistent-workers` + `staging-java-workers`). Because 4.10.0 performs an
intentional Preview breaking rename (`app-checks` → `batch-checks`) with no
legacy aliases, apply these host updates during the stopped-Runtime maintenance
window:

1. **Host configuration & persisted checks file cutover**:
   - Update host YAML keys from `xa.mass.scenarios.app-checks.*` to
     `xa.mass.scenarios.batch-checks.*` and rename Project ID `app-checks` to
     `batch-checks`.
   - Copy/rename the persisted checks configuration file from `app-checks.json`
     to `batch-checks.json` while preserving file ownership and permissions.
2. **Control-plane user project grant cutover**:
   - Update project grants in `/var/lib/xa-mass/control-plane.sqlite` (and any
     seed/backup user definition) so authorized operators and the least-privilege
     `canary` user grant `batch-checks` in place of `app-checks`.
3. **Mandatory Nginx staging ingress re-render from the 4.10.0 Runtime ZIP**:
   - `upgrade_host.py` automatically renders `/etc/nginx/nginx.conf` from the
     immutable 4.10.0 archive's `examples/staging-ingress` using
     `/etc/xa-mass/ingress/deployment.json`, verifies zero `nginx -t` warnings
     and reloads Nginx so public HTTPS routes `/batch-checks` and
     `/api/v1/batch-checks/...` (and `/api/v1/storage/batch-checks/...`).
4. **Post-upgrade smoke, fleet & canary verification**:
   - Run `verify_upgrade.py` (checking loopback readiness/Prometheus, public
     `/batch-checks=200`, `401`/`403`/`404` boundaries, `worker-pools/summary`,
     dual SQLite `PRAGMA quick_check=ok`, standing fleet convergence
     `persistent-workers >= 1000` / `staging-java-workers >= 200`, and zero
     `nginx -t` warnings).
   - Trigger and confirm `staging-hourly-canary.yml` passes against live 4.10.0
     (`batch-checks` `staging-md5-prefix` + RPC UTF-8 MD5 as `canary` operator)
     before running `upgrade_host.py cleanup` to remove retired `v4.9.0` and
     temporary upgrade backup files.

### Accepted deployment and closeout (2026-12-04)

The 2026-12-04 GCP Release Preview upgrade (`upgrade-4.10.0-20261204T083402Z`)
completed the breaking `app-checks` → `batch-checks` cutover during the
stopped-Runtime window (`/var/lib/xa-mass/batch-checks/configuration.json`,
`/etc/xa-mass/runtime.yaml`, and `control-plane.sqlite` `cp_roles` permissions /
`operator.home` + `cp_user_projects` grants), then activated immutable Runtime
4.10.0 (`PID 1570085`) via `/opt/xa-mass/bin/upgrade_host.py` while retaining
`profile_long_preview_4_4`, `/var/lib/xa-mass/task-history-4.4.sqlite`
(`PRAGMA quick_check=ok`, WAL), `/var/lib/xa-mass/control-plane.sqlite`
(`PRAGMA quick_check=ok`, WAL), and standing Ali Cloud Worker Host fleets
(`persistent-workers`: `1000/1000 activeHot`, `staging-java-workers`:
`200/200 activeHot`, automatic reconnect with 0 `xa-mass` warnings/errors).
Nginx staging ingress was re-rendered from the 4.10.0 Runtime archive
(`nginx.conf` SHA256
`ce02824de8862183445fb94c7ad171e0f4196ecb82fc4b3fea1a34d24df10148`, 0 `nginx -t`
warnings), switching public routes from `app-checks` to `batch-checks`.

Post-upgrade verification:
- `verify_upgrade.py`: `passed=true` (`readiness=200`, loopback Prometheus `588`
  `xa_mass_*` lines, public `/actuator/prometheus=404`, SPA pages `/batch-checks`
  and `/runtime/*` `200`, unauth `worker-groups=401`, retired `rpc:prepare=404`,
  unauth `worker-pools/summary=401`, admin `worker-pools/summary=200` with
  `processLocal=true`, `poolCount=8`, `resident=1000`,
  `containsExpectedScore=false`).
- Live Batch Checks cutover checks: `GET /api/v1/batch-checks/catalog` (`200`,
  `projectId="batch-checks"`, checks `android-md5-prefix` & `staging-md5-prefix`),
  `GET /api/v1/batch-checks/configuration` (`200`, `restartRequired=false`),
  retired `GET /api/v1/app-checks/catalog` (`404`).
- [Staging Hourly Canary Run 47298854901](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/47298854901):
  passed in 35s against live 4.10.0 (1,000-item `batch-checks` CSV oracle +
  3x100 RPC UTF-8 MD5 as least-privilege `operator` `canary`).
- Post-acceptance cleanup (`upgrade_host.py cleanup` at `2026-12-04T08:37:17Z`):
  removed retired `/opt/xa-mass/releases/v4.9.0`, temporary backup
  `/var/tmp/xa-mass-backup-v4.10.0-20261204T083402Z`, and temporary stage /
  pre-cutover directories.

## Published Worker consumers

Worker SDK (`schemaVersion=1`) and Worker Simulator (`schemaVersion=3`) carry no
wire-protocol breaking changes relative to 4.9.x; existing standing Worker Hosts
continue reconnecting without replacement.

## Earlier contracts

- [4.9 release and upgrade contract](RELEASE-4.9.md)
- [4.8 release and upgrade contract](RELEASE-4.8.md)
- [4.7 release and upgrade contract](RELEASE-4.7.md)
- [4.6 release and upgrade contract](RELEASE-4.6.md)
- [4.5 release and upgrade contract](RELEASE-4.5.md)
- [4.4 release and upgrade contract](RELEASE-4.4.md)
