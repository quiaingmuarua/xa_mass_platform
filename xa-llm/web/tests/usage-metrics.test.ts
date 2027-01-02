import { describe, expect, it } from "vitest";
import { cacheInput } from "@/llm/shared/tokens";
import { outputSpeed, readRecent, recentMetrics } from "@/llm/usage/metrics";
import { previewUsage, sampleCalls } from "@/llm/usage/preview";
import type { Call } from "@/llm/usage/usage";

const base = sampleCalls(["model"])[0];
function completed(firstTextMs: number, durationMs = 1000, output = 10): Call {
  return {
    ...base,
    firstTextMs,
    durationMs,
    tokens: { input: 10, output, cacheCreation: 0, cacheRead: 0 }
  };
}
describe("Recent Gateway measurements", () => {
  it("uses only completed SSE text for nearest-rank p90 and computes a median of individual end-to-end rates", () => {
    const rows = Array.from({ length: 10 }, (_, i) =>
      completed((10 - i) * 10, 1000, (i + 1) * 10)
    );
    const original = rows.map((r) => r.firstTextMs);
    expect(recentMetrics(rows)).toMatchObject({
      p90: 90,
      median: 55,
      textSamples: 10,
      speedSamples: 10
    });
    expect(rows.map((r) => r.firstTextMs)).toEqual(original);
    const failed: Call = { ...completed(500), outcome: "interrupted" };
    const tool: Call = {
      ...completed(0, 2000, 200),
      firstTextMs: null,
      stopReason: "tool_use"
    };
    expect(
      recentMetrics([
        failed,
        tool,
        { ...completed(700), streaming: false },
        completed(75, 1500, 90)
      ])
    ).toMatchObject({
      total: 4,
      success: 0.75,
      p90: 75,
      textSamples: 1,
      median: 60,
      speedSamples: 3
    });
    expect(outputSpeed(failed)).toBeUndefined();
    expect(outputSpeed(completed(0, 0))).toBeUndefined();
    expect(recentMetrics([])).toMatchObject({
      success: null,
      cacheRatio: null,
      completed: 0
    });
    expect(recentMetrics([failed]).p90).toBeUndefined();
    expect(recentMetrics([failed]).median).toBeUndefined();
  });
  it("weights cache reads by fully reported input and separates missing counters, partial calls and zeros", () => {
    const miss = completed(0);
    const hit = {
      ...miss,
      tokens: { input: 5, output: 2, cacheRead: 80, cacheCreation: 5 }
    };
    const partial = { ...hit, tokens: { ...hit.tokens, cacheCreation: null } };
    const noRead = { ...hit, tokens: { ...hit.tokens, cacheRead: null } };
    const empty = { ...miss, tokens: { ...miss.tokens, input: 0 } };
    expect(cacheInput(miss)?.ratio).toBe(0);
    expect(cacheInput(hit)?.total).toBe(90);
    expect(cacheInput(partial)).toBeUndefined();
    expect(cacheInput(noRead)).toBeUndefined();
    expect(cacheInput(empty)?.ratio).toBeNull();
    expect(
      recentMetrics([
        miss,
        hit,
        partial,
        noRead,
        empty,
        { ...hit, outcome: "upstream_error" }
      ])
    ).toMatchObject({
      completed: 5,
      input: 100,
      read: 80,
      cacheSamples: 2,
      cacheRatio: 0.8,
      hits: 2,
      readSamples: 4
    });
    expect(
      cacheInput({ ...hit, tokens: { ...hit.tokens, input: Number.MAX_SAFE_INTEGER } })
    ).toBeUndefined();
  });
  it("collects all 1000 filtered calls once, retaining scope, model, key and route on every cursor", async () => {
    const initial = new URLSearchParams({
      scope: "global",
      view: "recent",
      model: "model",
      consumptionKeyId: "key",
      entrypoint: "native",
      outcome: "completed",
      apiProvider: "upstream"
    });
    const rows = Array.from({ length: 1000 }, (_, i) => ({
      ...base,
      consumptionKeyId: "key",
      requestedApiProvider: "upstream",
      sequence: 1000 - i
    }));
    const cursors: string[] = [];
    const result = await readRecent(
      initial,
      new AbortController().signal,
      async (params) => {
        for (const [k, v] of initial) expect(params.get(k)).toBe(v);
        expect(params.get("limit")).toBe("100");
        cursors.push(params.get("cursor") ?? "0");
        return previewUsage(params, true, [], rows);
      }
    );
    expect(cursors).toHaveLength(10);
    expect(cursors[9]).toBe("900");
    expect(result.enabled && result.recent.length).toBe(1000);
    expect(initial.has("cursor")).toBe(false);
  });
  it("rejects repeated pages, changed generations or an aborted read without publishing partial metrics", async () => {
    const q = new URLSearchParams("scope=me&view=recent");
    const data = previewUsage(q, true, ["model"]);
    if (!data.enabled) throw new Error("missing fixture");
    const controller = new AbortController();
    await expect(readRecent(q, controller.signal, async () => data)).rejects.toThrow();
    await expect(
      readRecent(q, controller.signal, async (p) =>
        p.has("cursor") ? { ...data, startedAt: data.startedAt + 10 } : data
      )
    ).rejects.toThrow();
    await expect(
      readRecent(q, controller.signal, async (p) => {
        if (p.has("cursor")) controller.abort();
        return data;
      })
    ).rejects.toThrow();
  });
});
