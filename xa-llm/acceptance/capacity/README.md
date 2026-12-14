# XA LLM streaming capacity

This Linux experiment is manual. It neither contacts staging nor uses a model
subscription. It exercises the released Runtime and the real Java Host on
loopback HTTPS, Nginx, WSS, Redis and HTTP. A deterministic asynchronous
origin supplies the generation time and the stream. No model-quality or WAN
capacity claim follows from this workload.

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
