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
  await router.push("/chat");
  expect(router.currentRoute.value.path).toBe("/runtime/workers");
  await router.push("/?view=credits");
  const host = document.createElement("div");
  document.body.append(host);
  const app = createApp(App).use(createPinia()).use(router).use(ElementPlus);
  try {
    app.mount(host);
    await vi.waitFor(() => expect(host.querySelector("nav")).not.toBeNull());
    expect(host.querySelector('nav a[href="/chat"]')).toBeNull();
    expect(fetcher.mock.calls.some(([url]) => String(url).includes("/v1/chat"))).toBe(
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
