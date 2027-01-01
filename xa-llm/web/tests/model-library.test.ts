import { describe, it, expect } from "vitest";
import { parseDocument } from "@/llm/reference/library";
import { mergeFacts } from "@/llm/reference/profile";
import { createDemo } from "@/llm/preview/data";
import { planLibrary } from "@/llm/preview/library";
import type { Standard } from "@/llm/reference/catalog";

describe("portable model documents", () => {
  const row = { id: "qwen3-1.7b", kind: "chat", modelProvider: "Qwen" };
  function read(profile: unknown) {
    return parseDocument(
      JSON.stringify({ schemaVersion: 1, models: [{ ...row, profile }] })
    );
  }
  it("checks duplicate names before JSON.parse can discard them and fails closed on non-profile inputs", () => {
    expect(() =>
      parseDocument('{"schemaVersion":1,"models":[],"model\\u0073":[]}')
    ).toThrow("重复");
    expect(() =>
      parseDocument(JSON.stringify({ schemaVersion: 1, models: [row, row] }))
    ).toThrow("重复");
    expect(() =>
      parseDocument(
        JSON.stringify({ schemaVersion: 1, models: [{ ...row, defaultModel: true }] })
      )
    ).toThrow();
    expect(() =>
      parseDocument(
        JSON.stringify({
          schemaVersion: 1,
          models: Array.from({ length: 101 }, (_, i) => ({ ...row, id: "m-" + i }))
        })
      )
    ).toThrow("100");
    for (const data of [
      { price: "0" },
      { description: "copy" },
      { source: { url: "https://example.org/a?key=example" } },
      { source: { url: "http://example.org/docs" } },
      { source: { asOf: "2026-01-01" } },
      { family: "xak_private" },
      { capabilities: { reasoning: "true" } },
      { releasedAt: "2026-02-30" },
      { inputModalities: ["text", "text"] },
      { outputModalities: ["video"] },
      { specifications: { minDurationSeconds: 5 } },
      { specifications: { maxOutputTokens: 0 } }
    ])
      expect(() => read(data)).toThrow();
  });
  it("distinguishes unknown from false and clears local fields without publishing reference facts", () => {
    const state = createDemo().data.value;
    const d = state.directory;
    const plan = planLibrary(state, {
      revision: d.revision,
      profileRevision: d.profileRevision,
      document: read({
        capabilities: { toolCalling: false },
        specifications: { contextWindow: null }
      })
    });
    const profile = plan.next.directory.actualModels[row.id].profile;
    expect(profile?.capabilities).toEqual({ toolCalling: false, reasoning: true });
    expect(profile?.specifications).toBeUndefined();
    expect(profile?.source?.url).toBe("https://huggingface.co/Qwen/Qwen3-1.7B");
    const presentation = mergeFacts(profile, {
      context: 128000,
      tools: true,
      reasoning: false
    } as Standard);
    expect(presentation.specifications?.contextWindow).toBe(128000);
    expect(presentation.specifications?.maxOutputTokens).toBeUndefined();
    expect(presentation.capabilities?.toolCalling).toBe(false);
    expect(d.actualModels[row.id].profile?.specifications?.contextWindow).toBe(32768);
    expect(plan.next.directory.revision).toBe(d.revision);
    expect(plan.next.directory.apiProviders).toEqual(d.apiProviders);
  });
});
