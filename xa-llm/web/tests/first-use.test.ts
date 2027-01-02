import { describe, expect, it, vi } from "vitest";
import {
  canExtend,
  decide,
  coversRequest,
  requestedModels
} from "@/llm/consumption/access";
import { forKey, guideModels, type GuideIntent } from "@/llm/consumption/access";
import {
  codexConfig,
  responsesExample,
  claudeConfig,
  discovery,
  messagesExample,
  piConfig
} from "@/llm/resources/integration";
import { destination } from "@/llm/router";
import { createChatSession } from "@/llm/chat/session";
import { createDemo } from "@/llm/preview/data";
import { presets } from "@/llm/supply/references";
import { indexSnapshot, localIndex } from "@/llm/reference/catalog";
import raw from "@/llm/reference/models.catalog?raw";
import { validEndpoint } from "@/llm/supply/draft";
const catalog = {
  models: ["flash", "pro", "coder"],
  playgroundModels: ["flash", "pro", "coder"],
  defaultModel: "flash",
  modelProviders: { pro: "maker", flash: "maker", coder: "maker" },
  consumptionEnabled: true
};
const choices = {
  direct: {
    displayName: "Direct",
    multiplier: "1.0000",
    models: { flash: "maker", pro: "maker", coder: "maker" }
  },
  gateway: { displayName: "Gateway", multiplier: "1.0000", models: { flash: "maker" } }
};
const key = (id: string, channel = "direct") => ({
  keyId: id,
  createdAt: "",
  name: id,
  revision: 1,
  assignments: { maker: channel }
});
describe("targeted access", () => {
  it("only adds unassigned makers to live Keys with all original choices intact", () => {
    const existing = key("first");
    expect(canExtend(existing, "Qwen", choices)).toBe(true);
    expect(canExtend(existing, "maker", choices)).toBe(false);
    for (const changed of [
      { enabled: false },
      { expired: true },
      { unavailable: ["lost"] },
      { effectiveAssignments: {} },
      { assignments: { maker: "gone" } }
    ])
      expect(canExtend({ ...existing, ...changed }, "Qwen", choices)).toBe(false);
  });
  it("builds a native Responses config and only keeps validated link fields", () => {
    const base = "https://gateway.example/api/v1/llm";
    const config = codexConfig(base, "vendor/flash");
    expect(config).toContain('base_url = "' + base + '/v1"');
    expect(config).toContain('model = "vendor/flash"');
    expect(config).toContain('exclude = ["XA_LLM_API_KEY"]');
    expect(config).not.toMatch(/xllm_|xak_|api_key =/);
    expect(() => codexConfig(base, "")).toThrow();
    const http = responsesExample(base, "vendor/flash");
    expect(http).toContain(base + "/v1/responses");
    expect(http).toContain('"stream":true,"store":false');
    expect(
      destination(
        "/llm/guide?client=http&model=vendor/flash&channel=xllm_secret&protocol=responses&token=wrong"
      )
    ).toEqual({
      path: "/llm/guide",
      query: { model: "vendor/flash", client: "http", protocol: "responses" }
    });
    expect(
      destination("/llm/guide?client=codex&protocol=messages&channel=direct")
    ).toEqual({ path: "/llm/guide", query: { client: "codex", channel: "direct" } });
  });
  it("keeps the actual model across a missing, ambiguous or invalid key", () => {
    const pro = (keys: ReturnType<typeof key>[], id?: string) =>
      decide(catalog, { model: "pro", keyId: id }, keys, choices);
    expect(pro([key("a", "gateway")])).toMatchObject({
      state: "create-key",
      offers: [{ channel: "direct" }]
    });
    expect(pro([key("a", "gateway"), key("b")])).toMatchObject({
      state: "ready",
      selected: { key: { keyId: "b" }, channel: "direct" }
    });
    expect(pro([key("a"), key("b")])).toMatchObject({
      state: "choose-key",
      matches: [{ key: { keyId: "a" } }, { key: { keyId: "b" } }]
    });
    expect(pro([key("a")], "revoked").state).toBe("unavailable");
    expect(pro([key("a"), key("b", "gateway")], "b").state).toBe("unavailable");
    expect(decide(catalog, { model: "pro" }, [], {}).state).toBe("unavailable");
    expect(decide(catalog, { model: "removed" }, [], choices).state).toBe(
      "unavailable"
    );
    expect(decide(catalog, { model: "coder" }, [], choices).state).toBe("create-key");
    expect(
      decide({ ...catalog, consumptionEnabled: false }, { model: "pro" }, [], {}).state
    ).toBe("ready");
  });
  it("never approves a maker with the wrong model, even via bulk assignment", () => {
    const scope = requestedModels(catalog, { destination: "playground", model: "pro" });
    expect(coversRequest(scope, choices, { maker: "gateway" })).toBe(false);
    expect(coversRequest(scope, choices, { maker: "direct" })).toBe(true);
    expect(coversRequest(scope, {}, { maker: "direct" })).toBe(false);
  });
  it("does not silently carry drafts or messages across destinations", async () => {
    const stream = vi.fn(async () => {});
    const session = createChatSession({ catalog: async () => catalog, stream });
    await session.load();
    session.switchTo({ model: "pro", keyId: "one", channel: "direct" });
    const old = session.current.value;
    old.draft = "private";
    await session.send();
    old.draft = "draft";
    session.switchTo({ model: "pro", keyId: "one", channel: "direct" });
    expect(session.current.value).toBe(old);
    session.switchTo({ model: "flash", keyId: "one", channel: "direct" });
    expect(session.current.value.turns).toHaveLength(0);
    expect(session.current.value.draft).toBe("");
    expect(old.draft).toBe("draft");
    session.selected.value = old.id;
    session.switchTo({ model: "pro", keyId: "one", channel: "gateway" }, true);
    expect(session.current.value.draft).toBe("draft");
    expect(session.current.value.turns).toHaveLength(0);
    expect(old.turns).toHaveLength(1);
    session.switchTo({ model: "pro", keyId: "two", channel: "gateway" });
    expect(session.current.value.draft).toBe("");
    expect(stream).toHaveBeenCalledOnce();
  });
});
describe("client configuration from a model set", () => {
  const base = "https://gateway.example.com/api/v1/llm",
    env = "XA_LLM_API_KEY";
  const data = {
    ...catalog,
    models: ["pro", "flash", "flash", "coder", "other"],
    playgroundModels: ["pro", "flash", "coder", "other"],
    aliases: { flash: ["claude-sonnet-5"] },
    modelProviders: { ...catalog.modelProviders, other: "otherMaker" },
    modelDisplayNames: { flash: "Flash" },
    desktopAliases: { pro: ["claude-opus-5"] }
  };
  it("limits the assigned models to the exact maker, channel and usage and de-duplicates IDs", () => {
    const pi = guideModels(data);
    expect(forKey(pi, choices, key("a")).map((m) => m.id)).toEqual([
      "pro",
      "flash",
      "coder"
    ]);
    expect(forKey(pi, choices, key("a", "gateway")).map((m) => m.id)).toEqual([
      "flash"
    ]);
    expect(forKey(pi, {}, key("a"))).toEqual([]);
    expect(
      forKey(
        pi,
        {
          direct: {
            displayName: "direct",
            multiplier: "1.0000",
            models: { other: "maker" }
          }
        },
        key("a")
      )
    ).toEqual([]);
    const full = JSON.parse(piConfig(base, env, pi));
    expect(full.providers["xa-llm"]).toEqual({
      baseUrl: base,
      apiKey: "$XA_LLM_API_KEY",
      api: "anthropic-messages",
      authHeader: true,
      models: [
        { id: "pro", name: "pro" },
        { id: "flash", name: "Flash" },
        { id: "coder", name: "coder" },
        { id: "other", name: "other" }
      ]
    });
    expect(JSON.parse(piConfig(base, env, pi, true))).toEqual(full.providers);
    expect(piConfig(base, env, [])).toBe("");
  });
  it("requires a usable model for maker-only and whole-key issuance, respecting Desktop mappings", () => {
    const goal: GuideIntent = {
      destination: "guide",
      client: "desktop",
      maker: "maker"
    };
    const allows = (intent: GuideIntent, channel: string) =>
      coversRequest(requestedModels(data, intent), choices, { maker: channel });
    expect(allows(goal, "direct")).toBe(true);
    expect(allows(goal, "gateway")).toBe(false);
    expect(allows({ ...goal, native: true }, "gateway")).toBe(true);
    expect(allows({ ...goal, client: "pi", maker: "otherMaker" }, "direct")).toBe(
      false
    );
    expect(allows({ ...goal, client: "pi", maker: undefined }, "gateway")).toBe(true);
    expect(allows({ ...goal, client: "pi", model: "pro" }, "gateway")).toBe(false);
  });
  it("separates discovery and paid examples and never embeds a credential", () => {
    expect(claudeConfig(base, env)).toContain(
      "CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1"
    );
    expect(claudeConfig(base, env)).not.toContain("ANTHROPIC_MODEL=");
    expect(claudeConfig(base, env, "coder")).toContain('ANTHROPIC_MODEL="coder"');
    expect(discovery(base, env, true)).toContain("client.models.list(limit=1000)");
    expect(discovery(base, env, false)).toContain(base + "/v1/models?limit=1000");
    for (const sdk of [true, false]) {
      expect(discovery(base, env, sdk)).not.toMatch(/messages|xllm_|xak_/);
      const stream = messagesExample(base, env, sdk, "pro", true, true);
      expect(stream).toContain("X-XA-Session-Id");
      expect(stream).toContain(sdk ? "client.messages.stream" : '"stream":true');
      const plain = messagesExample(base, env, sdk, "pro", false, false);
      expect(plain).toContain(sdk ? "max_retries=0" : '"stream":false');
      expect(plain).not.toMatch(/XA_SESSION_ID|xllm_|xak_/);
    }
  });
  it("allows a safe maker reference in login returns and drops credentials and custom lists", () => {
    expect(
      destination("/llm/guide?maker=DeepSeek&client=pi&selectedModels=extra&token=test")
    ).toEqual({ path: "/llm/guide", query: { client: "pi", maker: "DeepSeek" } });
    expect(destination("/llm/guide?maker=foo/bar")).toEqual({
      path: "/llm/guide",
      query: {}
    });
  });
});
describe("service reference data", () => {
  it("keeps streams bound to the old conversation when another destination opens", async () => {
    let finish!: () => void;
    const stream = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          finish = resolve;
        })
    );
    const session = createChatSession({ catalog: async () => catalog, stream });
    await session.load();
    session.switchTo({ model: "flash", keyId: "one", channel: "direct" });
    const old = session.current.value;
    old.draft = "private";
    const active = session.send();
    session.switchTo({ model: "pro", keyId: "two", channel: "direct" });
    expect(old.turns[0].status).toEqual("streaming");
    expect(session.current.value.turns).toEqual([]);
    finish();
    await active;
    expect(old.turns[0].status).toEqual("complete");
    expect(session.current.value.turns).toEqual([]);
  });
  it("requires keys only for the new consumer and resets its credentials", async () => {
    const demo = createDemo();
    const signal = new AbortController().signal;
    const source = demo.source("first", false, false);
    expect((await source.catalog(signal))?.consumptionEnabled).toBe(true);
    const admin = demo.source("1000", true, true);
    expect((await admin.catalog(signal))?.consumptionEnabled).toBe(true);
    expect(
      (await demo.source("alice", false, false).catalog(signal))?.consumptionEnabled
    ).toBeFalsy();
    await expect(
      source.stream("deepseek-pro", [], signal, {}, vi.fn())
    ).rejects.toThrow();
    demo.consumer("first", "/keys", {
      name: "test",
      assignments: { DeepSeek: "direct" }
    });
    expect(demo.consumer("first", "/keys")).toHaveLength(1);
    demo.reset();
    expect(demo.consumer("first", "/keys")).toHaveLength(0);
  });
  it("keeps reviewed endpoint settings independent of the snapshot contents", () => {
    const db = indexSnapshot(JSON.parse(raw));
    expect(new Set(presets.map((p) => p.id)).size).toEqual(presets.length);
    for (const p of presets) {
      expect(p).not.toHaveProperty("models");
      if (p.id === "ark-native") {
        // Ark has reviewed endpoints but no bundled public account inventory.
        expect(p.responses).toBe("https://ark.cn-beijing.volces.com/api/v3/responses");
        expect(p.video).toBe(
          "https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks"
        );
      } else expect(db.providers.get(p.catalog)?.size).toBeGreaterThan(0);
      expect(p.docs).toMatch(/^https:\/\//);
      expect(validEndpoint(p.endpoint)).toBe(true);
      expect(["bearer", "x-api-key"]).toContain(p.auth);
      expect(p.reviewedAt).toMatch(/^\d{4}-\d{2}-\d{2}$/);
    }
  });
  it("requires explicit selection on conflict or multiple local identities", () => {
    const directory = createDemo().data.value.directory;
    const model = indexSnapshot(JSON.parse(raw)).models.get(
      "anthropic/claude-haiku-5-5"
    )!;
    const prepare = (actualModels: typeof directory.actualModels) =>
      localIndex({ ...directory, actualModels }, []).prepare(model, model.id);
    const actual = { [model.id]: { modelProvider: model.maker } };
    expect(prepare(actual).row.actual).toBe(model.id);
    expect(
      prepare({ ...actual, [model.canonical]: { modelProvider: model.maker } }).issue
    ).toContain("核对");
    expect(prepare({ [model.id]: { modelProvider: "Qwen" } }).issue).toContain("厂商");
  });
});
