import { afterEach, expect, it } from "vitest";
import { createMemoryHistory, createRouter } from "vue-router";
import { createApp, nextTick, type App } from "vue";
import { ElAlert, ElButton, ElTable, ElTableColumn } from "element-plus";
import PointAccount from "@/credits/PointAccount.vue";
import { pointsSource } from "@/credits/points";
import { consoleIdentity } from "@/console-identity";
import { consoleMockKey, createConsoleMock } from "@/console-mock";
import { MockUserDirectorySource } from "@/user-directory-source";
import { ADMIN, devKey } from "./identity-fixture";

let app: App | undefined;
afterEach(() => {
  app?.unmount();
  consoleIdentity.logout();
  document.body.replaceChildren();
});
async function flush() {
  for (let i = 0; i < 10; i++) {
    await Promise.resolve();
    await nextTick();
  }
}
async function mount(userId = "1000", reconciling = false) {
  const mock = createConsoleMock(new MockUserDirectorySource());
  await consoleIdentity.login(devKey(userId));
  const host = document.createElement("div");
  document.body.append(host);
  app = createApp(PointAccount, { userId: "1001" });
  app.use(
    createRouter({
      history: createMemoryHistory(),
      routes: [{ path: "/", component: PointAccount }]
    })
  );
  app
    .provide(pointsSource, async (caller, id, path, input) => {
      if (reconciling && !path) {
        return {
          currency: "POINTS",
          availablePoints: null,
          settledPoints: "12.50",
          pendingPoints: "0",
          reservedPoints: "0",
          reconciling: true
        };
      }
      return mock.points(caller, id, path, input);
    })
    .provide(consoleMockKey, mock);
  for (const component of [ElAlert, ElButton, ElTable, ElTableColumn])
    app.use(component);
  app.mount(host);
  await flush();
  return { mock, host };
}
it("preserves the original 积分 request after a response loss, including double click", async () => {
  const { mock, host } = await mount();
  const [amount, reason] = host.querySelectorAll("input");
  amount!.value = "1.000001";
  reason!.value = "grant";
  for (const i of [amount, reason])
    i!.dispatchEvent(new Event("input", { bubbles: true }));
  host
    .querySelector("form")!
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await flush();
  mock.credits.dropNextResponse(ADMIN);
  const button = (label: string) =>
    [...host.querySelectorAll("button")].find((b) => b.textContent?.trim() === label)!;
  const confirm = button("确认调整");
  confirm.click();
  confirm.click();
  await flush();
  expect(host.textContent).toContain("结果待核对");
  button("查询原结果").click();
  await flush();
  expect(host.textContent).toContain("调整已入账");
  expect(await mock.credits.account(ADMIN, "1001")).toMatchObject({
    balance: 1000001,
    latestSequence: 1
  });
});
it("keeps receipts visible without offering a second adjustment against an uncertain balance", async () => {
  const { host } = await mount("1000", true);
  expect(host.textContent).toContain("调整和付费调用已暂停");
  expect(host.textContent).toContain("人工调整记录");
  expect(host.textContent).not.toContain("12.50");
  expect(host.querySelector("form")).toBeNull();
});
it("operator sees the shared balance with no adjustment form", async () => {
  const { mock, host } = await mount("1001");
  await mock.credits.adjust(ADMIN, "1001", {
    requestId: crypto.randomUUID(),
    delta: 100,
    reason: "test"
  });
  host.querySelector("button")!.click();
  await flush();
  expect(host.textContent).toContain("0.000100");
  expect(host.querySelector("form")).toBeNull();
});
