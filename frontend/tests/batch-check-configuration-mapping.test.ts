import { createApp, h, nextTick, type App } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ElButton } from "element-plus";
import BatchCheckConfiguration from "@/batch-checks/BatchCheckConfiguration.vue";
import { savedTaskConfiguration } from "@/batch-checks/configuration";
import {
  buildCheckMappings,
  formatDurationMillis,
  formatRefillTarget
} from "@/batch-checks/mapping";
import { checkTaskView } from "@/batch-checks/task-source";
import { createWorkbenchSession } from "@/batch-checks/workbench";
import { consoleIdentity } from "@/console-identity";
import {
  mockWorkerGroupBindings,
  type WorkerGroupBindingsLoader
} from "@/runtime-viewer/worker-group-bindings";
import { MockUserDirectorySource } from "@/user-directory-source";
import { FundedBatchCheckSource } from "./batch-check-credit-fixture";
import { CALLER } from "./batch-check-fixture";
import { devKey } from "./identity-fixture";

const settle = async () => {
  await Promise.resolve();
  await nextTick();
  await new Promise((resolve) => setTimeout(resolve, 25));
  await nextTick();
};

describe("Batch Checks 4-stage capability mapping model", () => {
  let source: FundedBatchCheckSource;

  beforeEach(async () => {
    source = new FundedBatchCheckSource(new MockUserDirectorySource());
    await consoleIdentity.login(devKey("1000"));
  });

  afterEach(() => {
    consoleIdentity.logout();
    vi.restoreAllMocks();
  });

  it("maps default preview checks with live fixed-window properties, parameter provenance, and diff status", async () => {
    const view = await source.loadConfiguration(CALLER);
    const model = buildCheckMappings(view, (groupId) => ({
      snapshot: mockWorkerGroupBindings(groupId),
      loading: false,
      stale: false,
      error: ""
    }));

    expect(model.totalDiagnostics).toBe(0);
    expect(model.removedChecks).toEqual([]);

    const appA = model.checks.find((c) => c.checkId === "app-a-registration")!;
    expect(appA.diffStatus).toBe("effective");
    expect(appA.seedType).toBe("phonenumber");
    expect(appA.parameterSource).toBe("typeDefault");
    expect(appA.groupRegistered).toBe(true);
    expect(appA.eventDeclared).toBe(true);
    expect(appA.selector.consumedPool).toBe("batch-check-target");
    expect(appA.poolBrief).toBe(
      "batch-check-target (country×device · 60s/10次 · 冷却)"
    );
    expect(appA.targetPools).toHaveLength(1);
    expect(appA.targetPools[0]).toMatchObject({
      poolName: "batch-check-target",
      cooldownUntilProperty: "batchCheckCooldownUntil",
      cooldownFeedbackCoversEvent: true
    });
    expect(appA.targetPools[0]?.fixedWindow).toMatchObject({
      timestampProperty: "lastAssignedAt",
      countProperty: "windowAssignmentCount",
      feedbackCoversEvent: true
    });
    expect(appA.feedbackProjections).toHaveLength(2);

    const carrier = model.checks.find((c) => c.checkId === "original-carrier")!;
    expect(carrier.seedsPerItem).toBe(10);
    expect(carrier.maxSeedsPerItem).toBe(100);
    expect(carrier.fixedWindows).toEqual([]);
    expect(carrier.targetPools).toEqual([]);
    expect(carrier.poolBrief).toBe("any");
  });

  it("tracks added, modified, removed checks and item-level parameter overrides", async () => {
    const view = await source.loadConfiguration(CALLER);
    const modified = structuredClone(view);
    modified.saved.configuration.checks["app-a-registration"].parameters = {
      ranges: {
        registered: [0, 1000],
        unregistered: [1000, 1000],
        failed: [1000, 1000]
      },
      delayMs: [0, 0]
    };
    modified.saved.configuration.checks["custom-md5"] = {
      ...structuredClone(modified.saved.configuration.checks["md5-prefix"]),
      label: "自定义 MD5"
    };
    delete modified.saved.configuration.checks["uint32-prime"];

    const model = buildCheckMappings(modified);
    expect(model.checks.find((c) => c.checkId === "app-a-registration")).toMatchObject({
      diffStatus: "modified",
      parameterSource: "check"
    });
    expect(model.checks.find((c) => c.checkId === "custom-md5")?.diffStatus).toBe(
      "added"
    );
    expect(model.removedChecks).toEqual([
      expect.objectContaining({ checkId: "uint32-prime" })
    ]);
  });

  it("reports all 7 read-only host and contract consistency diagnostics accurately", async () => {
    const view = await source.loadConfiguration(CALLER);
    const broken = structuredClone(view);
    // 1. Unknown contract + unregistered group
    broken.saved.configuration.checks["app-b-registration"].checkType =
      "unknown-contract-v9";
    broken.saved.configuration.checks["app-b-registration"].workerGroupId =
      "missing-group";
    // 2. Undeclared event + window feedback missing event + selector/refill mismatch + disabled pool/function
    broken.saved.configuration.checks["app-a-registration"].execution = {
      eventCode: "extension.worker.undeclared.check",
      refill: [
        { poolName: "missing-pool", target: { "worker.country": ["GB"] }, count: 50 }
      ],
      workerSelector: { executorName: "worker.batch-check.target", input: {} },
      seedsPerItem: 1
    };
    broken.saved.configuration.checks["md5-prefix"].execution.workerSelector = {
      executorName: "worker.disabled.fn",
      input: {}
    };

    const model = buildCheckMappings(broken, (groupId) => ({
      snapshot: mockWorkerGroupBindings(groupId),
      loading: false,
      stale: false,
      error: ""
    }));

    const appBCodes = model.checks
      .find((c) => c.checkId === "app-b-registration")!
      .diagnostics.map((d) => d.code);
    expect(appBCodes).toContain("contract_unknown");
    expect(appBCodes).toContain("group_unregistered");

    const appACodes = model.checks
      .find((c) => c.checkId === "app-a-registration")!
      .diagnostics.map((d) => d.code);
    expect(appACodes).toContain("event_undeclared");
    expect(appACodes).toContain("pool_disabled");
    expect(appACodes).toContain("selector_refill_mismatch");
    expect(appACodes).toContain("window_feedback_missing_event");

    const md5Codes = model.checks
      .find((c) => c.checkId === "md5-prefix")!
      .diagnostics.map((d) => d.code);
    expect(md5Codes).toContain("function_disabled");

    expect(formatRefillTarget({})).toBe("无额外属性筛选");
    expect(formatRefillTarget({ "worker.country": ["GB", "US"] })).toBe(
      "worker.country ∈ [GB, US]"
    );
    expect(formatDurationMillis(60000)).toBe("60,000 ms（1 分钟）");
    expect(formatDurationMillis(30000)).toBe("30,000 ms（30 秒）");
  });
});

describe("BatchCheckConfiguration mapping UI & task drawer policy projection", () => {
  let app: App | undefined;
  let source: FundedBatchCheckSource;

  beforeEach(async () => {
    source = new FundedBatchCheckSource(new MockUserDirectorySource());
    await consoleIdentity.login(devKey("1000"));
  });

  afterEach(() => {
    app?.unmount();
    app = undefined;
    consoleIdentity.logout();
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  async function mountConfig(bindingsLoader?: WorkerGroupBindingsLoader) {
    const catalog = await source.catalog();
    const session = createWorkbenchSession("1000");
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        {
          path: "/batch-checks",
          component: BatchCheckConfiguration,
          props: {
            catalog,
            source,
            session: session.configuration,
            read: { readAt: Date.now(), busy: false, error: "" },
            returnToCreate: false,
            ...(bindingsLoader ? { bindingsLoader } : {})
          }
        },
        { path: "/runtime/workers", component: { template: "<p>Workers</p>" } }
      ]
    });
    await router.push("/batch-checks");
    await router.isReady();
    const host = document.createElement("div");
    document.body.append(host);
    app = createApp({ render: () => h(RouterView) })
      .use(router)
      .use(ElButton);
    app.mount(host);
    await settle();
    return { host, router, session };
  }

  it("renders interactive 4-stage mapping detail, switches rows, and refreshes host bindings", async () => {
    const loader = vi.fn<WorkerGroupBindingsLoader>(async (groupId) =>
      mockWorkerGroupBindings(groupId)
    );
    const { host } = await mountConfig(loader);

    const panel = () =>
      host.querySelector('[data-testid="batch-check-mapping-panel"]')!;
    expect(panel()).not.toBeNull();
    expect(panel().textContent).toContain("App A 模拟注册");
    expect(panel().textContent).toContain("batch-check-target");
    expect(panel().textContent).toContain("lastAssignedAt");
    expect(panel().textContent).toContain("windowAssignmentCount");
    expect(panel().textContent).toContain("batchCheckCooldownUntil");
    expect(panel().textContent).toContain("窗口反馈已覆盖当前事件");
    expect(panel().textContent).toContain("失败冷却已覆盖");
    expect(panel().textContent).toContain("宿主绑定已对齐");

    // Click another row in the overview table to inspect its mapping
    const md5Button = [...host.querySelectorAll<HTMLButtonElement>("button")].find(
      (btn) => btn.textContent?.includes("MD5 前缀命中")
    )!;
    md5Button.click();
    await settle();
    expect(panel().textContent).toContain("md5-prefix");
    expect(panel().textContent).toContain("未绑定固定窗口或目标维度策略");

    const callsBeforeRefresh = loader.mock.calls.length;
    const refreshBtn = [...panel().querySelectorAll<HTMLButtonElement>("button")].find(
      (btn) => btn.textContent?.trim() === "刷新宿主绑定"
    )!;
    refreshBtn.click();
    await settle();
    expect(loader.mock.calls.length).toBeGreaterThan(callsBeforeRefresh);
  });

  it("degrades cleanly without a bindings loader and projects real API task policy in savedTaskConfiguration", async () => {
    const { host } = await mountConfig(undefined);
    const panel = host.querySelector('[data-testid="batch-check-mapping-panel"]')!;
    expect(panel).not.toBeNull();
    expect(panel.textContent).toContain("未接入宿主绑定视图");

    const apiTask = checkTaskView({
      taskId: "api-task-1",
      createdAtMillis: 1700000000000,
      scoreBand: "terminal",
      retention: null,
      task: {
        taskId: "api-task-1",
        projectId: "batch-checks",
        workerGroupId: "app-a-sim",
        idleDisposition: "CLOSE_WHEN_IDLE",
        name: "App A 模拟注册",
        refill: [
          {
            poolName: "batch-check-target",
            target: { country: ["US"], device: ["android"] },
            count: 100
          }
        ],
        config: { priority: "50", maxRetryTimes: "3" },
        metadata: {
          "server.inputOwner": "batch-checks",
          userId: "1000",
          checkId: "app-a-registration",
          checkLabel: "App A 模拟注册",
          checkType: "simulated-registration-v1",
          seedType: "phonenumber",
          country: "CN",
          eventCode: "extension.worker.app.registration.check",
          unitPrice: "1",
          seedsPerItem: "1",
          workerTarget: JSON.stringify({ country: ["US"], device: ["android"] }),
          workerSelector: JSON.stringify({
            executorName: "worker.batch-check.target",
            input: { country: ["US"], device: ["android"] }
          })
        }
      },
      stats: { total: 10, countsByTag: { "6": 10 } }
    });

    const view = savedTaskConfiguration(apiTask, "api");
    expect(view.policy.rows).toEqual([
      { label: "优先级", value: "50" },
      { label: "最大重试", value: "3 次" }
    ]);
    expect(view.policy.unavailable).toBe("当前接口未提供：有效期。");
    expect(view.binding.rows).toContainEqual({
      label: "目标节点筛选",
      value: "country ∈ [US] · device ∈ [android]"
    });
    expect(view.binding.rows).toContainEqual({
      label: "Worker 查询",
      value: 'worker.batch-check.target({"country":["US"],"device":["android"]})'
    });
    expect(view.binding.rows).toContainEqual({
      label: "供给声明",
      value: "batch-check-target · 水位 100（country ∈ [US] 且 device ∈ [android]）"
    });

    // Verify catalog exposes targetDimensions and mock source persists workerTarget
    const catalog = await source.catalog();
    const appACatalog = catalog.checks.find((c) => c.checkId === "app-a-registration")!;
    expect(appACatalog.targetDimensions.map((d) => d.name)).toEqual([
      "country",
      "device"
    ]);
    const carrierCatalog = catalog.checks.find(
      (c) => c.checkId === "original-carrier"
    )!;
    expect(carrierCatalog.targetDimensions).toEqual([]);

    const created = await source.createTask(CALLER, {
      requestId: "mock-target-req-1",
      checkId: "app-a-registration",
      country: "CN",
      workerTarget: { country: ["US", "GB"], device: ["android"] }
    });
    const detail = await source.loadTask(CALLER, created.taskId);
    expect(detail.task.workerTarget).toEqual({
      country: ["GB", "US"],
      device: ["android"]
    });
    expect(savedTaskConfiguration(detail.task, "mock").binding.rows).toContainEqual({
      label: "目标节点筛选",
      value: "country ∈ [GB, US] · device ∈ [android]"
    });
  });
});
