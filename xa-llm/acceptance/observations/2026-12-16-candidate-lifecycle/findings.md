# Idle supply and exact recycling · 2026-12-16

On WSL2, the original production build `a80e4abbb` (same production sources as
`67c4d4687`) and `82f07da62` used local Redis 7.4.10 and controlled upstreams.
A clock-controlled Redis test traced one fence through qualification, recycling
50 ms later, stale take and failed exact acquisition. Recent HOT and unrecycled
controls acquired normally. Advancing HOT time to the previous slot instead
made an already observed disconnect STALE. The fix keeps Worker time and drops
only confirmed recycled fences from [Matching stock](../../../../worker_matching_jvm/README.md#inventory-and-refill-bounds).

## Two batches of 16 at 16/s, no retry

One Host, one synthetic model, HTTPS/WSS, verified Worker properties and routes,
3,072 sessions, virtual Servlet threads, 1,000 candidates, batch 100, 5 s binding,
60 s leases, production recycle age and TTL. Runtime and Host each had four JVM
processors and a 4 GiB heap. JFR counts operations. A completion requires
one correct origin stream, intact consumer SSE and a correlated Runtime receipt.

| Condition | Completions | Confirmations / rejected | First origin ms (range) |
| --- | ---: | ---: | ---: |
| Original 2,500, 30 s idle, two reproductions | 5/32, 6/32 | 1,354 / 1,349 and 1,307 / 1,301 | second run 573 |
| Fixed 64 and 512, 30 s idle | 64/64 | 64 / 0 | 586–678 |
| Fixed 2,500, no extra wait ×3 | 96/96 | 96 / 0 | 571–604 |
| Fixed 2,500, 30 s idle ×3 | 96/96 | 110 / 14 | 458–982 |
| Fixed 2,500, 65 s idle ×3 | 96/96 | 96 / 0 | 442–585 |
| Same parked Task after 35 s ×3 | 96/96 | 98 / 2 | 184–283 |
| Same parked Task after 65 s ×3 | 96/96 | 96 / 0 | 167–310 |

Cold runs started with no Task or stock. Paired wake runs verified Kernel idle
park, retained the same Channel and found 1,000 ready entries after 35 s versus
1,000 pending expiry after 65 s. Confirmation attempts per successful claim
averaged **1.073 cold and 1.010 wake** across the six idle runs each.
At 30 s the second original run used 22,958 Redis commands and 18.20 CPU s
(Runtime + Host). Fixed runs used 17,536–18,415 and 14.64–21.62 CPU s per pair.
Per success, 3,826 → 566 commands and 3,033 → 532 CPU ms including failures,
startup work on first use and background activity within the client windows.

**Remaining cost.** Across six idle cold runs, 21,094 admissions split into
6,000 retained, 192 successful, 14 rejected and 14,888 removed before take
(70.6%). Recycle can still win against take. The cleanup eliminates the stale
queue but leaves nearly one recycle per idle Worker. Preserving network evidence
while separating candidate age merits a separate decision.

## Independent checks

The Java Simulator used two 1,000-Worker Groups with prepared RPC Tasks,
30 s idle, an exact capability TARGET, ANY and endpoint Direct. The real
execution-witness Handler paired each token with its registered replica and
returned JSON null. Original → fixed completions and rejected confirmations
were TARGET 30 → 32 and 235 → 2, ANY 19 → 32 and 997 → 0. Direct completed
32 both times without Pool acquisition. The standard performance lane's
task-targeted path selects Worker IDs, so it cannot substitute for this TARGET.

In the [2,500-stream workload](../2026-12-16-managed-streaming-capacity/findings.md)
the first fixed run completed 15,569/15,569, averaged 2,363 useful calls in
flight and used 39.6 Host CPU ms/completion. All Workers participated. Peak
Host/Runtime threads were 54/56. Drain took 31.17 s. All 125 cancellations
cleared and 125 new calls completed. First-text p99 rose from 4.06 to 6.54 s
while origin emission drift p99 rose from 1.13 to 3.16 s. The first B10 short
window at 1,000/s was invalid (204 late, 5,688 Runtime rejections, 24,108
verified after drain, 802.9/s in-window). Use the PR's paired reruns and
fixed-commit workflow receipts for comparison. Neither initial timing
establishes a throughput regression or a new operating limit.
