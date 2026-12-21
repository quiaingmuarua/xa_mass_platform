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
it("keeps account grants distinct from grouped routes and exposes only eligible models", () => {
  const demo = createDemo();
  demo.saveGroups("1000", 0, ["default"]);
  const path = "/consumption/grants/1000";
  const prior = demo.consumer("1000", path) as { channels: string[]; revision: number };
  demo.consumer("1000", path, {
    revision: prior.revision,
    channels: [...prior.channels, "anthropic-direct"]
  });
  expect(demo.choicesFor("1000").aggregator.models["deepseek-pro"]).toBeUndefined();
  demo.saveGroups("1000", 2, ["coding"]);
  const available = demo.choicesFor("1000");
  expect(Object.keys(available).sort()).toEqual(["anthropic-direct", "opencode-go"]);
  expect(available["opencode-go"].models["glm-5.3-coding"]).toBe("Zhipu");
  demo.setEnabled("glm-5.3-coding", false);
  expect(
    demo.choicesFor("1000")["opencode-go"].models["glm-5.3-coding"]
  ).toBeUndefined();
  expect(
    demo.choicesFor("guide").aggregator.models["claude-haiku-4.5"]
  ).toBeUndefined();
});
