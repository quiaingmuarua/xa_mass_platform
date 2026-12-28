# Run the independent Runtime consumers

Use the Server Runtime and SDK ZIPs from the same stable XA Mass Release
(4.16.0 or later for Provider access). Consumer A owns the RPC channel.
Provider B supplies Java Workers using its own access key and an
administrator grant for the invoice WorkerGroup. The original Java example
uses two Hosts. The v4.17 mixed acceptance adds six Java and three Android
identities in those Hosts' Group and runs two Batch Checks Tasks.

## Run from an empty directory

For the current local proof, install PostgreSQL 17 tools (`initdb`, `pg_ctl` and `psql`) and set `XA_TEST_PG_BIN` if the binaries are outside `/usr/lib/postgresql/17/bin`. Use Linux or macOS with JDK 21, Python 3.11+, GitHub CLI, unzip, a Redis 7+
client (`redis-cli`), Nginx with the HTTP auth request module, OpenSSL and a private loopback Redis instance. The Gradle wrapper
downloads its distribution and ordinary third-party libraries. Every
`com.xa.mass` dependency resolves exclusively from the SDK's Maven repository.

```sh
repo=quiaingmuarua/xa_mass_platform
tag=${XA_MASS_RELEASE_TAG:?select the matching published Runtime and SDK release}
version=${tag#v}
runtime="xa-mass-server-runtime-$version.zip"
sdk="xa-mass-worker-sdk-$version.zip"
gh release download "$tag" --repo "$repo" -p "$runtime" -p "$runtime.sha256" -p "$sdk" -p "$sdk.sha256"
shasum -a 256 -c "$runtime.sha256" "$sdk.sha256"
commit=$(gh api "repos/$repo/commits/$tag" --jq .sha)
unzip -q "$sdk"

# Example private Redis. Choose an unused loopback port.
(
redis_container=$(docker run --rm -d -p 127.0.0.1:16379:6379 redis:7.4.10)
trap 'docker stop "$redis_container" >/dev/null' EXIT
python3 "xa-mass-worker-sdk-$version/examples/independent-runtime/run.py" \
  --target local --runtime-zip "$runtime" --sdk-zip "$sdk" --version "$version" --commit "$commit" \
  --runtime-sha256 "$(cut -d ' ' -f 1 "$runtime.sha256")" \
  --sdk-sha256 "$(cut -d ' ' -f 1 "$sdk.sha256")" \
  --redis-url redis://127.0.0.1:16379/0 --output summary.json
)
```

The runner unpacks both archives into a fresh directory, verifies their hashes,
version and commit, builds the included applications and compares the resolved
XA Mass JARs with the repository bytes. It starts the consumer profile with a
temporary PostgreSQL 17 deployment and an initial administrator. The runner
closes its database cluster and removes its private files and exact Redis scope
on exit. Older releases use the runner shipped in their own SDK. Inspect `summary.json`
for the stage, artifact identity, routing evidence and cleanup result.
On a failed build, `diagnostics.gradle.failureKind` identifies a recognized
Gradle failure or reports `unknown` when the log provides insufficient evidence.
`failedTask` appears when Gradle explicitly identifies a known Caller or Worker
task. Both fields use fixed values.

## Run on a deployed Runtime

The `gcp` target builds the same SDK applications and starts both Hosts and
the caller on the runner. An administrator first enables one Provider Group,
registers `extension.worker.invoice.total`, creates a TARGET Pool with the
required Worker dimension `cohort` and selector `worker.invoice.target`,
and binds it on the existing raw RPC Project. Prepare A's channel with two
refill entries for this Pool, each with count 1 and target `{"cohort":["blue"]}`
or `{"cohort":["amber"]}`. Give consumer A access to that Project. Supply B
uses a separate account with `workers.provide`, no Projects and an explicit
grant for the Provider Group. Never use the Consumer credential for Prepare.

In the protected `release-preview-load` GitHub Environment set the secrets
`INDEPENDENT_CONSUMER_KEY` and `INDEPENDENT_PROVIDER_KEY` and the
`INDEPENDENT_DEPLOYMENT` variable. Use the version and full commit from the
deployed Runtime's release record. Example nonsecret coordinates:

```json
{
  "runtimeUrl":"https://staging.xamass.net",
  "workerUrl":"https://workers-staging.xamass.net",
  "version":"4.16.0",
  "gitCommit":"<40 lowercase hex characters from the deployed release>",
  "project":"staging-rpc",
  "group":"provider-java-workers",
  "pool":"provider-invoice",
  "rpcTaskId":"<Server-issued raw RPC channel ID>",
  "consumerUserId":"invoicer",
  "providerUserId":"invoices"
}
```

To run the original invoice example, dispatch **Public Runtime Acceptance**
from `main` with `mode=legacy` and `target=gcp`.
Each run downloads the deployment's pinned SDK, verifies its commit and
digest and uses two stable Worker aliases with new per-run message IDs.
From a trusted runner with the same three environment values and verified SDK:

```sh
python3 "xa-mass-worker-sdk-$version/examples/independent-runtime/run.py" \
  --target gcp --sdk-zip "$sdk" --version "$version" --commit "$commit" \
  --sdk-sha256 "$(cut -d ' ' -f 1 "$sdk.sha256")" --output summary.json
```

Only the public HTTPS and WSS endpoints are needed. Across serial runs the
stable Worker IDs and the RPC Task ID repeat, while run IDs and message IDs
differ. Each night the [mixed workload](#public-runtime-acceptance) exercises
the same invoice channel while the restricted Batch Checks Task waits for its
Android Worker. To run it manually, use `mode=nightly` with `target=local` for
an isolated Runtime or `target=gcp` for the deployment pin. The `legacy` mode
supports v4.15 locally and Provider-enabled releases from v4.16 on GCP.

## Follow the consumer code

1. `caller/src/main/java/nightly/RuntimeCaller.java` uses
   `com.xa.mass:xa-mass-runtime-client`. In the current local example its
   `provision` command registers the Group, creates a Project with an unpooled
   Targeted binding, and issues separate credentials to its Consumer and Provider.
2. `worker/src/main/java/nightly/NightlyWorker.java` uses
   `com.xa.mass:xa-mass-java-worker`. Each Host installs `invoice.total` at
   startup. It checks its Provider identity with the Runtime client, connects
   through the Java Worker SDK, reports its cohort and records its assigned Worker ID. The
   Handler sums integer amounts in minor units and records the nonce and total
   at the executing Host.
3. In local mode `bind` uses the provisioning administrator to observe both
   Hosts' exact Worker IDs in HOT scheduling state before the consumer can
   access the Group. The administrator creates a TARGET Pool over
   `cohort` and tries to prepare the channel for A. The
   Server rejects the unbound Pool with HTTP 400 and code 12001. The caller
   updates the same Project, retaining its original Targeted binding and adding
   the new Pool. Preparing the same supply now returns a channel ID.
   `summary.json` records these coordinates, both Host process IDs and the
   pre-binding Worker IDs under `onlineExtension`. The published v4.16.0
   example provisions its Pool and channel before starting the two Hosts.
4. The caller's `execute` command uses the operator key and the registered
   event `extension.worker.invoice.total`. It verifies blue and amber routing
   against the pre-binding Worker IDs in local mode and the observed HOT IDs
   in GCP mode. The deployed mixed run uses the canary for observations.
   The standalone GCP example requires explicit `runtime.view` on the
   observing caller. Both routes also check the Host receipts. The caller checks
   rejection of an admin operation and of a direct Worker ID selector. For
   the delayed invoice, the blue Handler records its Worker ID and invoice
   nonce on entry. A verifies that witness and checks that the Result is still
   `not_observed` while the Handler is waiting. A releases the Handler, takes
   the Result by its original message ID and verifies that a second take is empty.
   The execution receipt records these checks under `pendingWhileHandlerHeld`
   and `delayedTakeVerified`.

For your own application, put the Handler and input validation in the Worker
project and the business request and result interpretation in the caller
project. In the shipped layout both modules share the wrapper and resolve the
same Release version.

## Public Runtime Acceptance

The v4.17 hybrid workload runs the invoice sequence while a second consumer
waits for a particular Android App to return. Eight Java Hosts advertise
`checkProfile=ordinary`. Three independent App sandboxes join the same Provider
Group. Only lab2 advertises `restricted`, and lab1/lab3 advertise `decoy`.
The invoice channel keeps its two stable aliases blue and amber. All eleven
Hosts publish their own ready receipt. The Caller checks the exact IDs and
properties against live network and scheduling observations. In the isolated
mixed run a separate observer has only `runtime.view` and `console.view`.
The Batch Checks consumer must get a 403 on global Worker preview and
continues to own all Tasks, debits and exports. The observer verifies
network and scheduling states with private properties redacted. The provisioning identity verifies all eleven live
`checkProfile` values during initial registration and after the restricted
App returns. It is absent from the Task, debit and export phases. The
`fleet-ready` and `fleet-restored` receipts record the two caller IDs, the
denial and the verified profile count. The deployed canary needs both
`platform.use` and `runtime.view` for full Worker observations.

The operator creates two finite Tasks under one `provider-registration` check,
because each Task freezes its selector at creation. With lab2 stopped, the
ordinary Task completes on eligible Java Hosts while the original restricted
Items stay active without Results. On recovery, lab2 handles those Items on its
original Worker ID. The Caller checks the two Tasks' original debit transactions,
three full CSVs per Task, raw Results and the per-Host execution journals.
The simple `registration-v1` check accepts synthetic E.164 numbers and marks
the ones ending in an even digit as registered. Numbers and raw receipts stay
in the run's private work directory.

For one-time deployment preparation, run the extracted caller application's
`inspect-registration` and then `configure-registration` command with
`XA_NIGHTLY_URL`, `XA_NIGHTLY_GROUP` and `XA_NIGHTLY_ADMIN_KEY_FILE`. Set
`XA_NIGHTLY_SETUP_SNAPSHOT` on inspection to a new file in a private directory
to retain the original Group, Pool and configuration fingerprints. The setup
preserves existing Group events, attributes and checks, saves the complete
configuration against the observed fingerprint, and verifies activation.
If an unrelated pending configuration exists it stops before writing.
In the isolated fixture the operator also checks that an unactivated check
rejects creation. Public setup uses the administrator credential and the next
protected run independently reads the effective catalog with its existing
Batch Checks operator key before creating a Task.
