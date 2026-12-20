# XA LLM acceptance

## Client evidence

Choose the smallest check that exercises the changed boundary. Reuse verified
inputs for the selected version. Only the checks that actually run establish
a result. [Task execution and delivery](../README.md#turn-evidence) and a
successful coding task require different evidence.

| Question | Evidence to use |
| --- | --- |
| Can a standard client call without a session? | [Native Messages](#native-messages) and the [stateless SDK control](#session-routing-and-pi) with the pinned Anthropic SDK. Check actual JSON, SSE, history and tool results. |
| Does Provider affinity work under contention? | [Controlled Hosts](#session-routing-and-pi) with independently held slots, exact origin calls and Runtime receipts. A live chat alone cannot show a borrowing decision was necessary. |
| Does the workspace work? | [Local preview](../../frontend/README.md#xa-llm-workspace) for navigation, permissions and layout. [Browser checks](#browser-checks) for deployed data and turns. |
| Does a coding client complete real work? | Use the relevant client and independently test its change. [Claude Code working on Pi](#session-routing-and-pi) tests Claude Code. The Pi client configuration in the guide is a separate integration example. |
| Does Desktop accept the route? | [Native Desktop](#desktop-gateway) for discovery, picker labels, credentials, direct TLS and application behavior. SDK and CLI success cannot establish these. |
| Did the deployment work? | [Dated records](#public-deployment-evidence) for the exact Runtime, Hosts and tested scope. Use [Hourly](#quality-and-cost) for scheduled task outcomes and usage. |

Install the selected runner's dependencies only when needed. The general set is
`xa-llm/acceptance/requirements.txt`. SDK proofs disable automatic retries.
Check `anthropicSdk`, original artifact identities, independent Worker
properties and the transient Redis positive control where applicable.
Proof CI uses controlled or local origins. Live inference requires authorization
for that run, including auxiliary calls. No historical budget is reusable.

## Streaming capacity

[Local experiments](capacity/README.md) use release binaries for capacity and source builds
for scaling. The [mixed delivery Nightly](capacity/README.md#mixed-delivery-nightly) measures main.
[Proof CI](../../TESTING.md#ci-gate) runs deterministic tooling checks only.

## Member access

The `members` check exercises
[member onboarding](member_proof.py) on a fresh directory and isolated Redis.
Check separate Console and site entries, the protected manager, four custom
roles and two ordinary users. Exercise delegation by capability, projected
Worker properties, personal usage isolation and denied platform operations. Model A has two slots, B has one and the last model and
its alias are restricted. Verify exact API denials, one JSON turn, two
overlapping SDK streams, isolated usage and matching Worker receipts.
Use only disposable credentials. Never export login or issuance responses.
See the [local SDK and browser observations](observations/2026-12-17-members/summary.md).

## Personal consumption

Use a fresh scoped Redis, standard Runtime ZIP, its rendered HTTPS gateway,
the matching Host JAR and controlled Messages origins. Enable the
[personal mode overlay](../deployment/README.md#personal-consumption).
Keep actual model A on both channels, B on the first and C on the second.
Use different origin keys and spellings with identical Host-local channel
and instance IDs across a managed built-in Host and a Provider-authenticated
remote Host. Assign A/B's maker to the first definition and C's to the second.
Issue another key assigning the first maker to the second channel.

Check that the platform login alone cannot call or discover models. Personal
tokens cannot list keys. Exercise both discovery and the SDK with Bearer only.
Before connecting the second Host, A on the second key times out while B is
denied before submission. Check zero origin requests. Approve and connect the
remote Host. Verify the exact origin credential and body model for each route.
Hold the only slot on one channel, leave the other idle and require a binding
timeout with no extra origin request. Withdraw remote approval on a live route
and check no additional delivery. Withdraw and restore the user grant, then
restart and verify the retained token. Use Playground SSE and its Message ID
to compare the selected definition, applied revision, receipt and terminal
delivery. Keep credentials, headers and raw bodies out of proof records.

### Provider onboarding in the browser

Use an isolated standard Runtime with personal mode and an empty managed
Host. Publish two ordinary test IDs. Prepare a controlled HTTPS Messages
origin with distinct synthetic credentials. Use the production workspace
to create the maker, actual models, channel, local reference and disabled
account. Confirm zero upstream submissions before the explicit check.
Verify, enable, grant the channel to the current administrator and issue a
key. Select a model offered by the account. Check the streamed reply and
the Usage receipt for that Message ID.

Add another account to the installed service with the other exclusive model.
The only writes for adding and enabling it should be instance creation and
enablement. Confirm the second credential at the origin with the SDK. Add
another channel for that model, grant it separately and issue another key.
Check both origins and hold the selected route busy to rule out fallback.
Never use a live subscription for this check.

In the local preview use the Go preset to check coding-only filtering,
authorization before key issuance, client setup and independent accounts.
Exercise stale revisions and unknown responses separately. A failed write
must leave earlier registrations discoverable without resending credentials.

## Global definitions

Run the existing XA LLM JVM and workspace suites. SupplyControllerTest
checks definition access without a managed Host. ManagedSupplyTest checks
stopped, all-or-nothing adoption across disjoint sets, revision conflicts,
no secret retargeting and independent restart. ProviderChannelTest covers
mixed legacy credentials and strict linked loopback authentication.

For the separate local browser exercise, start the standard ZIP in a private
network with the controlled HTTPS fixture below. Register definitions before
starting any Workers, restart and connect two managed subscriptions. Hold
four and two simultaneous calls and follow Playground into exact Usage.
Download a remote file from the workspace with the same fixed channel,
two anonymous local ports and one authenticated loopback route. Use only
synthetic keys. Check the downloaded file, start it, import its v2 summary
and verify each target. Change a mapping and confirm the two Hosts can use
different versions. Then replace the entire mapping and affected subsets
together. Try one invalid subset before the valid replacement. Compare IDs
and wait for verified routes and scheduling eligibility after restart.
A retained registration alone cannot establish readiness. Check that losing
the definitions key blocks new references without withdrawing installed
supply. This exercise adds no paid calls or remote management.

## Built-in supply

For a separate managed supply check, start the standard ZIP with an empty
private directory and an isolated Redis scope. Use an isolated network with
no external routes, controlled DNS and a trusted test HTTPS origin on 443.
Keep production destination checks enabled. Use synthetic credentials only.
Check administrator access, observer refusal and denial on the Worker origin.
Create an immutable channel and a disabled instance through the production
workspace. Verify a single direct check with zero Task or Usage entries,
then enable and follow a Playground Message ID into real Usage.

Keep one request active while adding a second key. Hold six concurrent
streams across four and two slots and compare credentials at the origin.
Check stable identities across an idle 4 → 2 → 4 change. Verify a busy
edit leaves the revision and service unchanged. Explicitly stop, drain,
rotate the key and change the model subset. On restart check enabled and
stopped intents, including zero automatic supplier calls. Remove the test
master key and verify fail-closed behavior while a remote Host and other
applications remain available. Check for synthetic secret markers and
clean the isolated scope. These local checks supplement the file-based CI lane.

The channel check also verifies the administrator's startup declaration,
restricted access and isolation of origin credentials and addresses. For a
browser deployment check, use a private standard Runtime with no initial supply.
Download both configurations from the workspace into isolated directories and
provide synthetic keys there. Run both local checks on the exact downloads.
Start a second standard Runtime and standalone Host against controlled HTTPS
fixtures. Compare the startup snapshot and imported remote summary with Worker
properties. Verify independent keys under simultaneous streams and follow a
Playground Message ID to Usage. Merge only new fragment entries while stopped.
Check old IDs after restart and compare a stale summary against a reduced
deployment with retained registrations. Keep this interactive check separate
from the automated channel fixture.

Use `--checks builtIn` with the [standard ZIP reference command](#native-messages)
and `--gateway-cli`. [Built-in proof](builtin_proof.py) reuses the controlled
HTTPS origins, official SDK and isolated Redis witness. Inspect `builtIn.local`
for the native protocol and stopped capacity change (4 → 2 → 4). Check the
same Worker identities across starts, the eligible subset and actual concurrent
bindings separately. The test replaces the file only after a clean process exit.
On a stopped resize timeout, inspect the last `builtIn.local.resizeObservation`
in replica order alongside the stage. The existing 25-second eligibility check
requires withdrawn replicas to be cold or in recovery before any capacity probe.
`builtIn.mixed` verifies shared eligibility and borrowing in both directions
with an independent WebSocket Host. These checks measure controlled occupancy,
not sustainable throughput or an online configuration change.

The additional `builtIn.channels` run installs four independent test keys on
two HTTPS routes. It holds all six Workers, frees one on the other route,
checks a forced borrow and restores the preferred instance while work remains
active. The local-only case checks a quote-heavy 4 MiB tool history at the default and the next byte.
The channel case opts into 32 MiB, checks a gateway refusal above the limit
and sends one exact-limit synthetic attachment on each exclusive route.
Verify origin digests, installed identities, input bytes and Usage receipts
for local JSON and remote SSE. This case uses a 768 MiB Runtime heap and the packaged standalone service’s
256 MiB Worker heap. The other small remote fixtures
retain their 128 MiB heap. This is a transfer check, with no throughput claim.
Inspect nine affinity streams, three ordinary JSON submissions, two large inputs,
the rejected coding request, per-instance peaks and the Redis marker check.
Both Hosts advertise `supply-only`, which stays out of discovery and is
rejected before RPC preparation. `catalog-only` stays visible with no matching
Worker and reaches the binding deadline. Both probes send zero requests to
the origins. Each origin checks the authentication header and the model spelling.
The test correlates actual Worker and original alias with the selected key,
raw body digest, reported response model and restricted Usage projection.
This demonstrates occupancy and routing under controlled conditions only.

## Model identity

The standard ZIP command with `--checks cutover,personal` runs
[model_identity_proof.py](model_identity_proof.py). The Basic case uses
synthetic credentials, a local HTTPS origin, an isolated Redis and a packaged
standalone Host. It stops the Host, applies the operator's catalog transform
while Runtime is stopped, checks the generated sibling with the Host CLI and
starts that exact file. Compare registrations, model properties, discovery,
JSON body digests, SDK streams and Usage across the restart. Old client names
must be rejected without origin traffic. Distribution's Python tests cover
the upgrade dry run, activation failure and recovery separately.

In both credential modes hold the only ordinary slot open while an idle
coding slot maps to the same upstream model. Verify a deadline without
another origin call and an authorized coding turn. In personal mode use
two approved channels with the same actual ID and distinct outbound names.
Check both receipts, a saturated selected channel with an idle alternative,
and revoked access. These controls test distinct model IDs and channel
selection. They do not grant different instance permissions on one ID.

For both the saturated and catalog-only probes, the Item TTL and the stream
binding wait are five seconds. If the stream timer finishes first, expect
HTTP 504 with Usage `timeout/binding`. If the failed Item result arrives first,
expect HTTP 502 with `execution_error/execution`. In either case the
[isolation check](builtin_proof.py) requires the same submitted Message ID and
model, at least five seconds in Runtime, no Worker, no origin call or upstream
status, no verified receipt and no terminal delivery or write failure.
An early 502 fails. Look in `standard/summary.json` under
`cutover`, `personal` or `builtIn.channels` for the
phase and observed deadline evidence. The proof never resubmits a failed call.

## Inference Task rotation

For the [rotation policy](../deployment/README.md#inference-task-rotation)
use `--checks taskRotation` with the [standard Runtime command](#native-messages)
and its verified Host and gateway.
This opt-in [real-time control](rotation_proof.py) adds several minutes to a
run. Select additional checks explicitly in the comma-separated list.

Use a one-minute interval, zero closing grace and a private Redis. Run
three batches of 100 successful SDK calls, alternating built-in and remote
Workers. Keep one real stream open through a switch. Check the new request,
held stream, distinct physical Tasks, retained Worker identities and 303
total origin calls including warmup. The old Message ID ages out of the
personal 100-row view and remains available in the 1,000-row global view.
Compare the Redis memory samples with the per-key cost test separately.
UNLINK removes the keys before asynchronous frees necessarily complete.
RSS is not an immediate reclamation guarantee.

## Shared capacity

The [standard Runtime command](#native-messages) with `--checks sharedCapacity`
runs [two independent candidate JVMs](shared_capacity.py) in a separate
isolated scope. Check `sharedCapacity` in `standard/summary.json`. Each origin
accepts only its own secret. The controlled streams hold their first visible
prefix until released or disconnected. Compare `modelsByWorkerId`, `turns`,
`peakByProvider` and `afterRestart`. The second Host removes B and adds A
while its origin still accepts B. Its original Worker ID and the channel must
remain unchanged. A closed stream is corroborated at the origin. The narrow
wait is an observation of competition, with no optimal-allocation requirement.

The standard mixed run uses local Providers and a controlled HTTPS origin in
the same Host. Look for `messages.sameJvm`. The reference installation continues
to exercise both actual singleton Qwen deployments on a fresh runner.

## Single-replica recovery

Compare `executionRecovery` for the sole eligible 1.7B Worker (gamma).
The standard Runtime `recovery` check exercises Stop, normal completion,
HTTP 503 and truncated SSE. Its `failures.http503` and `failures.truncated`
are the original gamma responses from these pairs. Count each admission once by Message ID.

Each controlled pair requires the next response on gamma within four seconds
of the original submission, distinct Message and stream IDs, independent output
and one origin call per turn. The [Short SSE test](../../scenarios/short-sse-jvm/README.md)
separately gates Handler exit against the actual Command deadline.

The real-model case closes its SDK reader on first text and independently checks
Provider activity, idle state and subsequent execution. A client close is recorded
as `closed`, without inferring the unseen upstream terminal. The recorded latency
includes observation time and does not timestamp a lease release.

## Provider HTTP connections

The Host contacts a loopback HTTP endpoint per inference. Its [Handler tests](../worker-host/src/test/java/com/xa/mass/worker/javase/ChatStreamingHandlerTest.java)
check separate connections against a keep-alive server, count requests after a lost response,
and cancel one call while a second replica on the same client finishes. These tests cover
connection identity and absence of replay. The real Provider's prompt counter only measures work.

The single-model summary retains the initial SDK call in `chat` and the second in
`providerIdleGaps["qwen3-0.6b"]`. The local dual-model run and Chat Release Consumer
exercise eight additional short turns per model before stopping Provider A. They use the
same Host and Providers throughout. The waits in milliseconds are
`0, 5500, 0, 6500, 0, 8000, 0, 11000`. Each nonzero wait follows a control turn.
This measures the interval after the previous turn ends and the Provider becomes idle.
The 65-second Worker gateway idle check covers a separate connection.

Read each model's `providerIdleGaps` rows in order. Compare `plannedGapMillis` and
`actualGapMillis` with `workerId`, `httpStatus`,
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
`http://127.0.0.1:8080/v1/messages` with model `qwen3-0.6b`. See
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
The default execution lease is five seconds. The mixed and HTTPS-only fixtures set 60 seconds for chat-workers.

### Standalone candidate

For application development, follow the [independent Host build and dual-model run](../README.md#run-both-real-models-locally).
The procedure below checks the platform's packaged copy. CI also passes the gateway fixture
extracted from its selected SDK and compares the packaged JAR with the independent build receipt.

When Preview is selected, Chat Provider extracts `llm-worker.jar` and its example from the verified ZIP. Its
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
The migration case executes a real legacy request before replacing the processes.
The resulting RUNNING Channel supplies a serviceability root for newly declared
source Properties. Compare `legacyReady` with `independentReady` while the other
Provider is held. Both must complete on the same ID. This does not establish
instant readiness if an unused Group first reconnects with changed Properties
before any Channel exists. A connection, a due Worker and a model bucket can
become visible at different times.
During that recovery phase the runner records candidate counts and distinct newly admitted turns
to wake the idle RPC Task. A pre-binding miss carries its actual terminal and must have zero
upstream requests. Recovery requires a completed turn on each expected replica. A turn with
available candidates or any bound execution still has to satisfy its full receipt contract.
The complete manual lane runs both real models through the same installed bytes.

In a separate Provider-key scope, `transparentReconnect` cuts one live route between the
fixture Nginx and Adapter. The loopback relay selects the sole gamma connection while A waits
for health. After all three replicas register, it cuts that connection only after both streams
have delivered a prefix. New handshakes wait for local disconnect and Runtime route loss.
Check `interrupted`, `peer`, `recovered`, `sameProcess`, two Provider batches in
`prepares`, four `connections` and one `originalRequests` count. Inspect the settled
`providers` counters for the cancelled call, unaffected peer and successful reuse.
`reconnectRedis` holds the separate privacy witness.
This proves recovery from an explicit physical disconnect.

### Connection liveness

Select `--checks preview,liveness` on the controlled candidate Preview to record `liveness` in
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
must restore gamma with two Prepare batches and four total physical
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

Read each record against its own commit and topology. A later pass does not
clear earlier pending cases or establish a new deployment of main.

The [2026-12-19 v4.28.0 cutover](observations/2026-12-19-v4.28.0-staging/summary.json)
upgraded Runtime, the workspace and ingress. Both v4.24 Basic Hosts retained
their processes, configurations and 206 verified Worker identities. Existing
platform credentials still serve discovery and Messages. Personal consumption
and managed supply stayed off. All three SDK calls and the Playground call
to self-hosted Qwen matched personal Usage and verified Runtime receipts.
The [standing fleet canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/50473114133)
verified 300 RPC results and 1,000 raw Batch Checks results. The
[release proof](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/50467595340)
passed all 18 jobs on attempt 2. The record preserves the earlier failures.

The [2026-12-19 v4.27.0 cutover](observations/2026-12-19-v4.27.0-staging/summary.json)
retained both 4.24 Host processes, 206 verified identities, membership and
model access. Runtime now admits 4 MiB per request and 32 MiB in flight.
Three SDK requests and one Playground submission to self-hosted Qwen included
a 300 KiB JSON body and a follow-up with Provider reuse. Each matched personal
Usage and a verified Runtime receipt. The
[standing fleet canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/50335965370)
verified 300 RPC and 1,000 Batch Checks results. Managed supply stayed off.
The earlier candidate timed out during built-in acceptance. A local replay
reproduced a stopped-resize timeout. The
[replacement Proof](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/50328516248)
passed all 18 jobs on the final commit.

The [2026-12-17 v4.26.0 cutover](observations/2026-12-17-v4.26.0-staging/summary.json)
retained the two v4.24 Host processes, Qwen containers and all 206 verified
Worker identities. Chromium exercised both sites and the original Playground
message ID in personal Usage. Four SDK calls and one Playground call matched
five Runtime receipts. The browser could not reread the raw SSE body. The
[standing fleet canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/50067340021)
verified RPC and Batch Checks. Member creation stayed disabled. From activation
until the baseline PR merged, scheduled runs could still report 4.25 as their
expected deployment. Check the actual installation independently.

The [2026-12-17 v4.25.0 cutover](observations/2026-12-17-v4.25.0-staging/summary.json)
updated only the Runtime. Both v4.24 Hosts kept their processes, images and
206 verified channels. Both Qwen streams had matching Runtime receipts.
[Public RPC and Batch Checks](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49966428120)
passed. Windows Desktop connected directly over public HTTPS with a temporary
Flash-only credential. The deployment mapped **Sonnet 5 to DeepSeek Flash**.
All 8 submissions including automatic checks had unique verified Flash receipts.
Chat reused the Provider on a follow-up. The Code answer passed five arithmetic
checks. This public run did not test file edits or tool execution. The temporary
gateway rule was removed and the original configuration digest verified.

Before cutover a privileged operator check omitted the service's Nginx user.
Five 0700 temp directories changed owner to nobody. Two v4.24 canaries failed
with HTTP 500 while buffering request bodies. Restoring www-data ownership
[recovered the original canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49961579400)
before the upgrade.

The [2026-12-16 v4.24.0 cutover](observations/2026-12-16-v4.24.0-staging/summary.json)
retained the eight identities and original Qwen images. Runtime and both Hosts
then ran `49d463cce`. The previous inference Task remained parked. The new Task
`project-rpc-llm-staging` targeted 256 candidates with a Runtime-wide limit
of 64 simultaneous requests.
Each DeepSeek step (2, 32, 100, 200) verified the full connected inventory,
model declarations and both self-hosted Qwen streams against Runtime receipts.
The final 206 channels include 200 Flash channels. No extra paid inference was
submitted. Connections establish supply, not upstream account concurrency.

The [manual Proof](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49793711966)
first saw HTTP 200 followed by `upstream_failed` on the 0.6B stream after
the provider restart. The consumer passed on attempt 2 using the original
artifacts. The cause remains unknown. The [standing fleet canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49808235874)
verified 300 RPC results and 1,000 Batch Checks after the upgrade.

The [2026-12-14 v4.23.0 public deployment](observations/2026-12-14-v4.23.0-staging/summary.json)
passed with the 4.23 Runtime and two independently pinned 4.22 Hosts. The
[manual Proof](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49289255317)
promoted the original archives after attempt 2. Attempt 1 returned an in-stream
error during the concurrent Qwen turns after restarting the small Provider.
The root cause remains unknown. The repeat reached two concurrent slots. On
staging the [Qwen cases](observations/2026-12-14-v4.23.0-staging/qwen-cases.json)
and the summary cover 111 completions and two intentional closes. Both 65-second
intervals and the 300-second interval retained the original reference sockets.

[DeepSeek](observations/2026-12-14-v4.23.0-staging/deepseek-tools/executions.json)
completed six submissions across two replicas, including an idle follow-up
and parallel reviews. Its [independent tests](observations/2026-12-14-v4.23.0-staging/deepseek-tools/coding-task.json)
passed. [Claude Code](observations/2026-12-14-v4.23.0-staging/claude-code/coding-task.json)
read both files and edited one. The [three Go receipts](observations/2026-12-14-v4.23.0-staging/claude-code/executions.json)
reported subscription billing. Input counts are the returned input_tokens
field and exclude any separate cache usage. The staging guard includes receipt
lookup in its elapsed time. No Google, Copilot or Magpie inference was requested.

The shared target is an inventory watermark. In the 2026-12-14 isolated comparison,
both precise and shared targets served all six models on eight replicas. One-second
Redis MONITOR samples saw 154 versus 153 commands while quiet and 404 versus 402
during a held request. These are short observations, not a capacity benchmark.
Seven common replicas plus a late rare replica worked under competition. With
32 ordinary candidates already stocked, the 33rd rare replica was connected
but its request was incomplete after 5,029 ms. An Item miss does not demand
refill. Check the expected supply distribution before expanding the fleet.

The [2026-12-14 v4.22.0 staging observation](observations/2026-12-14-v4.22.0-staging.json)
remains **pending**. Two first attempts expired before Worker binding. After
recovery the two Qwen models completed a fresh pair and the full baseline
recorded 108 completions and two deliberate closes. The five verified Workers
covered two independent Hosts. One Google submission through Magpie involved
two upstream attempts after a 503. Copilot reported end_turn but the consumer
did not observe complete delivery. Browser verification was interrupted.
The independent Go task cannot establish the cause of the Copilot failure.

The [v4.21.0 staging baseline](observations/2026-12-13-v4.21.0-staging.json)
covers both published machines on 2026-12-13. Public acceptance remains
**pending** for that historical run. The admin browser observations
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
turn or all partial replies. The fixture did not modify the deployed Host.

### Run the public baseline

**Historical small-fleet runner.** [The observer](staging_observer.py)
requests 100 records and rejects a full sample. [The baseline](public_baseline.py)
also checks a fixed topology and release pair. Do not use it to certify the
206-channel deployment or lower the coverage requirement. For the larger
fleet, see the [installation checks](#operating-hourly).

The external cases expect the [new actual IDs](../deployment/README.md#model-id-cutover).
An SDK response verifies the returned spelling only. The observer records the
expected outbound name separately and leaves the observed request name unknown.
Use an authorized Usage receipt or the controlled origin to check that field.

For an authorized matching deployment, use a Python 3.11+ environment with
`pip install -r acceptance/requirements.txt` from
`xa-llm/`. Supply the temporary consumer key through `XA_MASS_API_KEY`. The
fixed staging consumer uses HTTPS. SSH host aliases must have known host keys
and access to the installed records and local metrics. The read-only observer
uses the existing administrator credential on the Runtime machine only.

```sh
python acceptance/public_baseline.py --runtime-ssh "$RUNTIME_SSH" \
  --host-ssh "$HOST_SSH" --output build/public-unique-run
```

Use `--smoke` for just the two initial turns. Add `--lab-ssh <host>` for
the five-Worker deployment. The observer checks the union of the two snapshots
against Runtime IDs, source coordinates and model properties. The main workload
only exercises Qwen, including idle gaps of 5.5, 6.5, 8 and 11 seconds.
With separate authorization and verified billing limits, use a new output
directory and add `--external google-free` or `--external github-copilot` or
both. This skips Qwen and reserves one short SDK stream per named provider
before submission. Check prior attempt markers before any new operation.
Never resubmit an unknown outcome. Correlate gateway logs separately. Use a new output directory every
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
Nginx renderer. Check `configurationReadOnly` for read access to the exact configured
declaration before the first turn, denied consumer access and no RPC Task.
The Console gateway serves `/llm`, its `?view=` links and the previous `/chat` entry.
Verify `zeroWorkers`, `sharedIdentity`, the two existing catalogs,
and `otherGroupIsolated`. A separate Basic Worker advertises the same model property
in the business Group while all Chat turns must bind to the Provider Group.

The controlled run stops the Host before inference, checks the other applications
and restarts it without the status file. Compare `originalWorkerIds` to the three
`matching` receipts. The `recovery` times record observations since Host restart
in milliseconds for verified connections, visible properties and the first bound response.
They do not measure recovery under repeated restarts of an active pool.
`contention.prefixBeforeStop` requires a prefix at the HTTPS client while the
upstream is still held. Preview keeps its separate disconnect and key rotation proofs.

## Released Host

The manual Chat Release Consumer downloads the Host ZIP and sidecar from
`xa-mass-llm-worker-host-<producer-attempt>` and the same internal CLI ZIP
exercised by Chat Provider from `xa-llm-check-<producer-attempt>`.
[Standalone consumption](consume_release.py) takes the ZIP as `--gateway-cli`
and checks `--gateway-cli-sha256` against the producer output before extraction.
The fresh runner checks the archived example, starts the extracted JAR in a
clean directory and runs the Java Messages and shared capacity checks against
the selected Runtime. Neither reference image may be present yet.
Check `standalone.json` for the offline check, source coordinates, same-ID restart,
tool exchange and original versus reported model names. CI uses controlled
origins for qualified model names. A separately authorized live call must track
the actual upstream, attempt budget, reported model, execution headers and cleanup.
Never infer vendor billing or cancellation from the client connection.

Only then does the fresh runner load both Qwen image archives and install
the same JAR via `reference/install.py --provider-access-key-file`.
`release-proof.json` binds the standalone receipt digest to this installation.
[Promotion](../../.github/scripts/prepare_release.py) verifies the original CLI
artifact against `standalone.json`'s `gatewayCliSha256`, checks the independent
Java verdict and retains the Python SDK version check for the other workloads.
A selective rerun uses the original Chat Provider attempt even when the
consumer runs again. The CLI stays out of the public assets.
See the [two-machine guide](../deployment/README.md) for Provider access and
[4.19](../../distribution/server/RELEASE-4.19.md) for the earlier Basic kit.
The consumer verifies the private file permissions,
the Host's `authenticationMode` and real dispatch to both models. The consumer's proof binds the
asset hashes to the standard Runtime, Worker SDK, client versions and verified Preview Host,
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

For the [workspace](../README.md#console-workspace) on main, check all three preview identities
in the local preview first. Verify catalog search, alias disclosure, client
examples and read-only Provider dialogs. Consumers must never fetch management
data. An observer's Models page must not sample Workers. During a stream,
switch pages within the site, then cancel a switch to Console. The draft and
turn must remain. Confirm departure and verify that the conversation is
cleared. Check `/chat`, old deep links and restricted links. In a disposable
writable Runtime create a member, use Playground and compare the member's
Usage row with the actual response IDs. Check login reads and logout isolation.

For end-to-end browser evidence use a Preview configured with both real Qwen
Providers. Record the tested build. Compare the bounded Providers sample,
candidate stock before and after a turn, and read-only bindings separately.

1. Send a short Chinese turn and observe the first visible text and terminal state. Compare the
   displayed Worker ID with the Preview's `run.json`.
2. Pause that Worker through the existing scheduling controls, send a follow-up in the same
   conversation, and compare the answer and second receipt with the first turn. Restore the paused Worker.
3. Select Qwen3 1.7B in the same conversation and send the next turn. Check that its displayed
   model and Worker match the 1.7B execution and that the conversation history is still present.
4. While a turn is generating, select **停止接收**. Observe the visible prefix, the Provider
   becoming idle at `/metrics`, and the next turn. Record any deadline with its observed outcome.

## Optional Fake browser diagnostic

**Legacy layout only.** The lifecycle step in [run_browser.py](run_browser.py)
expects a Batch Checks link inside Chat and the old logout button. The
independent workspace uses the application switcher and `退出登录`. Until
those selectors are updated, use [Browser checks](#browser-checks) for the
current layout. The following procedure describes the earlier diagnostic.

The optional local diagnostic opens Preview in Chromium, sends turns through two logical Java Workers
and checks the credentials and context actually received by the fake HTTP model. It holds the first
reply, switches conversations before releasing it, and verifies the returned Worker ID and expected
text. It then pauses the first Worker and checks that the second answers the follow-up with the
first conversation's history. The browser also exercises cancellation, an upstream error, an
incomplete upstream response, route changes, refresh and logout.

From a checkout with the matching layout, use existing browser dependencies
where available. The following commands include first-time setup.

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

### Independent Java consumer

Build the [standalone application](java/build.gradle) from the repository root.
Its runtime classpath includes the official Anthropic Java SDK and no XA Mass
application modules. The ZIP is a local and CI tool. It is not a Release asset.

```sh
./gradlew -p xa-llm/acceptance/java clean test installDist distZip
unzip xa-llm/acceptance/java/build/distributions/xa-llm-check.zip -d "$DEST"
```

Use Java 21 and a private file containing a single consumer Bearer credential.
Set `BASE_URL` to the [HTTPS Messages base](../README.md#standard-sdk-without-session-headers)
ending in `/api/v1/llm`. Choose an authorized ordinary model. Both commands make
real requests, with automatic retries disabled.

```sh
"$DEST/xa-llm-check/bin/xa-llm-check" check --base-url "$BASE_URL" --model "$MODEL" --key-file "$KEY_FILE" --output check.json
"$DEST/xa-llm-check/bin/xa-llm-check" tools --base-url "$BASE_URL" --model "$MODEL" --key-file "$KEY_FILE" --output tools.json
```

`check` requires a text delta, a completed answer and the native stream terminal.
It leaves tools untested. `tools` accepts one fixed `read` call with `n=1`, returns
synthetic data and requires a final answer. It cannot read files or run commands.
A model that chooses to answer directly gives `not_observed`. Exit 0 means the
selected check passed, 1 means a request or assertion failed, and 2 means the
check could not establish a result. Inspect the safe stage and failure category.
These checks do not establish answer quality, capacity or Provider affinity.

### Standard Runtime candidate

The [Chat Provider job](../../.github/workflows/proof-ci.yml) runs the
extracted Java application against the selected Runtime ZIP. For a local
controlled run, use the candidate Host built from the matching Worker SDK and
its gateway fixture. Use `--redis-image ''` for an owned local Redis process.

```sh
python xa-llm/acceptance/run_provider_proof.py \
  --runtime-zip "$RUNTIME_ZIP" --candidate "$CANDIDATE" \
  --candidate-host "$HOST_DIR" --gateway-fixture "$GATEWAY_DIR" \
  --reference-fixture --checks repair \
  --gateway-cli "$DEST/xa-llm-check/bin/xa-llm-check" --output "$OUTPUT"
```

Use exactly one comma-separated list. Omission on the standard reference
path selects `repair`. To reproduce the full manual Proof standard workload
use `--checks repair,gatewayOnly,builtIn,cutover,personal,sharedCapacity,providerAffinity,members,recovery`.
The [selection rules](../../.github/scripts/explain_proof_selection.py)
take the union for the event. Missing or duplicate results fail. The
[Preview command](#standalone-candidate) accepts `preview` or
`preview,liveness`. The real two-image command takes the two image flags
without `--reference-fixture` or `--checks`.

### Consumer repair

[Provisioning](repair_task.py) starts one candidate Runtime, private Redis
and two independent copies of the same SDK-built Host. The fixture enables
personal consumption and affinity with a 60-second execution lease. Binding
still has a five-second deadline. A/p1 and B/p1 each offer one seat on X.
B/p2 offers the same actual model on Y. The shared refill target equals the
three seats in this fixture. An oversized target would also exercise
[short-age recycling](../../kernel_pacer_jvm/doc/dispatch/assignment-dispatch-scheduling.md)
while idle. Ready observations are snapshots. Actual selection, upstream
authentication and verified Usage must agree. One ordinary user owns two personal
keys. Each key selects one channel. Only the separate observer can see
Provider identities. The [Java consumer](java/src/main/java/com/xa/mass/llm/check/RepairTask.java)
uses the official SDK without retries. A [scripted HTTPS origin](java/src/main/java/com/xa/mass/llm/check/RepairOrigin.java)
identifies each seat by its own credential.

| Step | Required evidence |
| --- | --- |
| Reproduce and read | The [isolated project](coding_project.py) fails public and hidden tests. An X stream delivers the read tool. The first successful Provider becomes H. |
| Truncate and confirm Y | An independent Y edit stream ends after complete arguments without a terminal. The client refuses the edit. A JSON request on Y must still select `initial`. Both use synthetic input and the same session header without X history. |
| Occupy H and borrow J | A parallel X stream on H shows early text. The other Host receives the original read result, source digest and public failure. Hold the edit terminal after split arguments reach the client. |
| Probe isolation | With both X seats held and Y ready, submit a separate X tool result. Require the [unbound outcome](#model-identity) and zero origin calls. |
| Cancel and apply | Close the parallel stream, observe upstream disconnect and H available again. Only after the edit terminal may the client change one occurrence in pagination.py. Tests and the task description must be unchanged. |
| Return | With both X seats ready, H must receive the actual edit result. Validate final text, the completed SSE event, Usage and both test verdicts. |

Require seven unique submitted Messages, six upstream calls, no replays,
and `initial → borrowed → reused` on the main three turns. Match the
SDK headers, Worker roster, origin credentials and global Usage by request.
The Redis witness covers source, input, tool result, response, session and
credentials through shutdown. Report safe phase, placement and counts only.
The controlled model tests delivery and client-visible side effects.
It cannot measure a model's independent problem-solving ability.

### Protocol and deployment receipts

[Python](gateway_process.py) manages the environment, credentials, processes
and private handoff files. [Java](java/src/main/java/com/xa/mass/llm/check/GatewayProof.java)
opens the loopback HTTPS origin and checks the actual Worker. A shared
deployment can start the origin before the Runtime or Host exists. Once the
expected Worker is ready, the parent supplies the credentials and Worker ID
for one execution. The CLI waits for shutdown and sealed Redis counters
before returning a verdict. Both a successful exit and a complete receipt
for this run are required. Missing evidence or cleanup fails the proof.

| Summary field | Deployment | Independent checks |
| --- | --- | --- |
| `gatewayOnly.messages` | One external Worker in a fresh scope | Zero initial supply, verified WSS route and no Message ID for denied credentials |
| `messages` | One JVM with three Qwen replicas and one Messages replica | Exact fourth Worker, recovery in controlled mode and route still connected after Qwen checks |
| `builtIn.local.native` | Native replica on the Runtime's built-in Host | Zero startup inference, local identity, network state `unknown` and accounting before resize |

The independent `gatewayOnly` [Java workload](java/src/main/java/com/xa/mass/llm/check/NativeMessages.java)
checks JSON, early text on a stream lasting over ten seconds, signed thinking
and split tool input, linked tool results, local and upstream rejection, HTTP
200 followed by premature EOF, cancellation with observed peer close, reuse
of the same Worker and a separate session-header case with a different
upstream response model. Check `sdkLanguage`, `sdk`, `upstreamCalls` and
`usageRows` in each receipt. The independent window has nine origin requests and ten
Usage rows including one local rejection. The same-JVM and built-in checks
each verify one streamed response and its own Worker and Usage row. Java checks the new sequence
numbers and Message IDs after both totals and history settle. The independent and repair
checks each require their own empty baseline.

The top-level `anthropicSdk` field identifies the pinned Python client still
used for shared capacity, model identity and the reference workloads.
There is no additional Python SDK smoke test. The [Release Consumer](#released-host)
runs its own independent Java check. Inspect `modelByWorkerId`, `crossWorker`
and `realConcurrency` separately for real Qwen execution. The controlled
Preview retains its history hash and pause checks.

## Desktop gateway

Run Desktop discovery against two enabled makers sharing one alias. Keep
the first URL constant while switching keys. Then keep the key constant
and change the URL. Check the exact origin credential, model, request
count and independent Usage receipts. Reject raw IDs, Native aliases,
unavailable grants and unsupported models before submission. Change a
target with confirmation and compare historical records. Revoke one key,
restart and verify that only the other key remains active.

In the controlled Windows 19.28495.1.0 check for slice 48 the picker showed
Sonnet 5. The same discovered `claude-sonnet-5` sent to maker `first`
resolved to A on Direct, then A on Gateway with a second key. Changing
the maker to `second` resolved to C on Gateway. Desktop initiated model
discovery and a one-token connection check. Chat and Code displayed
fixture text. A separate streaming fixture returned scripted Read and Edit
requests for one temporary file. It saw the expected read result and edit
reply. The file contained the expected change. Stop closed the upstream
stream and a subsequent turn completed. The first short response finished
before Stop could be confirmed, so the cancellation check used a paced stream.

This was a local client check with a disposable profile, a loopback-only
relay, certificate-checked HTTPS ingress and synthetic credentials. The
streaming relay used fresh fixture credentials for its isolated Runtime.
It establishes neither direct Desktop TLS nor any real model's tool quality.
The packaged dual-Host check is separate. Keep live paid traffic out of CI.

Use [the independent Consumer setup](../README.md#desktop-gateway-and-discovery).
The existing shared-capacity proof calls the SDK model list before inference,
then uses an alias for the first selection and the actual model on the next
turns. A mapped 1 MiB request also has an independent upstream digest.

For isolated Desktop acceptance use a separate profile, synthetic project,
restricted Consumer key, standard Runtime ZIP, independent Host and private
Redis. Leave discovery on and the model list empty. Verify Test connection,
the actual picker label, Chat follow-ups, Stop and reuse, then Code Read,
tool results and Edit. Run public and hidden tests outside the client with
networking disabled. Record the requested alias, resolved ID, actual response
model and unique verified receipts separately. Never infer a model or price
from the picker. The [Windows observation](observations/2026-12-16-desktop.md)
records a label discrepancy.

For a public HTTPS claim, connect Desktop directly to the authorized endpoint
with normal certificate verification. Record any temporary gateway restrictions.
The [4.25 check](#public-deployment-evidence) used the installed Hosts and an
expiring Flash-only credential. The earlier loopback HTTP check established
client behavior only. Neither setup is a standing authorization.

Live checks need their own approved scope and exclusive ledger. Reserve before
forwarding, including connection tests, automatic requests, retries and unknown
outcomes. Keep supplier keys on the Host. Restore the original profile and
verify any touched gateway configuration. Clean only the experiment's resources.
No live Desktop traffic belongs in CI.

## Session routing and Pi

Use `--checks providerAffinity` with the [shared capacity](#shared-capacity) inputs
on a fresh standard Runtime. Host A starts with p1 (models A and B) and p2
(B). Host B joins the same Channel with its own p1 (B). Two Workers per
Provider start with distinct verified coordinates. Hold one model A call to
keep the Channel active, fill the remaining Host A slots without session
headers and then connect Host B to establish a preference there. Check return to B/p1 after a model switch and
four concurrent turns, two of them borrowed. Check actual origin calls,
Worker properties, concurrent first success, Stop, model and caller
isolation, per-Provider peaks and role-scoped headers. End the held call
before reconnecting Host B with a third slot. All three slots must then
serve the original session. Verify the same Task, unique successful receipts,
raw input digests up to the explicit 2 MiB compatibility limit and 413 above it.

After drain, `providerAffinity.usage` reconciles retained Message IDs with
the existing SDK, origin and receipt evidence. Two ordinary clients see only
their own calls. Check administrator totals, alias grouping, Stop, oversize
rejection, no-store and the exact GET route. Keep private markers out of
snapshots. The proof uses no additional inference for these checks.
See the [local observation comparison](observations/2026-12-17-usage/summary.md)
for the fixed-rate windows, capacity limits and measurement caveats.

The SDK control in `gatewayOnly.messages` sends no session headers for JSON,
SSE, system blocks, split tool input, signed thinking history, tool results,
cache usage and an extension over HTTPS and WSS. Check `statelessHistory`
and the separate `nativeSessionForwarded` case. Matching tests enumerate
draw intervals both without preference and after preferred stock runs out.

On `4b05c78f8`, one held A/p1 call left sampled inventory 1/2/2 at A/p1,
A/p2 and B/p1 before each draw. Forty independent SDK requests with no
session headers completed on those Providers 8/18/14 times. All 41
requests had unique verified receipts. The [previous model-only query
order](observations/2026-12-16-coding-session/findings.md) produced
40/0/0 in the same setup. This comparison describes initial placement only.
It establishes no long-term traffic ratio or cache savings.

The manual Pi workload uses **Claude Code as the client and Pi as the source project**.
Use the Linux prerequisites and CLI below. Export
only the pinned public files from an unmodified object database. Install the
locked Vitest version outside the client directory with Linux Node 24 and npm.
Use absolute paths, a private temporary directory and disposable dependencies.
The runner checks the Git archive digest and reads the Vitest version from the lock.

```sh
git -C "$PI" archive --format=tar -o "$WORK/pi.tar" 83b3438d3008f518c2538c871025fd7aaa9369f3 \
  package-lock.json packages/coding-agent/src/core/cache-stats.ts \
  packages/coding-agent/src/core/session-manager.ts packages/coding-agent/src/modes/interactive/interactive-mode.ts \
  packages/coding-agent/src/core/cache-warmer.ts packages/coding-agent/test/cache-stats.test.ts
docker pull node@sha256:da569d43a16b0fb87cfd57abdbf55e8bf7175a19683ebca4328bbddb68061a4c
npm install --ignore-scripts --prefix "$WORK/tools" vitest@4.1.12
python -B acceptance/prepare_challenge.py --output "$WORK/inputs"
python -B acceptance/run_coding_task.py --case claude-code --source-dir "$WORK/inputs" \
  --pi-archive "$WORK/pi.tar" --pi-node-modules "$WORK/tools/node_modules" --output "$WORK/precheck"
```

Offline preparation runs public and independent checks in a networkless
container. Confirm the historical price lookup fails on the original.
For a separately authorized personal Go run only, use a fresh **output**
and append `--live --claude "$CLI" --host-ssh "$LAB" --budget "$LEDGER" --go-balance-off`
after checking subscription, target model, remaining allowance and disabled
balance use. Keep one durable ledger for the entire authorization. An existing
journal seals the session even after an interruption. The observer admits
at most 24 submissions on one CLI session, including a possible correction.
Only the temporary Go Host reads the upstream key. The client has a separate
networkless container, the single socket relay and the public project subset.
The test oracle and modules never enter that container. Remove local disposable
inputs after review. Keep raw evidence private.

## Released coding workload

This reproduction pins [v4.22.0](https://github.com/quiaingmuarua/xa_mass_platform/releases/tag/v4.22.0).
Supply the server-runtime, worker-sdk and llm-worker-host ZIPs and their
three SHA-256 sidecars to one directory. The runner pins the published bytes
and commit, checks the manifests and both JARs, and takes the HTTPS/WSS
fixture from the SDK. Candidate checks elsewhere still require their receipts.
No Preview, Qwen images or checkout build is needed.

Run from `xa-llm/` with Python 3.11+ and a new output directory for each
run. Offline is the default and only verifies and extracts artifacts.

```sh
python -m pip install -r ../distribution/server/requirements-preview.txt -r acceptance/requirements-sdk.txt
python acceptance/run_coding_task.py --release-dir "$RELEASE" \
  --case deepseek-tools --output build/coding/offline
```

For active tests use Linux x86-64 with Java 21, keytool, Nginx, OpenSSL,
Docker and an available private temporary filesystem. Use the official
2.1.346 Linux musl binary from the npm package below. The isolated CLI and
Python tests run in separate networkless containers. The client can reach
only a run-local socket in front of the packaged gateway. Only generated
files enter the project. The test oracle stays outside it.

```sh
docker pull redis:7.4.10
docker pull python@sha256:9ef1a599f863231c3d91e941389bfdc4a2d6070557243d54df1a4e57015b960e
npm install --prefix "$TEMP_TOOLS" --ignore-scripts --force @anthropic-ai/claude-code-linux-x64-musl@2.1.346
CLI="$TEMP_TOOLS/node_modules/@anthropic-ai/claude-code-linux-x64-musl/claude"
python acceptance/run_coding_task.py --release-dir "$RELEASE" --controlled \
  --case deepseek-tools --output build/coding/controlled-tools
python acceptance/run_coding_task.py --release-dir "$RELEASE" --controlled \
  --case claude-code --claude "$CLI" --output build/coding/controlled-code
```

Both controlled runs start the real clients, released binaries, private Redis
and local TLS origin. The tools case streams a forced tool call, pauses its
Worker, sends the tool result to another replica and restores scheduling.
The code case verifies initial failures, Read/Edit results and the final file
against public and independent tests. A failed fix permits one correction with
test status only. The CLI session is confined to disposable storage.

### Live operation

Manual only. Obtain separate consent for real usage. Confirm official DeepSeek
charges and Go coverage with **Use balance off** before choosing live mode.
Go is for the personal coding client only. The supply machine needs Java 21,
Python 3.11+, an existing unprivileged `xa-mass-llm` user and private
`deepseek.key` and `opencode-go.key` files under its
`/etc/xa-mass-llm-worker/credentials/`. SSH uses a known trusted host with
permission to run as that user and forward a loopback port. WSL uses ssh.exe
when available. No provider credentials travel over SSH. A disposable trust
store includes both public roots and the test CA. Account and model checks
use read-only endpoints before registration.

```sh
python acceptance/run_coding_task.py --release-dir "$RELEASE" --host-ssh "$LAB" \
  --live --budget "$RUN_LEDGER" --case deepseek-tools --output build/coding/deepseek
python acceptance/run_coding_task.py --release-dir "$RELEASE" --host-ssh "$LAB" \
  --live --budget "$RUN_LEDGER" --case claude-code --go-balance-off \
  --claude "$CLI" --output build/coding/claude
```

Use one durable private ledger directory for the entire authorized batch, outside
the run outputs and disposable project. Never replace it to retry a failure.
Each case exclusively creates a journal and fsyncs reservations before forwarding
any request. Interrupted or unknown results spend the reservation. The same case
cannot restart against that ledger. Changing directories does not renew authorization.
The runner caps DeepSeek at two submissions of at most 512 output tokens each with
thinking disabled. Go has up to eight including auxiliary requests and correction.
This measures ingress submissions. Provider-internal attempts cannot be counted
here. A rejected model, retry header, repeated message history, unexpected route,
incomplete receipt or cleanup failure prevents a pass.

Inspect `summary.json` for identities, isolation and cleanup, `executions.json`
for each request's worker digest, first delta, first text, usage and terminal,
`coding-task.json` for test outcomes and `budget.json` for reserved capacity.
The Redis witness checks the synthetic marker and temporary credentials. Real
provider keys are checked against the JVM log locally on the supply machine.
Nothing in these runs updates deployed model catalogs.

[DeepSeek receipts](observations/2026-12-14-v4.22.0-coding/deepseek-tools/executions.json)
and [the Claude Code repair](observations/2026-12-14-v4.22.0-coding/claude-code/coding-task.json)
record the isolated 2026-12-14 run. Read the
[Go execution receipts](observations/2026-12-14-v4.22.0-coding/claude-code/executions.json)
separately from the staging observations.

## Public development session

These commands describe the **4.23 Runtime / 4.22 Host** test on the earlier
small fleet. For normal use follow [personal client setup](../README.md#personal-development-session).
This historical runner shares the [public baseline limits](#run-the-public-baseline).
It checks the Runtime commit and ZIP, both Host JARs and the three SSH host
keys. Use an authorized user's private `XA_MASS_API_KEY`. SSH reads are passive,
but the coding runner can pause one direct replica through the Runtime API
and request resume on exit. This requires explicit permission to affect supply.

```bash
fleet=(--runtime-ssh "$RUNTIME_SSH" --host-ssh "$HOST_SSH" --lab-ssh "$LAB_SSH"
  --runtime-zip "$RELEASE/xa-mass-server-runtime-4.23.0.zip"
  --runtime-sha256 "$RUNTIME_SHA256" --runtime-commit "$RELEASE_SHA"
  --host-zip "$OLD_RELEASE/xa-mass-llm-worker-host-4.22.0.zip"
  --direct deepseek-direct --direct opencode-go-direct)
python acceptance/public_baseline.py "${fleet[@]}" --output build/public/qwen
python acceptance/run_coding_task.py --staging "${fleet[@]}" --budget "$PRIVATE_LEDGER" \
  --case deepseek-tools --output build/public/flash
python acceptance/run_coding_task.py --staging "${fleet[@]}" --budget "$PRIVATE_LEDGER" \
  --case claude-code --claude "$CLI" --go-balance-off --output build/public/claude
```

Declare only installed direct sources. The Qwen run never submits an external
request. The two staging coding commands need separate, explicit authorization
and the same durable private ledger. Verify account status, credit and subscription
coverage before sending any traffic. Keep Use balance off. Original limits
were 20 Flash submissions of up to 2048 output tokens (two concurrent for
review) and eight Go submissions for one personal task, including auxiliary
and unknown outcomes. Both authorizations have ended. Use disposable guard
credentials. Keep production keys outside the sandbox. Never restart a case to
regain budget. CI runs deterministic checks only. Inspect `executions.json`
for receipts and `coding-task.json` for the independent verdict.

## Quality and cost

[XA LLM Hourly](../../.github/workflows/xa-llm-hourly.yml) uses the standard Messages
endpoint and the pinned official SDK. Read the Step Summary or download
`xa-llm-hourly-<run-id>-<attempt>` for 30 days. The stable entry is
`summary.json` with schemaVersion 1. Filter by mode, benchmarkVersion, price.version,
callerCommit and expectedDeployment. Deduplicate by utcHour and runId. Skipped
or interrupted batches have a minimal summary and must not be counted as zero cost.
Each run also includes summary.md and, where available, tasks.jsonl, executions.jsonl
and budget.json. Join executions.task to tasks.id within a run. Raw prompts,
expressions, answers, account credentials and unredacted identifiers stay out.

### Run the evaluator

From xa-llm on Linux with Python 3.12+, Docker and the SDK dependencies installed,
prepare the networkless integer-expression sandbox and run the deterministic client.

```sh
docker pull "$(cd acceptance && python -c 'import coding_project; print(coding_project.IMAGE)')"
python acceptance/run_evaluation.py --mode controlled --output build/evaluation/local
```

Adding `--release-dir` to controlled runs all 18 trials through the actual isolated
gateway and a local disposable JVM with a controlled HTTPS origin. Use the same
Linux dependencies as the released coding workload. Supply the official v4.23.0
Runtime and Worker SDK ZIPs plus the v4.22.0 Host ZIP and their matching sidecars.
Only run a real comparison with a new, explicitly approved budget and an authorized
Lab machine. The [December comparison](observations/2026-12-14-evaluation/summary.md)
consumed all 36 requests. Its ledger stays sealed.

```sh
python acceptance/run_evaluation.py --mode experiment --live \
  --release-dir "$ASSETS" --host-ssh "$LAB" --budget-ledger "$PRIVATE_LEDGER" \
  --output build/evaluation/experiment
```

Use a durable ledger file outside the output. Never replace a ledger to resume
or replenish a run. Six cases each use all three conditions, rotating the order
across cases. Only the isolated Host is paused between turns, with resumption on
exit. Compare conditions.same, conditions.cross and conditions.natural separately
from actual second-turn transitions. Each task carries its own tool result and
case ID. All replicas use the same upstream account. Token sharing may extend
beyond one Worker. These samples cannot establish a causal routing benefit.

### Interpret a report

Start with the event, actual UTC slot and `runStatus`. A successful job can
skip a reserved hour. For a completed batch, check `mode` and read
`evidenceStatus` separately from `taskOutcome`. For a `test_failed` task, read
`verification` in `tasks.jsonl` to distinguish an expression rejected by the
sandbox from code that ran and failed a test. Compare the task mix as well as overall scores.
The variable cases rotate with UTC hour parity, so delayed or missing schedules
can change the mix. Hourly alternates histories and awaits each request. Use
the [capacity experiment](capacity/README.md) for concurrent load.

- flash.completion counts independent successes over planned tasks. correctness
  covers adjudicated submissions. coverage, tools, execution and taskOutcome
  distinguish missing work, invalid tools, failed tests and broken streams.
  Two calls read a failure or ledger then submit a bounded integer expression
  or reconciliation. The initial coding fixture must fail. Public and hidden
  cases are checked by the parent. No generated files are mounted into the runner.
- flash.cost includes failed work. Per-success cost divides all known spend by
  verified successes only when usage is complete. Unpriced or missing data and
  zero successes leave the relevant totals null. The
  [fixed price card](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)
  uses peak CNY per million tokens for comparison. Real discounts, time-of-day
  rates and supplier accounting are outside this measurement.
- Use the [final cumulative usage](https://api-docs.deepseek.com/guides/anthropic_api/)
  once. Cache hits divide summed reads by summed input including reads and writes.
  Report observed counts alongside ratios. Nonzero cache writes need a new price
  contract. knownSavingsCny prices observed reads against equivalent uncached input.
- The isolated run checks capabilities, the two Worker identities, Redis witness
  and Runtime verified log records. Hourly uses the [deployment baseline](observations/2026-12-19-v4.28.0-staging/summary.json),
  the [retained external Workers](observations/2026-12-16-v4.24.0-staging/summary.json)
  and a separate [built-in supply snapshot](hourly-builtin-workers.json).
  The 403 accepted identities cover 200 external and 200 built-in Flash replicas
  plus three Qwen replicas. Each list contains SHA-256 Worker IDs in one-based
  replica order. Only Flash is permitted on the built-in replicas, including
  those that also advertise Pro. Hourly cannot inspect live Matching eligibility,
  server logs or provider billing.
- An unknown Worker or wrong model stops the batch. Inspect `bindingError`
  and `unverifiedWorkerIdSha256` in `executions.jsonl`. Reconcile the message
  digest with authorized Usage before attributing a route. A 200 response can
  precede an interrupted stream. Only the final public success event follows
  receipt verification.

### Operating Hourly

Use the main-only GitHub Environment `xa-llm-hourly` with secret
`XA_LLM_HOURLY_KEY` for the operator llmci, supply disabled, only chat assigned.
The staging overlay grants chat.use to admin and operator and explicitly allows
llmci on both Qwen models and Flash only. The existing administrators retain
their prior model access. The workflow has no SSH, vendor or administrator key.

Recheck identity associations on deployment or managed supply changes. Use an
authorized Runtime `workers:preview` for `chat-workers` with a limit above the
expected population (maximum 1,000). The XA LLM workspace samples only 100.
Check all declared replica ordinals, models, Host and Provider properties against
the supply configuration. Reject incomplete, unreadable or duplicate observations.
Check network and scheduling separately in batches of at most 100. Only external
Workers have WebSocket connections. The 2026-12-20 review found 206 connected
external Workers and 200 built-in registrations. Three external Workers serve
other models. Refresh the built-in snapshot from verified declarations and
run `test_evaluation.py` before accepting changes. Keep prior release records intact.

Dispatch on main without inputs for fixtures. Set live=true for a single public
batch. After checking its report, set repository variable `XA_LLM_HOURLY_ENABLED`
to true. The schedule requests minute 37 of each UTC hour. Actual starts can be delayed.
Set it to false to stop scheduled traffic. Revoke the dedicated key on unauthorized
access. A manual live dispatch and a schedule share the same UTC slot.
Serialized runs seal the slot with an artifact before any inference, refuse
reruns and stop on hour rollover. Keep those reservation artifacts intact.
A skipped slot is never backfilled. Each submitted request consumes a reservation,
including unknown outcomes. No automatic retries, failover, agent sessions or
external paid tools. Each hour permits up to eight Flash calls of at most 2048
output tokens and one 32-token probe per Qwen. No Go or Magpie access.

A successful workflow may report model errors, incomplete responses, expensive
tasks or failed tests. Authorization, reservation, association, evidence integrity,
sandbox or reporting failures fail the workflow. Read the individual outcomes.

### Hourly activation on 2026-12-15 (Asia/Shanghai)

The [activation record](observations/2026-12-15-hourly/activation.json) covers
the main-only environment, restricted consumer and unchanged original account
rows. All eight Worker IDs reconnected after the configuration restart. The
[manual batch](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49320083352)
and [first schedule](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/49344829980)
each completed ten streams. An operator verified all twenty associations in the
Runtime log separately. The first scheduled run started at 01:13 local time.
Use the actual UTC slot when aggregating. Do not assume one sample per clock hour.

Both batches completed three of four Flash tasks. The
[scheduled report](observations/2026-12-15-hourly/summary.md) and
[execution records](observations/2026-12-15-hourly/executions.jsonl) distinguish
an expression outside the sandbox grammar from an execution failure.
Neither batch observed a same-Worker follow-up. In the isolated pre-commit
trial based on 394a5e4e3, both forced conditions recorded 640 cache reads
per 3,370 follow-up input tokens. That trial grouped expression rejection and
test failures under `test_failed`. It cannot identify the exact cause of the
three unsuccessful batch-partition submissions. No additional requests were
made to reclassify them.
