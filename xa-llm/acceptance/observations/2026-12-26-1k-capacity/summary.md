# Short-stream capacity on the current consumption path · 2026-12-26

## Inputs and interpretation

These are cold-start, short-only diagnostics on WSL2 Ubuntu, Intel Core
i7-12700H, Java 21.0.13.1+2-1-22.04.1-Ubuntu, PostgreSQL 17 and Redis 7.4.10. They reuse
[the main candidate](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51949769174)
from `9709baf5db8cdba8874d245af1f92857ed7b4c78` and an independent Host built against its SDK.
All model responses, users and credentials were synthetic. Each trial used a
fresh deployment and a new private database. No provider service was contacted.

| Input | SHA-256 |
| --- | --- |
| Runtime 5.2.0 | `adcebddeb28c4ff1476007ed1f29d8b12906fdc3f7306a688015f491aa718c80` |
| Server JAR | `7c12e5a524fe6dd254db860de842c624844245711c1acbea557d7eb8f9cc12a9` |
| Worker SDK | `850c5152223a196f5710a5de507d2fdf3da9b693c4f04c5e62ecb1518b0e8088` |
| Remote Host | `72b7e2af141e903ce4b8baff87e649a6bde4a6524b6d0912f52a415cf670e882` |

The [earlier v3 run](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51949787568)
had 75,203 same-interval stops and invalid timing. Hosted CPU, network timing
and CLI settings differ from the local diagnostics. No percentage regression
or improvement follows from their difference.

## Sequential trials

All trials retain two authorized members, managed and external supply,
400 Workers, a 200-item assignment batch and 256 candidates. The load
generator issues 1,010 independent requests per second, including 15-second
guards on either side of the three 30-second windows. There is no extra
warmup or automatic retry. A valid pass needs 30,000 verified stops in each
window plus 90,000 calls planned and completed within the same 90 seconds.
A timing or generator failure invalidates the measurement even when throughput
appears sufficient. Guard outcomes stay separate.

Each four-CPU run used logical CPUs 0, 2, 4 and 6. The six-CPU diagnostic
also used 8 and 10. Quota gives the Runtime ceiling, including both local
Providers. Split runs dedicate the first two CPUs to Runtime. Shared runs
allow the helpers and Runtime to compete on the same set. The CPU calibration
varied even between identical masks. Treat each row as a single observation.

| Trial | Logical CPUs | Runtime quota | Setting | Direct complete / 25,000 | Direct sender / origin p99 ms | Verified stops/s | Same interval | Status |
| --- | ---: | ---: | --- | ---: | --- | --- | ---: | --- |
| e0 | 4 | 2 | baseline | 25,000 | 8.9 / 22.8 | 1,010.50 / 1,010.90 / 1,011.30 | 90806 | invalid |
| e1 | 4 | 2 | buffer | 25,000 | 39.1 / 111.5 | — | — | invalid |
| e2 | 4 | 2 | sessions | 24,825 | 227.0 / 379.3 | — | — | invalid |
| e3 | 4 | 2 | shared | 25,000 | 6.0 / 6.3 | 1,001.60 / 1,010.80 / 1,008.33 | 89956 | invalid |
| e4 | 4 | 3 | elastic | 25,000 | 4.6 / 4.9 | 963.73 / 1,011.87 / 1,008.07 | 88933 | invalid |
| r3 | 6 | 3 | elastic | 25,000 | 3.5 / 3.1 | 1,017.73 / 1,011.37 / 987.47 | 89850 | invalid |
| e5 | 4 | 3 | reuse | 25,000 | 5.0 / 5.7 | 974.30 / 981.80 / 1,023.73 | 88818 | invalid |
| e6 | 4 | 3 | bounded | 25,000 | 20.9 / 79.1 | 935.57 / 997.20 / 1,010.70 | 87787 | invalid |
| e7 | 4 | 3 | startup | 25,000 | 5.1 / 16.7 | 856.13 / 886.90 / 924.80 | 79513 | miss |
| e8 | 4 | 3 | compile | 25,000 | 6.1 / 10.7 | 1,011.13 / 1,013.17 / 1,009.70 | 90765 | passed |
| verify | 4 | 3 | compile | 25,000 | 4.8 / 5.0 | 1,004.90 / 1,012.40 / 1,008.77 | 90506 | invalid |
| e9 | 4 | 3 | stable | 25,000 | 5.6 / 6.0 | 1,009.63 / 1,014.03 / 1,007.50 | 90714 | passed |
| final | 4 | 3 | pooled | 25,000 | 5.9 / 7.8 | 1,014.33 / 1,009.97 / 1,009.83 | 90755 | passed |
| audit | 4 | 3 | pooled | 25,000 | 4.0 / 5.1 | 1,014.13 / 1,011.50 / 1,008.90 | 90733 | passed |

| Trial | Guard before 429 / 504 / late / client refused | Scored 429 / 504 / late / client refused | Scored header send p99 ms | Peak sessions | Peak queued bytes | Runtime peak MiB |
| --- | --- | --- | --- | ---: | ---: | ---: |
| e0 | 2176 / 0 / 893 / 1032 | 0 / 0 / 0 / 0 | 222.304 / 13.712 / 10.339 | 512 | 216998 | 786.1 |
| e3 | 6923 / 509 / 438 / 1365 | 279 / 0 / 57 / 475 | 243.002 / 420.035 / 113.08 | 768 | 314453 | 900.4 |
| e4 | 6446 / 534 / 609 / 1604 | 1570 / 58 / 8 / 153 | 261.818 / 10.447 / 131.371 | 768 | 333551 | 915.1 |
| r3 | 3528 / 257 / 81 / 1084 | 250 / 0 / 13 / 0 | 11.693 / 15.994 / 360.111 | 768 | 263826 | 940.4 |
| e5 | 6109 / 491 / 811 / 1233 | 1423 / 0 / 197 / 245 | 17.597 / 539.808 / 112.458 | 768 | 337811 | 806.9 |
| e6 | 7256 / 0 / 435 / 1197 | 2694 / 0 / 83 / 176 | 226.703 / 424.426 / 5.792 | 512 | 325181 | 902.4 |
| e7 | 5414 / 0 / 456 / 900 | 10956 / 0 / 0 / 0 | 28.083 / 12.474 / 16.996 | 512 | 255882 | 666.4 |
| e8 | 3666 / 0 / 703 / 483 | 0 / 0 / 0 / 0 | 8.579 / 6.459 / 5.371 | 512 | 240053 | 806.2 |
| verify | 3749 / 0 / 499 / 579 | 214 / 0 / 8 / 0 | 228.851 / 8.624 / 6.471 | 512 | 270672 | 1110.5 |
| e9 | 3085 / 0 / 609 / 1025 | 0 / 0 / 0 / 0 | 8.123 / 6.06 / 6.741 | 512 | 253243 | 810.8 |
| final | 3322 / 0 / 708 / 420 | 0 / 0 / 0 / 0 | 10.432 / 6.404 / 5.634 | 512 | 206765 | 819.8 |
| audit | 2890 / 0 / 459 / 833 | 0 / 0 / 0 / 0 | 8.145 / 7.161 / 5.943 | 512 | 221699 | 783.6 |

## Usage reconciliation

Totals cover the whole deployment from precheck through drain, including
guards, refusals reaching Runtime and idle time. Direct traffic bypasses
Runtime. The thread columns are included in Runtime CPU. The PostgreSQL
estimate counts live child processes at drain. WAL covers the isolated
cluster. A missing observation is marked with a dash.

| Trial | Calls | Successful | Successful Tokens | Elapsed s | Writer / rollup CPU s | PG CPU s | WAL MiB | CLI SHA-256 prefix |
| --- | ---: | ---: | ---: | ---: | --- | ---: | ---: | --- |
| e0 | 119,425 | 117,249 | 352,571 | 215.5 | — | 6.49 | 122.0 | `7b62c265e3b7` |
| e1 | 150 | 150 | 1,274 | 92.4 | — | 0.11 | 0.6 | `7b62c265e3b7` |
| e2 | 150 | 150 | 1,274 | 93.0 | 0.06 / 0.0 | 0.10 | 0.6 | `a6a28d93ee2e` |
| e3 | 119,015 | 111,304 | 334,736 | 216.1 | 2.19 / 0.04 | 7.33 | 120.2 | `a6a28d93ee2e` |
| e4 | 118,976 | 110,368 | 331,928 | 217.2 | 2.31 / 0.04 | 7.63 | 120.0 | `a6a28d93ee2e` |
| r3 | 120,172 | 116,137 | 349,235 | 215.9 | 2.72 / 0.06 | 8.38 | 122.1 | `a6a28d93ee2e` |
| e5 | 118,864 | 110,841 | 333,347 | 218.3 | 2.31 / 0.06 | 7.98 | 120.0 | `804412dbc77e` |
| e6 | 119,459 | 109,509 | 329,351 | 217.2 | 2.32 / 0.05 | 7.86 | 120.1 | `f49a796d9e81` |
| e7 | 119,994 | 102,859 | 309,401 | 215.5 | 3.93 / 0.04 | 7.85 | 118.8 | `c907ad31c922` |
| e8 | 120,164 | 116,498 | 350,318 | 218.1 | 1.89 / 0.06 | 7.32 | 122.2 | `c343b5a497bb` |
| verify | 120,264 | 116,301 | 349,727 | 216.8 | 1.86 / 0.06 | 7.34 | 122.3 | `be04b71d57b7` |
| e9 | 119,716 | 116,631 | 350,717 | 216.7 | 1.85 / 0.06 | 7.23 | 121.9 | `76a7ccb871a0` |
| final | 120,222 | 116,900 | 351,524 | 216.8 | 1.86 / 0.06 | 7.35 | 122.4 | `5b6e4cf87041` |
| audit | 120,058 | 117,168 | 352,328 | 216.6 | 1.82 / 0.05 | 7.26 | 122.3 | `baa8fb18290f` |

## What the trials establish

- The split layout gave the load generator, model origins, Host, ingress,
  Redis and PostgreSQL two CPUs. On e1 and e2, direct calibration exceeded
  100 ms at p99 before any scored traffic. Their 150 database calls were
  the business precheck. They cannot isolate the effects of either setting.
- Sharing CPUs restored calibration in e3 and e4. In e3 all window rates
  cleared 1,000 but only 89,956 requests met the same-interval condition.
  The 768-session runs showed binding failures and refusals. The observed
  high-water mark in e4 reached 333,551 bytes, beyond the old 256 KiB budget.
  Retain the 4 MiB cap, without claiming that it alone improved throughput.
- The extra two CPUs in r3 were local to WSL. The final second saw about
  2.27 load cores and falling completions. In e5, keeping up to 1,024 idle
  client connections instead of 256 still left 356 new TLS handshakes in
  the second window and excessive send delay. Those requests include both
  connection time and time waiting on the client. The figures alone cannot
  establish the direction of causality. This experimental 1,024-entry override was removed.
- The e6 comparison restored 512 sessions and 256 idle connections.
  Binding timeouts disappeared in that run, but throughput still missed.
  With JVM tiered compilation capped at level 1 in e7, calibration and
  timing were valid. The service missed all three targets. Neither that
  compiler cap nor the larger client pool is a selectable profile.
- In e8, the Runtime retained all compiler tiers and used
  `-XX:CompileThresholdScaling=0.1`. On this host, sampling the surviving
  compiler threads about every three seconds showed roughly 50 CPU seconds
  by the start of short load, compared with 23 on e4. The final scoring
  window used roughly 0.03 compiler cores in e8 and 0.22 in e4.
  Those runs also differed in session limits and CPU calibration. Earlier
  compilation costs more at startup. The results support evaluating this
  configuration, without establishing compilation as the only cause.

## Limits of the evidence

For e8 the measured Runtime used 2.11, 1.87 and 1.41 cores. It took all
90,900 scored arrivals through a verified client stop. Of those, 135
finished after the scoring interval. The first 15 seconds of the cold burst
still lost 703 positions to late generation, 483 to client admission and
3,666 to the Runtime session limit. A passing scored interval does not
guarantee that an instantaneous cold burst succeeds.

The disposable database recorded 120,164 unique e8 calls. Its 116,498
successful calls match both the receipt log and the verified client stops.
The controlled precheck contributed 1,274 Tokens and the successful short
requests contributed 349,044. The day projection matched both counts and
the total 350,318 Tokens. The call relation with indexes occupied about
88.6 MiB. PostgreSQL proportional memory at drain was about 118.2 MiB.
The observed Usage threads are part of Runtime CPU. Their cost omits
synchronous request-side work, and the PostgreSQL measurement includes
other application activity. These results do not measure incremental
throughput loss against disabled persistence or large-history query cost.

The CLI evolved during the work. e0 and e1 predated the clean shutdown
marker check and per-thread counters. e2 onward recorded both. e5 onward
also reconciled token expectations from delivered synthetic calls. No
trial reported a known gap, pending writes at drain or dropped events.
These local diagnostics cannot replace the full main-branch workload or
the subsequent scheduled run.

The first default-entry reproduction (verify) recorded 90,506 same-interval
stops. It was **invalid** despite meeting all four numerical throughput
thresholds. There were eight late arrivals in the first window. That window
included 371 fresh TLS handshakes with a 440 ms p99 time to send headers.
Header send p99 across all first-window requests was 229 ms. The first e8
window had no new TLS handshakes. This warranted testing a 512-entry idle
pool without changing concurrency, preflight or retry behavior.

## Candidate setting

The e9 diagnostic (initially named `stable`, shipped as `pooled`) retained
the e8 settings with a single change. The client could keep 512 idle
connections instead of 256. It performed zero new TLS handshakes in the
scored windows. Runtime used about 2.08, 1.68 and 1.42 cores. The 15-second
pre-guard still had 3,085 session refusals, 1,025 client refusals and 609
late positions. All 90,900 scored arrivals completed. Of those, 90,714
finished in the same 90-second interval.

The 119,716 calls include every request that reached Runtime. There were
116,631 successes and 350,717 successful Tokens. Over 216.7 seconds,
including the direct control and idle time, the Usage threads consumed
1.91 CPU seconds and the private PostgreSQL processes about 7.23 CPU
seconds. WAL grew by 121.9 MiB. The usage relation with indexes occupied
88.5 MiB. Both figures are specific to these small synthetic records.

In the default-entry reproduction (final), all workload fields matched
e9 except the diagnostic setting name. Both used 3 Runtime CPU equivalents
on the same shared set of four CPUs, 512 active sessions, a 4 MiB shared
output budget, the default 256 candidates of this workload, 200 Items per
round, a 2 GiB JVM heap, full optimization with a 0.1 compilation threshold
scale and up to 512 idle client connections. No candidate made extra warmup
requests. In the final run 708 positions arrived late, 420 lacked a client
permit and 3,322 were rejected by Runtime in the pre-guard. The scored
90 seconds saw 90,900 complete responses without rejects or new TLS
handshakes. Of those responses, 90,755 finished in that interval.
Post-guard arrivals completed 15,150 out of 15,150.

Runtime used about 2.09, 1.76 and 1.43 cores in the three windows.
Peak aggregate queued output was 206,765 bytes and peak stream output was
1,443 bytes. The session and output counters drained to zero. The
disposable database had 120,222 calls, 116,900 verified successes and
351,524 successful Tokens. No price was configured in the load fixture.

The final CLI rejected the passing one-world diagnostic at both staging
and the formal Gate. Those two valid diagnostics demonstrate local feasibility
only. Neither the two-world GitHub run nor repeatability across hosted
runners can be inferred from these tests.

## Overload accounting and final check

A four-Worker wiring run initially failed reconciliation. It had 337
requests with an upstream status but 341 persistent calls. A caller can
hit its deadline after the Gateway has started work and before the proxy
receives a status. The original status count was not a complete ledger.

The revised proof reads the live Gateway counters only after drain.
They must match the persisted calls, verified receipts, successes and
successful Tokens exactly. Requests sent without an HTTP response bound
the difference from the ingress evidence. This changes no score or timeout.

| Four-Worker check | Upstream status | Sent without response | Gateway finished / unique calls / day counts | Successes | Successful Tokens |
| --- | ---: | ---: | --- | ---: | ---: |
| Normal, tasks | 333 | 5 | 338 / 338 / 338 | 305 | 2,521 |
| Interrupted, tasks | 276 | 4 | 280 / 280 / 280 | 245 | 1,989 |
| Short, each | 345 | 0 | 345 / 345 / 345 | 345 | 1,199 |

The normal Smoke passed. The interruption changed the main score to 9/10
and correctly produced a miss. The downward probe completed 10/10 and
recovery passed. Both reports staged successfully and neither could pass
the formal Gate.

The final 400-Worker check (audit) used this new reconciliation and the
same selected budget. It recorded 120,058 finished calls, 120,058 unique
rows and the same day count. The 117,168 completed calls matched both
the verified receipts and the independent client stops. The four Token
fields, controlled call expectations and daily counters agreed on 352,328
successful Tokens. The scored cohort completed all 90,900 arrivals, with
90,733 in the same interval. There were no scored HTTP failures, new TLS
handshakes, unknown responses or fixture timing issues. Peak queued output
was 221,699 bytes. Runtime used 2.09, 1.79 and 1.39 cores by window.
The earlier cold guard still had 2,890 session refusals, 833 client
refusals and 459 late positions. No settings or gate thresholds changed
between final and audit.

The three consecutive local checks with the selected resources passed.
A short-only result cannot verify the 600-second task workload or
reliability on independent hosted runners.
