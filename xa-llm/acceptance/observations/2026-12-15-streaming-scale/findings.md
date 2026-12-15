# XA LLM streaming scale on WSL2, 2026-12-15

**One RPC Task sustained a full 30-second arrival cohort at 1,000/s in one scan.
The highest rate meeting the three-run rule was 500/s.** We verified 1,024 WSS
Workers in the same environment and observed every one of them complete work.
Two of the three B10 confirmation environments never reached full readiness.
The [suite summary](summary.json) therefore records `complete=false`. Treat the
1,024-Worker windows as observations with an unresolved startup risk.

This is an isolated short-stream-v1 experiment. It used Runtime, Worker SDK
and independent Java Hosts built from
[eaded087f](https://github.com/quiaingmuarua/xa_mass_platform/commit/eaded087fd0edcc09816f4283effeb07c1ed2d8e),
with the local measurement changes identified by the file hashes in
[workload.json](workload.json). The experiment used one i7-12700H with 16
visible logical CPUs, real Redis and loopback TLS. Controlled origins sent
two 64-byte text deltas and finished at 8 ms. No external inference ran.
See [environment and calibration](environment.json) and [execution checks](reconciliation.json).

## How much did admission buy?

Each row below has 64 Workers and inventory target 32. The 1,000/s arrival
cohort has 30,000 requests. The last column counts HTTP 504 without observed
binding. The p99 describes successful streams only.

| Point | Tomcat | Sessions | Verified/s | Runtime 429 | p99 ms | 504 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| A0 | 200 | 64 | 290.27 | 21,274 | 923 | 16 |
| A1 | 640 | 64 | 303.17 | 20,892 | 788 | 18 |
| A2 | 640 | 128 | 315.80 | 20,158 | 905 | 314 |
| A3 | 640 | 256 | 259.30 | 20,970 | 1,890 | 1,080 |
| A4 | 640 | 512 | 253.10 | 19,716 | 2,216 | 2,502 |

Every configuration reached its reservation cap. A2 and A4 also recorded
five HTTP 502 responses each without observed binding. At 512 sessions more
requests waited, and Redis commands per completion grew from 62.72 at A1
to 246.31. A0 and A1 confirmation medians were 304.85/s and 303.83/s.
The original challenge at its unchanged settings gave 296.73/s.
The 64-session limit explains many immediate refusals. Increasing admission
alone does little for successful throughput on this supply.

![Admission, verified throughput, refusal rate and latency](admission.svg)

## Which resources helped?

At 1,000/s the two-Host scan moved from 256.80/s at 64 Workers to 419.73/s
at 128 with inventory 64. With inventory 128, moving from 128 to 256 Workers
raised the result from 389.13/s to 829.60/s. At 256 Workers, raising inventory
from 128 to 256 gave 669.57/s. Spreading those 256 Workers across eight JVMs
gave 892.53/s. Increasing to 512 Workers at the same inventory yielded
960.67/s. Beyond this point the default-batch scan showed diminishing
returns. Doubling inventory at 512 Workers gave 813.47/s. At 1,024 Workers
the two inventory settings yielded 904.63/s and 787.97/s.

![Worker and candidate steps with the two dispatch controls](supply.svg)

The strongest single comparison changed only the existing assignment batch
from 100 to 1,000. Inventory matched Worker count at 256 and used the
1,000-candidate ceiling at 1,024. Each scan point had one window per rate.

| Workers | Control → enlarged | Verified/s at 1,000 | p99 ms | CPU ms/success | Redis/success | Verified/s at 2,000 |
| ---: | --- | --- | --- | --- | --- | --- |
| 256 | B5 → C1 | 669.57 → 1,003.40 | 2,149 → 302 | 8.48 → 5.30 | 84.61 → 50.79 | 514.87 → 581.23 |
| 1,024 | B10 → C3 | 787.97 → 964.80 | 2,557 → 844 | 9.27 → 8.22 | 63.23 → 54.37 | 636.43 → invalid |

C1 completed 30,102 verified responses inside the window including warmup
arrivals. All 30,000 measured arrivals completed after allowing drain. This
accounts for the apparent 0.34% overshoot. Session counters span warmup
through drain and include 2,298 C1 refusals outside that successful cohort.
The measured completion count is independent of those counters.

![Window throughput and resource cost](efficiency.svg)

## What repeated?

The final selection was A0, A1, B7 and B10. Each entry uses at least two
valid windows. Dashes indicate insufficient repetitions. The final row
comes from a separate earlier selection and remains outside the final summary.

| Point | Workers / Hosts | Inventory / batch | 500/s | 1,000/s | 1,500/s | 2,000/s |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| A0 | 64 / 2 | 32 / 100 | 312.80 | 304.85 | 292.37 | 286.33 |
| A1 | 64 / 2 | 32 / 100 | 313.80 | 303.83 | 295.97 | 287.50 |
| B7 | 512 / 8 | 256 / 100 | 499.87 | 973.63 | 769.93 | 712.65 |
| B10 | 1,024 / 8 | 1,000 / 100 | — | — | — | — |
| C1, earlier | 256 / 2 | 256 / 1,000 | 499.83 | 997.43 | 858.50 | 623.73 |

At B7 all three 500/s cohorts completed, with median p99 263 ms. At 1,000/s
the three windows gave 960.83, 973.63 and 997.53/s. Even the last had 20
unbound 504s. At 2,000/s the two valid runs saw 39,863 and 37,106 Runtime
429s per 60,000 arrivals. The third had two late offers. Across all valid
2,000/s observations the high was 773.93/s in an earlier C1 repetition.
Raising the arrival rate above 1,000/s frequently reduced useful throughput.

C1 is the best lead on efficiency. Its independent 1,000/s repetitions
gave 900.97, 997.43 and 1,002.57/s. Two completed the entire cohort.
Median CPU cost was 5.40 ms and median Redis use was 50.81 commands per
success. The weakest repetition had 2,843 refusals and 111 unbound 504s.
B7 is the demonstrated repeatable 500/s choice. Leave production sizing
unchanged until the comparisons repeat under representative traffic.

## What limited the result?

- **Readiness.** Thirteen isolated starts timed out before qualification.
  Six were attempts to fill the same two missing B10 repetitions across
  resumed segments. Registration ranged from zero to 988 IDs. Host detail
  includes HTTP/2 wait stacks in some snapshots. That observation cannot
  identify the blocking component. For a minimal reproduction use B4
  with two 128-replica Hosts, or B10 for eight Hosts, and inspect the last
  Host's registered IDs, open sockets and Prepare progress at the 180 s limit.
  The reported verified total is zero until the entire topology passes.
- **Actual use.** The completed B10 confirmation environment had 1,024
  distinct verified Workers, all participating at 500 and 1,000/s. It
  obtained 999.20/s at 1,000 with ten unbound 504s. Its 2,000/s window had
  19 late offers. In the B10 scan, 1,016 Workers completed requests at
  2,000/s. During its 30 idle seconds the eight Hosts together used 0.058
  CPU cores, 1,976 MiB summed RSS, 3,365 threads and 2,128 FDs. RSS can
  count shared pages multiple times. The same scan's 1,000/s window used
  about 1% of the available Provider slot time. Slot use measures generation
  alone. Waiting for scheduling or final delivery can occupy other resources.
- **Cold and sustained traffic.** Eight qualified worlds observed an initial
  sparse probe timeout without a bound Worker or origin. The experiment
  retained these failures separately and then measured sustained traffic.
  A cold miss cannot satisfy the mandatory two-model recovery probe. All
  completed environments passed recovery and ended with zero reserved slots
  and zero queued bytes. The longest measured drain was 2.26 s.
- **Buffer pressure.** B7 confirmation repetition two at 1,500/s recorded
  76 overflow events across warmup and measurement through drain. Among
  measured arrivals there were 74 bound 502s and two SSE errors. These
  observations warrant tracing but cannot prove request-level causality.
  No observed success failed content, routing, uniqueness or receipt checks.
- **Measurement limits.** Direct two-origin calibration delivered 50,000
  requests in the 2,500/s cohort. Eight origins had 240 late offers there
  and passed separate 500, 1,000, 1,500 and 2,000/s controls. SDK and
  lightweight controls each completed 250 calls per topology. Fourteen
  scored windows had generator lag. Their raw outcomes remain visible and
  are excluded from representative results. Shared-machine contention,
  different startup order and one-pass scans limit causal inference.

**Next experiment.** Repeat B5 and C1 in alternating order at 1,000/s on
256 Workers. Hold admission, inventory, two Hosts and offered load fixed.
Measure actual assignments per round, time to first binding and wait for an
eligible Worker alongside p99 and cost. This tests whether a larger dispatch
budget consistently avoids falling behind. Keep a sparse probe after
idle and separate startup failures from steady traffic. The data already
supports a single RPC Task reaching the target in individual windows.

## Evidence and limitations

The initial scratch directory under WSL disappeared during the investigation.
Its samples are excluded. We repeated the experiment in durable build storage.
[Segments](segments.json) identifies the four retained execution segments.
Resume carried only complete windows from cleaned environments under the same
measurement identity. Selection changed as interrupted scan points became
available. The [final table](summary.md) covers all 35 scan windows and 40 of
48 final confirmation windows plus separate controls in the raw aggregates.
Seven scan windows were invalid. The remaining eight planned B10 confirmation
windows never started. The runner returned a nonzero exit for incomplete setup.

- [Final cases](cases.jsonl), [per-second counts](timeline.jsonl) and
  [qualification, idle costs, recovery and cleanup](reconciliation.json)
  include the two final failed setups. [Earlier interruptions](interruptions.json)
  include eleven more, with successful cleanup and Redis privacy checks.
- [Earlier cases](earlier-cases.jsonl), [timeline](earlier-timeline.jsonl)
  and [worlds](earlier-worlds.json) preserve 24 additional B6 and C1 windows.
  Across the disjoint 99 scored observations the 3,765,000 planned arrivals
  yielded 1,622,800 complete responses including drain. This mixed count
  includes invalid observations and should never be used as a rate.
- [Existing workload checks](regressions.json) retain the release smoke,
  source smoke and original single-rate control. The short source 500/s
  smoke had 12 late offers. The full scale matrix stays local and manual.
