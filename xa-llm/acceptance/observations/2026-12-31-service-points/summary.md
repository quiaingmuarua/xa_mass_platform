# Service points and video reservations · 2026-12-31

These are isolated local storage observations. No supplier charge, production
deployment, model throughput or remote latency is represented. The control was
the `eb1f3d149` source (same tree as merged `3ebfb91e7`) with the same
test-only admission instrumentation. The candidate was the V21 working source
after the direct point cutover (tree `1c308258b3f3228603f5bdf1768b1f923f484c36`).
Both used PostgreSQL 17.12 on WSL2, Java 21.0.13 and Gradle 9.4.1, with a
private database per fixture. The two runs were sequential with one Gradle
worker. Each Writer workload has 16 submitter threads. Current machine load,
JIT compilation, buffer state and filesystem jitter are uncontrolled.

Read [baseline samples](baseline.txt) and [candidate samples](candidate.txt)
together. The figures below include observations that moved in both directions.

## Messages and wallet

| Measurement | Control | V21 |
| --- | ---: | ---: |
| Same-day wallet transaction median, 1 user | 1.781 ms | 1.920 ms |
| Same-day wallet transaction median, 10 users | 1.755 ms | 1.579 ms |
| Same-day wallet transaction median, 100 users | 2.905 ms | 2.258 ms |
| One / all 100 wallets rolling to another date, median | 2.645 / 3.571 ms | 2.220 / 3.540 ms |
| Same-day wallet WAL per batch, 1 / 10 / 100 | 277 / 1,989 / 18,148 B | 277 / 1,989 / 18,148 B |
| Paid visibility P99, 1 user and 1 / 3 Keys | 104 / 106 ms | 103 / 105 ms |
| Paid visibility P99, 1,000 users and 3,000 Keys | 106 ms | 107 ms |
| Paid admission median / P95, 1,000 users | 1.005 / 7.659 µs | 0.981 / 7.689 µs |
| Median allocated on that admission | 136 B | 56 B |
| 62-day global / one user / raw page medians | 734 / 20 / 8 ms | 758 / 21 / 13 ms |
| Credit projection rebuild | 34.292 s | 38.356 s |

The batch sample uses 100 warmups, then 600 same-day samples at each size
and 60 samples per date transition. The full transaction includes the Runtime
ownership check. The debit itself is one set statement at each size. No
same-day archive rows were created. The 100-user all-rollover P99 moved
from 5.066 to 7.254 ms across the 60 samples. The wallet post function and
the Messages batch algorithm did not change.

The Writer offers 10,000 records per case at 1,000 completions per second
in bursts of 20. The timer around `Settlement.admit` measures JVM admission
only. It excludes upstream work, network, model selection and HTTP authentication.
Visibility is observed from the committed Usage table at the fixture's polling
interval. An admission reading below the measurement noise does not imply
a general speedup. A single hot wallet using three Keys showed a P99 shift
from 29.351 to 126.200 µs even though both medians were below 0.55 µs.
The single-Key first paid run had a larger tail on both versions.

A [candidate-first repeat](reverse-candidate.txt) followed by the
[control](reverse-baseline.txt) used just the instrumented Writer workload.
With one user and three Keys, P99 was 30.759 µs on V21 and 18.995 µs on the
control. Median allocation was 96 and 136 bytes respectively. In this case
the candidate's admission tail was higher in both trials. For 1,000 users
the repeated P99s were 45.009 µs and 17.128 µs, in the opposite order to
the first pair. Repeated paid visibility P99s were 104 and 105 ms for
the hot three-Key case and 105 ms for both distributed cases. These
samples show timing variance and do not establish performance equivalence.
In the idle-video path the account checks the sign of the in-memory hold.
No new per-request database call was introduced. Treat tail latency under
sustained contention as a separate measurement from admission allocation.

The wallet report fixture has 2,000 wallets, 124,000 active wallet-days and
1,122,000 synthetic calls, with one million on the last day. The medians use
seven reads. It does not test 62 million or 186 million calls. The V19 upgrade
fixture independently retained the same PostgreSQL heap file and verified
one million unchanged amounts and unknown original price markers. In the
[upgrade run](video-after-read-removal.txt) V20 and V21 migration together
took 73 ms, excluding fixture creation, deployment and post-validation.

## Video

The [initial trial](video-initial.txt) included a redundant read of the
whole task after each receipt. The [next trial](video-after-read-removal.txt)
reused the updated task and the fields of the inserted receipt. At 1,000
active paid videos the finish median moved from 3.638 to 2.829 ms. The latter
run also exercised a migration in a separate process. Use the final isolated
run below for same-environment comparisons. SQL removes one read by construction.

| 1,000 active tasks, same user | Observation only | Paid |
| --- | ---: | ---: |
| Intent P50 / P95 / P99 | 1.602 / 3.047 / 4.767 ms | 1.457 / 2.492 / 4.021 ms |
| Finalization P50 / P95 / P99 | 1.472 / 2.582 / 3.546 ms | 2.870 / 4.752 / 5.957 ms |
| Intent and binding WAL per task | 2,366 B | 2,704 B |
| Resolution WAL per task | 1,766 B | 2,217 B |
| Reload balances, holds and pending tasks | 20.712 ms | 14.135 ms |

`VideoCostStudyTest` warms both paths with 50 orders each. It measures
sequential requests at stocks of 1, 100 and 1,000 with a real active Key in
PostgreSQL. It supplies a fixed quote and final observation, without the SDK,
an idempotency header, rendering or an upstream round trip. The in-memory
Key callback is stubbed in this comparison. The packaged video journey exercises
the actual Key, credential and policy checks. The paid case creates a durable
hold, updates the wallet and Key on success and commits an immutable receipt.
Observation also persists intent, binding, quote and receipt. Each count of one
is a single sample. A faster measured creation in one paid run is not evidence
of negative cost. At stock 100 the paid create median was 2.834 ms versus
1.700 ms for observation. The paid finish and WAL increases are recurring
costs. No remote performance or sustained concurrent video rate follows.

## Same-account Messages and video load

The [isolated HTTPS runs](video-mixed.txt) used the official SDK, a packaged
V21 Runtime and private PostgreSQL and Redis. The test archive SHA-256 was
`47d04a71e4b8a693608b6e29c71bdc65628aad84345fe76edba73adc7ef1f513`.
These samples predate the final change to replay handling and the task
timestamp display. This workload has no idempotency header and no failed
lookup. It exercises the real settlement path, not the simulated PG callback.

| Videos | Mode | Accepted | Video create P95 | Successful Messages | Messages P95 | Drain |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 100 | Paid | 100 | 266.27 ms | 80 | 305.88 ms | 10.16 s |
| 100 | Free | 100 | 264.92 ms | 82 | 221.04 ms | 10.17 s |
| 1,000 | Free | 1,000 | 205.96 ms | 171 | 210.69 ms | 7.31 s |
| 1,000 | Paid | 1,000 | 207.62 ms | 175 | 219.49 ms | 8.73 s |

Use [the mixed proof](../../README.md#seedance-video) with its two documented
topologies. Run `--scale-mode paid` and `--scale-mode free` separately at each
size. Both use one member and Key, an opening balance of 5,000 synthetic points
and zero-multiplier Messages. One text client waits 250 ms between completed
requests until the backlog drains. The 100-order workload uses 1 account,
2 submitters and 4 scheduled creates/s. The 1,000-order workload uses 10 accounts,
4 submitters and 16 scheduled creates/s. Both use 112 shared candidates and
100 chat replicas. Do not compare the two sizes as a scaling curve.

The 1,000 paid jobs reserved 1,873.643 points before the simulator released its
results. They settled 30.377 points once from 821 tokens each. The proof checks
the available balance, the live Key, task identity and the absence of residual
holds. Both batches used at most 20 upstream IDs per lookup and no individual
lookup. At 1,000 jobs, paid completion took an additional 1.42 s. The drain
includes timer phase, network, polling and account concurrency. The small run
also had a materially higher text P95 during paid work. A single pair per
topology cannot isolate the cause. These measurements support keeping the
durable reservation with the existing intent transaction, while keeping the
text path free of any new synchronous I/O. They do not establish a latency SLA.

## Customer reporting

A separate [seven-read fixture](video-customers.txt) seeded 124,000 successful
video receipts for 2,000 customers of one agent over 62 reporting days.
It exercises the new customer projection with no matching Messages calls.
The median overview was 408 ms. A 50-row page with its snapshot took 336 ms,
the complete 2,000-row CSV took 389 ms and a customer's first 50 receipts took
9 ms. All customers appeared active. The exact debit was 3,766.748 points.
Synthetic rows here test reporting only. They do not prove funds were moved.
A controlled provider proof was running during this sample. Measurements
exclude browser and network delivery and do not establish a production limit.

## Reproduction

Run with a private PostgreSQL fixture and `XA_CREDITS_STUDY=1`. Copy only the
instrumented `CreditWriterStudyTest` into an isolated control source snapshot.
Use the same Gradle and Java versions on both sources.

```sh
./gradlew --max-workers=1 :server_jvm:test --tests '*WalletPostingStudyTest' \
  :scenarios:chat-jvm:test --tests '*CreditWriterStudyTest' --tests '*WalletReportStudyTest'
./gradlew --max-workers=1 :scenarios:chat-jvm:test --tests '*VideoCostStudyTest'
./gradlew --max-workers=1 :server_jvm:test --tests '*RuntimeDatabaseTest.servicePoints*'
XA_CUSTOMER_SCALE=1 ./gradlew --max-workers=1 :scenarios:chat-jvm:test --tests '*CustomerScaleTest.closedVideoStatements'
```

Only the first command applies to both sources. For each invocation retain the
test reports before another filtered test invocation. PostgreSQL WAL observations
include concurrent writes within the private cluster.
