# XA LLM streaming capacity

These Linux experiments are isolated from staging and model subscriptions.
The manual baseline exercises the released Runtime and the real Java Host on
loopback HTTPS, Nginx, WSS, Redis and HTTP. A deterministic asynchronous
origin supplies the generation time and the stream. No model-quality or WAN
capacity claim follows from this workload.

The [managed Host investigation](https://github.com/quiaingmuarua/xa_mass_platform/blob/b6137ee629960076b38405374867661a37e13848/xa-llm/acceptance/observations/2026-12-16-managed-streaming-capacity/findings.md)
used a separate controlled HTTPS origin and a closed population of 2,500 clients.
Its time-weighted concurrency and cold-start observations are independent of the
fixed-rate Nightly. The temporary workload did not change the suites below.

## Fixed-rate challenge

The [first WSL2 measurement](https://github.com/quiaingmuarua/xa_mass_platform/blob/0f34d31541d452800d8dd5033abad136f47cd38d/xa-llm/acceptance/observations/2026-12-15-streaming-performance/findings.md)
records three repetitions on the pinned release combination, including the
1,000/s shortfall and the separate ingress and inventory controls.

The [source Nightly](../../../.github/workflows/xa-llm-streaming-performance.yml)
measures the application at fixed arrival rates. The [manual capacity study](#reproduce-a-run)
below varies generation time and contention, using arrival rates derived from
the current run. Keep their results separate.

Use a clean checkout, the Linux tools below and the [distribution prerequisites](../../../TESTING.md#selection-decision)
including Node 22 and pnpm. Use new output directories. The preparation command builds
the Runtime, SDK and Simulator distribution set, verifies its candidate receipt,
exports the application at HEAD and independently builds the Host with that SDK.
Only the standard Runtime and the independent Host participate in execution.

```sh
python -m pip install -r distribution/server/requirements-preview.txt -r xa-llm/acceptance/requirements-performance.txt
docker pull redis:7.4.10
python -B xa-llm/acceptance/prepare_challenge.py --output build/streaming-performance-inputs
python -B -u xa-llm/acceptance/run_capacity.py --suite challenge \
  --source-dir build/streaming-performance-inputs --output build/streaming-performance
```

For the historical release combination, prepare calibration and assets as
described below and replace `--source-dir ...` with `--release-dir "$ASSETS"`.
Use `--suite challenge-smoke` for short windows or replace the suite with
`--case stream-1000 --repetitions 1` for a focused investigation. These runs
and diagnostic recordings stay out of scheduled comparisons.

### Short-stream-v1

Two independent Hosts supply 32 slots each, one for model-a and one for model-b.
Every request traverses the same application channel with an exact model query.
The fixture receives a 1 KiB Messages request and emits two deterministic
64-byte text deltas at 1 and 5 ms, then finishes at 8 ms with connection close.
Four aiohttp processes share a monotonic arrival schedule. Shard ownership rotates
so both models reach every process. Each process caps active calls at 128.
Late offers over 100 ms are counted and skipped. Requests use a 76 s timeout,
verified TLS on the gateway, no redirects and no retries.

1. Calibrate CPU and Redis, then offer 1,250/s directly to the two origins for
   20 s. If that misses, check each challenge rate directly. Compare lightweight
   and official SDK calls at 25/s through the full application. Direct rates
   exclude the application and cannot establish its capacity.
2. Each main repetition rotates 100, 250, 500 and 1,000 requests/s on one machine.
   Each rate warms for 15 s, measures for 30 s and drains for up to 90 s.
   Three repetitions give 166,500 planned measured arrivals. Confirm recovery
   on both models before continuing. The Runtime keeps its 64-session limit.
3. Main uses ingress 2,000/s with burst 2,000 and candidate count 32. Compare
   the unchanged consumer limit of 30/s with burst 60 at 100/s. Separately
   compare count 64 at 500 and 1,000/s. Use fresh scopes for repetitions and
   configuration changes. The Worker setup limit remains 200/s with burst 200.

### Reading a challenge report

Open `summary.md` for the high-rate result and `summary.json` for the aggregate.
`workload.json` and `environment.json` identify settings, release or source
artifacts and calibration. In `cases.jsonl` use the case and repetition to
join `timeline.jsonl` and `reconciliation.json`. Each window contains:

- `verifiedQps` counts complete stops in the window, including warmup arrivals,
  after reconciliation against the ingress, origin, bound Worker and Runtime.
  `cohortSuccess` counts successes including drain over all planned arrivals
  in the window. The fractions under `completionByMs` use planned time and
  the same denominator. Tail latency of successful streams omits failures.
- `outcomes` partition the cohort. Provider starts, Worker headers, message IDs
  and receipts are observations that can overlap. A message ID alone cannot
  establish successful submission. A client refusal identifies its own cap.
  The private gateway log separates ingress throttling from upstream HTTP 429.
- `terminalMs` spans origin finish to client success. It includes transport and
  receipt observation. Check resource sampling, CPU cost per successful response
  and Redis commands per success alongside losses. These include failed work.

Integrity failures, incomplete campaigns and cleanup failures fail the job.
`invalid` windows (calibration, timing or sampling problems) remain visible.
`saturated` indicates refusal or backpressure. `below_target` covers other
shortfalls. `achieved` requires all planned calls to complete successfully and
at least 99% of target throughput in the window. At least two valid repetitions
are needed for a median. Stable attainment requires three achieved windows.

### Operating the independent Nightly

Run the workflow manually on main. Check its exact source and archive identities,
all planned cases, the two controls, calibration, receipt counts and cleanup.
After verification set repository variable `XA_LLM_STREAMING_PERFORMANCE_ENABLED`
to `true` for 21:23 UTC daily. Disable it with `false`. No production secrets are used.
Keep manual run IDs separate from scheduled evidence. A successful workflow
can include invalid measurements, missed targets and saturation.

Actions keeps the eight reviewed outputs for 90 days. `run-record.json`
identifies the commit, measurement contract, machine and per-case scores.
Compare each representative median to up to seven earlier scheduled medians
with matching configuration, CPU model, affinity and resource limits. Check
calibration as well. Missing history and observed changes do not affect the job.
Never upload the private output tree or raw traces. Only the deterministic
contracts run in PRs.

## Scale exploration

The [2026-12-15 WSL2 findings](https://github.com/quiaingmuarua/xa_mass_platform/blob/18bac10470cc86c46088eba7dc82880eb4a2e481/xa-llm/acceptance/observations/2026-12-15-streaming-scale/findings.md)
summarize key comparisons and two missing 1,024-Worker confirmation
environments due to startup timeouts.

This manual suite varies the number of resources on one Linux machine.
Build once using [the source preparation command](#fixed-rate-challenge) with
`--output build/streaming-scale-inputs`. Reserve space for several GiB of private
traces. Use the same clean source commit throughout. Preflight records the CPU,
memory, cgroup, PID and FD limits. Only the experiment process and its children
may raise their soft FD limit within the existing hard limit.

```sh
scale() {
  python -B -u xa-llm/acceptance/run_capacity.py --suite scale \
    --source-dir build/streaming-scale-inputs "$@"
}
scale --output build/streaming-scale
python xa-llm/acceptance/capacity/plot_scale.py build/streaming-scale
```

Use separate phases to split a long investigation on the same machine.

```sh
scale --scale-phase admission --output build/admission
scale --scale-phase supply --output build/supply
scale --scale-phase confirmation --scale-scan build/admission \
  --scale-scan build/supply --output build/confirmation
```

If a full scan stops, keep its output intact. Use
`scale --scale-resume build/streaming-scale --output build/resumed` to carry
completed, cleaned scan points into a new directory. Reuse requires matching
artifacts, machine settings, workload and verified window counts. An interrupted
world stays separate. Re-select the confirmation set and carry only complete
independent repetitions of a selected point. Check `resumed.json` for the
carried points and prior calibration.
The pinned release path cannot consume the new admission setting.

Observe the first sparse pair separately to determine whether sustained arrivals
can still advance after a cold binding timeout. All Workers require successful registration,
properties and connections. A 504 with an ID, no binding and no origin activity
is separately recorded in this diagnostic. The measured windows may proceed
after that observation. Inspect the per-application checks and `coldTimeouts`,
and any earlier interrupted worlds in `interruptions.json`. Even stable window throughput cannot establish
healthy cold dispatch. Integrity checks, Redis privacy checks and post-load
recovery remain mandatory.

### Scale matrix

The [matrix and selection code](scale.py) defines the exact settings. Each
world has a fresh Redis instance and one application channel. Use the same
short-stream-v1 request, Host JVM settings and outcome checks as the fixed
challenge. The scale fixture alone allows 4,000 consumer requests/s and 1,536
connections for one supplier. Eight processes each admit 256 outstanding
requests. Calibrate directly at 2,500/s per topology, then check a 25/s SDK
and lightweight control. Direct traffic is spread over all origins of each
model. The first scan includes 30 seconds of idle sampling in every world.

| Point | Change | Rates offered per second |
| --- | --- | --- |
| A0, A1 | 64 sessions, 64 Workers, 32 candidates. Change only Tomcat max threads from 200 to 640 | 500, 1,000 |
| A2, A3, A4 | 128, 256, 512 application sessions with 640 HTTP threads | 500, 1,000 |
| B0–B5 | At 512 sessions step from 64 to 256 Workers on two Hosts. Alternate raising inventory and increasing supply | 1,000, 2,000 |
| B6–B10 | Redistribute 256 Workers on eight Hosts and step to 1,024 Workers with up to 1,000 candidates | 1,000, 2,000 |
| C1, C3 | Repeat B5 and B10 with the existing assignment batch limit raised from 100 to 1,000 | 1,000, 2,000 |

A4 doubles as B0. B5 and B10 are C0 and C2. The combined sweep has 17
configurations and 35 scored windows. The scan selects the baseline, best
session setting, best default-dispatch 1,000/s point, best 2,000/s point and
largest default-dispatch configuration where valid. Within 5% of the best
rate prefer fewer Workers, fewer sessions, then lower CPU per success.
Deduplicate and repeat three times at 500, 1,000, 1,500 and 2,000/s, rotating
the order. Only those independent repetitions support stable attainment.

### Scale evidence

Before measuring, verify each Host's registration coordinates and all network
and scheduling states in batches of at most 100 IDs. Accumulate properties
from independent samples of at most 1,000 until every expected ID is covered.
Allow up to 180 s per Host, 15 minutes for the group and 60 s for property
coverage. Missing evidence cannot qualify an environment. The number of
participants counts distinct verified completions in the arrival cohort.

In `summary.md` each environment pairs its idle Host cost with its own 1,000/s
window. Threads and FDs show the sum of each JVM's peak followed by the peak
of the per-sample fleet sums. Only the latter requires coincident observations.
RSS sums the final samples, including shared pages. Idle CPU is in cores.
Missing measurements stay unknown. Check `reconciliation.json` for partial
starts, coverage, recovery and per-process costs.

The isolated Runtime enables `-Dxa.llm.measureSessions=true` for one-second
aggregate counters. `sessionBatch` spans warmup through drain, while
`metrics.outcomes` counts measured arrivals only. Compare slot rejections
to gateway and application 429s within the same time boundary. A peak in
reserved sessions alone cannot establish that a Worker was unavailable.
Prechecks and post-load probes submit fresh synthetic inputs outside the
measurement. Keep each unsuccessful pair and the elapsed time to a healthy
pair, bounded by the recovery window. No original request is replayed.

Read `summary.md` and the three generated plots with `summary.json`.
Use `cases.jsonl` for window resources and differences from the world's idle
period. `reconciliation.json` retains startup, property coverage, recovery,
privacy and cleanup evidence. Host RSS values can share memory. Treat the sum
as a process footprint. Keep the generated reports, plots, timelines, raw
samples and logs in the local build directory. Commit only a brief, reviewed
account of the reproducible conditions, decisive comparisons and limitations.

## Reproduce a run

Use a quiet Linux x86-64 or WSL machine with Java 21 (including jstat, keytool
and jfr), Python 3.12+, Docker, Nginx, OpenSSL and git. On WSL run from the
repository root. Prepare the existing CPU calibration harness once, and put the
official [4.23.0 Runtime and SDK](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.23.0)
and [4.22.0 LLM Worker Host](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.22.0)
ZIPs and matching .sha256 sidecars in a single private directory. This runner
validates the original archive, manifest, Server and Host JAR pins. The Gradle
task builds only the separate calibration tool and its dependencies.

```sh
./gradlew :integrations:worker-call-performance:installDist
python -m pip install -r distribution/server/requirements-preview.txt -r xa-llm/acceptance/requirements-sdk.txt
docker pull redis:7.4.10
run_capacity() {
  python -B -u xa-llm/acceptance/run_capacity.py --release-dir "$ASSETS" "$@"
}
run_capacity --suite preflight --output build/capacity/preflight
run_capacity --suite smoke --output build/capacity/smoke
run_capacity --suite baseline --output build/capacity/baseline
run_capacity --case streaming-high-frequency --diagnostics jfr --output build/capacity/diagnostics
```

Use a fresh output directory per invocation. Set ASSETS to the private directory
before calling the shell function. Preflight reports archive identities, JVM
MD5 rates and 5,000 Redis PINGs. Smoke checks direct delivery, the complete
deployment and overlapping Models A/B/C. The full matrix takes more than four
hours. The run log announces every measurement and the result of each
repetition. Use --help for the individual case names. An arrival-rate case
first establishes the corresponding closed-loop reference. Diagnostic JFR
runs are separate. Do not mix their windows into the baseline.

The [first local baseline](../observations/2026-12-15-streaming-capacity/findings.md)
includes the release and machine identities, all retained repetitions, the
stalled-reader timeout and the separately measured recovery run. If a world
ends early, keep its original files. The baseline option `--start-at reference`
or `--start-at soak` starts a new, independently calibrated suffix with fresh
output. Never pool partial windows or silently replace a failure.

## What is fixed

The Runtime and each Host use ActiveProcessorCount=4 with maximum heaps
of 2 GiB and 1 GiB respectively. This JVM setting does not enforce CPU quotas.
The four SDK generators, one asynchronous origin per Host, gateway, Runtime,
Host JVMs and Docker Redis share the machine. The sampler uses Linux process
counters from [Worker Call Performance](../../../integrations/worker-call-performance/README.md)
and separate JVM jstat counters every second. Machine counters include unrelated
load. CPU calibration and the Redis round trip help identify incompatible runs.

Only disposable test credentials are generated. The Runtime receives no local
Workers at startup. Each separate Host validates its private configuration with
--check and uses the temporary account and CA for Prepare and WSS. Verify all
expected IDs, model sets, coordinates, connections and initial eligibility before
load. A privacy probe exercises the transient Redis positive control and two
verified requests. MONITOR closes before load. Runtime and gateway inputs come
from the release. Only the local capacity gateway overrides four request-rate
parameters. The 64-session limit, 32-candidate target, five-second bind and
60-second execution lease remain in force. Each world has a separate Redis
container and test scope. Shutdown only touches owned processes and that scope.

[Profiles](profiles.json) and the [case matrix](matrix.py) specify the experiment.
The archived workload includes the actual selection. Normal output is ASCII,
unique per call and ordinal, checked by SHA-256 plus final event order, declared
model, tool ID, event counts, origin outcome, physical Worker evidence and the
Runtime receipt. Input size is the serialized SDK body measured at the HTTP
request hook, checked against Content-Length at the origin. HTTP read
boundaries, internal DATA frames and SSE event boundaries can differ.

- A holds the declared number of clients in a closed loop. Each initiates its
  next request only after the prior response. Utilization integrates actual
  Provider time clipped to the window. Its denominator is slots times duration.
- B uses four independent streams of planned arrival times at 50%, 85% and
  120% of the matching median closed-loop rate. The client refuses offers
  above 32 outstanding per process. The default ingress control and the raised
  ingress comparison both offer 48/s with sixteen slots.
- C varies input bytes, event granularity or active time. Frequency pairs send
  8,192 body bytes in a common 1.6-second event train after 300 ms. The 2, 10
  and 30 second holds compare 1 and 20 deltas per second.
- D combines 12 A/B and 4 B/C slots. Short A and C arrivals remain at 4/s
  and 2/s. Long B demand has zero, eight or fourteen concurrent callers.
- E injects three waves of four slow readers, stalled readers or disconnects.
  A separate overload case adds 24 callers to the normal 12. Origin write stalls
  over 100 ms are evidence of obstruction. Lack of a stall means backpressure
  was unobserved. The consumer can close before the Server detects it.
- F mixes five profiles for 30 minutes followed by two minutes of idle time
  and fresh short calls. Its six five-minute windows are a drift check, with
  no claim about multi-day behavior.

## Interpret and share

Read summary.md, summary.json, findings.md and reconciliation.json. Inspect
cases.jsonl for per-repetition percentiles, saturation, subgroups, Provider
utilization and per-component cost. Measurements use monotonic time. Cohort
counts and latencies include arrivals in the measured window, even when the
response drains later. QPS and delivery rates count whole successful responses
finishing in the window, including those offered during warmup. The encoded
rate uses actual origin SSE bytes for those completed responses. Check terminal
counts before comparing. The receipt join covers the full batch including
warmup and drain. Direct calibration has neither Worker nor Runtime receipt.
Do not combine its counts or costs with end-to-end capacity.

Time to Provider includes the client, ingress, admission, scheduling, Worker
delivery, HTTP and input parsing. It cannot identify an individual scheduling
stage. A Provider can be idle while a Worker remains occupied. An HTTP error
alone does not establish which layer refused work. CPU per completion includes
the Runtime and Host processes. Redis deltas include INFO sampling and other
background commands of the isolated instance. Resource rates use the actual
sample span. Percentiles use nearest rank. Medians summarize measured and
saturated repetitions independently per case, with every invalid repetition
retained. A generator p99 above 100 ms without local refusal, unexpected
origin lag, swap or sample gaps invalidate comparable capacity. Bad content,
wrong assignment, duplicate execution or broken receipt evidence fail the run.

Keep the build directory private. Never publish JFR, raw process samples, trace
files, credentials, command lines or logs. Share only reviewed summaries,
configuration, calibration, selected aggregate window data and findings. The
per-run files support offline projection with
`python -m capacity.publication <absolute-output-directory>` from the acceptance
directory. This does not run inference. It regenerates the machine summary
and findings checklist. Store operator analysis separately.
