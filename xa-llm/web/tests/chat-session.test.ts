import { describe, expect, it, vi } from "vitest";
import { createChatSession, contextFor } from "@/llm/chat/session";
import {
  ChatStreamError,
  utf8Bytes,
  type ChatSource,
  type Message
} from "@/llm/chat/source";

function fixture(autoAdmit = true) {
  const models = ["qwen3-0.6b", "qwen3-1.7b"];
  const runs: {
    model: string;
    messages: Message[];
    signal: AbortSignal;
    admit: () => void;
    append: (text: string) => void;
    finish: () => void;
    fail: (reason?: string) => void;
  }[] = [];
  const source: ChatSource = {
    catalog: async () => ({ models, defaultModel: models[0]! }),
    stream: (id, model, messages, signal, observe) =>
      new Promise((resolve, reject) => {
        const admit = () =>
          observe({ type: "http", status: 200, messageId: "item-" + id });
        if (autoAdmit) admit();
        let seq = 0;
        let bytes = 0;
        runs.push({
          model,
          messages,
          signal,
          admit,
          append(text) {
            bytes += utf8Bytes(text);
            observe({ type: "data", seq: ++seq, text });
          },
          finish: () =>
            resolve({
              workerId: "worker-receipt",
              lastSeq: seq,
              bytes,
              sha256: "a".repeat(64)
            }),
          fail: (reason = "upstream_failed") => reject(new ChatStreamError(reason))
        });
      }),
    cancel: vi.fn(async () => {})
  };
  const session = createChatSession(source);
  return { session, runs, source };
}

describe("browser-memory conversations", () => {
  it("keeps interleaved replies and drafts with their originating conversation", async () => {
    const { session, runs } = fixture();
    await session.load();
    const a = session.current.value;
    a.draft = "blue";
    const first = session.send();
    a.model = "qwen3-1.7b";
    expect(a.turns[0]?.model).toBe("qwen3-0.6b");
    a.draft = "next blue question";
    // One call per conversation, even when a second draft is ready.
    await session.send();
    expect(runs).toHaveLength(1);

    session.create();
    const b = session.current.value;
    b.draft = "green";
    const second = session.send();
    b.draft = "next green question";
    runs[1]!.append("green.");
    runs[0]!.append("blue.");
    runs[0]!.finish();
    runs[1]!.finish();
    await Promise.all([first, second]);
    expect(b.turns[0]).toMatchObject({
      prompt: "green",
      reply: "green.",
      status: "complete"
    });
    session.selected.value = a.id;
    expect(session.current.value.draft).toBe("next blue question");
    const next = session.send();
    expect(runs.map((run) => run.model)).toEqual([
      "qwen3-0.6b",
      "qwen3-0.6b",
      "qwen3-1.7b"
    ]);
    expect(a.turns[0]?.trace.receipt?.workerId).toBe("worker-receipt");
    expect(session.inspected.value?.id).toBe(a.turns[1]?.id);
    session.inspect(a.turns[0]!);
    expect(session.inspected.value?.trace.receivedBytes).toBe(5);
    expect(runs[2]!.messages).toEqual([
      { role: "user", content: "blue" },
      { role: "assistant", content: "blue." },
      { role: "user", content: "next blue question" }
    ]);
    expect(b.draft).toBe("next green question");
    runs[2]!.finish();
    await next;
  });

  it("stops the original request once, retains its prefix, and excludes failed/incomplete exchanges", async () => {
    const { session, runs, source } = fixture();
    await session.load();
    const conversation = session.current.value;
    conversation.draft = "pause";
    const first = session.send();
    runs[0]!.append("prefix");
    const stopped = conversation.turns[0]!;
    session.stop(stopped);
    session.stop(stopped);
    expect(stopped.status).toBe("streaming");
    runs[0]!.fail("cancelled");
    await first;
    expect(runs[0]!.signal.aborted).toBe(false);
    expect(source.cancel).toHaveBeenCalledExactlyOnceWith(stopped.id);
    expect(stopped).toMatchObject({
      reply: "prefix",
      status: "stopped",
      reason: "cancelled"
    });
    expect(stopped.trace.stop?.confirmation).toBe("acknowledged");
    expect(stopped.trace.receivedBytes).toBe(6);

    conversation.draft = "again";
    const second = session.send();
    expect(runs[1]!.messages).toEqual([{ role: "user", content: "again" }]);
    runs[1]!.append("partial");
    runs[1]!.fail();
    await second;
    expect(conversation.turns[1]?.status).toBe("incomplete");
    expect(conversation.turns[1]?.reason).toBe("upstream_failed");
    expect(conversation.turns[1]?.trace.http?.messageId).toMatch(/^item-/);
    expect(contextFor(conversation.turns, "another")).toEqual([
      { role: "user", content: "another" }
    ]);
  });

  it("defers an immediate Stop until admission and preserves a completed receipt if Stop loses the race", async () => {
    const { session, runs, source } = fixture(false);
    await session.load();
    session.current.value.draft = "one turn";
    const reply = session.send();
    const turn = session.current.value.turns[0]!;
    session.stop(turn);
    expect(source.cancel).not.toHaveBeenCalled();
    expect(turn.trace.stop?.confirmation).toBe("waiting");
    runs[0]!.admit();
    expect(source.cancel).toHaveBeenCalledExactlyOnceWith(turn.id);
    runs[0]!.append("finished");
    runs[0]!.finish();
    await reply;
    expect(turn).toMatchObject({ reply: "finished", status: "complete" });
    expect(turn.trace.stop?.confirmation).toBe("acknowledged");
  });

  it("records an unconfirmed terminal when Stop gets a response and the stream stays open", async () => {
    const { session, runs, source } = fixture();
    vi.useFakeTimers();
    try {
      await session.load();
      session.current.value.draft = "wait for Stop";
      const reply = session.send();
      const turn = session.current.value.turns[0]!;
      session.stop(turn);
      await vi.advanceTimersByTimeAsync(6000);
      expect(turn.trace.stop?.confirmation).toBe("acknowledged");
      expect(runs[0]!.signal.aborted).toBe(true);
      expect(turn).toMatchObject({ status: "incomplete", reason: "stop_unconfirmed" });
      expect(source.cancel).toHaveBeenCalledExactlyOnceWith(turn.id);
      runs[0]!.fail("cancelled");
      await reply;
      expect(turn.reason).toBe("stop_unconfirmed");
    } finally {
      vi.useRealTimers();
    }
  });

  it("disposes all active calls and ignores stale chunks after logout, including from a previous conversation", async () => {
    const { session, runs, source } = fixture();
    await session.load();
    session.current.value.draft = "first login";
    const promise = session.send();
    const old = session.current.value.turns[0]!;
    session.create();
    session.current.value.draft = "sensitive draft";
    session.dispose();
    expect(source.cancel).toHaveBeenCalledWith(old.id);
    expect(session.conversations.value).toHaveLength(0);
    runs[0]!.append("late");
    runs[0]!.finish();
    await promise;
    expect(old.reply).toBe("");
    const fresh = fixture().session;
    expect(fresh.current.value.turns).toEqual([]);
    expect(fresh.current.value.draft).toBe("");
  });

  it("trims oldest complete pairs by count and UTF-8 size without splitting a turn", () => {
    const turns: Parameters<typeof contextFor>[0] = Array.from(
      { length: 10 },
      (_, i) => ({
        prompt: "p" + i,
        reply: "a" + i,
        status: "complete"
      })
    );
    const limited = contextFor(turns, "current");
    expect(limited).toHaveLength(17);
    expect(limited[0]?.content).toBe("p2");
    expect(contextFor([{ ...turns[0]!, reply: " \n " }], "next")).toEqual([
      { role: "user", content: "next" }
    ]);
    expect(limited.at(-1)?.content).toBe("current");
    turns.at(-1)!.reply = "蓝".repeat(10_000);
    expect(contextFor(turns, "🙂".repeat(1_024))).toEqual([
      { role: "user", content: "🙂".repeat(1_024) }
    ]);
    expect(() => contextFor([], "🙂".repeat(1_025))).toThrow("4 KiB");
  });
});
