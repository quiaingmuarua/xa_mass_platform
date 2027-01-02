import { afterEach, expect, it, vi } from "vitest";
import { authenticate } from "@/current-user";
import { HttpOriginError } from "@/task-caller";
import { createChatSession } from "@/llm/chat/session";
import { sampleCalls } from "@/llm/usage/preview";
import { requestFailure } from "@/llm/chat/gateway";
import { chatApi } from "@/llm/chat/source";
import { llmIdentity, loginError } from "@/llm/identity";
import { workspaceRequest } from "@/llm/shared/api";
import { OPERATOR_A, devKey } from "../../../frontend/tests/identity-fixture";

afterEach(() => vi.unstubAllGlobals());
import type { Diagnostics } from "@/llm/chat/source";
const model = "google/models/gemini-flash-latest";
const secret = "xllm_" + "a".repeat(43);
const task = (trace: Diagnostics = {}) => ({
  steps: [trace],
  tools: [],
  protocol: "anthropic_messages" as const,
  secret,
  authorization: "revision"
});
const request = [{ role: "user" as const, content: "第一问" }];
it("keeps the message identity and safe recovery guidance on HTTP 404", async () => {
  const trace: Diagnostics = {};
  const response = new Response("private upstream content", {
    status: 404,
    headers: { "x-xa-message-id": "msg-missing" }
  });
  const text = vi.fn();
  vi.stubGlobal(
    "fetch",
    vi.fn(async () => response)
  );
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      model,
      request,
      new AbortController().signal,
      trace,
      text,
      undefined,
      "personal",
      "direct",
      task(trace)
    )
  ).rejects.toThrow(/HTTP 404.*上游请求名/);
  expect(trace).toMatchObject({ status: 404, messageId: "msg-missing" });
  expect(text).not.toHaveBeenCalled();
  expect(vi.mocked(fetch)).toHaveBeenCalledOnce();
});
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

const start = event("message_start", {
  type: "message_start",
  message: { model: "gemini-flash", usage: { input_tokens: 7 } }
});
const delta =
  event("content_block_start", {
    type: "content_block_start",
    index: 0,
    content_block: { type: "text", text: "" }
  }) +
  event("content_block_delta", {
    index: 0,
    type: "content_block_delta",
    delta: { type: "text_delta", text: "你好" }
  });
const end =
  event("content_block_stop", { type: "content_block_stop", index: 0 }) +
  event("message_delta", {
    type: "message_delta",
    delta: { stop_reason: "end_turn" },
    usage: { output_tokens: 2 }
  }) +
  event("message_stop", { type: "message_stop" });
function install(wire: string) {
  const bytes = new TextEncoder().encode(wire);
  const response = fakeResponse(Array.from(bytes, (n) => new Uint8Array([n])));
  response.headers.set("X-XA-Worker-Id", "worker");
  response.headers.set("X-XA-Provider", "host%20b/p1");
  response.headers.set("X-XA-Preferred-Provider", "host-a/p1");
  response.headers.set("X-XA-Selection", "borrowed");
  const fetcher = vi.fn(async (_url: string, _options: RequestInit) => response);
  vi.stubGlobal("fetch", fetcher);
  return fetcher;
}
it("distinguishes platform entry denial from a revoked login, missing grant or disabled catalog", async () => {
  const deny = (status: number, code?: number) =>
    vi.stubGlobal("fetch", async () =>
      Response.json({ code, message: "private" }, { status })
    );
  const login = () => authenticate(devKey("1001")).catch(loginError);
  const api = chatApi(OPERATOR_A, "/api");
  const session = createChatSession(api);
  const signal = new AbortController().signal;
  deny(403, 18023);
  expect(await login()).toBe(HttpOriginError.hint);
  await session.load();
  expect(session.availability.value).toBe("unavailable");
  expect(session.catalogError.value).toBe(HttpOriginError.hint);
  await expect(
    workspaceRequest("/api/v1/llm", signal, "/keys", undefined, OPERATOR_A)
  ).rejects.toMatchObject({ permissionDenied: false, message: HttpOriginError.hint });
  await expect(
    api.stream(
      model,
      request,
      signal,
      {},
      vi.fn(),
      undefined,
      "personal",
      "direct",
      task()
    )
  ).rejects.toThrow(HttpOriginError.hint);
  deny(403);
  await session.load(true);
  expect(session.catalogError.value).toContain("无权读取模型目录");
  expect(await login()).toContain("权限");
  deny(404);
  await session.load(true);
  expect(session.availability.value).toBe("disabled");
  deny(401);
  expect(await login()).toContain("已撤销");
  const expired = await authenticate({
    userId: "1001",
    provider: "github",
    instance: "a".repeat(43),
    csrf: "b".repeat(43),
    expiresAt: 0
  }).catch(loginError);
  expect(expired).toBe("登录已失效，请重新登录。");
  session.dispose();
});
it.each([
  ["channel_required", "选择获准的渠道"],
  ["model_not_granted", "用户组的模型范围"],
  ["group_disabled", "用户组已停用"],
  ["unknown", "请求被拒绝"]
])("explains access failure %s without reading upstream errors", async (code, hint) => {
  const fetcher = vi.fn(
    async () =>
      new Response("private body", {
        status: 403,
        headers: { "X-XA-Access-Reason": code }
      })
  );
  vi.stubGlobal("fetch", fetcher);
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      model,
      request,
      new AbortController().signal,
      {},
      vi.fn(),
      undefined,
      "personal-1",
      "direct",
      task()
    )
  ).rejects.toThrow(hint);
  expect(fetcher).toHaveBeenCalledTimes(1);
});

it("explains an oversized request without echoing an upstream body or retrying", async () => {
  const fetcher = vi.fn(async () => new Response("private detail", { status: 413 }));
  vi.stubGlobal("fetch", fetcher);
  const trace: Diagnostics = {};
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      model,
      request,
      new AbortController().signal,
      trace,
      vi.fn(),
      undefined,
      "personal-1",
      "direct",
      task(trace)
    )
  ).rejects.toThrow(/^HTTP 413 .*新建会话/);
  expect(trace.status).toBe(413);
  expect(fetcher).toHaveBeenCalledTimes(1);
});
it("projects optional model makers for visible model IDs only", async () => {
  const catalog = {
    enabled: true,
    models: [model],
    defaultModel: model,
    playgroundModels: [model]
  };
  const read = (makers?: Record<string, string>) => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => Response.json({ ...catalog, modelProviders: makers }))
    );
    return chatApi(OPERATOR_A, "/api").catalog(new AbortController().signal);
  };
  expect((await read())?.modelProviders).toBeUndefined();
  expect((await read({ [model]: "Example" }))?.modelProviders?.[model]).toBe("Example");
  await expect(read({ hidden: "private" })).rejects.toThrow("模型目录无效");
});
it("uses the captured Bearer and parses native SSE across UTF-8 boundaries", async () => {
  const fetcher = install(start + event("ping", { type: "ping" }) + delta + end);
  const trace: Diagnostics = {};
  const text = vi.fn();
  await chatApi(OPERATOR_A, "/api").stream(
    model,
    request,
    new AbortController().signal,
    trace,
    text,
    "conv-1",
    "personal-1",
    "direct",
    task(trace)
  );
  const [url, options] = fetcher.mock.calls[0]!;
  expect(url).toBe(location.origin + "/api/v1/llm/v1/messages");
  const headers = new Headers(options.headers);
  expect(headers.has("X-XA-Consumption-Key-Id")).toBe(false);
  expect(headers.has("x-api-key")).toBe(false);
  expect(headers.get("X-XA-Expected-Key-Id")).toBe("personal-1");
  expect(headers.get("X-XA-Expected-Authorization")).toBe("revision");
  expect(options).toMatchObject({ credentials: "omit", redirect: "error" });
  expect(new Headers(options.headers).get("X-XA-Expected-Channel")).toBe("direct");
  expect(new Headers(options.headers).get("authorization")).toBe("Bearer " + secret);
  expect(new Headers(options.headers).get("x-xa-session-id")).toBe("conv-1");
  expect(JSON.parse(String(options.body))).toMatchObject({
    messages: [{ role: "user", content: [{ type: "text", text: "第一问" }] }],
    model,
    stream: true
  });
  expect(text).toHaveBeenCalledWith("你好");
  expect(trace).toMatchObject({
    messageId: "item-1",
    responseModel: "gemini-flash",
    workerId: "worker",
    preferredProvider: "host-a/p1",
    provider: "host b/p1",
    selection: "borrowed",
    stopReason: "end_turn",
    inputTokens: 7,
    outputTokens: 2
  });
});
it.each([
  start + delta,
  start + delta + event("error", { type: "error", error: { type: "api_error" } }),
  delta + end,
  start + event("message_stop", { type: "message_stop" })
])("does not accept a broken stream %#", async (wire) => {
  install(wire);
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      model,
      request,
      new AbortController().signal,
      {},
      vi.fn(),
      undefined,
      "personal-1",
      "direct",
      task()
    )
  ).rejects.toThrow();
});

it("never falls back to platform authentication for a missing selection", async () => {
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  await expect(
    chatApi(OPERATOR_A, "/api").stream(
      model,
      request,
      new AbortController().signal,
      {},
      vi.fn()
    )
  ).rejects.toThrow("个人 API Key");
  expect(fetcher).not.toHaveBeenCalled();
});

it("rechecks current grants after denial without resending the write or logging out a later login", async () => {
  vi.stubEnv("VITE_RUNTIME_DATA_SOURCE", "api");
  const key = devKey("1001");
  const me = (projectIds: string[]) =>
    Response.json({
      role: {
        id: "member",
        label: "Member",
        permissions: ["chat.use"],
        projectScope: "assigned",
        taskScope: "own",
        home: "/llm/"
      },
      userId: "1001",
      displayName: "Member",
      projectIds
    });
  let resolve!: (value: Response) => void;
  let seen!: () => void;
  const started = new Promise<void>((resolve) => {
    seen = resolve;
  });
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(me(["chat"]))
    .mockResolvedValueOnce(Response.json({ code: 12013 }, { status: 403 }))
    .mockImplementationOnce(
      () =>
        new Promise<Response>((r) => {
          resolve = r;
          seen();
        })
    )
    .mockResolvedValueOnce(me(["chat"]));
  vi.stubGlobal("fetch", fetcher);
  try {
    await llmIdentity.login(key);
    const operation = workspaceRequest(
      "/api/v1/llm",
      new AbortController().signal,
      "/keys",
      { name: "once" }
    );
    await started;
    llmIdentity.logout();
    await llmIdentity.login(key);
    resolve(me([]));
    await expect(operation).rejects.toMatchObject({ status: 403 });
    expect(llmIdentity.requireCurrent().projectIds).toEqual(["chat"]);
    expect(
      fetcher.mock.calls.filter(([, init]) => init.method === "POST")
    ).toHaveLength(1);
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
      "/api/v1/me",
      "/api/v1/llm/keys",
      "/api/v1/me",
      "/api/v1/me"
    ]);
  } finally {
    vi.unstubAllEnvs();
    llmIdentity.logout();
  }
});

it("confirms exactly the browser delivery and debit, with only a single delayed read", async () => {
  const step: Diagnostics = { messageId: "r1" };
  const call = {
    ...sampleCalls([model])[0],
    model,
    consumptionKeyId: "chosen",
    requestedApiProvider: "direct",
    actualApiProvider: "direct",
    entrypoint: "responses",
    messageId: "r1",
    outcome: "completed",
    reason: "",
    tokens: { input: 282, output: 30, cacheRead: 640, cacheCreation: 0 },
    submitted: true,
    receiptVerified: true,
    nativeStop: true,
    terminalWritten: true,
    writeFailed: false
  };
  const api = chatApi(OPERATOR_A, "/api");
  const read = () =>
    api.reconcile!(
      step,
      "chosen",
      model,
      "direct",
      "openai_responses",
      new AbortController().signal
    );
  const page = (changes?: Partial<typeof call>) =>
    Response.json({
      snapshot: "s",
      gap: false,
      rows: changes
        ? [
            {
              callId: "u1",
              call: { ...call, ...changes },
              price: { revision: 1 },
              consumptionPricing: "priced",
              pricing: "priced",
              debitStatus: "charged",
              debitedPoints: "0.013"
            }
          ]
        : []
    });
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(page({ entrypoint: "native" }))
    .mockResolvedValueOnce(page({ messageId: "other" }))
    .mockResolvedValueOnce(page())
    .mockResolvedValueOnce(page({}));
  vi.stubGlobal("fetch", fetcher);
  await read();
  expect(step.lookup).toBe("mismatch");
  await read();
  expect(step.debited).toBeUndefined();
  expect(step.verified).toBeUndefined();
  await read();
  expect(step).toMatchObject({
    verified: true,
    debited: "0.013",
    ordinaryInput: 282,
    inputTokens: 922,
    cacheRead: 640
  });
  expect(fetcher).toHaveBeenCalledTimes(4);
  expect(
    fetcher.mock.calls.every(
      ([url, options]) =>
        url.endsWith("/usage/history?scope=me&messageId=r1") && !options.body
    )
  ).toBe(true);
  for (const changes of [
    { submitted: false },
    { actualApiProvider: "unrelated" },
    { nativeStop: false },
    { receiptVerified: false },
    { terminalWritten: false },
    { writeFailed: true }
  ]) {
    fetcher.mockResolvedValueOnce(page(changes));
    await read();
    expect(step.verified).toBe(false);
  }
  for (const [outcome, reason, failure] of [
    ["timeout", "binding", "binding"],
    ["timeout", "execution", "timeout"],
    ["upstream_error", "upstream_http", "upstream"],
    ["rejected", "access", "admission"],
    ["interrupted", "disconnect", "stream"]
  ] as const) {
    fetcher.mockResolvedValueOnce(page({ outcome, reason }));
    await read();
    expect(step).toMatchObject({ verified: false, failure });
  }
  expect(requestFailure(new Response(null, { status: 504 })).message).toContain(
    "请求超时"
  );
});
