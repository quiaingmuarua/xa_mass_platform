# Group pricing and PostgreSQL study · 2026-12-25

Local component measurement on the group-pricing worktree based on
`fdf423bc6`. The measured `UsageScaleTest`, `UsageStoreTest`, `UsageDatabase`,
`UsagePricing` and `UsageQueries` sources are in `6c2b1ee36`. This study
preceded the later management-only index reuse and UI refinements.

The test used WSL Ubuntu, Intel i7-12700H, 16 visible logical processors,
20,481,904 KiB guest memory, OpenJDK 21.0.13.1 (four JVM processors,
768 MiB heap), PostgreSQL 17.12 in a disposable cluster on Linux storage.
It used the JUnit launcher with the Gradle-compiled application classes.
The workstation was shared with ordinary development. No operator, remote
service or vendor request was involved in the component measurement.

## Storage and queries

The seed consists of 1,000,000 calls across 100 users over 90 days, 2,000
per transaction. Each call has a group identity, name, ID, a 1× grant and
both known amounts. Seed time was 37.956 s. `pg_total_relation_size` of
the call table was 800,849,920 bytes. The heap took 546,136,064 bytes and
the five existing indexes took 254,550,016 bytes. No additional index or
aggregate table was created. Filesystem, working space and WAL requirements
are additional.

The write load submitted 200/s and then 1,000/s, each for 30 seconds, with
the normal asynchronous writer. The reader sampled committed sequences on
an independent connection every 50 ms. All 36,000 calls became visible,
P99 observed age was 389 ms, the drop counter stayed at zero and a reopen
found 1,036,000 calls. Performance here describes history storage only.

The following sorted times in milliseconds include totals, trend, ranking
and percentiles. Queries started with the write load and ran sequentially.
Personal ranked models, global ranked users. The 90-day results are two
individual observations. This run does not establish a 90-day percentile,
a worst-case group ranking budget or sustainable Gateway throughput.

| Scope | Days | P95, nearest rank | Observations in ms |
| --- | ---: | ---: | --- |
| Personal | 7 | 10 | 6, 6, 6, 6, 6, 6, 6, 6, 7, 7, 7, 7, 7, 7, 8, 8, 8, 9, 10, 15 |
| Personal | 30 | 22 | 17, 17, 17, 18, 19, 19, 19, 19, 20, 20, 20, 20, 21, 21, 21, 21, 22, 22, 22, 23 |
| Global | 7 | 384 | 305, 306, 312, 313, 319, 322, 322, 322, 323, 324, 327, 327, 327, 333, 336, 345, 348, 362, 384, 482 |
| Global | 30 | 1,722 | 1521, 1528, 1532, 1550, 1562, 1590, 1595, 1596, 1603, 1626, 1627, 1643, 1658, 1682, 1699, 1700, 1720, 1722, 1809 |
| Global | 90 | — | 5199, 5239 |

Separate `EXPLAIN (ANALYZE, BUFFERS)` probes summed both amounts over
the first 30 days of the seed in UTC. The global bitmap heap scan used
`usage_time` for 333,334 rows in 232.104 ms (4 shared hits, 23,499 reads).
The personal index scan used `usage_user_time` for 3,334 rows in 9.279 ms
(1,811 hits, 1,555 reads). These probes omit report sorting and percentiles.
Plans may change after database statistics refresh.

## Packaged checks

The first packaged run used the local `0.0.353` Runtime at `14e6e9300`,
ZIP SHA-256 `4f7e471b6f5f4de7ab181e5a30fc5fae7953df11ec6a6e987aa6e061d0e913f9`
and standalone Host SHA-256 `72b7e2af141e903ce4b8baff87e649a6bde4a6524b6d0912f52a415cf670e882`.
The V6 compatibility fixture was a local `0.0.352` binary at `fc8e4a3ab`.
The old program refused both compatibility verification and startup after
the upgrade. The migrated deployment retained no spurious running marker.

The first restart assertion compared an authorization from before a
Desktop mapping edit. The corrected check verifies the separate definition
revision change and compares the resulting authorization across restart.
The clean run matched nine synthetic success vectors across two Hosts,
two channels and three groups, then checked cancellation, failure,
historical detail, an interrupted writer and restore. A separate #345
cutover preserved eight historical records and the original Key. An early
read of a recovering Manager timed out in one repetition. Waiting for
connection and scheduling eligibility before DESCRIBE resolved it in the
subsequent rehearsal. These are isolated local results, independent of
Release or deployment acceptance.
