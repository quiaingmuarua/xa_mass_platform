import { afterEach, describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { createApp } from "vue";
import { RouterView } from "vue-router";
import { installRoles, consoleHome, canUseConsole } from "@/access-policy";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { router } from "@/llm/router";
import { llmIdentity } from "@/llm/identity";
import { previewAccount, previewKeys } from "@/llm/preview";
import { demoDirectory } from "@/demo-directory";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import { chatSessionKey, createChatSession } from "@/llm/chat/session";
import {
  apiTransportKey,
  customerCsv,
  workspaceRequest,
  type WorkspaceTransport
} from "@/llm/shared/api";
import {
  overviewSchema,
  rosterSchema,
  detailsSchema,
  exportSchema
} from "@/llm/usage/customers";
import { agentDirectory } from "@/llm/shared/agents";
import "@/llm/LlmWorkspace.vue";
import "@/llm/usage/Customers.vue";

const demo = () => createPreviewTransport(createDemo({ strict: true }));
const agent = { userId: "east", role: "agent" };
const admin = { userId: "1000", role: "admin" };
let leave: (() => void) | undefined;
afterEach(() => {
  leave?.();
  leave = undefined;
  llmIdentity.logout();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});
async function agentApp(transport: WorkspaceTransport) {
  const { user, role } = await previewAccount(previewKeys.agent);
  installRoles([role]);
  llmIdentity.current.value = user;
  const host = document.createElement("div");
  const catalog = vi.fn();
  const session = createChatSession({ catalog, stream: vi.fn() });
  await router.push("/llm/providers?tab=hosts");
  const app = createApp(RouterView).use(router).use(createPinia());
  app.provide(chatSessionKey, session);
  app.provide(runtimeViewerConfigKey, { mode: "api", apiBaseUrl: "/api" });
  app.provide(apiTransportKey, transport);
  app.mount(host);
  leave = () => {
    app.unmount();
    session.dispose();
  };
  return { host, catalog, user };
}

describe("customer workspace", () => {
  it("opens the only permitted route without consulting the model catalog or runtime", async () => {
    const request = vi.fn(demo());
    const { host, catalog, user } = await agentApp(request);
    await vi.waitFor(() =>
      expect(host.querySelector(".overview-figures")).not.toBeNull()
    );
    expect(consoleHome(user)).toBe("/llm/customers");
    expect(canUseConsole(user, "chat.use")).toBe(false);
    expect(canUseConsole(user, "console.view")).toBe(false);
    expect(router.currentRoute.value.path).toBe("/llm/customers");
    expect(
      [...host.querySelectorAll(".gateway-side nav a")].map((e) =>
        e.textContent?.trim()
      )
    ).toEqual(["客户概览", "客户列表", "消费明细"]);
    expect(catalog).not.toHaveBeenCalled();
    await router.push("/llm/customers?tab=list&agentId=west");
    await vi.waitFor(() => expect(host.textContent).toContain("团队成员"));
    expect(router.currentRoute.value.query.agentId).toBeUndefined();
    expect(host.textContent).not.toContain("代理商管理");
    await router.push("/llm/customers?tab=history");
    await vi.waitFor(() => expect(host.textContent).toContain("选择一位客户"));
    await vi.waitFor(() => expect(host.textContent).toContain("团队成员"));
    expect(request.mock.calls.at(-1)?.[2]).toContain("view=directory");
    expect(
      request.mock.calls.some(([, , p]) => p.startsWith("/customers/history"))
    ).toBe(false);
    await router.push("/llm/customers?tab=history&user=alice");
    await vi.waitFor(() => expect(host.textContent).toContain("逐次消费"));
    expect(host.textContent).not.toContain("Worker");
    expect(host.textContent).not.toContain("标准价值");
    expect(
      request.mock.calls.every(
        ([, , p]) =>
          p === "/enrollments/availability" ||
          (p.startsWith("/customers") && !p.includes("agentId"))
      )
    ).toBe(true);
    expect(catalog).not.toHaveBeenCalled();
  });

  it("discards a late overview after a filter change or leaving the session", async () => {
    let resolve!: (v: unknown) => void;
    const slow = new Promise((r) => {
      resolve = r;
    });
    const source = demo(),
      signals: AbortSignal[] = [];
    const { host } = await agentApp((base, signal, path, body) => {
      if (path === "/enrollments/availability")
        return source(base, signal, path, body, agent);
      signals.push(signal);
      return signals.length === 1 ? slow : source(base, signal, path, body, agent);
    });
    await vi.waitFor(() => expect(signals).toHaveLength(1));
    await router.push("/llm/customers?tab=list&period=30d");
    await vi.waitFor(() => expect(host.textContent).toContain("位客户"));
    expect(signals[0].aborted).toBe(true);
    resolve({ unexpected: "old secret" });
    await Promise.resolve();
    expect(host.querySelector("[role=alert]")).toBeNull();
    const input = host.querySelector<HTMLInputElement>('input[type="search"]')!;
    input.value = "another";
    input.dispatchEvent(new Event("input"));
    await vi.waitFor(() => expect(host.querySelector(".customers tbody")).toBeNull());
    expect(host.textContent).not.toContain("团队成员");
    leave?.();
    leave = undefined;
    expect(signals.every((s) => s.aborted)).toBe(true);
    expect(host.textContent).toBe("");
  });

  it("keeps customer responses narrow, including zero calls and unknown prices", async () => {
    const transport = demo(),
      signal = new AbortController().signal;
    const get = (suffix: string) => transport("", signal, suffix, undefined, agent);
    const overview = overviewSchema.parse(await get("/customers/statistics"));
    expect(overview.customers).toBe(1);
    expect(overview.totals.legacy).toBeGreaterThan(0);
    expect(overview.totals.consumptionPoints).toBeUndefined();
    const result = rosterSchema(false).parse(await get("/customers"));
    expect(result.rows.map((r) => r.userId)).toEqual(["alice"]);
    expect(
      rosterSchema(false).safeParse({
        ...result,
        rows: [{ ...result.rows[0], agentId: "east" }]
      }).success
    ).toBe(false);
    await expect(get("/customers/history")).rejects.toMatchObject({
      code: "customer_required"
    });
    const details = detailsSchema.parse(await get("/customers/history?user=alice"));
    expect(details.rows.length).toBeGreaterThan(0);
    for (const field of [
      "valuePoints",
      "groupName",
      "keyId",
      "channel",
      "workerId",
      "messageId",
      "agentId",
      "multiplier"
    ])
      expect(
        detailsSchema.safeParse({
          ...details,
          rows: [{ ...details.rows[0], [field]: "private" }]
        }).success
      ).toBe(false);
    const csv = exportSchema.parse(
      await get("/customers/export?snapshot=preview-customers")
    );
    expect(csv.rows).toBe(1);
    for (const path of [
      "/agents",
      "/usage/statistics",
      "/catalog",
      "/keys",
      "/customers?agentId=other"
    ])
      await expect(get(path)).rejects.toThrow();
  });

  it("lets only a platform admin create and deactivate an agent, never dropping its roster", async () => {
    const request = demo(),
      signal = new AbortController().signal;
    const body = { userId: "west", displayName: "West" };
    const send = (p: string, b?: Record<string, unknown>) =>
      request("", signal, p, b, admin);
    const owner = { userId: "owner", role: "member-issuer" };
    await expect(request("", signal, "/agents", body, owner)).rejects.toThrow();
    await expect(send("/agents", body)).rejects.toThrow();
    const input = { ...body, role: "agent", projectIds: ["chat"] };
    await expect(demoDirectory().save(owner, input)).rejects.toThrow();
    await demoDirectory().save(admin, input);
    const accessKey = await demoDirectory().issueKey(admin, "west");
    expect((await previewAccount(accessKey)).role.permissions).toEqual([
      "chat.customers.view",
      "customers.create"
    ]);
    await send("/members", { userId: "bobb", displayName: "Bob", agentId: "west" });
    await expect(send("/agents?period=month")).rejects.toThrow();
    const directory = agentDirectory.parse(await send("/agents"));
    expect(await send("/agents/statistics?period=month")).toHaveProperty("west");
    expect(directory.find((a) => a.userId === "west")?.customers).toBe(1);
    const customers = rosterSchema(true).parse(await send("/customers?agentId=west"));
    expect(customers.rows).toMatchObject([
      { userId: "bobb", grouped: false, usage: { requests: 0 } }
    ]);
    await demoDirectory().setEnabled(admin, "west", false);
    await expect(previewAccount(accessKey)).rejects.toThrow();
    await expect(
      send("/members", { userId: "boba", displayName: "Bob", agentId: "west" })
    ).rejects.toThrow();
    const active = await demoDirectory().issueKey(admin, "west");
    expect(active).not.toBe(accessKey);
    await expect(previewAccount(accessKey)).rejects.toThrow();
    expect((await previewAccount(active)).user.userId).toBe("west");
    expect(rosterSchema(true).parse(await send("/customers?agentId=west")).total).toBe(
      1
    );
  });

  it("does not publish incomplete CSV bodies, including a final truncated quoted field", async () => {
    const bytes = (s: string) => new TextEncoder().encode("\uFEFF" + s);
    expect(
      customerCsv(bytes('id,name\r\n"a","one\r\ntwo ""ok"""\r\n'), 1, false).rows
    ).toBe(1);
    for (const s of ["id,name\r\n", "id,name\r\nabc,def", 'id,name\r\n"abc","def\r\n'])
      expect(() => customerCsv(bytes(s), 1, false)).toThrow("导出内容不完整");
    const get = () =>
      workspaceRequest(
        "/api/v1/llm",
        new AbortController().signal,
        "/customers/export?snapshot=old",
        undefined,
        { ...agent, accessKey: previewKeys.agent }
      );
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        new Response(bytes("id,name\r\na,b\r\n"), {
          headers: {
            "Content-Type": "text/csv",
            "X-XA-Export-Rows": "2",
            "X-XA-Usage-Gap": "false"
          }
        })
      )
    );
    await expect(get()).rejects.toThrow("导出内容不完整");
  });
});
