# Android Worker Proof

The [device runner](../../.github/scripts/run_android_emulator_worker.py)
defaults to `--suite all`. For `--suite batch-checks` and `--suite messages`
it verifies all four candidate APKs and their SDK provenance, installs only
the Debug App, forwards 18084 and reverses 18082 and 18083, and CI skips the
separate TLS mixed-supply rebuild. Keep every phase within the selected suite,
including recovery. The receipt records the selection and actual applications.
The separate TLS mixed-supply consumer builds its own three lab apps and serves
as the `--suite mixed` real hot-path fallback for non-Android core PRs (no
Debug App APK Assembly needed). See [CI selection](../../TESTING.md#ci-gate)
for how combined changes expand.

Batch Checks consumes the three example files shipped in the candidate Runtime ZIP.
The existing 123-seed Any and restart phases retain their full result, preview,
CSV and credit assertions. An additional `window` phase uses three fixed digest
seeds, a separate scope/configuration and the existing 60-second/10-observation
window definition. It verifies actual window queries, paid finite execution,
raw Results/Item states, business CSV and paired Platform Properties feedback.
`consumption.json.runtimeInputs` records the actual input hashes for each startup;
generated window overrides never modify the extracted example files. Group-name
expansion belongs to the parameterized JVM deployment proof, not Android runtime rebinding.

The Java harness prepares the channel with `POST /api/v1/tasks/rpc` and uses the
`taskId` returned by Server. Triad baseline, outage and recovery each prepare
the same channel when starting their Java process. The terminal phase runs
while Server is absent and relies on its existing evidence.

`:integrations:android-worker-proof` is the Java 21 proof owner for the real
Android Worker emulator lane. It drives both one Debug App and a fixed three-App
Lab topology through their loopback Host APIs and observes only public Runtime
APIs.

```text
Android Worker Proof
  -> Android device Host API
     -> local lifecycle, event list, active DELAY count
  -> Runtime API
     -> Adapter network projection
     -> Kernel scheduling projection
     -> Direct Call
     -> items:call and results:take
```

The module depends on the transport-neutral Delivery JSON contract only. It
does not import Android Worker, Server, Adapter, Kernel, Redis, or their
implementation types. The cross-platform launcher owns ADB, port mapping, Server and App
processes; Java owns workload, observation, assertions, and evidence.

This local Server/Adapter topology and the focused Owner tests are the ordinary
development/CI correctness path, including App and authentication changes. Use
a local gateway with a trusted test CA when exercising that boundary; never
disable TLS or hostname validation. GCP access and public credentials are not
required to complete an ordinary PR. Public provisioning adds no Computer Use
gate; UI changes still follow their affected local interaction proof. The optional
deployment section below applies only to an explicitly requested public-environment acceptance.

## Correctness

The correctness proof uses a clean App identity and Redis scope. It closes one
Worker ID across Prepare, Adapter route, Properties observation, Kernel
serviceability, ten sequential `extension.worker.lab.delay` Task Items,
explicit stop/start, and App process restart. A separate thirty-second DELAY
then establishes an admitted Handler: the local stop HTTP call must return
within five seconds and its STOPPED snapshot must still show that Handler
running. The new run must reconnect and Probe successfully. This observation
budget is not a production latency SLA.

Single-Worker Task Items explicitly use `workerSelector` with
`{"executorName":"workerId","input":"<observed-worker-id>"}`, just like the
Triad's identity-targeted Items. The Group needs no Pool supply; an empty selector
object is not a valid query and must not be sent as an implicit default.

The ten Item identities and `SUCCEEDED` statuses are exact. The ten DELAY Result payloads remain opaque. A separate RPC digest witness
checks the existing Android capability content (MD5/hello) and records only the
message ID and whether the content matched. This lane does not claim throughput, concurrent Handler execution, or
device-matrix compatibility.

Task submissions use a 250 millisecond `items:call` observation window so the
accepted message identity returns well inside the HTTP request timeout. A
`NOT_OBSERVED` response is completed by passively waiting on `results:take`;
received success is retained by the proof client; the Harness never retries an ambiguously timed-out mutation request. A
`FAILED` snapshot is not counted as a successful witness; because late success
may replace failed, bounded observation continues until success or its
deadline.

## Convergence Health

The convergence proof establishes four separate mutations:

1. `extension.worker.lab.fail` returns `platform.worker.command.failed` with Worker diagnostics while the run and
   subsequent Probe remain usable.
2. A ten-second DELAY enters the Handler, then Adapter close-current closes the
   physical route. The same Worker ID reconnects and the accepted Task Item
   eventually has one visible success result.
3. A thirty-second DELAY enters the Handler, then the Android process is
   force-stopped. Network and Scheduling evidence leave their serviceable
   states; one explicit App start restores the same Worker ID and the original
   Task Item eventually has one visible success result.
4. Runtime Server absence exhausts the Client endpoint budget. The Worker stays
   `STOPPED` after Server restart until the device Host explicitly starts it,
   after which route and scheduling evidence converge again.

The local `activeDelayCount` proves only that the Demo Handler was entered. It
is not Adapter connectivity, Kernel state, or schedulability evidence.

## Phase ownership

| Scenario | Phase | External mutation | Baseline | Oracle |
| --- | --- | --- | --- | --- |
| Correctness | `initial` | none | none | 10/10 success and explicit stop/start |
| Correctness | `process-restart` | force-stop/start | `initial` | identity, Route and HOT recovery |
| Convergence | `active` | Adapter close-current | none | FAIL isolation and transparent reconnect |
| Convergence | `process-loss` | force-stop | `active` | Host, Network and Scheduling become unavailable |
| Convergence | `process-loss-recovery` | start App | `process-loss` | original Task and identity recover |
| Convergence | `terminal` | stop Server | `active` | endpoint exhaustion and local STOPPED |
| Convergence | `server-restart` | restart Server, then explicit Host start | `active` | no automatic start and explicit recovery |
| Triad | `baseline` / `outage` / `recovery` | force-stop/start `lab2` | `baseline` | partial outage isolation |
| Connection cooldown | `initial` / `process-restart` | administrator cooldown, force-stop/start Debug App, early release | `initial` | denied restart keeps identity; Any finite execution recovers |

Java phases own Runtime calls, observations, assertions and Evidence. The launcher
performs each ADB or process mutation once after the phase emits its stable
checkpoint marker. A device-local state establishes that a local mutation
happened; Network and Scheduling projections remain independent oracles.

Temporary HTTP connection, read and request-timeout failures from observation
reads may be observed again until the phase deadline. Mutation requests are
issued once and an ambiguous transport failure fails the phase. Invalid JSON,
unexpected HTTP status, invalid state or identity drift fails immediately.
Defaults are 180 seconds for the whole phase and 5 seconds for one request,
with `requestTimeout <= maximumWait`. The launcher uses the packaged `consumer`
profile with DEFAULT Pacer, an explicitly declared `android-demo` Project, the
consumer-owned Group JSON and the existing independent Worker-ID query. A due
RECOVERY recheck remains owned by the Pacer and Score Owner. Connected evidence restores HOT
polarity while preserving a still-current/future coordinate; it does not bypass
the due check. The [Serviceability retry contract](../../kernel_pacer_jvm/doc/dispatch/worker-serviceability-scheduling.md)
owns the recheck delay and Score time rules. The phase budget covers those
transitions, the final DELAY witness (up to 30 seconds), and bounded setup and
observation work. It is not reset for each observation and does not change
production retry timing.
A phase can exit at most one in-progress
request timeout after its maximum wait budget.

The active phase records the accepted DELAY identity, Handler checkpoint and
confirmed close mutation as they occur, so a later timeout retains the evidence
needed to locate the same Item. Success still requires its observed Result,
stable Worker identity, connected Route and HOT scheduling polarity.

## Three-application isolation

The supplementary Triad proof installs `lab1`, `lab2`, and `lab3` as three
different application IDs on the same emulator. They use independent Android
data sandboxes and Host ports while joining the same `android-demo-workers`
Group and WebSocket Adapter.

The Triad baseline closes three distinct worker IDs and one DELAY Item per
application. Each independent `workerId` query uses one known identity as its exact target;
the independently observed `worker.packageName` Property proves the App-to-
Worker relation but is not part of the Item Worker Selector. In the same
Runtime, with the same installed Apps and recorded IDs, the runner force-stops only `lab2`, proves
that `lab1` and `lab3` remain connected, schedulable, and executable, then
restarts `lab2` and requires its original worker ID to return. The Triad does
not repeat endpoint exhaustion, Server restart, or in-flight route-loss claims
owned by the single-Worker proof.

## Batch Checks finite consumer

The suite first runs `AndroidWorkerWindowPoolMain` in its own scope with `window-pool-runtime.yaml` and only the Debug App.
The host explicitly binds `device-window` and its paired digest feedback to the existing Android Group; Project admission is separate. Three fixed digest vectors traverse
raw finite creation/import/approval, the actual window query, complete Results/Item states and raw JSONL export. Runtime projection
observes positive window feedback for the single known Worker. This proves no strict quota, exact execution count, or dynamic
Android Group identity; Server/Boot's A/B/C fixture owns independent Project/Pool scope, Group activation and event-selected feedback proof.

The complete suite also runs `AndroidWorkerBatchChecksMain` initial/restart phases
in an independent test scope with only the Debug App. Host YAML enables Batch
Checks and Any; one seed maps to one existing Android digest Item. No Simulator,
RPC submission or directed Worker query stands in for the finite Pool path.

Java verifies 123 text seeds, duplicate import, one 123-point owner debit, repeated
approval, terminal finite state, all 123 raw Results/Item states, bounded raw input
and business previews, and complete all/matched/unmatched CSV. Three fixed vectors
include Unicode; additional expected digests are computed independently. Raw input
preview remains bounded and is recorded as such. Complete counts come from known
identities and full CSV. Restart reads the retained Task, results, configuration
fingerprint and ledger without replaying mutations. Python owns process/ADB and
external configuration paths. Original correctness/convergence/triad assertions
and deadlines remain. Evidence contains IDs, counts, fingerprints and verdicts,
never complete seeds or result bodies.

## Connection cooldown

The `Correctness` Runtime (`platform-runtime.yaml`) also hosts two bounded
`AndroidWorkerCooldownMain` phases immediately after its `process-restart`
phase on the sole connected Debug App, avoiding an extra Server cold start. Java sets
the known online Worker to a one-day cooldown, independently checks the stopped
App's structured reason/deadline and the Adapter route, and records the control
revision. Python force-stops and starts the same Debug APK without clearing data
or restarting Server. The next phase proves the same identity remains denied,
releases the saved revision early, explicitly starts through the existing device
Host control, and completes one raw finite Task through `any / worker.any`.

Three fixed ASCII/Unicode vectors are checked across saved Item queries, original
Results, terminal Item/Task state and the complete identity-exact JSONL export.
The actual device identity and increased digest execution counter independently
establish the controlled single-Worker relation. No Scenario conversion, RPC or
directed Worker query substitutes for that finite Task. Original Batch Checks
restart assertions and all other phases keep their workloads and timeouts.

This device proof does not wait an hour or claim background wakeup. The App's
clock tests own jitter, single pending checks, manual-stop cancellation and early
release discovery by periodic check. Close-reason delivery is best effort; this
phase cools an idle Worker after prior work completes. Busy Handler behavior and
lost reason recovery retain their SDK/Adapter Owner tests and original boundaries.

## Messages finite consumer

The same suite runs `AndroidWorkerMessagesMain` with the candidate ZIP's two
`examples/messages` inputs, a separate scope, and the existing Debug App. It
enables only Messages and Messaging Pool/query. No JVM Simulator, RPC submission
or directed Worker selection substitutes for this path.

The initial phase creates three ordinary-text messages, repeats import without
new work, independently derives message identities, and proves terminal Items
and a completed Task containing SENT before any interaction. It checks actual
Pool queries, sender Properties, raw Results and the Android read-only acceptance
fingerprints. Open, in-app reply and notification reply phases emit fixed
checkpoints; Python drives actual App/System UI controls by their identities,
without saving the XML hierarchy or passing result bodies to evidence. Java
requires READ/REPLIED for the original message, unchanged unrelated messages, and
continued Task termination. A separate one-message Task makes notification
selection deterministic without assuming the order in which three Items execute.

Stop/start preserves acceptance but drops old Reporter associations. The bulk
phase sends 123 recipients with ANY selection, independently reads every known
Result and Item state, and checks a truncated 100-row business preview plus all
123 raw JSONL identities. Same-scope Server/App restart preserves Server results
and creation time while local acceptance is empty. Proof receipts contain only
identities, counts, hashes and verdicts. These observations prove neither real
SMS delivery, cross-device deduplication nor physical exactly-once execution.

Messages maintains the existing 180-second per-phase / five-second request
budgets. Original Correctness, Convergence, Triad, Window Pool and Batch Checks
phases keep their workloads and deadlines. Local owner/Robolectric tests separately
cover capacity, fixed expiration, concurrent duplicate sends, reporter rejection,
notification permission and stale PendingIntent identities.

## Entrypoints

Reuse an available API 33 development Emulator with no differently signed installations of
the four Demo package IDs. A signature conflict is an installation failure;
remove those test packages explicitly before a new acceptance run. App data is
reset only during initial scenario setup. Fault/recovery phases preserve the
same installed App, client key, Worker, Task and Item identities.

The Java tasks execute one phase because the launcher may need to change an
external process between phases:

```text
./gradlew :integrations:android-worker-proof:runAndroidWorkerCorrectness --args="..."
./gradlew :integrations:android-worker-proof:runAndroidWorkerConvergenceHealth --args="..."
./gradlew :integrations:android-worker-proof:runAndroidWorkerTriadConvergenceHealth --args="..."
```

Stage the Java proof JARs with `:integrations:android-worker-proof:stageProofRuntime`.
The Python launcher runs those existing Java mains directly so each phase is an
owned process on both Windows and Linux. Pass `--android-serial`, `--runtime-archive`, `--sdk-archive`, expected
`--version`, full `--commit`, both `--runtime-sha256`/`--sdk-sha256`, `--apk-root`
and a fresh `--proof-root`. The input APKs must include `apk-provenance.json`
from the independent archive-consumption build. Preflight verifies all hashes
before ADB changes; there is no source-JAR fallback. The Host Python requires the Redis dependency
from `.github/scripts/requirements.txt`.

[`run_android_emulator_worker.py`](../../.github/scripts/run_android_emulator_worker.py)
runs the Android-specific phases described above. In Proof CI they follow the
mixed Java/Android acceptance on the same emulator (see [Verification](#verification)).

Evidence contains identities, states, outcome classes, established mutations,
and relation checks. It excludes Worker Properties, Task payloads, business
Results, screenshots, and video.

## Adding a claim

Before extending this lane:

1. Identify the Primary Owner and keep local mechanism behavior in its Owner
   test.
2. Add Emulator Proof only when the claim requires a physical Android process,
   data sandbox or network fact.
3. Keep API calls, oracle decisions and Evidence in Java.
4. Keep Launcher limited to ADB, port mapping and process mutation.
5. Use local Host state only to establish the mutation, never as Adapter or
   Kernel truth.
6. Update this scenario contract, the Proof Registry and proof-path selection
   when the claim boundary changes.

This lane deliberately does not prove dynamic Properties mutation end to end,
Doze/OEM background policy, a device matrix, Handler throughput or arbitrary
application counts. A future Properties proof must use a real owning surface;
it must not add a test-only Properties control API to the Demo Host.

## Public Runtime deployment acceptance

Use this procedure for an explicitly requested check of the
[static App connection](../../xa-android/worker-demo/README.md#static-connection-and-private-access)
on a selected device against a deployed Runtime. For the scheduled nightly GCP
run with external Java Workers and three Provider Apps, see the
[mixed acceptance workload](../independent-runtime/consumer/README.md#public-runtime-acceptance).

Use the explicitly selected device/package and record the actual App source
commit, SDK version/commit/ZIP, resolved dependencies and APK hash. For GCP, choose
published inputs compatible with that deployment; no fixed SDK version is a
permanent requirement of this witness. Group/event registration, Pool binding
and gateway allowlisting are explicit deployment configuration, not side effects
of App development. Do not copy the CI suite or a Worker Host to GCP.

Build the App with the HTTPS Runtime address and required gateway access, install
it, stop it, provision `worker-access.json` through the narrow stdin/run-as helper,
then start it. No settings UI or Computer Use is required. The public data path
uses normal certificate/hostname validation and no SSH tunnel or ADB reverse.
ADB may install/control the selected device and inspect its loopback Host
evidence, but does not carry Runtime/Adapter traffic or put secrets in arguments.

Keep the deployment baseline small: verify startup/connection and the affected
function. For a finite digest witness, create a Task through the authenticated
API with Any refill and `worker.any`. Fixed ASCII/Unicode inputs must close across
the actual Android Worker, saved Item queries, independently calculated digests,
terminal Item/Task states and complete JSONL. Include same-environment identity
and private-file loading across restart when persistence/restart is in scope.

Existing local SDK/gateway proofs retain their negative TLS, redirect, credential
and revocation assertions. Do not repeat them on GCP by default. If the requested
public acceptance explicitly includes revocation, removing a credential must also
close old gateway connections; reload alone is not an immediate-revocation witness.
The filename and allowed origin are target-independent App access inputs, not
a Worker rename or GCP-specific product/profile.

Record IDs, quantities, hashes, configuration changes, assertion outcomes and
uncovered boundaries, not secrets, full seeds or result bodies. Stop owned test
Apps and restore touched mappings. Retaining deployment bindings or credentials,
revoking temporary access and changing persistent data follow the explicit task's
scope; do not clear a long-lived scope as routine proof cleanup. These instructions
do not assert that a particular deployment passed. Report the actual device/API
and browser coverage when requested; one kind of evidence does not establish
another. Checks outside the requested scope are not additional development gates.

## Verification

```text
./gradlew :integrations:android-worker-proof:test
python .github/scripts/build_android_consumer.py --help
python .github/scripts/run_android_emulator_worker.py --help
```

Every selected `Android Worker Proof` starts on one API 33 x86_64 emulator
with the candidate Runtime and SDK ZIPs. The
[mixed acceptance](../independent-runtime/consumer/README.md#public-runtime-acceptance)
builds the three Lab Apps from the tested commit's `xa-android` source against
the candidate SDK. It exercises Java and Android Workers through lab2's outage
and recovery, using 12 ordinary and 3 restricted seeds on PRs and `main` pushes,
or 900 ordinary and 100 restricted seeds on a complete manual Proof.

A mixed-only run ends here. For [selected demo phases](#android-worker-proof),
the launcher verifies the four APKs from `Android APK Assembly` and installs
the applications needed for that suite. Assembly also runs consumer unit tests
outside the checkout. The launcher starts one bounded Java process per phase
without a Gradle wrapper or shared daemon in its process tree. Before
installing the Apps, the harness disables Android's
cached-app freezer so all three Lab processes remain executable. The harness
checks the live Activity Manager state and uses an orderly reboot only if the
setting requires a boot to take effect. The launcher restores the original
setting and verifies the effective state after stopping its owned
processes and removing only its own ADB mappings and exact test scopes. Physical-device
vendor policy and background execution remain manual proofs.

## Consumer inputs and provenance

[XA Android](../../xa-android/README.md) owns the normal external-consumer entry.
The Android-specific launcher imports its archive preparation and Server command construction.
It does not load `integrations/worker_proof_support/platform-runtime.yaml`.
Server uses ports 18082/18083 and `runtime-websocket`; the APK build explicitly
uses Runtime API 18082. User 1000 authenticates as administrator and prepares
the RPC channel for Project `android-demo` and Group `android-demo-workers`.

`consumption.json` associates the expected commit, both ZIP hashes, actual Server
JAR and four resolved SDK hashes, four APK hashes, independent build provenance,
caller/Project/profile and exact suite scopes. Per-phase JSON and Java `.out`
files are uploaded with Server/filtered device logs for 30 days. Provenance does
not turn local Host state into Network or Scheduling truth.
