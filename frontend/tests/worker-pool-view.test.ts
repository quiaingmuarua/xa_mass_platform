import ElementPlus from "element-plus";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createApp, h, nextTick, type App } from "vue";
import { runtimeViewerConfigKey } from "@/runtime-context";
import type { RuntimeViewerConfig } from "@/runtime-viewer/types";
import { createWorkerPoolObservationSource } from "@/runtime-viewer/worker-pool-observation";
import WorkerPoolView from "@/views/WorkerPoolView.vue";

const MOCK_CONFIG: RuntimeViewerConfig = {
  mode: "mock",
  apiBaseUrl: "/api"
};

let mountedApp: App | undefined;

async function flushUi(): Promise<void> {
  await Promise.resolve();
  await nextTick();
  await Promise.resolve();
  await nextTick();
}

function mountPoolView(handlers?: {
  onSelectPool?: (group: string, pool: string) => void;
  onOpenWorker?: (group: string, workerId: string) => void;
  onOpenBindings?: (group: string) => void;
}): HTMLElement {
  const host = document.createElement("div");
  document.body.appendChild(host);
  mountedApp = createApp({
    render: () =>
      h(WorkerPoolView, {
        onSelectPool: handlers?.onSelectPool,
        onOpenWorker: handlers?.onOpenWorker,
        onOpenBindings: handlers?.onOpenBindings
      })
  });
  mountedApp.use(ElementPlus);
  mountedApp.provide(runtimeViewerConfigKey, MOCK_CONFIG);
  mountedApp.mount(host);
  return host;
}

describe("WorkerPoolView & worker-pool-observation", () => {
  afterEach(() => {
    mountedApp?.unmount();
    mountedApp = undefined;
    document.body.replaceChildren();
    vi.restoreAllMocks();
  });

  it("loads mock CandidateBudget and global Pool summary without starting any polling interval", async () => {
    vi.useFakeTimers();
    const intervalSpy = vi.spyOn(globalThis, "setInterval");
    const host = mountPoolView();
    await flushUi();

    const firstSnapshot = host.textContent;
    await vi.advanceTimersByTimeAsync(120_000);
    await flushUi();

    // Ignore jsdom's 60fps requestAnimationFrame polyfill (~16.67ms); no polling timer is scheduled
    const pollingCalls = intervalSpy.mock.calls.filter(
      ([, delay]) => typeof delay === "number" && delay >= 100
    );
    expect(pollingCalls).toHaveLength(0);
    expect(host.textContent).toBe(firstSnapshot);
    expect(host.textContent).toContain("单进程内存快照");
    expect(host.textContent).toContain("零 Redis I/O");
    expect(host.textContent).toContain("在池 0 台 ≠ 无在线 Worker");
    expect(
      host.querySelector('[data-testid="metric-budget-resident"]')?.textContent
    ).toContain("350 / 10000");
    const tableText =
      host.querySelector('[data-testid="worker-pool-table"]')?.textContent ?? "";
    expect(tableText).toContain("chat-model-target");
    expect(tableText).toContain("batch-check-target");
    expect(tableText).toContain("目标维度池");
    expect(tableText).toContain("batchCheckCooldownUntil");
    expect(tableText).toContain("phone-window-demo");
    expect(tableText).toContain("demoAssignedAt");
    expect(tableText).toContain("extension.worker.phonenumber.original-carrier");
    expect(host.querySelector('[data-testid="worker-pool-sample-panel"]')).toBeNull();
    vi.useRealTimers();
  });

  it("displays target_pool qualification diagnostics and decoded tuple dimensions on observe", async () => {
    const host = mountPoolView();
    await flushUi();

    const targetBtn = host.querySelector<HTMLButtonElement>(
      '[data-testid="observe-pool-app-a-sim-batch-check-target"]'
    );
    expect(targetBtn).not.toBeNull();
    targetBtn!.click();
    await flushUi();

    const qualBar = host.querySelector('[data-testid="worker-pool-qualification"]');
    expect(qualBar).not.toBeNull();
    expect(qualBar!.textContent).toContain("评估 42");
    expect(qualBar!.textContent).toContain("就绪入池 28");
    expect(qualBar!.textContent).toContain("短冷却延迟 5");
    expect(qualBar!.textContent).toContain("窗口拒入 4");
    expect(qualBar!.textContent).toContain("长冷却跳过 3");
    expect(qualBar!.textContent).toContain("缺维度 2");

    const bucketsText =
      host.querySelector('[data-testid="worker-pool-buckets-table"]')?.textContent ??
      "";
    expect(bucketsText).toContain("country=US · device=android");
    expect(bucketsText).toContain("country=GB · device=ios");
  });

  it("loads bounded bucket and worker samples on demand, displays truncation, and emits worker click-through", async () => {
    const selected: Array<[string, string]> = [];
    const openedWorkers: Array<[string, string]> = [];
    const host = mountPoolView({
      onSelectPool: (group, pool) => selected.push([group, pool]),
      onOpenWorker: (group, workerId) => openedWorkers.push([group, workerId])
    });
    await flushUi();

    const observeBtn = host.querySelector<HTMLButtonElement>(
      '[data-testid="observe-pool-scenario-phone-number-workers-phone-window-demo"]'
    );
    expect(observeBtn).not.toBeNull();
    observeBtn!.click();
    await flushUi();

    expect(selected).toEqual([["scenario-phone-number-workers", "phone-window-demo"]]);
    const panel = host.querySelector('[data-testid="worker-pool-sample-panel"]');
    expect(panel).not.toBeNull();
    expect(
      panel!.querySelector('[data-testid="worker-pool-samples-truncated"]')
    ).not.toBeNull();
    expect(
      panel!.querySelector('[data-testid="worker-pool-buckets-table"]')?.textContent
    ).toContain("priority-us");
    expect(
      panel!.querySelector('[data-testid="worker-pool-samples-table"]')?.textContent
    ).toContain("sim-phone-001");
    expect(panel!.textContent).not.toContain("expectedScore");

    const workerLink = panel!.querySelector<HTMLButtonElement>(
      '[data-testid="sample-worker-sim-phone-001"]'
    );
    expect(workerLink).not.toBeNull();
    workerLink!.click();
    await flushUi();
    expect(openedWorkers).toEqual([["scenario-phone-number-workers", "sim-phone-001"]]);

    // Selecting an idle 0-stock pool shows the honest idle explanation
    const idleBtn = host.querySelector<HTMLButtonElement>(
      '[data-testid="observe-pool-scenario-phone-number-workers-any"]'
    );
    expect(idleBtn).not.toBeNull();
    idleBtn!.click();
    await flushUi();
    expect(host.querySelector('[data-testid="worker-pool-idle-empty"]')).not.toBeNull();
  });

  it("supports exact bucketKey filtering and sampleLimit bounds in mock source", async () => {
    const source = createWorkerPoolObservationSource(MOCK_CONFIG);
    const filtered = await source.observePool({
      workerGroupId: "scenario-phone-number-workers",
      poolName: "phone-window-demo",
      bucketKey: "priority-us",
      sampleLimit: 3
    });
    expect(filtered.samples).toHaveLength(3);
    expect(filtered.samples.every((s) => s.bucketKey === "priority-us")).toBe(true);
    expect(filtered.samplesTruncated).toBe(true);
    expect(filtered.processLocal).toBe(true);
    expect(filtered.candidateTtlMillis).toBe(60_000);
  });
});
