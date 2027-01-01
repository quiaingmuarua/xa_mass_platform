import { expect, it, vi } from "vitest";
import { createChatSession, contextFor } from "@/llm/chat/session";
import type { ChatSource } from "@/llm/chat/source";
const catalog = async () => ({
  models: ["a", "b"],
  playgroundModels: ["a", "b"],
  defaultModel: "a"
});
it("keeps only completed history after Stop and sends the next request to the selected model", async () => {
  const sessions: Array<string | undefined> = [];
  const calls: unknown[] = [];
  const stream: ChatSource["stream"] = async (
    model,
    history,
    signal,
    diag,
    text,
    id
  ) => {
    sessions.push(id);
    calls.push({ model, history });
    text("前缀");
    if (calls.length === 2)
      await new Promise((_, reject) =>
        signal.addEventListener("abort", () => reject(signal.reason))
      );
  };
  const session = createChatSession({ catalog, stream });
  await session.load();
  const c = session.current.value;
  c.draft = "第一问";
  await session.send();
  c.draft = "第二问";
  const second = session.send();
  session.stop(c.turns[1]!);
  await second;
  expect(c.turns[1]).toMatchObject({ reply: "前缀", status: "stopped" });
  c.model = "b";
  c.draft = "第三问";
  await session.send();
  expect(calls[2]).toEqual({
    model: "b",
    history: [
      { role: "user", content: "第一问" },
      { role: "assistant", content: "前缀" },
      { role: "user", content: "第三问" }
    ]
  });
  expect(c.turns[0].model).toBe("a");
  expect(sessions).toEqual([c.sessionId, c.sessionId, c.sessionId]);
  session.create();
  expect(session.current.value.sessionId).not.toBe(c.sessionId);
});
it("keeps streams and logout scoped to this login", async () => {
  const closed = vi.fn();
  const session = createChatSession({
    catalog,
    stream: async (_, __, signal) =>
      new Promise((_, reject) =>
        signal.addEventListener("abort", () => {
          closed();
          reject(signal.reason);
        })
      )
  });
  await session.load();
  session.current.value.draft = "first";
  const one = session.send();
  session.create();
  session.current.value.draft = "second";
  const two = session.send();
  session.stop(session.current.value.turns[0]!);
  expect(closed).toHaveBeenCalledTimes(1);
  session.dispose();
  await Promise.all([one, two]);
  expect(closed).toHaveBeenCalledTimes(2);
  expect(session.conversations.value).toHaveLength(0);
});
it("bounds complete pairs and preserves incomplete output only in the UI", () => {
  const question = "你".repeat(21845) + "!";
  expect(contextFor([], question)[0]?.content).toBe(question);
  expect(() => contextFor([], question + "!")).toThrow(/64 KiB/);
  const pair = {
    prompt: question,
    reply: "x".repeat(32768),
    status: "complete" as const
  };
  expect(contextFor([pair, pair], question)).toHaveLength(5);
  expect(
    contextFor([{ ...pair, reply: pair.reply + "!" }, pair], question)
  ).toHaveLength(3);
  expect(
    contextFor([{ prompt: "prompt", reply: "partial", status: "incomplete" }], "next")
  ).toHaveLength(1);
  expect(
    contextFor(
      Array(12).fill({ prompt: "prompt", reply: "ok", status: "complete" }),
      "next"
    )
  ).toHaveLength(17);
});

it("blocks video models even if a stale conversation selects one", async () => {
  const stream = vi.fn();
  const session = createChatSession({
    catalog: async () => ({
      models: ["go", "local"],
      videoModels: ["go"],
      playgroundModels: ["local"],
      defaultModel: "go"
    }),
    stream
  });
  await session.load();
  expect(session.current.value.model).toBe("local");
  session.current.value.model = "go";
  session.current.value.draft = "test";
  await session.send();
  expect(stream).not.toHaveBeenCalled();
  session.dispose();
});
