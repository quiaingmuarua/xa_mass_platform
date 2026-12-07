import { MockUserDirectorySource } from "@/user-directory-source";
import { consoleIdentity } from "@/console-identity";
import { ADMIN as CALLER, devKey } from "./identity-fixture";
import { createApp, nextTick } from "vue";
import { createPinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import {
  ElAlert,
  ElButton,
  ElDrawer,
  ElInput,
  ElOption,
  ElSelect,
  ElTable,
  ElTableColumn,
  ElTabs,
  ElTabPane,
  ElTag
} from "element-plus";
import { expect, it, vi } from "vitest";
import FiniteTaskPage from "@/task-workbench/FiniteTaskPage.vue";
import { createTaskSession, taskSessionKey } from "@/task-workbench/session";
import { createProjectSource } from "@/task-management/projects";
import {
  runtimeViewerConfigKey,
  runtimeViewerStoreKey,
  taskManagementStoreKey
} from "@/runtime-context";
import { createRuntimeViewerStore } from "@/stores/runtime-viewer";
import { createRuntimeViewerDataSource } from "@/runtime-viewer/data-source";
import { createTaskManagementStore } from "@/stores/task-management";
import { task } from "./fixtures";
vi.mock("@/components/RawTaskInput.vue", () => ({
  default: {
    emits: ["submitted"],
    template:
      "<button data-testid=\"finish-submission\" @click=\"$emit('submitted', 'known')\">Finish</button>"
  }
}));
it("late drawer and submission continuations cannot replace the current context", async () => {
  await consoleIdentity.login(devKey("1000"));
  const row = {
    taskId: "known",
    createdAtMillis: 1,
    scoreBand: "pre_review",
    retention: null,
    task: {
      ...task("known", "g"),
      projectId: "scenario-workers",
      idleDisposition: "CLOSE_WHEN_IDLE"
    }
  };
  let delayRefresh = false;
  let releaseRefresh: ((response: Response) => void) | undefined;
  vi.stubGlobal(
    "fetch",
    vi.fn(async (url: string) => {
      if (delayRefresh && url.includes("/tasks?")) {
        return new Promise<Response>((resolve) => {
          releaseRefresh = resolve;
        });
      }
      return new Response(
        JSON.stringify(
          url.endsWith("/tasks:stats")
            ? { known: { total: 1, countsByTag: { "1": 1 } } }
            : url.endsWith("/worker-groups")
              ? [
                  {
                    workerGroupId: "g",
                    workerGroup: { workerGroupId: "g", attributes: {}, eventCodes: [] },
                    matching: {
                      pools: [],
                      functions: [{ name: "workerId", poolName: null }]
                    }
                  }
                ]
              : url.endsWith("/tasks/known")
                ? row
                : url.includes("/tasks?")
                  ? { projectId: "scenario-workers", truncated: false, tasks: [row] }
                  : [
                      {
                        projectId: "scenario-workers",
                        workerGroupIds: ["g"]
                      }
                    ]
        )
      );
    })
  );
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: "/runtime/tasks",
        component: FiniteTaskPage,
        props: {
          project: {
            projectId: "scenario-workers",
            workerGroupIds: ["g"]
          }
        }
      }
    ]
  });
  await router.push("/runtime/tasks?tab=finite&view=create");
  const app = createApp({ template: "<router-view />" });
  app.use(createPinia());
  app.use(router);
  [
    ElAlert,
    ElButton,
    ElDrawer,
    ElInput,
    ElOption,
    ElSelect,
    ElTable,
    ElTableColumn,
    ElTabs,
    ElTabPane,
    ElTag
  ].forEach((c) => app.use(c));
  const config = { mode: "api" as const, apiBaseUrl: "/api" };
  app.provide(runtimeViewerConfigKey, config);
  app.provide(
    runtimeViewerStoreKey,
    createRuntimeViewerStore(
      config,
      createRuntimeViewerDataSource(
        { ...config, mode: "mock" },
        CALLER,
        new MockUserDirectorySource()
      )
    )
  );
  app.provide(
    taskSessionKey,
    createTaskSession(
      createProjectSource("/api", "api", CALLER),
      { prepareTask: vi.fn() },
      "api"
    )
  );
  const operations = createTaskManagementStore("api", {
    createTask: vi.fn(),
    appendItems: vi.fn(),
    approveTask: vi.fn(),
    closeTask: vi.fn(),
    ensureDirectory: vi.fn(async () => {}),
    exportResults: vi.fn()
  });
  app.provide(taskManagementStoreKey, operations);
  const host = document.createElement("div");
  document.body.append(host);
  try {
    app.mount(host);
    await vi.waitFor(() => expect(document.body.textContent).toContain("创建有限任务"));
    await router.push("/runtime/tasks?tab=finite&taskId=known");
    await nextTick();
    // Element Plus emits update:modelValue again after its leaving transition.
    await new Promise((resolve) => setTimeout(resolve, 450));
    expect(router.currentRoute.value.query.taskId).toBe("known");
    expect(document.body.textContent).toContain("原始任务信息");
    const activeDrawer = [...document.querySelectorAll(".el-drawer")].find((d) =>
      d.textContent?.includes("原始任务信息")
    );
    (activeDrawer?.querySelector(".el-drawer__close-btn") as HTMLButtonElement).click();
    await router.push("/runtime/tasks?tab=finite&view=create");
    await new Promise((resolve) => setTimeout(resolve, 450));
    expect(router.currentRoute.value.query.view).toBe("create");
    operations.project("scenario-workers").submission = {
      caller: CALLER,
      taskId: "known",
      fileName: "old.txt",
      total: 1,
      applied: 1,
      rejected: 0,
      unconfirmed: 0,
      notSubmitted: 0,
      complete: true
    };
    delayRefresh = true;
    (
      document.querySelector('[data-testid="finish-submission"]') as HTMLButtonElement
    ).click();
    await vi.waitFor(() => expect(releaseRefresh).toBeTypeOf("function"));
    operations.finishSubmission("scenario-workers");
    operations.project("scenario-workers").submission = {
      caller: CALLER,
      taskId: "next",
      fileName: "new.txt",
      total: 1,
      applied: 1,
      rejected: 0,
      unconfirmed: 0,
      notSubmitted: 0,
      complete: true
    };
    await router.push("/runtime/tasks?tab=rpc");
    releaseRefresh!(
      new Response(
        JSON.stringify({
          projectId: "scenario-workers",
          truncated: false,
          tasks: [row]
        })
      )
    );
    await nextTick();
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(router.currentRoute.value.query.tab).toBe("rpc");
    expect(router.currentRoute.value.query.taskId).toBeUndefined();
  } finally {
    app.unmount();
    host.remove();
    vi.unstubAllGlobals();
  }
});
