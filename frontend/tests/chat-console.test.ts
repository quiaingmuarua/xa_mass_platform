import { createApp } from "vue";
import { createPinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import ElementPlus from "element-plus";
import { expect, it, vi } from "vitest";
import App from "@/App.vue";
import { consoleIdentity } from "@/console-identity";
import { consoleRoutes } from "@/router";
import { installConsoleAccess } from "@/router/access";
import { devKey } from "./identity-fixture";
import { siteRoutes, destination } from "@/llm/router";
import { createConsoleIdentity } from "@/console-identity";
import { ApiUserDirectorySource } from "@/user-directory-source";

it("keeps the HTTP Chat entry out of the standalone Mock Console", async () => {
  vi.stubEnv("VITE_RUNTIME_DATA_SOURCE", "mock");
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  await consoleIdentity.login(devKey("1000"));
  const router = createRouter({
    history: createMemoryHistory(),
    routes: consoleRoutes
  });
  installConsoleAccess(router);
  expect(router.resolve("/chat").name).toBe("not-found");
  expect(router.resolve("/llm/usage").name).toBe("not-found");
  await router.push("/?view=credits");
  const host = document.createElement("div");
  document.body.append(host);
  const app = createApp(App).use(createPinia()).use(router).use(ElementPlus);
  try {
    app.mount(host);
    await vi.waitFor(() => expect(host.querySelector("nav")).not.toBeNull());
    expect(host.querySelector('nav a[href="/llm/"]')).toBeNull();
    expect(host.querySelector('[data-testid="source-badge"]')?.textContent).toContain(
      "模拟数据"
    );
    expect(fetcher.mock.calls.some(([url]) => String(url).includes("/v1/llm"))).toBe(
      false
    );
  } finally {
    app.unmount();
    host.remove();
    consoleIdentity.logout();
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  }
});

it("normalizes old Gateway entries inside the independent site and protects return URLs", async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: siteRoutes,
    strict: true
  });
  await router.push("/chat");
  expect(router.currentRoute.value.path).toBe("/llm/playground");
  await router.push("/llm?view=guide&model=vendor%2Fmodel");
  expect(router.currentRoute.value.path).toBe("/llm/guide");
  expect(router.currentRoute.value.query.model).toBe("vendor/model");
  await router.push("/llm?view=usage");
  expect(router.currentRoute.value.name).toBe("usage");
  expect(destination("https://example.org/llm/")).toBe("/llm/");
  expect(destination("//example.org")).toBe("/llm/");
  expect(destination("/llm/login")).toBe("/llm/");
});

it.each(["llm-member", "llm-admin"])(
  "hands %s off after /me without reading any directory",
  async (id) => {
    const fetcher = vi.fn().mockResolvedValue(
      Response.json({
        userId: "alice",
        displayName: "Alice",
        role: {
          id,
          label: "LLM",
          permissions: ["chat.use"],
          taskScope: "own",
          projectScope: "assigned",
          home: "/llm/"
        },
        projectIds: ["chat"],
        workerProvider: false
      })
    );
    vi.stubGlobal("fetch", fetcher);
    const identity = createConsoleIdentity(undefined, [], new ApiUserDirectorySource());
    try {
      await identity.login(devKey("alice"));
      expect(identity.current.value?.role).toBe(id);
      expect(fetcher.mock.calls.map(([url]) => url)).toEqual(["/api/v1/me"]);
    } finally {
      identity.logout();
      vi.unstubAllGlobals();
    }
  }
);
