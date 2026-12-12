import { createHash } from "node:crypto";
import { afterEach, expect, it, vi } from "vitest";
import { chatApi } from "@/llm/chat/source";
import { OPERATOR_A, devKey } from "../../../frontend/tests/identity-fixture";

afterEach(() => vi.unstubAllGlobals());
const key = "round-1";
const model = "qwen3-1.7b";
const request = [{ role: "user" as const, content: "第一问" }];
const event = (name: string, data: unknown) =>
  "event: " + name + "\r\ndata: " + JSON.stringify(data) + "\r\n\r\n";

function fakeResponse(chunks: Uint8Array[]) {
  return new Response(
    new ReadableStream<Uint8Array>({
      start(controller) {
        for (const chunk of chunks) controller.enqueue(chunk);
        controller.close();
      }
    }),
    {
      headers: {
        "Content-Type": "text/event-stream; charset=UTF-8",
        "X-XA-Message-Id": "item-1"
      }
    }
  );
}

it("decodes UTF-8 split across chunks and uses the login's captured Bearer for streaming and cancellation", async () => {
  const wire =
    ": admitted\r\n\r\n" +
    event("trace", { stage: "admitted", atMs: 1 }) +
    event("trace", { stage: "worker_bound", atMs: 4, workerId: "a" }) +
    event("trace", {
      stage: "upstream_response",
      atMs: 8,
      workerId: "a",
      provider: "provider-b",
      status: 200
    }) +
    "event: trace\r\ndata: {bad diagnostic\r\n\r\n" +
    event("data", { seq: 1, data: "蓝" }) +
    event("data", { seq: 2, data: "\n🙂" }) +
    event("complete", {
      lastSeq: 2,
      bytes: 8,
      sha256: createHash("sha256").update("蓝\n🙂").digest("hex"),
      workerId: "a"
    });
  const bytes = new TextEncoder().encode(wire);
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(fakeResponse([...bytes].map((x) => new Uint8Array([x]))))
    .mockResolvedValueOnce(new Response(null, { status: 204 }));
  vi.stubGlobal("fetch", fetcher);
  const api = chatApi(OPERATOR_A, "/api");
  const observe = vi.fn();
  const signal = new AbortController().signal;
  await expect(api.stream(key, model, request, signal, observe)).resolves.toEqual({
    workerId: "a",
    lastSeq: 2,
    bytes: 8,
    sha256: createHash("sha256").update("蓝\n🙂").digest("hex")
  });
  expect(observe.mock.calls).toEqual([
    [{ type: "http", status: 200, messageId: "item-1" }],
    [{ type: "trace", frame: { stage: "admitted", atMs: 1 } }],
    [{ type: "trace", frame: { stage: "worker_bound", atMs: 4, workerId: "a" } }],
    [
      {
        type: "trace",
        frame: {
          stage: "upstream_response",
          atMs: 8,
          workerId: "a",
          provider: "provider-b",
          status: 200
        }
      }
    ],
    [{ type: "data", seq: 1, text: "蓝" }],
    [{ type: "data", seq: 2, text: "\n🙂" }]
  ]);
  const bearer = "Bearer " + devKey(OPERATOR_A.userId);
  expect(fetcher.mock.calls[0]).toMatchObject([
    "/api/v1/chat/turns/round-1",
    {
      signal,
      method: "POST",
      body: JSON.stringify({ model, messages: request }),
      headers: { Authorization: bearer }
    }
  ]);
  await api.cancel(key);
  expect(fetcher.mock.calls[1]).toMatchObject([
    "/api/v1/chat/turns/round-1",
    { method: "DELETE", headers: { Authorization: bearer } }
  ]);
});

it.each([
  [event("data", { seq: 1, data: "prefix" }), "stream_eof"],
  [event("data", { seq: 2, data: "gap" }), "invalid_stream"],
  [
    event("data", { seq: 1, data: "prefix" }) +
      event("complete", {
        lastSeq: 2,
        bytes: 6,
        sha256: "a".repeat(64),
        workerId: "w"
      }),
    "invalid_stream"
  ],
  [event("error", { reason: "upstream_failed" }), "upstream_failed"]
])("distinguishes truncated, invalid and failed streams", async (wire, reason) => {
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => fakeResponse([new TextEncoder().encode(wire)]))
  );
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      key,
      model,
      request,
      new AbortController().signal,
      () => {}
    )
  ).rejects.toMatchObject({ reason });
});

it("observes the HTTP status of a turn rejected before admission", async () => {
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => new Response(null, { status: 429 }))
  );
  const observe = vi.fn();
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      key,
      model,
      request,
      new AbortController().signal,
      observe
    )
  ).rejects.toMatchObject({ status: 429 });
  expect(observe).toHaveBeenCalledWith({ type: "http", status: 429, messageId: null });
});

it("requires both the chat permission and the project for the Console route", async () => {
  const { routeAllowed } = await import("@/router/access");
  const { developmentRoles } = await import("@/development-users");
  const operator = developmentRoles.find((role) => role.id === "operator")!;
  const access = {
    ...operator,
    permissions: [...operator.permissions, "chat.use" as const]
  };
  const user = { ...OPERATOR_A, projectIds: ["chat"], access };
  const route = { meta: { permission: "chat.use" as const }, query: {} };
  expect(routeAllowed(user, route)).toBe(true);
  expect(routeAllowed({ ...user, projectIds: [] }, route)).toBe(false);
  expect(routeAllowed({ ...user, access: operator }, route)).toBe(false);
});
