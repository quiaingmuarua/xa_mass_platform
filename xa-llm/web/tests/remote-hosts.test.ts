import { beforeEach, expect, it, vi } from "vitest";
import { createApp, nextTick } from "vue";
import RemoteManagement from "@/llm/resources/RemoteManagement.vue";
import {
  describe as readHost,
  remoteOperation,
  type RemoteView
} from "@/llm/supply/remote";
import { supplyRequest, SupplyFailure } from "@/llm/supply/managed";

vi.mock("@/llm/supply/managed", async (original) => ({
  ...(await original<Record<string, unknown>>()),
  supplyRequest: vi.fn()
}));

const api = vi.mocked(supplyRequest);
const target = {
  workerId: crypto.randomUUID(),
  hostKey: "example",
  providerUserId: "supplier"
};
const signal = new AbortController().signal;
const sample: RemoteView = {
  schemaVersion: 1,
  hostKey: "example",
  bootId: crypto.randomUUID(),
  revision: 4,
  observedAt: "2026-12-22T08:00:00Z",
  providers: {},
  apiProviders: {}
};
const route = { authentication: "bearer", modelMapping: { flash: "vendor/flash" } };
const instance = {
  apiProvider: "configured",
  models: ["flash"],
  maxParallel: 2,
  credentialConfigured: true,
  enabled: true,
  state: "enabled",
  connected: 2,
  active: 0
};
const managerApp = () => createApp(RemoteManagement, { base: "" });
beforeEach(() => api.mockReset());
it.each([
  [false, "当前部署未开启远程管理"],
  [true, "尚未发现 Manager Worker"],
  [403, "需要平台管理员账号"],
  [18023, "当前入口不允许此请求"],
  [503, "请检查连接后刷新"]
] as const)(
  "explains Host management state %s without sending an operation",
  async (state, hint) => {
    if (typeof state === "boolean")
      api.mockResolvedValueOnce({
        enabled: state,
        truncated: false,
        unreadable: 0,
        managers: [],
        scheduling: {}
      });
    else
      api.mockRejectedValueOnce(
        state === 18023 ? new SupplyFailure("18023", 403) : new SupplyFailure("", state)
      );
    const root = document.createElement("div");
    const app = managerApp();
    try {
      app.mount(root);
      await vi.waitFor(() => expect(root.textContent).toContain(hint));
      expect(api).toHaveBeenCalledTimes(1);
    } finally {
      app.unmount();
    }
  }
);
it("reloads both edit fields after a conflict without restoring models removed in another tab", async () => {
  const disabled = { ...instance, enabled: false, state: "disabled", connected: 0 };
  const view = {
    ...sample,
    apiProviders: {
      configured: {
        ...route,
        modelMapping: { flash: "vendor/flash", pro: "vendor/pro" }
      }
    },
    providers: { one: { ...disabled, models: ["flash", "pro"] } }
  };
  api
    .mockResolvedValueOnce({
      enabled: true,
      truncated: false,
      unreadable: 0,
      scheduling: {},
      managers: [target]
    })
    .mockResolvedValueOnce(view)
    .mockRejectedValueOnce(new SupplyFailure("revision_conflict"))
    .mockRejectedValueOnce(new SupplyFailure("unconfirmed"))
    .mockResolvedValueOnce({ ...view, revision: 5, providers: { one: disabled } })
    .mockResolvedValueOnce({ ...sample, revision: 5, providers: { one: disabled } })
    .mockImplementationOnce(async (_base, _signal, _path, body) => ({
      ...view,
      revision: 6,
      lastOperationId: body?.operationId,
      providers: { one: { ...disabled, maxParallel: 3 } }
    }));
  const root = document.createElement("div");
  document.body.append(root);
  const app = managerApp();
  const click = async (selector: string, label: string) => {
    const button = [...document.querySelectorAll<HTMLButtonElement>(selector)].find(
      (b) => b.textContent?.includes(label) && !b.disabled
    );
    expect(button, label).toBeDefined();
    button!.click();
    await nextTick();
  };
  const input = (selector: string) =>
    document.querySelector<HTMLInputElement>(".remote-form input" + selector)!;
  const setCapacity = () => {
    const field = input('[type="number"]');
    field.value = "3";
    field.dispatchEvent(new Event("input"));
  };
  try {
    app.mount(root);
    await vi.waitFor(() => expect(root.querySelector(".headline")).toBeTruthy());
    await click(".headline", target.hostKey);
    await vi.waitFor(() => expect(root.querySelector(".inst")).toBeTruthy());
    await click(".inst button", "编辑");
    await vi.waitFor(() => expect(input('[value="pro"]').checked).toBe(true));
    setCapacity();
    await click(".el-drawer button", "保存修改");
    await vi.waitFor(() =>
      expect(
        document.querySelector(".remote-form [role=alert]")?.textContent
      ).toContain("已被修改")
    );
    await click(".el-drawer button", "重新读取");
    await vi.waitFor(() =>
      expect(
        document.querySelector(".remote-form [role=alert]")?.textContent
      ).toContain("结果未知")
    );
    expect(input('[type="number"]').disabled).toBe(true);
    expect(document.querySelector(".el-drawer")?.textContent).not.toContain("保存修改");
    await click(".el-drawer button", "重新读取");
    await vi.waitFor(() =>
      expect(document.querySelector(".remote-form .stats")?.textContent).toMatch(
        /修订\s*5/
      )
    );
    expect(input('[value="pro"]').checked).toBe(false);
    expect(input('[type="number"]').value).toBe("2");
    expect(api).toHaveBeenCalledTimes(5);
    setCapacity();
    await click(".el-drawer button", "更新状态");
    await vi.waitFor(() => expect(input('[type="number"]').disabled).toBe(false));
    expect(input('[type="number"]').value).toBe("3");
    await click(".el-drawer button", "保存修改");
    expect(api.mock.calls[6][3]).toMatchObject({
      expectedRevision: 5,
      operation: "CONFIGURE",
      models: ["flash"],
      maxParallel: 3
    });
  } finally {
    app.unmount();
    root.remove();
  }
});
it("keeps paging within the same Host revision and rejects missing mappings", async () => {
  api
    .mockResolvedValueOnce({ ...sample, apiProviders: { configured: route }, next: 1 })
    .mockResolvedValueOnce({ ...sample, providers: { one: instance } });
  const result = await readHost("", signal, target);
  expect(result.providers.one.connected).toBe(2);
  expect(api.mock.calls[1][3]).toEqual({
    ...target,
    operation: "DESCRIBE",
    offset: 1,
    expectedRevision: 4,
    bootId: sample.bootId
  });
  api
    .mockResolvedValueOnce({ ...sample, next: 1 })
    .mockResolvedValueOnce({ ...sample, revision: 5 });
  await expect(readHost("", signal, target)).rejects.toMatchObject({
    code: "revision_conflict"
  });
  api.mockResolvedValueOnce({ ...sample, providers: { one: instance } });
  await expect(readHost("", signal, target)).rejects.toMatchObject({
    code: "unconfirmed"
  });
});
it("never retries an ambiguous write or accepts a receipt for another operation", async () => {
  api.mockResolvedValueOnce({
    ...sample,
    revision: 5,
    lastOperationId: crypto.randomUUID(),
    providers: { one: instance }
  });
  await expect(
    remoteOperation("", signal, target, sample, "one", "DISABLE")
  ).rejects.toMatchObject({ code: "unconfirmed" });
  expect(api).toHaveBeenCalledTimes(1);
  expect(api.mock.calls[0][3]).toEqual({
    ...target,
    operation: "DISABLE",
    expectedRevision: 4,
    bootId: sample.bootId,
    operationId: expect.any(String),
    providerId: "one"
  });
});
it("rejects unrecognized fields and mismatched Host identities", async () => {
  for (const invalid of [
    { hostKey: "other" },
    { endpoint: "private" },
    { apiProviders: { configured: { ...route, apiKey: "private" } } }
  ]) {
    api.mockResolvedValueOnce({ ...sample, ...invalid });
    await expect(readHost("", signal, target)).rejects.toThrow();
  }
});
