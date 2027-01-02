import { eligible, issued, type Choices } from "@/llm/consumption/keys";
import * as identity from "@/llm/identity";
import { observationSource } from "@/llm/shared/observations";
import { describe, it, expect, vi } from "vitest";
import { destination } from "@/llm/router";
import { desktopLink, resourceLink } from "@/llm/pages";
import { createDemo, workerId, catalogOf } from "@/llm/preview/data";
import { changeListing, changeInstance, changeChannel } from "@/llm/preview/edit";
import { previewObservations, previewAccount, previewKeys } from "@/llm/preview";
import { previewUsage } from "@/llm/usage/preview";
import { inventory, coordinate } from "@/llm/resources/inventory";
import { createObservations } from "@/llm/shared/observations";
import { createChatSession } from "@/llm/chat/session";

describe("workspace navigation", () => {
  it("round-trips known resources and discards unrelated return parameters", () => {
    expect(
      destination("/llm/providers?tab=instances&host=lab&instance=one&secret=hidden")
    ).toEqual(resourceLink("instances", "lab", "one"));
    expect(destination("/llm/providers?tab=channels&host=lab&channel=direct")).toEqual(
      resourceLink("channels", "lab", "direct")
    );
    expect(destination("/llm/providers?tab=models&model=vendor%2Fflash")).toEqual(
      resourceLink("models", undefined, "vendor/flash")
    );
    expect(destination("/llm/providers?tab=unknown&instance=one")).toEqual(
      resourceLink("instances")
    );
    expect(destination("/llm/usage?messageId=demo-id&scope=global")).toEqual({
      path: "/llm/usage",
      query: { messageId: "demo-id" }
    });
    expect(destination("/llm/usage?messageId=bad%2Fid")).toEqual({
      path: "/llm/usage",
      query: {}
    });
  });
  it("gives the observer a separate read-only profile", async () => {
    const operator = await previewAccount("xak_dev_1001");
    expect(operator.user.userId).toBe("1001");
    expect(operator.role.permissions).toContain("chat.use");
    expect(operator.role.permissions).not.toContain("runtime.view");
    const viewer = await previewAccount(previewKeys.viewer);
    expect(viewer.role.permissions).toEqual([
      "chat.use",
      "runtime.view",
      "console.view"
    ]);
    expect((await previewAccount(previewKeys.issuer)).role.permissions).not.toContain(
      "runtime.view"
    );
  });
});

describe("document-local resource declarations", () => {
  const channel = { type: "channels" as const, host: "llm-lab", id: "aggregator" };
  const instance = { type: "instances" as const };
  const listing = { type: "models" as const };
  it("keeps the catalog independent and preserves historical bindings across edits", async () => {
    const demo = createDemo();
    const data = demo.data.value;
    const route = {
      host: "llm-lab",
      id: "studio",
      endpoint: "https://example.com/v1/messages",
      mapping: { studio: "vendor/demo", extra: "extra" },
      auth: "bearer" as const
    };
    const p = {
      ...data.instances[0],
      id: "studio-1",
      channel: route.id,
      models: ["studio"],
      count: 2,
      credential: "模拟凭据 100",
      workerPrefix: "demo-"
    };
    const listingData = {
      id: "studio",
      maker: "Example",
      aliases: ["public-studio"]
    };
    const created = changeChannel(data, route, { type: "channels" });
    const supplied = changeInstance(created, p, instance);
    expect(catalogOf(supplied, false).models).not.toContain("studio");
    expect(supplied.instances.at(-1)?.models).toEqual(["studio"]);
    demo.data.value = changeListing(supplied, listingData, listing, false);
    const owner = demo.source("alice", false, false);
    expect(
      (await owner.catalog(new AbortController().signal))?.playgroundModels
    ).toContain("studio");
    {
      const trace: { messageId?: string } = {};
      const stream = owner.stream(
        "studio",
        [],
        new AbortController().signal,
        trace,
        vi.fn()
      );
      await vi.waitFor(() => expect(trace.messageId).toBeTruthy());
      demo.data.value = changeChannel(
        demo.data.value,
        { ...route, mapping: { studio: "vendor/new", extra: "extra" } },
        { type: "channels", host: route.host, id: route.id }
      );
      await stream;
      const first = demo.records.value[0];
      expect(first).toMatchObject({
        outcome: "completed",
        upstreamRequestModel: "vendor/demo",
        provider: "llm-lab/studio-1",
        workerId: workerId(p, 1)
      });
      const q = new URLSearchParams({ scope: "global", messageId: first.messageId! });
      const personal = previewUsage(q, false, [], demo.records.value, "alice", false);
      if (!personal.enabled) throw Error();
      expect(personal.scope).toBe("me");
      expect(personal.recent).toHaveLength(1);
      for (const key of ["apiProvider", "provider", "preferredProvider", "usageType"])
        expect(personal.recent[0]).not.toHaveProperty(key);
      expect(JSON.stringify(personal.recent)).not.toContain("studio-1");
      const next = owner.stream(
        "studio",
        [],
        new AbortController().signal,
        {},
        vi.fn()
      );
      await next;
      expect(demo.records.value[0].upstreamRequestModel).toBe("vendor/new");
      const old = changeListing(
        demo.data.value,
        { ...listingData, aliases: ["studio-alt"] },
        { ...listing, id: "studio" },
        false
      );
      expect(old.instances).toBe(supplied.instances);
      expect(catalogOf(old, false).playgroundModels).toContain("studio");
      const restored = changeListing(
        old,
        listingData,
        { ...listing, id: "studio" },
        false
      );
      expect(restored.instances.at(-1)).toBe(p);
      expect(demo.records.value[1]).toBe(first);
      demo.reset();
      expect(demo.data.value).toEqual(
        expect.objectContaining({ defaultModel: data.defaultModel })
      );
      expect(demo.records.value).not.toContain(first);
    }
  });
  it("prevents invalid references and cross-account edits", () => {
    const d = createDemo().data.value,
      c = d.channels.find((c) => c.id === channel.id)!,
      p = d.instances[0];
    expect(() => changeChannel(d, c, channel, true)).toThrow(/primary/);
    expect(() => changeChannel(d, { ...c, mapping: { x: "y" } }, channel)).toThrow(
      /primary/
    );
    expect(() =>
      changeChannel(
        d,
        { ...c, endpoint: "https://secret@example.com/v1/messages" },
        channel
      )
    ).toThrow();
    expect(() => changeInstance(d, { ...p, id: "unique" }, instance)).toThrow(/凭据/);
    expect(() =>
      changeInstance(d, { ...p, id: "unique", models: ["missing"] }, instance)
    ).toThrow(/模型/);
    expect(() => changeInstance(d, p, instance)).toThrow(/唯一/);
    expect(() =>
      changeListing(
        d,
        { ...d.models[0], id: "replacement" },
        { ...listing, id: d.defaultModel },
        false
      )
    ).toThrow(/不可修改/);
    expect(() =>
      changeListing(
        d,
        { ...d.models[1], aliases: [d.defaultModel] },
        { ...listing, id: d.models[1].id },
        false
      )
    ).toThrow(/别名/);
    const route = { ...c, id: "isolated" };
    const added = changeChannel(d, route, { type: "channels" });
    expect(
      changeChannel(added, route, { ...channel, id: "isolated" }, true).channels
    ).toEqual(d.channels);
    const changed = changeInstance(
      d,
      { ...p, count: 7 },
      { ...instance, host: p.host, id: p.id }
    );
    expect(changed.instances[0].count).toBe(7);
    expect(changed.instances[1]).toBe(d.instances[1]);
    expect(
      changeInstance(changed, p, { ...instance, host: p.host, id: p.id }, true)
        .instances
    ).not.toContainEqual(changed.instances[0]);
  });
  it("preserves Host-scoped identities and counts bounded unique Worker evidence", async () => {
    const demo = createDemo();
    demo.data.value = {
      ...demo.data.value,
      models: demo.data.value.models.filter((m) => m.id !== "future-model")
    };
    const d = demo.data.value;
    const source = createObservations(previewObservations(d));
    await source.refresh("providers");
    const sample = source.state.value.sample!;
    const inv = inventory({
      ...source.state.value,
      sample: { ...sample, workers: [...sample.workers, sample.workers[0]] }
    });
    expect(inv.hosts.size).toBe(3);
    expect(inv.channels.size).toBe(6);
    expect(inv.instances.filter((p) => p.id === "gateway-01")).toHaveLength(2);
    expect(inv.channels.get(coordinate("llm-lab", "gateway"))!.models).not.toContain(
      "future-model"
    );
    expect(inv.channels.get(coordinate("runtime-main", "gateway"))!.models).toContain(
      "future-model"
    );
    expect(inv.models.get("future-model")?.catalog).toBeUndefined();
    expect(inv.models.get("mistral-small")?.samples).toBe(0);
    expect(inv.models.get("deepseek-flash")?.samples).toBe(23);
    expect(inv.instances.reduce((n, p) => n + p.channels, 0)).toBe(
      sample.workers.length
    );
    d.instances[0].count = 15000;
    const large = createObservations(previewObservations(d));
    await large.refresh("providers");
    expect(large.state.value.sample?.workers).toHaveLength(100);
    expect(inventory(large.state.value).instances).toHaveLength(1);
  });
  it("reports an unbound preview turn and resolves it after supply arrives", async () => {
    const demo = createDemo(),
      d = demo.data.value,
      source = demo.source("alice", false, false);
    const id = "mistral-small";
    await expect(
      source.stream(id, [], new AbortController().signal, {}, vi.fn())
    ).rejects.toThrow(/绑定超时/);
    expect(demo.records.value[0]).toMatchObject({
      model: id,
      outcome: "timeout",
      reason: "binding"
    });
    expect(demo.records.value[0].workerId).toBeUndefined();
    const p = d.instances.at(-1)!;
    const c = { ...d.channels.at(-1)!, id: "new", mapping: { [id]: id } };
    demo.data.value = changeInstance(
      changeChannel(d, c, { type: "channels" }),
      { ...p, models: [id], channel: c.id },
      { type: "instances", id: p.id, host: p.host }
    );
    const session = createChatSession(source);
    await session.load();
    session.current.value.model = id;
    session.current.value.draft = "hello";
    const pending = session.send();
    await vi.waitFor(() =>
      expect(session.current.value.turns[0]?.trace.messageId).toBeTruthy()
    );
    session.remove(session.current.value.id);
    await pending;
    expect(demo.records.value[0]).toMatchObject({
      model: id,
      outcome: "interrupted",
      workerId: workerId(p, 1)
    });
    expect(session.current.value.turns).toHaveLength(0);
    session.dispose();
  });
});
it("applies only a current unauthorized configuration read to the captured login", async () => {
  const expire = vi.spyOn(identity, "expireLogin").mockImplementation(() => {});
  const fetcher = vi.spyOn(globalThis, "fetch");
  try {
    const api = observationSource(
      { mode: "api", apiBaseUrl: "/api" },
      { userId: "me01", role: "member", accessKey: "xak_fixture_43" }
    );
    for (const status of [403, 401]) {
      fetcher.mockResolvedValueOnce(new Response(null, { status }));
      await expect(api.configuration(new AbortController().signal)).rejects.toThrow();
      expect(expire).toHaveBeenCalledTimes(status === 401 ? 1 : 0);
    }
    const old = new AbortController();
    fetcher.mockImplementationOnce(async () => {
      old.abort();
      return new Response(null, { status: 401 });
    });
    await expect(api.configuration(old.signal)).rejects.toThrow();
    expect(expire).toHaveBeenCalledExactlyOnceWith("xak_fixture_43");
  } finally {
    expire.mockRestore();
    fetcher.mockRestore();
  }
});
it("lists every prepared chat model once and retains access across label edits", async () => {
  const demo = createDemo();
  for (const scenario of [true, "fleet", false] as const) {
    demo.reset(scenario);
    const d = demo.data.value;
    const catalog = catalogOf(d, true);
    expect(new Set(catalog.models).size).toBe(catalog.models.length);
    expect(catalog.models).toEqual(
      expect.arrayContaining(Object.keys(d.directory.actualModels))
    );
    expect(catalog.playgroundModels).toContain("claude-haiku-5-5");
    for (const id of ["glm-5.3", "kimi-k3.1-pro", "claude-haiku-5-5"])
      expect(catalog.playgroundModels).toContain(id);
  }
  const before = demo.data.value;
  const id = "claude-haiku-5-5";
  const available = () =>
    (demo.consumer("first", "/consumption") as Choices).aggregator.models;
  expect(available()[id]).toBe("Anthropic");
  demo.define(
    "actualModels",
    id,
    { modelProvider: "Anthropic", displayName: "Updated" },
    before.directory.revision
  );
  expect(catalogOf(demo.data.value, false).playgroundModels).toContain(id);
  expect(available()[id]).toBe("Anthropic");
  expect(demo.data.value.models).toEqual(before.models);
});
it("keeps unknown models and client aliases out of preview calls", async () => {
  const demo = createDemo(),
    source = demo.source("alice", false, false);
  demo.data.value = {
    ...demo.data.value,
    models: demo.data.value.models.filter((m) => m.id !== "future-model")
  };
  for (const id of ["future-model", "claude-sonnet-5"]) {
    await expect(
      source.stream(id, [], new AbortController().signal, {}, vi.fn())
    ).rejects.toThrow("当前模型无法在 Playground 中对话");
  }
  expect(demo.records.value).toHaveLength(76);
});

describe("personal consumption", () => {
  it("intersects grants and maker selections with each exact model, independent of overlap", () => {
    const choices: Choices = {
      direct: {
        displayName: "Direct",
        multiplier: "1.0000",
        models: { a: "one", b: "one" }
      },
      gateway: {
        displayName: "Gateway",
        multiplier: "1.0000",
        models: { a: "one", c: "two" }
      }
    };
    const key = {
      keyId: crypto.randomUUID(),
      name: "Coding",
      createdAt: "today",
      revision: 1,
      assignments: { one: "gateway", two: "gateway" }
    };
    expect(eligible(key, choices, "a")).toBe("gateway");
    expect(eligible(key, choices, "c")).toBe("gateway");
    expect(eligible(key, choices, "b")).toBeUndefined();
    expect(eligible(key, { direct: choices.direct }, "a")).toBeUndefined();
    expect(destination("/llm/keys?token=never")).toEqual({
      path: "/llm/keys",
      query: {}
    });
  });
  it("binds free Local Qwen chat to the adopted channel and never borrows an unqualified route", async () => {
    const demo = createDemo({ strict: true });
    const { key } = issued.parse(
      demo.consumer("first", "/keys", {
        name: "Local",
        assignments: { Qwen: "local-qwen" }
      })
    );
    const channel = demo.data.value.channels.find((c) => c.id === "local-qwen")!;
    expect(channel).toMatchObject({
      definitionId: "local-qwen",
      definitionRevision: 1,
      anonymous: true
    });
    expect(demo.choicesFor("first")["local-qwen"].multiplier).toBe("0.0000");
    const source = demo.source("first", false, false);
    const send = (id: string) =>
      source.stream(
        id,
        [{ role: "user", content: "hello" }],
        new AbortController().signal,
        {},
        vi.fn(),
        undefined,
        key.keyId,
        "local-qwen"
      );
    await send("qwen3-1.7b");
    expect(demo.records.value[0]).toMatchObject({
      actualApiProvider: "local-qwen",
      model: "qwen3-1.7b",
      consumptionKeyId: key.keyId,
      appliedDefinitionRevision: 1,
      receiptVerified: true,
      terminalWritten: true
    });
    await send("qwen-coder");
    expect(demo.records.value[0]).toMatchObject({
      actualApiProvider: "local-qwen",
      model: "qwen-coder",
      consumptionKeyId: key.keyId,
      receiptVerified: true
    });
    delete channel.definitionId;
    await expect(send("qwen3-0.6b")).rejects.toThrow("绑定超时");
  });

  it("keeps provider spellings at the upstream boundary in preview", async () => {
    const demo = createDemo();
    const { key } = issued.parse(
      demo.consumer("first", "/keys", {
        name: "One service",
        assignments: { Anthropic: "aggregator", Google: "aggregator" }
      })
    );
    const source = demo.source("first", false, false);
    for (const [model, upstream] of [
      ["claude-haiku-4.5", "copilot/claude-haiku-4.5"],
      ["gemini-3.1-flash-lite", "google/models/gemini-3.1-flash-lite"]
    ] as const) {
      await source.stream(
        model,
        [{ role: "user", content: "hello" }],
        new AbortController().signal,
        {},
        vi.fn(),
        undefined,
        key.keyId
      );
      expect(
        demo.records.value.find(
          (r) => r.consumptionKeyId === key.keyId && r.model === model
        )
      ).toMatchObject({
        requestedModel: model,
        upstreamRequestModel: upstream,
        upstreamModel: model + "-demo",
        actualApiProvider: "aggregator",
        receiptVerified: true
      });
      await expect(
        source.stream(
          upstream,
          [],
          new AbortController().signal,
          {},
          vi.fn(),
          undefined,
          key.keyId
        )
      ).rejects.toThrow();
    }
  });
  it("isolates preview accounts and records the chosen global channel", async () => {
    const demo = createDemo(),
      fresh = issued.parse(
        demo.consumer("first", "/keys", {
          name: "One",
          assignments: { DeepSeek: "direct" }
        })
      );
    expect(demo.consumer("other", "/keys")).toEqual([]);
    expect(JSON.stringify(demo.consumer("first", "/keys"))).not.toContain(fresh.token);
    const source = demo.source("first", false, false);
    await source.stream(
      "deepseek-flash",
      [{ role: "user", content: "hello" }],
      new AbortController().signal,
      {},
      () => {},
      undefined,
      fresh.key.keyId
    );
    expect(
      demo.records.value.find((c) => c.consumptionKeyId === fresh.key.keyId)
    ).toMatchObject({ requestedApiProvider: "direct", actualApiProvider: "direct" });
    demo.reset();
    expect(demo.consumer("first", "/keys")).toEqual([]);
  });
});

describe("Desktop gateway and personal key lifecycle", () => {
  it("keeps the maker action scoped and only round-trips an opaque reference in the guide", () => {
    const keyId = crypto.randomUUID();
    expect(
      destination(
        "/llm/guide?client=desktop&keyId=" +
          keyId +
          "&token=xllm_ignore&model=deepseek-flash"
      )
    ).toEqual({
      path: "/llm/guide",
      query: { keyId, client: "desktop", model: "deepseek-flash" }
    });
    expect(destination("/llm/guide?client=unknown&keyId=xllm_never")).toEqual({
      path: "/llm/guide",
      query: {}
    });
    expect(destination("/llm/providers?tab=desktop&keyId=hidden")).toEqual(
      desktopLink()
    );
    expect(
      destination(
        "/llm/providers?tab=api-providers&definition=lab&action=desktop&keyId=hidden"
      )
    ).toEqual(desktopLink("lab"));
    expect(
      destination(
        "/llm/providers?tab=api-providers&definition=lab&action=desktop&model=haiku&body=hidden"
      )
    ).toEqual(desktopLink("lab"));
    expect(
      destination("/llm/providers?tab=api-providers&action=desktop&model=haiku")
    ).toEqual(desktopLink());
    expect(
      destination(
        "/llm/providers?tab=services&action=configure&keyId=hidden&host=untrusted"
      )
    ).toEqual({
      path: "/llm/providers",
      query: { tab: "services", action: "configure" }
    });
    expect(
      destination("/llm/providers?tab=api-providers&definition=lab&action=configure")
    ).toEqual(resourceLink("api-providers", undefined, "lab"));
  });
  it("changes only the requested maker and keeps Native aliases distinct", () => {
    const demo = createDemo();
    const d = demo.data.value.directory;
    const change = {
      ...d,
      revision: d.revision + 1,
      desktopMappings: {
        ...d.desktopMappings,
        Qwen: { enabled: true, models: { "claude-sonnet-5": "qwen3-1.7b" } }
      }
    };
    demo.desktop(change);
    const catalog = catalogOf(demo.data.value, false);
    expect(catalog.desktopAliases["qwen3-1.7b"]).toEqual(["claude-sonnet-5"]);
    expect(catalog.desktopAliases["deepseek-flash"]).toEqual(["claude-sonnet-5"]);
    expect(catalog.aliases["qwen3-1.7b"]).toBeUndefined();
    expect(() =>
      demo.desktop({
        ...change,
        revision: change.revision + 1,
        desktopMappings: { DeepSeek: { enabled: true, models: { bad: "qwen3-1.7b" } } }
      })
    ).toThrow();
    expect(() => demo.desktop(change)).toThrow();
  });
  it("checks owner and revision on permanent removal and leaves the other key active", () => {
    const demo = createDemo(),
      form = { name: "First", assignments: { DeepSeek: "direct" } };
    const first = issued.parse(demo.consumer("first", "/keys", form)).key;
    const other = issued.parse(
      demo.consumer("first", "/keys", { ...form, name: "Second" })
    ).key;
    const revoke = "/keys/" + first.keyId + "/revoke";
    expect(() => demo.consumer("bobby", revoke, { revision: 1 })).toThrow();
    expect(() => demo.consumer("first", revoke, { revision: 2 })).toThrow();
    demo.consumer("first", revoke, { revision: 1 });
    expect(demo.consumer("first", "/keys")).toEqual([
      expect.objectContaining({
        ...other,
        expired: false,
        spend: expect.objectContaining({ activeCalls: 0, available: true })
      })
    ]);
    expect(() =>
      demo.consumer("first", revoke.replace("revoke", "configure"), {
        ...form,
        revision: 1
      })
    ).toThrow();
  });
});

it("separates same-named installations before joining model, replica or channel declarations", async () => {
  const source = createObservations(previewObservations(createDemo().data.value));
  await source.refresh("providers");
  const sample = source.state.value.sample!;
  const seed = sample.workers[0];
  const first = {
    ...seed,
    workerId: "w1",
    endpointManagerId: "socket",
    providerUserId: "alice",
    providerOwnerStatus: "registered" as const,
    workerProperties: {
      "llm.hostKey": "home",
      "llm.providerId": "coding-01",
      "llm.replica": "1",
      "chat.models": '["glm-5.3"]',
      "llm.apiProvider": "go"
    }
  };
  const second = {
    ...first,
    workerId: "w2",
    providerUserId: "bobb",
    workerProperties: { ...first.workerProperties, "llm.replica": "2" }
  };
  const inspect = (workers: typeof sample.workers) =>
    inventory({ ...source.state.value, sample: { ...sample, workers } });
  const coord = coordinate("home", "coding-01");
  for (const other of [
    second,
    {
      ...second,
      endpointManagerId: "system-builtin",
      providerUserId: undefined,
      providerOwnerStatus: "built-in" as const
    }
  ]) {
    const view = inspect([first, other, first]);
    expect(view.ownerReviews.get(coord)?.workers.map((w) => w.workerId)).toEqual([
      "w1",
      "w2"
    ]);
    expect(view.ownerReviews.get(coord)?.conflict).toBe(true);
    expect(view.sampleCounts).toEqual({ instances: 0, hosts: 0, channels: 0 });
    expect(view.models.get("glm-5.3")?.samples).toBe(2);
    expect(view.instances).toHaveLength(0);
  }
  const old = {
    ...first,
    workerId: "legacy",
    providerUserId: undefined,
    providerOwnerStatus: "unassociated" as const
  };
  const former = {
    ...old,
    workerId: "legacy-only",
    workerProperties: {
      ...old.workerProperties,
      "llm.providerId": "old-only",
      "chat.models": '["retired"]'
    }
  };
  for (const mixed of [
    [old, first, former, old],
    [first, old, former]
  ]) {
    const view = inspect(mixed);
    expect(view.ownerReviews.size).toBe(0);
    expect(view.unassociated).toEqual([old, former]);
    expect(view.instances).toHaveLength(1);
    expect(view.instances[0]).toMatchObject({
      workers: [first],
      channels: 1,
      conflict: false
    });
    expect(view.models.get("glm-5.3")?.samples).toBe(1);
    expect(view.models.get("retired")).toBeUndefined();
  }
  const partial = inspect([
    first,
    { ...second, providerUserId: undefined, providerOwnerStatus: "unknown" }
  ]);
  expect(partial.instances[0].workers).toEqual([first]);
  expect(partial.ownerReviews.get(coord)?.conflict).toBe(false);
  expect(partial.ownerReviews.get(coord)?.workers).toHaveLength(1);
  const ok = inspect([first, { ...second, providerUserId: "alice" }]);
  expect(ok.instances[0].channels).toBe(2);
  expect(ok.ownerReviews.size).toBe(0);
  const hidden = inspect(
    [first, second].map((w) => ({
      ...w,
      providerUserId: undefined,
      providerOwnerStatus: undefined
    }))
  );
  expect(hidden.ownerReviews.size).toBe(0);
});
