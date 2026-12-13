# Chat Reference Workload proof

The consumer is the [installed Python package](../client/README.md). Pass `--client-wheel`
to select a wheel or let the local runner build one with pip. Each run installs it in
a fresh virtual environment. The single-model case uses the CLI from a temporary directory
with only that environment on PATH. Dual-model cases use its Python API. Proof setup issues
temporary operator keys in the isolated Runtime. The controlled case checks invalid keys,
missing Project grants and an attempted Stop by another authorized user. Administrative
calls are reserved for setup, resource observation and fault injection.

CI builds the wheel once in Chat Provider. The complete manual Chat Release Consumer downloads
it from the original producer attempt and checks its digest before installation. Compare the
`client.version` and `client.wheelSha256` fields in each summary. The wheel is a CI artifact.
It is excluded from Host release assets.

The Chat Provider lane consumes the verified Scenario Preview ZIP. One HTTP/SSE run uses two
controlled upstreams to observe model-qualified Worker selection, cross-Worker conversation history,
and cancellation while another turn continues. The same HTTP stream verifies Worker binding and
Provider evidence for HTTP 503, an upstream EOF after partial output, a turn that ends before
binding and a connection failure. A second run requires the pinned 0.6B Provider to
emit text and `[DONE]`, then uses prompt counters to check two scheduled CLI turns
separated by 6.5 seconds. The runner checks a `complete` event against the delivered UTF-8 text and the applicable
Worker ID. A `deadline` or `upstream_failed` event after observed inference is recorded as incomplete.

The Redis command witness starts before each Runtime. Its transient Lua control and final
ordered fence check the observation of the synthetic Chat input and test credential. The
summary contains the installed client identity, model image ID, observed trace stages, terminal verdict, counts and timings. In CI it
is uploaded with the receipt for the verified Preview ZIP. Each run cleans its private
processes, containers and temporary Redis scope.

## Single-replica recovery

Read `executionRecovery` in the controlled and dual-model summaries. The only
eligible 1.7B Worker is gamma. Each controlled case immediately submits a new
turn after explicit Stop, HTTP reader departure, completion, HTTP 503 or truncated
output. A four-second bound from original submission to fresh binding separates
this experiment from the usual five-second expiry. Verify the same Worker,
independent output and one upstream request per turn. A closed reader cannot
observe a terminal. The [Short SSE test](../../scenarios/short-sse-jvm/README.md)
separately gates Handler exit and compares against the actual Command deadline.

The real-model case cancels once on first data and records the actual terminal,
observed Provider idle, counter deltas and next binding. `completion_won` means
the original turn completed before cancellation took effect. The timing fields
are measured from the first submission on the caller's monotonic clock. Observed
upstream closure or idle includes sampling latency and does not timestamp a lease release.

## Provider HTTP connections

The Host contacts a loopback HTTP endpoint per inference. Its [Handler tests](../worker-host/src/test/java/com/xa/mass/worker/javase/ChatStreamingHandlerTest.java)
check separate connections against a keep-alive server, count requests after a lost response,
and cancel one call while a second replica on the same client finishes. These tests cover
connection identity and absence of replay. The real Provider's prompt counter only measures work.

The single-model summary retains the initial CLI turn in `chat` and the second in
`providerIdleGaps["qwen3-0.6b"]`. The local dual-model run and Chat Release Consumer
exercise eight additional short turns per model before stopping Provider A. They use the
same Host and Providers throughout. The waits in milliseconds are
`0, 5500, 0, 6500, 0, 8000, 0, 11000`. Each nonzero wait follows a control turn.
This measures the interval after the previous turn ends and the Provider becomes idle.
The 65-second Worker gateway idle check covers a separate connection.

Read each model's `providerIdleGaps` rows in order. Compare `plannedGapMillis` and
`actualGapMillis` with `trace.worker_bound.workerId`, observed upstream stages,
`providerPromptTokens`, `firstDataMillis`, `elapsedMillis`, `chunks`, `bytes` and
`outcome`. Missing work, misrouting, an observed transport or response failure,
truncation or a bad receipt fails the check. An observed deadline after real inference
remains incomplete. Missing optional diagnostics do not establish a failure cause.

## Local Provider

From the repository root, build and start the same pinned test image for local use.

```shell
docker build -t xa-mass/chat-provider:local xa-llm/providers
docker run --rm -p 127.0.0.1:8080:8080 xa-mass/chat-provider:local
```

Once `GET http://127.0.0.1:8080/health` returns `ok`, point the Preview launcher to
`http://127.0.0.1:8080/v1/chat/completions` with model `qwen3-0.6b`. See
[Preview Chat configuration](../../distribution/server/PREVIEW.md#console-chat) for the JSON file and
`--chat-upstream-config` option.

To run the HTTP/SSE proof, use the verified extracted Preview as `--root`. For source runs,
stage a Preview with `:distribution:server:verifyPreviewArchive` and pass `--root distribution/server`.
The proof runner starts its own Provider from the local image.

```shell
python -m pip install -r distribution/server/requirements-preview.txt
python xa-llm/acceptance/run_provider_proof.py --root <preview-root> --provider-image xa-mass/chat-provider:local --output xa-llm/build/provider
```

## Local Providers

Start the two fixed workload Providers from the repository root.

```shell
python xa-llm/providers/local_providers.py up
```

The helper reads the Host's `worker.example.json` by default. Use `--config worker.json` before
`up` or `down` to use your private Host configuration. Compose receives only ports and slot
counts. The default 0.6B image serves two slots on host port 8080. The 1.7B image serves one slot on port 8081.
Check `/health` on both loopback addresses and start Preview with the
[reference configuration](../../distribution/server/PREVIEW.md#console-chat).

## Two-model HTTP/SSE runs

Run the controlled check and the real dual-Provider workload against an extracted verified Preview.
The runner owns separate disposable Providers and Redis for each run. Use the images from the
Compose build above for the real run.

```shell
python xa-llm/acceptance/run_provider_proof.py --root <preview-root> --reference-fixture --output xa-llm/build/fixture
python xa-llm/acceptance/run_provider_proof.py --root <preview-root> --provider-image xa-mass/chat-provider:qwen3-0.6b --secondary-provider-image xa-mass/chat-provider:qwen3-1.7b --output xa-llm/build/reference
```

The real run records cold start, warmed idle memory, stream timing, exact-model inference, observed
overlap on the shared Provider, and the effect of stopping that Provider while the Workers remain
connected. Read `summary.json` for the measured terminal states and whether overlap was observed.
The current five-second execution window bounds each turn.

### Standalone candidate

For application development, follow the [independent Host build and dual-model run](../README.md#run-both-real-models-locally).
The procedure below checks the platform's packaged copy. CI also passes the gateway fixture
extracted from its selected SDK and compares the packaged JAR with the independent build receipt.

The Chat Provider job extracts `llm-worker.jar` and its example from the verified Preview. Its
`xa-mass-chat-host-candidate-<attempt>` artifact includes SHA-256 checksums and the source
Preview identity. Use the consumed Preview receipt and a fresh destination, then pass that
directory to either two-model run.

```shell
python xa-llm/acceptance/candidate_host.py --archive <preview.zip> --receipt <archive.json> --output <candidate-dir>
python xa-llm/acceptance/run_provider_proof.py --root <preview-root> --reference-fixture --candidate-host <candidate-dir> --output <proof-dir>
```

The candidate runs on Java 21 behind a private Nginx TLS fixture. Use a JDK for the
controlled ownership probe. The legacy four-argument entry and registration handoff
use a dedicated Basic gateway and their own Redis scope. The other candidate runs
set the sole Provider Group to `chat-workers` in both Runtime and ingress. The proof
issues a separate supply-only user key through the fixture administrator. It verifies
Prepare and WSS rejection of unauthorized and rotated keys, checks foreign Worker
ownership and exercises the three original IDs after a key rotation. The same-key
restart uses the other controlled Runtime. Both stop the Host, delete its status
file and reconnect before the first model request in that scope, so neither
transition inherits stock from earlier inference. In `providerAccess.afterRotation`
and `providerAccess.afterRestart`, compare `originalWorkerIds` to the IDs that
actually executed fresh turns (`workerIds`) within each scope. The rotation receipts
are in `afterRotation.turns` and the restart receipts are in `matching`.
Only the Server starts in Preview. The controlled run also exercises legacy key continuity,
independent readiness, and one replica's disconnect, upstream cancellation and recovery.
After a restart, connection, a due Worker and a model bucket can become visible at different times.
During that recovery phase the runner records candidate counts and distinct newly admitted turns
to wake the idle RPC Task. A pre-binding miss carries its actual terminal and must have zero
upstream requests. Recovery requires a completed turn on each expected replica. A turn with
available candidates or any bound execution still has to satisfy its full receipt contract.
The complete manual lane runs both real models through the same installed bytes.

In a separate Provider-key scope, `transparentReconnect` cuts one live route between the
fixture Nginx and Adapter. The loopback relay selects the sole gamma connection while A waits
for health. After all three replicas register, it cuts that connection only after both streams
have delivered a prefix. New handshakes wait for local disconnect and Runtime route loss.
Check `interrupted`, `peer`, `recovered`, `sameProcess`, three `prepares`, four `connections`
and one `originalRequests` count. `reconnectRedis` holds the separate privacy witness.
This proves recovery from an explicit physical disconnect.

### Connection liveness

The controlled candidate Preview run records `connectionLiveness` in
`reference/summary.json` in CI. Each case starts a fresh Runtime and Redis
scope behind the real TLS gateway. The byte relay selects gamma while the
other Provider waits for health. It stores direction, byte counts and elapsed
times only. `upstream` means gateway to Adapter, `downstream` the reverse.

| Case | Required evidence |
| --- | --- |
| `healthyIdleConcurrent` | At least 65 seconds without Chat or management calls, traffic in both directions, three original connections and a pair of concurrent first turns. |
| `healthyIdleSmallFirst`, `healthyIdleLargeFirst` | Separate Runtime, Host and Redis scopes with the same idle conditions. Alternate models four times, starting with the indicated resource. Each controlled turn must complete with the correct binding and exactly one Provider request. |
| `downstreamLoss` | Relay drains and discards only Adapter responses. Worker traffic continues. The gateway side ends the original connection first. |
| `bidirectionalLoss` | The relay drains both directions and forwards neither. A swallowed Ping may produce zero response bytes. |

In each loss case a 0.6B peer must complete during the fault without waiting
for gamma. No business call is sent to gamma before detection. The relay
keeps the original sockets open and delays new handshakes until the local
disconnect and loss of the Runtime route are observed. The same process
must restore gamma with three total Prepares and four total physical
connections. Both other tunnels must survive. Verify Matching and a new
completed 1.7B turn on the original ID, with exactly one Provider request.

The CI budgets are 60 seconds from injection to observed loss, 30 seconds
from releasing the handshake to verified routes and 90 seconds from
verification to a fresh execution. Timestamps use the runner's monotonic
clock relative to each case's start. Check the per-case Redis positive
control and cleanup. This exercise uses controlled Providers and local
ingress. It establishes no public availability or latency guarantee.

The [original serial failure](observations/2026-12-13-idle-order.json) occurred
before binding. The [local unary and dual-model observations](observations/2026-12-13-idle-dispatch.json)
show why the concurrent control alone cannot detect that failure.
Check each case's ordered `turns`, model, binding, terminal and `providerRequests`
separately from connection counts. Dual real inference also starts after 65 seconds
of idle. Both target Providers must receive work through verified bindings.
Record actual five-second outcomes even when generation ends incomplete.

## Public deployment evidence

The [v4.21.0 staging baseline](observations/2026-12-13-v4.21.0-staging.json)
covers both published machines on 2026-12-13. Public acceptance remains
**pending**. Keep the two recovery points. The admin browser observations
come from an authenticated Chrome session. The in-app browser required login.

| Series | Observations |
| --- | --- |
| Startup | All three original routes were connected while all three scheduling states were still in Recovery. The first 0.6B turn ended at `execution` before binding. Its following metrics read failed on an idle HTTP socket. The runner now opens a fresh metrics connection per sample. All three Workers later reached HOT without another restart. |
| Main run | 93/93 turns bound to the expected model. 84 complete, 2 cancelled, 7 upstream_failed. Both 65-second serial orders completed. Extra Provider activity invalidated the first five-minute quiet window. |
| Isolated follow-up | No prompt-token changes during 300 seconds. Both socket endpoint samples, the Host PID and three verified IDs matched. All four alternating turns completed. A separate two-model pair reached two active requests and both completed. |
| Shared capacity and Stop | The same-model concurrent pair reached two active requests. The cancellation pair also reached two, retained a prefix on the cancelled turn and completed its peer. A separate Stop and the next turn succeeded. |

| Model | Short complete | First data P50 / P95 | Total P50 / P95 | Long complete |
| --- | ---: | ---: | ---: | ---: |
| Qwen3 0.6B | 20/20 | 874 / 966 ms | 982 / 1065 ms | 1/3 |
| Qwen3 1.7B | 20/20 | 1025 / 1154 ms | 1129 / 1328 ms | 1/3 |

Four main-run failures had a visible prefix. Three failed with `upstream_io`
before an upstream response and without new Provider tokens. In the independent
1.7B gap series, short requests after 5.5, 6.5 and 8 seconds all exhibited
the latter failure. Each adjacent immediate request succeeded.

To isolate the transport, a local Java 21 fixture used the published Host JAR's
`ChatProviderClient.http()`, request and SSE reader against the released 1.7B
loopback container with one slot. It recorded OkHttp `connectionAcquired`
object identity and sent distinct short requests with successive delays of
0, 5500, 0, 6500, 0, 8000, 0 and 11000 ms. The three reused connections
failed with IOException caused by EOFException and zero chunks. Evicting idle
connections before each call in the local control yielded eight HTTP 200 streams.
The Provider launched 13 tasks across 16 calls. This experiment bypassed the
scheduler. It isolates a connection reuse defect without explaining the startup
turn or all partial replies. The deployed Host is unchanged.

### Run the public baseline

For an authorized Release Preview check, use a Python 3.11+ environment with
`pip install ./client -r ../distribution/server/requirements-preview.txt` from
`xa-llm/`. Supply the temporary consumer key through `XA_MASS_API_KEY`. The
fixed staging consumer uses HTTPS. SSH host aliases must have known host keys
and access to the installed records and local metrics. The read-only observer
uses the existing administrator credential on the Runtime machine only.

```sh
python acceptance/public_baseline.py --runtime-ssh "$RUNTIME_SSH" \
  --host-ssh "$HOST_SSH" --output build/public-unique-run
```

Use `--smoke` for just the two initial turns. Use a new output directory every
time. Reserve a quiet window. No activation, key issuance, remote installation
or retry is performed. Each idle window compares the original process, connected
IDs, TCP endpoint samples and Provider counters before and after. Equal socket
samples cannot rule out a reconnect between observations. The full run includes
two 65-second orders, five minutes idle, a cold peer, concurrency, Stop and
explicit history. `summary.json` contains sanitized per-turn stages and group
counter changes. A shared Provider's counters support only batch attribution.
Interference on the same Provider can be invisible. Do not claim individual
work from a contaminated sample. The Stop measurement includes the metrics
read and, for a pair, the time for its peer to finish.

Compare the 20 short and 3 long requests per model separately. Missing timings
stay outside nearest-rank percentiles. Inspect failures even when work reached
both Providers. A successful runner exit still needs operator review of
incomplete responses, concurrency, public UI and other business checks.

The [earlier December 13 staging record](observations/2026-12-13-staging.json) covers the
4.20 Runtime and the 4.19 Basic Host with its original three identities. The
[earlier record](observations/2026-12-11-staging.json) covers the first external
dispatch. Worker identifiers use SHA-256 of the UTF-8 UUID without a newline.
Check both completed turns and the additional samples. An `execution` terminal
without a Worker binding or new Provider tokens is a failed turn. The observed
recoveries do not establish its cause or prove long-term connection health.

## Standard Runtime deployment

The [independent application command](../README.md#run-both-real-models-locally)
uses the standard Runtime ZIP. PR coverage adds `standard/summary.json` beside the
existing Preview proofs. The shared Runtime starts with a private users file,
consumer-business inputs and the packaged XA LLM overlay. It uses the ZIP's
Nginx renderer. Check `configurationReadOnly` for read access to the exact two-model
declaration before the first turn, denied consumer access and no RPC Task.
The Console gateway serves `/llm`, tab URLs and the previous `/chat` entry.
Verify `zeroWorkers`, `sharedIdentity`, the two existing catalogs,
and `otherGroupIsolated`. A separate Basic Worker advertises the same model property
in the business Group while all Chat turns must bind to the Provider Group.

The controlled run stops the Host before inference, checks the other applications
and restarts it without the status file. Compare `originalWorkerIds` to the three
`matching` receipts. The `recovery` times record observations since Host restart
in milliseconds for verified connections, visible properties and the first binding.
They do not measure recovery under repeated restarts of an active pool.
`contention.prefixBeforeStop` requires a prefix at the HTTPS client while the
upstream is still held. Preview keeps its separate disconnect and key rotation proofs.

## Released Host

Use the [two-machine deployment guide](../deployment/README.md) for a Provider-capable kit.
The original [4.19 release](../../distribution/server/RELEASE-4.19.md) used Basic.
The `Chat Release Consumer` loads both published-format image archives on a fresh runner and
installs the JAR with `--provider-access-key-file`. It verifies the private file permissions,
the Host's `authenticationMode` and real dispatch to both models. The consumer's proof binds the
asset hashes to the standard Runtime, SDK, client wheel and verified Preview Host,
including the commit and each original producing attempt. Only the standard
Runtime ZIP supplies the executing Server.
Successful runs publish `xa-mass-chat-release-proof-<attempt>` for promotion.
If the consumer fails after starting, look for its safe stage and observations in
`xa-mass-chat-release-diagnostics-<attempt>`. Its only file is `summary.json`.
Promotion requires the successful consumer receipt. Setup failures before the
consumer starts remain in the job log.

## Release Preview attachment

A complete manual Proof builds and runs both pinned Providers with the verified
Preview Host JAR. The Chat Provider job retains the versioned companion
directory as an Actions artifact. Its manifest identifies the Preview and Chat
producer attempts, every file checksum and both loaded Docker image IDs.
The co-located attachment is separate from the standalone installation.
Follow the [release activation contract](../../distribution/server/RELEASE-4.18.md)
for using the Chat companion alongside the published Runtime.

## Browser checks

Open `/llm` in the built-in browser against a Preview configured with both real Providers.
Check the [workspace](../README.md#console-workspace) with and without `runtime.view`.
Inspect model samples, the Pool before and after a turn, and the read-only bindings.
Choose a model, switch tabs during a turn and check the original stream on return.
Verify `/chat` still opens the Chat tab.

1. Send a short Chinese turn and observe the first visible text and terminal state. Compare a
   `complete` event's `workerId` with the Preview's `run.json`.
2. Pause that Worker through the existing scheduling controls, send a follow-up in the same
   conversation, and compare the answer and second receipt with the first turn. Restore the paused Worker.
3. Select Qwen3 1.7B in the same conversation and send the next turn. Check that its displayed
   model and Worker match the 1.7B execution and that the conversation history is still present.
4. While a turn is generating, select **停止生成**. Observe the visible prefix, the Provider
   becoming idle at `/metrics`, and the next turn. Record any deadline with its observed outcome.

## Optional Fake browser diagnostic

The older local diagnostic opens Preview in Chromium, sends turns through two independent Java Workers
and checks the credentials and context actually received by the fake HTTP model. It holds the first
reply, switches conversations before releasing it, and verifies the returned Worker ID and output
digest. It then pauses the first Worker and checks that the second answers the follow-up with the
first conversation's history. The browser also exercises cancellation, an upstream error, an
incomplete upstream response, route changes, refresh and logout.

From the repository root, prepare the source staging and browser dependencies:

```shell
./gradlew :distribution:server:verifyPreviewArchive
python -m pip install -r xa-llm/acceptance/requirements.txt
python -m playwright install chromium
python xa-llm/acceptance/run_browser.py --output xa-llm/build/source
```

For the diagnostic on a ZIP, pass `--root <extracted-preview-root>` and a separate output directory.
Each invocation owns its Runtime, upstream, Workers, browser and an isolated Redis instance.
Use a local `redis-server` executable or pass `--redis-image redis:7.4.10` to start a disposable
loopback-only container.

Command observation starts before Preview startup. A Lua script creates and immediately deletes
a positive-control value assembled from two fragments. Successful observation of the inner write
establishes coverage of transient data. A final ordered fence closes the observation after shutdown.
The summary contains stage verdicts, Worker identities and marker hit counts. Prompts, replies,
upstream errors, credentials and raw Redis commands stay out of the artifact. This evidence covers
the tested paths to the local fake upstream.

## Native Messages

Install `anthropic==2.20.0` in the runner environment. Add `--messages-fixture`
to the standard Runtime `--reference-fixture` command. A separate JVM serving
the Messages model shares the Group with three Qwen replicas. The fixture
uses a local HTTPS origin and a generated token. It verifies early streaming,
a response exceeding ten seconds, native tool round trips, a rejected model,
a refused upstream call, premature EOF and cancellation followed by reuse.
After cancelling an unbound queued Item, wait for both original small-model
slots to be due before the separate pause-and-follow-up test. An undelivered
Command has no receipt and may hold a slot until the configured lease expires.
The first observed states and delay appear under `afterContention`.

For an authorized **personal coding** run, verify Go entitlement, model
availability and **Use balance off** in OpenCode Console. Install the Claude
Code CLI. With the same standard Runtime and candidate Host, replace
`--reference-fixture --messages-fixture` by
`--provider-image xa-mass/chat-provider:qwen3-0.6b --secondary-provider-image xa-mass/chat-provider:qwen3-1.7b --messages-go-key-file /private/go.key --go-balance-off`.
Use an owner-private file outside the checkout. Do not pass the secret itself.
The disposable Claude Code home contains one generated source file and allows
only the Read tool. It must return its unpredictable BUILD string with a
successful tool result and two or more verified requests on the expected Worker.
See `summary.json` under `messages` for the client version, Worker, model, timings
and outcome. An external provider does not expose local inference counters.
This operation is never scheduled by Proof CI.
