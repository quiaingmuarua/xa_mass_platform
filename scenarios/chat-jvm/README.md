# Console Chat

Open **Chat** at `/chat` after logging in to the [shared Scenario Preview](../../distribution/server/PREVIEW.md).
Preview starts independent Java Workers and a local fake HTTP model upstream. Each Worker reads its
own private Bearer credential. The fake uses the same incremental HTTP path as the Chat Worker.
The base and Consumer configurations leave `xa.mass.scenarios.chat.enabled` off by default.

## Conversations and turns

New conversations, messages and drafts live in the current tab's logged-in Console memory.
Switching conversations or visiting another Console page preserves their contents. Refresh,
logout or closing the tab clears them. One turn may generate at a time in each conversation.
The next turn includes at most eight completed question/answer pairs followed by one user message.
The UTF-8 limits are 4 KiB per user message and 32 KiB for the combined text. An incomplete or
stopped answer stays visible and its pair is omitted from subsequent requests.

The caller must have `chat.use` and access to the `chat` Project. `GET /api/v1/chat/catalog`
reports availability. The browser calls `POST /api/v1/chat/turns/{turnId}` with a fresh turn UUID
and `messages` containing only alternating user and assistant plain text. It renders successive
`data` events and accepts completion only after the Server has matched the final receipt.
`DELETE /api/v1/chat/turns/{turnId}` cancels an active turn for its original caller.
EOF and error events leave the answer incomplete.

## Data path and execution

The Scenario prepares one service-owned RPC Task on `chat-workers` using the authorized `any` Pool.
Redis stores ordinary scheduling identities and a one-turn opaque reference. The Server reserves
bounded memory for the request, authorizes submission, and transfers the messages only to a
WebSocket Command copy after checking the admitted Task, Item, Worker and current physical route.
An expired or reconnected Worker cannot claim the same turn again. Cancellation and deadline
release references to the input and stop the Worker upstream request.

Text deltas travel on the live connection. Before a terminal Worker Report enters the TASK evidence
lane, the Adapter checks the receipt's exact fields, digest and length against received
events. A fixed failure code and empty result ends the live turn immediately and follows
the ordinary execution failure path. The verified Chat Group rejects unmatched TASK and
SERVER replies, including late replies with damaged correlation.
The Server compares the bound token, sequence, UTF-8 byte count and SHA256 before acknowledging the
complete response. Neither chat text nor the upstream credential is a Redis input, result, or log field.
The current dispatch lease is five seconds from scheduling. Preview exercises bounded short
responses and explicit interruption through the [short SSE proof](../short-sse-jvm/README.md).

## Verification

The frontend covers the logged-in conversation store and incremental response handling. The
Preview browser acceptance drives an actual Chromium page and checks both Worker identities,
upstream authentication, first-event delivery, stop, logout and refresh. Its isolated Redis
command witness starts before submission and checks synthetic input, output, error and secret
markers. The receipt contains counts, Worker identities and verdicts. The original six transport and lifecycle
cases continue to run in [Runtime Boundary](../../doc/testing/proof-registry.md#runtime_boundary).
