import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { createApp, h, nextTick, type App } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import axios, { type AxiosInstance } from "axios";
import ProjectTopologyView from "@/views/ProjectTopologyView.vue";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { consoleIdentity } from "@/console-identity";
import { developmentAccessKey } from "@/development-users";
import { resetMockProjects } from "@/runtime-viewer/mock-projects";
import { createProjectSource } from "@/task-management/projects";
import { MockUserDirectorySource } from "@/user-directory-source";
import { ADMIN } from "./identity-fixture";

let app: App | undefined;

beforeEach(() => {
  consoleIdentity.logout();
  resetMockProjects();
});

afterEach(() => {
  app?.unmount();
  app = undefined;
  consoleIdentity.logout();
  resetMockProjects();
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

it("renders declared Projects with ownership filters, operator grants, edit availability, and group policy drawer links in mock mode", async () => {
  await consoleIdentity.login(developmentAccessKey("1000"));
  const { host } = await mountProjects("mock");

  expect(host.textContent).toContain("Project 配置与资源拓扑");
  expect(host.textContent).toContain("Scenario 托管 (message-campaigns)");
  expect(host.textContent).toContain("pool-validation");
  expect(host.textContent).toContain("全池 Group (allPoolGroups)");
  expect(host.textContent).toContain("batch-check-target");
  expect(host.textContent).toContain("无 Pool 定向调度");
  expect(host.textContent).toContain("未开启无 Pool 定向调度");

  // Editable control-plane projects expose Edit and Delete buttons; Scenario-owned projects stay read-only.
  expect(host.querySelector('[data-testid="create-project-btn"]')).not.toBeNull();
  expect(
    host.querySelector('[data-testid="edit-project-pool-validation"]')
  ).not.toBeNull();
  expect(
    host.querySelector('[data-testid="delete-project-pool-validation"]')
  ).not.toBeNull();
  expect(host.querySelector('[data-testid="edit-project-batch-checks"]')).toBeNull();
  expect(host.querySelector('[data-testid="delete-project-batch-checks"]')).toBeNull();
  expect(host.querySelector('[data-testid="edit-project-messages"]')).toBeNull();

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

it("allows admin to create and edit Projects in mock mode via ProjectEditorDrawer", async () => {
  await consoleIdentity.login(developmentAccessKey("1000"));
  const { host } = await mountProjects("mock");

  // 1. Open Create drawer and submit a new Project using default allPoolGroups binding
  const createBtn = host.querySelector<HTMLButtonElement>(
    '[data-testid="create-project-btn"]'
  )!;
  createBtn.click();
  await flush();

  const idInput = document.body.querySelector<HTMLInputElement>(
    '[data-testid="project-id-input"]'
  )!;
  expect(idInput).not.toBeNull();
  idInput.value = "ops-explorer";
  idInput.dispatchEvent(new Event("input", { bubbles: true }));
  await flush();

  const submitBtn = document.body.querySelector<HTMLButtonElement>(
    '[data-testid="project-editor-submit"]'
  )!;
  expect(submitBtn.disabled).toBe(false);
  submitBtn.click();
  await flush();

  expect(host.textContent).toContain("ops-explorer");
  expect(host.textContent).toContain('Project "ops-explorer" 已创建并持久化');
  expect(
    host.querySelector('[data-testid="edit-project-ops-explorer"]')
  ).not.toBeNull();

  // Cross-view Mock propagation: Task workbench / User management ProjectSource sees the new Project immediately
  const crossViewSource = createProjectSource(
    "/api",
    "mock",
    ADMIN,
    new MockUserDirectorySource()
  );
  expect(
    (await crossViewSource.list()).some((p) => p.projectId === "ops-explorer")
  ).toBe(true);

  // 2. Open Edit drawer for the newly created Project and submit update
  host
    .querySelector<HTMLButtonElement>('[data-testid="edit-project-ops-explorer"]')!
    .click();
  await flush();
  expect(document.body.textContent).toContain("编辑 Project · ops-explorer");
  expect(document.body.textContent).toContain(
    "不会关闭或改写已运行中的 Task 或 RPC 通道"
  );

  document.body
    .querySelector<HTMLButtonElement>('[data-testid="project-editor-submit"]')!
    .click();
  await flush();

  expect(host.textContent).toContain('Project "ops-explorer" 绑定已更新');

  // 3. Delete the created Project after typing its exact ID
  host
    .querySelector<HTMLButtonElement>('[data-testid="delete-project-ops-explorer"]')!
    .click();
  await flush();
  const promptInput = document.querySelector<HTMLInputElement>(
    ".el-message-box input"
  )!;
  promptInput.value = "ops-explorer";
  promptInput.dispatchEvent(new Event("input", { bubbles: true }));
  await flush();
  document
    .querySelector<HTMLButtonElement>(".el-message-box__btns button:last-child")!
    .click();
  await vi.waitFor(() =>
    expect(host.querySelector('[data-testid="project-card-ops-explorer"]')).toBeNull()
  );
  expect(
    (await crossViewSource.list()).some((p) => p.projectId === "ops-explorer")
  ).toBe(false);
});

it("shows read-only banner when server control-plane.sqlite is disabled and retains snapshot on refresh failure", async () => {
  await consoleIdentity.login(developmentAccessKey("1000"));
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
            exclusiveInputOwner: null,
            source: "config",
            editable: false
          }
        ],
        availablePools: [
          { poolName: "staging-batch-target", workerGroupIds: ["staging-java-workers"] }
        ],
        groupTargetedCapabilities: [
          { workerGroupId: "staging-java-workers", functions: ["workerId"] }
        ],
        projectDirectoryWritable: false,
        readAt: "2026-12-07T10:00:00Z"
      }
    };
  });
  vi.spyOn(axios, "create").mockReturnValue({ get } as unknown as AxiosInstance);

  const { host } = await mountProjects("api");
  expect(host.textContent).toContain("staging-rpc");
  expect(host.textContent).toContain("staging-batch-target");
  expect(host.textContent).toContain("staging-java-workers");
  expect(host.textContent).toContain("未启用 control-plane.sqlite");
  expect(
    host.querySelector<HTMLButtonElement>('[data-testid="create-project-btn"]')!
      .disabled
  ).toBe(true);
  expect(host.querySelector('[data-testid="edit-project-staging-rpc"]')).toBeNull();

  fail = true;
  const refreshBtn = [...host.querySelectorAll("button")].find((btn) =>
    btn.textContent?.includes("刷新拓扑")
  )!;
  refreshBtn.click();
  await flush();

  expect(host.textContent).toContain("Project 目录读取失败");
  expect(host.textContent).toContain("staging-rpc");
});
