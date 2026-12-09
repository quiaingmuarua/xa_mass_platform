import { describe, expect, it, vi } from "vitest";
import { createChatSession, contextFor, type Turn } from "@/chat/session";
import type { ChatSource, Message } from "@/chat/source";

function fixture() {
  const runs: {
    messages: Message[];
    signal: AbortSignal;
    append: (text: string) => void;
    finish: () => void;
    fail: () => void;
  }[] = [];
  const source: ChatSource = {
    available: async () => true,
    stream: (_id, messages, signal, append) =>
      new Promise((resolve, reject) => {
        runs.push({
          messages,
          signal,
          append,
          finish: resolve,
          fail: () => reject(new Error())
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
    runs[0]!.append("late data");
    runs[0]!.finish();
    await first;
    expect(runs[0]!.signal.aborted).toBe(true);
    expect(source.cancel).toHaveBeenCalledExactlyOnceWith(stopped.id);
    expect(stopped).toMatchObject({ reply: "prefix", status: "stopped" });

    conversation.draft = "again";
    const second = session.send();
    expect(runs[1]!.messages).toEqual([{ role: "user", content: "again" }]);
    runs[1]!.append("partial");
    runs[1]!.fail();
    await second;
    expect(conversation.turns[1]?.status).toBe("incomplete");
    expect(contextFor(conversation.turns, "another")).toEqual([
      { role: "user", content: "another" }
    ]);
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
    const turns: Turn[] = Array.from({ length: 10 }, (_, i) => ({
      id: String(i),
      prompt: "p" + i,
      reply: "a" + i,
      status: "complete"
    }));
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
