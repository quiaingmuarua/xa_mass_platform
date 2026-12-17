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
import { installRoles } from "@/access-policy";
import { developmentRoles } from "@/development-users";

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
  await router.push("/llm?view=scheduling");
  expect(router.currentRoute.value.path).toBe("/runtime/workers");
  await router.push("/?view=credits");
  const host = document.createElement("div");
  document.body.append(host);
  const app = createApp(App).use(createPinia()).use(router).use(ElementPlus);
  try {
    app.mount(host);
    await vi.waitFor(() => expect(host.querySelector("nav")).not.toBeNull());
    expect(host.querySelector('nav a[href="/llm"]')).toBeNull();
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

it("keeps the legacy Chat link and mounts one XA LLM application", async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: consoleRoutes
  });
  await router.push("/chat");
  expect(router.currentRoute.value.fullPath).toBe("/llm?view=chat");
  expect(router.currentRoute.value.meta).toMatchObject({
    title: "XA LLM",
    permission: "chat.use"
  });
  await router.push("/llm");
  expect(router.currentRoute.value.name).toBe("llm");
  expect(router.resolve("/llm/extra").name).toBe("not-found");
});

it("switches layouts in one login, preserving the Playground draft and clearing it on logout", async () => {
  vi.stubEnv("VITE_RUNTIME_DATA_SOURCE", "mock");
  vi.stubEnv("MODE", "llm-preview");
  const host = document.createElement("div");
  const app = createApp(App);
  const router = createRouter({
    history: createMemoryHistory(),
    routes: consoleRoutes
  });
  installConsoleAccess(router);
  await consoleIdentity.login(devKey("1000"));
  installRoles(
    developmentRoles.map((role) => ({
      ...role,
      permissions: [...role.permissions, "chat.use"]
    }))
  );
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  try {
    await router.push("/llm?view=chat");
    app.use(createPinia()).use(router).use(ElementPlus).mount(host);
    await vi.waitFor(() => expect(host.querySelector("textarea")).not.toBeNull());
    expect(host.querySelector(".runtime-shell")).toBeNull();
    expect(host.querySelectorAll(".gateway-side nav a")).toHaveLength(7);
    const draft = host.querySelector("textarea")!;
    draft.value = "draft";
    draft.dispatchEvent(new Event("input"));
    await router.push("/runtime/projects");
    await vi.waitFor(() => expect(host.querySelector(".runtime-shell")).not.toBeNull());
    expect(host.querySelector(".gateway")).toBeNull();
    await router.push("/chat");
    await vi.waitFor(() => expect(host.querySelector("textarea")?.value).toBe("draft"));
    host.querySelector<HTMLButtonElement>('[aria-label="退出登录"]')!.click();
    await vi.waitFor(() => expect(host.querySelector(".gateway")).toBeNull());
    expect(consoleIdentity.current.value).toBeNull();
    expect(fetcher).not.toHaveBeenCalled();
  } finally {
    app.unmount();
    consoleIdentity.logout();
    installRoles(developmentRoles);
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  }
});
