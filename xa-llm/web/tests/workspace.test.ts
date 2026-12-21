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
import { previewObservations } from "@/llm/preview";
import { remoteDirectory, filterHosts } from "@/llm/resources/hostDirectory";
import { demoKey } from "@/llm/preview/key";
import { createDemo, type Demo } from "@/llm/preview/data";
// Load the lazy workspace during file setup. Mount RouterView for real navigation guards.
import "@/llm/LlmWorkspace.vue";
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
    expect(group.providers[0]).not.toHaveProperty("connected");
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
    await observed.refresh("scheduling");
    finish(config);
    await old;
    expect(api.bindings).not.toHaveBeenCalled();
    expect(api.pool).toHaveBeenCalledOnce();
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
  const app = createApp(RouterView).use(router).use(createPinia());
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
  await vi.waitFor(() => expect(host.textContent).toContain("6 条记录缺少"));
  expect(host.querySelectorAll(".gateway-side nav a")).toHaveLength(9);
  expect(
    [...host.querySelectorAll('.gateway-side a[href*="providers"]')].map((a) =>
      a.textContent?.trim()
    )
  ).toEqual(["资源总览", "Provider 管理"]);
  for (const key of ["actual-models", "model-providers", "api-providers", "desktop"])
    expect(
      host.querySelector('nav a[href="/llm/providers?tab=' + key + '"]')
    ).toBeNull();
  expect(host.querySelector(".account-link")).toBeNull();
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

async function groupedServices(host: HTMLElement) {
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".services .account")).toHaveLength(3)
  );
  expect(host.querySelector(".host-tabs,.provider-table,.remote-hosts")).toBeNull();
}
it("opens one row per remote Host and scopes repeated channel and account links to that Host", async () => {
  const sample = seven.map((row) => ({
    ...row,
    workerProperties: { ...row.workerProperties, "llm.apiProvider": "shared" }
  }));
  const { host, api, router } = await mount(
    "/providers?tab=hosts",
    true,
    source(sample)
  );
  await vi.waitFor(() => expect(host.querySelectorAll(".host-line")).toHaveLength(2));
  expect(host.querySelector(".instance")).toBeNull();
  expect(host.querySelector(".services")).toBeNull();
  const second = host.querySelector('[aria-label="host-b"]')!;
  second.querySelector<HTMLButtonElement>(".expand-host")!.click();
  await nextTick();
  expect(host.querySelectorAll(".instance")).toHaveLength(1);
  expect(second.querySelector(".account-link")?.getAttribute("href")).toBe(
    "/llm/providers?tab=instances&host=host-b&instance=p1"
  );
  second.querySelector<HTMLAnchorElement>(".channel")!.click();
  await vi.waitFor(() =>
    expect(router.currentRoute.value.query).toMatchObject({
      tab: "channels",
      host: "host-b",
      channel: "shared"
    })
  );
  expect(
    host.querySelector('.resource-views [aria-current="page"]')?.textContent?.trim()
  ).toBe("远程 Host");
  await router.push("/llm/providers?tab=instances");
  expect(host.querySelector(".remote-hosts")).toBeNull();
  await router.push("/llm/providers?tab=hosts");
  expect(host.querySelector('[aria-label="host-b"] .instance')).not.toBeNull();
  expect(api.preview).toHaveBeenCalledOnce();
});
it("pages remote Hosts, exposes only matching instances and preserves each task across view changes", async () => {
  const demo = createDemo();
  demo.reset("fleet");
  const sample = await previewObservations(demo.data.value).preview(
    group,
    new AbortController().signal
  );
  const api = source(sample.workers);
  const { host, router } = await mount(
    "/providers?tab=hosts",
    true,
    api,
    vi.fn(),
    catalog,
    "admin",
    demo
  );
  await vi.waitFor(() => expect(host.textContent).toContain("30 台 Host · 200 个实例"));
  const click = async (label: string) => {
    const button = [...host.querySelectorAll("button")].find((b) =>
      b.textContent?.includes(label)
    );
    expect(button).toBeDefined();
    button!.click();
    await nextTick();
  };
  expect(host.querySelectorAll(".host")).toHaveLength(20);
  expect(host.querySelectorAll(".instance")).toHaveLength(0);
  expect(host.querySelector(".remote-hosts")?.textContent).not.toMatch(
    /添加账号|编辑账号|Worker|换 Key/
  );
  await click("下一页");
  expect(host.querySelectorAll(".host")).toHaveLength(10);
  const search = async (q: string) => {
    const input = host.querySelector<HTMLInputElement>(
      'input[aria-label="搜索远程资源"]'
    )!;
    input.value = q;
    input.dispatchEvent(new Event("input"));
    await nextTick();
  };
  await search("subscription-01");
  expect(host.querySelectorAll(".host")).toHaveLength(14);
  expect(host.querySelectorAll(".instance")).toHaveLength(14);
  await search("east-node-07 deepseek-pro");
  expect(host.querySelectorAll(".host")).toHaveLength(1);
  expect(host.querySelector(".host")?.textContent).toContain("仅有声明");
  expect(host.querySelector(".account-link")?.textContent).toContain("subscription-01");
  await router.push("/llm/providers?tab=instances");
  await nextTick();
  expect(host.querySelector(".remote-hosts")).toBeNull();
  expect(host.querySelectorAll(".account")).toHaveLength(3);
  expect(host.querySelector(".providers")?.textContent).toContain("添加账号");
  await router.push("/llm/providers?tab=hosts");
  await nextTick();
  expect(
    host.querySelector<HTMLInputElement>('input[aria-label="搜索远程资源"]')?.value
  ).toBe("east-node-07 deepseek-pro");
  await click("清除筛选");
  await click("需要关注");
  expect(host.querySelectorAll(".host")).toHaveLength(1);
  expect(host.querySelectorAll(".instance")).toHaveLength(1);
  expect(host.querySelector(".host-key")?.textContent).toContain("north-node-01");
  expect(host.querySelector(".account-link")?.textContent).toContain("subscription-01");
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
  expect(api.preview).toHaveBeenCalledOnce();
});
it("keeps channel filters local and reports inconsistent instance metadata", async () => {
  const sample = seven.map((row, i) => ({
    ...row,
    endpointManagerId: "system-builtin",
    workerProperties: {
      ...row.workerProperties,
      "llm.apiProvider": i < 3 ? "shared" : "alternate",
      "llm.usageType": "self-hosted"
    }
  }));
  const { host, api } = await mount("?view=providers", true, source(sample));
  await groupedServices(host);
  host.querySelector<HTMLButtonElement>(".controls [aria-expanded]")!.click();
  await nextTick();
  const channel = host.querySelector<HTMLSelectElement>(
    'select[aria-label="筛选 API 渠道"]'
  )!;
  channel.value = "shared";
  channel.dispatchEvent(new Event("change"));
  await nextTick();
  expect(host.querySelectorAll(".services .account")).toHaveLength(1);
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

it("finds remote Hosts, models and repeated accounts without per-row inspection requests", async () => {
  const { host, router, api } = await mount("?view=providers", true, source(seven));
  await vi.waitFor(() => expect(host.querySelectorAll(".host")).toHaveLength(2));
  expect(host.textContent).not.toContain(seven[0].workerId);
  expect(
    host.querySelector(".catalog,.worker-row,.services,.remote-hosts details")
  ).toBeNull();
  const search = host.querySelector<HTMLInputElement>("input[type=search]")!;
  for (const [q, count] of [
    ["HOST-B", 1],
    ["p1", 2],
    ["p2", 1],
    ["large", 1],
    ["host-b p1", 1],
    ["host-a unknown", 0]
  ] as const) {
    search.value = q;
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(host.querySelectorAll(".instance")).toHaveLength(count);
  }
  expect(api.configuration).toHaveBeenCalledOnce();
  expect(api.preview).toHaveBeenCalledOnce();
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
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
  await vi.waitFor(() =>
    expect(host.querySelector(".services .account")).not.toBeNull()
  );
  expect(host.querySelector(".remote-hosts")).toBeNull();
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
  await router.push("/llm/providers?tab=hosts");
  expect(host.querySelectorAll(".host")).toHaveLength(1);
  expect(host.querySelector(".services")).toBeNull();
  await router.push("/llm/scheduling");
  await vi.waitFor(() => expect(host.textContent).toContain("网络不适用"));
  expect(api.network).toHaveBeenCalledWith([remote], expect.anything());
  const conflict = providerSupply({
    loading: false,
    errors: [],
    sample: { ...sample, workers: [local, seven[1]] }
  });
  expect(conflict.providers[0].source).toBe("来源冲突");
  expect(conflict.providers[0]).not.toHaveProperty("connected");
});
it("never asks the network API about a pure built-in sample", async () => {
  const { host, api } = await mount(
    "?view=providers",
    true,
    source(seven.map((w) => ({ ...w, endpointManagerId: "system-builtin" })))
  );
  await groupedServices(host);
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
  expect(host.textContent).not.toContain("远程已连接");
});
it("keeps production Provider details read-only across tabs and never loads new samples for links", async () => {
  const { host, router, api } = await mount("?view=providers", true, source(seven));
  await vi.waitFor(() => expect(host.querySelector(".expand-host")).not.toBeNull());
  host.querySelector<HTMLButtonElement>(".expand-host")!.click();
  await nextTick();
  const request = vi.spyOn(globalThis, "fetch");
  host.querySelector<HTMLAnchorElement>(".account-link")!.click();
  await vi.waitFor(() =>
    expect(host.querySelector(".xa-detail .detail-facts")).not.toBeNull()
  );
  expect(host.querySelector(".worker-row")).toBeNull();
  expect(host.textContent).not.toContain(seven[0].workerId);
  expect(host.textContent).not.toContain("Worker 明细");
  expect(
    host.querySelector(".editor,.remove,.preview-actions,#provider-secret")
  ).toBeNull();
  expect(host.textContent).not.toContain("配置并发");
  for (const tab of ["hosts", "overview", "channels", "models", "instances"]) {
    await router.push("/llm/providers?tab=" + tab);
    await nextTick();
    const overview = tab === "models" || tab === "overview";
    expect(
      host.querySelector('.gateway-side a[aria-current="page"]')?.textContent?.trim()
    ).toBe(overview ? "资源总览" : "Provider 管理");
    if (!overview)
      expect(host.querySelector(".resource-views [aria-current=page]")).not.toBeNull();
  }
  for (const read of [api.configuration, api.preview])
    expect(read).toHaveBeenCalledOnce();
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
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
  const { host, router } = await mount("/providers?tab=hosts", true, api);
  await vi.waitFor(() => expect(host.textContent).toContain("存在差异"));
  host.querySelector<HTMLButtonElement>(".filters [aria-pressed]")!.click();
  await nextTick();
  for (const s of ["已达采样上限", "1 条记录不可读", "retired · 未上架", "需核对"])
    expect(host.textContent).toContain(s);
  expect(host.querySelector(".worker-row")).toBeNull();
  expect(api.scheduling).not.toHaveBeenCalled();
  await router.push("/llm");
  expect(host.querySelector(".catalog")!.textContent).not.toContain("retired");
});
it("distinguishes a missing network response from zero connections only on scheduling", async () => {
  const api = source(seven.slice(0, 6));
  api.network.mockResolvedValueOnce(
    seven.slice(0, 6).map((row) => ({ ...row, state: "disconnected", readAt: now }))
  );
  const observer = createObservations(api);
  await observer.refresh("scheduling");
  expect(observer.state.value.network?.size).toBe(6);
  expect(
    [...observer.state.value.network!.values()].filter((w) => w.state === "connected")
  ).toHaveLength(0);
  api.network.mockRejectedValueOnce(new Error());
  await observer.refresh("scheduling");
  expect(observer.state.value.errors).toContain("Adapter 连接");
  expect(observer.state.value.network).toBeUndefined();
  api.preview.mockResolvedValueOnce({
    ...sample,
    workers: [],
    returnedCount: 0,
    sampledCount: 0
  });
  await observer.refresh("providers");
  expect(providerSupply(observer.state.value).providers).toHaveLength(0);
  expect(api.network).toHaveBeenCalledTimes(2);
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
it("keeps usage free of technical links and isolates trace by runtime permission and exact Host/Provider", async () => {
  const rows = sampleCalls(models)
    .slice(0, 15)
    .map((row, i) => ({
      ...row,
      userId: "alice",
      taskId: "trace-task",
      workerId: "bound-" + i,
      provider: i === 14 ? "west/direct" : i === 1 ? undefined : "east/direct",
      preferredProvider: "different/account",
      apiProvider: "local-route",
      upstreamRequestModel: "mapped/name",
      upstreamModel: "served-name"
    }));
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const params = new URL(String(url)).searchParams;
    params.set("limit", "12");
    return Response.json(previewUsage(params, false, models, rows, "alice", true));
  });
  const { host, router, api } = await mount("/usage", "restricted");
  await vi.waitFor(() =>
    expect(host.querySelectorAll(".recent tbody tr")).toHaveLength(12)
  );
  expect(host.querySelector(".usage a")).toBeNull();
  host.querySelector<HTMLElement>(".recent tbody tr")!.click();
  await nextTick();
  const detail = host.querySelector(".usage-detail")!;
  expect(detail.textContent).toContain("缓存读取率");
  expect(detail.textContent).not.toMatch(/trace-task|east\/direct|资源选择|Worker ID/);
  expect(detail.querySelector("a")).toBeNull();
  const trace = host.querySelector<HTMLAnchorElement>(
    '.gateway-side a[href="/llm/scheduling?tab=traces"]'
  )!;
  expect(trace.textContent).toContain("调用追踪");
  await router.push(trace.getAttribute("href")!);
  await vi.waitFor(() =>
    expect(host.querySelector(".trace-summary")?.textContent).toContain("匹配 15 次")
  );
  expect(host.querySelector(".trace-summary")?.textContent).toContain("未归属实例 1");
  expect(host.querySelector(".usage")?.textContent).not.toContain("全局调用");
  expect(api.scheduling).not.toHaveBeenCalled();
  expect(api.preview).not.toHaveBeenCalled();
  host.querySelector<HTMLButtonElement>(".trace-summary button")!.click();
  await nextTick();
  const groups = [...host.querySelectorAll<HTMLButtonElement>(".comparison button")];
  expect(groups.map((b) => b.textContent)).toEqual([
    "east/direct",
    "west/direct",
    "未归属实例"
  ]);
  groups[1].click();
  await nextTick();
  expect(host.querySelectorAll(".route-table tbody tr")).toHaveLength(1);
  host.querySelector<HTMLElement>(".route-table tbody tr")!.click();
  await nextTick();
  const evidence = host.querySelector(".usage-detail.trace")!;
  for (const expected of [
    rows[14].messageId!,
    "trace-task",
    "west/direct",
    "local-route",
    "bound-14",
    "mapped/name",
    "served-name",
    "Runtime 回执"
  ])
    expect(evidence.textContent).toContain(expected);
  expect(evidence.querySelector('a[href*="host=west&instance=direct"]')).not.toBeNull();
  const filter = host.querySelector<HTMLSelectElement>('[aria-label="筛选 Host"]')!;
  filter.value = "east";
  filter.dispatchEvent(new Event("change"));
  await nextTick();
  expect(host.querySelector(".trace-summary")?.textContent).toContain("匹配 13 次");
  expect(calls).toHaveBeenCalledTimes(4);
  await router.push(
    "/llm/scheduling?tab=traces&messageId=" + rows[14].messageId + "&scope=global"
  );
  await vi.waitFor(() =>
    expect(host.querySelector(".usage-detail.trace")?.textContent).toContain(
      rows[14].messageId!
    )
  );
  expect(String(calls.mock.calls.at(-1)?.[0])).toContain(
    "scope=me&view=recent&messageId=" + rows[14].messageId
  );
});
it("does not expose trace navigation or read calls for members on a trace URL", async () => {
  const calls = vi.spyOn(globalThis, "fetch");
  const { host, router } = await mount("/scheduling?tab=traces", false);
  await vi.waitFor(() => expect(router.currentRoute.value.path).toBe("/llm/"));
  expect(host.textContent).not.toContain("调用追踪");
  expect(host.querySelector(".trace-summary")).toBeNull();
  expect(calls).not.toHaveBeenCalled();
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
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const params = new URL(String(url)).searchParams;
    // Force multiple server cursors even for the small fixture.
    params.set("limit", "12");
    return Response.json(previewUsage(params, true, models));
  });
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
  expect(calls.mock.calls[1][0]).toContain("cursor=12");
  expect(calls.mock.calls[2][0]).toContain("cursor=24");
  const metrics = () => host.querySelector(".performance")?.textContent;
  const first = metrics();
  expect(first).toContain("14 / 26 次");
  expect(first).toContain("759 ms");
  expect(first).toContain("44.2");
  expect(host.querySelector(".recent thead")?.textContent).toContain("缓存读 / 写");
  expect(host.querySelector(".recent tbody")?.textContent).toContain("39.37%");
  const row = host.querySelector(".recent tbody tr")!.textContent;
  click("下一页");
  await nextTick();
  expect(host.querySelector(".recent tbody tr")!.textContent).not.toEqual(row);
  expect(metrics()).toEqual(first);
  expect(calls).toHaveBeenCalledTimes(3);
  const outcome = host.querySelector<HTMLSelectElement>(
    'select[aria-label="筛选结果"]'
  )!;
  outcome.value = "timeout";
  outcome.dispatchEvent(new Event("change"));
  await vi.waitFor(() => expect(metrics()).toContain("成功 0 / 2 次"));
  expect(
    host.querySelector(".performance .metrics > div:nth-child(2) b")?.textContent
  ).toBe("—");
  click("全局使用");
  await vi.waitFor(() => expect(host.textContent).toContain("用户汇总"));
  click("用户汇总");
  await vi.waitFor(() => expect(host.querySelectorAll("tbody tr")).toHaveLength(3));
  expect(host.querySelector(".performance")).toBeNull();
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
    const remote = host.querySelector('.remote-hosts[aria-label="远程 Host"]');
    expect(remote?.textContent?.includes("导入校验摘要") ?? false).toBe(
      role === "admin"
    );
    expect(remote?.textContent ?? "").not.toContain("添加账号");
    expect(remote?.querySelector("[aria-label^='编辑账号']")).toBeFalsy();
    if (role === "admin")
      expect(
        remote?.querySelector<HTMLButtonElement>(".remote-top button[disabled]")
          ?.disabled
      ).toBe(true);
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
  const observed = remoteDirectory(inv);
  expect(observed[0]).toMatchObject({ status: "存在差异", budget: 2 });
  expect(observed[0].accounts[0].models).toEqual(["big"]);
  expect(
    filterHosts(observed, { search: "small", channel: "", usage: "", attention: false })
  ).toHaveLength(0);
  expect(
    filterHosts(observed, {
      search: "big",
      channel: "gateway",
      usage: "subscription",
      attention: true
    })
  ).toHaveLength(1);
});

// These components mount in a detached DOM. Dispatch the change that Vue's
// checkbox model listens for even when the DOM implementation skips activation.
function checkField(root: Element, selector: string, checked = true) {
  const input = root.querySelector<HTMLInputElement>(selector)!;
  input.checked = checked;
  input.dispatchEvent(new Event("change", { bubbles: true }));
}
it.each(["stale", "different target", "failed account", "success"])(
  "creates an account directly from an existing service and guards its key · %s",
  async (scenario) => {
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
    const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;
    let local = "";
    const bodyList: Record<string, unknown>[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (url, options) => {
      const path = String(url);
      if (options?.method !== "POST")
        return Response.json(path.endsWith("/definitions") ? directory : online);
      writes.push(path);
      const body = JSON.parse(String(options.body));
      bodyList.push(body);
      if (path.endsWith("/reference")) {
        local = body.id;
        if (scenario === "stale")
          return Response.json({ code: "revision_conflict" }, { status: 409 });
      }
      const hostWithService = {
        ...online,
        revision: 3,
        apiProviders: {
          [local]: {
            definitionId: "vendor",
            definitionRevision: 7,
            endpoint:
              scenario === "different target"
                ? "https://unexpected.example.com/v1/messages"
                : channel.endpoint,
            authentication: channel.authentication,
            modelMapping: channel.modelMapping
          }
        }
      };
      if (path.endsWith("/reference")) return Response.json(hostWithService);
      if (scenario === "failed account")
        return Response.json({ code: "invalid_request" }, { status: 400 });
      return Response.json({
        ...hostWithService,
        revision: 4,
        providers: {
          [body.id]: {
            apiProvider: local,
            models: ["small"],
            maxParallel: 1,
            credentialConfigured: true,
            enabled: false,
            installedWorkers: 0,
            activeExecutions: 0,
            state: "disabled",
            verifying: false
          }
        }
      });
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
    await vi.waitFor(() => expect(find("添加账号")?.disabled).toBe(false));
    expect(host.querySelector('.gateway-side a[href="/llm/keys"]')).not.toBeNull();
    expect(host.querySelector('.gateway-side a[href*="consumer-grants"]')).toBeNull();
    find("添加账号")!.click();
    await vi.waitFor(() =>
      expect(host.querySelector("#account-api-channel")).not.toBeNull()
    );
    const chooser = host.querySelector<HTMLSelectElement>("#account-api-channel")!;
    expect([...chooser.options].map((o) => o.value)).toEqual(["", "vendor"]);
    chooser.value = "vendor";
    chooser.dispatchEvent(new Event("change"));
    await vi.waitFor(() =>
      expect(host.querySelector("#supply-edit")?.textContent).toContain(
        channel.endpoint
      )
    );
    const form = host.querySelector<HTMLFormElement>("#supply-edit")!;
    expect(host.querySelector("#register-service")).toBeNull();
    expect(form.textContent).toContain(channel.endpoint);
    expect(form.querySelector("input:not([type]),input[type=text]")).toBeNull();
    const key = form.querySelector<HTMLInputElement>("input[type=password]")!;
    key.value = "test-upstream-only";
    key.dispatchEvent(new Event("input"));
    checkField(form, 'input[value="small"]');
    checkField(form, ".choice input[required]");
    await nextTick();
    expect(writes).toEqual([]);
    const submit = () => form.dispatchEvent(new Event("submit", { cancelable: true }));
    submit();
    await vi.waitFor(() =>
      expect(host.textContent).toContain(
        scenario === "success"
          ? "已保存，等待启用"
          : scenario === "failed account"
            ? "已保存的配置会保留"
            : "配置已由其他操作更新"
      )
    );
    expect(key.value).toBe("");
    expect(writes[0]).toMatch(/\/supply\/channels\/reference$/);
    expect(bodyList[0]).toEqual({
      revision: 2,
      id: expect.stringMatching(uuid),
      definitionId: "vendor",
      definitionRevision: 7
    });
    if (scenario !== "success") {
      submit();
      find("刷新核对")!.click();
      await vi.waitFor(() =>
        expect(host.textContent).toContain("当前 Host 未查到这份账号")
      );
    }
    await nextTick();
    if (scenario === "success" || scenario === "failed account") {
      expect(writes).toHaveLength(2);
      expect(writes[1]).toMatch(/\/supply\/instances$/);
      expect(bodyList[1]).toMatchObject({
        revision: 3,
        apiProvider: local,
        models: ["small"],
        apiKey: "test-upstream-only",
        maxParallel: 1,
        id: expect.stringMatching(uuid)
      });
      expect(bodyList[1].id).not.toBe(local);
    } else expect(writes).toHaveLength(1);
  }
);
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
describe("Template ranges and account onboarding", () => {
  async function click(host: Element, text: string) {
    const find = () =>
      [...host.querySelectorAll("button")].find(
        (b) => b.textContent?.trim().includes(text) && !b.disabled
      );
    await vi.waitFor(() => expect(find(), text).toBeDefined());
    find()!.click();
    await nextTick();
  }
  it("clears the secret and confirmation across target changes and restores only the previous channel draft", async () => {
    const channel = (id: string) => ({
      displayName: id,
      addressMode: "fixed",
      authentication: "bearer",
      endpoint: "https://" + id + ".example.com/v1/messages",
      definitionRevision: 1,
      modelMapping: { small: "small" }
    });
    const directory = {
      schemaVersion: 1,
      revision: 1,
      modelProviders: { Maker: { displayName: "Maker" } },
      actualModels: { small: { modelProvider: "Maker" } },
      apiProviders: { one: channel("one"), two: channel("two") }
    };
    const view = {
      hostKey: "main",
      available: true,
      revision: 1,
      capturedAt: now,
      apiProviders: {},
      providers: {}
    };
    const fetch = vi
      .spyOn(globalThis, "fetch")
      .mockImplementation(async (url) =>
        Response.json(String(url).endsWith("/definitions") ? directory : view)
      );
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin"
    );
    await click(host, "添加账号");
    const chooser = () => host.querySelector<HTMLSelectElement>("#account-api-channel");
    async function pick(id: string) {
      await vi.waitFor(() => expect(chooser()).not.toBeNull());
      chooser()!.value = id;
      chooser()!.dispatchEvent(new Event("change"));
      await vi.waitFor(() =>
        expect(host.querySelector("#supply-edit code")?.textContent).toContain(
          "https://" + id + "."
        )
      );
    }
    const secret = () => host.querySelector<HTMLInputElement>("#upstream-key")!;
    await vi.waitFor(() => expect(chooser()).not.toBeNull());
    const accountForm = host.querySelector("#supply-edit")!;
    const picker = chooser();
    expect(secret().disabled).toBe(true);
    expect(accountForm.textContent).toContain("供给模型");
    expect(accountForm.textContent).toContain("并发容量");
    expect(
      host.querySelector<HTMLButtonElement>('[form="supply-edit"]')?.disabled
    ).toBe(true);
    const capacity =
      accountForm.querySelector<HTMLInputElement>('input[type="number"]')!;
    capacity.value = "7";
    capacity.dispatchEvent(new Event("input"));
    await pick("one");
    expect(chooser()).toBe(picker);
    expect(host.querySelector("#supply-edit")).toBe(accountForm);
    expect(secret().disabled).toBe(false);
    expect(capacity.value).toBe("7");
    secret().value = "test-only";
    secret().dispatchEvent(new Event("input"));
    checkField(host, 'input[value="small"]');
    checkField(host, ".choice input[required]");
    await nextTick();
    await pick("two");
    expect(host.querySelector("#supply-edit")).toBe(accountForm);
    expect(chooser()).toBe(picker);
    expect(secret().value).toBe("");
    expect(host.querySelectorAll("#supply-edit input:checked")).toHaveLength(0);
    await pick("one");
    expect(secret().value).toBe("");
    expect(host.querySelector(".available-models input:checked")).not.toBeNull();
    expect(host.querySelector(".choice input[required]:checked")).toBeNull();
    await click(host, "添加 API 渠道");
    await click(host, "OpenCode Go");
    await vi.waitFor(() =>
      expect(host.querySelector("#register-service")).not.toBeNull()
    );
    await click(host.querySelector(".el-drawer__footer")!, "取消");
    await vi.waitFor(() => expect(chooser()?.value).toBe("one"));
    expect(secret().value).toBe("");
    expect(host.textContent).not.toContain("OpenCode Go");
    expect(fetch.mock.calls.some(([, init]) => init?.method === "POST")).toBe(false);
  });
  it("saves the full template but adds only the chosen models to each account", async () => {
    const demo = createDemo();
    demo.reset(true);
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await click(host, "添加账号");
    await vi.waitFor(() =>
      expect(host.querySelector("#account-api-channel")).not.toBeNull()
    );
    const chooser = host.querySelector<HTMLSelectElement>("#account-api-channel")!;
    expect([...chooser.options].map((o) => o.value)).toEqual([
      "",
      "direct",
      "gateway",
      "aggregator",
      "research"
    ]);
    expect(host.textContent).not.toContain("OpenCode Go");
    expect(host.textContent).not.toContain("常用服务模板");
    expect(host.querySelector("#supply-edit .available-models")).not.toBeNull();
    expect(
      host.querySelector<HTMLSelectElement>('[aria-label="演示凭据"]')?.disabled
    ).toBe(true);
    await click(host, "添加 API 渠道");
    await click(host, "DeepSeek Official");
    await vi.waitFor(() =>
      expect(host.querySelector("#register-service")).not.toBeNull()
    );
    expect(host.querySelector("#supply-edit")).toBeNull();
    expect(demo.data.value.directory.apiProviders["deepseek-direct"]).toBeUndefined();
    host
      .querySelector("#register-service")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() =>
      expect(
        host.querySelector<HTMLSelectElement>("#supply-edit #account-api-channel")
          ?.value
      ).toBe("deepseek-direct")
    );
    expect(Object.keys(demo.managed().apiProviders)).toHaveLength(0);
    expect(Object.keys(demo.managed().providers)).toHaveLength(0);
    const registered = demo.data.value.directory.revision;
    async function saveAccount(model: string) {
      await vi.waitFor(() => expect(host.querySelector("#supply-edit")).not.toBeNull());
      const form = host.querySelector<HTMLFormElement>("#supply-edit")!;
      expect(form.querySelectorAll(".available-models input:checked")).toHaveLength(0);
      checkField(form, 'input[value="' + model + '"]');
      checkField(form, ".choice input[required]");
      await nextTick();
      expect(form.textContent).toContain("本账号已选 1 个");
      form.dispatchEvent(new Event("submit", { cancelable: true }));
      await vi.waitFor(() => expect(host.textContent).toContain("已保存，等待启用"));
    }
    expect(host.querySelector("#supply-edit")?.textContent).toContain("可选 2 个");
    await saveAccount("deepseek-flash");
    const original = demo.managed();
    const directory = demo.data.value.directory;
    expect(directory.revision).toBe(registered);
    expect(Object.keys(directory.apiProviders["deepseek-direct"].modelMapping)).toEqual(
      ["deepseek-flash", "deepseek-pro"]
    );
    const [id, p] = Object.entries(original.providers)[0];
    expect(p.models).toEqual(["deepseek-flash"]);
    expect(p.enabled).toBe(false);
    await click(host, "启用实例");
    await vi.waitFor(() => expect(host.querySelector("#supply-edit")).not.toBeNull());
    checkField(host, "#supply-edit .choice input[required]");
    host
      .querySelector("#supply-edit")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(demo.managed().providers[id].enabled).toBe(true));
    const enabled = demo.managed();
    await click(host, "继续添加账号");
    await saveAccount("deepseek-pro");
    const current = demo.managed();
    expect(current.providers[id]).toEqual(enabled.providers[id]);
    expect(
      Object.values(current.providers).find((v) => v.models.includes("deepseek-pro"))
        ?.apiProvider
    ).toBe(p.apiProvider);
    expect(demo.data.value.directory.revision).toBe(directory.revision);
    expect(current.revision).toBe(enabled.revision + 1);
  });
  it("resolves a purpose conflict before accepting any key and shows the proposed maker", async () => {
    const demo = createDemo();
    const api = source();
    api.configuration.mockResolvedValue({
      ...config,
      models: [
        ...config.models,
        {
          ...config.models[0],
          modelId: "claude-haiku-5-5",
          modelProvider: "Anthropic",
          codingOnly: true
        }
      ]
    });
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      api,
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const revision = demo.data.value.directory.revision;
    await click(host, "添加账号");
    await vi.waitFor(() =>
      expect(
        host.querySelectorAll("#account-api-channel option[value=gateway]")
      ).toHaveLength(1)
    );
    expect(host.textContent).not.toContain("Anthropic Official");
    await click(host, "添加 API 渠道");
    await click(host, "Anthropic Official");
    await vi.waitFor(() =>
      expect(host.querySelector("#register-service")).not.toBeNull()
    );
    expect(host.querySelector("#supply-edit")).toBeNull();
    expect(
      host.querySelector<HTMLButtonElement>('[form="register-service"]')!.disabled
    ).toBe(true);
    await click(host, "本次不登记 Claude Haiku");
    host
      .querySelector("#register-service")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(host.querySelector("#supply-edit")).not.toBeNull());
    const form = host.querySelector("#supply-edit")!;
    expect(form.textContent).not.toContain("厂商未指定");
    expect(form.textContent).toContain("Anthropic · 未上架");
    expect(form.querySelectorAll(".available-models input")).toHaveLength(2);
    checkField(form, 'input[value="claude-sonnet-5-5"]');
    checkField(form, ".choice input[required]");
    await nextTick();
    form.querySelector<HTMLButtonElement>('[aria-label="增加并发"]')!.click();
    await nextTick();
    expect(
      form.querySelector<HTMLInputElement>(".choice input[required]")?.checked
    ).toBe(false);
    expect(demo.data.value.directory.revision).toBeGreaterThan(revision);
    expect(
      Object.keys(
        demo.data.value.directory.apiProviders["anthropic-direct"].modelMapping
      )
    ).toEqual(["claude-sonnet-5-5", "claude-opus-5-5"]);
    expect(Object.keys(demo.managed().providers)).toHaveLength(3);
  });
  it("creates a reusable template without a Host write or reverse observations", async () => {
    const demo = createDemo();
    const prior = demo.managed();
    const { host, api } = await mount(
      "/providers?tab=api-providers",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await click(host, "添加 API 渠道");
    await click(host, "OpenCode Go");
    await vi.waitFor(() =>
      expect(host.querySelector("#register-service")).not.toBeNull()
    );
    expect(host.querySelector("#supply-edit")).toBeNull();
    host
      .querySelector("#register-service")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() =>
      expect(demo.data.value.directory.apiProviders["opencode-go"]).toBeDefined()
    );
    expect(demo.data.value.directory.apiProviders["opencode-go"].modelMapping).toEqual({
      "glm-5.3-coding": "glm-5.3",
      "kimi-k3.1-pro-coding": "kimi-k3.1-pro"
    });
    expect(demo.managed().revision).toEqual(prior.revision);
    expect(api.preview).not.toHaveBeenCalled();
  });
  it("creates the maker with a new model in the library without publishing it", async () => {
    const demo = createDemo();
    const { host, api } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    expect(host.textContent).not.toContain("新增厂商");
    await click(host, "添加模型");
    await click(host, "GLM 5.3");
    expect(
      host.querySelector<HTMLInputElement>(".definition-form .inline-field input")!
        .value
    ).toBe("glm-5.3-coding");
    await click(host, "保存模型");
    await vi.waitFor(() =>
      expect(
        demo.data.value.directory.actualModels["glm-5.3-coding"]?.modelProvider
      ).toBe("Zhipu")
    );
    expect(demo.data.value.directory.modelProviders.Zhipu.displayName).toBe("Zhipu");
    expect(
      demo.data.value.models.some((m) => m.id === "glm-5.3-coding" && m.listed)
    ).toBe(false);
    expect(api.preview).not.toHaveBeenCalled();
  });
});
describe("Claude Desktop in API channels", () => {
  const target = "/providers?tab=api-providers";
  const assistantCatalog = { ...catalog, consumptionEnabled: true };
  const button = (host: Element, label: string) =>
    [...host.querySelectorAll("button")].find((b) => b.textContent?.trim() === label)!;
  async function set(host: Element, selector: string, value: string) {
    const el = host.querySelector<HTMLInputElement | HTMLSelectElement>(selector)!;
    el.value = value;
    el.dispatchEvent(new Event(el.tagName === "SELECT" ? "change" : "input"));
    await nextTick();
  }
  it("edits the client name, actual ID and outbound name together with one explicit confirmation", async () => {
    const demo = createDemo();
    const writes = vi.spyOn(globalThis, "fetch");
    const { host, router } = await mount(
      target,
      true,
      source(),
      vi.fn(),
      assistantCatalog,
      "admin",
      demo
    );
    const initial = demo.data.value.directory;
    await vi.waitFor(() => expect(button(host, "添加 API 渠道")).toBeDefined());
    button(host, "添加 API 渠道").click();
    await vi.waitFor(() =>
      expect(host.querySelector(".xa-picker .custom")).not.toBeNull()
    );
    host.querySelector<HTMLButtonElement>(".xa-picker .custom")!.click();
    await vi.waitFor(() =>
      expect(host.querySelector(".definition-form")).not.toBeNull()
    );
    await set(host, ".definition-form > label:nth-of-type(1) input", "lab-haiku");
    await set(host, ".definition-form > label:nth-of-type(2) input", "Lab Haiku");
    await set(
      host,
      ".definition-form input[placeholder^='https']",
      "https://messages.example.com/v1/messages"
    );
    await set(host, "input[aria-label='实际模型']", "claude-haiku-4.5");
    await set(host, "input[aria-label='上游请求模型']", "lab/haiku");
    const alias = host.querySelector<HTMLInputElement>(
      "input[aria-label='客户端请求名']"
    )!;
    expect(alias.disabled).toBe(false);
    button(host, "使用实际模型名").click();
    await nextTick();
    expect(alias.value).toBe("claude-haiku-4.5");
    const enabled = host.querySelector<HTMLInputElement>(".enable-entry input")!;
    enabled.checked = true;
    enabled.dispatchEvent(new Event("change"));
    await nextTick();
    expect(host.querySelector(".mapping-impact")!.textContent).toContain("aggregator");
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
    button(host, "保存渠道和入口").click();
    expect(confirm.mock.calls.at(-1)?.[0]).toContain("aggregator");
    expect(demo.data.value.directory).toEqual(initial);
    confirm.mockReturnValue(true);
    button(host, "保存渠道和入口").click();
    await vi.waitFor(() => expect(host.querySelector(".channel-names")).not.toBeNull());
    expect(demo.data.value.directory.revision).toBe(initial.revision + 2);
    expect(demo.data.value.directory.apiProviders["lab-haiku"].modelMapping).toEqual({
      "claude-haiku-4.5": "lab/haiku"
    });
    expect(demo.data.value.directory.desktopMappings?.Anthropic).toEqual({
      enabled: true,
      models: { "claude-haiku-4.5": "claude-haiku-4.5" }
    });
    expect(
      host.querySelector(".name-row [data-label='上游请求模型']")!.textContent
    ).toBe("lab/haiku");
    await router.push("/llm" + target + "&definition=aggregator");
    const haiku = [...host.querySelectorAll(".name-row")].find((row) =>
      row.textContent?.includes("copilot/claude-haiku-4.5")
    )!;
    expect(
      haiku.querySelector("[data-label='客户端请求名'] button")?.textContent?.trim()
    ).toBe("claude-haiku-4.5");
    expect(haiku.textContent).toContain("/desktop/Anthropic");
    expect(writes).not.toHaveBeenCalled();
  });
  it("registers an unknown model with its selected maker while retaining the channel draft and leaving the catalog untouched", async () => {
    const demo = createDemo();
    const { host } = await mount(
      target,
      true,
      source(),
      vi.fn(),
      assistantCatalog,
      "admin",
      demo
    );
    await vi.waitFor(() => expect(button(host, "添加 API 渠道")).toBeDefined());
    button(host, "添加 API 渠道").click();
    await vi.waitFor(() =>
      expect(host.querySelector(".xa-picker .custom")).not.toBeNull()
    );
    host.querySelector<HTMLButtonElement>(".xa-picker .custom")!.click();
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    await set(host, "input[aria-label='实际模型']", "gemini-future");
    await set(host, "input[aria-label='上游请求模型']", "copilot/gemini-future");
    const name = host.querySelector<HTMLInputElement>(
      "input[aria-label='客户端请求名']"
    )!;
    expect(name.disabled).toBe(true);
    await set(host, ".registration select", "Google");
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    button(host, "登记实际模型").click();
    await vi.waitFor(() => expect(name.disabled).toBe(false));
    expect(confirm.mock.calls[0][0]).toContain("归属 Google");
    expect(demo.data.value.directory.actualModels["gemini-future"]).toEqual({
      modelProvider: "Google"
    });
    expect(demo.data.value.directory.desktopMappings?.Google).toBeUndefined();
    expect(demo.data.value.models.some((m) => m.id === "gemini-future")).toBe(false);
    expect(
      host.querySelector<HTMLInputElement>("input[aria-label='上游请求模型']")?.value
    ).toBe("copilot/gemini-future");
  });
  it("rechecks partial channel saves and retries only an unconfirmed maker edit", async () => {
    const d = createDemo().data.value.directory;
    const gemini = "gemini-3.1-flash-lite";
    const writes: string[] = [];
    const bodies: Record<string, unknown>[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (url, init) => {
      const path = String(url);
      if (init?.method !== "POST")
        return path.endsWith("/definitions")
          ? Response.json(d)
          : new Response(null, { status: 404 });
      writes.push(path.split("/definitions/")[1]);
      const body = JSON.parse(String(init.body));
      bodies.push(body);
      if (writes.length === 1) {
        d.apiProviders.magpie = {
          displayName: "Magpie",
          addressMode: "host",
          authentication: "bearer",
          definitionRevision: 1,
          modelMapping: body.modelMapping
        };
      } else if (writes.length === 2) {
        return Response.json({ code: "revision_conflict" }, { status: 409 });
      } else if (writes.length === 3) {
        d.desktopMappings!.Google = { enabled: body.enabled, models: body.models };
      } else {
        d.apiProviders.magpie.modelMapping = body.modelMapping;
        d.apiProviders.magpie.definitionRevision++;
      }
      d.revision++;
      return Response.json(d);
    });
    const { host, router } = await mount(
      target,
      true,
      source(),
      vi.fn(),
      assistantCatalog,
      "admin"
    );
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    await vi.waitFor(() => expect(button(host, "添加 API 渠道")).toBeDefined());
    button(host, "添加 API 渠道").click();
    await vi.waitFor(() =>
      expect(host.querySelector(".xa-picker .custom")).not.toBeNull()
    );
    host.querySelector<HTMLButtonElement>(".xa-picker .custom")!.click();
    await vi.waitFor(() =>
      expect(host.querySelector(".definition-form")).not.toBeNull()
    );
    await set(host, ".definition-form > label:nth-of-type(1) input", "magpie");
    await set(host, ".definition-form > label:nth-of-type(2) input", "Magpie");
    await set(host, ".definition-form > label:nth-of-type(3) select", "host");
    await set(host, "select[aria-label='按厂商筛选候选模型']", "Google");
    expect(
      host.querySelectorAll("select[aria-label='从已登记模型中添加'] option")
    ).toHaveLength(2);
    await set(host, "select[aria-label='从已登记模型中添加']", gemini);
    expect(host.querySelectorAll("input[aria-label='实际模型']")).toHaveLength(1);
    await set(host, "input[aria-label='客户端请求名']", "claude-sonnet-5");
    await set(host, "input[aria-label='上游请求模型']", "copilot/gemini");
    const enabled = host.querySelector<HTMLInputElement>(".enable-entry input")!;
    enabled.checked = true;
    enabled.dispatchEvent(new Event("change"));
    await nextTick();
    button(host, "保存渠道和入口").click();
    await vi.waitFor(() => expect(host.textContent).toContain("渠道已保存"));
    expect(writes).toEqual(["channels", "desktop/Google"]);
    expect(bodies[0]).toEqual({
      id: "magpie",
      operation: "create",
      revision: 1,
      displayName: "Magpie",
      addressMode: "host",
      authentication: "bearer",
      modelMapping: { [gemini]: "copilot/gemini" }
    });
    expect(bodies[1]).toEqual({
      revision: 2,
      enabled: true,
      models: { "claude-sonnet-5": gemini },
      confirmChange: false
    });
    expect(button(host, "保存渠道和入口")).toBeUndefined();
    button(host, "重新核对已保存内容").click();
    await vi.waitFor(() => expect(button(host, "保存入口映射")).toBeDefined());
    expect(writes).toHaveLength(2);
    button(host, "保存入口映射").click();
    await vi.waitFor(() => expect(host.querySelector(".channel-names")).not.toBeNull());
    expect(router.currentRoute.value.query.definition).toBe("magpie");
    expect(writes).toEqual(["channels", "desktop/Google", "desktop/Google"]);
    expect(d.desktopMappings!.DeepSeek.models["claude-sonnet-5"]).toBe(
      "deepseek-flash"
    );
    button(host, "编辑渠道和模型映射").click();
    await nextTick();
    expect(
      host.querySelector<HTMLInputElement>("input[aria-label='客户端请求名']")?.value
    ).toBe("claude-sonnet-5");
    await set(host, "input[aria-label='上游请求模型']", "copilot/gemini-v2");
    button(host, "保存渠道").click();
    await vi.waitFor(() =>
      expect(host.querySelector(".channel-names")?.textContent).toContain(
        "copilot/gemini-v2"
      )
    );
    expect(writes).toEqual([
      "channels",
      "desktop/Google",
      "desktop/Google",
      "channels"
    ]);
    expect(bodies[3]).toMatchObject({ operation: "update", revision: 3 });
    expect(confirm).toHaveBeenCalledTimes(2);
  });
  it("edits the requested model in the same channel form and discards only with confirmation", async () => {
    const demo = createDemo();
    const { host, router } = await mount(
      target + "&definition=aggregator",
      true,
      source(),
      vi.fn(),
      assistantCatalog,
      "admin",
      demo
    );
    const add = () =>
      host.querySelector<HTMLButtonElement>(
        'button[aria-label="为 claude-haiku-4.5 添加客户端请求名"]'
      );
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
    await vi.waitFor(() => expect(add()).not.toBeNull());
    add()!.click();
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    const input = 'input[data-model="claude-haiku-4.5"]';
    const row = host.querySelector(input)!.parentElement!;
    expect(
      row.querySelector<HTMLInputElement>("input[aria-label='上游请求模型']")?.value
    ).toBe("copilot/claude-haiku-4.5");
    expect(row.textContent).toContain("Anthropic");
    expect(confirm).not.toHaveBeenCalled();
    button(host, "取消").click();
    await nextTick();
    expect(confirm).not.toHaveBeenCalled();
    expect(add()).not.toBeNull();
    add()!.click();
    await nextTick();
    await set(host, input, "claude-haiku-4.5");
    const revision = demo.data.value.directory.revision;
    await router.push("/llm" + target);
    expect(confirm).toHaveBeenCalledOnce();
    expect(router.currentRoute.value.query.definition).toBe("aggregator");
    expect(demo.data.value.directory.revision).toBe(revision);
    confirm.mockReturnValue(true);
    button(host, "保存入口映射").click();
    await vi.waitFor(() => expect(host.querySelector(".channel-names")).not.toBeNull());
    expect(router.currentRoute.value.query).toEqual({
      tab: "api-providers",
      definition: "aggregator"
    });
    expect(demo.data.value.directory.revision).toBe(revision + 1);
    expect(demo.data.value.directory.desktopMappings?.Anthropic).toEqual({
      enabled: false,
      models: { "claude-haiku-4.5": "claude-haiku-4.5" }
    });
    expect(host.textContent).toContain("入口已停用");
  });
  it("protects sibling mappings, duplicate names and shared disable across channels on the API path", async () => {
    const directory = createDemo().data.value.directory;
    const requests: [string, unknown][] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (url, init) => {
      const path = String(url);
      if (init?.method === "POST") {
        requests.push([path, JSON.parse(String(init.body))]);
        return Response.json({ code: "revision_conflict" }, { status: 409 });
      }
      return path.endsWith("/definitions")
        ? Response.json(directory)
        : new Response(null, { status: 404 });
    });
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
    const { host, router } = await mount(
      target + "&definition=gateway&action=desktop",
      true,
      source(),
      vi.fn(),
      assistantCatalog,
      "admin"
    );
    await vi.waitFor(() =>
      expect(host.querySelector(".maker-settings")).not.toBeNull()
    );
    await set(host, ".maker-settings select", "DeepSeek");
    expect(host.querySelectorAll(".mapping-row select option")).toHaveLength(1);
    expect(host.querySelector(".desktop-form details")?.textContent).toContain(
      "deepseek-pro"
    );
    await set(host, ".mapping-row input", "claude-opus-5");
    expect(button(host, "保存共享入口").disabled).toBe(true);
    expect(host.textContent).toContain("不能重复");
    await set(host, ".mapping-row input", "claude-sonnet-5");
    const enabled = host.querySelector<HTMLInputElement>(".maker-settings input")!;
    enabled.checked = false;
    enabled.dispatchEvent(new Event("change"));
    await nextTick();
    button(host, "保存共享入口").click();
    expect(confirm.mock.calls.at(-1)?.[0]).toContain("保留的 1 个名称");
    expect(requests).toEqual([]);
    await set(host, ".maker-settings select", "Google");
    expect(host.querySelector<HTMLSelectElement>(".maker-settings select")?.value).toBe(
      "DeepSeek"
    );
    confirm.mockReturnValue(true);
    button(host, "保存共享入口").click();
    await vi.waitFor(() => expect(host.textContent).toContain("配置已由其他操作更新"));
    expect(requests).toEqual([
      [
        expect.stringMatching(/\/definitions\/desktop\/DeepSeek$/),
        {
          revision: directory.revision,
          enabled: false,
          confirmChange: true,
          models: directory.desktopMappings!.DeepSeek.models
        }
      ]
    ]);
    expect(router.currentRoute.value.query.action).toBe("desktop");
  });
  it("keeps global entry editing available without a referencing channel", async () => {
    const demo = createDemo();
    const { host } = await mount(
      target + "&action=desktop",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await vi.waitFor(() =>
      expect(host.querySelector(".maker-settings")).not.toBeNull()
    );
    expect(host.textContent).toContain("可预先配置");
    await set(host, ".maker-settings select", "Mistral");
    button(host, "新增映射").click();
    await nextTick();
    expect(host.querySelector<HTMLSelectElement>(".mapping-row select")?.value).toBe(
      "mistral-small"
    );
  });
  it("does not read definitions or render a Desktop editor for an observer deep link", async () => {
    const fetch = vi.spyOn(globalThis, "fetch");
    const { host } = await mount(
      target + "&definition=direct&action=desktop",
      "restricted"
    );
    await vi.waitFor(() => expect(host.textContent).toContain("无全局定义管理权限"));
    expect(host.querySelector(".desktop-form")).toBeNull();
    expect(fetch).not.toHaveBeenCalled();
  });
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
  const { host, router, api } = await mount(
    "",
    true,
    source(),
    vi.fn(),
    catalog,
    "admin"
  );
  const before = api.preview.mock.calls.length;
  await router.push("/llm/providers?tab=api-providers");
  await vi.waitFor(() => expect(host.textContent).toContain("添加 API 渠道"));
  expect(host.querySelectorAll(".gateway-side nav a")).toHaveLength(11);
  expect(host.querySelector('.gateway-side a[href="/llm/keys"]')).toBeNull();
  expect(host.querySelectorAll(".channel-views a")).toHaveLength(3);
  expect(
    host.querySelector('nav a[href="/llm/providers?tab=model-providers"]')
  ).toBeNull();
  expect(host.querySelector('nav a[href="/llm/providers?tab=desktop"]')).toBeNull();
  expect(host.querySelector('.definitions a[href*="action=desktop"]')).not.toBeNull();
  for (const key of ["actual-models", "api-providers"])
    expect(
      host.querySelector('nav a[href="/llm/providers?tab=' + key + '"]')
    ).not.toBeNull();
  expect(calls.mock.calls.some(([url]) => url.endsWith("/supply/definitions"))).toBe(
    true
  );
  expect(host.textContent).not.toContain("添加账号");
  expect(api.preview.mock.calls).toHaveLength(before);
  expect(calls.mock.calls.some(([url]) => url.endsWith("/supply"))).toBe(false);
  expect(host.textContent).not.toContain("已知引用");
  for (const tab of ["consumer-grants", "remote-approvals"]) {
    await router.push("/llm/providers?tab=" + tab);
    await nextTick();
    expect(
      host.querySelector('.gateway-side a[aria-current="page"]')?.textContent?.trim()
    ).toBe("API 渠道");
    expect(host.textContent).toContain("启用个人 API Key 模式后");
    expect(host.querySelector(".consumer")).toBeNull();
  }
  expect(calls.mock.calls.some(([url]) => /consumption|approvals/.test(url))).toBe(
    false
  );
  await router.push("/llm/providers?tab=api-providers");
  await vi.waitFor(() => expect(host.textContent).toContain("添加 API 渠道"));
});
