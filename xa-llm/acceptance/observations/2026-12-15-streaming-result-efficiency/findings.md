# Streaming Result efficiency · WSL2 · 2026-12-15

Same source harness and Host JAR, local Redis, WSS and synthetic Messages.
V0 is `393e44672`, V1 `5f5bdf52f` shares Result observation and V2 `a9c65f4f2`
adds targeted writer signals. Use the [existing workloads](../../capacity/README.md)
with each build's verified inputs. Values are medians of eligible windows.
CPU is Runtime plus Hosts per success. Terminal measures origin end to client stop.

| Case | Build | Runs | Verified/s | Redis/success | CPU ms/success | Terminal p50 ms | End-to-end p99 ms |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| hold-30-1 | V0 | 3 | 0.80 | 4,552 | 346 | 63 | 30,256 |
| hold-30-1 | V1 | 1 | 0.80 | 389 | 243 | 67 | 30,267 |
| hold-30-1 | V2 | 3 | 0.80 | 424 | 271 | 36 | 30,275 |
| B10 at 1,000/s | V0 | 3 | 998.27 | 55.08 | 6.91 | 71 | 831 |
| B10 at 1,000/s | V1 | 1 | 997.57 | 27.01 | 6.15 | 41 | 659 |
| B10 at 1,000/s | V2 | 2 | 996.50 | 27.11 | 5.76 | 34 | 698 |

Each 24-client long window completed 96 arrivals in 120 s. Separate diagnostics
for 24 ten-second requests found 5,785 / 221 / 268 Result reads across V0/V1/V2.
High-frequency CPU was 76.6 / 68.3 / 57.0 ms per success in one window each.

B10 used 1,024 Workers, 512 sessions, inventory 1,000 and batch 100. Four starts
timed out, including both attempts at the last V2 repetition. Sparse cold misses
persisted. V2's two measured cohorts missed 27 and 25 bindings per 30,000 arrivals.
B7 (512 Workers, inventory 256) had two additional startup failures. One completed
window per build yielded 996.47 / 999.20 / 1,000.80 verified/s and 29,749 / 29,976 /
29,965 successes. All completed environments passed recovery and receipt checks.

**Lower cost, no demonstrated throughput gain or stable 1,000/s.** In a separate
B7 JFR diagnostic, 543 of 546 sampled submissions had one dispatch check.
Submission to claim p99 was 908 ms and publication to Result processing p99
was 1,592 ms. Investigate these intervals separately under load.
