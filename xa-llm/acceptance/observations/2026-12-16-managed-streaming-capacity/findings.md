# Managed streaming capacity · WSL2 · 2026-12-16

One Host and one Provider reached **2,500 overlapping HTTPS calls** through XA LLM.
The origin was controlled. No inference provider account, WAN quota or billing behavior was tested.

## Controlled observations

Same machine, 16 logical CPUs, Java 21, Redis 7.4.10, one inference Channel.
At 8 JVMs × 128 Workers, before/after Manager adoption (`96b660ca7` → `c2cdd8503`),
31 s idle samples gave 3,367 → 303 Host threads, 1,916 → 1,155 MiB summed RSS and
2,128 → 1,112 FDs. Host Prepare requests fell from 1,024 to 16. Sequential readiness
took 42.1 → 39.7 s. Each scope also had a separate, denied Consumer registration probe.

For the concurrency challenge, use a fresh local scope, 3,072 sessions, virtual servlet
threads, 1,000 candidates and the usual 5 s bind / 60 s lease. Runtime and Host used
`ActiveProcessorCount=4` and 4 GiB heap limits (820 MiB per Host for five JVMs).
Ramp 2,500 closed clients over 20 s, replenish with distinct requests for 180 s, then drain.
The eight generators waited two seconds after failures before starting independent new requests.
Each 4 KiB request targets 150 ordered 64-byte deltas at 5 Hz over 30 s. No retries.
Average concurrency integrates origin time clipped to the 180 s window. Useful concurrency
counts only calls with correct content, unique execution, Worker binding, SSE stop and verified receipt.
Counts cover ramp through drain. RSS is sampled Host peak, summed across JVMs.

| Host topology | Complete / submitted | Peak | Average / useful | Workers completing | RSS MiB | Drain s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| One shared runner (`c2cdd8503`) | 7,000 / 23,227 | 2,500 | 1,476 / 975 | 2,422 | 1,221 | 56.5 |
| Five JVMs × 500, same origin budget | 15,192 / 15,192 | 2,500 | 2,353 / 2,353 | 2,500 | 2,541 | 31.4 |
| One JVM, five runners (`a80e4abbb`), concurrent Boot tests | 14,689 / 14,689 | 2,500 | 2,259 / 2,259 | 2,500 | 1,138 | 30.9 |
| One JVM, five runners, isolated repeat | 15,329 / 15,329 | 2,500 | 2,363 / 2,363 | 2,500 | 1,079 | 30.5 |

The single-runner cohort lost 12,995 requests to HTTP 502, 35 to 504 and 3,197 to SSE errors.
Two OkHttp TaskRunner scheduling methods appeared in 297 of 477 Host execution samples in
a 7 s profile. Splitting writer and ping scheduling retained one Manager, backend and Dispatcher.
Both five-runner runs also cleared 125 cancelled streams and completed 125 fresh calls.
The separate run used 41.2 Host CPU ms per completion including drain, versus 75.1 before partitioning.
Its successful-call p99 to first text was 4.06 s, including the initial ramp. The direct HTTPS control
completed 2,500/2,500. Origin p99 worst per-stream emission drift was 1.13 s via XA (3.10 s with Boot tests).
Use these as same-machine capacity observations. Timing and cost do not establish a production SLA.

**Cold admission remains a separate risk.** With 2,500 verified connections, the first 16 short calls
in each separate single-JVM run completed only three times (13 HTTP 504). The concurrent Boot
run and five-JVM control each returned 15 HTTP 504 and one HTTP 502 in that initial cohort.
The rejected or timed-out calls did not reach the origin. Investigate first refill and binding next.
Restart without the snapshot recovered all 2,500 IDs. Its own first 16 calls gave 4 completions, 11 HTTP 504 and one HTTP 502.
At 64 occupied slots, an extra request timed
out unbound. Cancelling one closed the origin call, the same Worker completed a new request and
the 63 peers finished. Production defaults and scheduling policy stayed unchanged.
