# Run an independent Java Worker and caller

Use the Server Runtime and SDK ZIPs from the same stable XA Mass Release
(4.15.0 or later). This example starts the packaged Runtime, registers fresh
resources through its public SDK and executes an application-defined invoice
Handler on two external Java processes.

## Run from an empty directory

Use Linux or macOS with JDK 21, Python 3.11+, GitHub CLI, unzip, a Redis 7+
client (`redis-cli`) and a private loopback Redis instance. The Gradle wrapper
downloads its distribution and ordinary third-party libraries. Every
`com.xa.mass` dependency resolves exclusively from the SDK's Maven repository.

```sh
repo=quiaingmuarua/xa_mass_platform
tag=v4.15.0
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
  --runtime-zip "$runtime" --sdk-zip "$sdk" --version "$version" --commit "$commit" \
  --runtime-sha256 "$(cut -d ' ' -f 1 "$runtime.sha256")" \
  --sdk-sha256 "$(cut -d ' ' -f 1 "$sdk.sha256")" \
  --redis-url redis://127.0.0.1:16379/0 --output summary.json
)
```

The runner unpacks both archives into a fresh directory, verifies their hashes,
version and commit, builds the included applications and compares the resolved
XA Mass JARs with the repository bytes. It starts the consumer profile with a
private SQLite control plane and an initial administrator. It removes its
processes, private files and exact Redis scope on exit. Inspect `summary.json`
for the stage, artifact identity, routing evidence and cleanup result.

## Follow the consumer code

1. `caller/src/main/java/nightly/RuntimeCaller.java` uses
   `com.xa.mass:xa-mass-runtime-client`. Its `provision` command registers a
   Group, creates a TARGET Pool over the Worker property `cohort`, binds a new
   Project, creates an operator with that Project grant, issues its key and
   prepares a raw RPC channel on behalf of that operator.
2. `worker/src/main/java/nightly/NightlyWorker.java` uses
   `com.xa.mass:xa-mass-java-worker`. Each Host installs `invoice.total` at
   startup, reports its own cohort and records its assigned Worker ID. The
   Handler sums integer amounts in minor units and records the nonce and total
   at the executing Host.
3. The caller's `execute` command uses the operator key and the registered
   event `extension.worker.invoice.total`. It verifies blue and amber routing
   against the observed IDs and Host records. It checks rejection of an admin
   operation and of a direct Worker ID selector on this channel. One invoice
   waits for the caller to release it, so the caller observes `not_observed`
   and then takes the completed result with its original message ID.

For your own application, put the Handler and input validation in the Worker
project and the business request and result interpretation in the caller
project. In the shipped layout both modules share the wrapper and resolve the
same Release version.
