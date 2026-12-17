# XA LLM usage observation · 2026-12-17

## What was exercised

Runtime, SDK and independent Host built from `3d016ddc410dac4307aa2afe16a8d748a4c0e326`.
Later edits refine assertions, narrow-screen layout and documentation.
Local controlled HTTPS origins, real WSS, isolated Redis 7.4.10 and official SDK.
No public deployment or paid inference.

- Two Hosts and three Providers produced 39 distinct Message IDs for 40 requests.
  38 verified completions, one cancellation and one oversized input rejected before submission.
  SDK and origin identities agreed with usage rows across 10 independent, 7 initial,
  20 reused and 2 borrowed selections. The two consumers could not read each other's
  records. Admin totals reconciled across all three users. The Redis witness found
  no private markers. Alias requests counted under the actual model.
- The independent Gateway Only case returned 6 completions in 10 requests.
  One local rejection, upstream 429, truncated stream and consumer interruption
  accounted for the rest. Completed input/output fields totaled 12/3 across 6 samples.
  The single tool sample reported 128 cache reads and 32 writes, with no text latency.
  No Provider identity appeared without affinity. In an additional Runtime, an operator
  with `runtime.view` read configuration and self usage but both global views returned
  403. Read-only setup alone lacked the Redis witness's required hash write. Adding
  one unbound request exercised the normal write path and confirmed one binding timeout.
- After full GC on JDK 21, synthetic retained heap above a warmed baseline was
  21,238,568 bytes after 32,768 finishes and 21,268,304 after another 262,144.
  The class histogram showed 21,505 counters (1 + 4,096 users + 1,024 models +
  16,384 pairs), 10,000 records and 10,000 history entries. The 1,000 global
  records overlapped personal history. This is a representative identifier mix,
  not a JVM heap ceiling. Long identifiers and less overlap can increase retention.

## Fixed arrival comparison

WSL, i7-12700H. The [fixed-rate challenge](../../capacity/README.md#fixed-rate-challenge)
ran `--case stream-1000 --repetitions 1` in fresh environments, changing only
`-Dxa.mass.scenarios.llm.usage-enabled` on the Runtime. Stock 32, 64 sessions,
64 Workers across two Hosts. Each run kept 15 s warmup, 30 s measurement and
receipt checks. The global default page was read every 3 s during warmup and load.
Three 1,250/s direct calibrations missed 7, 73 and 82 offers respectively
(off 1, on 1, off 4). All three passed the existing 1,000/s recalibration.
All eight measured windows were valid and saturated at 999.9–1,000.04 sends/s.

| Order | Verified/s | Completed | Runtime 429 | Unbound 504 | Success p95/p99 ms | Runtime CPU ms/success | Redis cmds/success | GC count/summed s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Off 1 | 310.37 | 9306 | 20694 | 0 | 431 / 641 | 9.69 | 31.76 | 35 / .148 |
| On 1 | 313.37 | 9399 | 20601 | 0 | 429 / 695 | 8.76 | 33.20 | 38 / .256 |
| On 2 | 311.10 | 9311 | 20687 | 2 | 427 / 704 | 9.86 | 31.77 | 37 / .275 |
| Off 2 | 309.10 | 9270 | 20728 | 2 | 418 / 670 | 9.85 | 31.43 | 35 / .171 |
| Off 3 | 311.87 | 9357 | 20643 | 0 | 425 / 664 | 8.88 | 32.66 | 37 / .149 |
| On 3 | 308.03 | 9241 | 20759 | 0 | 391 / 578 | 10.71 | 30.70 | 35 / .187 |
| On 4 | 312.47 | 9374 | 20626 | 0 | 411 / 723 | 9.43 | 32.11 | 43 / .325 |
| Off 4 | 312.20 | 9356 | 20643 | 1 | 393 / 608 | 10.78 | 30.45 | 33 / .283 |

Rates use verified finishes inside the window. Counts use the 30,000 arrivals
including drain. CPU divides sampled Runtime core use by verified throughput.
All four enabled environments drained to 45,604 starts and finishes including
controls, probes and warmup. Each enabled read saw 1,000 retained records.
Median read time across 60 probes per setting was 7.38 ms off and 11.85 ms on.
The disabled response is smaller. There was no separate no-read control.

## Engineering assessment

Off/on medians across windows were 311.12/311.78 verified/s, 9.77/9.65 Runtime
CPU ms per success and 31.60/31.94 Redis commands per success. Sampled peaks
off/on ranged over 155–166/135–167 MiB heap, 578–611/591–628 MiB RSS,
160–192/152–185 native threads and 202–211/200–210 FDs. No repeatable throughput
or CPU loss appeared. The third pair nevertheless cost 21% more Runtime CPU per
success with observation. The local observer performs no Redis operations.

The first pair prompted three alternating repeats. Treat differences within
10% in the paired series' median as ordinary variation for this review.
Median p99 rose from 652 to 699 ms, worse in three pairs. Median sampled GC time
rose from .160 to .266 s per window. For successful arrivals at or above each
window's p99, median time before origin entry ranged from 754 to 978 ms, and
origin entry to client completion from 38 to 58 ms. Most delay preceded upstream
work. The samples cannot separate JVM allocation pressure, scheduling and machine
variation or establish a causal link to observation. The 64-session limit dominates
rejections. No capacity or scheduling settings were changed.
