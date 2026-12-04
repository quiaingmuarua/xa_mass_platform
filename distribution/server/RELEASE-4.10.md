# XA Mass 4.10 release and upgrade contract

Status: current 4.10 release input. Preparation and publication follow the
complete manual Proof and promotion sequence below; actual host installation
state belongs to the host records reached through the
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
