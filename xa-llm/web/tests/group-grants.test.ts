import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { demoKey } from "@/llm/preview/key";
import GroupGrants from "@/llm/preview/GroupGrants.vue";
import { issued } from "@/llm/consumption/keys";

it("previews a reduced scope, requires confirmation, and preserves another user's grants", async () => {
  const demo = createDemo();
  const host = document.createElement("div");
  const app = createApp(GroupGrants).provide(demoKey, demo);
  const requests = vi.spyOn(globalThis, "fetch");
  app.mount(host);
  try {
    const click = (name: string) =>
      [...host.querySelectorAll("button")]
        .find((b) => b.textContent?.includes(name))!
        .click();
    click("新消费者");
    await nextTick();
    const old = demo.grantsFor("first");
    const self = demo.grantsFor("1000");
    const toggle = host.querySelector<HTMLInputElement>('input[value="aggregate"]')!;
    toggle.checked = false;
    toggle.dispatchEvent(new Event("change"));
    await nextTick();
    expect(host.querySelector(".removed")?.textContent).toContain("DeepSeek");
    expect(host.querySelectorAll(".removed")).toHaveLength(1);
    expect(host.querySelector(".kept")?.textContent).toContain("保留");
    click("保存授权");
    await vi.waitFor(() => expect(host.textContent).toContain("确认保存"));
    expect(demo.grantsFor("first")).toEqual(old);
    click("确认保存");
    await nextTick();
    expect(demo.grantsFor("first").groups).not.toContain("aggregate");
    expect(demo.grantsFor("1000")).toEqual(self);
    expect(requests).not.toHaveBeenCalled();
  } finally {
    app.unmount();
    requests.mockRestore();
  }
});
it("retains shared maker routes, blocks new calls on revoked pairs and keeps issued assignments", async () => {
  const demo = createDemo();
  const user = "first";
  const key = issued.parse(
    demo.consumer(user, "/keys", {
      name: "test",
      assignments: { DeepSeek: "aggregator", Anthropic: "aggregator" }
    })
  ).key;
  demo.saveGroups(user, 0, ["default", "development"]);
  expect(() => demo.saveGroups(user, 0, ["aggregate"])).toThrow(
    expect.objectContaining({ code: "revision_conflict" })
  );
  demo.resetConsumer("guide");
  expect(demo.assignedGroups(user).map((g) => g.id)).toEqual([
    "default",
    "development"
  ]);
  const routes = demo.choicesFor(user);
  expect(routes.aggregator.models["claude-haiku-4.5"]).toBe("Anthropic");
  expect(routes.aggregator.models["deepseek-flash"]).toBeUndefined();
  expect(routes.direct.models["deepseek-flash"]).toBe("DeepSeek");
  expect(() =>
    demo.consumer(user, "/keys", {
      name: "no",
      assignments: { DeepSeek: "aggregator" }
    })
  ).toThrow();
  const before = demo.records.value;
  await expect(
    demo
      .source(user, false, false)
      .stream(
        "deepseek-flash",
        [],
        new AbortController().signal,
        {},
        vi.fn(),
        undefined,
        key.keyId
      )
  ).rejects.toThrow(/无法使用/);
  expect(demo.records.value).toBe(before);
  expect(demo.consumer(user, "/keys")).toEqual([key]);
  demo.saveGroups(user, 1, ["development"]);
  expect(demo.choicesFor(user)).not.toHaveProperty("aggregator");
  expect(demo.choicesFor(user).direct.models["deepseek-pro"]).toBe("DeepSeek");
  demo.saveGroups(user, 2, []);
  expect(demo.choicesFor(user)).toEqual({});
  demo.resetConsumer(user);
  expect(demo.assignedGroups(user)).toEqual([]);
  demo.reset();
  expect(demo.choicesFor(user)).toHaveProperty("aggregator");
});
it("preserves legacy direct grants until explicit removal and forbids new ones", () => {
  const demo = createDemo();
  const path = "/consumption/grants/guide";
  const prior = demo.consumer("guide", path) as {
    channels: string[];
    revision: number;
  };
  expect(() =>
    demo.consumer("guide", path, {
      revision: prior.revision,
      channels: [...prior.channels, "anthropic-direct"]
    })
  ).toThrow();
  demo.saveGroups("guide", 0, ["default"]);
  expect(demo.choicesFor("guide").aggregator.models["deepseek-pro"]).toBeUndefined();
  demo.saveGroups("guide", 1, ["coding"]);
  expect(Object.keys(demo.choicesFor("guide")).sort()).toEqual([
    "gateway",
    "opencode-go"
  ]);
  demo.saveGroups("guide", 2, ["coding"], []);
  expect(demo.choicesFor("guide")).not.toHaveProperty("gateway");
  expect(() => demo.saveGroups("guide", 3, ["coding"], ["gateway"])).toThrow();
  demo.saveGroups("1000", 0, ["coding"]);
  const available = demo.choicesFor("1000");
  expect(available["opencode-go"].models["glm-5.3-coding"]).toBe("Zhipu");
  demo.setEnabled("glm-5.3-coding", false);
  expect(
    demo.choicesFor("1000")["opencode-go"].models["glm-5.3-coding"]
  ).toBeUndefined();
  demo.saveGroups("guide", 3, ["default"]);
  expect(
    demo.choicesFor("guide").aggregator.models["claude-haiku-4.5"]
  ).toBeUndefined();
});

it("reviews an impact against the current grants and protects the destination of an existing key", async () => {
  const demo = createDemo();
  const group = demo.keyGroups.find((g) => g.id === "default")!;
  const key = issued.parse(
    demo.consumer("first", "/keys", {
      name: "Daily",
      assignments: { DeepSeek: "direct", Google: "aggregator" }
    })
  ).key;
  demo.saveGroups("first", 0, ["default"]);
  const change = () =>
    demo.groups.reviewGroup({
      ...group,
      recommended: true,
      assignments: { ...group.assignments, DeepSeek: "aggregator" }
    });
  const planned = change();
  expect(planned.impact).toMatchObject({ bound: 3, lost: 1, kept: 2, blockedKeys: 1 });
  expect(planned.changes).toEqual([
    { maker: "DeepSeek", from: "direct", to: "aggregator" }
  ]);
  expect(demo.choicesFor("first").direct).toBeDefined();
  demo.saveGroups("guide", 0, ["development"]);
  expect(() => planned.commit()).toThrow(
    expect.objectContaining({ code: "revision_conflict" })
  );
  const updated = change().commit();
  expect(updated.revision).toBe(2);
  expect(demo.consumer("first", "/keys")).toEqual([key]);
  expect(demo.choicesFor("first").direct).toBeUndefined();
  expect(demo.choicesFor("first").aggregator.models["deepseek-pro"]).toBe("DeepSeek");
  const before = demo.records.value;
  await expect(
    demo
      .source("first", false, false)
      .stream(
        "deepseek-pro",
        [],
        new AbortController().signal,
        {},
        vi.fn(),
        undefined,
        key.keyId
      )
  ).rejects.toThrow(/无法使用/);
  expect(demo.records.value).toBe(before);
  expect(() => change()).toThrow();
});

it("separates group creation, membership, default selection, suspension and restoration", () => {
  const demo = createDemo();
  demo.groups.addMember("newmember", "New member");
  const user = "newmember";
  const draft = {
    name: "New",
    description: "Team",
    id: "new",
    revision: 0,
    enabled: true,
    recommended: true,
    assignments: { DeepSeek: "direct" }
  };
  expect(() =>
    demo.groups.reviewGroup({ ...draft, assignments: { Anthropic: "direct" } })
  ).toThrow();
  const created = demo.groups.reviewGroup(draft).commit();
  expect(demo.assignedGroups(user)).toEqual([]);
  expect(demo.choicesFor(user)).toEqual({});
  expect(demo.groups.recommended.value).toBe("new");
  expect(demo.assignedGroups("first").some((g) => g.recommended)).toBe(false);
  demo.saveGroups(user, 0, [created.id]);
  expect(demo.assignedGroups(user)[0].recommended).toBe(true);
  const key = issued.parse(
    demo.consumer(user, "/keys", { name: "test", assignments: { DeepSeek: "direct" } })
  ).key;
  const off = demo.groups
    .reviewGroup({ ...created, enabled: false, recommended: false })
    .commit();
  expect(demo.groups.recommended.value).toBe("");
  expect(demo.assignedGroups(user)).toEqual([]);
  expect(demo.choicesFor(user)).toEqual({});
  expect(demo.grantsFor(user).groups).toEqual(["new"]);
  expect(() => demo.saveGroups("first", 0, ["new"])).toThrow();
  for (const channel of ["", "direct"]) {
    expect(() =>
      demo.groups.reviewGroup({
        ...off,
        recommended: false,
        assignments: { ...off.assignments, Anthropic: channel }
      })
    ).toThrow(/Anthropic/);
  }
  const resume = demo.groups.reviewGroup({ ...off, enabled: true, recommended: false });
  expect(resume.impact.restoredKeys).toBe(1);
  resume.commit();
  expect(demo.choicesFor(user).direct.models["deepseek-pro"]).toBe("DeepSeek");
  expect(demo.consumer(user, "/keys")).toEqual([key]);
  demo.reset();
  expect(demo.choicesFor(user)).toEqual({});
  expect(demo.keyGroups.some((g) => g.id === "new")).toBe(false);
});

it("lets an administrator suspend a stale mapping but requires repair before restoration", () => {
  const demo = createDemo();
  const group = demo.keyGroups.find((g) => g.id === "development")!;
  const directory = demo.data.value.directory;
  demo.define(
    "apiProviders",
    "direct",
    {
      ...directory.apiProviders.direct,
      modelMapping: { "claude-haiku-4.5": "other-model" }
    },
    directory.revision
  );
  const disabled = demo.groups
    .reviewGroup({ ...group, enabled: false, recommended: false })
    .commit();
  expect(() =>
    demo.groups.reviewGroup({ ...disabled, enabled: true, recommended: false })
  ).toThrow(/DeepSeek/);
  const fixed = demo.groups
    .reviewGroup({
      ...disabled,
      enabled: true,
      recommended: false,
      assignments: { ...disabled.assignments, DeepSeek: "aggregator" }
    })
    .commit();
  expect(fixed.enabled).toBe(true);
});
