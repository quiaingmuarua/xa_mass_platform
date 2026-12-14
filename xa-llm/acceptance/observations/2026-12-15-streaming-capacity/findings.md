# 2026-12-15 · Streaming capacity on Linux x86-64 / WSL2

**Decision.** Preserve the released execution path. At the tested load, the
strongest reason to investigate scheduling is the loss of access to a narrow
model when long requests occupy all its eligible slots. First reproduce the
allocation trade-off with the same A/B/C population. The experiment alone does
not establish a better policy, generic scheduling failure or a production SLO.

## Evidence and comparison rules

[Reproduction](../../capacity/README.md) · [workload](workload.json) ·
[environment and calibration](environment.json) · [median tables](summary.md) ·
[structured summary](summary.json) · [window measurements](cases.jsonl) ·
[resource aggregates](resources.jsonl) · [evidence accounting](reconciliation.json).

- The Runtime and SDK were 4.23.0, with the 4.22.0 Host and local asynchronous
  upstream. The i7-12700H exposed 16 logical CPUs. Each service JVM used an
  active processor count of four. These are shared-machine measurements.
- Of 123 retained windows, 104 were measured and 19 reached saturation.
  All 311,281 complete end-to-end calls matched a unique receipt and a checked
  response within their batch. Totals include warmup and drain, exclude direct
  calibration and separate probes. The other 108 origin calls were the three
  consumer-interference cases. Compare the full request funnel before quoting rates.
- The first segment ended after the shared-model tests for reporting purposes.
  Its first stalled-reader trial exceeded the 90 s drain budget when consumption
  resumed through a small TCP window. The fixture required forced teardown.
  Exclude that entire interference world including its preceding six windows.
  In the second segment, close at 12 s and sample unread client bytes. All
  interference cases, including the reference, ran again in a fresh world, then
  the soak ran in another. The retained 11 worlds all passed cleanup and the
  privacy precheck. See both local source commits and calibration values in
  environment.json. Compare within each segment. Parallel CPU calibration
  differed by about 14%. The released binaries stayed identical.

## Findings

1. **The default ingress sets a visible limit.** At 48 offers/s with 16 slots
   the original local configuration completed 1,800 of 2,880 measured arrivals
   and rejected 1,080 with 429. With raised ingress rates the same cohort
   completed 2,189 of 2,880, with 301 HTTP 429, 384 HTTP 504 and 6 HTTP 502.
   The 504s had message IDs but no bound Worker header or origin activity.
   Direct calibration reached 315.75 short calls/s. No result describes a
   public deployment capacity.
2. **Capacity tracked replica count in closed loop.** From 8 to 64 slots,
   short streams rose from 17.47 to 147.52 complete/s and two-second streams
   from 3.60 to 28.80/s. Every replica participated. Provider time occupied
   55–58% and 90–91% of available slot seconds respectively. In open loop the
   50% and 85% references ran without observed failures. All nine 120% windows
   saturated. For 64 slots, median completion was 147.85/s at the 120% rate
   and all three windows showed 429s. Reserved session capacity includes work
   outside the Provider interval. A gap between these measurements cannot be
   attributed to a particular Kernel, Matching or delivery operation.
3. **Event rate costs CPU.** With 8 KiB of text per stream, 5, 20 and 80
   deltas/s consumed 29.37, 42.04 and 92.34 ms of Runtime plus Host CPU per
   success. Actual encoded bytes differ. Median Redis ops/s varied from 3,965
   to 4,048. The separate high-frequency JFR profile showed no data loss and
   no recorded JavaMonitorEnter events for ShortSseSessions. Thresholded JFR
   does not rule out short lock waits or wakeup costs. These measurements do
   not justify changing shared locks or HTTP flush semantics in isolation.
4. **Input size and active time behaved differently.** From 4 to 240 KiB the
   median TTFT p95 varied between 494 and 507 ms. There was no clear monotonic
   CPU slope. At 24 callers and 30-second generation, moving from 1 to 20
   deltas/s raised combined CPU from 225 to 607 ms per success while Redis
   stayed near 3.7k ops/s. The 1 Hz case used about 4,589 commands per success.
   Active duration matters even when little text is produced. The total includes
   background work and result observation. Attributing it all to the 40 ms
   observer would require separate measurement.
5. **Narrow-model contention is visible below aggregate saturation.** With
   eight long B callers, A completed 1,440/1,440, B completed 288/288 and C
   completed 684/720. In 33 of C's 36 timeouts, B occupied all four right
   slots for more than 4.8 s during the request. The left origin used at most
   six of twelve slots during those full intervals. This is simultaneous
   upstream occupancy, not evidence that a particular idle Worker could have
   been claimed earlier. The third repetition saw neither full right-side
   occupancy nor C failures. With fourteen B callers, A fell to 1,004/1,440
   and C to 469/720. Reproduce with the three shared cases and inspect
   contention.C in the window records. P95 over observed deltas alone misses
   the requests which never received one.
6. **Interference and recovery.** Normal streams completed 972/972 with
   slow readers, 984/984 with stalled readers and 984/984 alongside cancellations.
   Each stalled reader had 8,394 bytes pending at close. No origin write stall
   crossed 100 ms (`backpressure_not_observed`). Downstream accumulation alone
   cannot prove end-to-end backpressure protection. All 36 deliberate first-delta
   cancels ended at the origin within 15.2 ms of the observed close. Under
   overload the normal group completed 803/873. All 16 calls in each subsequent
   probe succeeded within 5 s of the measurement window ending. The final
   reference completed 972/972.
7. **Thirty-minute mix.** All 15,638 measured arrivals completed. Five-minute
   rates ranged from 8.50 to 8.99/s. Runtime end RSS rose from 469 to 480 MiB,
   Host RSS from 335 to 337 MiB. File descriptor peaks dropped from 125/66
   (last active window, Runtime/Host) to 99/42 during idle. The 32-call probe
   passed after the two-minute idle interval. See [six windows and idle](soak.json).
   The test gives no guarantee about longer-running stability.
8. **Redis retention merits a separate check.** The five-minute windows'
   sampled Redis memory peaks increased from 3.70 to 10.35 MB, with a
   10.32 MB peak during idle. A [separate local check](redis-retention.json)
   used the same release pair with 16 replicas and two 30 s Short batches.
   After 64, 1,120 and 2,176 completed calls the Task Items hash and Item
   Score sorted set had the corresponding numbers of entries. Both still
   had 2,176 entries after 65 s idle. Counts and sizes came from SCAN in
   the disposable scope between windows. Each array records key count,
   member count and approximate MEMORY USAGE bytes by domain and structure.
   [Result consumption](../../../../kernel_jvm/doc/runtime-redis/task-result-runtime-redis-shape.md)
   leaves these structures intact. The [optional terminal Item policy](../../../../server_jvm/README.md#rpc-terminal-item-retention)
   has a longer horizon and separate eligibility rules. Confirm retention
   for the intended deployment before extrapolating Redis sizing. This
   diagnostic neither identifies the entire soak delta nor proves a leak.

## Follow-up

Reproduce the shared-8 case before changing placement. Report how often C
times out while B occupies all four right-hand slots, alongside B completion
and total throughput. For CPU work, compare equivalent body sizes at fixed
event rates with more detailed profiling. Keep both studies separate from
the hourly business evaluation. No production limits or policies were changed.
