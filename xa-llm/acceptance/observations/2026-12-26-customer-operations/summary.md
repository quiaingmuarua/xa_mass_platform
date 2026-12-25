# Customer reporting and access · 2026-12-26

## Installed product

A disposable WSL Ubuntu installation used the local Runtime ZIP built from
`a5df42032b7e9ab45cdafea8003f2e155b1d9154`. The customer acceptance
scripts are in `772c155a5`. This was a local candidate, before later UI
and query projection refinements. All identities, upstreams and credentials
were synthetic. Each run owned and removed its PostgreSQL and Redis fixtures.

| Artifact | SHA-256 |
| --- | --- |
| Runtime 0.0.354 | `4d07de0d98c14555e754ce0105b3b97eb3c0265f39143a463e35a7a9e8d5c6d7` |
| Server JAR | `4d8483f3482e480edd34da913ae6223c8623b524537a7d4fbe487dc414a40b5b` |
| Independent Java Host | `72b7e2af141e903ce4b8baff87e649a6bde4a6524b6d0912f52a415cf670e882` |

The [previous candidate](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51801027444)
initialized V7. Its JAR digest was
`b30d7e7c1d0daf0f7ac2af527b2fb3643956af5b91599b2a19bd7ccdc0d9a452`.
After V8, account rows, memberships, multipliers and a priced historical
call matched. No customer assignment was inferred. The previous binary
rejected compatibility validation and startup. Its attempt left no run
marker. The current binary still verified the database.

The [two-Host exercise](../../README.md#persistent-usage) checked nine
successful calls against independent Token observations. Two agencies saw
separate customers sharing VIP, one direct customer stayed private and an
ungrouped customer without calls appeared in the correct list. Browser CSV
and HTTP export matched byte for byte. With an agent disabled the old key
failed, a new enrollment rolled back and the assigned customer retained its
original personal key. Reissuing the agent key restored visibility.
The exercise also checked cancellation, failure, restart, temporary writer
failure and a new database restored from backup.

The [Operator Journey](../../README.md#operator-journey) passed all eleven
stages. It observed 72 completions, five controlled faults and fourteen
denied Messages. No missing execution receipt, cross-channel result or
unexpected simulator debit was recorded. The subscription capacity sequence
was 12, 8, 6, 4, 12. The first attempt at browser enrollment timed out on
a label selector. The next journey failed the old six-account expectation.
The revised workload checks all eight expected IDs, including the agency
and ungrouped customer, without changing the call or delivery assertions.

## Read costs

`CustomerScaleTest` ran with the source in `772c155a5` on an Intel
i7-12700H workstation, WSL Ubuntu, 16 guest processors, 20,481,904 KiB guest
memory, PostgreSQL 17.12 and OpenJDK 21.0.13.1 with 4 JVM processors and
768 MiB heap. Each distribution seeded a new database, 1,000,000 calls over
90 days, 20 agencies, 2,000 customers and 200 without calls. The 30-day
window contained 333,334 calls. The selected agency had 90 active customers
and either 16,667 or 166,667 calls. The same model and Token vector were
used across customers. The local workstation was shared with development.

Twenty sequential samples per operation include the first query. P95 is
the 19th sorted observation. The overview measurement adds the first 50
customers with the same snapshot. The global report includes trend and
percentiles. Export covers all 2,000 customers, including encoding and a
local HTTP response buffer. Browser rendering, network latency and
simultaneous writes are outside this measurement.

The initial implementation queried totals, trend and both ranks separately.
At 50% traffic share the first run exceeded the 1,000 ms target. The revised
overview uses grouping sets in one query. Global agency ranking now aggregates
per user before joining the ownership table. Each report remains a dynamic
SQL query. No daily table, background job or inference-path lookup was added.

| Load | Version of the workload | Overview + page P95 ms | Global P95 ms | CSV P95 ms |
| --- | --- | ---: | ---: | ---: |
| Even | Initial local implementation | 283 | 1,937 | 446 |
| Half | Initial local implementation | 1,210 | 2,184 | 491 |
| Even | First grouped implementation | 145 | 1,499 | 445 |
| Half | First grouped implementation | 623 | 1,628 | 555 |
| Even | Final component run | 146 | 1,674 | 507 |
| Half | Final component run | 740 | 1,716 | 533 |

The final run met the respective 1,000, 3,000 and 10,000 ms targets.
The response buffer for a full export held 388,137 and 380,217 bytes.
The aggregate call table and index sizes were 736,264,192 and 738,410,496
bytes. There is no extra per-call agency field. Roster preparation uses
memory proportional to the visible customers. The server fetches export
rows in batches of 100 and the browser holds the CSV until the row count
and record boundary are confirmed.

Two additional single `EXPLAIN (ANALYZE, BUFFERS)` probes per distribution
compared the join shape with just active customer count and USD aggregation.
For even traffic the nested loop performed 333,334 assignment index lookups
before aggregation and 1,800 after it (976.532 vs 288.969 ms). With
concentrated traffic the plans used a different join strategy (488.735 vs
161.276 ms). The final hash join saw 1,800 users. This comparison is
sensitive to planner statistics, shared buffers and competing work.
It isolates the join cost and does not time the complete ranked report.

## Final sorted samples in milliseconds

```text
Even overview + page [76, 95, 97, 100, 100, 104, 105, 106, 109, 116, 118, 123, 132, 140, 140, 140, 142, 143, 146, 178]
Even global ranking [1458, 1469, 1489, 1490, 1504, 1505, 1511, 1511, 1535, 1546, 1547, 1547, 1555, 1558, 1578, 1599, 1652, 1673, 1674, 1724]
Even csv [401, 405, 406, 409, 418, 437, 438, 449, 454, 454, 456, 460, 460, 476, 480, 481, 496, 502, 507, 542]
Half overview + page [538, 541, 543, 546, 572, 582, 584, 588, 597, 618, 621, 646, 655, 660, 669, 693, 698, 707, 740, 799]
Half global ranking [1334, 1394, 1423, 1427, 1442, 1447, 1472, 1488, 1496, 1506, 1533, 1534, 1538, 1579, 1611, 1634, 1679, 1689, 1716, 1743]
Half csv [414, 426, 441, 447, 452, 458, 461, 462, 464, 470, 478, 487, 508, 514, 518, 527, 528, 529, 533, 558]
```
