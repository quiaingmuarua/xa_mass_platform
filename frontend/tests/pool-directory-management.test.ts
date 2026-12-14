import ElementPlus, { ElMessageBox } from "element-plus";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createApp, h, nextTick, type App } from "vue";
import { createMemoryHistory, createRouter } from "vue-router";
import { consoleIdentity } from "@/console-identity";
import { developmentAccessKey } from "@/development-users";
import { runtimeViewerConfigKey } from "@/runtime-context";
import {
  createPoolDirectorySource,
  resetMockPoolDirectory,
  setMockPoolInUse,
  type CreatePoolPayload
} from "@/runtime-viewer/pool-directory";
import type { RuntimeViewerConfig } from "@/runtime-viewer/types";
import { workerPoolFixedWindowSchema } from "@/runtime-viewer/worker-pool-observation";
import PoolEditorDrawer from "@/components/PoolEditorDrawer.vue";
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

function findInput(testId: string): HTMLInputElement {
  const el = document.body.querySelector(`[data-testid="${testId}"]`);
  const input =
    el instanceof HTMLInputElement
      ? el
      : (el?.querySelector<HTMLInputElement>("input") ?? null);
  expect(input, `expected input for data-testid="${testId}"`).not.toBeNull();
  return input!;
}

function setInputValue(testId: string, value: string): void {
  const input = findInput(testId);
  input.value = value;
  input.dispatchEvent(new Event("input"));
}

async function mountWithRouter(component: () => ReturnType<typeof h>): Promise<{
  host: HTMLElement;
  router: ReturnType<typeof createRouter>;
}> {
  const host = document.createElement("div");
  document.body.appendChild(host);
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: "/", component: { render: () => h("div") } },
      { path: "/runtime/projects", component: { render: () => h("div") } }
    ]
  });
  await router.push("/");
  await router.isReady();
  mountedApp = createApp({ render: component });
  mountedApp.use(ElementPlus);
  mountedApp.use(router);
  mountedApp.provide(runtimeViewerConfigKey, MOCK_CONFIG);
  mountedApp.mount(host);
  return { host, router };
}

describe("Pool Instance Directory & PoolEditorDrawer", () => {
  beforeEach(() => {
    resetMockPoolDirectory();
    consoleIdentity.logout();
  });

  afterEach(() => {
    mountedApp?.unmount();
    mountedApp = undefined;
    document.body.replaceChildren();
    consoleIdentity.logout();
    vi.restoreAllMocks();
  });

  it("shows Pool Directory card with create/delete controls for admin and hides mutations for operator", async () => {
    await consoleIdentity.login(developmentAccessKey("1000"));
    const { host } = await mountWithRouter(() => h(WorkerPoolView));
    await flushUi();

    const dirCard = host.querySelector('[data-testid="pool-directory-card"]');
    expect(dirCard).not.toBeNull();
    expect(dirCard!.textContent).toContain("ANY · WINDOW · TARGET · QUALITY");
    expect(dirCard!.textContent).toContain("动态实例 1 / 64");
    expect(dirCard!.textContent).toContain("high-quality-demo");
    expect(dirCard!.textContent).toContain("评分 qualityScore ∈ [80, 100]");
    expect(
      host.querySelector('[data-testid="worker-pool-table"]')?.textContent
    ).toContain("质量阈值：qualityScore ∈ [80, 100]");
    expect(host.querySelector('[data-testid="pool-create-open"]')).not.toBeNull();
    expect(
      host.querySelector('[data-testid="delete-pool-high-quality-demo"]')
    ).not.toBeNull();
    expect(host.querySelector('[data-testid="delete-pool-any"]')).toBeNull();

    mountedApp?.unmount();
    mountedApp = undefined;
    document.body.replaceChildren();

    await consoleIdentity.login(developmentAccessKey("1001"));
    const { host: opHost } = await mountWithRouter(() => h(WorkerPoolView));
    await flushUi();
    expect(opHost.querySelector('[data-testid="pool-create-open"]')).toBeNull();
    expect(
      opHost.querySelector('[data-testid="delete-pool-high-quality-demo"]')
    ).toBeNull();
  });

  it("compiles QUALITY, WINDOW, ANY, and combined TARGET payloads and validates errors in PoolEditorDrawer", async () => {
    const submitted: CreatePoolPayload[] = [];
    await mountWithRouter(() =>
      h(PoolEditorDrawer, {
        modelValue: true,
        supportedTypes: ["ANY", "WINDOW", "TARGET", "QUALITY"],
        existingPoolNames: ["any"],
        existingFunctionNames: ["worker.any"],
        knownGroupIds: ["g1"],
        saving: false,
        serverError: "",
        onSubmit: (payload: CreatePoolPayload) => submitted.push(payload)
      })
    );
    await flushUi();

    // 1. Default QUALITY type -> invalid maxScore < minScore blocked locally
    setInputValue("pool-editor-name", "tier-gold");
    setInputValue("pool-editor-quality-min", "90");
    setInputValue("pool-editor-quality-max", "80");
    await flushUi();

    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-editor-submit"]')!
      .click();
    await flushUi();
    expect(submitted).toHaveLength(0);
    expect(
      document.body.querySelector('[data-testid="pool-editor-local-error"]')
        ?.textContent
    ).toContain("maxScore");

    // Fix maxScore -> valid QUALITY submit
    setInputValue("pool-editor-quality-max", "100");
    await flushUi();
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-editor-submit"]')!
      .click();
    await flushUi();
    expect(submitted).toEqual([
      {
        poolName: "tier-gold",
        type: "QUALITY",
        workerGroupIds: ["g1"],
        spec: {
          scoreProperty: "qualityScore",
          minScore: 90,
          maxScore: 100
        }
      }
    ]);

    // 2. Switch to ANY and submit
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-type-ANY"]')!
      .click();
    await flushUi();
    setInputValue("pool-editor-name", "general-workers");
    await flushUi();
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-editor-submit"]')!
      .click();
    await flushUi();
    expect(submitted[1]).toEqual({
      poolName: "general-workers",
      type: "ANY",
      workerGroupIds: ["g1"],
      spec: {}
    });

    // 3. Switch to WINDOW and submit
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-type-WINDOW"]')!
      .click();
    await flushUi();
    setInputValue("pool-editor-name", "reg-window");
    setInputValue("pool-editor-window-ts", "regAt");
    setInputValue("pool-editor-window-cnt", "regCnt");
    await flushUi();
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-editor-submit"]')!
      .click();
    await flushUi();
    expect(submitted[2]).toEqual({
      poolName: "reg-window",
      type: "WINDOW",
      workerGroupIds: ["g1"],
      spec: {
        timestampProperty: "regAt",
        countProperty: "regCnt",
        windowMillis: 60_000,
        maxCount: 10
      }
    });

    // 4. Switch to TARGET with default dimension + cooldown
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-type-TARGET"]')!
      .click();
    await flushUi();
    setInputValue("pool-editor-name", "cn-target");
    document.body
      .querySelector<HTMLElement>(
        '[data-testid="pool-editor-multi-value-0"] .el-switch__core'
      )!
      .click();
    setInputValue("pool-editor-target-cooldown", "checkCooldownUntil");
    await flushUi();
    document.body
      .querySelector<HTMLButtonElement>('[data-testid="pool-editor-submit"]')!
      .click();
    await flushUi();
    expect(submitted[3]).toEqual({
      poolName: "cn-target",
      type: "TARGET",
      workerGroupIds: ["g1"],
      spec: {
        dimensions: [
          {
            name: "country",
            source: "worker",
            propertyKey: "country",
            required: true,
            multiValue: true
          }
        ],
        cooldownUntilProperty: "checkCooldownUntil"
      }
    });
  });

  it("handles delete confirmation, 18020 POOL_IN_USE link to Projects, and successful removal", async () => {
    await consoleIdentity.login(developmentAccessKey("1000"));
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    setMockPoolInUse("high-quality-demo", true);

    const { host, router } = await mountWithRouter(() => h(WorkerPoolView));
    await flushUi();

    // Blocked by 18020 POOL_IN_USE -> shows error and jump-to-Projects link
    host
      .querySelector<HTMLButtonElement>(
        '[data-testid="delete-pool-high-quality-demo"]'
      )!
      .click();
    await flushUi();
    expect(
      host.querySelector('[data-testid="pool-directory-error"]')?.textContent
    ).toContain("high-quality-demo");
    const gotoBtn = host.querySelector<HTMLButtonElement>(
      '[data-testid="pool-goto-projects"]'
    );
    expect(gotoBtn).not.toBeNull();
    gotoBtn!.click();
    await vi.waitFor(() => {
      expect(router.currentRoute.value.path).toBe("/runtime/projects");
    });

    // Once unbound, deletion succeeds and removes from directory
    setMockPoolInUse("high-quality-demo", false);
    host
      .querySelector<HTMLButtonElement>(
        '[data-testid="delete-pool-high-quality-demo"]'
      )!
      .click();
    await flushUi();
    expect(
      host.querySelector('[data-testid="pool-directory-notice"]')?.textContent
    ).toContain("已删除 Pool 实例 high-quality-demo");
    expect(
      host.querySelector('[data-testid="pool-directory-table"]')?.textContent
    ).not.toContain("high-quality-demo");
  });

  it("accepts dynamic WINDOW pools with empty feedback messageEvents in observation schema", async () => {
    const parsed = workerPoolFixedWindowSchema.parse({
      poolName: "dyn-window",
      functionName: "pool.dyn-window",
      timestampProperty: "at",
      countProperty: "cnt",
      windowMillis: 60_000,
      maxCount: 5,
      feedback: {
        observationEventName: "worker.assigned",
        messageEvents: []
      }
    });
    expect(parsed.feedback.messageEvents).toEqual([]);

    const source = createPoolDirectorySource(MOCK_CONFIG);
    const created = await source.create({
      poolName: "dyn-window",
      type: "WINDOW",
      workerGroupIds: ["app-a-sim"],
      spec: {
        timestampProperty: "at",
        countProperty: "cnt",
        windowMillis: 60_000,
        maxCount: 5
      }
    });
    expect(created.functionName).toBe("pool.dyn-window");
  });
});
