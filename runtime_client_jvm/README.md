# Java Runtime client

This Java 21 library calls a running XA Mass Runtime over HTTP. An application supplies an origin and an access key per client. `me()` returns the user, role, permissions and scopes observed by the Server. The Server resolves the caller again on every protected request.

| API | Caller contract |
| --- | --- |
| `rpc()` | An administrator prepares a channel for its owner. Its authorized caller supplies the task ID, original message IDs, selectors and optional wait duration. The HTTP deadline allows the requested wait plus the configured client timeout. Omitting the wait reserves the Server's 60-second upper bound plus the client timeout. The four-argument `call` accepts an explicit total HTTP timeout. Results carry the per-message status and business payload. |
| `batchChecks()` | The caller creates a finite task, imports UTF-8 seed text, requests a quote, approves explicitly and exports the terminal CSV. Approval uses the import's Item count, the quote's seed count and amount, and a caller-owned debit request ID. |
| `operations()` | Named Runtime operations used alongside these flows, including Project task reads, credit adjustments and Worker observations. |

Callers with the Batch Checks configuration permission and Project access use `batchChecks().configuration()` to read the saved and effective documents. Pass the fingerprint from `saved.fingerprint` and the complete edited configuration to `saveConfiguration(expectedFingerprint, completeConfiguration)`. A stale fingerprint returns HTTP 409. Read again to reconcile concurrent edits or an unconfirmed save. A successful save returns `restartRequired` when the saved configuration differs from the running one.

Keep business correlation IDs across uncertain writes. An accepted RPC call can consume results before its HTTP response arrives. Each SDK write supplies its body once, including when the host JVM attempts a transport retry. `RuntimeApiException` exposes the HTTP status (zero if no complete response was received), available Server correlation and error fields, and whether a mutation may have taken effect. The caller decides how to reconcile with the original IDs. The [Server contract](../server_jvm/README.md#managed-task-call) and [Batch Checks contract](../scenarios/batch-checks-jvm/README.md#api-和-task-数据) define the wire and business behavior.

The Maven publication target for this workflow is `build/runtime-client-repository` in the workspace. The [standalone Java example](../examples/runtime-client/README.md) consumes the published artifact and runs individual steps against Preview.
