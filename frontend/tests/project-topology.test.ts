import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { createApp, h, nextTick, type App } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import axios, { type AxiosInstance } from "axios";
import ProjectTopologyView from "@/views/ProjectTopologyView.vue";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { consoleIdentity } from "@/console-identity";
import { developmentAccessKey } from "@/development-users";

let app: App | undefined;

beforeEach(() => {
  consoleIdentity.logout();
});

afterEach(() => {
  app?.unmount();
  app = undefined;
  consoleIdentity.logout();
  document.body.replaceChildren();
  vi.restoreAllMocks();
});

async function flush() {
  await nextTick();
  await nextTick();
  await nextTick();
}

async function mountProjects(mode: "mock" | "api" = "mock") {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: "/runtime/projects", component: ProjectTopologyView },
      { path: "/runtime/workers", component: { render: () => null } },
      { path: "/runtime/tasks", component: { render: () => null } },
      { path: "/messages", component: { render: () => null } },
      { path: "/batch-checks", component: { render: () => null } },
      { path: "/", component: { render: () => null } }
    ]
  });
  await router.push("/runtime/projects");
  await router.isReady();
  const host = document.createElement("div");
  document.body.append(host);
  app = createApp({ render: () => h(RouterView) })
    .use(router)
    .provide(runtimeViewerConfigKey, { mode, apiBaseUrl: "/api" });
  app.mount(host);
  await flush();
  return { router, host };
}

it("renders declared Projects with ownership filters, operator grants, and group policy drawer links in mock mode", async () => {
  await consoleIdentity.login(developmentAccessKey("1000"));
  const { host } = await mountProjects("mock");

  expect(host.textContent).toContain("Project 配置与资源拓扑");
  expect(host.textContent).toContain("Scenario 托管 (message-campaigns)");
  expect(host.textContent).toContain("pool-validation");
  expect(host.textContent).toContain("全池 Group (allPoolGroups)");
  expect(host.textContent).toContain("batch-check-target");
  expect(host.textContent).toContain("无 Pool 定向调度");
  expect(host.textContent).toContain("未开启无 Pool 定向调度");

  const groupLink = [...host.querySelectorAll<HTMLAnchorElement>("a.pt-group-chip")][0];
  expect(groupLink).toBeDefined();
  expect(groupLink!.getAttribute("href")).toContain(
    "/runtime/workers?view=groups&bindings="
  );

  const scenarioBtn = [
    ...host.querySelectorAll<HTMLButtonElement>(".pt-segment button")
  ].find((btn) => btn.textContent?.includes("Scenario 托管"))!;
  scenarioBtn.click();
  await nextTick();
  expect(host.textContent).toContain("Scenario 托管");
  expect(host.textContent).not.toContain("pool-validation");

  const platformBtn = [
    ...host.querySelectorAll<HTMLButtonElement>(".pt-segment button")
  ].find((btn) => btn.textContent?.includes("平台配置"))!;
  platformBtn.click();
  await nextTick();
  expect(host.textContent).toContain("pool-validation");
});

it("retains the last Project topology snapshot when a manual refresh fails", async () => {
  let fail = false;
  const get = vi.fn(async () => {
    if (fail) throw new Error("directory unavailable");
    return {
      data: {
        workerGroupIds: ["staging-java-workers"],
        projects: [
          {
            projectId: "staging-rpc",
            workerGroupIds: ["staging-java-workers"],
            poolBindings: [
              {
                poolName: "staging-batch-target",
                allPoolGroups: false,
                workerGroupIds: ["staging-java-workers"]
              }
            ],
            targetedBindings: [],
            exclusiveInputOwner: null
          }
        ],
        readAt: "2026-12-07T10:00:00Z"
      }
    };
  });
  vi.spyOn(axios, "create").mockReturnValue({ get } as unknown as AxiosInstance);

  const { host } = await mountProjects("api");
  expect(host.textContent).toContain("staging-rpc");
  expect(host.textContent).toContain("staging-batch-target");
  expect(host.textContent).toContain("staging-java-workers");

  fail = true;
  const refreshBtn = [...host.querySelectorAll("button")].find((btn) =>
    btn.textContent?.includes("刷新拓扑")
  )!;
  refreshBtn.click();
  await flush();

  expect(host.textContent).toContain("Project 目录读取失败");
  expect(host.textContent).toContain("staging-rpc");
});
