# Short-stream-v1 · WSL2 · 2026-12-15

**250/s was the highest tested rate achieved three times.** All three 500/s
and 1,000/s windows saturated. At 1,000/s the median verified completion rate
was 294.0/s (29.4% of target). No rate between 250 and 500 was tested.

[Workload](workload.json) · [machine and binaries](environment.json) ·
[per-window results](cases.jsonl) · [per-second counts](timeline.jsonl) ·
[reconciliation](reconciliation.json) · [summary](summary.md) ·
[aggregates](summary.json) · [run record](run-record.json)

## What ran

The [measurement code](https://github.com/quiaingmuarua/xa_mass_platform/tree/cb096ff20c2a17e0a384db974a20da596a7b3787/xa-llm/acceptance/capacity)
ran from the repository on a 16-logical-CPU i7-12700H under WSL2. Other
development activity shared the machine. Runtime and SDK were released
4.23.0 (e0f09222a), Host 4.22.0 (7c40b5993). Two independent JVMs each
supplied one distinct model on 32 Workers. Each short stream carried two
64-byte deltas from an 8 ms synthetic origin. This is a local release-pair
measurement. Compare source Nightly runs separately.

Direct calibration completed 25,000/25,000 requests with 1,249.9 stops/s
in the measurement window. Both the official SDK and lightweight control
completed 250/250 calls. All 24 windows yielded usable measurements, with
all nine temporary worlds checked for cleanup and privacy. The 12 main
cohorts submitted 166,500/166,500 planned requests. All 86,251 origin calls
in those cohorts completed with a corresponding receipt. Whole-batch
reconciliation includes warmup. Every main repetition involved all 64 IDs.

## Where work was lost

| Main target/s | Median verified/s | Cohort successes | Runtime 429 | 504 / 502 without observed binding | Median successful p99 ms |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 100.23 | 9,000 / 9,000 | 0 | 0 / 0 | 210.0 |
| 250 | 249.83 | 22,500 / 22,500 | 0 | 0 / 0 | 213.5 |
| 500 | 313.33 | 28,160 / 45,000 | 16,817 | 23 / 0 | 870.0 |
| 1,000 | 294.00 | 26,591 / 90,000 | 63,309 | 98 / 2 | 885.7 |

Window rates count completions including arrivals before the window.
The 1,000/s cohorts include 189 successes during drain. Model A completed
12,915/45,000 and B 13,676/45,000. No eligibility or receipt error was observed.
The increase in failures at higher load makes successful-response latency
alone misleading. The three default-ingress controls each recorded exactly
900 completions and 2,100 gateway rejections at 100/s. The primary windows
used the isolated 2,000/s ingress and observed no gateway 429.

At 1,000/s the generator's worst per-window p99 was under 5 ms. Median
observed process CPU was 4.8 cores on the shared host. Runtime plus Host CPU
rose from 8.62 ms per success at 250/s to 10.51 ms at 1,000/s. Redis commands
rose from 57.3 to 63.64 per success. Failed work is included in those costs.
The observed CPU total cannot rule out a saturated thread or a serialized step.

## What to investigate next

**Trace how long admitted calls occupy the 64 session reservations before the
origin starts.** At 1,000/s, the median of origin-start p99s was 839.7 ms,
compared with 148.3 ms at 250/s. Median origin duration was 9.29 ms and
origin occupancy stayed below 5% of available slot time in each 1,000/s window.
Origin finish to client stop had a median of 48.37 ms. That interval includes
receipt observation and transport. These timings do not isolate the 40 ms
observer or prove a specific Matching, Pacer or Kernel bottleneck.

Increasing candidate count from 32 to 64 with a fresh scope lifted median
verified throughput at 1,000/s from 294.0 to 344.33/s and reduced the median
of successful p99s to 497.7 ms. All three controls still saturated.
Configuration order was fixed and the JVMs were restarted, so this comparison
does not establish a production setting. Before raising the admission limit,
separate admission-to-binding, binding-to-origin and receipt-to-writer-exit
time on the same load. Count waiting calls and refusals alongside occupancy.
An idle origin alone cannot prove a Worker was claimable.
