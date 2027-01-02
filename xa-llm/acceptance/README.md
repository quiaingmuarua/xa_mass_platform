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
| Can an operator establish and maintain service? | [Operator Journey](#operator-journey) and the [operator walkthrough](../deployment/README.md#first-day-and-continuing-operations). |
| Does the workspace work? | [Local preview](../../frontend/README.md#xa-llm-workspace) for navigation, permissions and layout. [Browser checks](#browser-checks) for deployed data and turns. |
| Does a coding client complete real work? | Use the relevant client and independently test its change. [Claude Code working on Pi](#session-routing-and-pi) tests Claude Code. The Pi client configuration in the guide is a separate integration example. |
| Does Desktop accept the route? | [Native Desktop](#desktop-gateway) for discovery, picker labels, credentials, direct TLS and application behavior. SDK and CLI success cannot establish these. |
| Did the deployment work? | [Dated records](#public-deployment-evidence) for the exact Runtime, Hosts and tested scope. Use [Hourly](#quality-and-cost) for scheduled task outcomes and usage. |

[Member calls](member_calls.py) provides the public Messages JSON and SSE requests used
by the [installed HTTPS proof](deployment_calls.py) and the target Runtime ZIP.
[Operator Journey](operator_journey/evidence.py) shares the caller, channel
and completion verdict. The CI fixture additionally checks the controlled
upstream, token reports, spend and visibility. Keep those assertions here.
The target launcher supplies approved parameters and reconciles committed
calls across interruptions. No browser, simulator or source checkout is required.

Install the selected runner's dependencies only when needed. The general set is
`xa-llm/acceptance/requirements.txt`. SDK proofs disable automatic retries.
Check `anthropicSdk`, original artifact identities, independent Worker
properties and the transient Redis positive control where applicable.
Proof CI uses controlled or local origins. Live inference requires authorization
for that run, including auxiliary calls. No historical budget is reusable.

The standard Runtime fixture reserves the HTTP and Adapter ports while
Redis and PostgreSQL start, then releases both immediately before launching
Java. On early exit the proof reports the exit code and the last recognized
exception class. Raw Runtime logs stay in the private test directory.

## Seedance video

[video_proof.py](video_proof.py) uses the real Ark Python client and the
normal ZIP, private PostgreSQL 17, Redis, TLS ingress and managed built-in
Workers. The isolated TLS fixture shares the [Provider Simulator video engine](../provider-simulator/README.md#seedance-video) with the local SDK console. Install [SDK dependencies](requirements-sdk.txt), [Ark](requirements-video.txt)
and the [Preview dependencies](../../distribution/server/requirements-preview.txt).
Run from the repository root on the same Linux fixture as the managed Host checks.

```bash
sudo unshare -n -- env PATH="$PATH" JAVA_HOME="$JAVA_HOME" \
  python -B xa-llm/acceptance/video_proof.py --runtime-zip "$ZIP"
```

Supply `--browser` with [Playwright](requirements-browser.txt) and its Chromium
to exercise member discovery, SDK examples, account-scoped navigation and
owner-only media. The isolated proof includes disconnects after acceptance,
terminal deletion, queued cancellation on a simulated official endpoint,
wrong-Key rejection, stopped and disabled supply, throttled lookups, incomplete
batches, unrelated task identities, revocation and restart. The CheAPI
fixture verifies the mapped upstream model through the catalog and checks
native parameters, omitted nulls, image roles, mixed references and tail
frame URLs. It checks 480p draft eligibility by upstream mapping, rejects
unsupported drafts before dispatch and reads back confirmed draft status
after restart. It rejects upstream list or deletion attempts, verifies
original-account lookups and confirms
that the wallet and Key spend remain unchanged in observation mode.
A separate paid fixture checks disabled grants, runtime group activation,
the guide quote and a real SDK order. It retries the same request, changes
the multiplier, disables generation, restarts during a hold and checks the
original tariff, Key limit, released hold, committed debit, posting day and
wallet receipt. With `--browser`, the member reads the settled video during a
pause. The administrator reopens the group and drills into that same task's
debit by posting date and source in Console. A disconnected request must remain held through an owner
recheck and an audited, idempotent waiver. No live credentials are required.
The standard Ark channel
receives a near-8-MiB synthetic Base64 field to check private delivery and rejects a larger one before the provider. This checks
the encoded request size, not the supplier's image decoder. It never needs
external credentials.

For the Responses route the fixture ends a valid completed event with the
optional Ark transport trailer. Require one consumer completion, no trailer,
no stream error and a matching receipt. HTTP 200 alone is insufficient.

The ordinary isolated fixture resolves `ark.cn-beijing.volces.com` to the
local TLS supplier inside a network namespace without external routes.
One channel follows the [Ark text API examples](https://console.volcengine.com/ark/region:cn-beijing/docs/choose-api)
and [video API examples](https://console.volcengine.com/ark/region:cn-beijing/docs/video-generation-tutorial).
All upstream credentials are generated for the test.

| Upstream path | Only accepted credential | Model mapping |
| --- | --- | --- |
| `/api/compatible/v1/messages` | Text account in `x-api-key` | `lab-text` → `native-m` |
| `/api/v3/responses` | Same text account in `Authorization: Bearer` | `lab-text` → `native-r` |
| `/api/v3/contents/generations/tasks` | Original video account in `Authorization: Bearer` | Includes `lab-video` → `doubao-seedance-2-5-260628` |

Reject duplicate or mixed authentication headers. Compare the observed
text requests with both Usage receipts for the same personal Key and
Worker while video is paused. Check text prices separately from video
quotes. After restart, verify video lookup and deletion against the original
accounts. The same path on a relay cannot cancel queued tasks. Video
operations must leave the two text rows and zero observation-mode debit
unchanged. This tests routing with synthetic models and grants. Live and
scale modes retain their own topology.

For a separate controlled study add `--scale 100 --accounts 1 --stock 112
--submitters 2 --rate 4` or `--scale 1000 --accounts 10 --stock 112
--submitters 4 --rate 16`. The script creates 100 chat replicas, one video
account with two replicas, and one replica for each additional account.
The stock option configures shared refill. A separate video target covers
the video replicas. At less than 32 shared candidates the balance is set as
a text target. All generation calls reach an isolated synthetic HTTPS server.
Add `--scale-mode free` or `--scale-mode paid` to hold all topology and
submission settings fixed while comparing a zero video multiplier with full
reservation and settlement. Both modes use the same isolated opening points,
free Messages and the same group concurrency. They verify Key and wallet
occupancy before and after all terminal receipts. The default `observe` retains
the original observation-only workload. These options cannot select a live origin.

The 2026-12-29 local study used a 5-second item lifetime. At 16 scheduled
creates/s, four submitters and two video replicas, 80/100 were dispatched with
32 shared slots, 81/100 with 1 shared plus 31 text slots, and 98/100 with 112
shared slots. Rejections never reached the origin. Reducing contention with
112 shared slots, 4 scheduled creates/s and two submitters gave 100/100
videos, 83 completed chats and 14 list reads covering 252 IDs. With 10
accounts, 112 shared slots, 16 scheduled creates/s and four submitters,
1,000/1,000 completed, 171 chats succeeded and 203 list reads covered
3,428 IDs. With the shared simulator at the latter settings, the repeat
completed 1,000 videos alongside 174 successful chats. The 206 list reads
covered 3,475 IDs with no single reads. The synthetic backlog drained in
8.59 seconds after completion was enabled. `observedTableUpdates` samples
asynchronous PostgreSQL statistics, which can lag committed writes.
Completion is checked against actual task rows and token totals.

This was a local mixed-supply check, with no claim about
production throughput or isolation. The account counts, concurrency and
offered rates differ across those runs.

Real supply is a separate manual operation. Never use a CI secret or enable
live mode in CI. With explicit approval for that provider, set only its
environment variable, use the verified ZIP and supply a new private
`--evidence` directory. The local harness requires PostgreSQL 17, Redis,
Nginx and loopback listener access. Omit `unshare -n` for the authorized
live caller. Use `--live-ark` with `ARK_API_KEY` for one 4-second 480p Fast
generation, or `--live-krill fast` with `KRILL_API_KEY` for one 5-second Fast
generation. For the CheAPI main site, install PyAV (`av`) for local media
inspection and use `--live-cheapi` with `CHE_API_KEY`. This opt-in command
submits one paid Fast task through `https://cheapi.cc/doubao/api/v3` for a
silent four-second 480p clip. It verifies the returned fields and decodes
the actual file to check resolution, frame duration and absence of audio.
Reconcile the original precharge and any usage adjustment in the supplier
log. Stop on an uncertain submission. Do not switch accounts or resubmit.

`--live-krill multimodal` uses Pillow to produce synthetic frames
and creates three separate tasks with restart. The optional `--public-dns`
uses public DNS over HTTPS for the approved test and download hostnames when
the local resolver returns synthetic addresses. Hostnames and TLS checks
stay enabled. A local receipt contains status, opaque gateway ID, token
counts and download digest. Consult it before any new operation. No supplier
or customer key, input, signed URL or generated file is published in CI.

## Streaming capacity

[Local experiments](capacity/README.md) use release binaries for capacity and source builds
for scaling. The [mixed delivery Nightly](capacity/README.md#mixed-delivery-nightly) measures main.
[Proof CI](../../TESTING.md#ci-gate) runs deterministic tooling checks only.

## Member access

The [repair client](#consumer-repair) starts as an ordinary [member](member_proof.py)
created through the packaged API. Check the assigned chat Project, effective consumer permissions, denial of further delegation and denial of global Usage. The member then
creates the personal keys used for the task. The Server owns the wider
[role and directory tests](../../server_jvm/src/test/java/com/xa/mass/server/user/LlmMemberDirectoryTest.java).
The [earlier observations](observations/2026-12-17-members/summary.md) describe the deployment tested then.

## Operator Journey

The browser journey remains a release check. The separate
[upgrade proof](../../distribution/server/README.md#forward-upgrade-proof)
uses the previous Runtime and Host ZIPs with the real TLS entry. It seeds a
charged personal Key, a revoked one and a customer relationship. After upgrade
the launcher uses an observation-only member and checks committed public Messages
JSON and SSE receipts. The harness independently counts upstream deliveries.
A public Hourly or browser run is unnecessary for target-side acceptance.

Chromium adds a second subscription to the same installed reference while
the first account has an outstanding SDK stream. Only create and enable
may change supply. Check the first account's active execution, unchanged
Worker IDs, final receipt and supplier debit as well as the new capacity.

The browser opens **高级角色** to create a delegated issuer. Restricted
observers can also be created through the role API. Exercise
customer approval with a separate agent login. The Usage proof additionally
checks the service account trace under a Project-only administrator and the
independence of the account roster from the monthly report.

The [user group walkthrough](user-groups-walkthrough.md) records the isolated
operator and member experience, including key-specific channels, dynamic
model registration, enrollment, withdrawal and restart.

[XA LLM Operator Journey](../../.github/workflows/xa-llm-operator-nightly.yml)
runs on main at 05:30 Asia/Shanghai and by manual dispatch. Its single
Linux job builds the standard Runtime ZIP from the checked-out SHA.
It installs the packaged Console and XA LLM UI with one private bootstrap
administrator and an empty dynamic model library. No model definitions,
business users, accounts, groups or personal keys are seeded. A platform
administrator provisions an agent in Console and grants an offer in XA LLM.
A customer submits a code, the agent approves it in a separate browser and
the original browser activates and consumes. Check the agent's first
completed order against the independent simulation and both Usage views.
A second agent receives an ungrouped customer. Cross-agent reads and
delegated attribution must fail before and after the same restart.
Use [the walkthrough](../deployment/README.md#first-day-and-continuing-operations)
to repeat the operating steps.

### Reproduce on Linux

Use a disposable Ubuntu runner with Java 21, the repository Node and
pnpm toolchain, Python 3.13 and permission to create network namespaces.
Run from the repository root. Browser and build dependencies are
downloaded before isolation. Use a fresh output directory for every run.

```sh
sudo apt-get install -y nginx openssl redis-server iproute2 fonts-noto-cjk
python -m pip install -r xa-llm/acceptance/requirements.txt
export PLAYWRIGHT_BROWSERS_PATH="$PWD/build/journey-chromium"
python -m playwright install --with-deps --only-shell chromium
version=$(python distribution/release_metadata.py)
./gradlew :distribution:server:distZip "-PxaMassVersion=$version"
export RUNTIME_ZIP="$PWD/distribution/server/build/distributions/xa-mass-server-runtime-$version.zip"
sudo unshare -n -- env PATH="$PATH" JAVA_HOME="$JAVA_HOME" \
  PLAYWRIGHT_BROWSERS_PATH="$PLAYWRIGHT_BROWSERS_PATH" \
  python -B -u xa-llm/acceptance/run_operator_journey.py \
  --runtime-zip "$RUNTIME_ZIP" --expected-commit "$(git rev-parse HEAD)" \
  --expected-version "$version" --output build/operator-journey
```

To test an existing trusted ZIP, supply its expected version and commit.
Local SHA-256 measurements identify the inputs. They do not establish
release provenance. Run the fast contracts separately with
`(cd xa-llm/acceptance && python -B -m unittest test_operator_journey test_operator_lab)`.

For interactive frontend development against a live isolated Runtime (non-proof,
serving a locally rebuilt `frontend/dist` without restarting Runtime), see
[xa-llm/web/README.md](../web/README.md) and `xa-llm/acceptance/run_operator_lab.py`.

### Read the evidence

- The [runner](run_operator_journey.py) uses one private network,
  one real Redis and a loopback-only simulator. A temporary TLS origin
  serves Messages on the base path and the exact `?beta=true` variant used by
  Claude Code. The recurring journey uses the packaged UI and SDK. A separate
  CLI run is necessary to verify a copied shell configuration with Claude Code.
  Pro A uses a two-second local file policy and a
  one-second atomic publisher. Advancing simulator time only affects
  the synthetic subscription. No official quota or Magpie access is enabled.
- The browser switches applications and uses separate admin, delegated issuer,
  agent and applicant contexts. Browser-only onboarding starts at **模型服务**.
  The channel form registers both models. Verify the disabled account explicitly.
  The administrator creates the group, cancels joining, then returns to grant
  access to their own account. The guide must find their first SDK delivery
  in personal history by Key, model, requested channel and native entry.
  After the group gains another maker, extend this Key once in Chromium.
  Prove the original SDK credential still works for both makers, the original
  receipt remains available and the Key's limits and secret revision agree.
  The member selects a model before issuing the personal Key. Keep that choice
  through the first turn without reselecting it. A fresh login after restart
  selects the existing Key explicitly. Chromium
  passively observes the Playground response to associate its native
  message ID with the Runtime ID. The first upstream verification is
  charged separately from consumer traffic.
- The [browser Agent task](operator_journey/agent_task.py) adds a controlled
  origin to the existing gateway. A member issues a Key from the Claude
  Code guide, explicitly brings it to Playground, then reuses it through
  Codex. The browser checks both native paths without selecting a protocol
  in Playground. A valid but mismatched Bearer after reload must be denied
  before upstream work. Chromium receives a random table,
  runs a schema lookup, two parallel sums and a dependent query. Only the
  requested results go to the origin. It checks the call IDs, sums, maximum
  row and follow-up context. Compare the five distinct Agent deliveries
  per protocol against Worker identity, member history and Token counts.
  After clearing the dataset, one more Messages request in that session
  must retain the answer but omit all tool IDs and the private row marker.
  These requests have their own `operator.browserAgent` evidence. Keep them
  separate from the primary simulator's execution and charge counts.
- The internal [management client](operator_journey/client.py) uses explicit
  identities for later API work. Two channels offer Flash. Only the current
  group may select its channel. Verify personal-key isolation, rotation,
  stopped supply, operator holds, soft protection and no cross-channel
  replay. The five controlled faults cover invalid credentials, rate
  limiting, HTTP 503 on either side of charging and truncated SSE.
- During protection hold concurrent SDK streams open and compare the
  installed in-flight count and supplier calls. Pro A changes through
  8, 4, 2, 0 and 8 while Pro B retains 4. The in-flight calls finish.
  Compare records by ID, including each charge. Fail if a denied request
  reaches the supplier or a failed response appears as delivered.
- Stop and restart the same Runtime with the original data. Check stored
  definitions, accounts, group assignments, user roles and effective
  keys, then exercise old keys again. Compare Usage within each process
  lifetime. Confirm revocation, suspension and continued access separately.

Read `summary.md` first. `summary.json` includes artifact identities,
stage failures and observed counts. `stages.json` separates failures from
blocked and unrun steps. `reconciliation.json` contains synthetic route
names and hashed request, key and Worker identifiers. Only selected UI
regions are saved. Do not publish logs, browser traces, credentials or
deployment directories. The workflow retains the report for 14 days.
Keep the original failure when rerunning. UI blockers require an explicit
product decision before changing production behavior.

## Personal consumption

Use a fresh scoped Redis, standard Runtime ZIP, its rendered HTTPS gateway,
the matching Host JAR and controlled Messages origins. Enable the
[personal mode overlay](../deployment/README.md#personal-consumption).
Keep actual model A on both channels, B on the first and C on the second.
Use different origin keys and spellings with identical Host-local channel
and instance IDs across a managed built-in Host and a Provider-authenticated
remote Host. Use one user group granting both channels. Issue two keys with distinct
channel choices for the same maker. Exercise a group restricted to A on the
second channel. The displaced key must lose its old route and cannot regain
it on reassignment until explicitly configured by its owner. Verify stale
revisions are rejected and delegated creation cannot assign another group.

Check that the platform login alone cannot call or discover models. Personal
tokens cannot list keys. Exercise both discovery and the SDK with Bearer only.
Before connecting the second Host, A on the second key times out while B is
denied before submission. Check zero origin requests. Approve and connect the
remote Host. Verify the exact origin credential and body model for each route.
Hold the only slot on one channel, leave the other idle and require a binding
timeout with no extra origin request. Withdraw remote approval on a live route
and check no additional delivery. Clear and restore membership, explicitly reselect the channel, then restart and verify the retained token. Use Playground SSE and its Message ID
to compare the selected definition, applied revision, receipt and terminal
delivery. Keep credentials, headers and raw bodies out of proof records.

### Provider onboarding in the browser

For a managed Host with [private access](../deployment/README.md#managed-upstream-access),
use the empty workspace and the product UI. Create a **由 Host 指定地址**
channel with **免认证**. Supply its loopback URL when adding the first
account. Add the second while the first remains disabled. Check that
the second account reuses the exact URL and requests no secret. Verify
one, enable it, grant a group and finish a Playground turn. Search the
destination and the upstream model in Provider management. Use the
Message ID to locate the account from the trace. Check both a valid
stream and a truncated stream with visible text.

Repeat with a restricted test key and a real Magpie process serving
synthetic models in a private container network. Verify the preview
URLs agree with the final origin and that repeated discovery offers
the existing assignment. Keep an independent record of obstacles
encountered using only the product, its published instructions and
the visible execution evidence. Review source after closing the walk.

Use an isolated standard Runtime with personal mode and an empty managed
Host. Register two test IDs. Prepare a controlled HTTPS Messages
origin with distinct synthetic credentials. Use the production workspace
to create the maker, actual models, channel, local reference and disabled
account. Confirm zero upstream submissions before the explicit check.
Verify, enable and review the exact subset. Create a group, assign it to
the current administrator and issue a name-only key. Select a model offered by the account. Check the streamed reply and
the Usage receipt for that Message ID.

Add another account to the installed service with the other exclusive model.
The only writes for adding and enabling it should be instance creation and
enablement. Confirm the second credential at the origin with the SDK. Add
another channel for that model and move the member to a group limited to
that model on the new channel. Reuse the original key without replaying history.
Check both origins and hold the selected route busy to rule out fallback.
Never use a live subscription for this check.

In the local preview use the Go preset to check stable model ID reuse,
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
clean the isolated scope. These local checks supplement the Chat Provider CI lane.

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

The [built-in Host tests](../chat-api/src/test/java/com/xa/mass/worker/javase/ManagedSupplyTest.java)
cover supply declarations and channel mapping. The [mixed Nightly](capacity/README.md#mixed-delivery-nightly)
exercises sustained delivery on both local and remote slots.

## Qualified channel cutover

Use a private Linux network namespace with no routes, unpackable local
Runtime ZIP, standalone Java 21 Host JAR, local Redis, Nginx, iproute2,
OpenSSL, the SDK environment and Chromium. From the repository root run

```sh
unshare --net -- python -B xa-llm/acceptance/qualified_channels.py \
  --runtime-zip "$RUNTIME_ZIP" --host-jar "$HOST_JAR" \
  --prior-runtime-zip "$OLD_ZIP" --prior-host-jar "$OLD_HOST" --browser --capacity
```

Use an archived 4.29.0 ZIP and Host JAR for the old deployment.
The fixture retains the scheduling scope across the original Basic
deployment, current personal-key deployment and binary rollback. Reject
the platform login on client discovery and inference. Approve a real
review through the packaged workbench and verify group changes. It runs the converter
and Host CLI before starting both candidates. Each TLS destination checks
its own synthetic credential and precise upstream name. Assert zero new
origin requests for missing and withdrawn approvals, including immediate
reapproval, and while two streaming calls occupy the entire direct account.
Observe reconnect scheduling holds separately from open sockets. Check
actual channel and Worker against Usage. Test both Managers after draining
one Host, then confirm retired IDs and the original Basic registrations.
The browser flag exercises the packaged remote capacity editor. The
capacity flag checks 200 and 1,000 built-in installations with 50 remote
replicas. Those counts measure installation, not inference throughput.
Keep the old dual-Host management and conflict checks for compatibility.

## Remote instance management

Use the Linux [Operator Journey prerequisites](#reproduce-on-linux) and the
matching standalone JAR from `:scenarios:chat-jvm:worker-host:jar`. Run
the [two-Host check](remote_hosts.py) locally from the repository root.

```sh
python -B -u xa-llm/acceptance/remote_hosts.py --browser \
  --runtime-zip "$RUNTIME_ZIP" \
  --host-jar xa-llm/worker-host/build/libs/llm-worker.jar
```

Add `--hundred` to exercise the packaged [capacity overlay](../deployment/README.md#high-concurrency)
and ingress fragment. Host A starts with 96 + 4 inference Workers and its
Manager under one supply identity. Host B adds four and a second Manager.
The check requires the configured 2,048 session limit, an unchanged candidate
declaration and a successful read over the Manager while all 100 slots
are connected. This connection check alone does not measure throughput.

By default the isolated Runtime uses two supply users, two Manager Workers, three
instances, sixteen inference slots and a local simulator. The test checks
target and process identity, allowed fields, disabled-only editing, repeated
operations, independent capacity and restart. After reconnect it waits
separately for scheduling eligibility. The browser option opens two contexts.
One removes Pro and saves. The other receives a conflict, rereads the Host
and changes only capacity. Inspect the actual file for Flash alone and a
still-disabled account. Management operations must cause no inference.
Repeating a completed operation checks idempotency only. It does not prove
that a transport failure was retried.

For a separate interactive exercise, replace `--browser` with `--keep` and
a new private directory. It contains temporary credentials. Stop the lab
by creating an empty `finish` file there, wait for cleanup and remove the
private directory. During two active Pro streams, stop the serving instance,
check idle slots withdraw first and verify both terminal receipts. Stop the
remaining instance and read the Host through its Manager. Keep the other
Host serving. Re-enable the accounts explicitly and verify a Playground
turn by Message ID.

Check concurrent output separately. Use 1,000 Built-in slots in a fresh
scope. Ramp distinct HTTPS clients over six seconds with a controlled
loopback origin emitting 40 text deltas at 250 ms intervals. Hold the
sixth delta until 7.6 s after the start of the ramp, then send an additional
2,048 text bytes in that delta on every stream. Pause reading after first
text for six seconds on every fiftieth client. Compare the default aggregate
queue with the high-concurrency overlay at equal session limits. Record
peak queued and per-stream bytes, overflows, missing deltas, terminal events,
verified receipts and repeated upstream requests. A short pause can be
absorbed by socket buffers. It does not establish sustained slow-client
capacity.

For cost review hold inference slot count, JAR and JVM settings constant.
Compare management off and on for a single instance and for several small
instances. Record the sampling window, resident memory, descriptors and
platform threads. Each enabled instance owns an SDK scheduler. Its streaming Manager runs
starts on virtual threads with at most four running concurrently. The additional Manager
Worker owns separate resources. Do not extrapolate an idle sample or the
replica validation limit into a supported instance count.

## Model identity

In the repair fixture both approved channels offer the same actual model.
Each channel uses its own outbound name. Compare the request at the
authenticated origin with the actual model and Usage mapping.
When X is full and Y is ready, an X continuation must have zero upstream calls.
The [Java verdict](java/src/main/java/com/xa/mass/llm/check/RepairTask.java)
requires the submitted Message ID and at least five seconds in Runtime.
Accept HTTP 504 with `timeout/binding` or HTTP 502 with
`execution_error/execution` according to which deadline finished first.
Neither permits a Worker, upstream status, verified receipt, delivered
terminal or failed write. An early rejection cannot satisfy this check.

## Inference Task rotation

The [rotation control](rotation_proof.py) exercises real maintenance ticks for
the [rotation policy](../deployment/README.md#inference-task-rotation).
Run it separately with the same candidate inputs as the consumer repair.

```sh
python xa-llm/acceptance/rotation_proof.py --runtime-zip "$RUNTIME_ZIP" --candidate "$CANDIDATE" \
  --candidate-host "$HOST_DIR" --gateway-fixture "$GATEWAY_DIR"
```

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

The [Release Consumer](#released-host) runs [two independent candidate JVMs](shared_capacity.py)
against a fresh standard Runtime. Check `sharedCapacity` in `standalone.json`.
Each origin accepts only its own secret. The controlled streams hold their first visible
prefix until released or disconnected. Compare `modelsByWorkerId`, `turns`,
`peakByProvider`, `afterRestart` and `afterReplacement`. Restart the unchanged
second instance and require its original Worker ID. Replace it with a new
instance supplying A and C while the origin still accepts B. Check a distinct
Worker, unchanged RPC channel and zero delivery of B after replacement.
A closed stream is corroborated at the origin. The narrow
wait is an observation of competition, with no optimal-allocation requirement.

## Single-replica recovery

The repair task closes an occupied stream on the first Host, verifies that
the origin saw a disconnect, waits for the seat to return and requires the
same Provider on the next turn. The Release Consumer separately closes the
real 1.7B stream and checks fresh inference on the sole eligible Worker.
Inspect `executionRecovery.stop`. A client close alone says nothing about
upstream finality. The [Handler tests](../worker-host/src/test/java/com/xa/mass/worker/javase/ChatStreamingHandlerTest.java)
cover no replay and cancellation isolation.

## Provider HTTP connections

The Host contacts a loopback HTTP endpoint per inference. Its [Handler tests](../worker-host/src/test/java/com/xa/mass/worker/javase/ChatStreamingHandlerTest.java)
check separate connections against a keep-alive server, count requests after a lost response,
and cancel one call while a second replica on the same client finishes. These tests cover
connection identity and absence of replay. The real Provider's prompt counter only measures work.

The dual-model run and Chat Release Consumer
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

Run the real dual-Provider workload against an extracted verified Preview.
The runner owns separate disposable Providers and Redis for each run. Use the images from the
Compose build above for the real run.

```shell
python xa-llm/acceptance/run_provider_proof.py --root <preview-root> --provider-image xa-mass/chat-provider:qwen3-0.6b --secondary-provider-image xa-mass/chat-provider:qwen3-1.7b --output xa-llm/build/reference
```

The real run records cold start, warmed idle memory, stream timing, exact-model inference, observed
overlap on the shared Provider, and the effect of stopping that Provider while the Workers remain
connected. Read `summary.json` for the measured terminal states and whether overlap was observed.
The default execution lease is five seconds. The consumer repair and independent native Messages checks use 60 seconds for chat-workers.

### Standalone candidate

[Build the Host](../README.md#run-both-real-models-locally) from the selected Worker SDK.
The standard Runtime and both repair Hosts use the same candidate inputs.
For a combined Product Coexistence run or manual Proof, Preview supplies
the verified Host JAR, example and SDK gateway fixture. The consuming job
checks the original producer attempts, commit and digests. A failed Preview
cannot fall back to another build.

### Connection liveness

[Java Worker](../../transport/java-worker/README.md#verification) tests the
Ping timeout, per-connection isolation and recovery without a second Prepare.
[Runtime Boundary](../../doc/testing/proof-registry.md#runtime_boundary)
checks idle dispatch. The installed two-model run additionally requires the
original routes after 65 seconds idle. PRs do not measure the time for
Nginx to detect silent directional loss.

## Public deployment evidence

Read each record against its own commit and topology. A later pass does not
clear earlier pending cases or establish a new deployment of main.

The [2026-12-25 first PostgreSQL deployment](observations/2026-12-25-v5.0.0-pg-staging/summary.json)
retained the Redis scope and 403 Hourly identities. The two upgraded Hosts
matched the Runtime on all 206 remote replicas. One Native 0.6B and one
browser Playground 1.7B Qwen session completed on the same temporary key.
The Runtime confirmed both terminal writes. The independent browser stream
listener stalled, so only the Native client supplied a separate frame count.
The signed-in browser opened the original Playground history detail. Both
unpriced calls survived revocation and a restricted restart. No extra inference
was issued for the restart or the Hourly baseline update.

The [2026-12-23 personal consumption change](observations/2026-12-23-v4.29.0-personal-staging/summary.json)
kept the v4.29.0 Runtime and shared scope, moved LLM to a separate channel and
upgraded both remote Hosts to v4.29.0 Provider authentication. The two Host
inventories matched 206 connected Workers. Another 203 built-in Workers kept
their identities. The 206 previous remote identities were in recovery and
excluded from the active count. The other two standing groups had 1,000 and
200 active Workers. A temporary key completed a native Qwen 0.6B stream and a
Playground API Qwen 1.7B stream. Both had a verified receipt and client terminal.
Revocation blocked subsequent discovery. Paid upstreams and immediate follow-ups
were outside this check. The configuration recovery point is separate from the
earlier release backup.

The [2026-12-23 v4.29.0 cutover](observations/2026-12-23-v4.29.0-staging/summary.json)
retained 13 platform accounts and project grants, two v4.24 Basic Hosts
with 206 connected Workers and 200 managed built-in Workers. The authenticated
Manager view remained disabled. Personal consumption stayed off. The
[standing fleet canary](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51158325324)
verified 300 RPC results and 1,000 raw Batch Checks results.

Five of six self-hosted Qwen submissions produced verified receipts. The
immediate 1.7B follow-up timed out before binding. A later sample showed
only DeepSeek in all 256 ready positions. The [last pre-upgrade Hourly](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51149280543)
also recorded a 1.7B binding timeout. A separate session waited 65 seconds
between turns and reused its Provider. This leaves immediate follow-up
reliability unresolved. The 300 KiB SDK request and the browser's Playground
call both completed. The browser matched the latter to Usage and tracing.

The [release proof](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51149361062)
passed all 18 jobs after a consumer-only rerun with original producer assets.
The record retains the interrupted reference stream and the earlier
[visibility assertion correction](https://github.com/quiaingmuarua/xa_mass_platform/pull/335).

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

The [consumer repair](#consumer-repair) uses the standard Runtime ZIP's
packaged inputs, Nginx renderer and an isolated user directory. Verify zero
initial Chat Workers and the existing business catalogs before registering
the two remote Hosts. The [independent application command](../README.md#run-both-real-models-locally)
uses the same packaged Runtime for a real two-model run.

## Released Host

The manual Chat Release Consumer downloads the Host ZIP and sidecar from
`xa-mass-llm-worker-host-<producer-attempt>` and the same internal CLI ZIP
exercised by Chat Provider from `xa-llm-check-<producer-attempt>`.
[Standalone consumption](consume_release.py) takes the ZIP as `--gateway-cli`
and checks `--gateway-cli-sha256` against the producer output before extraction.
The fresh runner checks the archived example, starts the extracted JAR in a
clean directory and runs the Java Messages and shared capacity checks against
the selected Runtime. Neither reference image may be present yet.
Check `standalone.json` for personal key discovery, denied platform inference,
the offline check, source coordinates, restart and replacement, tool exchange
and original versus reported model names. The ten independent Usage rows
cover the Messages workload. A separate login-key request must produce one
403 rejection with no submission and no additional upstream call. CI uses controlled
origins for qualified model names. A separately authorized live call must track
the actual upstream, attempt budget, reported model, execution headers and cleanup.
Never infer vendor billing or cancellation from the client connection.

Only then does the fresh runner load both Qwen image archives and install
the same JAR via `reference/install.py --provider-access-key-file`. The consumer
approves both local references using the installed JAR before starting the service.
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

For deployment acceptance use the [external Host handoff](../../distribution/server/README.md#external-host-handoff).
Release proof covers its isolated consumer. The deployed workspace requires
an ordinary member's public Messages JSON and SSE receipts from that activation.

## Browser checks

[Product Coexistence](../../integrations/scenario-coexistence/README.md#preview-http)
exercises the local HTTP entry with a real Worker and a controlled model. It checks
the browser origin, account and Key isolation, a verified Playground call and
the persisted Usage row after restart. [Operator Journey](#operator-journey)
owns the HTTPS deployment lifecycle.

For the [workspace](../README.md#console-workspace) on main, check each granted
identity in the local preview first. Verify catalog search, alias disclosure, client
examples and read-only Provider dialogs. Consumers must never fetch management
data. An observer's Models page must not sample Workers. During a stream,
switch pages within the site, then cancel a switch to Console. The draft and
turn must remain. Confirm departure and return to the same tab.
Verify that the visible prefix and drafts survive, the task is no longer
running and a new request needs the secret again. Logout clears these records.
Check `/chat`, old deep links and restricted links. In a disposable
writable Runtime create a member, use Playground and compare the member's
Usage row with the actual response IDs. Check login reads and logout isolation.

For end-to-end browser evidence use a Preview configured with both real Qwen
Providers. Record the tested build. Compare the bounded Providers sample,
candidate stock before and after a turn, and read-only bindings separately.

1. Send a short Chinese turn and observe the first visible text and terminal state. Compare the
   displayed Worker ID with the Preview's `run.json`.
2. Pause that Worker through the existing scheduling controls, send a follow-up in the same
   conversation, and compare the answer and second receipt with the first turn. Restore the paused Worker.
3. Switch to Qwen3 1.7B. Verify an empty context on the new target, send a turn and
   match the model and Worker. Open the original conversation to check the saved answer.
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

During [provider delivery](../../TESTING.md#reading-the-selected-stages),
Chat Provider runs the extracted Java application against the selected Runtime ZIP.
For a local controlled run, use the candidate Host built from the matching Worker SDK and
its gateway fixture. Use `--redis-image ''` for an owned local Redis process.

```sh
mkdir -p "$OUTPUT"
cp -R xa-llm/acceptance/codex "$OUTPUT/codex"
npm ci --prefix "$OUTPUT/codex" --ignore-scripts --no-audit --no-fund
python xa-llm/acceptance/repair_task.py \
  --codex-cli "$OUTPUT/codex/node_modules/.bin/codex" \
  --runtime-zip "$RUNTIME_ZIP" --candidate "$CANDIDATE" \
  --candidate-host "$HOST_DIR" --gateway-fixture "$GATEWAY_DIR" \
  --gateway-cli "$DEST/xa-llm-check/bin/xa-llm-check" --output "$OUTPUT/summary.json"
```

Read `messages` and `responses` for actual Provider identities, per-request outcomes and the
independent judge verdicts. A missing or stale Java receipt, incomplete
Redis observation or failed cleanup fails the job.

### Magpie onboarding

Use the same offline Linux namespace, dependencies and candidate inputs as
the [official quota check](#quota-driven-supply). From the repository root run

```sh
unshare -n -- python3 -B xa-llm/acceptance/magpie_proof.py \
  --candidate "$CANDIDATE" --runtime-zip "$RUNTIME_ZIP" \
  --gateway-fixture distribution/server
```

The standard ZIP runs with isolated Redis, a shared HTTPS fixture, an
ephemeral Gateway Key, managed supply, definitions and personal access.
The fixture checks a single filtered directory read with no registration
or inference. Two members use the same actual model across separate
channels. Compare the SDK's JSON, streaming and tool responses against
the upstream model, Worker identity, private Usage, verified receipts and
Redis privacy witness. Occupy two Copilot seats across two models and the
Gemini seat together. Disabling Copilot must never send a request to
Gemini for the affected group. Check the [unbound request verdict](#model-identity)
against the submitted Message ID in both Magpie experiments. Wait for
scheduling eligibility after reenabling and restarting before checking
stored credentials and original Worker identities. On restart both
instances must share a single directory pair. An ambiguous Gemini account
must leave the Copilot observation intact. This controlled fixture runs
without Magpie, OAuth or a live vendor subscription.

The same proof exercises pure comments and a standalone `data: [DONE]`
record after native stop, then separately withholds the stop or appends
invalid business data. The application contract replays the sanitized
eight-record shape both together and split at every character. It also
rejects early, repeated, annotated or truncated markers. The official client
must see exactly one successful terminal or an explicit failure. Both
failed turns retain observed tokens and neither triggers a second call.
The private phase introduces an HTTPS service and an anonymous loopback
service alongside the public control. Check the exact credential at each
origin. This proof declares a shared candidate target of seven at startup
for the full topology of three public, two private TLS and two loopback
Workers. Keep that declaration fixed across restarts. Tighten the policy,
verify a public stream and require a blocked private request to remain
unbound without another upstream call. Restore access and compare Worker
identities before using the local account again. All fixture
addresses exist only in a fresh route-free network namespace. This exercise
does not prove a particular production gateway sent a given event sequence.

### Magpie subscription lab

Use the same Linux namespace and standard Runtime ZIP prerequisites as
[Magpie onboarding](#magpie-onboarding), with a verified Linux amd64
[Magpie CLI v0.1.7042](https://github.com/yetone/magpie/releases/tag/v0.1.7042).
The [experiment](magpie_quota_proof.py) checks the binary's SHA-256,
starts a clean temporary home and brings up only loopback in the new
namespace. Use a disposable environment with permission to create
network namespaces, installed SDK requirements, nginx, Redis and Java.
From the repository root with the CLI executable on disk, run

```sh
unshare -n -- python3 -B xa-llm/acceptance/magpie_quota_proof.py \
  --magpie /absolute/path/to/magpie-cli-linux-amd64 \
  --runtime-zip "$RUNTIME_ZIP" --output build/magpie-quota.json
```

Allow several real minutes for scheduled reads and expiration. The local
archive check records the supplied ZIP and JAR digests. Use the independent
CI producer receipt for release provenance. The experiment launches the
[Provider Simulator](../provider-simulator/README.md), Magpie and an
isolated Runtime with a private TLS entrypoint. Four custom providers
use the same endpoint with four different synthetic keys. One restricted
Gateway Key and one personal key cover four makers and five models.
Only the lab driver refreshes the four synthetic accounts. It verifies
the permission boundary, unique account pins, cache-only reads, windows
and balance separately from execution.

Observe actual occupied replica sets at A capacities 8/4/2/0/8 while the
other channels retain 4/2/2. Hold a stream across exhaustion and forbid
cross-channel fallback. Check daily and weekly limits independently of
the simulated short window. Keep the cache fresh during real cooldown
expiry. Correlate successful calls with the selected Worker, channel,
upstream model, account debits, personal Usage and terminal receipts.
Check the Redis privacy witness. Do not extrapolate to commercial
subscriptions, third-party refresh cadences or multi-account routing.

The provider delivery stage runs the controlled HTTPS gateway proof in
an isolated Linux network alongside its existing offline proofs. It
does not install Magpie. Use the controlled gateway and JVM contract
tests for stale, malformed, ambiguous, unauthorized and concurrent
conditions. The isolated real run is an explicit local acceptance step.

### Quota-driven supply

For a separate local check of the official presets, run
[official_quota_proof.py](official_quota_proof.py) from the repository root
in a fresh Linux network namespace with the acceptance Python environment,
local Redis, Java, OpenSSL, iproute2, nginx and permissions for loopback and
port 443. Supply the Runtime candidate receipt and its matching ZIP.

```sh
unshare -n -- python3 -B xa-llm/acceptance/official_quota_proof.py \
  --candidate "$CANDIDATE" --runtime-zip "$RUNTIME_ZIP" \
  --gateway-fixture distribution/server
```

The fixture requires only loopback and no external route. A test-only
JVM hosts file and trust store point both official names at an isolated
HTTPS responder. The startup-file case checks 200 + 4 replicas and a
single GET per account. The managed case changes mode during an active
stream and exercises real cooldown and borrowing. After expiration it
uses an exclusive-model request to drive refill, observes ready TARGET
inventory and checks preference reuse and recovered concurrency. It
correlates SDK deliveries with Usage. Allow several minutes for expiry.
This checks the simulated wire formats and local scheduling behavior.
It does not contact suppliers or verify acceptance of live credentials.

[quota_proof.py](quota_proof.py) runs with the same candidate Runtime ZIP,
receipt, gateway fixture and two independently installed copies of the
candidate Host as the repair fixture. Use its `--candidate`, `--runtime-zip`,
`--candidate-host` and `--gateway-fixture` arguments. No Java client path
is needed. During provider delivery, Chat Provider retains `quota.json`.

A controlled HTTPS origin meters requests across two models, publishes
an atomic snapshot and advances synthetic 5h and weekly resets. Hold
concurrent SDK streams on the exclusive model and compare the actual
occupied IDs with the complement of the cooling set at 8, 4, 2, 0 and 8.
A held stream must finish across exhaustion. On the shared model the same
session borrows the other Host's seat and returns to its preference after
recharge. Stop publication and check stale expiration, then restart and
require protection again. Match all calls to Usage, terminal writes and
verified receipts. Validate all twelve original connections and the Redis
privacy witness. This proves soft supply control under the fixture timing,
without establishing a hard cap on spend or a live supplier contract.

### Provider Simulator

The [standalone console](../provider-simulator/README.md) also works as
a loopback test origin. Chat Provider runs its standard library tests.
Provider delivery adds [simulator_proof.py](simulator_proof.py). From the
repository root use the same Python environment, Linux prerequisites
and candidate inputs as the quota proof above.

```sh
python -B -m unittest discover -s xa-llm/provider-simulator/tests
python -B xa-llm/acceptance/simulator_proof.py --sdk-only
python -B xa-llm/acceptance/simulator_proof.py \
  --candidate "$CANDIDATE" --runtime-zip "$RUNTIME_ZIP" \
  --candidate-host "$HOST_DIR" --gateway-fixture "$GATEWAY" \
  --output build/simulator.json
```

The SDK probe checks discovery, JSON and SSE tool turns, and identical
503 responses with different debits. The full run starts a separate
[quota publisher](export_simulator_quota.py), isolated Redis, candidate
Runtime and two independent Java Hosts. Only A offers Flash. Both offer
Pro. Verify occupied IDs at 8, 4, 2, 0 and 8, a retained in-flight turn,
session borrowing and reuse, stale publication and the weekly limit
surviving a 5h advance. Correlate every native message ID with a simulator
execution, debit, Worker, Usage, verified receipt and successful terminal.
Check all twelve connections and Redis privacy. The Chat Provider artifact
retains `simulator.json`. Keep the HTTPS quota fixture above as a separate
control. This run makes no claims about real Magpie or paid accounts.

### Shared text capacity

From the repository root use Java 21, a test Redis URL in `XA_MASS_REDIS_URL`
and PostgreSQL 17 binaries in `XA_TEST_PG_BIN`. Run
`./gradlew :server_boot_jvm:sharedTextWorkersTest` for the ordinary
[Runtime Boundary](../../doc/testing/proof-registry.md#runtime_boundary)
case. A managed Host serves a single Key and a controlled streaming HTTP
origin. Observe the same Worker across both protocols, active exclusion,
cancellation, failure and the mixed-instance model restrictions.

For the independent experiment append `-PxaLlmTextCapacity=100`. It holds
100 Messages, 100 Responses, then 50/50 and 80/20 mixed waves. Verify
the same 100 distinct identities and simultaneous upstream calls each
time. Test-only admission and refill budgets allow request 101 to submit.
Require a real unbound wait in the unchanged five-second window, no extra
origin execution and no extra debit. Inspect the JUnit output in
`server_boot_jvm/build/test-results/sharedTextWorkersTest`. The binding
deadline and Item expiry can race. An early HTTP limit or an upstream
error cannot serve as capacity evidence. This run measures resource
exclusion, without making a throughput claim.

### Consumer repair

[Provisioning](repair_task.py) starts one candidate Runtime, private Redis
and two independent copies of the same SDK-built Host. The fixture enables
personal consumption and affinity with a 60-second execution lease. Binding
still has a five-second deadline. Each Host offers one shared Messages and Responses Worker on X
(p1) and one Messages-only Worker on Y (p2) for the same actual model.
X also defines a video mapping. The two external Hosts adopt and
approve only the two text routes. The member uses one Key for both text protocols on X. A second Key selects Y.
Move the member to the restricted group for truncation and JSON, then back to X. After the origin verifies the original key's
JSON request reached Y, hold that response through the final X turn.
Only already delivered work continues on Y. Check its completion and Usage
before accepting the verdict.

A [parked Task](../../kernel_pacer_jvm/doc/dispatch/assignment-dispatch-scheduling.md#candidate-generation-boundary)
creates no refill demand. Waiting for all seats after the last request exits
can therefore stall indefinitely. The in-flight JSON call keeps the Task
active. The shared watermark is three, matching the two X seats and the
other Y seat when X is idle. Before both the parallel hold and final return,
require exactly those identities ready together in one observation. A
permanent shortage could recycle an idle X candidate before selection.
During deliberate contention, check the seat needed next. No observation
reserves a seat. Actual selection, upstream authentication and verified
Usage must agree.
Only the separate observer can see
Provider identities. The [Java consumer](java/src/main/java/com/xa/mass/llm/check/RepairTask.java)
uses the official SDK without retries. A [scripted HTTPS origin](java/src/main/java/com/xa/mass/llm/check/RepairOrigin.java)
identifies each seat by its own credential.

| Step | Required evidence |
| --- | --- |
| Reproduce and read | The [isolated project](coding_project.py) fails public and hidden tests. An X stream delivers the read tool. The first successful Provider becomes H. |
| Truncate and confirm Y | A synthetic Y edit stream ends after complete arguments without a terminal. The same edit function used on X must reject it and leave the file unchanged. A JSON request on Y must still select `initial`. Both use synthetic input and the same session header without X history. |
| Occupy H and borrow J | A parallel X stream on H shows early text. The other Host receives the original read result, source digest and public failure. Hold the edit terminal after split arguments reach the client. |
| Probe isolation | With both X seats held and the other Y seat ready, submit a separate X tool result. Require the [unbound outcome](#model-identity) and zero origin calls. |
| Cancel and apply | Close the parallel stream, observe upstream disconnect and H available again. Only after the edit terminal may the client change one occurrence in pagination.py. Tests and the task description must be unchanged. |
| Return | With both X seats and the spare Y seat ready, H must receive the actual edit result. Verify the final SSE and text, release JSON, then verify all Usage and both test verdicts. |

Require seven unique submitted Messages, six upstream calls, no replays,
and `initial → borrowed → reused` on the main three turns. Match the
SDK headers, Worker roster, origin credentials and global Usage by request.
The Redis witness covers source, input, tool result, response, session and
credentials through shutdown. On a failed handoff, sample connection and
scheduling status before stopping the Hosts. These later observations
cannot establish the exact state at claim time. Report only fixture labels,
phases, placement, counts and status codes. The controlled model tests delivery and client-visible side effects.
It cannot measure a model's independent problem-solving ability.

Node 22.19.0 runs the [workbench generator](../web/src/resources/integration.ts)
with the portal URL and actual model. The Java fixture adds its isolated
catalog, tool and compaction settings. Keep the provider section entirely in
the generator so a broken workbench endpoint or authentication setting fails
the coding task. No frontend build is required for this step.

The [official Codex CLI](codex/package-lock.json) uses version 0.180.0,
a private home, the test CA, the [local model profile](codex/models.json)
and no HTTP or stream retries. On Linux the CLI runs unprivileged in the
existing coding container with no external network or repository mount.
A socket relay carries TLS to the test ingress only. The outer container
isolates the CLI without nested user namespaces. On macOS Codex uses
`workspace-write` on the disposable project. Both paths disable web
search and subagents and exclude the personal Key from tool environments.

Start both protocols together. Restarting
Hosts between phases can leave the old candidates occupying the entire
shared pool until reclamation. That experiment cannot establish the new
protocol's behavior.

After the seven Messages, reject a Responses call on Y before submission.
Use the same X Key, Host credentials and recorded Worker IDs for Codex.
Require the protocol-specific upstream model even where both routes
map the same actual model. On an independent copy
of the broken project, the [scripted model](java/src/main/java/com/xa/mass/llm/check/CodexTask.java)
first ends immediately after a complete `apply_patch` item. Require one
origin call, a failed CLI and no edit. The successful session then requires
six origin calls for read, patch, local compaction, test, answer and
a user follow-up via `codex exec resume --last`. Launch a fresh CLI
process in the same private home and verify it replays the previous
answer and test result. Discard that home after the run. The
reported input count for the patch intentionally triggers compaction in the
isolated CLI. Require the summary marker and test output on later turns.
Temporarily cool the read Provider after binding, check the peer's actual
credential on the edit and require a return to the first Provider after
release. Intermediate requests can borrow. Verify the original preference
on every follow-up. Check public and hidden tests independently. Neither
the CLI's raw events nor private work files belong in artifacts.

The independent Release consumer runs one native Responses stream alongside
its SDK checks. Withhold the terminal until the consumer reads text through
the HTTPS ingress. The release verifier requires the Responses receipt
to confirm that the same Worker served both protocols (`sameKeyAndWorkers`). No live
provider account, credential or model-quality conclusion is involved.

### Protocol and deployment receipts

[Python](gateway_process.py) manages process startup and shutdown. The
[Java CLI](java/src/main/java/com/xa/mass/llm/check/GatewayProof.java)
owns the HTTPS origin and the delivery verdict. It waits for shutdown and
sealed Redis counters. The [independent Release Consumer](#released-host)
uses a fresh deployment to check no-session JSON, early stream text, signed
tool history, error handling, cancellation and reuse. Its receipt must still
contain nine origin requests and ten Usage rows including one local rejection.
In the isolated single-consumer run, compare the administrator's global
Usage with the caller's own history. Independently selected Workers still
identify the executing instance to the administrator. The consumer must
receive matching outcomes without internal Task, instance, channel or
usage-type fields, and without Provider identity headers.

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

Use the [consumer repair](#consumer-repair) to verify real borrowing
and return with same-named Providers on distinct Hosts. The
[session tests](../chat-api/src/test/java/com/xa/mass/shortsse/CodingSessionTest.java)
cover concurrent first delivery, model and caller isolation and eviction.
[Usage tests](../chat-api/src/test/java/com/xa/mass/shortsse/UsageTest.java)
cover filtered reads, attribution and redaction.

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
This manual example exercises Go from a personal coding client. The supply machine needs Java 21,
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
  and Runtime verified log records. Hourly uses the
  [deployment and external Worker snapshot](observations/2026-12-25-v5.0.0-pg-staging/summary.json)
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

Commercial Hourly resumed on 2026-12-26 after the
[controlled evaluation](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51938471659)
and [live batch](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51938577662).
All four Flash tasks passed, both Qwen probes completed and the temporary key
was revoked. The v5.0.0 snapshot identifies the source of the Worker allowlist.
It does not measure the currently installed release or exercise every replica.
Public Runtime Acceptance covers the standing RPC and Batch Checks fleet independently.

Use the main-only GitHub Environment `xa-llm-hourly` with secret
`XA_LLM_HOURLY_KEY` for the platform login of operator llmci, supply disabled,
only chat assigned. The evaluator checks personal consumption, the exact catalog
and the effective routes. Both Qwen models must use `qwen-host` and Flash must
use `deepseek-direct`. No other models or routes may be available.

Each live batch issues one personal key for Messages and revokes it on exit,
including task failures. The login stays on the management client. A lost issue
response triggers a lookup by the unique run name without another issue request.
Check `personalKey: revoked` in the report. If cancellation or a network outage
interrupts cleanup, check the operator's personal keys for the corresponding
`hourly-<UTC hour>-<suffix>` name and revoke any surviving run key before resuming.
The workflow has no SSH, vendor or administrator key.

Recheck identity associations on deployment or managed supply changes. Use an
authorized Runtime `workers:preview` for `chat-workers` with a limit above the
expected population (maximum 1,000). The XA LLM workspace samples only 100.
Check all declared replica ordinals, models, Host and Provider properties against
the supply configuration. Reject incomplete, unreadable or duplicate observations.
Check network and scheduling separately in batches of at most 100. Only external
Workers have WebSocket connections. The 2026-12-25 review found 206 connected
external Workers and 203 built-in registrations. Three external and three
built-in Workers serve other models. Refresh changed snapshots from verified declarations and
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

## Managed refill

Use the same Linux prerequisites as the Operator Journey and the matching
standalone Host. In a disposable network namespace with loopback enabled run
from the repository root:

```sh
python -B -u xa-llm/acceptance/refill_proof.py \
  --runtime-zip "$RUNTIME_ZIP" \
  --host-jar xa-llm/worker-host/build/libs/llm-worker.jar
```

The exercise drives the packaged Console through the management ingress.
The application uses two authenticated supplier processes, a private Redis,
the real control plane and simulated Messages service. Verify no inference
Task on save, member denial, an adopted composite rule, untouched inventory
on lowering, per-message channel receipts, Task continuity and restoration
of the saved revision on restart. A measured time includes request processing
and the management observation. It is not a guaranteed refill latency.

## Persistent usage

In Proof CI, check [which job owns Usage](../../TESTING.md#reading-the-selected-stages)
and the result of its [Usage step](../../.github/scripts/run_usage_receipts.sh).
A Usage-only change can exercise this journey without the cross-Host repair,
quota or video workloads.

Use the [managed refill](#managed-refill) prerequisites in a private Linux
network namespace. Use only synthetic credentials and the controlled origin.

```sh
python -B -u xa-llm/acceptance/usage_proof.py \
  --runtime-zip "$RUNTIME_ZIP" \
  --host-jar xa-llm/worker-host/build/libs/llm-worker.jar
```

Fresh installs also exercise [invited signup](../README.md#invited-customers)
with the signed Google and GitHub fixtures, first Key, Playground, agent scope,
duplicate claims, concurrent budget exhaustion, rollback, restart and restore.
Append `--invitations-only` to the command above for the isolated signup check.
Its controlled rate and two output tokens give a $0.20 debit. The full workload
keeps its own reference and compares actual amounts. Neither registers a public
client or calls a paid provider.

For a fresh installation, the same workload uses a private HTTPS proxy and
an ephemeral issuer key for the test JVM. The browser intercepts authorization
pages. The Server exchanges single-use codes at its fixed provider URLs using
PKCE. Browser profiles, SDKs and the management driver share one loopback
source address. The driver spaces its own API requests at one third of
the configured ingress rate. This functional proof does not measure throughput.
Check a failed provider lookup followed by manual key login, user refresh,
GitHub and signed Google callbacks, explicit link confirmation,
tab independence, rejected credentials, Session-only consumption and restart.
The fixture does not contact public providers or establish public readiness.

Verify rotation while paused, retained Key identity and limits, wallet and
per-Key debits, and rejection at all three entry points after restart. Compare
the simulator ledger before and after denials. Edit limits, pause, resume,
rotate and open Key-filtered history in the member workspace. Compare credential
rows and counters across backup and restore. Use `XA_CREDITS_STUDY=1` with
`CreditWriterStudyTest` for the optional isolated completion study. It covers
one vs. many Keys and reconciles the committed counters. The opt-in admission,
posting and video cost studies measure the JVM and local database paths.
See the [service point and video samples](observations/2026-12-31-service-points/summary.md)
for the scopes and observed variability. They do not establish Gateway throughput.

Use the controlled simulator to return a complete SSE delivery without final
usage, or nonzero cache reads without an installed rate. Check durable reasons,
unchanged debits, scoped 503 and no upstream execution on denial, then verify
normal JSON and another channel. Inspect the project administrator's metering
diagnostics and filtered trace. The deterministic clock in MeteringTest covers
expiry without making the packaged journey wait for a minute.

Two suppliers and two members exercise Native, Desktop and preconditioned Messages on the
packaged workspace. Compare nine successful Token vectors with the simulator.
The registered `flash` ID resolves through the unique official request name
for `general/flash-1214`. Check the library filter and canonical price source.
Calculate standard and effective point amounts using the frozen reference number directly independently with Decimal.
Change VIP rates in the browser, force a different instance on the same
channel, use a second Key on another channel and move a member to a free
group with no standard rate. Open the quote in both card and list views.
After the member changes groups again, check that the free call still names
the original group. Inspect the Key editor, Playground, personal detail and
global group drilldown. Separate cancellation and upstream failure. Restart
with the same PostgreSQL database, Redis scope and Host inputs. Sign in again
and compare the new quote with both historical amounts, Key selections and
the trace. Isolate the Desktop mapping revision from price-only edits.

Compare the actual Host and provider with the simulator account and Token
vector, including identical provider names on separate Hosts. Open **业务对账**,
check all three totals, select an agent and open a customer. Match a paid
call to the original wallet receipt by ID, then check the instance, agent,
debit and posting day in the opened detail. Follow the wallet link and verify
the selected user and the inclusive date range. Check repricing through the
member's effective rates and unchanged historical receipts. Repeat missing
final stream usage on an observation
group and a free group before the chargeable streak. All have incomplete standard
evidence and only the paid route can pause. Check that the business report
discloses the deliberately dropped observation.

During the first unpriced call, hold an exclusive lock on the derived daily
table. Check monthly report failure, account creation, revocation and key
rotation, an independent committed receipt and customer detail, then
recovery without double counting. Verify both identifiers after restart.

Wait for scheduling eligibility, then lock `llm.usage_calls`. The twelfth
call must still complete with a verified live receipt. Check the disclosed
gap, unchanged totals and the packaged backup and restore tools against a
fresh database. Compare every persisted call, grant, group identity,
customer assignment and login hash without printing any credential material.

The same run exercises two independent agent logins, a direct customer,
customers sharing a consumption group across agents, and a zero-call
customer. It compares the actual point total against the original ledger,
uses a real browser to open the three agent views and download the CSV,
checks scoped pagination and cross-agent denials, disables a login and
confirms that the former key stays disabled after reissue and restart.
The [operator path](operator_journey/customers.py) sends no additional
inference requests.

For the optional report study set `XA_CUSTOMER_SCALE=1` and run
`CustomerScaleTest` on PostgreSQL 17. Each distribution includes one million
calls across 90 days, 2,000 customers, 200 without calls and 20 agents.
Time 20 queries over 30 days for the overview plus first page, global
agent ranking and full customer CSV. Repeat with half the calls assigned
to one agent. The CSV measurement includes encoding and a local response
buffer and excludes network transfer.
See the [dated customer report study](observations/2026-12-26-customer-operations/summary.md)
for the workload, join plans, measured costs and limitations.

For the separate offline conversion run the same command with
`--import-from /private/verified-345-runtime.zip`. The source JAR digest
must match the pinned #345 artifact. Use its own ingress and price API,
make eight calls, stop it and perform the reviewed import. Check that
verification rejects a fabricated zero amount. Compare the original call
IDs, Token vectors, prices and values. Those calls have `legacy` consumption
status and no group snapshot. The original Key must still work at the
initial multiplier of 1× on the target. Restore into an empty PG database
and compare the saved facts again.

## Reporting at scale

The [2026-12-26 study](observations/2026-12-26-usage-performance/summary.md)
records capacity, operational latency and the interrupted trials. For an
ordinary query change start with the affected Owner tests and query plans.
Reuse an isolated, compatible fixture for read-only checks when available.
Record schema, report dates and cache state. An old fixture may fall outside
the reporting window. New upgrade or write comparisons need an equivalent
clean starting point. Only use a full load for a specific scale question.

Use `XA_USAGE_RECONCILIATION_STUDY=1` with `UsageReconciliationStudyTest`
for the compressed PG report and recovery workload. It measures report reads,
storage growth, WAL and cached observations independently of the model service.
See the [December 30 observation and samples](observations/2026-12-30-business-reconciliation/summary.md)
for workload sizes and limitations.

For the opt-in PostgreSQL 17 study, make `initdb`, `pg_ctl` and `psql`
available to the [test fixture](../../distribution/server/test_postgres.py),
set `XA_USAGE_SCALE=1` and run
`./gradlew :scenarios:chat-jvm:test --tests '*UsageScaleTest' --rerun-tasks`.
Allow space for tables, indexes, WAL and temporary sorts. The test creates
one million synthetic calls over 90 days across 100 users. The seed uses
2,000 rows per transaction. The measured application writer still uses at
most 100 rows per commit. Submit 200/s then 1,000/s for 30 seconds each.
Measure time until each new row is visible to a separate reader sampling
at 50 ms intervals. Compare all 36,000 records after reopening. Report the
20 individual query durations over 7, 30 and 62 days. Set
`XA_USAGE_RATE_FACTOR=3` together with `XA_USAGE_SCALE=1` to repeat with
600/s and 3,000/s and reconcile 108,000 completed records. The same class
also measures incremental work separately. It compresses 36 four-minute
windows into 100,000 or 300,000 calls across 1,800 users, advancing the
projection once per window. Compare WAL positions on both sides of
the application inserts and of each projection commit. This includes
unrelated activity in that test cluster and does not simulate real-time
checkpoint frequency. Report the environment, concurrent work and failures separately.
This measures the history component, independent of inference capacity.

For the end-to-end [reporting workload](usage_capacity.py) use an owned
Linux test machine, a verified V8 Boot JAR from the baseline and the
candidate ZIP and Worker Host JAR. Use the same Python and PostgreSQL 17
tools as the packaged proof. Include the JDK's `jstat`, Nginx and Redis
on PATH. The command below starts only disposable services inside a private
network namespace. First omit `--full-window` to validate the fixture with
124,000 calls and short samples.

```sh
sudo unshare -n -- env PATH="$PATH" JAVA_HOME="$JAVA_HOME" \
  bash -ec 'ip link set lo up
    python -B -u xa-llm/acceptance/usage_capacity.py \
      --runtime-zip "$1" --host-jar "$2" --baseline-jar "$3" --full-window' \
  study "$RUNTIME_ZIP" "$HOST_JAR" "$BASELINE_JAR"
```

Check **both** the backing disk and the disposable Linux filesystem first.
Allow at least 220 GiB free for the full run, including a separate restored
database. Keep the study within one Shanghai report date. The initial
dataset contains one million calls per day for 62 days, 2,000 synthetic
customers, 20 agencies, one large roster and both uniform and skewed days.
The first application run uses the baseline JAR. Stop the owned process,
run the candidate migration, then use the new JAR on the same database.

Compare three rounds of 240 alternating plain and preconditioned Messages calls per
case. The sequential client targets five starts per second and records
achieved throughput. A uses the previous binary, B adds the projection,
C adds concurrent member, customer, agent and platform reports, D adds
bounded analysis, a rejected sparse query, storage checks, trace reads and
a throttled TLS download. R observes the initial rebuild in three separate
rounds while unpublished reports are unavailable. S separately checks that
a continuous 1,250-call stream publishes a new checkpoint within five minutes
while customer reads continue. Check recent model and channel analysis,
the actual rejection reason and the plan serving the 50,000-call guard.
Every round checks authentication, enrollment, disable and reissue, and
matches complete persisted receipts to the simulator's observed executions.
The Java blocked-output test isolates the servlet boundary from Nginx buffering.

Keep per-round and pooled latency, process cost, connection waits, WAL and
query plans. Verify every user-day against independent ledger SQL, append a
three-million-row expansion in the stopped fixture and repeat reconciliation.
Exercise the packaged backup and restore into a fresh database. The expansion
test does not establish the capacity of a 186-million-call ledger. Neither
study deletes any live data or runs on a recurring workflow. After a query
change, `--full-window --repeat-mixed` repeats the complete 62-million-row
comparison, query plans and independent reconciliation only. It does not
substitute for the separate expansion and backup/restore proof. To reduce
repeated full-page images from bulk insertion into the UUID index, this
mode starts the disposable PostgreSQL fixture with an 8 GiB WAL target for
initial data generation only. It restores and checks the original value
before starting the baseline. Both binaries then use the same settings.
An unexpected analysis timeout is recorded separately and still fails the
comparison after the remaining observations and reconciliation.
