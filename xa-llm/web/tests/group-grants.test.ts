import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import { usagePreview } from "@/llm/preview/usageHistory";
import { historySchema } from "@/llm/usage/history";
import { createDemo } from "@/llm/preview/data";
import { directorySchema, channelDraft } from "@/llm/supply/definitions";
import { managementSchema } from "@/llm/supply/managed";
import { asManager } from "./preview-manager";
import { loadPolicy } from "@/llm/consumption/policy";
import GroupGrants from "@/llm/consumption/GroupMembers.vue";
import {
  optionsFor,
  makerRoutes,
  groupProblem,
  serviceGoal,
  coversService,
  type GroupDraft
} from "@/llm/consumption/groups";
import { playgroundChannel } from "@/llm/consumption/keys";
import { supports } from "@/llm/consumption/access";
import { issued, type PersonalKey } from "@/llm/consumption/keys";

function mountGrants(live: Awaited<ReturnType<typeof loadPolicy>>, user?: string) {
  const host = document.createElement("div");
  const app = createApp(GroupGrants, { live, start: user ? { user } : undefined });
  app.mount(host);
  return { app, host };
}

it("previews a reduced scope, requires confirmation, and preserves another user's grants", async () => {
  const demo = createDemo();
  const live = await loadPolicy(
    "/api/v1/llm",
    new AbortController().signal,
    asManager(demo)
  );
  const requests = vi.spyOn(globalThis, "fetch");
  const { app, host } = mountGrants(live);
  try {
    const click = (name: string) =>
      [...host.querySelectorAll("button")]
        .find((b) => b.textContent?.includes(name))!
        .click();
    click("新消费者");
    await nextTick();
    const light = host.querySelector<HTMLInputElement>('input[value="light"]')!;
    expect(light.type).toBe("radio");
    light.checked = true;
    light.dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    expect(host.querySelectorAll("input:checked")).toHaveLength(1);
    expect(host.querySelector(".impact")?.textContent).toContain("DeepSeek Flash");
    expect(host.querySelector(".impact")?.textContent).not.toContain("DeepSeek Pro");
    click("核对变更");
    await vi.waitFor(() => expect(host.textContent).toContain("确认保存"));
    expect(host.querySelector(".review")?.textContent).toContain("direct →");
    expect(host.querySelector(".review")?.textContent).toContain("→ aggregator");
    expect(demo.groups.groupFor("first")?.id).toBe("default");
    click("确认保存");
    await vi.waitFor(() => expect(demo.groups.groupFor("first")?.id).toBe("light"));
    expect(demo.groups.groupFor("1000")?.id).toBe("default");
    expect(requests).not.toHaveBeenCalled();
  } finally {
    app.unmount();
    requests.mockRestore();
  }
});

const flash = "deepseek-flash",
  pro = "deepseek-pro";
function setup() {
  const demo = createDemo();
  const group = demo.groups;
  const user = "first";
  const issue = () =>
    issued.parse(
      demo.consumer(user, "/keys", {
        name: "my client",
        assignments: { DeepSeek: "direct" }
      })
    ).key;
  const mine = () => demo.consumer(user, "/keys") as PersonalKey[];
  const assign = (id: string) => group.assign(user, id, group.version, demo.data.value);
  const stream = (
    key: PersonalKey,
    id: string,
    expected?: string,
    trace: { messageId?: string } = {}
  ) =>
    demo
      .source(user, false, false)
      .stream(
        id,
        [],
        new AbortController().signal,
        trace,
        vi.fn(),
        undefined,
        key.keyId,
        expected
      );
  return { demo, group, user, issue, mine, assign, stream };
}
it("projects each native model pair while choosing one channel per maker", () => {
  const demo = createDemo({ strict: true });
  const selected = demo.choicesFor("first");
  const personal = issued.parse(
    demo.consumer("first", "/keys", {
      name: "native",
      assignments: { DeepSeek: "direct" }
    })
  ).key;
  expect(selected.direct.modelsByProtocol).toEqual({
    anthropic_messages: [flash, pro],
    openai_responses: [flash]
  });
  expect(supports(selected.direct, flash, "openai_responses")).toBe(true);
  expect(supports(selected.direct, pro, "openai_responses")).toBe(false);
  expect(playgroundChannel(personal, selected, pro)).toBe("direct");
  const mixed = {
    direct: {
      ...selected.direct,
      modelsByProtocol: { anthropic_messages: [flash], openai_responses: [pro] }
    }
  };
  expect(playgroundChannel(personal, mixed, pro)).toBe("direct");
  expect(supports(mixed.direct, pro)).toBe(false);
  expect(supports(mixed.direct, pro, "openai_responses")).toBe(true);
  expect(playgroundChannel(personal, mixed, flash)).toBe("direct");
  const responseOnly = {
    channel: "direct",
    models: [flash],
    modelsByProtocol: { openai_responses: [flash] }
  };
  expect(serviceGoal(demo.data.value.directory, responseOnly)).toMatchObject({
    model: flash,
    channel: "direct",
    client: "codex"
  });
  expect(
    serviceGoal(demo.data.value.directory, {
      ...responseOnly,
      modelsByProtocol: { anthropic_messages: [flash] }
    }).client
  ).toBe("claude");
  const host = demo.managed();
  expect(host.providers["direct-01"].modelsByProtocol?.openai_responses).toEqual([
    flash
  ]);
  expect(
    host.providers["direct-02"].modelsByProtocol?.openai_responses
  ).toBeUndefined();
});
it("accepts a shared three-route definition, but requires separate accounts for text and video", () => {
  const demo = createDemo({ strict: true });
  const dir = demo.data.value.directory;
  const { endpoint, modelMapping, authentication, addressMode } =
    dir.apiProviders.video;
  const video = { endpoint, modelMapping, authentication, addressMode };
  const film = Object.keys(modelMapping)[0];
  const both = dir.apiProviders.direct.protocols!;
  const protocols = { ...both, seedance: video };
  dir.apiProviders.direct.protocols = protocols;
  const current = directorySchema.parse(dir).apiProviders.direct;
  expect(current.protocols?.seedance?.modelMapping).toEqual(modelMapping);
  const file = channelDraft("direct", current);
  expect(Object.keys(file.protocols!)).toEqual([
    "anthropic_messages",
    "openai_responses"
  ]);
  expect(file.protocols?.seedance).toBeUndefined();
  expect(() => channelDraft("video", dir.apiProviders.video)).toThrow();
  dir.apiProviders.direct.protocols = {
    openai_responses: both.openai_responses,
    seedance: video
  };
  expect(directorySchema.safeParse(dir).success).toBe(true);
  dir.apiProviders.direct.protocols = {
    ...both,
    seedance: { ...video, modelMapping: { [flash]: "wrong-kind" } }
  };
  expect(directorySchema.safeParse(dir).success).toBe(false);
  const host = demo.managed();
  host.apiProviders.direct.protocols = {
    ...host.apiProviders.direct.protocols,
    seedance: { ...video, endpoint: endpoint! }
  };
  const videoAccount = host.providers["video-01"];
  videoAccount.apiProvider = "direct";
  videoAccount.modelsByProtocol = { seedance: [film] };
  expect(managementSchema.safeParse(host).success).toBe(true);
  videoAccount.models.push(flash);
  videoAccount.modelsByProtocol.anthropic_messages = [flash];
  expect(managementSchema.safeParse(host).success).toBe(false);
});

it("grants the same model on an idle Codex channel without giving it Playground access", async () => {
  const { demo, user, stream, assign } = setup();
  const channel = "deepseek-responses";
  expect(demo.choicesFor(user)[channel]).toBeUndefined();
  assign("coding");
  expect(demo.data.value.instances.some((i) => i.channel === channel)).toBe(false);
  expect(demo.choicesFor(user)[channel]).toMatchObject({
    modelsByProtocol: { openai_responses: [flash] },
    models: { [flash]: "DeepSeek" }
  });
  const key = issued.parse(
    demo.consumer(user, "/keys", {
      name: "Codex",
      assignments: { DeepSeek: channel }
    })
  ).key;
  await expect(stream(key, flash, channel)).rejects.toThrow("该 Key 无法使用此模型");
});
it.each([
  { from: false, to: true, expected: "仅统计 → 从平台钱包扣款", limit: "未启用 → 2" },
  { from: true, to: false, expected: "从平台钱包扣款 → 仅统计", limit: "8 → 未启用" },
  { from: true, to: true, expected: "所有个人 Key 共享", limit: "8 → 2" }
])(
  "shows a membership change with identical channels and rates ($limit)",
  async ({ from, to, expected, limit }) => {
    const { demo, group, user, issue } = setup();
    issue();
    const original = group
      .reviewGroup({
        ...group.groupFor(user)!,
        recommended: true,
        chargeCredits: from,
        userConcurrency: 8
      })
      .commit();
    group
      .reviewGroup({
        ...original,
        id: "sameprice",
        name: "同价组",
        revision: 0,
        recommended: false,
        chargeCredits: to,
        userConcurrency: 2
      })
      .commit();
    const live = await loadPolicy(
      "/api/v1/llm",
      new AbortController().signal,
      asManager(demo)
    );
    const { app, host } = mountGrants(live, user);
    try {
      const choice = host.querySelector<HTMLInputElement>('input[value="sameprice"]')!;
      expect(choice.disabled).toBe(false);
      choice.checked = true;
      choice.dispatchEvent(new Event("change", { bubbles: true }));
      await nextTick();
      [...host.querySelectorAll("button")]
        .find((b) => b.textContent?.includes("核对变更"))!
        .click();
      await vi.waitFor(() =>
        expect(host.querySelector(".billing-change")?.textContent).toContain(expected)
      );
      expect(host.querySelector(".billing-change")?.textContent).toContain(limit);
      expect(host.querySelector(".review")?.textContent).not.toContain("消费价格变化");
      expect(group.groupFor(user)?.id).toBe("default");
    } finally {
      app.unmount();
    }
  }
);

it("preserves the preview quote on dispatch and distinguishes a free route from unpriced history", async () => {
  const { demo, group, user, issue, stream } = setup();
  const key = issue();
  const admission: { messageId?: string } = {};
  const send = stream(key, flash, "direct", admission);
  await vi.waitFor(() => expect(admission.messageId).toBeTruthy());
  const initial = group.groupFor(user)!;
  group
    .reviewGroup({
      ...initial,
      recommended: true,
      channels: {
        ...initial.channels,
        direct: { ...initial.channels.direct, multiplier: "0" }
      }
    })
    .commit();
  await send;
  await stream(key, flash, "direct");
  const rows = historySchema.parse(
    usagePreview(
      "/usage/history",
      new URLSearchParams({ key: key.keyId }),
      user,
      false,
      false,
      [flash],
      demo.records.value
    )
  ).rows;
  expect(rows).toHaveLength(2);
  expect(rows[0]).toMatchObject({
    consumptionPricing: "free",
    consumptionPoints: "0",
    debitStatus: "free"
  });
  expect(rows[1]).toMatchObject({
    consumptionPricing: "estimated",
    debitStatus: "observation_only",
    multiplier: initial.channels.direct.multiplier
  });
  expect(Number(rows[1].consumptionPoints)).toBeGreaterThan(0);
  expect(rows.every((row) => !row.debitedPoints)).toBe(true);
});

it("reviews pricing separately, rejects stale confirmations and keeps Key assignments intact", async () => {
  const { demo, user, issue, mine } = setup();
  const key = issue();
  const api = asManager(demo);
  const base = "/api/v1/llm";
  const signal = new AbortController().signal;
  const read = () =>
    api(base, signal, "/consumption", undefined, {
      userId: user,
      role: "member",
      accessKey: "xak_preview_test"
    }) as Promise<{
      authorization: string;
      channels: Record<string, { multiplier: string }>;
      prices: Record<string, unknown>;
    }>;
  const before = await read();
  const live = await loadPolicy(base, signal, api);
  const prior = live.groups.find((g) => g.id === "default")!;
  const draft = {
    ...prior,
    recommended: true,
    channels: {
      ...prior.channels,
      direct: { ...prior.channels.direct, multiplier: "0.6" }
    }
  };
  const review = await live.inspect({ group: draft });
  expect(review.changes).toEqual([]);
  expect(review.multipliers).toEqual([
    { channel: "direct", from: "1.0000", to: "0.6" }
  ]);
  expect(review.priceKeys).toBeGreaterThan(0);
  expect(review.reconfigureKeys).toBe(0);
  expect((await read()).channels.direct.multiplier).toBe("1.0000");
  await review.commit();
  await expect(review.commit()).rejects.toThrow();
  const after = await read();
  expect(after.authorization).toEqual(before.authorization);
  expect(after.channels.direct.multiplier).toBe("0.6");
  expect(after.prices).toHaveProperty(flash);
  expect(mine()).toContainEqual(
    expect.objectContaining({
      keyId: key.keyId,
      revision: key.revision,
      assignments: key.assignments
    })
  );
});
it("matches the selected model subset and one common channel per maker", () => {
  const { demo } = setup();
  const d = demo.data.value.directory,
    routes = makerRoutes(d);
  expect(
    optionsFor(
      {
        direct: { scope: "all", multiplier: "1.0000", models: [] },
        gateway: { scope: "all", multiplier: "1.0000", models: [] }
      },
      routes
    ).get("DeepSeek")
  ).toEqual(expect.arrayContaining(["direct", "gateway"]));
  const seed = { models: [flash], channel: "direct" };
  const draft: GroupDraft = {
    ...demo.keyGroups[0],
    channels: { direct: { scope: "selected", multiplier: "1.0000", models: [flash] } },
    recommended: false
  };
  expect(coversService(draft, seed, d)).toBe(true);
  expect(coversService(draft, { ...seed, models: [flash, pro] }, d)).toBe(false);
  expect(
    groupProblem(
      {
        ...draft,
        channels: {
          gateway: { scope: "selected", multiplier: "1.0000", models: [flash, pro] }
        }
      },
      demo.keyGroups,
      routes
    )
  ).toContain(pro);
  expect(
    groupProblem(
      {
        ...draft,
        channels: {
          direct: { scope: "selected", multiplier: "1.0000", models: [flash, flash] }
        }
      },
      demo.keyGroups,
      routes
    )
  ).toContain("一次");
  for (const g of demo.keyGroups)
    expect(groupProblem({ ...g, recommended: false }, demo.keyGroups, routes)).toBe("");
});
it("a group is an allow-list of individual models, even for a shared channel", async () => {
  const { demo, user, assign, issue, stream, mine } = setup();
  const key = issue(),
    other = issue();
  const oldVersion = demo.groups.version;
  assign("light");
  expect(() =>
    demo.groups.assign(user, "default", oldVersion, demo.data.value)
  ).toThrow();
  expect(demo.choicesFor(user)).toEqual({
    aggregator: {
      displayName: "aggregator",
      modelsByProtocol: { anthropic_messages: [flash] },
      multiplier: "1.0000",
      models: { [flash]: "DeepSeek" }
    }
  });
  expect(mine().map((k) => k.assignments)).toEqual([{}, {}]);
  const catalog = await demo
    .source(user, false, false)
    .catalog(new AbortController().signal);
  expect(catalog?.models).toEqual([flash]);
  expect(catalog?.desktopAliases).not.toHaveProperty(pro);
  const before = demo.records.value;
  for (const id of [pro, "gemini-3.1-flash-lite", "claude-haiku-4.5"])
    await expect(stream(key, id)).rejects.toThrow(/无法使用/);
  await expect(stream(key, flash, "direct")).rejects.toThrow(/无法使用/);
  expect(demo.records.value).toBe(before);
  expect(() =>
    demo.consumer(user, "/keys", { name: "extra", assignments: { DeepSeek: "direct" } })
  ).toThrow();
  expect(() =>
    demo.consumer(user, "/consumption/grants/" + user, {
      channels: ["direct"],
      revision: 0
    })
  ).toThrow();
  demo.consumer(user, "/keys/" + key.keyId + "/revoke", {
    revision: mine().find((k) => k.keyId === key.keyId)!.revision
  });
  expect(mine().map((k) => k.keyId)).toEqual([other.keyId]);
  assign("");
  expect(demo.choicesFor(user)).toEqual({});
  expect(() => issue()).toThrow();
  expect(mine()[0].assignments).toEqual({});
  await expect(stream(other, flash)).rejects.toThrow(/无法使用/);
  demo.restore(JSON.parse(JSON.stringify(demo.snapshot())));
  expect(demo.groups.groupFor(user)).toBeUndefined();
  demo.reset();
  expect(demo.groups.groupFor(user)?.id).toBe("default");
});
it("keeps dispatched calls on the old target and requires explicit selection of the new channel", async () => {
  const { demo, issue, stream, mine, group, user } = setup();
  const key = issue();
  const old = group.groupFor(user)!;
  const plan = () =>
    group.reviewGroup({
      ...old,
      recommended: true,
      channels: {
        ...Object.fromEntries(
          Object.entries(old.channels).filter(([id]) => id !== "direct")
        ),
        aggregator: {
          scope: "selected",
          multiplier: "1.0000",
          models: [...old.channels.aggregator.models, flash, pro]
        }
      }
    });
  const stale = plan();
  issue();
  expect(() => stale.commit()).toThrow();
  const count = demo.records.value.length;
  const admission: { messageId?: string } = {};
  const call = stream(key, flash, "direct", admission);
  await vi.waitFor(() => expect(admission.messageId).toBeTruthy());
  const review = plan();
  expect(review.impact.keys).toBe(4);
  expect(review.changes).toHaveLength(4);
  review.commit();
  await call;
  expect(
    mine().find((k) => k.keyId === key.keyId)?.assignments.DeepSeek
  ).toBeUndefined();
  demo.consumer(user, "/keys/" + key.keyId + "/configure", {
    name: key.name,
    revision: mine().find((k) => k.keyId === key.keyId)!.revision,
    assignments: { DeepSeek: "aggregator" }
  });
  await stream(key, flash, "aggregator");
  expect(demo.records.value).toHaveLength(count + 2);
  expect(
    demo.records.value.slice(0, 2).map((c) => [c.consumptionKeyId, c.actualApiProvider])
  ).toEqual([
    [key.keyId, "aggregator"],
    [key.keyId, "direct"]
  ]);
});
it("keeps recommendation separate from membership and supports suspension and restoration", () => {
  const { demo, group, user, issue, mine } = setup();
  group.addMember("extra", "新成员");
  expect(group.groupFor("extra")).toBeUndefined();
  expect(demo.choicesFor("extra")).toEqual({});
  const key = issue();
  const active = group.groupFor(user)!;
  const off = group
    .reviewGroup({ ...active, enabled: false, recommended: false })
    .commit();
  expect(group.groupFor(user)?.id).toBe(active.id);
  expect(demo.choicesFor(user)).toEqual({});
  expect(() => group.assign("extra", off.id, group.version, demo.data.value)).toThrow();
  group.reviewGroup({ ...off, enabled: true, recommended: true }).commit();
  expect(mine()[0]).toMatchObject({
    ...key,
    expired: false,
    spend: { activeCalls: 0, available: true }
  });
  expect(group.groupFor("extra")).toBeUndefined();
});
it("permits suspending unchanged stale routes but rejects new or restored broken pairings", () => {
  const { demo, group, user } = setup();
  const active = group.groupFor(user)!;
  const dir = demo.data.value.directory;
  demo.define(
    "apiProviders",
    "direct",
    { ...dir.apiProviders.direct, modelMapping: { [flash]: "flash" } },
    dir.revision
  );
  expect(demo.choicesFor(user).direct.models).not.toHaveProperty(pro);
  const off = group
    .reviewGroup({ ...active, enabled: false, recommended: false })
    .commit();
  expect(() =>
    group.reviewGroup({ ...off, enabled: true, recommended: false })
  ).toThrow();
  expect(() =>
    group.reviewGroup({
      ...off,
      channels: {
        direct: { scope: "selected", multiplier: "1.0000", models: ["other"] }
      },
      recommended: false
    })
  ).toThrow();
  expect(
    group
      .reviewGroup({
        ...off,
        channels: {
          direct: { scope: "selected", multiplier: "1.0000", models: [flash] }
        },
        enabled: true,
        recommended: false
      })
      .commit().enabled
  ).toBe(true);
});
it("at 32 credentials permits renaming and revoking, without allowing a 33rd", () => {
  const { demo, issue, mine, user } = setup();
  const first = issue();
  for (let i = 1; i < 32; i++) issue();
  expect(() => issue()).toThrow();
  demo.consumer(user, "/keys/" + first.keyId + "/configure", {
    revision: 1,
    name: "new"
  });
  expect(mine()[0].name).toBe("new");
  demo.consumer(user, "/keys/" + first.keyId + "/revoke", { revision: 2 });
  expect(mine()).toHaveLength(31);
});
