# Consumption storage and reporting · 2026-12-26

The full study supports using the daily totals for routine customer and
platform reporting in Release Preview. A heavily filtered report can still
time out. **The final source has no full-size latency sign-off.** The first
trial has little P99 headroom and the later trials do not replace it.

## Scope

The [full measurements and plans](full.json) cover schema V8 at
`f060fbab3`, followed by the V9 Runtime ZIP `0.0.35502` at `ca605b58d`.
The [subsequent samples](followup.json) identify their own artifacts,
failures and test conditions. Both files retain artifact digests. The
[study instructions](../../README.md#reporting-at-scale) describe the
current opt-in procedure. The original harness was recorded in `c84a903a2`.

The shared i7-12700H workstation ran WSL Ubuntu with 16 visible processors,
about 19.5 GiB memory and PostgreSQL 17.12 on the Linux filesystem.
The packaged JVM used Java 21.0.13, two active processors and a 768 MiB heap.
A private network contained Redis, two Java Hosts, the gateway and a
controlled HTTPS Messages upstream. All accounts, keys and traffic were
synthetic. The seed covered 62 Shanghai dates including the current date,
20 agents and 2,000 customers. One agent had half the roster. The first
31 dates spread traffic across 1,800 users. The rest directed about half
the calls to one user.

## Core experience during the full study

A and B used the previous and new Runtime respectively. C added monthly
member, customer, agency and platform reads. D added a slow TLS download,
analytics, an over-budget query, storage and trace reads. R ran separately
during the initial scan since a CSV requires published totals. All cases
included login, directory reads, enrollment, login disable and key rotation.

The sequential client targeted five starts per second. Each A–D result
pools three alternating Native and Playground rounds of 240 calls. The
initial R had one round. All 3,160 calls, including 40 warm-ups, matched
the upstream execution count and unique committed receipts with the
expected channel, Worker, reported input and output, and terminal.
Throughput reflects this client load. The test did not measure gateway
saturation or serve a million inferences per day.

Latencies are client milliseconds, nearest rank. The last two columns
show the largest P99 from any one round per case.

| Case | Calls/s | First P95 | First P99 | Total P95 | Total P99 | Worst first | Worst total |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A | 4.276 | 240.33 | 258.69 | 287.67 | 290.02 | 259.70 | 366.66 |
| R | 4.270 | 233.66 | 254.74 | 285.63 | 297.46 | 254.74 | 297.46 |
| B | 4.316 | 236.35 | 252.87 | 287.46 | 292.31 | 270.50 | 326.76 |
| C | 4.278 | 235.85 | 252.56 | 286.85 | 290.37 | 256.70 | 294.04 |
| D | 4.370 | 233.73 | 254.25 | 287.44 | 340.00 | 270.20 | 365.28 |

P95 and P99 allowances over A were the larger of 5% or 20 ms and 10%
or 50 ms respectively, with at most 5% throughput loss. D total P99 rose
by **49.98 ms**. The pooled values met the original thresholds by a narrow
margin. Variation across rounds prevents attributing an individual stall
to a single cause.

| Report P95 in ms | C (179 samples) | D (175 samples) | Target |
| --- | ---: | ---: | ---: |
| Latest 50 calls for a customer | 67.23 | 102.55 | 300 |
| Member detail and current month | 127.22 | 164.91 | 500 |
| Agency overview and first page | 209.30 | 260.00 | 1,000 |
| Platform month by agent | 290.17 | 351.43 | 2,000 |

During C and D the slowest disable, reissue and enrollment took 34.24,
18.99 and 21.16 ms. In B without reports, one disable took 1,102.86 ms and
a reissue 201.79 ms. R also had a 137.76 ms disable. Their causes remain
unconfirmed. D sampled at most eight Runtime connections including the
ownership session. Peak observed waits were 191 ms for a read permit and
17 ms for a connection. No measured round reported temporary writes or
deadlocks. Across the three D rounds Java used 49.11 CPU seconds with
0.24 s of reported GC time, and surviving PostgreSQL processes used 100.62
CPU seconds over 164.76 s elapsed. This can miss exited processes. Peak
sampled JVM RSS was 442 MiB and PostgreSQL PSS 244 MiB, excluding OS cache.

## Reconciliation, storage and recovery

The 62,000,000-row ledger occupied 70.59 GB with indexes. The heap used
52.91 GB, message lookup 7.31 GB, user-time 4.51 GB, call UUID 2.50 GB,
time 1.95 GB and sequence 1.39 GB. A repeatable sample of 15,695 rows
averaged 810 bytes per composite row. Standard price components averaged
85 bytes, group and consumption fields 53, and routing and execution
evidence 284. The identifiers here were longer than those in the
[earlier study](../2026-12-26-customer-operations/summary.md).

At 1,138.5 bytes per indexed call the estimate is 1.14 GB/day or
416 GB/year at one million calls per day. Three million per day would
mean about 212 GB for 62 days or 1.25 TB per year. This excludes WAL,
backups, projections and maintenance space. The 186-million-call case
is an extrapolation. No retention job limits disk growth.

* Migration and restart took 8.38 s. The first published cumulative result
  followed 502.33 s after starting the upgrade. The derived table and
  indexes occupied 143.11 MB. WAL advanced 3.15 GB during this interval.
  PostgreSQL reported 6,785,879 updates, 6,223,424 heap-only updates and
  an estimated 12,044 dead tuples.
* Independent SQL found zero differences across 62,003,160 calls and
  111,601 user-days. After adding three million calls and 2,000 customers
  while stopped, it found zero differences across 65,003,160 calls and
  113,601 user-days. The checks covered request, completion, interruption
  and free counts, all four successful Token categories, both successful
  USD amounts and both partial amounts. They took 201.38 and 145.14 s.
* Ledger size grew to 73.87 GB and the expansion generated 20.53 GB of
  WAL. Reopening processed the tail. A single request for the first page
  of a 3,001-customer roster took 479 ms. Cumulative temporary writes
  including offline reconciliation reached 12.03 GB.
* The packaged backup of the 74.03 GB database took 673 s and occupied
  3.48 GB. Repetitive synthetic values compress well. The 954 s restore
  to a fresh database matched migration and deployment identity, the
  checkpoint, day and call counts, sequence, input and output, and both
  amounts. The smaller packaged proof checked every row.

## Incremental work

On `47ae28aa9` the writer accepted 200/s then 1,000/s for 30 s each, and
a separate run offered 600/s then 3,000/s. The 50 ms observer measured
visibility P99 of 435 ms for 36,000 and 143 ms for 108,000 new calls.
Both recovered all records. Cache and workstation conditions varied.
The 20-sample customer study on 333,333 rows of a million-call fixture
measured agency P95 of 79/57 ms, global 241/217 ms and buffered CSV
148/120 ms for uniform/skewed traffic. The prior study used a different
date interval and included default percentiles.

The fixed-cardinality test compressed 36 four-minute windows with 1,800
users. Each window ran one incremental transaction after inserts in batches
of at most 100. Counts, Tokens and fixed-point amounts matched. CPU covers
both phases. CPU and WAL figures depend on the physical working set.

| Measure | 100,000 calls | 300,000 calls |
| --- | ---: | ---: |
| User-day keys touched across all windows | 51,114 | 64,165 |
| Insert WAL (MB) | 101.93 | 315.89 |
| Projection WAL (MB) | 23.27 | 30.76 |
| Incremental transaction P95 (ms) | 48 | 80 |
| PostgreSQL child CPU (s) | 4.78 | 13.70 |
| Test JVM CPU (s) | 1.40 | 3.00 |
| Shared blocks read / hit | 81 / 1,991,943 | 178 / 5,587,140 |

Scaling those windows alone gives about 1.25 GB and 3.47 GB WAL per
logical day. Accelerated loading into a large indexed table produced
substantially more. The first two 62-million-row loads took 41.6 and
46.7 minutes and generated 321.38 and 321.14 GB of cumulative WAL. With
128 MiB shared buffers and a 1 GiB WAL target, the first cluster reported
497 requested checkpoints and 34.46 million full-page images by 55.3
million rows. The UUID index accounted for 47.37 million of 47.84 million
index blocks read into shared buffers. OS cache can serve those reads.
Measure actual steady checkpoint pressure before sizing a deployment.

## Limits and subsequent fixes

* The early 124,000-row pilot exposed a concurrent HTTP 429. Ordinary
  readers gained four waiting places for at most 500 ms. Earlier 72-call
  pilots also exceeded tail budgets. With that sample count P99 is the
  maximum. A post-restart Manager observation timed out. Both fixtures
  now require live connections and scheduling eligibility before DESCRIBE.
* In D0 an HTTP 422 took 1,997 ms P95. The original assertion did not
  distinguish a timeout from a size refusal. The unordered candidate
  check could scan the heap. The revised query follows the time index,
  limits sparse pages and separately checks each refusal code.
* With a 10 GiB memory high mark and 12 GiB maximum, the second full
  trial on `47ae28aa9` stopped in R. A 30-day analysis of a single customer
  with roughly 8,333 scattered calls returned 422. The exact error code
  was not retained. This remains a failed observation.
* On a separate two-million-row diagnostic fixture, 8,334 matching
  calls were spread one per 240 rows. With the first quarter vacuumed,
  an index-only plan still made 6,252 heap fetches. Projecting the amount
  let PostgreSQL choose a bitmap scan. The cold probe took 920 ms at
  default prefetch and 303/304 ms at four. This supports a transaction-local
  default for one admitted user analysis. It does not establish the root
  cause of the 422. Explicit database settings remain intact.
* The short trial on `950902230` found no threshold misses and reconciled
  130,400 calls. The subsequent full load stopped by request during
  preparation, after 31 logged dates. It produced no serving measurements.
  Neither a three-round rebuild nor the uninterrupted five-minute freshness
  check is certified here. The final read-boundary fix was verified by
  a focused regression at 50,000 and 50,001 calls.

## Operational paths

ZIP 0.0.35502 also passed all eleven Operator Journey stages with 72
completed calls, five controlled faults, fourteen denials and no missing
receipts, cross-channel delivery or unexpected debits. The separate #345
import retained the original Key and eight prices and rejected a fabricated
zero amount.

On ZIP 0.0.35505, exclusively locking the daily table blocked the monthly
report. The operator could still list, enroll, disable and reissue accounts.
A member kept using the original Key. The agent saw the committed detail
before unlock and the report caught up once. The browser proof covered
Native, Desktop, Playground, CSV, credential revocation, restart and lookup
by both IDs. Locking the call table separately preserved the live terminal
and disclosed a write gap. A blocked-output test verified release of
database and analysis permits independently of Nginx buffering.
