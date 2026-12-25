# Java Runtime client

This Java 21 library calls a running XA Mass Runtime over HTTP. An application supplies an origin and an access key per client. `me()` returns the user, role, permissions and scopes observed by the Server. The Server resolves the caller again on every protected request.

| API | Caller contract |
| --- | --- |
| `rpc()` | An administrator prepares a channel for its owner. Its authorized caller supplies the task ID, original message IDs, selectors and optional wait duration. The HTTP deadline allows the requested wait plus the configured client timeout. Omitting the wait reserves the Server's 60-second upper bound plus the client timeout. The four-argument `call` accepts an explicit total HTTP timeout. Results carry the per-message status and business payload. |
| `batchChecks()` | The caller creates a finite task, imports UTF-8 seed text, requests a quote, approves explicitly and exports the terminal CSV. Approval uses the import's Item count, the quote's seed count and amount, and a caller-owned debit request ID. |
| `operations()` | Named Runtime operations for Group registration, Pool and Project creation, user creation and key issuance, Project Task reads, credit adjustments and Worker observations. |

An administrator can register a Group with `registerWorkerGroup`, create a Pool on it with
`createPool`, and authorize that Pool in a new Project with `createProject`. For an
existing editable Project, `updateProject` replaces both the Pool and unpooled Targeted
bindings. Include the bindings that should continue to apply in both lists.
Pool and Project creation require a writable control-plane database. Create a new operator
with its initial Project grants using `createUser`. An administrator calls `providerGroups()` and
`replaceWorkerGroups(userId, List.of(group))` separately, including for users with no Project.
An empty list revokes all groups. Read assignments from `me().workerGroupIds()`.
The deprecated boolean overloads can only echo an unchanged grant summary.
A caller with `users.manage` can then
use `issueAccessKey` once and pass that credential privately to the operator.
Each issuance replaces the user's previous key.

After an RPC call returns `not_observed`, use `rpc().take(taskId, originalMessageIds)` for
the outstanding IDs. It returns the same per-message results as `call` and consumes the
available entries. If either response is lost, the original execution or consumption may
already have committed. Preserve earlier receipts and the original IDs when reconciling.

Callers with the Batch Checks configuration permission and Project access use `batchChecks().configuration()` to read the saved and effective documents. Pass the fingerprint from `saved.fingerprint` and the complete edited configuration to `saveConfiguration(expectedFingerprint, completeConfiguration)`. A stale fingerprint returns HTTP 409. Read again to reconcile concurrent edits or an unconfirmed save. A successful save returns `restartRequired` when the saved configuration differs from the running one. To hot-activate the saved configuration without restarting the Runtime, call `activateConfiguration(expectedFingerprint)`: the Server verifies live host Group, Event, Pool, function and Matching query/refill dependencies before swapping the effective snapshot (returning HTTP 400 `ACTIVATION_DEPENDENCY_UNSATISFIED` without changing effective state when host resources are missing, or HTTP 409 when the saved file changed concurrently).

Keep business correlation IDs across uncertain writes. An accepted RPC call can consume results before its HTTP response arrives. Each SDK write supplies its body once, including when the host JVM attempts a transport retry. `RuntimeApiException` exposes the HTTP status (zero if no complete response was received), available Server correlation and error fields, and whether a mutation may have taken effect. The caller decides how to reconcile with the original IDs. The [Server contract](../server_jvm/README.md#managed-task-call) and [Batch Checks contract](../scenarios/batch-checks-jvm/README.md#api-和-task-数据) define the wire and business behavior.

For a Worker Group metadata change, `operations().workerGroups(ids)` reads the
current descriptors and `updateWorkerGroup` replaces all attributes and events.
Use `operations().pools()` to inspect the registered policy before provisioning.

An external Java application can resolve `com.xa.mass:xa-mass-runtime-client:<version>`
from the `repository/` directory of the extracted [SDK ZIP](../distribution/worker-sdk/README.md).
For a source build, the standalone Java example consumes the local publication from `build/runtime-client-repository`.
It runs [Batch Checks on local Preview](../examples/runtime-client/README.md#batch-checks-on-local-preview) and [raw RPC on an existing Any-enabled Project](../examples/runtime-client/README.md#raw-rpc-on-an-existing-any-enabled-project).
