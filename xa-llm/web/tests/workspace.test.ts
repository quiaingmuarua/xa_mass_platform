import { afterEach, describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { createApp, nextTick } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { llmIdentity } from "@/llm/identity";
import { siteRoutes } from "@/llm/router";
import { chatSessionKey, createChatSession } from "@/llm/chat/session";
import type { ChatSource } from "@/llm/chat/source";
import { previewUsage, sampleCalls } from "@/llm/usage/preview";
import { demoKey } from "@/llm/preview/key";
import { createDemo, type Demo } from "@/llm/preview/data";
import Workspace from "@/llm/LlmWorkspace.vue";
import {
  alignment,
  configurationSchema,
  createObservations,
  modelBuckets,
  observationSource,
  providerSupply,
  type Configuration
} from "@/llm/shared/observations";
import type { WorkerGroupBindings } from "@/runtime-viewer/worker-group-bindings";
import type { WorkerPoolObserveResponse } from "@/runtime-viewer/worker-pool-observation";

import type { WorkerNetworkObservation } from "@/worker-status/types";
import type { WorkerView } from "@/runtime-viewer/types";

vi.mock(import("@/llm/shared/observations"), async (importOriginal) => ({
  ...(await importOriginal()),
  observationSource: vi.fn()
}));

const group = "chat-workers";
const models = ["small", "large"];
const catalog = {
  models,
  playgroundModels: models,
  defaultModel: "small",
  aliases: { small: ["claude-sonnet-5"] },
  modelProviders: { small: "ExampleMaker" }
};
const config: Configuration = {
  projectId: "chat",
  workerGroupId: group,
  eventCode: "turn",
  defaultModel: "small",
  poolName: "target",
  candidateCount: 32,
  providerAffinity: false,
  maxActiveSessions: 256,
  maxRequestBytes: 262144,
  maxInflightInputBytes: 16777216,
  executionLeaseMillis: 60000,
  models: models.map((modelId) => ({
    modelId,
    queryFunction: "worker.model",
    target: { model: [modelId] },
    allowed: true,
    restricted: false,
    codingOnly: false
  }))
};
const now = "2026-12-12T20:00:00Z";
const rows = Array.from({ length: 6 }, (_, i) => ({
  workerId: "w" + i,
  workerGroupId: group,
  endpointManagerId: "endpoint",
  workerProperties: {
    "chat.models": JSON.stringify([i % 3 === 2 ? "large" : "small"]),
    clientWorkerKey: "key-" + i
  },
  platformProperties: {}
}));
const sample = {
  workerGroupId: group,
  sampleLimit: 100,
  sampledCount: 6,
  returnedCount: 6,
  unreadableCount: 0,
  generatedAt: now,
  workers: rows
};
const bindings: WorkerGroupBindings = {
  workerGroupId: group,
  workerGroup: { workerGroupId: group, eventCodes: ["turn"], attributes: {} },
  projects: [{ projectId: "chat" }],
  matching: {
    pools: ["target"],
    functions: [{ name: "worker.model", poolName: "target" }]
  },
  targetPools: [
    {
      poolName: "target",
      functionName: "worker.model",
      fixedWindow: null,
      cooldownUntilProperty: null,
      dimensions: [
        {
          name: "model",
          source: "worker",
          propertyKey: "chat.models",
          required: true,
          multiValue: true
        }
      ]
    }
  ],
  fixedWindowPools: [],
  feedbackProjections: [],
  readAt: now
};
const candidate = {
  bucketKey: "opaque",
  workerId: "w1",
  admittedAt: now,
  ready: true,
  expiredPending: false,
  availableAt: null,
  ttlRemainingMillis: 352
};
const pool: WorkerPoolObserveResponse = {
  poolKind: "target_pool",
  queryFunctions: ["worker.model"],
  fixedWindow: null,
  targetPool: null,
  candidateTtlMillis: 60000,
  summary: {
    bucketCount: 1,
    totalEntries: 2,
    readyEntries: 1,
    deferredEntries: 0,
    expiredPendingEntries: 1,
    remainingCapacity: 98
  },
  qualification: {
    evaluated: 2,
    admittedReady: 2,
    admittedDeferred: 0,
    skippedMissingDimension: 0,
    skippedWindowLimit: 0,
    skippedQualityThreshold: 0,
    skippedLongCooldown: 0,
    skippedMalformed: 0,
    capacityRefused: 0
  },
  workerGroupId: group,
  poolName: "target",
  observedAt: now,
  processLocal: true,
  buckets: [
    {
      bucketKey: "opaque",
      dimensions: { model: JSON.stringify(["small"]) },
      totalEntries: 2,
      readyEntries: 1,
      deferredEntries: 0,
      expiredPendingEntries: 1
    }
  ],
  samples: [
    candidate,
    { ...candidate, ready: false, expiredPending: true, ttlRemainingMillis: 0 }
  ],
  bucketsTruncated: false,
  samplesTruncated: true
};
function replicaRow(
  hostKey: string,
  providerId: string,
  ordinal: string,
  capabilities: string[]
): WorkerView {
  return {
    ...rows[0],
    workerId: [hostKey, providerId, ordinal].join("-"),
    workerProperties: {
      "llm.hostKey": hostKey,
      "llm.providerId": providerId,
      "llm.replica": ordinal,
      "chat.models": JSON.stringify(capabilities)
    }
  };
}
const seven = [
  ...["3", "2", "1"].map((n) => replicaRow("host-a", "p1", n, ["small", "large"])),
  ...["2", "1"].flatMap((n) => [
    replicaRow("host-a", "p2", n, ["small"]),
    replicaRow("host-b", "p1", n, ["small"])
  ])
];
function source(workers: WorkerView[] = rows) {
  return {
    configuration: vi.fn(async () => config),
    preview: vi.fn(async () => ({
      ...sample,
      workers,
      returnedCount: workers.length,
      sampledCount: workers.length
    })),
    bindings: vi.fn(async () => bindings),
    pool: vi.fn(async () => pool),
    network: vi.fn(
      async (): Promise<WorkerNetworkObservation[]> =>
        workers.map((row, i) => ({
          ...row,
          state: i < 3 ? ("connected" as const) : ("unknown" as const),
          readAt: now
        }))
    ),
    scheduling: vi.fn(async () =>
      workers.map((row, i) => ({
        ...row,
        state: i < 3 ? ("hot-score-overdue" as const) : ("recovery" as const),
        readAt: now
      }))
    )
  };
}

describe("XA LLM model observations", () => {
  it("accepts old, default and extended Messages limits within the aggregate budget", () => {
    for (const bytes of [262144, 4194304, 33554432, 33554433]) {
      const limits = {
        ...config,
        maxRequestBytes: bytes,
        maxInflightInputBytes: 67108864
      };
      expect(configurationSchema.safeParse(limits).success).toBe(bytes <= 33554432);
    }
    expect(
      configurationSchema.safeParse({
        ...config,
        maxRequestBytes: 33554432,
        maxInflightInputBytes: 33554431
      }).success
    ).toBe(false);
  });

  it("counts distinct channels once per host-scoped Provider and never by model", () => {
    const group = providerSupply({
      loading: false,
      errors: [],
      sample: { ...sample, workers: [...seven, seven[1], rows[1]] }
    });
    expect(group.hosts).toEqual(["host-a", "host-b"]);
    expect(group.providers.map((p) => [p.host, p.id, p.channels])).toEqual([
      ["host-a", "p1", 3],
      ["host-a", "p2", 2],
      ["host-b", "p1", 2]
    ]);
    expect([...group.providers[0].models]).toEqual(["small", "large"]);
    expect(group.unassigned).toBe(1);
    expect(group.providers[0].connected).toBeUndefined();
  });
  it("keeps large channel collections compact and handles incomplete coordinates", () => {
    const workers = Array.from({ length: 1000 }, (_, i) =>
      replicaRow("lab", "p", String(i + 1), i % 2 ? ["a", "b"] : ["b", "a"])
    );
    const group = providerSupply({
      loading: false,
      errors: [],
      sample: {
        ...sample,
        workers: [
          ...workers,
          replicaRow("lab", "q", "", ["bad//id"]),
          replicaRow("", "p", "1", ["a"])
        ]
      }
    });
    expect(group.providers).toHaveLength(2);
    expect(group.providers[0]).toMatchObject({
      channels: 1000,
      inconsistent: false,
      conflict: false
    });
    expect(group.providers[1].models.size).toBe(0);
    expect(group.unassigned).toBe(1);
  });
  it("includes all matching candidate buckets", () => {
    const overlapping = {
      ...pool,
      buckets: [
        ...pool.buckets,
        {
          ...pool.buckets[0],
          bucketKey: "shared",
          dimensions: { model: JSON.stringify(["large", "small"]) }
        }
      ]
    };
    expect(modelBuckets(overlapping, config.models[0]).map((b) => b.bucketKey)).toEqual(
      ["opaque", "shared"]
    );
  });
  it("matches opaque bucket identities via dimensions and checks actual bindings", () => {
    expect(modelBuckets(pool, config.models[0])[0]?.bucketKey).toBe("opaque");
    expect(modelBuckets(pool, config.models[1])).toHaveLength(0);
    expect(alignment(config, models, bindings).every((c) => c.ok)).toBe(true);
    expect(
      alignment(config, models).find((c) => c.label === "模型维度")?.ok
    ).toBeUndefined();
    const broken = { ...bindings, workerGroup: null, targetPools: [] };
    expect(
      alignment(config, models, broken)
        .filter((c) => !c.ok)
        .map((c) => c.label)
    ).toEqual(["Worker Group", "执行事件", "模型维度"]);
    expect(
      configurationSchema.safeParse({
        ...config,
        models: [config.models[0], config.models[0]]
      }).success
    ).toBe(false);
  });
  it("isolates failed axes and suppresses late and disposed reads", async () => {
    const api = source();
    const observed = createObservations(api);
    let finish!: (v: Configuration) => void;
    api.configuration.mockImplementationOnce(
      () =>
        new Promise((r) => {
          finish = r;
        })
    );
    const old = observed.refresh("configuration");
    api.network.mockRejectedValueOnce(new Error());
    await observed.refresh("providers");
    finish(config);
    await old;
    expect(api.bindings).not.toHaveBeenCalled();
    expect(api.pool).not.toHaveBeenCalled();
    expect(observed.state.value.network).toBeUndefined();
    expect(observed.state.value.errors).toEqual(["Adapter 连接"]);
    expect(observed.state.value.scheduling?.size).toBe(6);
    const pending = observed.refresh("scheduling");
    observed.clear();
    await pending;
    expect(observed.state.value).toEqual({ loading: false, errors: [] });
  });
});

let release: (() => void) | undefined;
afterEach(() => {
  release?.();
  release = undefined;
  vi.restoreAllMocks();
});
async function mount(
  view: string,
  observe: boolean | "restricted" = true,
  api = source(),
  stream: ChatSource["stream"] = vi.fn(),
  directory: Awaited<ReturnType<ChatSource["catalog"]>> = catalog,
  role = "operator",
  demo?: Demo
) {
  const host = document.createElement("div");
  const session = createChatSession({
    catalog: async () => directory,
    stream
  });
  const router = createRouter({
    history: createMemoryHistory(),
    strict: true,
    routes: siteRoutes
  });
  vi.spyOn(llmIdentity, "requireCurrent").mockReturnValue({
    userId: "alice",
    displayName: "Alice",
    role,
    projectIds: ["chat"],
    access: {
      id: role,
      label: "Operator",
      taskScope: "own",
      projectScope: "assigned",
      home: "/llm",
      permissions: observe
        ? observe === "restricted"
          ? ["chat.use", "runtime.view", "console.view"]
          : ["chat.use", "runtime.view", "platform.use", "console.view"]
        : ["chat.use"]
    }
  });
  vi.spyOn(llmIdentity, "requireCaller").mockReturnValue({
    userId: "alice",
    role,
    accessKey: "xak_usagetest"
  });
  vi.mocked(observationSource).mockReturnValue(api);
  await router.push("/llm" + view);
  const app = createApp(demo ? RouterView : Workspace)
    .use(router)
    .use(createPinia());
  app.provide(chatSessionKey, session);
  if (demo) app.provide(demoKey, demo);
  app.provide(runtimeViewerConfigKey, { mode: "api", apiBaseUrl: "/api" });
  app.mount(host);
  release = () => {
    app.unmount();
    session.dispose();
  };
  await vi.waitFor(() =>
    expect(
      host.querySelector(".llm-heading, .chat-workspace, .guide, .llm-notice button")
    ).not.toBeNull()
  );
  return { host, api, router, session };
}
it("loads the lifecycle projection only on configuration and displays the held generation", async () => {
  const api = source();
  const lifecycle = {
    enabled: true,
    intervalMillis: 21600000,
    channelId: "project-rpc-llm-one",
    state: "DEFERRED",
    currentTaskId: "rpc-live",
    currentUses: 3,
    otherTaskId: "rpc-old",
    otherUses: 1,
    observedAt: Date.now()
  };
  api.configuration.mockResolvedValueOnce(
    configurationSchema.parse({ ...config, lifecycle })
  );
  const { host } = await mount("/configuration", "restricted", api);
  await vi.waitFor(() => expect(host.textContent).toContain("轮换已推迟"));
  expect(host.textContent).toContain("rpc-live");
  expect(host.textContent).toContain("rpc-old");
  expect(api.configuration).toHaveBeenCalledExactlyOnceWith(
    expect.anything(),
    "lifecycle"
  );
  expect(host.querySelector(".rotation select")).toBeNull();
  for (const bad of [
    { state: "OTHER" },
    { currentUses: -1 },
    { credentials: "forbidden" }
  ]) {
    expect(
      configurationSchema.safeParse({ ...config, lifecycle: { ...lifecycle, ...bad } })
        .success
    ).toBe(false);
  }
});
it("loads model configuration and the source sample without polling network or scheduling on entry", async () => {
  const { host, api, router } = await mount("");
  expect(api.configuration).toHaveBeenCalledTimes(1);
  expect(api.preview).toHaveBeenCalledTimes(1);
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
  await router.push("/llm?view=providers");
  await vi.waitFor(() => expect(host.textContent).toContain("6 个通道缺少"));
  expect(host.querySelectorAll("nav a")).toHaveLength(11);
  for (const key of ["actual-models", "model-providers", "api-providers", "desktop"])
    expect(
      host.querySelector('nav a[href="/llm/providers?tab=' + key + '"]')
    ).toBeNull();
  expect(host.querySelector(".providers a")).toBeNull();
  expect(api.pool).not.toHaveBeenCalled();
  await router.push("/llm?view=scheduling");
  await vi.waitFor(() => expect(host.textContent).toContain("opaque"));
  expect(host.querySelectorAll("tbody tr")).toHaveLength(2);
  expect(host.textContent).toContain("已截断");
  expect(api.bindings).not.toHaveBeenCalled();
  await router.push("/llm?view=configuration");
  await vi.waitFor(() => expect(host.textContent).toContain("一致"));
  expect(host.textContent).toContain("实例会话上限 256");
  for (const limit of [0, 4097, 1.5]) {
    expect(
      configurationSchema.safeParse({ ...config, maxActiveSessions: limit }).success
    ).toBe(false);
  }
  expect(api.preview).toHaveBeenCalledTimes(3);
  expect(host.textContent).toContain("chat.model");
});
it("shows whole-pool stock for a restricted observer without inferring model matches", async () => {
  const api = source();
  api.pool.mockResolvedValue({
    ...pool,
    summary: { ...pool.summary, readyEntries: 2, expiredPendingEntries: 0 },
    buckets: [{ ...pool.buckets[0]!, bucketKey: "#1", dimensions: {} }],
    samples: [{ ...candidate, bucketKey: "#1" }]
  });
  const { host } = await mount(
    "/scheduling",
    "restricted",
    api,
    vi.fn(),
    catalog,
    "model-reviewer"
  );
  await vi.waitFor(() => expect(host.textContent).toContain("已截断"));
  expect(host.textContent).toContain("当前权限无法按模型区分候选");
  expect(host.textContent).not.toContain("匹配到 0");
  expect(host.querySelector(".llm-metrics strong")?.textContent).toBe("2");
  expect(host.querySelector("tbody")?.textContent).toContain("#1");
});

it("distinguishes an empty pool from an unavailable observation for a restricted observer", async () => {
  const api = source();
  api.pool.mockResolvedValueOnce({
    ...pool,
    summary: {
      ...pool.summary,
      bucketCount: 0,
      totalEntries: 0,
      readyEntries: 0,
      expiredPendingEntries: 0
    },
    buckets: [],
    samples: [],
    samplesTruncated: false
  });
  const { host, router } = await mount(
    "/scheduling",
    "restricted",
    api,
    vi.fn(),
    catalog,
    "model-reviewer"
  );
  await vi.waitFor(() => expect(host.textContent).toContain("当前候选池为空"));
  expect(host.querySelector(".llm-metrics strong")?.textContent).toBe("0");
  await router.push("/llm/");
  api.pool.mockRejectedValueOnce(new Error());
  await router.push("/llm/scheduling");
  await vi.waitFor(() => expect(host.textContent).toContain("候选池未观测"));
  expect(host.querySelector(".llm-metrics strong")?.textContent).toBe("—");
  expect(host.textContent).not.toContain("匹配到 0");
});

async function tableView(host: HTMLElement) {
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".services .account")).toHaveLength(3)
  );
  const button = [...host.querySelectorAll("button")].find(
    (b) => b.textContent === "表格"
  )!;
  button.click();
  await nextTick();
}
it("keeps channel filters local and reports inconsistent instance metadata", async () => {
  const sample = seven.map((row, i) => ({
    ...row,
    workerProperties: {
      ...row.workerProperties,
      "llm.apiProvider": i < 3 ? "shared" : "alternate",
      "llm.usageType": "self-hosted"
    }
  }));
  const { host, api } = await mount("?view=providers", true, source(sample));
  await tableView(host);
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".provider-table tbody tr")).toHaveLength(3)
  );
  const channel = host.querySelector<HTMLSelectElement>(
    'select[aria-label="筛选 API 渠道"]'
  )!;
  channel.value = "shared";
  channel.dispatchEvent(new Event("change"));
  await nextTick();
  expect(host.querySelectorAll(".provider-table tbody tr")).toHaveLength(1);
  expect(host.querySelector(".route")?.textContent).toContain("自托管");
  expect(api.preview).toHaveBeenCalledTimes(1);
  sample[1].workerProperties["llm.apiProvider"] = "contradiction";
  const observation = {
    loading: false,
    errors: [],
    sample: {
      workerGroupId: group,
      workers: sample,
      generatedAt: new Date().toISOString(),
      sampleLimit: 100,
      sampledCount: 7,
      returnedCount: 7,
      unreadableCount: 0
    }
  };
  const conflict = providerSupply(observation).providers[0];
  expect(conflict.routeConflict).toBe(true);
  expect(conflict.apiProvider).toBeUndefined();
});

it("shows Providers without disclosing individual channel IDs or reverse lookups", async () => {
  const { host, api, router } = await mount("?view=providers", true, source(seven));
  await tableView(host);
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".provider-table tbody tr")).toHaveLength(3)
  );
  expect(host.textContent).toContain("7 个通道");
  expect(host.textContent).not.toContain(seven[0].workerId);
  expect(host.querySelector(".catalog")).toBeNull();
  expect(host.querySelector(".providers details")).toBeNull();
  const hosts = host.querySelectorAll<HTMLButtonElement>(".host-tabs button");
  hosts[2].click();
  await nextTick();
  expect(host.querySelectorAll(".provider-table tbody tr")).toHaveLength(1);
  expect(host.querySelector(".host-key")?.textContent).toBe("host-b");
  hosts[0].click();
  const search = host.querySelector<HTMLInputElement>("input[type=search]")!;
  for (const q of ["HOST-B", "p2", "large"]) {
    search.value = q;
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(host.querySelectorAll(".provider-table tbody tr")).toHaveLength(1);
  }
  for (const read of [api.configuration, api.preview, api.network, api.scheduling])
    expect(read).toHaveBeenCalledTimes(1);
  expect(api.pool).not.toHaveBeenCalled();
  await router.push("/llm");
  expect(host.querySelector(".catalog")!.textContent).not.toContain("host-a");
  await vi.waitFor(() => expect(api.preview).toHaveBeenCalledTimes(2));
});
it("distinguishes local routes from remote connections and flags mixed identities", async () => {
  const local = { ...seven[0], endpointManagerId: "system-builtin", workerId: "w1" };
  const remote = seven[4];
  const api = source([local, remote]);
  const { host, router } = await mount("", true, api);
  await vi.waitFor(() =>
    expect(host.querySelector(".supply")?.textContent).toContain("内置")
  );
  expect(host.querySelector(".supply")?.textContent).toContain("远程");
  expect(api.network).not.toHaveBeenCalled();
  await router.push("/llm/providers");
  await vi.waitFor(() => expect(host.textContent).toContain("不适用"));
  expect(api.network).toHaveBeenCalledWith([remote], expect.anything());
  expect(host.textContent).toContain("远程已连接 1");
  await router.push("/llm/scheduling");
  await vi.waitFor(() => expect(host.textContent).toContain("网络不适用"));
  const conflict = providerSupply({
    loading: false,
    errors: [],
    sample: { ...sample, workers: [local, seven[1]] }
  });
  expect(conflict.providers[0].source).toBe("来源冲突");
  expect(conflict.providers[0].connected).toBeUndefined();
});
it("never asks the network API about a pure built-in sample", async () => {
  const { host, api } = await mount(
    "?view=providers",
    true,
    source(seven.map((w) => ({ ...w, endpointManagerId: "system-builtin" })))
  );
  await vi.waitFor(() => expect(host.textContent).toContain("不适用"));
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).toHaveBeenCalledOnce();
  expect(host.textContent).not.toContain("远程已连接");
});
it("keeps production Provider details read-only across tabs and never loads new samples for links", async () => {
  const { host, router, api } = await mount("?view=providers", true, source(seven));
  await tableView(host);
  await vi.waitFor(() =>
    expect(host.querySelector(".provider-table .actions a")).not.toBeNull()
  );
  const request = vi.spyOn(globalThis, "fetch");
  host.querySelector<HTMLAnchorElement>(".provider-table .actions a")!.click();
  await vi.waitFor(() => expect(host.querySelector(".worker-row")).not.toBeNull());
  expect(host.textContent).toContain(seven[0].workerId);
  expect(
    host.querySelector(".editor,.remove,.preview-actions,#provider-secret")
  ).toBeNull();
  expect(host.textContent).not.toContain("配置并发");
  for (const tab of ["hosts", "overview", "channels", "models", "instances"])
    await router.push("/llm/providers?tab=" + tab);
  for (const read of [api.configuration, api.preview, api.network, api.scheduling])
    expect(read).toHaveBeenCalledOnce();
  expect(request).not.toHaveBeenCalled();
});
it("distinguishes missing, partial and inconsistent supply from access", async () => {
  const workers = [
    seven[0],
    { ...replicaRow("host-a", "p1", "3", ["retired"]), workerId: "other" }
  ];
  const api = source(workers);
  api.preview.mockResolvedValueOnce({
    ...sample,
    workers,
    sampleLimit: 3,
    sampledCount: 3,
    returnedCount: 2,
    unreadableCount: 1
  });
  api.scheduling.mockRejectedValueOnce(new Error());
  const { host, router } = await mount("?view=providers", true, api);
  await vi.waitFor(() => expect(host.textContent).toContain("调度暂时不可用"));
  expect(host.querySelector(".services")?.textContent).toContain("模型声明不一致");
  expect(host.querySelector(".services")?.textContent).toContain("通道编号冲突");
  [...host.querySelectorAll("button")].find((b) => b.textContent === "表格")!.click();
  await nextTick();
  for (const s of [
    "已达采样上限",
    "1 条记录不可读",
    "retired · 未上架",
    "通道编号冲突",
    "模型声明不一致"
  ])
    expect(host.textContent).toContain(s);
  expect(host.querySelector('[data-label="恢复中"]')?.textContent).toBe("—");
  await router.push("/llm");
  expect(host.querySelector(".catalog")!.textContent).not.toContain("retired");
});
it("makes a missing network response different from zero connected Workers", async () => {
  const api = source(seven.slice(0, 6));
  api.network.mockResolvedValueOnce(
    seven.slice(0, 6).map((row) => ({ ...row, state: "disconnected", readAt: now }))
  );
  const { host } = await mount("?view=providers", true, api);
  await vi.waitFor(() => expect(host.textContent).toContain("未观测到已连接"));
  api.network.mockRejectedValueOnce(new Error());
  host.querySelector<HTMLButtonElement>(".llm-heading button")!.click();
  await vi.waitFor(() => expect(host.textContent).toContain("暂时不可用"));
  expect(host.textContent).not.toContain("未观测到已连接");
  api.preview.mockResolvedValueOnce({
    ...sample,
    workers: [],
    returnedCount: 0,
    sampledCount: 0
  });
  host.querySelector<HTMLButtonElement>(".llm-heading button")!.click();
  await vi.waitFor(() => expect(host.textContent).toContain("未观测到可归属"));
  expect(api.network).toHaveBeenCalledTimes(2);

  expect(host.querySelector(".catalog")).toBeNull();
});
it("limits consumers to catalog, usage, guide and Chat, retaining a live stream and draft while switching tabs", async () => {
  let finish!: () => void;
  const { host, router, session, api } = await mount(
    "?view=configuration",
    false,
    source(),
    async (model, _msg, signal, trace, text) => {
      expect(model).toBe("large");
      text("前缀");
      await new Promise<void>((resolve) => {
        finish = resolve;
      });
      expect(signal.aborted).toBe(false);
      trace.workerId = "w2";
    }
  );
  expect(router.currentRoute.value.fullPath).toBe("/llm/");
  expect(host.querySelectorAll("nav a")).toHaveLength(4);
  expect(host.querySelector(".providers, .host-tabs, .editor")).toBeNull();
  expect(host.querySelector(".catalog .maker")?.textContent).toBe("ExampleMaker");
  expect(host.querySelector(".catalog .aliases")?.textContent).toContain(
    "claude-sonnet-5"
  );
  expect(host.querySelectorAll(".catalog .model-card")).toHaveLength(models.length);
  const original = session.current.value;
  original.draft = "测试";
  host.querySelectorAll<HTMLButtonElement>(".primary-action")[1].click();
  await vi.waitFor(() => expect(host.textContent).toContain("复制草稿到新会话"));
  expect(session.current.value).toBe(original);
  Array.from(host.querySelectorAll("button"))
    .find((b) => b.textContent?.includes("复制草稿到新会话"))!
    .click();
  expect(session.current.value).not.toBe(original);
  expect(original.draft).toBe("测试");
  await vi.waitFor(() => expect(router.currentRoute.value.name).toBe("chat"));
  expect(session.current.value.draft).toBe("测试");
  const pending = session.send();
  await nextTick();
  await router.push("/llm");
  expect(session.current.value.turns[0].status).toBe("streaming");
  await router.push("/llm?view=chat");
  expect(host.textContent).toContain("前缀");
  finish();
  await pending;
  expect(session.current.value.turns[0].status).toBe("complete");
  expect(api.configuration).not.toHaveBeenCalled();
  expect(api.preview).not.toHaveBeenCalled();
});

it.each(["playground", "desktop"])(
  "signs only for the original model and resumes %s without sending",
  async (destination) => {
    const demo = createDemo();
    const stream = vi.fn();
    const catalog = await demo
      .source("first", false, false)
      .catalog(new AbortController().signal);
    const path =
      destination === "desktop" ? "/guide?model=deepseek-pro&client=desktop" : "/";
    const { host, router, session, api } = await mount(
      path,
      false,
      source(),
      stream,
      catalog,
      "llm-member",
      demo
    );
    const button = (text: string) =>
      Array.from(host.querySelectorAll("button")).find((b) =>
        b.textContent?.includes(text)
      );
    if (destination === "playground") {
      const card = Array.from(host.querySelectorAll(".model-card")).find((c) =>
        c.textContent?.includes("deepseek-pro")
      )!;
      card.querySelector<HTMLButtonElement>(".primary-action")!.click();
    }
    await vi.waitFor(() => expect(button("为 deepseek-pro 创建 Key")).toBeDefined());
    button("为 deepseek-pro 创建 Key")!.click();
    const radio = (v: string) =>
      host.querySelector<HTMLInputElement>('input[type="radio"][value="' + v + '"]');
    await vi.waitFor(() => expect(radio("gateway")?.disabled).toBe(true));
    expect(button("签发并显示一次")?.disabled).toBe(true);
    radio("direct")!.checked = true;
    radio("direct")!.dispatchEvent(new Event("change"));
    await nextTick();
    expect(button("签发并显示一次")?.disabled).toBe(false);
    host
      .querySelector("#key-assignment")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(button("我已保存，继续")).toBeDefined());
    button("我已保存，继续")!.click();
    await vi.waitFor(() =>
      expect(router.currentRoute.value.name).toBe(
        destination === "desktop" ? "guide" : "chat"
      )
    );
    if (destination === "desktop") {
      expect(router.currentRoute.value.query).toMatchObject({
        model: "deepseek-pro",
        client: "desktop",
        keyId: expect.any(String)
      });
    } else
      expect(session.current.value).toMatchObject({
        model: "deepseek-pro",
        keyId: expect.any(String),
        channel: "direct"
      });
    expect(router.currentRoute.value.fullPath).not.toContain("xllm_");
    expect(stream).not.toHaveBeenCalled();
    expect(api.configuration).not.toHaveBeenCalled();
  }
);
it.each([true, false])(
  "returns from Pi issuance with the original maker scope, with no implicit model (single maker %s)",
  async (limited) => {
    const demo = createDemo();
    const initial = await demo
      .source("first", false, false)
      .catalog(new AbortController().signal);
    const stream = vi.fn();
    const { host, router, api } = await mount(
      "/guide?client=pi" + (limited ? "&maker=DeepSeek" : ""),
      false,
      source(),
      stream,
      initial,
      "llm-member",
      demo
    );
    const click = (text: string) =>
      Array.from(host.querySelectorAll("button"))
        .find((b) => b.textContent?.includes(text))!
        .click();
    await vi.waitFor(() =>
      expect(host.querySelector(".scope .solid-action")).not.toBeNull()
    );
    host.querySelector<HTMLButtonElement>(".scope .solid-action")!.click();
    await vi.waitFor(() => expect(host.querySelector(".maker-grid")).not.toBeNull());
    if (!limited) {
      click("DeepSeek");
      await nextTick();
    }
    const direct = host.querySelector<HTMLInputElement>('input[value="direct"]')!;
    direct.checked = true;
    direct.dispatchEvent(new Event("change"));
    await nextTick();
    host
      .querySelector("#key-assignment")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(host.querySelector(".one-time")).not.toBeNull());
    click("我已保存，继续配置客户端");
    await vi.waitFor(() => expect(host.querySelector(".guide pre")).not.toBeNull());
    expect(router.currentRoute.value.query).toMatchObject({
      client: "pi",
      keyId: expect.any(String)
    });
    expect(router.currentRoute.value.query.maker).toBe(
      limited ? "DeepSeek" : undefined
    );
    expect(router.currentRoute.value.query.model).toBeUndefined();
    const providers = JSON.parse(host.querySelector("pre")!.textContent!).providers;
    expect(providers["xa-llm"].models.map((m: { id: string }) => m.id)).toEqual([
      "deepseek-flash",
      "deepseek-pro"
    ]);
    expect(stream).not.toHaveBeenCalled();
    expect(api.configuration).not.toHaveBeenCalled();
    expect(host.textContent).not.toContain("xllm_");
  }
);
it("respects a pinned key, hides stale output and never expands an empty Pi subset", async () => {
  const demo = createDemo();
  const directory = await demo
    .source("first", false, false)
    .catalog(new AbortController().signal);
  const result = demo.consumer("", "/keys", {
    name: "First",
    assignments: { DeepSeek: "direct", Qwen: "local-qwen" }
  }) as { key: { keyId: string } };
  const first = result.key.keyId;
  demo.consumer("", "/keys", { name: "Second", assignments: { DeepSeek: "gateway" } });
  const { host, router } = await mount(
    "/guide?client=pi",
    false,
    source(),
    vi.fn(),
    directory,
    "llm-member",
    demo
  );
  await vi.waitFor(() => expect(host.textContent).toContain("2 把 Key"));
  expect(host.querySelector("pre")).toBeNull();
  await router.push("/llm/guide?client=pi&model=deepseek-pro&keyId=" + first);
  await vi.waitFor(() =>
    expect(host.querySelector("pre")?.textContent).toContain("deepseek-flash")
  );
  expect(host.querySelector("pre")?.textContent).not.toContain("qwen3");
  const button = (text: string) =>
    Array.from(host.querySelectorAll("button")).find((b) =>
      b.textContent?.includes(text)
    )!;
  button("自定义范围").click();
  await nextTick();
  for (const check of host.querySelectorAll<HTMLInputElement>(".model-row input")) {
    check.checked = false;
    check.dispatchEvent(new Event("change"));
    await nextTick();
  }
  expect(host.querySelector("pre")).toBeNull();
  button("全部模型").click();
  await nextTick();
  expect(host.querySelector("pre")).not.toBeNull();
  demo.consumer("", "/keys/" + first + "/revoke", { revision: 1 });
  button("刷新资格").click();
  await vi.waitFor(() => expect(host.textContent).toContain("已撤销或失效"));
  expect(host.querySelector("pre")).toBeNull();
  expect(router.currentRoute.value.query.keyId).toBe(first);
});
it("keeps copy, alias filtering and model-aware integration samples independent of management reads", async () => {
  const copy = vi.fn(async () => {});
  Object.defineProperty(navigator, "clipboard", {
    configurable: true,
    value: { writeText: copy }
  });
  try {
    const { host, router, api } = await mount("", false, source(), vi.fn(), {
      ...catalog,
      models: ["small", "vendor/long", "large"],
      playgroundModels: ["small", "vendor/long"]
    });
    const search = host.querySelector<HTMLInputElement>("input[type=search]")!;
    search.value = "SONNET";
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(host.querySelectorAll(".catalog .model-card")).toHaveLength(1);
    host.querySelector<HTMLButtonElement>(".aliases button")!.click();
    expect(copy).toHaveBeenCalledWith("claude-sonnet-5");
    host.querySelector<HTMLAnchorElement>(".actions a")!.click();
    await vi.waitFor(() => expect(router.currentRoute.value.query.model).toBe("small"));
    const clients = () =>
      Array.from(host.querySelectorAll<HTMLButtonElement>(".gateway-tabs button"));
    expect(clients()).toHaveLength(5);
    clients()
      .find((c) => c.textContent === "Claude Desktop")!
      .click();
    await vi.waitFor(() => expect(host.textContent).toContain("实际调用 small"));
    await router.push({ path: "/llm", query: { view: "guide", model: "vendor/long" } });
    clients()
      .find((c) => c.textContent === "Pi")!
      .click();
    await vi.waitFor(() => expect(router.currentRoute.value.query.client).toBe("pi"));
    const pi = JSON.parse(host.querySelector("pre")!.textContent!);
    expect(pi.providers["xa-llm"]).toMatchObject({
      api: "anthropic-messages",
      authHeader: true,
      apiKey: "$XA_MASS_API_KEY",
      models: [{ id: "vendor/long" }]
    });
    expect(host.textContent).not.toContain("xak_");
    await router.push("/llm?view=guide&model=large");
    await nextTick();
    expect(clients().map((c) => c.textContent)).toEqual(["Claude Code"]);
    expect(host.textContent).toContain('ANTHROPIC_MODEL="large"');
    expect(api.configuration).not.toHaveBeenCalled();
    expect(api.preview).not.toHaveBeenCalled();
  } finally {
    Reflect.deleteProperty(navigator, "clipboard");
  }
});
it("opens another conversation when a different model is chosen during streaming", async () => {
  let finish!: () => void;
  const stream = vi.fn(async () => {
    await new Promise<void>((resolve) => {
      finish = resolve;
    });
  });
  const { host, router, session } = await mount("?view=chat", false, source(), stream);
  const original = session.current.value;
  original.draft = "in progress";
  const pending = session.send();
  await router.push("/llm");
  host.querySelectorAll<HTMLButtonElement>(".primary-action")[1].click();
  await vi.waitFor(() => expect(session.current.value.model).toBe("large"));
  expect(session.current.value.sessionId).not.toBe(original.sessionId);
  expect(original.model).toBe("small");
  expect(original.turns[0].status).toBe("streaming");
  finish();
  await pending;
  expect(stream).toHaveBeenCalledTimes(1);
  expect(original.turns[0].status).toBe("complete");
});
it.each(["providers", "resources", "unknown", "members"])(
  "normalizes inaccessible or old view %s without reading inventory",
  async (view) => {
    const { host, router, api } = await mount(
      "?view=" + view,
      false,
      source(),
      vi.fn(),
      { models: [], playgroundModels: [], defaultModel: "" }
    );
    expect(router.currentRoute.value.fullPath).toBe("/llm/");
    expect(host.textContent).toContain("暂无已授权模型");
    expect(api.configuration).not.toHaveBeenCalled();
  }
);

it("shows a new member key once without replacing the issuer or fetching the directory", async () => {
  const key = "xak_member_fixture";
  const calls = vi
    .spyOn(globalThis, "fetch")
    .mockResolvedValue(
      Response.json(
        { userId: "bob1", displayName: "Bob", accessKey: key },
        { status: 201 }
      )
    );
  const { host, router } = await mount(
    "?view=members",
    false,
    source(),
    vi.fn(),
    {
      ...catalog,
      canCreateMembers: true,
      memberModels: [],
      memberCodingOnlyModels: []
    },
    "llm-admin"
  );
  expect(host.querySelector(".brand-toggle[aria-label]")).toBeNull();
  expect(host.textContent).toContain("当前没有向新成员开放的模型");
  const inputs = host.querySelectorAll<HTMLInputElement>(".members input");
  inputs[0].value = "bob1";
  inputs[1].value = "Bob";
  inputs.forEach((el) => el.dispatchEvent(new Event("input")));
  await nextTick();
  const form = host.querySelector(".members form")!;
  form.dispatchEvent(new Event("submit"));
  form.dispatchEvent(new Event("submit"));
  await vi.waitFor(() => expect(host.textContent).toContain("成员已创建"));
  expect(calls).toHaveBeenCalledTimes(1);
  const [url, options] = calls.mock.calls[0];
  expect(String(url)).toMatch(/\/api\/v1\/llm\/members$/);
  expect(JSON.parse(String(options?.body))).toEqual({
    userId: "bob1",
    displayName: "Bob"
  });
  expect(new Headers(options?.headers).get("Authorization")).toBe(
    "Bearer xak_usagetest"
  );
  expect(host.textContent).not.toContain(key);
  host.querySelector<HTMLButtonElement>('[aria-label="显示密钥"]')!.click();
  await nextTick();
  expect(host.textContent).toContain(key);
  expect(JSON.stringify(sessionStorage)).not.toContain(key);
  expect(llmIdentity.requireCaller().userId).toBe("alice");
  await router.push("/llm/");
  await router.push("/llm/members");
  expect(host.textContent).not.toContain(key);
  expect(host.querySelector(".members form")).not.toBeNull();
});

it("loads personal usage only on entry and aborts a pending page on departure", async () => {
  const calls = vi
    .spyOn(globalThis, "fetch")
    .mockResolvedValueOnce(Response.json({ enabled: false }));
  const { host, router } = await mount("", false);
  expect(calls).not.toHaveBeenCalled();
  await router.push("/llm?view=usage");
  await vi.waitFor(() => expect(host.textContent).toContain("未启用用量观测"));
  expect(host.textContent).not.toContain("全局使用");
  expect(calls.mock.calls[0][0]).toContain("/api/v1/llm/usage?scope=me&view=recent");
  expect(calls.mock.calls[0][1]?.cache).toBe("no-store");
  calls.mockImplementationOnce(() => new Promise(() => {}));
  host.querySelector<HTMLButtonElement>(".refresh")!.click();
  const signal = calls.mock.calls[1][1]!.signal;
  await router.push("/llm?view=guide");
  expect(signal?.aborted).toBe(true);
});

it("opens only the exact personal Usage record from a shared call link", async () => {
  const record = {
    ...sampleCalls(models)[0],
    provider: "private-host/p1",
    apiProvider: "route"
  };
  const id = record.messageId!;
  const calls = vi
    .spyOn(globalThis, "fetch")
    .mockImplementation(async (url) =>
      Response.json(
        previewUsage(new URL(String(url)).searchParams, true, models, [record])
      )
    );
  const { host, api, router } = await mount(
    "/usage?messageId=" + id + "&scope=global",
    false
  );
  await vi.waitFor(() =>
    expect(host.querySelector(".usage-detail")?.textContent).toContain(id)
  );
  expect(host.querySelector(".usage-detail")?.textContent).not.toContain(
    "实际 Provider"
  );
  expect(calls).toHaveBeenCalledOnce();
  expect(String(calls.mock.calls[0][0])).toContain(
    "scope=me&view=recent&messageId=" + id
  );
  await router.push("/llm/usage?messageId=missing");
  await vi.waitFor(() => expect(host.textContent).toContain("未找到匹配调用"));
  expect(host.querySelector(".usage-detail")).toBeNull();
  expect(api.preview).not.toHaveBeenCalled();
});
it("keeps a missing resource in context without searching outside the current sample", async () => {
  const { api, host, router } = await mount(
    "/providers?tab=instances&host=missing&instance=one",
    "restricted"
  );
  await vi.waitFor(() => expect(host.textContent).toContain("本次样本没有找到该对象"));
  expect(router.currentRoute.value.query).toEqual({ tab: "instances" });
  expect(api.preview).toHaveBeenCalledOnce();
});
it("starts admin usage at me, paginates by cursor and never combines users with personal filters", async () => {
  const calls = vi
    .spyOn(globalThis, "fetch")
    .mockImplementation(async (url) =>
      Response.json(previewUsage(new URL(String(url)).searchParams, true, models))
    );
  const { host, api } = await mount(
    "?view=usage",
    true,
    source(),
    vi.fn(),
    catalog,
    "admin"
  );
  const click = (text: string) =>
    Array.from(host.querySelectorAll("button"))
      .find((b) => b.textContent?.trim() === text)!
      .click();
  await vi.waitFor(() => expect(host.querySelectorAll("tbody tr")).toHaveLength(12));
  expect(calls.mock.calls[0][0]).toContain("scope=me");
  click("下一页");
  await vi.waitFor(() =>
    expect(String(calls.mock.calls.at(-1)?.[0])).toContain("cursor=12")
  );
  click("全局使用");
  await vi.waitFor(() => expect(host.textContent).toContain("用户汇总"));
  click("用户汇总");
  await vi.waitFor(() => expect(host.querySelectorAll("tbody tr")).toHaveLength(3));
  expect(calls.mock.calls.at(-1)?.[0]).toContain("scope=global&view=users");
  click("我的使用");
  await vi.waitFor(() => expect(host.textContent).not.toContain("用户汇总"));
  expect(api.preview).not.toHaveBeenCalled();
});
it.each(["operator", "llm-admin", "admin"])(
  "gates detailed supply and local tools for %s",
  async (role) => {
    const { host, api } = await mount(
      "/providers?tab=hosts",
      true,
      source(),
      vi.fn(),
      catalog,
      role
    );
    await vi.waitFor(() =>
      expect(api.configuration).toHaveBeenCalledWith(
        expect.anything(),
        role === "admin"
      )
    );
    expect(!!host.querySelector(".supply-tools")).toBe(role === "admin");
  }
);
it("locates differences on the observed Worker while preserving the shared configured capacity", async () => {
  const w = replicaRow("east", "first", "3", ["small"]);
  const { inventory } = await import("../src/resources/inventory");
  const inv = inventory(
    { loading: false, errors: [], sample: { ...sample, workers: [w, w] } },
    [
      {
        schemaVersion: 1,
        deployment: "remote",
        hostKey: "east",
        capturedAt: "2026-01-01T00:00:00Z",
        apiProviders: {
          gateway: { authentication: "bearer", modelMapping: { big: "vendor/big" } }
        },
        providers: {
          first: {
            models: ["big"],
            apiProvider: "gateway",
            usageType: "subscription",
            maxParallel: 2,
            credentialConfigured: true
          }
        }
      }
    ]
  );
  expect(inv.hosts.get("east")?.samples).toBe(1);
  expect(inv.differences.get(w.workerId)?.join()).toMatch(
    /渠道.*使用类型.*模型.*副本序号/
  );
  expect(inv.models.get("small")?.budget).toBe(0);
  expect(inv.models.get("big")?.budget).toBe(2);
  expect(inv.models.get("big")?.samples).toBe(0);
});

it("keeps an empty managed Host actionable and stops at a stale reference without asking for an upstream key", async () => {
  const writes: string[] = [];
  const channel = {
    displayName: "Vendor",
    addressMode: "fixed",
    authentication: "bearer",
    endpoint: "https://vendor.example.com/v1/messages",
    definitionRevision: 7,
    modelMapping: { small: "vendor/small" }
  };
  const directory = {
    schemaVersion: 1,
    revision: 14,
    modelProviders: { Maker: { displayName: "Maker" } },
    actualModels: { small: { modelProvider: "Maker" } },
    apiProviders: { vendor: channel }
  };
  const online = {
    hostKey: "main",
    available: true,
    revision: 2,
    capturedAt: now,
    apiProviders: {},
    providers: {}
  };
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url, options) => {
    const path = String(url);
    if (options?.method === "POST") {
      writes.push(path);
      expect(JSON.parse(String(options.body))).toEqual({
        revision: 2,
        id: "vendor",
        definitionId: "vendor",
        definitionRevision: 7
      });
      return Response.json({ code: "revision_conflict" }, { status: 409 });
    }
    return Response.json(path.endsWith("/definitions") ? directory : online);
  });
  const { host } = await mount(
    "?view=providers",
    true,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin"
  );
  const find = (text: string) =>
    [...host.querySelectorAll("button")].find((b) => b.textContent?.includes(text));
  await vi.waitFor(() => expect(find("接入 Provider")?.disabled).toBe(false));
  find("接入 Provider")!.click();
  await vi.waitFor(() => expect(find("Vendor")).toBeDefined());
  find("Vendor")!.click();
  const next = async () => {
    await vi.waitFor(() =>
      expect(host.querySelector("#register-service")).not.toBeNull()
    );
    host
      .querySelector("#register-service")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await nextTick();
  };
  await next();
  expect(writes).toEqual([]);
  await next();
  await vi.waitFor(() => expect(host.textContent).toContain("配置已由其他操作更新"));
  await next();
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatch(/\/supply\/channels\/reference$/);
  expect(host.querySelector("input[type=password]")).toBeNull();
});
it("groups definitions once, retains empty makers and unassigned models and honours both detail links", async () => {
  const directory = {
    schemaVersion: 1,
    revision: 0,
    modelProviders: {
      alpha: { displayName: "Maker One" },
      beta: { displayName: "Maker Two" }
    },
    actualModels: {
      small: { modelProvider: "alpha" },
      large: {},
      extra: { modelProvider: "alpha", displayName: "Future" }
    },
    apiProviders: {}
  };
  const fetch = vi
    .spyOn(globalThis, "fetch")
    .mockImplementation(async (url) =>
      String(url).endsWith("/definitions")
        ? new Response(JSON.stringify(directory))
        : new Response(null, { status: 404 })
    );
  const { host, router } = await mount("", true, source(), vi.fn(), catalog, "admin");
  await router.push("/llm/providers?tab=model-providers");
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".maker-section")).toHaveLength(3)
  );
  const group = () => host.querySelector('.maker-section[aria-label="Maker One"]')!;
  expect(group().querySelectorAll(".model")).toHaveLength(2);
  expect(
    host.querySelector('.maker-section[aria-label="Maker Two"]')?.textContent
  ).toContain("尚未登记模型");
  expect(
    host.querySelector('.maker-section[aria-label="未归属厂商"]')?.textContent
  ).toContain("large");
  const before = fetch.mock.calls.length;
  group().querySelector<HTMLButtonElement>(".toggle")!.click();
  await nextTick();
  expect(group().querySelectorAll(".model")).toHaveLength(0);
  const input = host.querySelector<HTMLInputElement>(".def-tools input")!;
  input.value = "future";
  input.dispatchEvent(new Event("input"));
  await nextTick();
  expect(group().querySelectorAll(".model")).toHaveLength(1);
  await router.push("/llm/providers?tab=model-providers&definition=alpha");
  await vi.waitFor(() => expect(host.textContent).toContain("修改模型厂商"));
  await router.push("/llm/providers?tab=actual-models&definition=extra");
  await vi.waitFor(() => expect(host.textContent).toContain("修改实际模型"));
  await router.push("/llm/providers?tab=actual-models");
  expect(host.querySelector<HTMLInputElement>(".def-tools input")?.value).toBe(
    "future"
  );
  group().querySelector<HTMLButtonElement>(".add")!.click();
  await vi.waitFor(() =>
    expect(
      host.querySelector<HTMLSelectElement>(".definition-form select")?.value
    ).toBe("alpha")
  );
  expect(fetch.mock.calls).toHaveLength(before);
});
it("allows independent definitions without an online Host only to a platform administrator", async () => {
  const calls = vi.fn(async (raw: string) =>
    raw.endsWith("/definitions")
      ? new Response(
          JSON.stringify({
            schemaVersion: 1,
            revision: 0,
            modelProviders: {},
            actualModels: {},
            apiProviders: {}
          })
        )
      : new Response(null, { status: 404 })
  );
  vi.spyOn(globalThis, "fetch").mockImplementation((url) => calls(String(url)));
  const { host, router } = await mount("", true, source(), vi.fn(), catalog, "admin");
  await router.push("/llm/providers?tab=api-providers");
  await vi.waitFor(() => expect(host.textContent).toContain("新建全局 API 渠道"));
  expect(host.querySelectorAll("nav a")).toHaveLength(14);
  expect(
    host.querySelector('nav a[href="/llm/providers?tab=model-providers"]')
  ).toBeNull();
  for (const key of ["actual-models", "api-providers", "desktop"])
    expect(
      host.querySelector('nav a[href="/llm/providers?tab=' + key + '"]')
    ).not.toBeNull();
  expect(calls.mock.calls.some(([url]) => url.endsWith("/supply/definitions"))).toBe(
    true
  );
  expect(host.textContent).not.toContain("接入 Provider");
});
