import { createHash } from "node:crypto";
import { afterEach, expect, it, vi } from "vitest";
import { chatApi } from "@/chat/source";
import { OPERATOR_A, devKey } from "./identity-fixture";

afterEach(() => vi.unstubAllGlobals());
const key = "round-1";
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
    { headers: { "Content-Type": "text/event-stream; charset=UTF-8" } }
  );
}

it("decodes UTF-8 split across chunks and uses the login's captured Bearer for streaming and cancellation", async () => {
  const wire =
    ": admitted\r\n\r\n" +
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
  const append = vi.fn();
  const signal = new AbortController().signal;
  await api.stream(key, request, signal, append);
  expect(append.mock.calls).toEqual([["蓝"], ["\n🙂"]]);
  const bearer = "Bearer " + devKey(OPERATOR_A.userId);
  expect(fetcher.mock.calls[0]).toMatchObject([
    "/api/v1/chat/turns/round-1",
    {
      signal,
      method: "POST",
      body: JSON.stringify({ messages: request }),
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
  event("data", { seq: 1, data: "prefix" }),
  event("data", { seq: 2, data: "gap" }),
  event("data", { seq: 1, data: "prefix" }) +
    event("complete", { lastSeq: 2, bytes: 6, sha256: "a".repeat(64), workerId: "w" }),
  event("error", { reason: "deadline" })
])("rejects truncated, out-of-order or unconfirmed streams", async (wire) => {
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => fakeResponse([new TextEncoder().encode(wire)]))
  );
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      key,
      request,
      new AbortController().signal,
      () => {}
    )
  ).rejects.toThrow();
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
