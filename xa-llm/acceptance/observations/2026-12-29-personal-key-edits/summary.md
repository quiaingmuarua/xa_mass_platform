# Personal Key management cost · 2026-12-29

Local comparison of the XA LLM control plane in WSL Ubuntu, OpenJDK 21 and
PostgreSQL 17. The baseline was `82a4db4f5`. The second run used the
single-key write and approval-index changes in `737c0b853` before the
final same-timestamp ordering refinement. The final code replaces an edited
key in its existing list position. The timed version sorted that owner's
list after the edit.

The disposable [Consumption fixture](../../../chat-api/src/test/java/com/xa/mass/worker/javase/ConsumptionTest.java)
seeded three keys per synthetic consumer, two channels and one assignment per key.
It used 100 consumers and 10 groups, then expanded that database to 10,000
consumers and 100 groups. Each implementation started with a fresh database.
After loading the snapshot, each of six rounds renamed, paused, resumed and
reset an existing key, issued and revoked another, then approved a remote binding.
Removing the approval prepared the following round. The table reports the
median of rounds 2–6 for each operation, including the database transaction.
Bytes are allocated by the calling Java thread as observed with `ThreadMXBean`.
They exclude other threads, the browser and PostgreSQL.

| Active keys | Operation | Before ms | After ms | Before bytes | After bytes |
| ---: | --- | ---: | ---: | ---: | ---: |
| 300 | Rename | 5.111 | 1.870 | 159,424 | 42,760 |
| 300 | Pause | 5.224 | 1.718 | 158,856 | 42,264 |
| 300 | Resume | 5.547 | 1.722 | 158,856 | 42,264 |
| 300 | Reset | 6.262 | 1.947 | 160,512 | 60,656 |
| 300 | Create | 7.465 | 3.090 | 172,304 | 89,136 |
| 300 | Revoke | 4.152 | 2.144 | 152,352 | 69,304 |
| 300 | Remote approval | 5.807 | 2.405 | 124,832 | 16,664 |
| 30,000 | Rename | 107.560 | 10.444 | 14,412,072 | 3,337,024 |
| 30,000 | Pause | 82.095 | 9.396 | 14,411,552 | 3,336,576 |
| 30,000 | Resume | 92.708 | 9.156 | 14,411,552 | 3,336,576 |
| 30,000 | Reset | 92.208 | 13.430 | 14,413,208 | 5,040,936 |
| 30,000 | Create | 101.794 | 14.018 | 14,423,864 | 6,754,072 |
| 30,000 | Revoke | 102.707 | 11.752 | 14,405,200 | 6,735,192 |
| 30,000 | Remote approval | 79.637 | 2.193 | 10,917,040 | 16,616 |

A separate rename at each size changed one row of `llm.personal_keys` and
one settings revision in both versions. Comparing PostgreSQL row versions
showed no change to assignments, spend or remote approvals. The work saved
was finding the row and building unrelated indexes. Copying the changed
immutable maps still depends on directory size.

A single group change removed the direct channel for 300 keys at the larger
size. It took 423.343 ms and 17,328,152 bytes before, 329.438 ms and
18,177,088 bytes after. Allocation increased in that sample. Group edits
retain bulk validation and persistence. One sample cannot establish a trend.

Local scheduling and concurrent development activity affect elapsed time.
These observations describe the sampled management calls only. They establish
no hardware threshold, inference throughput or deployment latency guarantee.
