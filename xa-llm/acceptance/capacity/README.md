# XA LLM streaming capacity

These Linux experiments are isolated from staging and model subscriptions.
The manual baseline exercises the released Runtime and the real Java Host on
loopback HTTPS, Nginx, WSS, Redis and HTTP. A deterministic asynchronous
origin supplies the generation time and the stream. No model-quality or WAN
capacity claim follows from this workload.

The [managed Host investigation](https://github.com/quiaingmuarua/xa_mass_platform/blob/b6137ee629960076b38405374867661a37e13848/xa-llm/acceptance/observations/2026-12-16-managed-streaming-capacity/findings.md)
used a separate controlled HTTPS origin and a closed population of 2,500 clients.
Its time-weighted concurrency and cold-start observations are independent of the
mixed delivery Nightly. The temporary workload did not change the suites below.

## Mixed delivery Nightly

[Streaming Performance](../../../.github/workflows/xa-llm-streaming-performance.yml)
rebuilds main once. It runs two serial experiments with fresh deployments from
the same verified Runtime and independently built Host. Each uses a real
Nginx gateway, Redis 7.4.10, PostgreSQL 17, the Messages API, one actual model and three
Provider instances. A remote Host supplies 200 WebSocket Workers. Two local
Providers supply 100 Workers each. Only the HTTP model origins and tools are
simulated. The experiment measures delivery within one hosted runner. Model
quality, provider quotas and WAN latency are outside its scope.

The Ubuntu 24.04 job runs the [Java 21 CLI](../java/src/performance/java/com/xa/mass/llm/perf/Performance.java).
Python 3.12 prepares archives, starts and stops processes, applies cgroups
and downloads prior artifacts. A private pipe carries deployment handoffs.
The Java process controls arrivals, attempts, verification, resource sampling,
reports, history selection and the gate. Its child JVM serves the synthetic
origins, each with an independent endpoint and credential. Both JVMs use
monotonic clocks with a measured offset and a one-millisecond uncertainty
limit. The [deterministic tests](../java/src/performanceTest/java/com/xa/mass/llm/perf/)
include inputs and verdicts frozen from `00698a99e`.

The `mixed-400-v4` profile keeps the standard consumption path. Each of two
members gets a distinct personal key for the same model and channel. The
deployment registers and enables both managed instances through the supply API.
It reviews the independent Host's channel before admitting its Workers.
Synthetic model origins must use HTTP on 127.0.0.1 with an explicit port.
The Redis witness checks both login and personal credentials. The installation
starts empty and makes no inference during enrollment.

The v2 profile used a static catalog, file-based supply and platform login.
The v3 profile introduced personal consumption and managed supply. Version 4
records the effective resource budget and reconciles PostgreSQL usage.
Compare scheduled records only within one version, settings digest, execution
engine, SDK and machine profile. All three versions use the assignment limit
of **200 Items per Task per round** for both
experiments. The test passes this override only to the
disposable Runtime and checks the running JVM arguments. The packaged
Runtime retains its own default. Keep the 1,000/s delivery target independent
of this dispatch budget. Higher arrival rates remain manual diagnostics.

### Reproduce and interpret

Use the [source preparation command](#fixed-rate-challenge) below. Run on an
isolated Linux machine with cgroup v2, at least four available logical CPUs,
Docker, PostgreSQL 17 binaries and passwordless sudo for creating, configuring
and removing the experiment's own cgroups. Install the same tools as the workflow. Use a new
output directory for each run.

```sh
python -B -u xa-llm/acceptance/run_capacity.py --suite delivery \
  --source-dir build/streaming-performance-inputs --output build/streaming-performance
STATUS=success GITHUB_SHA="$(git rev-parse HEAD)" python xa-llm/acceptance/run_capacity.py stage \
  build/streaming-performance build/streaming-public
python xa-llm/acceptance/run_capacity.py gate build/streaming-public
```

To investigate a short-stream failure without running the mixed tasks first,
reuse the same verified inputs. Each invocation starts a new Runtime with
its own database, Workers and test scope.

```sh
python -B -u xa-llm/acceptance/run_capacity.py --suite delivery-short-diagnostic \
  --source-dir build/streaming-performance-inputs --output build/streaming-short
```

The diagnostic follows the full short-stream precheck, direct calibration,
idle period, both guards and all three scoring windows. It stops before
measurement on a broken calibration. Read `diagnostic.json` alongside
`worlds.json` and `cases.jsonl` when available. A valid miss, an invalid
measurement and an execution failure all exit nonzero. A passing diagnostic
cannot produce a Nightly record. Only this command accepts `--budget` with
one of the named settings in [profiles.json](profiles.json). Never select a
different setting or a faster runner automatically after a failed attempt.

Use `delivery-smoke` for the four-Worker, compressed-time wiring check.
Use `delivery-smoke-down` to interrupt one final response at the client and
check that the lower probe cannot rescue the main verdict. Neither smoke
run can certify capacity or pass the production gate. The measurement command
produces evidence. The final gate checks its verdict after safe staging and
artifact upload. Never reuse a previous output on a failed measurement.

The scheduled `pooled` setting in [profiles.json](profiles.json) applies to
both deployments. [Budget](budget.py) shares the available CPU set across
Runtime and the helpers, with a Runtime quota of three CPU equivalents.
Runtime includes the local Handlers. It has 4 GiB total memory, a 2 GiB
Java heap and no swap. The CLI checks the CPU sets, cgroup limits, the
running command line and the JVM's own processor count at startup.

The disposable Runtime uses `-XX:CompileThresholdScaling=0.1` to compile
hot methods earlier during the existing workload. This can increase CPU
time during startup. It preserves full optimization, the number of requests
and the scoring schedule. Inspect pre-guard refusals even for passing runs.

For diagnostics, `baseline`, `buffer` and `sessions` use a separate two-CPU
Runtime. They respectively keep the old budgets, raise the shared output limit
and then increase the session count. `shared` removes the CPU split.
`elastic` allows three Runtime CPUs. `bounded` returns to 512 sessions.
`compile` lowers the compilation threshold. The scheduled `pooled` profile
also raises the idle connection limit from 256 to 512.

Mixed and Scale fixtures need a soft file descriptor limit of at least 8,192
for the configured gateway connections. The launcher raises it for the
experiment within the inherited hard limit. Record the effective limit in
`environment.json`. On a host with only 1,024 descriptors, the gateway can
fail before contacting Runtime. Inspect `withoutUpstreamStatus` alongside
per-role descriptor peaks. These HTTP failures remain in the denominator.

The remote Host, Nginx and Redis have respective limits of 2 CPUs / 2 GiB,
1 CPU / 512 MiB and 1 CPU / 1 GiB. PostgreSQL, load and origin processes
share the helper CPUs. Record effective limits, pressure, CPU model and
calibration before comparing results. An invalid fixture cannot establish a
capacity ceiling. Runtime exhaustion is a service failure.

[Assembly](../java/src/performance/java/com/xa/mass/llm/perf/World.java) checks the full roster, replica ordinals, exact model,
Host and Provider, the remote network observations and initial and final
Worker scheduling states. The experiment enables affinity, 512 session
reservations, a 4 MiB aggregate output budget, virtual HTTP threads and
256 candidates. Request and aggregate input limits remain 4 and 32 MiB.
The per-frame and per-stream limits remain 32 and 64 KiB. Its test-only ingress
allows 2,000 requests/s and 512 WebSockets per credential. Four logical
shards admit at most 256 concurrent tasks each. A permit covers tool waits
and dependent turns. The scheduled client retains up to 512 idle HTTP/1.1
connections. It does not preconnect or replay requests.

[HTTP/1.1](../java/src/performance/java/com/xa/mass/llm/perf/Transport.java) is the sole load transport. The scorer
uses the request header send event, the first decoded delta and the raw SSE
event terminator. It needs explicit socket control for stalled readers. The
official Java SDK is exercised only by the 25/s manual comparison. Its
interceptor runs before transmission and cannot establish header send lag.
Both paths disable retries. No performance class is in the consumer CLI ZIP.

After checking the cold paths, wait 30 seconds for startup activity to settle,
then calibrate once by bypassing the platform. Use the same generator at 40
tasks/s for 45 seconds or 1,250 short requests/s for 20 seconds. Require every
direct request to complete and both client and simulator timing errors to
stay within 100 ms at p99. Sample idle cost for 20 seconds before load.
Calibration failure makes the corresponding measurements diagnostic only.
Do not retry automatically or change configuration, offered load or targets
after seeing results.

### Persistent consumption

Both deployments exercise personal Keys and real asynchronous Usage writes.
The deployment checks PostgreSQL identity during startup. Before measurement
the launcher checks the Usage API and snapshots CPU counters and WAL position.
After the last batch it waits at most 15 seconds for the queue and daily
rollup, then reads one aggregate from the isolated database. These queries
stay outside the scoring intervals.

Each call finished by the Gateway contributes one unique row, including
rejections and pre-binding failures. The live Usage counters must match
persisted calls, verified receipts, successes and successful Tokens. The
ingress log supplies a lower bound because a client deadline can leave an
upstream status unknown. Only sends without an HTTP response can cover that
difference. Direct controls and positions refused by the generator are
excluded. Match
verified receipts to Runtime verification logs and successful terminations
to committed evidence. Check successful Tokens against the controlled model's
one input token and one output token per delta for each complete client
response. Account separately for server success after a client disconnect.
The client must independently observe each scored stop. A receipt alone cannot score a stop. Require matching day and detail
counts, successful Tokens and sequence progress, no known gaps or drops and a
clean storage marker after shutdown.

Usage thread CPU is a subset of Runtime CPU. PostgreSQL process deltas cover
the dedicated postmaster and surviving child processes. Short-lived backends
can be missed. The database footprint at drain includes the call table and
its indexes. The optional process memory observation uses proportional set
size to avoid counting shared memory once per process. WAL covers the
cluster, including setup writes during the observation period. These measurements describe the full deployment interval,
including prechecks, guards and idle time. They cannot isolate the marginal
cost of one successful model request.

### Whole tasks

[The workload](profiles.json) schedules user tasks independently of prior
responses. Each seeded group of five contains a 4 KiB direct question, three
32 KiB coding tasks and a 128 KiB investigation. They require 1, 3 and 5 model
calls with respectively 2, 12 and 22 seconds of planned total generation.
The fixture sends approximately 20 deltas/s after a 150–800 ms first delay.
The client carries actual assistant blocks and matching tool results after
each simulated 0.2–2 second tool action. Some questions continue a previous
conversation. These deterministic profiles represent traffic shapes only.

[The driver](../java/src/performance/java/com/xa/mass/llm/perf/Generator.java) distinguishes user, session, task and request. It
records each request position before sending. Replay uses the generator's
original monotonic start for exact due-time comparisons. The scoring window
starts after the guard. The task deadline is 60 seconds
from planned arrival. Already-due positions enter the client loop without another scheduling
yield. Preserve the original deadlines and lateness checks. Count any
client-side admission refusal, release over 100 ms late or excessive p99
timing error as an invalid measurement. Keep Runtime and gateway refusals
in the service outcomes. The report also shows the subset of header sends
that opened a new TLS session and its timing. Those calls remain in the
overall latency distribution. A failed dependency blocks subsequent calls. Match each attempt across the test gateway, independent origin,
Worker roster, single Runtime verification and client SSE terminal.
A message ID alone proves neither dispatch nor completion. A verified receipt
can precede a failed terminal write. Late or missing client evidence cannot
be promoted to success.

| Stage | Offered tasks/s | Measurement |
| --- | ---: | --- |
| Warmup | 10 | 20 seconds, then prefill at the measured rate |
| Main | 30 | 600 seconds, 18,000 planned tasks and 54,000 call positions |
| One probe | 32 after pass, 25 after valid miss | 600 seconds at about 384 or 300 slots of demand |
| Overload | 40 | 60 seconds, bounded refusals allowed |
| Recovery | 10 | Reduce immediately, allow 60 seconds to settle, observe 120 seconds |

Run a full task deadline at the same rate before and after each scored
600-second interval. Drain under the existing 90-second batch bound.
The probe never changes the main verdict. Do not select a probe from a broken
or invalid main measurement. Report the highest healthy tested workload and
the next observed miss if present. Two points do not determine a maximum.

[Scoring](../java/src/performance/java/com/xa/mass/llm/perf/Metrics.java) counts in-window generation seconds only for
tasks completed in full by deadline. Clip each origin interval to the planned
round duration and the measurement window. Divide their sum by window length
for effective concurrency and by 400 again for utilization. Separately show
unclipped busy time, planned work delivered inside the window and warm carry-in.
Tool waits contribute to user latency, never generation. The planned arrival
cohort counts refusals, unsent tasks, timeouts and dependency failures.
Subtract each matching origin's time to first delta from client time since
the request became due. Take the p99 of those differences. Report missing
starts, streaming stalls and tail delivery separately.

The main gate requires at least 204,000 useful seconds (340 effective slots),
17,982 on-time successes and at most 500 ms additional first-delta p99.
Both probe directions report the same 99.9% and latency tests without applying
a 340-slot floor to 300 slots of demand. Recovery must meet those quality
tests after overload without restart. Require drained reservations and
in-progress bytes, returned Workers, successful cleanup and integrity checks.

For affinity, use the same client and session across tool calls. Report
reused / (reused + borrowed) with its denominator, initial selections,
borrowed calls, subsequent returns and missing evidence. A different Worker
in the same Provider counts as reuse. A verified tool turn can establish a
preference even when a later turn fails. Affinity and cost remain diagnostic.

### Short Stream gate

Keep the 1 KiB request, 8 ms origin and two 64-byte text deltas. Use the same
400-slot topology in a fresh scope. Calibrate direct traffic at 1,250/s.
Offer 1,010/s for 15 seconds before and after three consecutive 30-second
windows. Require at least 30,000 unique verified client stops in **each**
window and at least 90,000 requests both planned and completed inside the
90-second interval. Count carry-in, drain, refusals and outstanding work
separately. The extra 1% is offered headroom. A 990/s result cannot pass.
The before and after columns report request outcomes by task arrival outside
the scored interval. A rejection in these guards remains visible even when
the entire scored cohort succeeds.
The original [64-slot challenge](#fixed-rate-challenge) remains available
manually with its own baselines and diagnostic controls.

### Reports and failure handling

Read `summary.md` first, then `cases.jsonl` and `timeline.jsonl`. Use
`reconciliation.json` for deployment checks and idle measurements.
`workload.json`, `environment.json` and `run-record.json` identify the build,
machine and workload. Platform costs include the Runtime once, the remote
Host, Nginx and Redis. Exclude clients and origins. Sample simultaneous
RSS and per-role CPU. Charge failed work. Report total and idle-adjusted CPU
and Redis commands per completed task and per useful second. PostgreSQL
runs outside that accounting. Its [separate observations](#persistent-consumption)
cover both direct and platform phases. A zero denominator gives no unit cost.

The main and short gates are independent. Either can fail the job. A valid
performance miss keeps its aggregate measurements and remains in scheduled
history. Exclude incomplete, invalid, manual and smoke runs from comparison.
Use up to seven earlier scheduled records matching the engine, workload,
machine, SDK, calibration identity and settings including Assignment Batch.
The Java series starts independently at `java-http1-v1`. Keep earlier Python
runs as migration evidence. Absence of comparable
history cannot hide an absolute miss. Reject incomplete or unsafe evidence.
Never publish the private output tree, prompts, tool bodies, raw IDs, keys,
session contents or traces.

If measurement stops before a verifiable report is available, read
`summary.json` → `diagnostics` and the Actions summary. A private checkpoint
captures the last phase, calibration and completed windows between batches.
On a plan mismatch, look for `wrong_request_id`, `wrong_due` or
`wrong_session`, the zero-based task position and request step, and
`dueDeltaNs` (recorded minus expected). Batch counts include both guards.
Staging exports only selected labels and numbers for the current run and
attempt. A missing or invalid checkpoint leaves a minimal failure report.
These partial measurements cannot enter scoring or scheduled comparisons.

### Operating the Nightly

The existing repository variable `XA_LLM_STREAMING_PERFORMANCE_ENABLED`
selects the daily 21:23 UTC schedule when set to `true`. Manual runs also
require main. No production secrets are used. Actions retains the reviewed
aggregates for 90 days. PRs run deterministic checks with
`./gradlew -p xa-llm/acceptance/java performanceTest installPerformance`
and `python -B -m unittest discover -s xa-llm/acceptance -p test_capacity.py`.
The selection job runs the checks once, including when Chat Provider also runs.
PRs have no throughput gate.

```sh
gh workflow run xa-llm-streaming-performance.yml --ref main
```

## Fixed-rate challenge

The [first WSL2 measurement](https://github.com/quiaingmuarua/xa_mass_platform/blob/0f34d31541d452800d8dd5033abad136f47cd38d/xa-llm/acceptance/observations/2026-12-15-streaming-performance/findings.md)
records three repetitions on the pinned release combination, including the
1,000/s shortfall and the separate ingress and inventory controls.

The manual challenge measures the application at fixed arrival rates. The [manual capacity study](#reproduce-a-run)
below varies generation time and contention, using arrival rates derived from
the current run. Keep their results separate.

Use a clean checkout, the Linux tools below and the [distribution prerequisites](../../../TESTING.md#selection-decision)
including Node 22 and pnpm. Use new output directories. The preparation command builds
the Runtime, SDK and Simulator distribution set, verifies its candidate receipt,
exports the application at HEAD and independently builds the Host with that SDK.
Only the standard Runtime and the independent Host participate in execution.

```sh
python -m pip install -r distribution/server/requirements-preview.txt
./gradlew -p xa-llm/acceptance/java installPerformance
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
Four logical shards share a monotonic arrival schedule. Ownership rotates
so both models reach each shard. Each shard caps active calls at 128.
Late offers over 100 ms are counted and skipped. Requests use a 76 s timeout,
verified TLS on the gateway, no redirects and no retries.

1. Calibrate CPU and Redis, then offer 1,250/s directly to the two origins for
   20 s. If that misses, check each challenge rate directly. Compare lightweight
   and official Java SDK calls at 25/s through the full application. Direct rates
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
join `timeline.jsonl`. The deployment seals and expected window names live in
`reconciliation.json`. Inspect the following counters.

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
python xa-llm/acceptance/run_capacity.py plot build/streaming-scale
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

A resume also requires the same Java executable digest. Do not mix records
from previous implementations. Observe the first sparse pair separately to determine whether sustained arrivals
can still advance after a cold binding timeout. All Workers require successful registration,
properties and connections. A 504 with an ID, no binding and no origin activity
is separately recorded in this diagnostic. The measured windows may proceed
after that observation. Inspect `precheck.coldTimeout` and the sequence of probes in `worlds.json`.
Keep any earlier interrupted deployments in the original directory. Even stable window throughput cannot establish
healthy cold dispatch. Integrity checks, Redis privacy checks and post-load
recovery remain mandatory.

### Scale matrix

The [matrix and selection code](../java/src/performance/java/com/xa/mass/llm/perf/ManualPlan.java) defines the exact settings. Each
world has a fresh Redis instance and one application channel. Use the same
short-stream-v1 request, Host JVM settings and outcome checks as the fixed
challenge. The scale fixture alone allows 4,000 consumer requests/s and 1,536
connections for one supplier. Eight logical shards each admit 256 outstanding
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

Compare each environment's `idle` record with its own 1,000/s window.
The per-role peaks can occur at different times. The fleet thread and file
descriptor peaks sum across the same sample. Use `cases.jsonl` for window
cost and participation and `worlds.json` for coverage, recovery and partial
starts. Missing measurements stay unknown.

The isolated Runtime enables `-Dxa.llm.measureSessions=true` for one-second
aggregate counters. `sessionBatch` spans warmup through drain, while
`metrics.outcomes` counts measured arrivals only. Compare slot rejections
to gateway and application 429s within the same time boundary. A peak in
reserved sessions alone cannot establish that a Worker was unavailable.
Prechecks and post-load probes submit fresh synthetic inputs outside the
measurement. Keep each unsuccessful pair and the elapsed time to a healthy
pair, bounded by the recovery window. No original request is replayed.

Read `summary.md` and the admission, supply and efficiency SVG plots with `summary.json`.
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
validates the original archive, manifest, Server and Host JAR pins. Build the calibration harness and the separate performance CLI.

```sh
./gradlew :integrations:worker-call-performance:installDist
python -m pip install -r distribution/server/requirements-preview.txt
./gradlew -p xa-llm/acceptance/java installPerformance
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
Four generator shards, one origin JVM with separate listeners, gateway,
Runtime, Host JVMs and Docker Redis share the machine. CPU calibration reuses
[Worker Call Performance](../../../integrations/worker-call-performance/README.md).
The Java sampler reads Linux process, Redis and JVM jstat counters every second. Machine counters include unrelated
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

[Profiles](profiles.json) and the [case matrix](../java/src/performance/java/com/xa/mass/llm/perf/ManualPlan.java) specify the experiment.
The archived workload includes the actual selection. Normal output is ASCII,
unique per call and ordinal, checked by SHA-256 plus final event order, declared
model, tool ID, event counts, origin outcome, physical Worker evidence and the
Runtime receipt. Input size is the serialized request body measured at the HTTP
request hook, checked against Content-Length at the origin. HTTP read
boundaries, internal DATA frames and SSE event boundaries can differ.

- A holds the declared number of clients in a closed loop. Each initiates its
  next request only after the prior response. Utilization integrates actual
  Provider time clipped to the window. Its denominator is slots times duration.
- B uses four independent streams of planned arrival times at 50%, 85% and
  120% of the matching median closed-loop rate. The client refuses offers
  above 32 outstanding per shard. The default ingress control and the raised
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

Read `summary.md`, `summary.json` and `reconciliation.json`. Inspect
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
`python xa-llm/acceptance/run_capacity.py report <absolute-output-directory>`
from the repository root. This checks the sealed manual evidence and rebuilds
the summary without launching a deployment. Store operator analysis separately.
