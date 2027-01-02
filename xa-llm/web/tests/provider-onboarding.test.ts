import { describe, it, expect, vi } from "vitest";
import { matchingChannels } from "@/llm/consumption/access";
import { createDemo } from "@/llm/preview/data";
import { asManager } from "./preview-manager";
import { presets } from "@/llm/supply/references";
import { inspect, suggestId, label } from "@/llm/supply/onboarding";
import {
  applyReference,
  definitionWriter,
  modelLibrary
} from "@/llm/supply/definitions";
import { eligible, issued, type Choices, type KeySeed } from "@/llm/consumption/keys";
const catalog = [
  {
    modelId: "coding",

    allowed: true,
    restricted: false,
    queryFunction: "turn",
    target: { model: ["coding"] },
    aliases: ["alias"]
  },
  {
    modelId: "other",
    modelProvider: "otherMaker",

    allowed: true,
    restricted: false,
    queryFunction: "turn",
    target: { model: ["other"] }
  }
];
const row = { actual: "coding", upstream: "flash", maker: "maker", makerName: "Maker" };
describe("Provider onboarding", () => {
  it("keeps fixed Messages destinations explicit and local to the preset", () => {
    expect(presets.map((p) => [p.endpoint, p.auth])).toEqual([
      ["https://opencode.ai/inference/go/anthropic/v1/messages", "bearer"],
      ["https://api.deepseek.com/anthropic/v1/messages", "bearer"],
      ["https://ark.cn-beijing.volces.com/api/compatible/v1/messages", "x-api-key"],
      ["https://api.anthropic.com/v1/messages", "x-api-key"]
    ]);
    expect(label("direct", "direct")).toBe("direct");
  });
  it("validates explicit model identities and reuses makers", () => {
    const d = createDemo().data.value.directory;
    const proposed = inspect(
      [row, { ...row, actual: "future", upstream: "future" }],
      d,
      catalog,
      true
    );
    expect(proposed.problems).toEqual([]);
    expect(proposed.makers.size).toBe(1);
    expect([...proposed.models.keys()]).toEqual(["coding", "future"]);
    for (const rows of [
      [row, row],
      [{ ...row, actual: "alias" }],
      [{ ...row, actual: "other" }],
      [{ ...row, maker: "" }],
      [{ ...row, upstream: "*" }]
    ]) {
      expect(inspect(rows, d, catalog, true).problems.length).toBeGreaterThan(0);
    }
    expect(
      inspect([{ ...row, actual: "deepseek-flash", maker: "" }], d, catalog, true)
        .models.size
    ).toBe(0);
  });
  it("registers all new makers and models with one reviewed write and rejects a stale draft", async () => {
    const demo = createDemo(),
      transport = vi.fn(asManager(demo));
    const library = modelLibrary(
      "/api/v1/llm",
      new AbortController().signal,
      transport
    );
    const before = demo.data.value.directory;
    const makers = new Map([
      ["Studio", "Studio"],
      ["TestLab", "Test Lab"]
    ]);
    const models = [
      { id: "studio-text", maker: "Studio" },
      { id: "lab-text", maker: "TestLab" }
    ];
    const next = await library.register(before, makers, models);
    expect(transport.mock.calls.map((c) => c[2])).toEqual([
      "/supply/definitions/model-library/review",
      "/supply/definitions/model-library/apply"
    ]);
    expect(next.revision).toBe(before.revision + 1);
    expect(next.apiProviders).toEqual(before.apiProviders);
    expect(next.actualModels["studio-text"].modelProvider).toBe("Studio");
    expect(next.actualModels["lab-text"].modelProvider).toBe("TestLab");
    await expect(library.register(before, makers, models)).rejects.toMatchObject({
      code: "revision_conflict"
    });
    await expect(
      library.register(next, new Map(), [{ ...models[0], displayName: "overwritten" }])
    ).rejects.toMatchObject({ code: "revision_conflict" });
    expect(transport.mock.calls.filter((c) => c[2].endsWith("/apply"))).toHaveLength(1);
    expect(demo.data.value.directory).toEqual(next);
  });
  it("issues a bounded local ID without merging accounts", () => {
    const id = "a".repeat(64),
      key = suggestId(id, {});
    expect(key).toHaveLength(64);
    const p = createDemo().managed().providers["direct-01"];
    expect(suggestId(id, { [key]: p })).toBe("a".repeat(61) + "-02");
  });
  it("keeps preview grants separate across registration, reference, activation, issuance and reset", async () => {
    const demo = createDemo();
    demo.reset(true);
    const fetch = vi.spyOn(globalThis, "fetch");
    try {
      const original = demo.groups.groupFor("first")!;
      const controller = new AbortController();
      const transport = asManager(demo);
      const write = definitionWriter("/api/v1/llm", controller.signal, transport);
      const host = demo.managed();
      expect(host.providers).toEqual({});
      const before = demo.data.value.directory.revision;
      const d = await write(
        "api-providers",
        "new-route",
        {
          displayName: "New Route",
          addressMode: "fixed",
          authentication: "bearer",
          endpoint: "https://test.example.com/v1/messages",
          modelMapping: { "deepseek-flash": "a", "deepseek-pro": "b" }
        },
        before,
        true
      );
      await expect(
        write("api-providers", "new-route", {}, before, true)
      ).rejects.toMatchObject({ code: "revision_conflict" });
      const updated = await applyReference(
        "",
        controller.signal,
        transport,
        host.hostKey,
        host.revision,
        "local",
        "new-route",
        d.apiProviders["new-route"],
        ""
      );
      expect(updated.apiProviders.local.definitionId).toBe("new-route");
      const add = (name: string, models: string[]) =>
        demo.modify(
          { action: "create" },
          {
            id: name,
            apiProvider: "local",
            usageType: "subscription",
            models,
            maxParallel: 2,
            demoCredential: name,
            revision: demo.managed().revision
          }
        );
      add("one", ["deepseek-pro"]);
      const first = demo.managed();
      expect(first.providers.one.state).toBe("disabled");
      expect(() =>
        demo.modify({ action: "enable", id: "one" }, { revision: host.revision })
      ).toThrow();
      demo.modify({ action: "enable", id: "one" }, { revision: first.revision });
      add("two", ["deepseek-flash"]);
      expect(demo.managed().providers.one.installedWorkers).toBe(2);
      expect(demo.data.value.directory.revision).toBe(before + 1);
      const seed: KeySeed = { channel: "new-route", models: ["deepseek-pro"] };
      const choices = () => demo.consumer("first", "/consumption") as Choices;
      const targets = () =>
        matchingChannels(
          choices(),
          seed.models[0],
          "DeepSeek",
          "anthropic_messages",
          seed.channel
        );
      expect(targets()).toEqual([]);
      expect(() =>
        demo.consumer("first", "/keys", {
          name: "no",
          assignments: { DeepSeek: "new-route" }
        })
      ).toThrow();
      const change = () =>
        demo.groups.reviewGroup({
          ...original,
          recommended: true,
          channels: {
            ...original.channels,
            "new-route": { scope: "all", multiplier: "1.0000", models: [] }
          }
        });
      const stale = change();
      change().commit();
      expect(() => stale.commit()).toThrow();
      expect(demo.consumer("other", "/consumption")).not.toHaveProperty("new-route");
      expect(targets()).toEqual(["new-route"]);
      const assignments = { DeepSeek: targets()[0] };
      const key = issued.parse(
        demo.consumer("first", "/keys", { name: "test", assignments })
      ).key;
      expect(eligible(key, choices(), "deepseek-flash")).toBe("new-route");
      expect(eligible(key, choices(), "deepseek-pro")).toBe("new-route");
      expect(choices()).toHaveProperty("direct");
      demo.reset();
      expect(choices()).not.toHaveProperty("new-route");
      expect(demo.consumer("first", "/keys")).toEqual([]);
      expect(fetch).not.toHaveBeenCalled();
    } finally {
      fetch.mockRestore();
    }
  });
});
