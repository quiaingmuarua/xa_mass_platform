import { afterEach, expect, it, vi } from "vitest";
import { createOpenAI } from "@ai-sdk/openai";
import { createAnthropic } from "@ai-sdk/anthropic";
import { tool, type ModelMessage } from "ai";
import { z } from "zod";
import { runAgent } from "@/llm/chat/agent";
import { parseData, exampleData } from "@/llm/chat/data-tools";
import { execute } from "@/llm/chat/gateway";
import { reply } from "@/llm/chat/mock";
import type { TaskOptions, Diagnostics } from "@/llm/chat/source";
import { createChatSession } from "@/llm/chat/session";
import { diagnostics } from "@/llm/chat/report";
import { playgroundStorage, setSessionAccessKey } from "@/access-session";

afterEach(() => {
  vi.unstubAllGlobals();
  setSessionAccessKey(null);
  sessionStorage.clear();
});

function events(parts: string[], step = 1) {
  return new Response(parts.join(""), {
    headers: { "content-type": "text/event-stream", "x-xa-message-id": "m" + step }
  });
}
const messages = [{ role: "user" as const, content: "check rows" }];
const secret = "xllm_" + "P".repeat(43);

it("reports client failure independently from verified delivery without copying private fields", () => {
  const id = crypto.randomUUID();
  const step: Diagnostics = {
    messageId: id,
    verified: true,
    status: 200,
    failure: "protocol_decode",
    omittedArguments: true,
    settlement: secret,
    responseModel: "private"
  };
  const result = diagnostics(
    {
      id: 1,
      model: "flash",
      protocol: "openai_responses",
      channel: "ark",
      sessionId: "private",
      keyId: "private",
      draft: "private",
      turns: [],
      data: [{ user: "private" }]
    },
    {
      id: "local",
      agent: true,
      model: "flash",
      trace: step,
      steps: [step],
      status: "incomplete",
      reason: secret,
      prompt: "private",
      reply: "private",
      tools: [{ id: "private", name: "private", input: secret, output: "private" }]
    }
  );
  expect(result).not.toMatch(/private|xllm_/);
  expect(JSON.parse(result)).toMatchObject({
    failureStage: "protocol_decode",
    clientResult: "incomplete",
    toolExecutions: 0,
    modelCalls: 1,
    steps: [
      { messageId: id, platformDelivery: "confirmed", omittedInitialArguments: true }
    ]
  });
});

it.each(["anthropic_messages", "openai_responses"] as const)(
  "runs native parallel calls in the browser on %s",
  async (protocol) => {
    const steps: Diagnostics[] = [{}];
    const history = vi.fn();
    const task: TaskOptions = {
      history,
      protocol,
      secret,
      authorization: "v",
      maxOutputTokens: 800,
      steps,
      tools: [],
      data: parseData(exampleData)
    };
    const bodies: Record<string, unknown>[] = [];
    const send = vi.fn(async (url: string, init: RequestInit) => {
      const h = new Headers(init.headers);
      expect(init).toMatchObject({
        credentials: "omit",
        redirect: "error",
        method: "POST",
        cache: "no-store"
      });
      expect(url).toBe(
        location.origin +
          "/api/v1/llm/v1/" +
          (protocol === "anthropic_messages" ? "messages" : "responses")
      );
      expect(h.get("Authorization")).toBe("Bearer " + secret);
      expect(h.has("x-api-key") || h.has("x-xa-login")).toBe(false);
      expect(h.get("X-XA-Session-Id")).toBe("same");
      expect(h.get("X-XA-Expected-Key-Id")).toBe("personal");
      expect(h.get("X-XA-Expected-Channel")).toBe("shared");
      expect(h.get("X-XA-Expected-Authorization")).toBe("v");
      const data = JSON.parse(String(init.body));
      expect(
        data[protocol === "openai_responses" ? "max_output_tokens" : "max_tokens"]
      ).toBe(800);
      if (protocol === "openai_responses")
        expect(data).toMatchObject({ store: false, stream: true });
      bodies.push(data);
      return events(
        reply(data, protocol, bodies.length).map((e) => {
          const wire = e.slice(e.indexOf("data:"));
          return bodies.length === 1 &&
            e.startsWith("event: response.output_item.added")
            ? wire.replace('"arguments":"",', "")
            : wire;
        }),
        bodies.length
      );
    });
    vi.stubGlobal("fetch", send);
    const output: string[] = [];
    await execute(
      "/api/v1/llm",
      "flash",
      messages,
      new AbortController().signal,
      steps[0],
      (s) => output.push(s),
      "same",
      "personal",
      "shared",
      task
    );
    expect(send).toHaveBeenCalledTimes(3);
    expect(steps.map((s) => s.messageId)).toEqual(["m1", "m2", "m3"]);
    expect(steps.filter((s) => s.omittedArguments)).toHaveLength(
      protocol === "openai_responses" ? 1 : 0
    );
    expect(task.tools.map((c) => c.name)).toEqual([
      "describe_data",
      "aggregate_rows",
      "query_rows"
    ]);
    expect(task.tools.every((c) => c.output != null)).toBe(true);
    const replay: ModelMessage[] = history.mock.calls[0][0];
    for (const type of ["tool-call", "tool-result"]) {
      const ids = replay.flatMap(({ content }) =>
        typeof content === "string"
          ? []
          : Array.from(content as readonly { type: string; toolCallId?: string }[])
              .filter((p) => p.type === type)
              .map((p) => p.toolCallId)
      );
      expect(ids.sort()).toEqual(task.tools.map((c) => c.id).sort());
    }
    expect(JSON.stringify(bodies[0])).not.toContain("A01");
    expect(JSON.stringify(bodies[2])).toContain("A01");
    expect(output.join("")).toContain("1630");
  }
);

it.each([
  "eof",
  "invalid",
  "duplicate",
  "unknown",
  "error",
  "limit",
  "cancel",
  "success"
])("injects a non-Playground tool and fences %s", async (mode) => {
  const abort = new AbortController();
  const execute = vi.fn(async () => {
    if (mode === "error") throw new Error("private result");
    return "sample";
  });
  const fetcher = vi.fn(async () => {
    const count = fetcher.mock.calls.length;
    if (count === 2 && mode === "success")
      return events(reply({ model: "demo" }, "anthropic_messages", 1));
    const parts = reply({ model: "demo", tools: [{}] }, "anthropic_messages", 1).map(
      (part) =>
        part.replaceAll("describe_data", mode === "unknown" ? "unavailable" : "lookup")
    );
    if (mode === "eof") parts.pop();
    if (mode === "duplicate") parts.splice(4, 0, ...parts.slice(1, 4));
    if (mode === "invalid") parts[2] = parts[2].replace('"{}"', '"{\\"extra\\":1}"');
    if (mode === "cancel") abort.abort();
    return events(parts);
  });
  const model = createAnthropic({
    authToken: "demo",
    baseURL: location.origin + "/test",
    fetch: fetcher
  })("demo");
  const run = runAgent({
    model,
    messages,
    tools: { lookup: tool({ inputSchema: z.strictObject({}), execute }) },
    signal: abort.signal,
    emit: () => {}
  });
  if (mode === "success") await expect(run).resolves.toBeDefined();
  else await expect(run).rejects.toThrow();
  expect(fetcher).toHaveBeenCalledTimes(
    mode === "limit" ? 6 : mode === "success" ? 2 : 1
  );
  expect(execute).toHaveBeenCalledTimes(
    mode === "limit" ? 5 : mode === "success" || mode === "error" ? 1 : 0
  );
});

it("restores display history only and invalidates old tabs on logout", async () => {
  setSessionAccessKey("xak_firstlogin");
  const source = {
    personalBearer: true,
    catalog: async () => ({
      models: ["m"],
      playgroundModels: ["m"],
      defaultModel: "m"
    }),
    stream: vi.fn()
  };
  const s = createChatSession(source, "first");
  await s.load();
  s.switchTo({ model: "m", keyId: "a", channel: "x", agent: true });
  s.setData([{ private: "not-durable" }]);
  s.provideSecret("a", secret);
  const c = s.current.value;
  c.draft = "draft";
  c.turns.push({
    id: crypto.randomUUID(),
    model: "m",
    prompt: "question",
    reply: "partial",
    status: "streaming",
    steps: [{ messageId: "receipt" }],
    trace: {},
    tools: [
      { id: "tool", name: "query_rows", input: "private-arg", output: "private-result" }
    ]
  });
  window.dispatchEvent(new Event("pagehide"));
  const text = sessionStorage.getItem(playgroundStorage)!;
  expect(text).toContain("draft");
  expect(text).not.toMatch(/xllm_|xak_|not-durable|private-arg|private-result/);
  const restored = createChatSession(source, "first");
  expect(restored.current.value.draft).toBe("draft");
  expect(restored.current.value.turns[0].status).toBe("incomplete");
  expect(restored.hasSecret("a")).toBe(false);
  expect(restored.current.value.data).toBeUndefined();
  setSessionAccessKey(null);
  s.dispose();
  restored.dispose();
  expect(sessionStorage.getItem(playgroundStorage)).toBeNull();
  expect(source.stream).not.toHaveBeenCalled();
});

it.each([
  "eof",
  "incomplete",
  "failed",
  "error",
  "duplicate",
  "stop",
  "corrupt",
  "missing-final",
  "invalid-start",
  "wrong-id"
])("blocks tool execution on Responses failure %s", async (failure) => {
  const a = new AbortController();
  const execute = vi.fn(async () => "private");
  const fetcher = vi.fn(async () => {
    const parts = reply({ model: "demo", tools: [{}] }, "openai_responses", 1);
    const end = parts.pop()!;
    const start = parts.findIndex((s) =>
      s.startsWith("event: response.output_item.added")
    );
    parts[start] = parts[start].replace(
      '"arguments":"",',
      failure === "invalid-start" ? '"arguments":null,' : ""
    );
    if (
      failure === "missing-final" ||
      failure === "wrong-id" ||
      failure === "invalid-start"
    ) {
      const i = parts.findIndex((s) =>
        s.startsWith("event: response.output_item.done")
      );
      if (failure === "missing-final")
        parts[i] = parts[i].replace('"arguments":"{}",', "");
      if (failure === "wrong-id")
        parts[i] = parts[i].replace('"call_id":"', '"call_id":"wrong');
      parts.push(end);
    }
    if (failure === "incomplete" || failure === "failed")
      parts.push(
        end
          .replaceAll("response.completed", "response." + failure)
          .replace('"status":"completed"', '"status":"' + failure + '"')
      );
    if (failure === "error")
      parts.push(
        'data: {"type":"error","code":"receipt_mismatch","message":"private"}\n\n'
      );
    if (failure === "duplicate") parts.push(end, end);
    if (failure === "corrupt") parts.push("data: {broken\n\n", end);
    if (failure === "stop") {
      a.abort();
      parts.push(end);
    }
    return events(parts);
  });
  const model = createOpenAI({
    apiKey: "demo",
    baseURL: location.origin + "/test",
    fetch: fetcher
  }).responses("demo");
  const run = runAgent({
    model,
    messages,
    tools: { describe_data: tool({ inputSchema: z.strictObject({}), execute }) },
    signal: a.signal,
    emit: () => {}
  });
  if (["invalid-start", "missing-final", "wrong-id"].includes(failure))
    await expect(run).rejects.toMatchObject({ stage: "protocol_decode" });
  else await expect(run).rejects.toThrow();
  expect(execute).not.toHaveBeenCalled();
  expect(fetcher).toHaveBeenCalledTimes(1);
});

it.each([401, 403, 429, 503])(
  "does not retry HTTP %i or expose its body",
  async (status) => {
    const send = vi.fn(
      async () =>
        new Response("sensitive denial", {
          status,
          headers: status === 403 ? { "x-xa-access-reason": "key_mismatch" } : {}
        })
    );
    vi.stubGlobal("fetch", send);
    const step: Diagnostics = {},
      forget = vi.fn();
    await expect(
      execute(
        "/api/v1/llm",
        "m",
        messages,
        new AbortController().signal,
        step,
        vi.fn(),
        "session",
        "key",
        "direct",
        {
          steps: [step],
          secret,
          protocol: "openai_responses",
          authorization: "v",
          tools: [],
          forget
        }
      )
    ).rejects.toThrow(new RegExp("^HTTP " + status + "(?!.*sensitive)"));
    expect(send).toHaveBeenCalledOnce();
    expect(forget).toHaveBeenCalledTimes(status === 403 || status === 401 ? 1 : 0);
    expect(step.messageId).toBeUndefined();
  }
);

it("blocks a stale channel between tool steps without repairing or replaying it", async () => {
  const send = vi.fn(async () =>
    send.mock.calls.length === 1
      ? events(reply({ model: "m", tools: [{}] }, "anthropic_messages", 1))
      : new Response(null, {
          status: 403,
          headers: { "x-xa-access-reason": "authorization_changed" }
        })
  );
  vi.stubGlobal("fetch", send);
  const step: Diagnostics = {},
    forget = vi.fn();
  const task: TaskOptions = {
    steps: [step],
    secret,
    protocol: "anthropic_messages",
    authorization: "v",
    tools: [],
    forget,
    data: parseData(exampleData)
  };
  await expect(
    execute(
      "/api/v1/llm",
      "m",
      messages,
      new AbortController().signal,
      step,
      vi.fn(),
      "session",
      "key",
      "direct",
      task
    )
  ).rejects.toThrow(/授权已变更/);
  expect(send).toHaveBeenCalledTimes(2);
  expect(forget).toHaveBeenCalledOnce();
  expect(task.tools).toHaveLength(1);
  expect(task.steps.map((s) => s.messageId)).toEqual(["m1", undefined]);
});

it("keeps valid inactive drafts within budget and never revives a task or an old identity", async () => {
  setSessionAccessKey("xak_test_storage");
  const session = createChatSession(undefined, "one");
  for (let i = 0; i < 24; i++) {
    session.create();
    session.current.value.draft = "draft-" + i;
  }
  window.dispatchEvent(new Event("pagehide"));
  const record = () => JSON.parse(sessionStorage.getItem(playgroundStorage)!);
  expect(record().conversations).toHaveLength(20);
  expect(record().conversations[0].draft).toBe("draft-23");
  session.current.value.draft = "中".repeat(710000);
  window.dispatchEvent(new Event("pagehide"));
  expect(session.memoryOnly.value).toBe(true);
  expect(sessionStorage.getItem(playgroundStorage)).toBeNull();
  session.current.value.draft = "normal";
  window.dispatchEvent(new Event("pagehide"));
  expect(record().conversations[0].draft).toBe("normal");
  setSessionAccessKey("xak_different");
  session.dispose();
  expect(sessionStorage.getItem(playgroundStorage)).toBeNull();
  sessionStorage.setItem(playgroundStorage, "broken");
  const next = createChatSession(undefined, "two");
  expect(next.current.value.draft).toBe("");
  expect(next.memoryOnly.value).toBe(true);
  next.dispose();
});

it("aborts only active conversations using the cleared credential", async () => {
  const s = createChatSession({
    personalBearer: true,
    catalog: async () => ({
      models: ["m"],
      defaultModel: "m",
      playgroundModels: ["m"],
      consumptionEnabled: true
    }),
    stream: async (_, __, signal) =>
      new Promise((_, reject) =>
        signal.addEventListener("abort", () => reject(signal.reason))
      )
  });
  await s.load();
  function start(id: string) {
    s.switchTo({ model: "m", keyId: id, channel: "x" });
    s.provideSecret(id, secret);
    s.current.value.draft = "prompt";
    return s.send();
  }
  const one = start("a"),
    two = start("b");
  s.provideSecret("a");
  await one;
  expect(s.conversations.value.map((c) => c.turns[0].status)).toEqual([
    "streaming",
    "stopped"
  ]);
  expect(s.hasSecret("a")).toBe(false);
  expect(s.hasSecret("b")).toBe(true);
  s.dispose();
  await two;
});

it("matches parallel tools by ID even when a later tool finishes first", async () => {
  let resume!: () => void;
  const slow = new Promise<void>((resolve) => {
    resume = resolve;
  });
  const done: string[] = [];
  const received = new Map<string, string>();
  const post = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
    if (post.mock.calls.length === 1) {
      const fixture = reply({ model: "demo", tools: [{}] }, "anthropic_messages", 1);
      const tool = (id: string, index: number) =>
        fixture.slice(1, 4).map((e) =>
          e
            .replace("describe_data", id)
            .replace(/call_[\w-]+/, "call_" + id)
            .replace('"index":0', '"index":' + index)
        );
      return events([
        fixture[0],
        ...tool("slow", 0),
        ...tool("fast", 1),
        ...fixture.slice(4)
      ]);
    }
    const body = JSON.parse(String(init?.body));
    for (const block of body.messages.at(-1).content)
      received.set(block.tool_use_id, block.content);
    return events(reply({ model: "demo" }, "anthropic_messages", 1), 2);
  });
  await runAgent({
    model: createAnthropic({
      authToken: "test",
      baseURL: location.origin + "/test",
      fetch: post
    })("demo"),
    messages,
    signal: AbortSignal.timeout(3000),
    emit: () => {},
    tools: {
      slow: tool({
        inputSchema: z.strictObject({}),
        execute: async () => {
          await slow;
          done.push("slow");
          return "one";
        }
      }),
      fast: tool({
        inputSchema: z.strictObject({}),
        execute: async () => {
          done.push("fast");
          resume();
          return "two";
        }
      })
    }
  });
  expect(post).toHaveBeenCalledTimes(2);
  expect(done).toEqual(["fast", "slow"]);
  expect(Object.fromEntries(received)).toEqual({ call_slow: "one", call_fast: "two" });
});
