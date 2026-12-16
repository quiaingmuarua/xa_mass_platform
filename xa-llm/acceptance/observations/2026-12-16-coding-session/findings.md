# Coding sessions and Provider affinity · 2026-12-16

**Revised Provider model.** Isolated Runtime and SDK from `09d559c3151d90da1e4e7f088b4a128896d82220`,
independent Host JAR SHA-256 prefix `c6d18016eb55`. Controlled origins only.
[Workloads and replay](../../README.md#session-routing-and-pi).

| Control | Observation |
| --- | --- |
| Six WSS Workers, two Hosts, three Providers | With A/p1 and A/p2 occupied, B/p1 established affinity. Ten subsequent turns reused B/p1 with all eligible Providers represented. Four overlapping requests used both B/p1 slots and borrowed A/p1 and A/p2. The next returned to B/p1. |
| Reconnect and expand | The same Task and session used all three B/p1 slots after expansion. Existing IDs survived. The final control verified 38 completions and one Stop including byte boundaries. Redis positive control passed with zero marker hits over 14,548 observed commands. |
| Natural vs weighted first choice | Ready samples immediately before requests showed A/p1, A/p2, B/p1 at 1, 2, 2. Ordinary requests selected 40/0/0. Fresh sessions selected 9/18/13. All 80 and the held call had unique verified completions. These samples cannot establish long-term fairness or availability beyond stock. |
| Protocol | The SDK preserved a synthetic thinking signature through a tool round trip, split JSON arguments, usage, cache control, extension fields and native response model. The original model-only shared capacity case still reached peaks 2 and 1. |

The first combined distribution and reconnect experiment returned 502 when
closing the held stream after over 60 seconds. The fixed lease was unchanged.
Separate the distribution observation from the functional cases and release
held work before the restart. That adds one fresh hold to the final control
compared with the earlier 37 completions. The inventory sample immediately
before dispatch is separate from the draw under the Pool lock. Deterministic
Matching tests check the exact intervals.

## Earlier experiments before Provider affinity

Isolated candidate `20a361d9002aaf5fc21447be11027096c6fcd228`.
The independent Host consumed that SDK (JAR SHA-256 prefix `9fda6da57e53`).
The test driver subsequently gained explicit readiness barriers and HTTP
version headers.
No staging change. No result below compares two live suppliers.

| Evidence | Observation | Limit |
| --- | --- | --- |
| Direct Claude Code 2.1.345, three Pi questions, one resumed session | 11 main Opus requests, 2 delegated reviews with 4 and 2 requests. 17 distinct request IDs, 17 local model spans, peak overlap 2, all observed attempts 1. Input elapsed 13.1 / 30.6 / 38.9 s. | CLI reported 2 / 10 / 4 turns under `--max-turns 6` per prompt. The middle prompt has six main model requests. The CLI counter and HTTP counts differ. Auxiliary calls outside those spans are unknown. |
| Main history | 6 Read, 5 Grep, 2 Agent. 218,129 cache-read and 61,053 cache-create tokens, 5,948 output. Two request shapes. The third input enabled delegation and its first request reported zero reads after seven consecutive prefix continuations. | One observation. No source switch experiment or attribution to shape alone. Model spans measure client requests, including upstream wait. |
| Claude Code 2.1.346 through XA LLM, one Go Haiku session | 5/24 submissions, all bound to one Go Worker, 5 verified receipts, complete stops and Go billing markers. Three inputs took 6.9 / 9.8 / 15.9 s. 16 ordinary input, 18,071 cache reads, 10,490 cache writes, 6,274 output. HTTP inputs grew from 3,038 to 34,379 B. | Single eligible source. Four consecutive cache continuations. No inference about the value of affinity or the actual subscription price. No natural crossing of 256 KiB. |
| Pi `83b3438d3008`, isolated edit | One successful Read and two Edits to `cache-stats.ts`. The original passed public and differential checks but queried an unrelated historical price. The edit passed all three checks with no correction. | The client did not separately read every caller requested. The oracle establishes behavior and price access on fixtures. It cannot rule out all temporary allocations or establish explanation quality. |
| Earlier Source design, two controlled HTTPS origins | 22 completions with unique corroborated receipts and one cancelled stream. Natural three-way wave L/R/R, preferred wave R/R/L with a concurrent L session. Both peaks 2. Home R returned after release. Parallel initial calls used L and R, the earlier completion R won. | A held call kept the Channel active for both waves. Waiting for all four ready samples after every single request timed out on an idle Channel. No inference that absence from stock means a busy Provider. |
| Byte limits | Exact digests at 256 KiB, +1 B, 512 KiB, 1 MiB, 2 MiB. +1 B above 2 MiB returned 413. With no supply, 18 concurrent 2 MiB inputs filled 32 MiB, 16 expired at binding, two returned 429 before admission. | First probe on reconnect alone returned 504. Repetition waited for scheduling qualification before a fresh 2 MiB call and a small call, both 200. |

**Resource review.** For one deliberately quote-heavy 2 MiB JSON request,
JFR outside-TLAB events of at least 500,000 B summed to 58,589,392 B in
Runtime and 47,243,592 B in the receiving Host, reproduced twice. The nested
JSON path produced ~8 MiB individual WebSocket buffers, builder growth and
UTF-8 copies. These are cumulative allocations over an isolated interval,
distinct from peak live bytes. Keep the small default. Before increasing deployment
limits, measure the actual mix and reduce repeated encoding. Session preference
retains at most 4,096 digest entries per Runtime. Matching scans the bounded
bucket directory and skips deferred stock. Neither change creates per-session
threads, leases or Worker Facts reads.

**Decision.** The Provider control shows concurrent use without pinning
Workers. Estimating time or token savings still requires equivalent live sources,
matched histories and comparable cache state. Opaque identifiers, private code,
raw prompts, spans and receipts stay out of the repository.
