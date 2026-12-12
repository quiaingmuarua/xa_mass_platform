// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createApp, h, ref } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import ElementPlus from "element-plus";
import ConsoleLayout from "@/layouts/ConsoleLayout.vue";
import { consoleIdentity } from "@/console-identity";
import { taskSessionKey, type TaskSession } from "@/task-workbench/session";
import { devKey } from "./identity-fixture";

const cleanups: (() => void)[] = [];

beforeEach(async () => {
  vi.stubEnv("VITE_RUNTIME_DATA_SOURCE", "api");
  await consoleIdentity.login(devKey("1000"));
});

afterEach(() => {
  while (cleanups.length) cleanups.pop()!();
  consoleIdentity.logout();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
  document.body.innerHTML = "";
});

async function mountLayout(projectIds: string[], initialPath = "/runtime/tasks") {
  const pinia = createPinia();
  setActivePinia(pinia);
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: "/", component: { render: () => h("div", "home") } },
      {
        path: "/runtime/tasks",
        meta: { section: "Runtime", title: "Tasks" },
        component: { render: () => h("div", "tasks") }
      },
      {
        path: "/messages",
        meta: { section: "Scenarios", title: "Messages" },
        component: { render: () => h("div", "messages") }
      },
      {
        path: "/batch-checks",
        meta: { section: "Scenarios", title: "Batch Checks" },
        component: { render: () => h("div", "batch-checks") }
      }
    ]
  });
  await router.push(initialPath);
  await router.isReady();
  const directory = {
    value: projectIds.map((projectId) => ({
      projectId,
      workerGroupIds: []
    })),
    loading: false,
    stale: false,
    readAt: Date.now()
  };
  const fakeSession = {
    directory,
    ensureDirectory: vi.fn(async () => {})
  } as unknown as TaskSession;
  const host = document.createElement("div");
  document.body.appendChild(host);
  const app = createApp({
    setup() {
      const dummy = ref(0);
      return () => (dummy.value >= 0 ? h(ConsoleLayout) : null);
    }
  });
  app.use(pinia);
  app.use(router);
  app.use(ElementPlus);
  app.provide(taskSessionKey, fakeSession);
  app.mount(host);
  cleanups.push(() => {
    app.unmount();
    host.remove();
  });
  return { host, fakeSession };
}

describe("ConsoleLayout scenario discovery", () => {
  it("skips probing /api/v1/sms/catalog when the Project directory omits sms", async () => {
    const requested: string[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        requested.push(url);
        if (url.includes("/messages/catalog")) {
          return new Response(
            JSON.stringify({
              projectId: "messages",
              version: "0.3.0-preview",
              countries: ["CN"],
              maxRecipientsPerImport: 100000,
              applications: [{ id: "demo", name: "Demo", templates: [] }]
            })
          );
        }
        return new Response("not found", { status: 404 });
      })
    );
    await mountLayout(["batch-checks", "messages", "performance-consumer"]);
    await vi.waitFor(() =>
      expect(requested.some((u) => u.includes("/messages/catalog"))).toBe(true)
    );
    expect(requested.some((u) => u.includes("/sms/catalog"))).toBe(false);
  });

  it("leaves a retired Project without a menu or a catalog request", async () => {
    const requests: string[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL) => {
        requests.push(String(input));
        return new Response("{}", { status: 404 });
      })
    );
    await mountLayout(["sms", "messages"]);
    await vi.waitFor(() =>
      expect(requests.some((u) => u.includes("/messages/catalog"))).toBe(true)
    );
    expect(requests.some((u) => u.includes("/sms/catalog"))).toBe(false);
    expect(document.querySelector('a[href="/sms"]')).toBeNull();
  });
});
