import { createApp, nextTick } from "vue";
import { afterEach, expect, it, vi } from "vitest";
import LoginMethods from "@/LoginMethods.vue";
import {
  activeProviders,
  currentLogin,
  loginHeaders,
  logoutBrowser,
  refreshProviders,
  setSessionAccessKey,
  type BrowserSession
} from "@/access-session";
import { devKey } from "./identity-fixture";

const session: BrowserSession = {
  userId: "1001",
  provider: "github",
  instance: "a".repeat(43),
  csrf: "b".repeat(43),
  expiresAt: 1000
};

afterEach(() => {
  setSessionAccessKey(null);
  activeProviders.value = [];
  vi.unstubAllGlobals();
});

it.each([session, devKey("1001")])(
  "keeps the logout-all dialog open when the original login is refused (%#)",
  async (login) => {
    activeProviders.value = ["github"];
    setSessionAccessKey(login);
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce(
        Response.json({ hasAccessKey: typeof login === "string", identities: [] })
      )
      .mockResolvedValueOnce(new Response(null, { status: 401 }));
    vi.stubGlobal("fetch", fetcher);
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const host = document.createElement("div");
    const app = createApp(LoginMethods, { userId: "1001" });
    app.mount(host);
    try {
      const panel = document.querySelector<HTMLDialogElement>(".login-methods")!;
      panel.showModal = vi.fn();
      panel.close = vi.fn();
      host.querySelector("button")!.click();
      await vi.waitFor(() => expect(panel.querySelector("footer button")).toBeTruthy());
      panel.querySelector<HTMLButtonElement>("footer button")!.click();
      await vi.waitFor(() =>
        expect(panel.querySelector('[role="alert"]')?.textContent).toContain(
          "未能确认已退出所有浏览器"
        )
      );
      expect(panel.textContent).not.toContain("原平台密钥登录仍可使用");
      expect(panel.close).not.toHaveBeenCalled();
      expect(fetcher).toHaveBeenCalledTimes(2);
      expect(fetcher).toHaveBeenLastCalledWith(
        "/api/v1/auth/logout-all",
        expect.objectContaining({ method: "POST", headers: loginHeaders(login) })
      );
      expect(currentLogin()).toBe(login);
    } finally {
      app.unmount();
    }
  }
);

it("accepts only a confirmed global revocation and lets a stale session exit locally", async () => {
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(new Response(null, { status: 401 }))
    .mockResolvedValueOnce(new Response(null, { status: 200 }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }));
  vi.stubGlobal("fetch", fetcher);
  setSessionAccessKey(session);
  await expect(logoutBrowser()).resolves.toBe(true);
  await expect(logoutBrowser(true)).rejects.toThrow();
  await expect(logoutBrowser(true)).resolves.toBe(true);
  const key = devKey("1001");
  setSessionAccessKey(key);
  await expect(logoutBrowser(true)).resolves.toBe(false);
  expect(currentLogin()).toBe(key);
  setSessionAccessKey(null);
  await expect(logoutBrowser(true)).rejects.toThrow();
  expect(fetcher).toHaveBeenCalledTimes(4);
});

it("distinguishes an unavailable provider list from disabled login and recovers on refresh", async () => {
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(new Response(null, { status: 503 }))
    .mockResolvedValueOnce(Response.json(["github"]))
    .mockResolvedValueOnce(Response.json([]));
  vi.stubGlobal("fetch", fetcher);
  const host = document.createElement("div");
  const app = createApp(LoginMethods);
  app.mount(host);
  try {
    await refreshProviders();
    await nextTick();
    expect(host.textContent).toContain("暂时无法读取外部登录方式");
    await refreshProviders();
    await nextTick();
    expect(host.textContent).toContain("使用 GitHub 登录");
    await refreshProviders();
    await nextTick();
    expect(host.textContent).toBe("");
    expect(
      fetcher.mock.calls.every(
        ([url, options]) => url === "/api/v1/auth/providers" && !options.headers
      )
    ).toBe(true);
  } finally {
    app.unmount();
  }
});
