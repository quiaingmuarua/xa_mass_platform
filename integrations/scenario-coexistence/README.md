# Scenario Coexistence Proof

Status: current shared business integration proof owner.

This proof runs [Messages](../../scenarios/message-campaigns-jvm/README.md) and a generic finite Task on the same
Worker, then checks the recipient receipt. Python owns the Server and Host JVMs and a unique
`test_products_*` scope. Its fixture authenticates as the built-in administrator `1000` with its public development key `xak_dev_1000`. It calls product APIs,
common Project Task/count APIs, public Runtime APIs and Host business inputs. Only real `message.send` execution creates a simulated recipient record.
It never constructs Reports, calls Worker methods or reads Redis owner storage.
Message receipts use the stable Worker coordinate `:inputs` API.
The runner retains fixture identity-to-coordinate addresses, not a second business
router. The Host validates the selected sender before applying an input.
The runner materializes the exact product population through shared proof inventory
support before launching Preview: country quotas, phone order and file coordinates
remain fixed. Interactive Preview instead uses count/seed random initialization.
The proof neither searches for a suitable seed nor repairs sampled quotas.

Product Coexistence CI invokes [run_proof.py](run_proof.py) for the business scenarios.
The Scenario Nightly retention job invokes [run_retention_proof.py](run_retention_proof.py)
for finite Task archives. The [RPC Result memory proof](#rpc-result-memory-proof)
has its own manually invoked runner.

## Preview HTTP

Run [preview_access.py](preview_access.py) from the checkout against the staged
source (`--root distribution/server`) or the extracted Preview directory.
Product Coexistence uses the verified ZIP. Supply `XA_MASS_REDIS_URL`, PostgreSQL 17
tools, Java 21, Nginx and the [Preview prerequisites](../../distribution/server/PREVIEW.md#source-launch).
Install `xa-llm/acceptance/requirements-browser.txt` and Playwright Chromium.

```sh
python integrations/scenario-coexistence/preview_access.py --root distribution/server --output build/preview-access/summary.json
```

Simulator Preview enables member creation by default. In an independent browser
context the active supplier signs in at XA LLM and sees its own Worker IDs in
Console without any model-management reads. Chromium switches from Console to XA LLM
in one tab. In file mode the operator sees the independent Host entry without
an online credential action, reviews the Host, creates a customer and grants access.
The member starts on the model card, issues a personal Key and continues with
the same model and Key to a completed Playground stream over the
original HTTP origin. Match the Message ID to the selected Worker, verified terminal
and PostgreSQL Usage row. Check agent isolation, cooldown, restart and revocation across
HTTP and HTTPS. Two managers share a permission preset with disjoint `chat`
and `messages` assignments. Compare list, detail, task statistics, group
changes, exports and management operations. Withdraw the last Project and
check the existing login can no longer access the application. Restart
checks retained data and connection identities. It does not
measure the time to the first schedulable request. Keep only safe stage and outcome
metadata. Browser traces, issued keys and response bodies stay out of CI artifacts.

## Finite storage acceptance

`run_retention_proof.py` runs 10,000 and 100,000 Batch Checks Items both to
natural completion and with an early close in one fresh Preview scope.
[Scenario Nightly](../../.github/workflows/scenario-nightly.yml) defaults to
1,000 Workers per App. A direct local invocation defaults to 2,000.
Product mutations use HTTP; read-only Redis key sizes and
existence checks are allowed here specifically to verify resource reclamation.
It does not write scores or synthesize Worker results.

The proof overrides grace to two seconds, keeps seven-day retention during
archive comparisons, and triggers the ordinary administrator maintenance API.
It checks preserved totals, stable frozen counts, identical completed JSONL/CSV
content, independent exports from PostgreSQL history, bounded preview,
archived point-query refusal and retained creation identity. It then restarts
Server with one-millisecond retention to exercise startup expiry, verifies the
old Runtime resources are gone while complete Storage history/exports remain readable,
and recreates each request with a new Task ID. History expiry is separately proven with
controlled clocks in the PostgreSQL and Redis Owner tests.
This policy override accelerates eligibility; it is not a production default or
a force-delete API. Focused Owner tests separately prove exact default thresholds.
For early closes, pre-freeze observations may still change while exports are
generated; the oracle compares the frozen archive and its exports, not two
independent live observations as though they were an atomic snapshot.

The summary contains per-Task Redis key memory, combined PostgreSQL history table and index bytes, publication duration,
sampled heap/RSS and Redis PING latency. JFR allocation samples and `jstat` heap
samples remain private diagnostic artifacts. Publication traverses both inputs and Results. PostgreSQL uniqueness handles duplicate
scan identities. Export comparisons preserve row multiplicity without requiring scan order; allocation sampling does not claim constant memory
or an exact retained-heap measurement. Process RSS need not fall after `UNLINK`.
The launcher cleans only its new scope and temporary PostgreSQL cluster on exit. `--redis-url` may select an explicit local test Redis;
this changes no workload or assertion.

```sh
python integrations/scenario-coexistence/run_retention_proof.py --port 18720
```

## Small functional, Pool selection and lifecycle worlds

The `functional` workload follows one of 12 Demo Workers (four per country)
from a shared generic Task and Messages execution through a Worker restart. The focused
`lifecycle` command can exercise just the restart phase locally. Neither uses App
Workers. The `pool-selection` world has the same deterministic 12-Worker
population in each of Demo, App A and App B, with nonoverlapping phone ranges.
These receipt fixtures explicitly select lab-json; Preview itself defaults to text.
Every scenario starts an independent scope, inventory and Batch Checks configuration
JSON file (a sibling of that private inventory). The packaged seed is used only on
first initialization; no shared Preview configuration file is reused. Window overrides belong to
the isolated host startup configuration, not the Batch Checks document. Batch Checks retains its
independent one-shot witness in the same CI lane.
Its Project binds Demo plus App A/B: Demo hosts carrier and local text checks,
while App A/B retain registration checks. The Pool fixture asserts those exact
bindings without preparing RPC Tasks for the finite-only scenario.

Functional selects a Demo Worker from the Host inventory and targets its ID
through a finite control Task. Pool selection checks Messages creation replay and
conflicting applications. Boot checks empty Task closure and a changed name.
While the receipt is held, an independent Task executes the Lab witness on that replica.
The probe token, Host inventory key and completed Result identify the execution. The finite Task must automatically become
terminal before releasing the automatically generated delivered receipt (hold is
enabled before send), then before manual read/reply; another Task is explicitly
closed first. Lab already records DELIVERED while the platform retains SENT during hold.
Each receipt is checked independently through Result and Item Score; product-created
Tasks additionally use the business result view. No cross-owner atomicity is inferred. Normal checkpoints allow 5 seconds
from the business request to both platform and product observations; temporary
observation failures may be retried only within that deadline. Mutations are never
automatically replayed. Each small scenario is bounded to 180 seconds, excluding
startup; each send still has 30 seconds and each receipt checkpoint 5 seconds.
The oracles use complete snapshots and actual Worker identity.

Recipient receipts can be held and released newest-first, older-stage-last or
duplicated using existing receipt IDs. Continuous replies retain latest content.
An actual repeated Worker execution returns the original message and retains its
first Reporter. That duplicate runs in a separate finite generic Task with no
Pool supply. Worker stop/start releases full local observations and cannot
transfer the old Reporter; retained Runtime Results remain while the new run works.
An additional message runs automatic read and two replies through actual HTTP.
Their text is identical, so the oracle waits for the latest reply operation ID,
not merely REPLIED or equal text. Repeated Result reads must retain that content.
Manual callbackQueued only proves local queue admission; platform observations
remain independent. Lifecycle rejection is checked after HTTP callback completion.
Host tests also block callback HTTP, exercise early callbacks, lost send responses,
queue saturation and startup readiness; the retired direct Reporter path cannot
pass those tests.

The Worker endpoint's focused tests use a synchronous sending operation without a
Lab, HTTP client or listener, proving that original-Reporter association does not
require the receiving implementation. Host composition tests additionally pause
real receiving admission with a barrier, race Worker stop, and require the
admitted observation and association to be gone when stop completes. These Owner
proofs complement, rather than replace, actual HTTP/Worker traversal below.
The composition refactor preserves source/fresh-ZIP fixtures, mixed-load callback
pacing, 105000-send workload, deadlines and capacities; it makes no throughput claim.

The first four messages exercise terminal export, which first observes held SENT
content, then later replies, and can be repeated after a new reply. The restart
phase sends two more messages to the same Worker, one on each side of its restart.
Exported payloads remain private.

`pool-selection` creates six product Tasks: two US-constrained recipients and two
ANY recipients for each application, twelve successful messages in total. Creation
carries appId; independent Task descriptor and actual Host Worker evidence must
agree on that application's Group. Sender and recipient countries remain independent.
Repeated creation returns the same identity, while changing the application conflicts.
All sends use Messaging Pool declarations and never pass senderPhone. Each message's
automatic delivery is observed. A seventh Task imports ordinary text: API preserves
it exactly, but the explicitly selected lab-json Worker rejects it, yielding one failed Item, zero sent/delivered
counts and no Lab message. It is not a throughput or large-input proof.

No long-running RPC Task is provisioned in either finite business Project.

This separation makes the resource premise explicit: the ordinary query witness
has only Messaging Pool demand. A generation enters at most one Pool; a finite
population already admitted elsewhere need not become available within the send
window. The proof makes no cross-Pool fairness, starvation-freedom under insufficient
supply or fixed-throughput claim. It does not prewarm stock, change Properties,
restore Pool sharing or retry mutations to construct a preferred supply state.
The restart phase targets the Worker already observed sending
Messages. It stops and starts that replica in the existing Host. The runner checks
release of its local message and held receipt, rejection of old-message actions,
retention of the old Runtime SENT Result and delivery of a fresh Item on the
same Worker ID. `summary.lifecycle` records the two Item IDs, the Worker ID and
the new delivery checkpoint. The standalone `lifecycle` command first obtains
a Worker from the Messages inventory and reports the same fields at the root of its summary.

`scenarioCompositionIntegrationTest` complements the process runner: platform/preview assembly asserts one resource set, API/Group/lifecycle gating and exact Console
forwards. Its fault fixtures use real Server services/Redis for an append whose
confirmation is lost, and a real Worker handler whose synchronous completion is
held while recipient actions publish newer content. Additional text fixtures exhaust
Reporter capacity and run short real retention windows, prove Task completion
without receipts and reuse capacity without restarting the Worker. They verify no approval or
resubmission after uncertainty, and no regression after late execution evidence.
Focused product/Host tests own input, capacity, publication and local conflict rules.

## Explicit Messages sending workload

`messages-send-100k` runs on the same two-process Preview composition with 1000
Workers (Demo 400, App A 300, App B 300), fixed CN inventory and text mode. App A
first sends 100000 recipients. Fifty subsequent 100-recipient Tasks run sequentially,
rotating applications, with the same Host: 105000 unique message identities and 51
Tasks cross both retired cumulative limits. Every Task uses product create/import/
approve and the original Task-plus-normalized-recipient identity algorithm.

Import is timed separately. The sum of sending/observation phases has a 900-second
budget; it is not a production SLA. Default ten-minute Host windows are unchanged.
Transient read-only observation failures are polled again within that same phase
deadline, using the existing five-second request timeout. Create, import and approve
mutations remain single-attempt; invalid responses and failed evidence fail immediately.
The runner continuously reads known IDs through results:load, receiver
acceptances:load and items:states in bounded batches. A successful Result must have
its matching receiving fingerprint, original Group/Worker/phone/time and terminal
Item tag 6. Missing/expired receiving evidence fails; the runner never reconstructs
acceptance from Results or a retained-message page. Each Task must become terminal
with exact sent count, zero failures and zero delivered/read/replied counts.

Public evidence contains counts, timings, identity digests, cache maxima, actual
process samples and send-attempt/duplicate diagnostics, never bodies or numbers.
Source acceptance, Result and Item witnesses are independent; they establish the
real Redis/HTTP/Worker path and simulated receiver acceptance, not external App
delivery. Process samples include RSS/threads and Linux FDs (Windows reports handles
instead). Full completion requires bounded caches, observation admission actually
skipped under capacity, no automatic callbacks and continued sending after the first
large Task. The proof does not claim fairness, concurrent Handler count, sustained
unbounded throughput, soak or improvement over another version.

```powershell
python integrations/scenario-coexistence/run_proof.py --build --scenario functional
python integrations/scenario-coexistence/run_proof.py --scenario pool-selection --port 18560
python integrations/scenario-coexistence/run_proof.py --scenario lifecycle --port 18540
python integrations/scenario-coexistence/run_proof.py --scenario messages-send-100k --port 18700
python integrations/scenario-coexistence/run_proof.py --scenario functional --root <extracted-preview-root> --port 18580
python integrations/scenario-coexistence/run_proof.py --scenario pool-selection --root <extracted-preview-root> --port 18600
```

When selected, PR `product_coexistence` consumes the
[verified Preview candidate](../../distribution/server/PREVIEW.md#verification) and runs
`functional` and `pool-selection` once each against the freshly extracted ZIP.
The shared-Worker restart uses the functional run's Server, Host and scope.
Pool selection starts a separate three-Group environment.
The same extracted ZIP also runs
one [Batch Checks workload](../../scenarios/batch-checks-jvm/README.md#配置新增检查项的端到端验收).
The first plain-text send on Demo must finish before the administrator updates
and activates a Batch Checks configuration on App A. After restarting only Server,
the same Messages request must return its original Task and unchanged result.
A fresh send must complete on a distinct Task and Item. The operator exercises
the saved check with a temporary loss of Worker eligibility. The safe
`phases.messages` receipt records identities without recipient numbers or text.
Each `functional` invocation checks documentation delivery against its supplied
frontend before running the business workload. Local source staging uses the
same runner. It compares GET responses
for `/docs`, `/docs/`, the documentation index, the first-task page and their
local scripts and styles with the supplied artifact. It checks the pages' build
identity and requires 404 for missing documentation resources. A successful check
records page and asset counts and the commit in `summary.documentation`, even if
a later business stage fails. A delivery failure sets `failedStage` to
`documentation`. Pool selection, lifecycle and load runs each report their own
business checks and can be invoked independently.
After common preparation succeeds, one proof failure does not skip
the others; ZIP execution additionally requires successful archive validation.
Cancellation stops further execution and any required failure still fails the job,
whose ordinary 20-minute limit is unchanged. The existing workflow accepts explicit
`workflow_dispatch` with scenario=messages-send-100k; it has a
40-minute job budget including preparation. Ordinary CI selects neither workload.
The product receipt `archive.json` records its SHA256, commit and producer
attempt. Artifacts contain safe summary.json, archive fingerprints and the sending workload
process-resources.jsonl. Raw logs, source
Properties, messages/replies and private phase records remain excluded. Small
scenario summaries retain `completedStages` and completed receipt checkpoints on
failure, plus `failedStage` and the exception type. Fixed labels distinguish supply
preconditions, US/ANY sends, receipts, exports and lifecycle steps. Remote exception
content stays private; diagnostics do not replay mutations or extend deadlines. Generic
monotonic Owner behavior remains owned by Redis Owner and Runtime Boundary.
Every invocation selects a fresh private inventory directory, even when reusing
an explicit output location. Host restarts within that invocation reuse its same
inventory; the interactive Preview instead keeps its persistent inventory.

## RPC Result memory proof

`run_rpc_result_proof.py` uses the same real Server/Worker Preview and a fresh
`test_*` scope. The default workload submits 10,000 raw RPC Items in batches of
100 through 200 directed Workers. It checks each returned identity and MD5
payload, retains actual receipts, and takes only unresolved IDs. Sampling records
Result HASH fields/bytes and Redis PING latency; the summary also records HTTP
batch latency and execution-resource memory. A stopped Worker produces an
unclaimed late Result, a 15-second test idle TTL expires it, and a new call on the
same Task proves continued operation. The production default remains seven days.

```powershell
python integrations/scenario-coexistence/run_rpc_result_proof.py --output build/rpc-result-memory --port 18730
python integrations/scenario-coexistence/run_rpc_result_proof.py --root <extracted-preview-root> --output build/rpc-result-zip-memory --port 18730
```

This explicit proof measures Result reclamation, not RPC Item cleanup, reliable
delivery, a capacity limit or a latency SLA. It does not run the large coexistence
workload or replace its business assertions.

## Task management read boundary

Product preparation creates an empty Task with appId through /api/v1/messages/tasks, retains its
Server identity, uploads UTF-8 recipients through recipients:import and explicitly
approves the confirmed count. No mutation is automatically retried; an unconfirmed
phase stops that workflow. Pool-selection and load worlds use this three-operation submission path. The
functional/lifecycle directed controls use public generic Task create/append/approve
for their distinct identity/Reporter assertions; mutation failures stop either path. Small worlds verify
the bounded business Result view against independent Item states and raw Results. Large
mixed worlds discover actually executed message IDs from retained Lab observations,
then use public results:load in batches of 100. The large text workload instead
derives its complete expected identity set from frozen Task inputs and point-reads
acceptance fingerprints; missing evidence fails rather than shrinking the expected set.
The UI's 100-row preview is never promoted to a full-task count. Quantities come
from common Project `tasks:stats` observations; Server Task queries independently
provide lifecycle state. The retired Campaign cache, asynchronous
submission queue and Messages metrics API are not proof inputs. The existing
three manual actions plus automatic delivered still require four committed receipt
facts per message. Boot also restarts Server and reads the same saved Task and reply.
