# Internal short SSE Scenario

This source workload connects an HTTP caller, a scheduled Java Worker and a
controlled SSE upstream. The caller uses the Scenario's HTTP endpoint on a
single local Runtime. The Java Worker lives in a separate process, prepares its
identity and uses the real WebSocket Adapter. The proof assembly and Worker
launcher live outside the production Boot and SDK distributions.

The Worker uses [JavaWorker.createStreaming](../../transport/java-worker/README.md#streaming-worker)
for execution, cancellation and receipts. The fixture supplies HTTP and the
literal SSE decoder. Its Worker source set admits only those two source files.
The boundary task rejects XA LLM on the Server compile, application and proof
classpaths and its Host on the Worker classpath. The process writes the prepared
ID and the caller checks Runtime scheduling state before sending a request.

## Java consumption example

[ShortSseConfiguration](src/main/java/com/xa/mass/shortsse/ShortSseConfiguration.java)
imports the [Server streaming contract](../../server_jvm/README.md#local-streaming-rpc)
for one ordinary event on `short-sse-workers`.
[ShortSseController](src/main/java/com/xa/mass/shortsse/ShortSseController.java)
submits a fresh Item on the prepared Task with a five-second TTL.
[ShortSseResponse](src/main/java/com/xa/mass/shortsse/ShortSseResponse.java)
flushes one event per synchronous callback and writes the final event only
after `consume` verifies the Result. The controller holds the execution open
through that write. Only the source test assembly intercepts bound data or
terminal Reports to inject faults.

## Call and execution

1. An administrator registers the proof Group and its event
   `extension.worker.sse.proxy`, enables the `any` Pool, grants the Project
   access to it and prepares a raw RPC channel for its owner. The Worker is
   online before the call. Group selection uses `worker.any`.
2. The caller supplies its Bearer access key to
   `POST /api/v1/internal/short-sse/{callId}`. Use a fresh UUID for the call.
   The Server assigns each admission its own Item message ID and returns it
   in `X-XA-Message-Id`. The JSON body contains `taskId` and `source`. The Worker resolves
   the source name only under the upstream origin configured when it starts.
3. The Server checks raw Task ownership and selector admission. Before
   scheduling the Item it registers one bounded, in-memory session with a
   private stream ID. At physical delivery, the Adapter binds the first
   eligible Command to the verified connection. Server checks its original
   forward through the Kernel routing codec against the registered Task, Item,
   Worker, Group and event. Another dispatch attempt or a replacement connection cannot take
   it over. A caller facing uncertain submission retains the original message
   ID for reconciliation.
4. The Worker sends one data report per complete UTF-8 SSE event while its
   Handler is still executing. The Server accepts contiguous sequence numbers
   starting at one. The Scenario flushes a `data` event containing `seq` and
   `data` to the caller for each admitted report. Multiline SSE data uses LF
   between its data lines. No per-chunk Redis record is created.
5. The Worker returns a small receipt by the ordinary TASK Result path. The
   [Server's shared Result probe](../../server_jvm/README.md#managed-task-call)
   hands the Result to this request's writer. Each writer waits on its own
   condition under the shared capacity lock. Closing the session unregisters
   that consumer even if submission has not yet returned. A successful `complete`
   event requires the bound stream ID, contiguous flushed sequence, total
   bytes and SHA256 to match. The hash covers the concatenated UTF-8 data
   strings. Failure produces an `error` event when the response is still
   writable. EOF without a `complete` event is incomplete, including after a
   prefix was delivered.
6. The same caller may send `DELETE /api/v1/internal/short-sse/{callId}` to
   close the session and cancel the upstream on the original connection.
   A write error, lost route or deadline also ends the stream. Subsequent
   Worker availability and the original Item state are separate observations.

In `slowReadAndCancel`, the caller also disconnects directly from the servlet
without DELETE. The controlled upstream continues writing until cancellation
closes the request. A test gate delays Handler exit after abort. The Worker
must stay held with no failure Report until the gate opens. The next call on
this Worker must deliver its first data before the original Command deadline.
A negative control drops the actual failure Report and observes expiry instead.
Each `executionRecovery` row records caller-relative timings, including when the
fixture observed the exit Report. The original deadline is epoch milliseconds.

The sequence-gap fault can race a producer that has already completed. A late
success after the receiver leaves is discarded. A cancelled producer may instead
send a valid failure. The fixture records `gapReport` and waits for the sole
Worker to be due again before starting the independent missing-tail fault.

The shared dispatch deadline is five seconds **from the scheduling round**.
The Worker uses the remaining budget for upstream I/O and shutdown. Sessions
waiting for a bind expire after ten seconds. At most 64 calls can be active.
An event is limited to 32 KiB of UTF-8 data, with a 64-byte queue charge per
event. Per-stream and aggregate queue budgets are 64 KiB and 256 KiB
respectively and include the frame currently being written. Overflow fails
the affected call. A blocked writer keeps its call slot and in-flight bytes
until it exits. Administrator-only `GET /api/v1/internal/short-sse/metrics`
reports active sessions, reserved call slots, high-water marks, overflows, duplicate bind
rejections and final receipts observed.

## Verification

Run from the repository root with real Redis available for the boundary task.
Install the Python dependencies from `distribution/server/requirements-preview.txt`.
Set `XA_MASS_PYTHON_EXECUTABLE` to the interpreter path if it differs from `python3`.

```shell
./gradlew :scenarios:short-sse-jvm:test
./gradlew :scenarios:short-sse-jvm:shortSseBoundaryTest
```

The source proof uses an independent HTTP caller and a streaming proxy. The
upstream waits for the caller to observe the first event before it proceeds.
Five further cases exercise interleaved UTF-8 framing, authorization and
binding, slow writes and cancellation, reconnection and receipt integrity,
and deadline cleanup. The test uses an isolated Redis scope and leaves a
separate JUnit result for each of the six cases. See [Runtime Boundary](../../doc/testing/proof-registry.md#runtime_boundary).
