# XA LLM streaming scale · WSL2 · 2026-12-15

One RPC Task completed all 30,000 measured arrivals at 1,000/s in one scan.
**500/s was the highest rate that passed three independent repetitions.**
The largest topology had 1,024 verified WSS Workers. All participated in
one confirmation environment. The other two B10 setups timed out.

[Source build](https://github.com/quiaingmuarua/xa_mass_platform/commit/eaded087fd0edcc09816f4283effeb07c1ed2d8e)
on an i7-12700H, 16 visible CPUs. The [local scale suite](../../capacity/README.md#scale-exploration)
used short-stream-v1, 15 s warmup and 30 s measurement. Direct calibration
passed 2,500/s on two origins and 2,000/s on eight. Seven of 35 scan windows
were invalid. The table shows individual valid scans at 1,000 arrivals/s.

| Point | Sessions | Workers / Hosts | Inventory / batch | Verified/s | p99 ms | CPU ms/success | Redis/success |
| --- | ---: | --- | --- | ---: | ---: | ---: | ---: |
| A1 | 64 | 64 / 2 | 32 / 100 | 303.17 | 788 | 11.33 | 62.72 |
| A4 | 512 | 64 / 2 | 32 / 100 | 253.10 | 2,216 | 13.49 | 246.31 |
| B5 | 512 | 256 / 2 | 256 / 100 | 669.57 | 2,149 | 8.48 | 84.61 |
| C1 | 512 | 256 / 2 | 256 / 1,000 | 1,003.40 | 302 | 5.30 | 50.79 |
| B7 | 512 | 512 / 8 | 256 / 100 | 960.67 | 1,576 | 7.70 | 59.26 |
| B10 | 512 | 1,024 / 8 | 1,000 / 100 | 787.97 | 2,557 | 9.27 | 63.23 |
| C3 | 512 | 1,024 / 8 | 1,000 / 1,000 | 964.80 | 844 | 8.22 | 54.37 |

C1 finished 30,102 verified responses inside the window including warmup arrivals.
An earlier selection repeated C1 at 900.97, 997.43 and 1,002.57/s. Two passed.
B7 reached a median 973.63/s at 1,000 and 712.65/s across two valid 2,000/s
windows. Runtime rejected over 37,000 of 60,000 requests in each of those two.

The final selection completed 40 of 48 confirmation windows. The suite exited
nonzero for incomplete startup. Across resumed segments 13 setups timed out
and eight qualified environments had a sparse cold binding miss. All completed
environments recovered both models and returned reservations to zero. Detailed
runs and plots remain local.

Increasing admission alone shifted losses toward binding timeouts. The batch
limit affects both TaskItem inspection and Worker refill. Isolate those costs
at B5 and C1 before choosing a production optimization.
