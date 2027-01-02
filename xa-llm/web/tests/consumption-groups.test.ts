import { describe, it, expect, vi } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import { decide } from "@/llm/consumption/access";
import { historySchema } from "@/llm/usage/history";
import {
  groupIssued,
  groupKey,
  priceRange,
  type ConsumptionGroup
} from "@/llm/consumption/keys";
import { directorySchema } from "@/llm/supply/definitions";
import type {
  GroupEdit,
  GroupSettings,
  GroupReview,
  GroupDirectory
} from "@/llm/consumption/groups";
import { sumPoints } from "@/llm/shared/pricing";

const path = "/consumption/groups",
  flash = "deepseek-flash",
  qwen = "qwen3-1.7b";
function fixture() {
  const demo = createDemo({ fixedGroups: true });
  const send = createPreviewTransport(demo);
  const signal = new AbortController().signal;
  const as =
    (userId: string, role: string) => (route: string, body?: Record<string, unknown>) =>
      send("", signal, route, body, { userId, role });
  const consumer = as("alice", "member"),
    admin = as("1000", "admin");
  const policy = async () => (await admin(path)) as GroupDirectory;
  const access = async () =>
    (await consumer("/consumption")) as {
      authorization: string;
      groups: ConsumptionGroup[];
      revision: number;
    };
  const keys = async () => groupKey.array().parse(await consumer("/keys"));
  const use = async (id: string, name = id, fields = {}) => {
    const groupIdentity = demo.keyGroups.find((g) => g.id === id)!.groupIdentity;
    return groupIssued.parse(
      await consumer("/keys", {
        authorization: (await access()).authorization,
        groupIdentity,
        name,
        ...fields
      })
    ).key;
  };
  const plan = async (change: GroupEdit) => {
    const { revision, definitionRevision } = await policy();
    const request = { revision, definitionRevision, change };
    const review = (await admin(path + "/review", request)) as GroupReview;
    return {
      review,
      commit: () => admin(path, { ...request, confirmation: review.confirmation })
    };
  };
  const save = async (change: GroupEdit) => {
    const p = await plan(change);
    await p.commit();
    return p.review;
  };
  async function edit(id: string, change: (g: GroupSettings) => void) {
    const saved = (await policy()).groups.find((g) => g.id === id)!;
    const {
      name,
      revision,
      description,
      enabled,
      routes,
      userConcurrency,
      chargeCredits,
      multiplier
    } = saved;
    const draft = {
      id,
      name,
      revision,
      description,
      enabled,
      routes,
      userConcurrency,
      chargeCredits,
      multiplier
    };
    change(draft);
    return save({ action: "save", draft });
  }
  const run = (
    key: Awaited<ReturnType<typeof use>>,
    model = flash,
    entry = "native",
    outcome = "complete",
    channel = key.assignments.DeepSeek
  ) =>
    consumer("/consumption/simulate", {
      groupIdentity: key.groupIdentity,
      keyId: key.keyId,
      model,
      entry,
      outcome,
      channel,
      requestId: crypto.randomUUID()
    });
  const history = async () =>
    historySchema.parse(await consumer("/usage/history?scope=me")).rows;
  return {
    demo,
    consumer,
    admin,
    access,
    use,
    keys,
    policy,
    edit,
    plan,
    save,
    run,
    history
  };
}

describe("fixed consumption group through the workspace boundary", () => {
  it("uses the real protocol/model pair and a single inherited route per maker", async () => {
    const f = fixture();
    expect(
      directorySchema.parse(await f.admin("/supply/definitions")).apiProviders.video
        .protocols?.seedance
    ).toBeDefined();
    const a = await f.use("direct"),
      b = await f.use("value");
    const { groups } = await f.access();
    const both = groups.filter(
      (g) => g.groupIdentity === a.groupIdentity || g.groupIdentity === b.groupIdentity
    );
    expect(priceRange(both, flash)).toBe("入 0.1–0.15 · 出 0.4–0.6");
    const catalog = {
      models: [flash],
      playgroundModels: [flash],
      defaultModel: flash,
      consumptionEnabled: true,
      modelProviders: {
        [flash]: Object.keys(a.assignments).find((maker) =>
          both.some((g) => g.channels[a.assignments[maker]]?.models[flash] === maker)
        )!
      }
    };
    const resolve = (
      protocol: "anthropic_messages" | "openai_responses",
      group?: string,
      keyId?: string
    ) => decide(catalog, { model: flash, protocol, group, keyId }, [a, b], {}, both);
    expect(resolve("anthropic_messages").state).toBe("choose-key");
    expect(resolve("openai_responses").selected?.key).toEqual(a);
    expect(resolve("openai_responses", b.groupIdentity, a.keyId).state).toBe(
      "unavailable"
    );
    await expect(f.run(b, flash, "responses")).rejects.toThrow();
    await f.run(a, flash, "responses");
    await f.run(a, qwen, "native", "complete", "local-qwen");
    await f.run(b);
    await f.run(a, "gpt-example", "responses", "complete", "openai-demo");
    const lines = await f.history();
    expect(lines.map((l) => l.call.outcome)).toEqual([
      "timeout",
      "completed",
      "completed",
      "completed"
    ]);
    expect(lines.map((l) => l.call.actualApiProvider)).toEqual([
      undefined,
      "aggregator",
      "local-qwen",
      "direct"
    ]);
    expect(lines.map((l) => l.debitStatus)).toEqual([
      "not_completed",
      "charged",
      "free",
      "charged"
    ]);
    expect(lines[3].debitedPoints).toBe("0.001566");
    expect(lines[1].debitedPoints).toBe("0.0010184");
    expect(
      sumPoints([
        f.demo.meter.balance("alice").availablePoints,
        lines[3].debitedPoints!,
        lines[1].debitedPoints!
      ])
    ).toBe("100");
    expect(await f.admin("/usage/history?scope=me")).toMatchObject({ rows: [] });
  });
  it("refuses rebinding even through raw operations, preserves limits and spend on secret rotation", async () => {
    const f = fixture(),
      a = await f.use("direct", "office", { dailyLimitPoints: "1", maxConcurrency: 1 });
    const route = "/keys/" + a.keyId;
    for (const action of ["configure", "reset", "move", "enabled", "restore"])
      await expect(
        f.consumer(route + "/" + action, {
          revision: a.revision,
          groupIdentity: f.demo.keyGroups[1].groupIdentity
        })
      ).rejects.toThrow();
    await expect(
      f.consumer(route + "/configure", {
        revision: a.revision,
        assignments: { DeepSeek: "aggregator" }
      })
    ).rejects.toThrow();
    await expect(
      f.admin(route + "/configure", { revision: a.revision, name: "other" })
    ).rejects.toThrow();
    await expect(f.consumer(path)).rejects.toThrow();
    await f.run(a);
    await f.consumer(route + "/reset", { revision: 1 });
    expect((await f.keys())[0]).toMatchObject({
      groupIdentity: a.groupIdentity,
      keyId: a.keyId,
      dailyLimitPoints: "1",
      maxConcurrency: 1,
      secretRevision: 2,
      spend: { totalPoints: "0.001566" }
    });
    const snapshot = JSON.stringify(f.demo.snapshot());
    expect(snapshot).not.toContain("xllm_");
    f.demo.restore(JSON.parse(snapshot));
    expect((await f.keys())[0].groupIdentity).toBe(a.groupIdentity);
    expect((await f.history())[0].debitedPoints).toBe("0.001566");
  });
});
describe("authorization and accounting boundaries", () => {
  it("requires an exact reviewed grant, then confirms one maker once per user and group", async () => {
    const f = fixture(),
      a = await f.use("direct"),
      a2 = await f.use("direct", "spare"),
      b = await f.use("value");
    const groupIdentity = a.groupIdentity;
    const invalid = await f.plan({
      action: "member",
      user: "alice",
      groups: [groupIdentity]
    });
    const { revision, definitionRevision } = await f.policy();
    await expect(
      f.admin(path, {
        revision,
        definitionRevision,
        change: { action: "member", user: "alice", groups: [] },
        confirmation: invalid.review.confirmation
      })
    ).rejects.toThrow();
    const review = await f.edit("direct", (g) => {
      g.routes.DeepSeek.channel = "aggregator";
    });
    await expect(invalid.commit()).rejects.toThrow();
    expect(review.confirmations).toBe(2); // Alice and the seeded guide each hold keys.
    const pending = await f.access();
    expect(pending.groups[0].pending[0].affected).toBe(2);
    await expect(f.run(a)).rejects.toThrow();
    await f.run(a, qwen, "native", "complete", "local-qwen");
    await f.run(b);
    await f.edit("direct", (g) => {
      g.multiplier = "1.2";
    });
    const confirm = (revision: number) =>
      f.consumer("/consumption/confirm", {
        maker: "DeepSeek",
        groupIdentity,
        revision
      });
    await expect(confirm(pending.revision)).rejects.toThrow();
    await confirm((await f.access()).revision);
    for (const id of [a.keyId, a2.keyId]) {
      const k = (await f.keys()).find((k) => k.keyId === id)!;
      expect(k.assignments.DeepSeek).toBe("aggregator");
      expect(k.assignments.Anthropic).toBeUndefined();
      expect(k.revision).toBe(1);
    }
    await expect(f.run(a)).rejects.toThrow(); // stale expected channel
    await expect(
      f.run(a, flash, "responses", "complete", "aggregator")
    ).rejects.toThrow();
    await f.run(a, flash, "native", "complete", "aggregator");
    expect((await f.history())[0]).toMatchObject({
      multiplier: "1.2",
      call: { actualApiProvider: "aggregator" }
    });
  });
  it("does not revive siblings, paused or expired keys when membership returns", async () => {
    const f = fixture(),
      a = await f.use("direct"),
      b = await f.use("direct", "spare"),
      c = await f.use("value");
    await f.consumer("/keys/" + b.keyId + "/enabled", { revision: 1, enabled: false });
    const membership = (groups: string[]) =>
      f.save({ action: "member", user: "alice", groups });
    await membership([c.groupIdentity]);
    await expect(f.run(a)).rejects.toThrow();
    await f.run(c);
    expect((await f.keys()).find((k) => k.keyId === a.keyId)?.groupState).toBe(
      "removed"
    );
    await membership([a.groupIdentity, c.groupIdentity]);
    const held = (await f.keys()).filter((k) => k.groupState === "restore");
    expect(held).toHaveLength(2);
    const restore = async (k: typeof a) =>
      f.consumer("/keys/" + k.keyId + "/restore", {
        revision: k.revision,
        authorization: (await f.access()).authorization
      });
    await restore(held.find((k) => k.keyId === a.keyId)!);
    await f.run(a);
    expect((await f.keys()).find((k) => k.keyId === b.keyId)?.groupState).toBe(
      "restore"
    );
    await restore(held.find((k) => k.keyId === b.keyId)!);
    await expect(f.run(b)).rejects.toThrow();
    await f.edit("direct", (g) => {
      g.enabled = false;
    });
    await expect(f.run(a)).rejects.toThrow();
    await f.edit("direct", (g) => {
      g.enabled = true;
    });
    await f.run(a);
  });
  it("shares concurrency by member and group and settles the admission snapshot after removal", async () => {
    const f = fixture();
    await f.edit("direct", (g) => {
      g.userConcurrency = 1;
    });
    const a = await f.use("direct"),
      a2 = await f.use("direct", "spare"),
      b = await f.use("value");
    vi.useFakeTimers();
    try {
      const first = f.run(a, flash, "responses");
      await vi.advanceTimersByTimeAsync(0);
      expect(f.demo.meter.active("alice", a.groupIdentity)).toBe(1);
      await expect(
        f.run(a2, qwen, "native", "complete", "local-qwen")
      ).rejects.toMatchObject({ code: "group_concurrency_limit" });
      const other = f.run(b);
      await vi.advanceTimersByTimeAsync(0);
      expect(f.demo.meter.active("alice", b.groupIdentity)).toBe(1);
      await f.edit("direct", (g) => {
        g.name = "高倍率";
        g.multiplier = "3";
      });
      await f.save({ action: "member", user: "alice", groups: [b.groupIdentity] });
      await vi.advanceTimersByTimeAsync(180);
      await Promise.all([first, other]);
      expect(f.demo.meter.active("alice", a.groupIdentity)).toBe(0);
      expect(f.demo.meter.balance("alice").pendingPoints).toBe("0");
      const lines = await f.history();
      expect(lines.find((l) => l.groupIdentity === a.groupIdentity)).toMatchObject({
        multiplier: "1",
        groupName: "官方直连组",
        debitedPoints: "0.001566"
      });
      expect(
        lines.find((l) => l.groupIdentity === b.groupIdentity)?.debitedPoints
      ).toBe("0.0010184");
    } finally {
      vi.useRealTimers();
    }
  });
  it("keeps explicit zero even with a large multiplier and never charges failures, incomplete metering or statistics-only groups", async () => {
    const f = fixture(),
      k = await f.use("direct");
    for (const outcome of ["rejected", "timeout", "disconnect", "unmetered"])
      await f.run(k, flash, "native", outcome);
    await f.edit("direct", (g) => {
      g.chargeCredits = false;
    });
    await f.run(k);
    await f.save({
      action: "price",
      model: flash,
      channel: "direct",
      rates: { input: "0", output: "0", cacheRead: "0", cacheWrite: "0" }
    });
    await f.edit("direct", (g) => {
      g.chargeCredits = true;
      g.multiplier = "100";
    });
    await f.run(k);
    const lines = await f.history();
    expect(lines.map((l) => l.debitStatus)).toEqual([
      "free",
      "observation_only",
      "unbillable",
      "not_completed",
      "not_completed",
      "not_completed"
    ]);
    expect(lines[1].consumptionPoints).toBe("0.001566");
    expect(f.demo.meter.balance("alice").availablePoints).toBe("100");
    expect((await f.keys())[0].spend?.totalPoints).toBe("0");
  });
});

describe("lifetime and recovery", () => {
  it("does not copy memberships or resurrect a revoked identity on a same-name rebuild", async () => {
    const f = fixture();
    const draft: GroupSettings = {
      id: "team",
      name: "Team",
      description: "",
      revision: 0,
      enabled: true,
      chargeCredits: true,
      userConcurrency: 1,
      multiplier: "2",
      routes: {
        DeepSeek: {
          scope: "selected",
          models: [flash],
          channel: "direct",
          videoEnabled: false
        }
      }
    };
    const save = () => f.save({ action: "save", draft });
    await save();
    const identity = f.demo.keyGroups.at(-1)!.groupIdentity;
    await expect(f.use("team")).rejects.toThrow();
    await f.save({ action: "members", identity, users: ["alice"] });
    const k = await f.use("team");
    await expect(f.run(k, "deepseek-pro")).rejects.toThrow();
    await f.run(k);
    await expect(f.save({ action: "delete", identity })).rejects.toMatchObject({
      code: "group_bound"
    });
    await f.save({ action: "members", identity, users: [] });
    await expect(f.save({ action: "delete", identity })).rejects.toMatchObject({
      code: "group_bound"
    });
    const url = "/keys/" + k.keyId;
    await f.consumer(url + "/revoke", { revision: 2 });
    await f.save({ action: "delete", identity });
    await save();
    const next = f.demo.keyGroups.at(-1)!.groupIdentity;
    expect(next).not.toBe(identity);
    await f.save({ action: "members", identity: next, users: ["alice"] });
    await expect(
      f.consumer(url + "/restore", {
        revision: 3,
        authorization: (await f.access()).authorization
      })
    ).rejects.toThrow();
    expect(await f.keys()).toHaveLength(0);
    expect((await f.history())[0]).toMatchObject({
      groupIdentity: identity,
      debitedPoints: "0.003132"
    });
  });
  it("counts paused and expired keys, rejects duplicate creation and protects paid amounts without blocking free work", async () => {
    const f = fixture();
    const before = await f.access();
    const a = await f.use("direct", "ttl", {
      expiresAt: new Date(Date.now() + 86400000).toISOString()
    });
    await expect(
      f.consumer("/keys", {
        name: a.name,
        groupIdentity: a.groupIdentity,
        authorization: before.authorization
      })
    ).rejects.toThrow();
    const b = await f.use("direct", "quota", { totalLimitPoints: "0" });
    await expect(f.run(b)).rejects.toMatchObject({ code: "key_total_limit_reached" });
    await f.run(b, qwen, "native", "complete", "local-qwen");
    await f.consumer("/keys/" + b.keyId + "/enabled", { enabled: false, revision: 1 });
    for (let i = 2; i < 32; i++) await f.use("value", "personal-" + i);
    vi.useFakeTimers();
    try {
      vi.advanceTimersByTime(86400001);
      expect((await f.keys()).find((k) => k.keyId === a.keyId)?.expired).toBe(true);
      await expect(f.run(a)).rejects.toThrow();
      await expect(f.use("direct", "extra")).rejects.toMatchObject({
        code: "key_limit"
      });
    } finally {
      vi.useRealTimers();
    }
    expect((await f.history()).map((row) => row.debitStatus)).toEqual(["free"]);
  });
  it("deduplicates simulated client commands and never exposes another customer's evidence to an agent", async () => {
    const f = fixture(),
      k = await f.use("direct");
    const request = {
      requestId: crypto.randomUUID(),
      entry: "native",
      outcome: "complete",
      model: flash,
      keyId: k.keyId,
      groupIdentity: k.groupIdentity,
      channel: "direct"
    };
    const send = () => f.consumer("/consumption/simulate", request);
    const initial = send();
    await expect(send()).rejects.toThrow();
    await initial;
    const api = createPreviewTransport(f.demo),
      agent = (path: string) =>
        api("", new AbortController().signal, path, undefined, {
          userId: "east",
          role: "agent"
        });
    const history = await agent("/customers/history?user=alice");
    expect(history).toMatchObject({
      rows: [
        {
          debitedPoints: "0.001566",
          consumptionPoints: "0.001566",
          debitStatus: "charged"
        }
      ]
    });
    expect(JSON.stringify(history)).not.toContain(k.keyId);
    await expect(agent("/customers/history?user=first")).rejects.toMatchObject({
      status: 404
    });
    await expect(agent("/keys")).rejects.toMatchObject({ status: 403 });
    await expect(f.consumer("/usage/history?scope=global")).rejects.toThrow();
    expect(await f.history()).toHaveLength(1);
  });
});

it("persists only accepted videos and settles once on the original Key, independently of text", async () => {
  const f = fixture(),
    key = await f.use("media");
  const who = { userId: "alice", role: "member" };
  const body = {
    model: "doubao-seedance-2-0-fast-260128",
    resolution: "480p",
    ratio: "16:9",
    duration: 4,
    content: [{ type: "text", text: "do-not-save-prompt" }]
  };
  const call = (path: string, body?: Record<string, unknown>, demo = f.demo) =>
    createPreviewTransport(demo)(
      "",
      new AbortController().signal,
      "/usage/videos" + path,
      body,
      who,
      key.keyId
    );
  const quote = (await call("/quote", body)) as {
    version: string;
    reservedPoints: string;
  };
  expect(quote.reservedPoints).toBe("1.502015");
  const req = { ...body, version: quote.version, requestId: crypto.randomUUID() };
  expect(await call("")).toMatchObject({ total: 0 });
  expect(f.demo.meter.balance("alice").availablePoints).toBe("100");
  await expect(call("/submit", { ...req, version: "stale" })).rejects.toMatchObject({
    status: 409
  });
  const first = (await call("/submit", req)) as { id: string };
  expect(await call("/submit", req)).toEqual(first);
  await expect(
    call("/submit", { ...req, content: [{ type: "text", text: "different" }] })
  ).rejects.toMatchObject({ status: 409 });
  const id = "/" + first.id;
  expect(await call("")).toMatchObject({ total: 1, items: [{ status: "queued" }] });
  expect(f.demo.meter.balance("alice")).toMatchObject({
    heldPoints: "1.502015",
    availablePoints: "98.497985",
    settledPoints: "100"
  });
  expect((await f.keys())[0].spend?.reservedPoints).toBe("1.502015");
  expect(f.demo.meter.active("alice", key.groupIdentity)).toBe(0);
  const saved = JSON.stringify(f.demo.snapshot());
  expect(saved).not.toContain("do-not-save-prompt");
  const demo = createDemo({ fixedGroups: true });
  demo.restore(JSON.parse(saved));
  const now = Date.now();
  vi.useFakeTimers();
  try {
    vi.setSystemTime(now + 2600);
    expect(await call(id, undefined, demo)).toMatchObject({ status: "running" });
    await expect(call(id + "/cancel", {}, demo)).rejects.toMatchObject({ status: 409 });
    vi.setSystemTime(now + 6500);
    for (let i = 0; i < 2; i++) {
      expect(await call(id, undefined, demo)).toMatchObject({
        status: "succeeded",
        totalTokens: 40000,
        billing: "settled",
        receipt: { debitedPoints: "1.48" }
      });
      expect(demo.meter.balance("alice")).toMatchObject({
        heldPoints: "0",
        availablePoints: "98.52"
      });
      expect(demo.meter.spend(key.keyId).totalPoints).toBe("1.48");
    }
    expect(await call("/summary", undefined, demo)).toMatchObject({
      count: 1,
      debitedPoints: "1.48"
    });
    for (const scenario of ["cancelled", "expired", "failed"]) {
      const item = (await call(
        "/submit",
        { ...req, requestId: crypto.randomUUID(), scenario },
        demo
      )) as { id: string };
      if (scenario === "cancelled") await call("/" + item.id + "/cancel", {}, demo);
      vi.setSystemTime(Date.now() + 6500);
      expect(await call("/" + item.id, undefined, demo)).toMatchObject({
        status: scenario,
        billing: "released"
      });
      expect(demo.meter.balance("alice").availablePoints).toBe("98.52");
    }
    expect(demo.records.value).toHaveLength(0);
  } finally {
    vi.useRealTimers();
  }
});
it("does not require a second approval when rolling back an unconfirmed route; prices have independent revisions", async () => {
  const f = fixture(),
    a = await f.use("direct");
  const getPrice = async () => (await f.access()).groups[0].prices[flash].revision;
  const rev = await getPrice();
  await f.edit("direct", (g) => {
    g.routes.DeepSeek.channel = "aggregator";
  });
  const rollback = await f.edit("direct", (g) => {
    g.routes.DeepSeek.channel = "direct";
  });
  expect(rollback.confirmations).toEqual(0);
  expect((await f.access()).groups[0].pending).toHaveLength(0);
  expect(await getPrice()).toBe(rev);
  await f.save({
    action: "price",
    channel: "direct",
    model: flash,
    rates: { input: "1000000", output: "2", cacheRead: "0.1", cacheWrite: "0.2" }
  });
  expect(await getPrice()).toBe(rev + 1);
  await expect(f.run(a)).rejects.toMatchObject({ code: "preview_low_balance" });
  await f.run(a, qwen, "native", "complete", "local-qwen");
  expect(f.demo.meter.balance("alice").availablePoints).toEqual("100");
});
