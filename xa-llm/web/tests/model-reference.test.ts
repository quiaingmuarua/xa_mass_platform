import { quickFill } from "@/llm/supply/quickFill";
import { describe, expect, it } from "vitest";
import { messagesAddress } from "@/llm/supply/draft";
import {
  indexSnapshot,
  localIndex,
  magpieResolver,
  modelChoices
} from "@/llm/reference/catalog";
import raw from "@/llm/reference/models.catalog?raw";
import type { Directory } from "@/llm/supply/definitions";
import { inspect } from "@/llm/supply/onboarding";
import { review } from "@/llm/supply/magpie";
import { createDemo } from "@/llm/preview/data";

const reference = indexSnapshot(JSON.parse(raw));
const empty: Directory = {
  schemaVersion: 2,
  revision: 1,
  modelProviders: {},
  actualModels: {},
  apiProviders: {},
  desktopMappings: {}
};
const endpoint = "https://magpie.example.com/v1/messages";
const listed = (modelId: string, codingOnly = false) => ({
  modelId,
  codingOnly,
  allowed: true,
  restricted: false,
  target: { model: [modelId] },
  aliases: [],
  queryFunction: "worker.chat.model"
});
const published = [listed("claude-haiku-5-5"), listed("claude-sonnet-5-5")];
const deployed = {
  ...empty,
  modelProviders: { Anthropic: { displayName: "Anthropic" } },
  actualModels: Object.fromEntries(
    published.map((m) => [m.modelId, { modelProvider: "Anthropic" }])
  )
};
describe("bundled models.dev directory", () => {
  it("reads only available data, including configured labs and exact channel references", () => {
    expect(modelChoices(undefined, empty, [], "Anthropic")).toEqual([]);
    expect(modelChoices(reference, empty, [], "Anthropic").map((m) => m.id)).toEqual(
      reference.byMaker.get("Anthropic")!.map((m) => m.id)
    );
    expect(reference.order.length).toBe(10);
    expect(reference.order.every((k) => reference.byMaker.get(k)?.length)).toBe(true);
    expect(raw).not.toMatch(/"npm"|"env"|"endpoint"|"authentication"|"cost"|"api":/);
    for (const items of reference.providers.values())
      for (const [key, item] of items) expect(item.upstream).toBe(key);
    const go = reference.providers.get("opencode-go")!;
    expect(go.get("glm-5.3")?.model?.canonical).toBe("zhipuai/glm-5.3");
    expect(go.get("glm-5.3-fast")?.model).toBe(go.get("glm-5.3")?.model);
    expect(go.get("kimi-k3.1-pro")?.model?.maker).toBe("Moonshot");
    expect(
      [...go.values()].some((m) => m.model && !reference.order.includes(m.model.maker))
    ).toBe(true);
  });
  it("prepares six full Copilot exits with two existing exact matches and four new models", () => {
    const names = [
      "claude-haiku-5.5",
      "claude-sonnet-5.5",
      "claude-sonnet-5.6",
      "claude-sonnet-5",
      "gemini-4-hydrogen",
      "gemini-helium"
    ];
    const resolve = magpieResolver(reference, deployed, published, endpoint);
    const pairs = names.map((v) => resolve("copilot", "copilot/" + v, v));
    const plan = review(
      [{ provider: "copilot", pairs, maxParallel: 1 }],
      endpoint,
      deployed,
      createDemo({ prepared: false }).managed(),
      published,
      true
    );
    expect(plan.issues).toEqual([]);
    expect(plan.actualCount).toBe(6);
    expect(plan.registrations.size).toBe(4);
    expect([...plan.makers.keys()]).toEqual(["Google"]);
    expect(pairs.map((m) => m.actual)).toEqual([
      "claude-haiku-5-5",
      "claude-sonnet-5-5",
      "claude-sonnet-5-6",
      "claude-sonnet-5",
      "gemini-4-hydrogen",
      "gemini-helium"
    ]);
    expect(Object.values(plan.entries[0].mapping)).toEqual(
      names.map((s) => "copilot/" + s)
    );
  });
  it("keeps installed overrides and never infers unknown prefixes, conflicting makers or ambiguous IDs", () => {
    const guess = (directory: Directory, p = "copilot") =>
      magpieResolver(
        reference,
        directory,
        published,
        endpoint
      )(p, p + "/claude-haiku-5.5", "Haiku");
    expect(guess(empty, "other").maker).toBe("");
    const local = {
      ...deployed,
      actualModels: { ...deployed.actualModels, custom: { modelProvider: "local" } },
      apiProviders: {
        local: {
          addressMode: "fixed" as const,
          displayName: "local",
          endpoint,
          authentication: "bearer" as const,
          modelMapping: { custom: "copilot/claude-haiku-5.5" },
          definitionRevision: 7
        }
      }
    };
    expect(guess(local)).toMatchObject({ actual: "custom", maker: "local" });
    expect(
      guess({
        ...deployed,
        actualModels: { "claude-haiku-5-5": { modelProvider: "Other" } }
      }).actual
    ).toBe("");
    expect(
      guess({
        ...deployed,
        actualModels: { "claude-haiku-5-5-coding": { modelProvider: "Anthropic" } }
      }).actual
    ).toBe("");
    const db = localIndex(empty, [listed("claude-haiku-5-5", true)]);
    expect(
      db.prepare(reference.models.get("anthropic/claude-haiku-5-5")!, "native", false)
        .issue
    ).toContain("用途");
  });
  it("claims ownerless published IDs explicitly and preserves coding isolation", () => {
    const catalog = [
      listed("glm-5.3-coding", true),
      listed("kimi-k3.1-pro-coding", true)
    ];
    const local = localIndex(empty, catalog);
    const go = reference.providers.get("opencode-go")!;
    const rows = ["glm-5.3", "kimi-k3.1-pro"].map(
      (id) => local.prepare(go.get(id)!.model!, id, true).row
    );
    const plan = inspect(rows, empty, catalog, true, true);
    expect(plan.problems).toEqual([]);
    expect(plan.mapping).toEqual({
      "glm-5.3-coding": "glm-5.3",
      "kimi-k3.1-pro-coding": "kimi-k3.1-pro"
    });
    expect([...plan.makers.keys()]).toEqual(["Zhipu", "Moonshot"]);
    const conflict = [{ ...catalog[0], modelProvider: "PrivateLab" }, catalog[1]];
    expect(inspect(rows, empty, conflict, true, true).problems.join()).toContain(
      "PrivateLab"
    );
    expect(
      inspect(rows, empty, [listed("glm-5.3-coding")], true, true).problems.length
    ).toBeGreaterThan(0);
    const haiku = reference.models.get("anthropic/claude-haiku-5-5")!;
    expect(
      localIndex(empty, published).prepare(haiku, haiku.id, false).row.actual
    ).toBe(haiku.id);
  });
  it("shows the exact destination, refuses credentials, private literals and unrelated paths", () => {
    for (const path of ["", "/", "/v1", "/v1/messages"])
      expect(messagesAddress("https://magpie.example.com" + path)).toBe(endpoint);
    expect(messagesAddress("https://example.org/a/b/")).toBe(
      "https://example.org/a/b/v1/messages"
    );
    expect(messagesAddress("https://example.org", true)).toBe("");
    for (const s of [
      "http://localhost:443",
      "https://127.0.0.1",
      "https://x.test:8443",
      "https://key@x.test",
      "https://x.test?secret",
      "https://x.test#fragment",
      "https://x.test/a/../b",
      "https://x.test/v1/chat/completions"
    ])
      expect(messagesAddress(s)).toBe("");
  });
});

describe("local form fill", () => {
  it("keeps the chosen maker and literal names when pasting a model list", () => {
    const list =
      '{"object":"list","data":[{"id":"lab/alpha","object":"model","owned_by":"reseller","created":1}]}';
    expect(quickFill(list, false, empty, [], "Lab").rows).toMatchObject([
      { actual: "lab/alpha", maker: "Lab" }
    ]);
    expect(quickFill(list, false, empty, []).rows[0].maker).toBe("");
    expect(() => quickFill(list, true, empty, [])).toThrow();
  });
  it("expands only the provided models, with exact owners and upstream names", () => {
    const draft = quickFill(
      JSON.stringify({
        name: "My relay",
        baseUrl: "https://magpie.example.com",
        models: [
          { id: "claude-haiku-5-5", upstreamModel: "copilot/claude-haiku-5.5" },
          { id: "m", name: "Private", modelProvider: "Lab" }
        ]
      }),
      true,
      deployed,
      published
    );
    expect(draft.endpoint).toBe(endpoint);
    expect(draft.rows).toMatchObject([
      {
        actual: "claude-haiku-5-5",
        maker: "Anthropic",
        upstream: "copilot/claude-haiku-5.5"
      },
      { actual: "m", maker: "Lab", displayName: "Private", upstream: "m" }
    ]);
    expect(
      quickFill('["a","a","b"]', false, empty, [], "Lab").rows.map((r) => r.actual)
    ).toEqual(["a", "b"]);
    expect(
      quickFill(
        '{"modelProvider":"Lab","modelMapping":{"a":"remote/a"}}',
        true,
        empty,
        []
      ).rows[0].upstream
    ).toBe("remote/a");
  });
  it("rejects unsupported fields, credentials, ambiguous origins, mixed ownership and mapping chains", () => {
    for (const obj of [
      { models: ["a"], apiKey: "synthetic" },
      { models: ["a"], token: "synthetic" },
      { models: ["a"], baseUrl: "http://private.local" },
      { models: ["a"], endpoint: "https://name:password@x.test/v1/messages" },
      { models: ["a"], authentication: "none" },
      { models: ["a"], enabled: true },
      { models: ["a"], name: "sk-not-a-real-key" },
      { models: ["a"], modelMapping: { a: "b" } },
      { modelMapping: { a: "b", b: "c" } },
      {
        models: [
          { id: "a", upstreamModel: "remote" },
          { id: "a", upstreamModel: "other" }
        ]
      },
      { models: ["constructor"] },
      { models: Array.from({ length: 101 }, (_, i) => "model" + i) },
      { models: ["claude-haiku-5-5"] }
    ])
      expect(() =>
        quickFill(JSON.stringify({ modelProvider: "Lab", ...obj }), true, deployed, [])
      ).toThrow();
    expect(() =>
      quickFill(
        '{"models":[{"id":"a","modelProvider":"A"},{"id":"b","modelProvider":"B"}]}',
        false,
        empty,
        []
      )
    ).toThrow();
    expect(() =>
      quickFill('{"models":["a"],"baseUrl":"https://x.test"}', false, empty, [])
    ).toThrow();
    expect(() => quickFill('{"models":["a"]}', true, empty, [])).toThrow(
      /modelProvider/
    );
    expect(() => quickFill("{break", false, empty, [])).toThrow(/JSON/);
  });
});
