import { createApp, h, nextTick, type App } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ElButton, ElTable, ElTableColumn } from "element-plus";
import BatchCheckWorkspace from "@/batch-checks/BatchCheckWorkspace.vue";
import { createWorkbenchSession } from "@/batch-checks/workbench";
import { consoleIdentity } from "@/console-identity";
import { TaskApiError } from "@/task-caller";
import { historySourceKey } from "@/task-history/context";
import type { MockTaskHistorySource } from "@/task-history/source";
import { MockUserDirectorySource } from "@/user-directory-source";
import { FundedBatchCheckSource, approveCheck } from "./batch-check-credit-fixture";
import { ImportWorkerMock } from "./batch-check-fixture";
import { ADMIN, OPERATOR_A, devKey } from "./identity-fixture";

const settle = async () => {
  await Promise.resolve();
  await nextTick();
  await new Promise((resolve) => setTimeout(resolve, 25));
  await nextTick();
};

describe("Batch Checks archive integration & high-density workspace", () => {
  let app: App | undefined;
  let now = 2_000_000_000_000;
  let directory: MockUserDirectorySource;
  let source: FundedBatchCheckSource;
  let historySource: MockTaskHistorySource;

  beforeEach(async () => {
    now = 2_000_000_000_000;
    directory = new MockUserDirectorySource();
    source = new FundedBatchCheckSource(directory, () => now);
    historySource = source.history;
    historySource.seedExamples();
    vi.stubGlobal("Worker", ImportWorkerMock);
    await consoleIdentity.login(devKey("1000"));
    if (!URL.createObjectURL) {
      vi.stubGlobal("URL", {
        ...URL,
        createObjectURL: vi.fn(() => "blob:test-export"),
        revokeObjectURL: vi.fn()
      });
    } else {
      vi.spyOn(URL, "createObjectURL").mockReturnValue("blob:test-export");
      vi.spyOn(URL, "revokeObjectURL").mockImplementation(() => {});
    }
  });

  afterEach(() => {
    app?.unmount();
    app = undefined;
    document.body.innerHTML = "";
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  async function mount(path = "/batch-checks", provideHistory = true) {
    const catalog = await source.catalog();
    const session = createWorkbenchSession(consoleIdentity.requireCurrent().userId);
    const props = {
      source,
      catalog,
      session,
      ...(provideHistory ? { historySource } : {})
    };
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: "/batch-checks", component: BatchCheckWorkspace, props },
        { path: "/batch-checks/tasks/:taskId", component: BatchCheckWorkspace, props },
        { path: "/storage/tasks", component: { template: "<p>Storage</p>" } },
        { path: "/runtime/workers", component: { template: "<p>Workers</p>" } }
      ]
    });
    await router.push(path);
    await router.isReady();
    const host = document.createElement("div");
    document.body.append(host);
    app = createApp({ render: () => h(RouterView) }).use(router);
    if (provideHistory) app.provide(historySourceKey, historySource);
    app.use(ElButton).use(ElTable).use(ElTableColumn);
    app.mount(host);
    await settle();
    return { router, host, session };
  }

  function button(label: string, scope: ParentNode = document) {
    const found = [...scope.querySelectorAll<HTMLButtonElement>("button")].find(
      (node) => node.textContent?.trim() === label
    );
    if (!found) throw new Error(`Button not found: ${label}`);
    return found;
  }

  it("previews and exports RELEASED runtime tasks directly via Storage archive with explicit provenance", async () => {
    const created = await source.createTask(ADMIN, {
      requestId: "released-ui-export",
      checkId: "app-a-registration",
      country: "CN"
    });
    await source.importSeeds(
      ADMIN,
      created.taskId,
      new Blob(["+8613800000001\n+8613800000002"])
    );
    await approveCheck(source, ADMIN, created.taskId, 2);
    await source.completeTask(ADMIN, created.taskId);
    now += 3_600_000;
    expect(await source.runRetention(ADMIN, created.taskId)).toBe("archived");

    // Underlying Runtime loadTask still stays strictly Runtime-only (no hidden fallback).
    expect((await source.loadTask(ADMIN, created.taskId)).results).toEqual([]);

    const previewSpy = vi.spyOn(historySource, "preview");
    const exportSpy = vi.spyOn(historySource, "export");

    await mount("/batch-checks");
    const row = document.getElementById("check-task-" + created.taskId)!.closest("tr")!;
    expect(row.textContent).toContain("结果已归档");

    // Direct 1-click export button on the RELEASED row is enabled.
    const rowExportBtn = button("导出", row);
    expect(rowExportBtn.disabled).toBe(false);
    rowExportBtn.click();
    await settle();

    expect(document.body.textContent).toContain("已归档历史快照");
    button("生成 CSV 文件").click();
    await settle();

    expect(exportSpy).toHaveBeenCalledWith(
      expect.objectContaining({ userId: "1000" }),
      expect.stringContaining("history-mock-batch-checks-"),
      "batch-checks",
      "all"
    );
    const link = document.querySelector<HTMLAnchorElement>("a[download]");
    expect(link).not.toBeNull();
    button("关闭").click();
    await settle();

    // Opening the RELEASED task drawer explicitly reads archive preview and shows provenance banner.
    document.getElementById("check-task-" + created.taskId)!.click();
    await settle();

    const drawer = document.querySelector(".checks-preview-drawer")!;
    expect(previewSpy).toHaveBeenCalledWith(
      expect.objectContaining({ userId: "1000" }),
      expect.stringContaining("history-mock-batch-checks-"),
      "batch-checks"
    );
    expect(drawer.textContent).toContain("已归档历史快照");
    expect(drawer.querySelectorAll(".checks-results-table tbody tr")).toHaveLength(2);
  });

  it("renders scenario-native History Archive tab locked to batch-checks with direct export and read-only drawer", async () => {
    const listSpy = vi.spyOn(historySource, "list");
    const { router } = await mount("/batch-checks?view=history");

    expect(
      document.querySelector('[data-testid="batch-checks-history"]')
    ).not.toBeNull();
    expect(listSpy).toHaveBeenCalledWith(
      expect.objectContaining({ userId: "1000" }),
      { projectId: "batch-checks" },
      undefined,
      50
    );
    expect(document.body.textContent).toContain("MD5 前缀命中（演示）");
    expect(document.body.textContent).toContain("已退出 Runtime 的历史样例");

    // Direct export from archive list works without leaving /batch-checks.
    button(
      "导出",
      document.querySelector('[data-testid="batch-checks-history"]')!
    ).click();
    await settle();
    expect(document.body.textContent).toContain("已归档历史快照");
    button("生成 CSV 文件").click();
    await settle();
    expect(document.querySelector("a[download]")).not.toBeNull();
    button("关闭").click();
    await settle();

    // Clicking preview opens the same drawer in archive-only mode.
    button(
      "预览",
      document.querySelector('[data-testid="batch-checks-history"]')!
    ).click();
    await settle();
    expect(router.currentRoute.value.query.view).toBe("history");
    expect(router.currentRoute.value.query.historyId).toBeTruthy();
    const drawer = document.querySelector(".checks-preview-drawer")!;
    expect(drawer.textContent).toContain("已归档历史快照");
    expect(drawer.querySelectorAll(".checks-results-table tbody tr")).toHaveLength(1);
  });

  it("locks operator History Archive tab to own batch-checks tasks and hides admin links", async () => {
    await consoleIdentity.login(devKey("1001"));
    const listSpy = vi.spyOn(historySource, "list");
    await mount("/batch-checks?view=history&historyUser=1000");

    expect(document.querySelector(".checks-platform-history-link")).toBeNull();
    expect(document.querySelector('[aria-label="归档创建者 ID"]')).toBeNull();
    expect(listSpy).toHaveBeenCalledWith(
      expect.objectContaining({ userId: OPERATOR_A.userId }),
      { projectId: "batch-checks" },
      undefined,
      50
    );
  });

  it("displays running board with dual-color progress, create-page estimated credits/invalid rows, and config overview table", async () => {
    const { router } = await mount("/batch-checks");
    const board = document.querySelector('[data-testid="batch-checks-running-board"]');
    expect(board).not.toBeNull();
    expect(
      board!.querySelectorAll(".checks-progress-seg--success").length
    ).toBeGreaterThan(0);
    expect(
      board!.querySelectorAll(".checks-progress-seg--danger").length
    ).toBeGreaterThan(0);

    // Check create page estimated credits and multi-line invalid preview
    await router.push("/batch-checks?view=create");
    await settle();
    button("粘贴种子").click();
    await settle();
    const textarea = document.querySelector<HTMLTextAreaElement>(
      'textarea[aria-label="种子列表"]'
    )!;
    textarea.value = "+8613800000001\n+8613800000002";
    textarea.dispatchEvent(new Event("input", { bubbles: true }));
    await vi.waitFor(() => {
      expect(document.body.textContent).toContain("预估扣款 0.000002 USD");
    });

    textarea.value = "bad-1\nbad-2\nbad-3";
    textarea.dispatchEvent(new Event("input", { bubbles: true }));
    await vi.waitFor(() => {
      expect(document.querySelectorAll(".checks-invalid-list li")).toHaveLength(3);
    });

    // Check configuration page read-only overview table
    await router.push("/batch-checks?view=configuration");
    await settle();
    const overview = document.querySelector(".checks-config-overview");
    expect(overview).not.toBeNull();
    expect(overview!.querySelectorAll("tbody tr").length).toBeGreaterThanOrEqual(5);
  });

  it("preserves previously loaded archive preview rows when refresh fails", async () => {
    await mount("/batch-checks?view=history");
    button(
      "预览",
      document.querySelector('[data-testid="batch-checks-history"]')!
    ).click();
    await settle();

    const drawer = document.querySelector(".checks-preview-drawer")!;
    expect(drawer.querySelectorAll(".checks-results-table tbody tr")).toHaveLength(1);

    vi.spyOn(historySource, "get").mockRejectedValueOnce(
      new Error("存储服务暂时不可用")
    );
    button("刷新", drawer).click();
    await settle();

    expect(drawer.textContent).toContain("存储服务暂时不可用");
    expect(drawer.querySelectorAll(".checks-results-table tbody tr")).toHaveLength(1);
  });

  it("degrades explicitly when historySource is unavailable on history route and RELEASED tasks", async () => {
    const created = await source.createTask(ADMIN, {
      requestId: "released-no-history-source",
      checkId: "app-a-registration",
      country: "CN"
    });
    await source.importSeeds(ADMIN, created.taskId, new Blob(["+8613800000001"]));
    await approveCheck(source, ADMIN, created.taskId, 1);
    await source.completeTask(ADMIN, created.taskId);
    now += 3_600_000;
    expect(await source.runRetention(ADMIN, created.taskId)).toBe("archived");

    const { router } = await mount("/batch-checks?view=history", false);
    expect(document.body.textContent).toContain("当前实例未提供历史归档数据源");

    await router.push("/batch-checks?view=history&historyId=missing-source-id");
    await settle();
    const drawer = document.querySelector(".checks-preview-drawer")!;
    expect(drawer.textContent).toContain("当前实例未提供历史归档数据源");

    await router.push("/batch-checks/tasks/" + encodeURIComponent(created.taskId));
    await settle();
    expect(drawer.textContent).toContain("当前视图未接入归档数据源");
    expect(drawer.textContent).not.toContain("完整 CSV 导出不受 100 条预览上限影响");
  });

  it("filters non-batch-checks history entries, validates userId, clears snapshot on 403, and preserves tab state", async () => {
    const listSpy = vi.spyOn(historySource, "list");
    const rawEntry = (
      await historySource.list(ADMIN, { projectId: "batch-checks" }, undefined, 50)
    ).entries[0]!;
    const nonBusinessEntry = {
      ...structuredClone(rawEntry),
      historyId: "history-raw-in-batch-checks",
      taskId: "raw-task-1",
      task: {
        ...structuredClone(rawEntry.task),
        taskId: "raw-task-1",
        name: "原始非业务任务",
        metadata: {
          "server.projectId": "batch-checks",
          "server.inputOwner": "raw",
          userId: "1000"
        }
      }
    };
    listSpy.mockResolvedValueOnce({
      entries: [rawEntry, nonBusinessEntry],
      nextCursor: null
    });

    const { router } = await mount("/batch-checks?view=history");
    const historySection = document.querySelector(
      '[data-testid="batch-checks-history"]'
    )!;
    expect(historySection.textContent).toContain("已退出 Runtime 的历史样例");
    expect(historySection.textContent).not.toContain("原始非业务任务");

    // Preserve local page search across tab switch without refetching
    const searchInput = historySection.querySelector<HTMLInputElement>(
      'input[aria-label="筛选本页归档"]'
    )!;
    searchInput.value = "样例";
    searchInput.dispatchEvent(new Event("input", { bubbles: true }));
    await settle();

    const callsBeforeSwitch = listSpy.mock.calls.length;
    await router.push("/batch-checks");
    await settle();
    await router.push("/batch-checks?view=history");
    await settle();
    expect(listSpy.mock.calls.length).toBe(callsBeforeSwitch);
    expect(searchInput.value).toBe("样例");

    // Reject invalid historyUser client-side before requesting API
    const userInput = historySection.querySelector<HTMLInputElement>(
      'input[aria-label="归档创建者 ID"]'
    )!;
    userInput.value = "INVALID USER!";
    userInput.dispatchEvent(new Event("input", { bubbles: true }));
    button("查询归档", historySection).click();
    await settle();
    expect(listSpy.mock.calls.length).toBe(callsBeforeSwitch);
    expect(historySection.querySelector('[role="alert"]')?.textContent).toBeTruthy();

    // Clear stale rows on HTTP 403
    listSpy.mockRejectedValueOnce(new TaskApiError(403, "历史读取无权限"));
    button("刷新归档", historySection).click();
    await settle();
    expect(historySection.textContent).toContain("历史读取无权限");
    expect(historySection.textContent).not.toContain("已退出 Runtime 的历史样例");
  });

  it("surfaces an explicit error when archive preview contains malformed rows", async () => {
    vi.spyOn(historySource, "preview").mockResolvedValueOnce({
      results: [{ messageId: "bad-1", resultStatus: "succeeded" }],
      truncated: false
    });
    await mount("/batch-checks?view=history");
    button(
      "预览",
      document.querySelector('[data-testid="batch-checks-history"]')!
    ).click();
    await settle();

    const drawer = document.querySelector(".checks-preview-drawer")!;
    expect(drawer.textContent).toContain("归档结果预览读取失败");
  });
});
