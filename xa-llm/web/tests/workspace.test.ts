import { afterEach, describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { createApp, nextTick } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { llmIdentity } from "@/llm/identity";
import { siteRoutes } from "@/llm/router";
import { chatSessionKey, createChatSession } from "@/llm/chat/session";
import type { ChatSource } from "@/llm/chat/source";
import { usagePreview } from "@/llm/preview/usageHistory";
import { previewUsage, sampleCalls } from "@/llm/usage/preview";
import { SupplyFailure } from "@/llm/supply/managed";
import { previewObservations } from "@/llm/preview";
import { remoteDirectory, filterHosts } from "@/llm/resources/hostDirectory";
import { demoKey } from "@/llm/preview/key";
import { catalogOf, createDemo, type Demo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import {
  apiTransportKey,
  workspaceRequest,
  type WorkspaceTransport
} from "@/llm/shared/api";
import ManageInvitation from "@/llm/usage/ManageInvitation.vue";
import { operation } from "./http-operations";
import { previewModeKey } from "@/llm/shared/context";
import { indexSnapshot } from "@/llm/reference/catalog";
import rawCatalog from "@/llm/reference/models.catalog?raw";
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
    restricted: false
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
  it("accepts an empty model library and an unset default without hiding managed supply", () => {
    expect(
      configurationSchema.safeParse({ ...config, defaultModel: "", models: [] }).success
    ).toBe(true);
    expect(configurationSchema.safeParse({ ...config, defaultModel: "" }).success).toBe(
      true
    );
    expect(
      configurationSchema.safeParse({ ...config, defaultModel: "missing" }).success
    ).toBe(false);
  });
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

  it("shows explicit route coverage without counting the same Worker twice", () => {
    const shared = replicaRow("host-a", "one", "1", ["flash", "pro"]);
    const single = replicaRow("host-a", "two", "1", ["flash"]);
    Object.assign(shared.workerProperties, {
      "chat.messages.models": '["flash","pro"]',
      "chat.responses.models": '["flash"]'
    });
    single.workerProperties["chat.messages.models"] = '["flash"]';
    const group = providerSupply({
      loading: false,
      errors: [],
      sample: { ...sample, workers: [shared, single, shared] }
    });
    expect(group.samplesByModel.get("flash")).toBe(2);
    expect(Object.fromEntries(group.byProtocol.get("flash")!)).toEqual({
      Messages: 2,
      Responses: 1
    });
    expect(Object.fromEntries(group.byProtocol.get("pro")!)).toEqual({ Messages: 1 });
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
  try {
    if (vi.isMockFunction(globalThis.fetch)) {
      for (const [url, init] of vi.mocked(globalThis.fetch).mock.calls) {
        const path = new URL(
          url instanceof Request ? url.url : String(url),
          location.origin
        ).pathname;
        if (
          path.startsWith("/api/v1/llm/") ||
          path.startsWith("/api/v1/projects/chat/")
        ) {
          operation(url, init);
        }
      }
    }
  } finally {
    release?.();
    release = undefined;
    vi.restoreAllMocks();
  }
});
async function mount(
  view: string,
  observe: boolean | "restricted" = true,
  api = source(),
  stream: ChatSource["stream"] = vi.fn(),
  directory: Awaited<ReturnType<ChatSource["catalog"]>> = catalog,
  role = "member",
  demo?: Demo,
  wrap?: (transport: WorkspaceTransport) => WorkspaceTransport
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
          : role === "admin"
            ? [
                "chat.use",
                "runtime.view",
                "platform.use",
                "platform.manage",
                "projects.manage",
                "projects.observe",
                "console.view",
                "users.manage"
              ]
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
  if (demo) {
    app.provide(demoKey, demo);
    const preview = createPreviewTransport(demo);
    const transport = wrap?.(preview) ?? preview;
    app.provide(apiTransportKey, (base, signal, path, input, actor) =>
      transport(
        base,
        signal,
        path,
        input,
        actor ??
          llmIdentity.current.value ?? {
            userId:
              role === "admin"
                ? "1000"
                : role === "member-issuer"
                  ? "owner"
                  : role === "member"
                    ? "first"
                    : "alice",
            role
          }
      )
    );
    app.provide(previewModeKey, true);
  }
  app.provide(runtimeViewerConfigKey, { mode: "api", apiBaseUrl: "/api" });
  app.mount(host);
  release = () => {
    app.unmount();
    session.dispose();
  };
  await vi.waitFor(() =>
    expect(
      host.querySelector(
        ".llm-heading, .chat-workspace, .guide, nav[aria-label='视频接入方式'], .llm-notice button, .consumer header"
      )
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
  // Wait for the deferred management bundle, independently of transport timing.
  await vi.dynamicImportSettled();
  await vi.waitFor(() => expect(host.textContent).toContain("6 条记录缺少"));
  expect(host.querySelectorAll(".gateway-side nav a")).toHaveLength(9);
  expect(
    [...host.querySelectorAll('.gateway-side a[href*="providers"]')].map((a) =>
      a.textContent?.trim()
    )
  ).toEqual(["资源总览", "部署与 Host"]);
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
it("keeps old registrations out of the active Host list and scopes real conflicts to their pane", async () => {
  const registered = {
    ...replicaRow("lab", "direct", "1", ["small"]),
    providerOwnerStatus: "registered" as const,
    providerUserId: "alice"
  };
  const old = {
    ...replicaRow("lab", "direct", "1", ["small"]),
    workerId: "pre-provider",
    providerOwnerStatus: "unassociated" as const
  };
  const onOtherHost = { ...registered, ...replicaRow("shared", "one", "1", ["large"]) };
  const api = source([
    old,
    registered,
    onOtherHost,
    {
      ...onOtherHost,
      workerId: "other",
      providerUserId: "bob"
    }
  ]);
  const { host, router } = await mount("/providers?tab=hosts", true, api);
  await vi.waitFor(() =>
    expect(host.querySelector(".host-key")?.textContent).toContain("lab")
  );
  expect(host.querySelector(".host-state.attention")).toBeNull();
  expect(host.querySelector(".owner-review")?.textContent).toContain("shared / one");
  expect(host.querySelector(".owner-review")?.textContent).not.toContain(
    "lab / direct"
  );
  await router.push("/llm/providers?tab=instances");
  await vi.waitFor(() => expect(host.querySelector(".owner-review")).toBeNull());
  expect(host.textContent).not.toContain("pre-provider");
  await router.push("/llm/providers?tab=overview");
  await vi.waitFor(() =>
    expect(host.querySelector(".registration-note")?.textContent).toContain(
      "pre-provider"
    )
  );
  expect(api.network).not.toHaveBeenCalled();
  expect(api.scheduling).not.toHaveBeenCalled();
});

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
it("keeps approved Hosts visible when a bounded sample misses them and expands only on request", async () => {
  const binding = {
    definitionId: "direct",
    definitionRevision: 1,
    addressMode: "fixed",
    authentication: "bearer",
    modelMapping: { small: "upstream" },
    endpointDigest: "a".repeat(64),
    fingerprint: "v1:" + "b".repeat(64)
  };
  const approvals = ["lab", "tiny"].map((hostKey) => ({
    hostKey,
    providerUserId: "supplier",
    apiProvider: "gateway",
    definitionId: "direct",
    review: binding
  }));
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url) =>
    String(url).endsWith("/supply/approvals")
      ? Response.json({ revision: 1, approvals })
      : new Response(null, { status: 404 })
  );
  const worker = (host: string, n: number): WorkerView => ({
    ...replicaRow(host, "first", String(n), ["small"]),
    providerOwnerStatus: "registered",
    providerUserId: "supplier"
  });
  const workers = Array.from({ length: 100 }, (_, i) => worker("lab", i + 1));
  const api = source(workers);
  const { host } = await mount(
    "/providers?tab=hosts",
    true,
    api,
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin"
  );
  const tiny = () => host.querySelector('.remote-hosts [aria-label="tiny"]');
  await vi.waitFor(() => expect(tiny()?.textContent).toContain("仅有审批"));
  expect(tiny()?.textContent).toContain("supplier");
  expect(tiny()?.querySelector('[data-label="声明并发"]')?.textContent).toBe("—");
  expect(tiny()?.querySelector("a")?.getAttribute("href")).toContain(
    "remote-approvals"
  );
  expect(host.querySelectorAll(".remote-hosts .host")).toHaveLength(2);
  expect(api.preview).toHaveBeenCalledOnce();
  api.preview.mockResolvedValueOnce({
    ...sample,
    sampleLimit: 1000,
    workers: [...workers, worker("tiny", 1)],
    returnedCount: 101,
    sampledCount: 101
  });
  const more = [...host.querySelectorAll("button")].find((b) =>
    b.textContent?.includes("扩大到")
  );
  expect(more).toBeDefined();
  more!.click();
  await vi.waitFor(() => expect(tiny()?.textContent).toContain("仅有观察"));
  expect(api.preview).toHaveBeenLastCalledWith(group, expect.anything(), 1000);
  expect(host.querySelectorAll(".remote-hosts .host")).toHaveLength(2);
  expect(api.network).not.toHaveBeenCalled();
});

it("keeps a namesake supplier's approval separate from observed Workers", async () => {
  const { inventory } = await import("../src/resources/inventory");
  const worker: WorkerView = {
    ...replicaRow("lab", "first", "1", ["small"]),
    providerOwnerStatus: "registered",
    providerUserId: "alice"
  };
  const inv = inventory({
    loading: false,
    errors: [],
    sample: { ...sample, workers: [worker] }
  });
  const directory = remoteDirectory(inv, undefined, undefined, [
    {
      hostKey: "lab",
      providerUserId: "bob",
      apiProvider: "gateway",
      definitionId: "direct"
    }
  ]);
  expect(new Set(directory.map((h) => h.rowKey)).size).toBe(2);
  expect(directory.find((h) => h.owner === "alice")?.accounts).toHaveLength(1);
  expect(directory.find((h) => h.owner === "bob")).toMatchObject({
    approvalOnly: true,
    accounts: [],
    budget: undefined,
    status: "待核准"
  });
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
    ).toBe(overview ? "资源总览" : "部署与 Host");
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
  for (const s of ["已达采样上限", "1 条记录不可读", "retired · 未登记", "需核对"])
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
  expect(host.querySelector(".endpoint")?.textContent).toContain("API 入口");
  expect(host.querySelector(".catalog")?.textContent).not.toMatch(
    /Messages|Claude Code/
  );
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

it("shows an entry refusal instead of an empty personal Key inventory", async () => {
  const fetcher = vi
    .spyOn(globalThis, "fetch")
    .mockImplementation(async () =>
      Response.json({ code: 18023, message: "private" }, { status: 403 })
    );
  const { host } = await mount(
    "/keys",
    false,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "member"
  );
  const panel = host.querySelector(".consumer")!;
  await vi.waitFor(() =>
    expect(panel.querySelector('[role="alert"]')?.textContent).toContain("当前入口")
  );
  expect(panel.textContent).not.toMatch(
    /未分配|0 个授权型号|尚未创建|尚未加入|private/
  );
  fetcher.mockImplementation(async (url) =>
    Response.json(
      String(url).endsWith("/keys")
        ? []
        : {
            groupName: "",
            enabled: false,
            channels: {},
            prices: {},
            defaults: {},
            authorization: ""
          }
    )
  );
  panel.querySelector<HTMLButtonElement>('button[aria-label="刷新"]')!.click();
  await vi.waitFor(() => expect(panel.textContent).toContain("未分配"));
  expect(panel.querySelector('[role="alert"]')).toBeNull();
});

function byLabel(root: ParentNode, label: string) {
  return [...root.querySelectorAll("button")].find(
    (b) => b.textContent?.trim() === label
  )!;
}

it("manages invitations through application routes and previews on the chat Project", async () => {
  const base = "https://workspace.test/api/v1/llm";
  vi.spyOn(llmIdentity, "requireCaller").mockReturnValue({
    userId: "alice",
    role: "admin",
    accessKey: "xak_usagetest"
  });
  vi.spyOn(window, "confirm").mockReturnValue(true);
  let revision = 0;
  const api = vi.spyOn(globalThis, "fetch").mockImplementation(async (url, init) => {
    const body = init?.body && JSON.parse(String(init.body));
    if (body) revision++;
    return Response.json({
      direct: true,
      configured: true,
      reconciling: false,
      options: [
        {
          id: "group",
          name: "Team",
          authorization: "approved",
          freePlayground: true,
          models: ["small"],
          playground: true,
          chargeCredits: false
        }
      ],
      invitation: revision
        ? {
            group: "group",
            revision,
            enabled: body.enabled !== false,
            enrolled: 0,
            giftPoints: "0",
            grantedPoints: "0",
            status: body.enabled === false ? "paused" : "ready",
            token: String(revision).repeat(43)
          }
        : null
    });
  });
  const host = document.createElement("div");
  const app = createApp(ManageInvitation, { base, direct: true });
  app.mount(host);
  release = () => app.unmount();
  byLabel(host, "直营邀请").click();
  await vi.waitFor(() => expect(byLabel(host, "创建并启用")).toBeTruthy());
  byLabel(host, "创建并启用").form!.dispatchEvent(
    new Event("submit", { cancelable: true })
  );
  await vi.waitFor(() => expect(byLabel(host, "暂停邀请")).toBeTruthy());
  byLabel(host, "暂停邀请").click();
  await vi.waitFor(() => expect(byLabel(host, "恢复邀请")).toBeTruthy());
  byLabel(host, "更换链接").click();
  await vi.waitFor(() => expect(host.textContent).toContain("3".repeat(43)));
  await workspaceRequest(base, new AbortController().signal, "/invitations/preview", {
    token: "sample"
  });
  expect(api.mock.calls.map(([url, init]) => operation(url, init))).toEqual([
    "GET /api/v1/llm/invitations",
    "POST /api/v1/llm/invitations",
    "POST /api/v1/llm/invitations/enabled",
    "POST /api/v1/llm/invitations/rotate",
    "POST /api/v1/projects/chat/invitations/preview"
  ]);
});

async function memberSettings() {
  const id = "04d7d705-9bb6-4b50-a57e-b9dc03ec1e8d";
  const secret = "xllm_" + "m".repeat(43);
  const config = {
    keyId: id,
    name: "Agent A",
    revision: 2,
    enabled: true,
    createdAt: "2026-10-01T12:00:00Z",
    assignments: { ExampleMaker: "direct" },
    unavailable: ["other"]
  };
  const spend = {
    reportingDay: "2026-12-29",
    reportingZone: "Asia/Shanghai",
    dailyPoints: "2.45",
    totalPoints: "20",
    activeCalls: 1,
    available: true
  };
  const access = {
    enabled: true,
    groupName: "Team",
    channels: {
      direct: {
        displayName: "Direct",
        multiplier: "1",
        models: { small: "ExampleMaker" }
      }
    },
    prices: {},
    defaults: {},
    authorization: "reviewed"
  };
  const api = vi.spyOn(globalThis, "fetch").mockImplementation(async (url, init) => {
    const path = new URL(String(url)).pathname.replace("/api/v1/llm", "");
    if (path === "/credits")
      return Response.json({
        balance: {
          availablePoints: "80",
          pendingPoints: "0",
          settledPoints: "80",
          reconciling: false
        },
        chargeCredits: true,
        maxConcurrentCalls: 4,
        activeCalls: 1,
        settlementStatus: "ready"
      });
    if (path === "/keys")
      return Response.json([
        { ...config, effectiveAssignments: config.assignments, spend }
      ]);
    if (path === "/consumption") return Response.json(access);
    const body = JSON.parse(String(init?.body));
    if (body.revision !== config.revision)
      return Response.json({ code: "revision_conflict" }, { status: 409 });
    Object.assign(config, body, { revision: config.revision + 1 });
    return Response.json(
      path.endsWith("/reset") ? { key: config, token: secret } : config
    );
  });
  vi.spyOn(window, "confirm").mockReturnValue(true);
  const { host, router } = await mount(
    "/keys",
    false,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "member"
  );
  await vi.waitFor(() =>
    expect(host.querySelector("article")?.textContent).toContain("Agent A")
  );
  expect(host.textContent).toContain("80.00 积分");
  const start = api.mock.calls.length;
  const operations = () =>
    api.mock.calls
      .slice(start)
      .map(([url, init]) => [
        init?.method ?? "GET",
        new URL(String(url)).pathname.replace("/api/v1/llm", ""),
        init?.body ? JSON.parse(String(init.body)) : undefined
      ]);
  async function edit(name: string) {
    byLabel(host, "编辑").click();
    const input = await vi.waitFor(() => {
      const field = host.querySelector<HTMLInputElement>(
        'input[placeholder="例如 My Coding Key"]'
      );
      expect(field).toBeTruthy();
      return field!;
    });
    input.value = name;
    input.dispatchEvent(new Event("input"));
    await nextTick();
    return input.form!;
  }
  return { host, router, api, id, access, config, operations, secret, edit };
}

it("edits Key settings, pauses and rotates using only the target revision and retains spend", async () => {
  const { host, id, access, operations, secret, edit } = await memberSettings();
  const base = "/keys/" + id;
  const form = await edit("Build Agent");
  access.authorization = "unrelated-change";
  form.dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() =>
    expect(host.querySelector("article")?.textContent).toContain("Build Agent")
  );
  const change = await edit("Build Agent");
  const daily = [...change.querySelectorAll("label")]
    .find((l) => l.textContent?.includes("每日消费上限"))!
    .querySelector("input")!;
  daily.value = "10";
  daily.dispatchEvent(new Event("input"));
  await nextTick();
  change.dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() =>
    expect(host.querySelector("article")?.textContent).toContain("10 积分")
  );
  byLabel(host, "暂停使用").click();
  await vi.waitFor(() => expect(byLabel(host, "恢复使用")).toBeTruthy());
  byLabel(host, "恢复使用").click();
  await vi.waitFor(() => expect(byLabel(host, "暂停使用")).toBeTruthy());
  byLabel(host, "重置密钥").click();
  await vi.waitFor(() => expect(byLabel(host, "显示")).toBeTruthy());
  expect(host.textContent).not.toContain(secret);
  byLabel(host, "显示").click();
  await nextTick();
  expect(host.textContent).toContain(secret);
  byLabel(host, "我已保存").click();
  await nextTick();
  expect(host.textContent).not.toContain(secret);
  expect(host.querySelector("article")?.textContent).toMatch(/2\.45 积分.*20 积分/);
  expect(operations()).toEqual([
    ["POST", base + "/configure", { revision: 2, name: "Build Agent" }],
    ["POST", base + "/configure", { revision: 3, dailyLimitPoints: "10" }],
    ["POST", base + "/enabled", { revision: 4, enabled: false }],
    ["POST", base + "/enabled", { revision: 5, enabled: true }],
    ["POST", base + "/reset", { revision: 6 }]
  ]);
});

it("delivers the new secret even when its follow-up Key read fails", async () => {
  const { host, config, access, api, secret, operations } = await memberSettings();
  let created = false;
  api.mockImplementation(async (url, init) => {
    if (String(url).endsWith("/consumption")) return Response.json(access);
    if (init?.method === "POST") {
      created = true;
      return Response.json({
        token: secret,
        key: {
          ...config,
          keyId: "60963813-3671-4300-9c9a-49b4ba80c008",
          revision: 1,
          name: "New"
        }
      });
    }
    return created ? new Response(null, { status: 503 }) : Response.json([config]);
  });
  byLabel(host, "创建 Key").click();
  await vi.waitFor(() =>
    expect(host.querySelector('input[placeholder="例如 My Coding Key"]')).toBeTruthy()
  );
  const field = host.querySelector<HTMLInputElement>(
    'input[placeholder="例如 My Coding Key"]'
  )!;
  field.value = "New";
  field.dispatchEvent(new Event("input"));
  await nextTick();
  field.form!.dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() => expect(host.textContent).toContain("已保存。最新消费"));
  byLabel(host, "显示").click();
  await nextTick();
  expect(host.textContent).toContain(secret);
  expect(operations().filter(([m]) => m === "POST")).toHaveLength(1);
});

it("reads the changed Key after a conflict and never replays a lost reset", async () => {
  const { host, config, api, operations, edit } = await memberSettings();
  const form = await edit("Local");
  config.revision++;
  config.name = "Remote";
  form.dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() => expect(host.textContent).toContain("配置已变化"));
  expect(host.querySelector("article")?.textContent).toContain("Remote");
  byLabel(host, "取消").click();
  await nextTick();
  api.mockRejectedValueOnce(new Error("lost response"));
  byLabel(host, "重置密钥").click();
  await vi.waitFor(() => expect(host.textContent).toContain("重置结果未确认"));
  expect(operations().map(([m, p]) => [m, p.split("/").at(-1)])).toEqual([
    ["POST", "configure"],
    ["GET", "keys"],
    ["POST", "reset"],
    ["GET", "keys"]
  ]);
  expect(host.textContent).not.toContain("请立即保存");
});

describe("personal Key model groups in preview", () => {
  async function openGroups(demo: Demo) {
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
    const initial = await demo
      .source("first", false, false)
      .catalog(new AbortController().signal);
    const { host } = await mount(
      "/keys",
      false,
      source(),
      vi.fn(),
      initial,
      "member",
      demo
    );
    const click = (label: string) =>
      [...host.querySelectorAll("button")]
        .find((b) => b.textContent?.trim() === label)!
        .click();
    await vi.waitFor(() =>
      expect(
        host.querySelector<HTMLButtonElement>(".consumer header .primary")?.disabled
      ).toBe(false)
    );
    click("创建 Key");
    await vi.waitFor(() =>
      expect(host.querySelector("#key-assignment")).not.toBeNull()
    );
    const form = host.querySelector<HTMLFormElement>("#key-assignment")!;
    const input = form.querySelector<HTMLInputElement>("input[required]")!;
    input.value = "Group test";
    input.dispatchEvent(new Event("input"));
    await nextTick();
    return {
      host,
      form,
      click,
      submit: () => form.dispatchEvent(new Event("submit", { cancelable: true }))
    };
  }

  it("requires a choice when two channels offer one maker and only selects the reviewed default", async () => {
    const demo = createDemo();
    const group = demo.groups.groupFor("first")!;
    demo.groups
      .reviewGroup({
        ...group,
        recommended: true,
        channels: {
          ...group.channels,
          aggregator: { scope: "all", multiplier: "1.0000", models: [] }
        }
      })
      .commit();
    const { form, submit, host } = await openGroups(demo);
    const options = form.querySelectorAll<HTMLInputElement>(
      "input[type=radio][name=DeepSeek]"
    );
    expect(options.length).toBe(2);
    expect([...options].some((o) => o.checked)).toBe(false);
    expect(form.textContent).toContain("请为");
    options[1].checked = true;
    options[1].dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    expect(form.textContent).not.toContain("请为 DeepSeek");
    submit();
    await vi.waitFor(() => expect(host.querySelector(".one-time")).not.toBeNull());
    expect(demo.consumer("first", "/keys")).toMatchObject([
      { assignments: { DeepSeek: options[1].value } }
    ]);
  });

  it("uses the same video profile in the library and gallery without text prices or chat", async () => {
    const demo = createDemo({ strict: true });
    const catalog = await demo
      .source("1000", true, true)
      .catalog(new AbortController().signal);
    const { host, router } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const filter = host.querySelector<HTMLSelectElement>(
      '.def-tools [aria-label="模型分类"]'
    )!;
    expect([...filter.options].map((o) => o.value)).toEqual([
      "",
      "chat",
      "video",
      "incomplete"
    ]);
    filter.value = "video";
    filter.dispatchEvent(new Event("change"));
    await nextTick();
    const row = host.querySelector(".model-row")!;
    expect(host.querySelectorAll(".model-row")).toHaveLength(1);
    expect(row.textContent).toContain("视频生成");
    expect(row.textContent).not.toMatch(/通用|上下文|Token/);
    const stats = row.querySelector(".model-stats")!.textContent;
    await router.push("/llm/");
    await vi.waitFor(() => expect(host.querySelector(".model-card")).not.toBeNull());
    const categories = [...host.querySelectorAll(".catalog .gateway-tabs button")].map(
      (b) => b.textContent?.replace(/[0-9\s]/g, "")
    );
    expect(categories).toEqual(["全部模型", "文本", "视频"]);
    const findCard = (id: string) =>
      [...host.querySelectorAll(".model-card")].find(
        (c) => c.querySelector(".model-id code")?.textContent === id
      )!;
    const qwen = findCard("qwen3-1.7b");
    expect(qwen.querySelector(".actions")?.textContent).toContain("本组免费");
    expect(qwen.querySelector(".primary-action")?.textContent).toContain("开始对话");
    expect(qwen.querySelector(".official")?.textContent).not.toContain("免费");
    expect(findCard("deepseek-flash").querySelector(".group-free")).toBeNull();
    expect(
      findCard("qwen-coder").querySelector(".primary-action")?.textContent
    ).toContain("开始对话");
    const search = host.querySelector<HTMLInputElement>('[aria-label="搜索模型"]')!;
    search.value = "图片参考";
    search.dispatchEvent(new Event("input"));
    await nextTick();
    const card = host.querySelector(".model-card")!;
    expect(host.querySelectorAll(".model-card")).toHaveLength(1);
    expect(card.querySelector(".model-stats")?.textContent).toBe(stats);
    expect(card.textContent).not.toMatch(/开始对话|Token/);
    card.querySelector<HTMLAnchorElement>(".model-name a")!.click();
    await vi.waitFor(() =>
      expect(host.querySelector(".facts")?.textContent).toContain("时长")
    );
    expect(host.querySelector(".xa-detail")?.textContent).not.toMatch(
      /上下文|Playground|Base URL/
    );
    expect(host.querySelector(".facts a")?.getAttribute("href")).toContain(
      "/llm/guide?model=doubao-seedance"
    );
  });

  it("restores the new Local Qwen default without overwriting a reviewed group", () => {
    const demo = createDemo({ strict: true });
    const preview = demo.snapshot();
    const original = preview.groups.directory.find((g) => g.id === "default")!;
    const qwen = original.channels["local-qwen"];
    expect(qwen.multiplier).toBe("0.0000");
    expect(original.channels.direct.multiplier).toBe("1.0000");
    qwen.multiplier = "1.0000";
    demo.restore(preview);
    expect(demo.choicesFor("alice")["local-qwen"].multiplier).toBe("0.0000");
    const group = demo.groups.groupFor("alice")!;
    demo.groups
      .reviewGroup({
        ...group,
        recommended: true,
        channels: { ...group.channels, "local-qwen": { ...qwen, multiplier: "1.0000" } }
      })
      .commit();
    const next = createDemo({ strict: true });
    next.restore(demo.snapshot());
    expect(next.choicesFor("alice")["local-qwen"].multiplier).toBe("1.0000");
  });

  it("filters the model home by an explicit key and keeps that destination in Playground", async () => {
    const demo = createDemo();
    const group = demo.groups.groupFor("first")!;
    demo.groups
      .reviewGroup({
        ...group,
        recommended: true,
        channels: {
          ...group.channels,
          direct: { ...group.channels.direct, multiplier: "0.0000" },
          aggregator: {
            ...group.channels.aggregator,
            models: [...group.channels.aggregator.models, "deepseek-flash"]
          }
        }
      })
      .commit();
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
    const catalog = await demo
      .source("first", false, false)
      .catalog(new AbortController().signal);
    const { key } = demo.consumer("first", "/keys", {
      name: "Focused",
      assignments: { DeepSeek: "direct" }
    }) as { key: { keyId: string } };
    const { host, session } = await mount(
      "/",
      false,
      source(),
      vi.fn(),
      catalog,
      "member",
      demo
    );
    const select = host.querySelector<HTMLSelectElement>(
      'select[aria-label="模型授权范围"]'
    )!;
    await vi.waitFor(() => expect(select.options.length).toBe(2));
    const official = () => host.querySelector(".model-card .official")?.textContent;
    const price = official();
    expect(price).toContain("$");
    // The other channel for Flash still charges the standard rate.
    expect(host.querySelector(".model-card")!.querySelector(".group-free")).toBeNull();
    expect(host.querySelector(".model-price")).toBeNull();
    select.value = key.keyId;
    select.dispatchEvent(new Event("change"));
    await nextTick();
    expect(host.querySelectorAll(".model-card")).toHaveLength(2);
    expect(official()).toBe(price);
    expect(host.querySelector(".model-price")?.textContent).toContain("免费使用");
    host.querySelector<HTMLButtonElement>(".primary-action")!.click();
    await vi.waitFor(() =>
      expect(session.current.value).toMatchObject({
        keyId: key.keyId,
        channel: "direct"
      })
    );
  });

  it("starts empty on a changed group destination with the same key without replaying the original draft", async () => {
    const demo = createDemo();
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
    const sourceForMember = demo.source("first", false, false);
    const initial = await sourceForMember.catalog(new AbortController().signal);
    const { key } = demo.consumer("first", "/keys", {
      name: "editor",
      assignments: { DeepSeek: "direct" }
    }) as {
      key: { keyId: string };
    };
    const stream = vi.fn();
    const { router, session, host } = await mount(
      "/keys",
      false,
      source(),
      stream,
      initial,
      "member",
      demo
    );
    session.switchTo({ model: "deepseek-flash", keyId: key.keyId, channel: "direct" });
    const old = session.current.value;
    old.draft = "private on A";
    demo.groups.assign("first", "light", demo.groups.version, demo.data.value);
    demo.consumer("first", "/keys/" + key.keyId + "/configure", {
      revision: 2,
      name: "editor",
      assignments: { DeepSeek: "aggregator" }
    });
    await router.push("/llm/playground");
    await vi.waitFor(() => expect(host.textContent).toContain("确认并新建会话"));
    expect(session.current.value.channel).toBe("direct");
    const confirm = () =>
      Array.from(host.querySelectorAll("button"))
        .find((b) => b.textContent?.includes("确认并新建会话"))!
        .click();
    confirm();
    await vi.waitFor(() => expect(host.textContent).toContain("复制草稿到新会话"));
    Array.from(host.querySelectorAll("button"))
      .find((b) => b.textContent?.includes("空白") || b.textContent?.includes("保留原"))
      ?.click();
    await vi.waitFor(() => expect(session.current.value.channel).toBe("aggregator"));
    expect(session.current.value).toMatchObject({
      model: "deepseek-flash",
      keyId: key.keyId,
      draft: "",
      turns: []
    });
    expect(old.draft).toBe("private on A");
    expect(stream).not.toHaveBeenCalled();
  });

  it("shows coverage and sends the chosen provider per maker", async () => {
    const demo = createDemo();
    const calls = vi.spyOn(demo, "consumer");
    const { host, form, submit, click } = await openGroups(demo);
    expect(form.textContent).toContain("默认分组");
    expect(
      form.querySelector("select:not(.protection select), input[type=radio]")
    ).toBeNull();
    expect(form.querySelector(".maker-grid")).toBeNull();
    expect(form.textContent).not.toContain("官方直连");
    expect(form.textContent).not.toContain("编码订阅");
    const review = form.querySelector<HTMLDetailsElement>(".route-review")!;
    expect(review.open).toBe(true);
    expect(review.textContent).toContain("DeepSeek Pro");
    expect(review.textContent).toContain("DeepSeek Direct");
    const ids = review.querySelector<HTMLInputElement>(".id-toggle input")!;
    ids.checked = true;
    ids.dispatchEvent(new Event("change"));
    await nextTick();
    expect(review.textContent).toContain("deepseek-pro");
    review.open = false;
    submit();
    await vi.waitFor(() => expect(host.querySelector(".one-time")).not.toBeNull());
    expect(
      calls.mock.calls
        .filter(([, path, body]) => path === "/keys" && body)
        .map(([, , body]) => body)
    ).toEqual([
      expect.objectContaining({
        name: "Group test",
        assignments: expect.objectContaining({ DeepSeek: "direct" })
      })
    ]);
    click("我已保存");
    await nextTick();
    click("编辑");
    await vi.waitFor(() =>
      expect(host.querySelector("#key-assignment")).not.toBeNull()
    );
    expect(
      host.querySelector("#key-assignment select:not(.protection select)")
    ).toBeNull();
    expect(host.querySelector<HTMLDetailsElement>(".route-review")?.open).toBe(true);
    expect(host.querySelector(".route-review")?.textContent).toContain("DeepSeek Pro");
  });

  it("only expands a group to explicitly selected new models and renders long lists", async () => {
    const demo = createDemo();
    for (const id of ["extra-a", "extra-b", "extra-c"]) {
      demo.define(
        "actualModels",
        id,
        { modelProvider: "DeepSeek" },
        demo.data.value.directory.revision
      );
    }
    const d = demo.data.value.directory;
    const direct = d.apiProviders.direct;
    demo.define(
      "apiProviders",
      "direct",
      {
        ...direct,
        modelMapping: {
          ...direct.modelMapping,
          "extra-a": "a",
          "extra-b": "b",
          "extra-c": "c"
        }
      },
      d.revision
    );
    expect(demo.choicesFor("first").direct.models).not.toHaveProperty("extra-a");
    const current = demo.groups.groupFor("first")!;
    demo.groups
      .reviewGroup({
        ...current,
        recommended: true,
        channels: {
          ...current.channels,
          direct: { scope: "all", multiplier: "1.0000", models: [] }
        }
      })
      .commit();
    const { form } = await openGroups(demo);
    const review = form.querySelector<HTMLDetailsElement>(".route-review")!;
    expect(review.querySelector(".more-models summary")?.textContent).toContain(
      "其余 1 个模型"
    );
    expect(review.querySelector(".more-models")?.textContent).toContain("extra-c");
    review.open = false;
    expect(review.open).toBe(false);
    expect(review.querySelectorAll(".route-row")).toHaveLength(4);
  });
});

describe("from model to first delivery", () => {
  const flash = "deepseek-flash";
  const qwen = "qwen3-1.7b";
  async function open(
    demo: Demo,
    path: string,
    wrap?: (transport: WorkspaceTransport) => WorkspaceTransport
  ) {
    const viewer = demo.source("first", false, false);
    const catalog = await viewer.catalog(new AbortController().signal);
    const stream = vi.fn<ChatSource["stream"]>();
    const ui = await mount(
      path,
      false,
      source(),
      stream,
      catalog,
      "member",
      demo,
      wrap
    );
    const el = (selector: string) => ui.host.querySelector<HTMLElement>(selector);
    const press = async (name: string) => {
      const button = () =>
        [...ui.host.querySelectorAll("button")].find(
          (b) => b.textContent?.trim() === name && !b.disabled
        );
      await vi.waitFor(() => expect(button(), name).toBeDefined());
      if (button()!.getAttribute("form") === "key-assignment")
        el("#key-assignment")!.dispatchEvent(new Event("submit", { cancelable: true }));
      else button()!.click();
      await nextTick();
    };
    return { ...ui, stream, press, el };
  }
  function existing(
    demo: Demo,
    assignments: Record<string, string>,
    name = "个人开发"
  ) {
    return (
      demo.consumer("first", "/keys", {
        name,
        assignments,
        dailyLimitPoints: "12",
        maxConcurrency: 2
      }) as { key: { keyId: string } }
    ).key.keyId;
  }
  it("creates from the model drawer, uses one key in Codex and Claude, and checks receipts only on request", async () => {
    const demo = createDemo({ strict: true });
    const calls = vi.spyOn(demo, "consumer");
    const history = vi.fn();
    const { router, host, press, stream, el } = await open(
      demo,
      "/?model=" + flash,
      (next) =>
        async (...args) => {
          if (!args[2].startsWith("/usage/history?")) return next(...args);
          history(args[2]);
          const call = {
            ...sampleCalls([flash])[0],
            userId: "first",
            model: flash,
            consumptionKeyId: router.currentRoute.value.query.keyId,
            requestedApiProvider: "direct",
            actualApiProvider: "direct",
            entrypoint: "responses",
            gatewayStatus: 200,
            tokens: { input: 282, output: 30, cacheRead: 640, cacheCreation: 0 },
            outcome: "completed",
            receiptVerified: true,
            nativeStop: true,
            terminalWritten: true,
            writeFailed: false
          };
          return {
            snapshot: "snap",
            gap: false,
            rows: [
              { actualApiProvider: "other" },
              { receiptVerified: false },
              { terminalWritten: false, writeFailed: true },
              { consumptionKeyId: "other" },
              { entrypoint: "native" },
              { model: "wrong" },
              { outcome: "interrupted" },
              {}
            ].map((m, i) => ({
              callId: "event-" + i,
              price: { revision: 1 },
              consumptionPricing: "free",
              pricing: "unpriced",
              debitStatus: "free",
              call: { ...call, ...m }
            }))
          };
        }
    );
    await vi.waitFor(() => expect(el('a[href*="client=codex"]')).not.toBeNull());
    el('a[href*="client=codex"]')!.click();
    await press("为 " + flash + " 创建 Key");
    await press("签发并显示一次");
    await press("我已保存，继续配置客户端");
    await vi.waitFor(() =>
      expect(el(".snippet pre")?.textContent).toContain('wire_api = "responses"')
    );
    const keyId = router.currentRoute.value.query.keyId;
    expect(keyId).toBeTruthy();
    expect(router.currentRoute.value.query).toMatchObject({
      client: "codex",
      model: flash
    });
    expect(demo.consumer("first", "/keys")).toMatchObject([
      { keyId, name: "个人开发", assignments: { DeepSeek: "direct" } }
    ]);
    expect(history).not.toHaveBeenCalled();
    await press("核对最近调用");
    await vi.waitFor(() =>
      expect(el(".recent")?.textContent).toContain("已确认平台交付")
    );
    const filters = Object.fromEntries(
      new URL(history.mock.calls[0][0], "https://test.invalid").searchParams
    );
    expect(filters).toMatchObject({
      entrypoint: "responses",
      period: "15m",
      model: flash,
      requestedChannel: "direct",
      key: keyId,
      scope: "me"
    });
    expect(host.querySelectorAll(".recent article")).toHaveLength(5);
    expect(el(".recent article")?.textContent).toMatch(
      /总输入 922.*普通输入 282.*缓存读取 640/
    );
    expect(el(".recent")?.textContent).toMatch(
      /实际渠道未核对.*未完整交付.*中断.*已确认平台交付/s
    );
    expect(el(".recent")?.textContent?.match(/已确认平台交付/g)).toHaveLength(1);
    await press("HTTP");
    await vi.waitFor(() =>
      expect(el(".snippet pre")?.textContent).toContain("/v1/responses")
    );
    expect(el(".recent article")).toBeNull();
    await press("Claude Code");
    await vi.waitFor(() =>
      expect(el(".snippet pre")?.textContent).toContain("ANTHROPIC_MODEL")
    );
    expect(router.currentRoute.value.query.keyId).toBe(keyId);
    expect(router.currentRoute.value.fullPath + host.textContent).not.toContain(
      "xllm_preview"
    );
    expect(
      calls.mock.calls
        .filter(([, path, body]) => body && path.startsWith("/keys"))
        .map(([, p]) => p)
    ).toEqual(["/keys"]);
    expect(stream).not.toHaveBeenCalled();
  });
  it("returns to the exact Agent target and asks for a model on independent multi-model entry", async () => {
    const demo = createDemo({ strict: true });
    const id = existing(demo, { Qwen: "local-qwen", DeepSeek: "direct" });
    const { session, stream, router, press, el } = await open(demo, "/keys");
    await press("选择模型进入 Playground");
    await vi.waitFor(() => expect(router.currentRoute.value.query.keyId).toBe(id));
    expect(router.currentRoute.value.path).toBe("/llm/");
    await router.push("/llm/guide?client=codex&model=" + flash + "&keyId=" + id);
    await press("在 Playground 验证 Responses");
    await press("Agent 体验");
    const c = session.current.value;
    expect(c).toMatchObject({
      model: flash,
      protocol: "openai_responses",
      keyId: id,
      channel: "direct",
      agent: true,
      draft: ""
    });
    el('.chat-workspace a[href$="/llm/keys"]')!.click();
    await press("返回 Playground");
    await vi.waitFor(() =>
      expect(router.currentRoute.value.path).toBe("/llm/playground")
    );
    expect(session.current.value).toBe(c);
    expect(c).toMatchObject({
      model: flash,
      protocol: "openai_responses",
      keyId: id,
      channel: "direct",
      agent: true
    });
    el('.chat-workspace a[href$="/llm/keys"]')!.click();
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe("/llm/keys"));
    demo.groups.assign("first", "coding", demo.groups.version, demo.data.value);
    await press("返回 Playground");
    await vi.waitFor(() => {
      const protocol = el('select[aria-label="调用协议"]') as HTMLSelectElement;
      expect(protocol?.value).toBe("openai_responses");
      expect(protocol?.selectedOptions[0]?.disabled).toBe(true);
      expect(el(".hint")?.textContent).not.toContain("正在核对");
    });
    expect(session.current.value).toBe(c);
    expect(stream).not.toHaveBeenCalled();
  });
  it("keeps Responses from the guide across explicit Key changes, never submits an implicit fallback", async () => {
    const demo = createDemo({ strict: true });
    const a = existing(demo, { DeepSeek: "direct" }, "work");
    const b = existing(demo, { DeepSeek: "direct" }, "home");
    const { session, stream, el, press, router } = await open(
      demo,
      "/guide?model=" + flash + "&client=codex&keyId=" + a
    );
    await press("在 Playground 验证 Responses");
    const key = () => el('select[aria-label="使用个人 Key"]') as HTMLSelectElement;
    const protocol = () => el('select[aria-label="调用协议"]') as HTMLSelectElement;
    await vi.waitFor(() => expect(key()?.value).toBe(a));
    await vi.waitFor(() => expect(protocol().value).toBe("openai_responses"));
    const change = async (element: HTMLSelectElement, value: string) => {
      element.value = value;
      element.dispatchEvent(new Event("change", { bubbles: true }));
      await nextTick();
    };
    await change(key(), b);
    expect(session.current.value).toMatchObject({
      model: flash,
      keyId: b,
      channel: "direct",
      protocol: "openai_responses"
    });
    expect(protocol().value).toBe("openai_responses");
    await router.push("/llm/guide?model=" + flash + "&client=codex");
    await vi.waitFor(() =>
      expect(
        el('select[aria-label="接入 Key"]')?.querySelectorAll("option").length
      ).toBe(3)
    );
    expect((el('select[aria-label="接入 Key"]') as HTMLSelectElement).value).toBe("");
    expect(stream).not.toHaveBeenCalled();
  });
  it("prefers Codex on a Responses-only grant without waiting for an online instance", async () => {
    const demo = createDemo({ strict: true });
    demo.groups.assign("first", "coding", demo.groups.version, demo.data.value);
    const id = existing(demo, { DeepSeek: "deepseek-responses" });
    const { el, host, router, stream } = await open(demo, "/?model=" + flash);
    await vi.waitFor(() => expect(el('a[href*="client=codex"]')).not.toBeNull());
    const card = [...host.querySelectorAll(".model-card")].find((c) =>
      c.textContent?.includes(flash)
    )!;
    expect(card.textContent).toContain("开始对话");
    await router.push("/llm/guide?model=" + flash + "&keyId=" + id);
    await vi.waitFor(() =>
      expect(el(".snippet pre")?.textContent).toContain('wire_api = "responses"')
    );
    const verify = [...host.querySelectorAll("button")].find((b) =>
      b.textContent?.includes("在 Playground 验证 Responses")
    );
    verify!.click();
    await vi.waitFor(() =>
      expect((el('select[aria-label="调用协议"]') as HTMLSelectElement)?.value).toBe(
        "openai_responses"
      )
    );
    await router.push("/llm/guide?model=" + flash + "&client=claude&keyId=" + id);
    await vi.waitFor(() => expect(host.textContent).toContain("没有支持 Messages"));
    expect(el(".snippet")).toBeNull();
    expect(stream).not.toHaveBeenCalled();
  });
  it("keeps a conflicting assignment intact and offers an independent Key for the requested channel", async () => {
    const demo = createDemo({ strict: true });
    const group = demo.groups.groupFor("first")!;
    demo.groups
      .reviewGroup({
        ...group,
        recommended: true,
        channels: {
          ...group.channels,
          aggregator: { scope: "selected", models: [flash], multiplier: "1.0000" }
        }
      })
      .commit();
    const id = existing(demo, { DeepSeek: "aggregator" });
    const { host, el, press } = await open(
      demo,
      "/guide?client=codex&model=" + flash + "&channel=direct&keyId=" + id
    );
    await vi.waitFor(() => expect(host.textContent).toContain("其他渠道"));
    expect(el(".snippet")).toBeNull();
    await press("为 " + flash + " 创建 Key");
    await vi.waitFor(() => expect(el("#key-assignment")).not.toBeNull());
    expect(el("select[aria-label='复用或新建个人 Key']")).toBeNull();
    await press("签发并显示一次");
    await vi.waitFor(() => expect(el(".one-time")).not.toBeNull());
    expect(demo.consumer("first", "/keys")).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          keyId: id,
          revision: 1,
          assignments: { DeepSeek: "aggregator" }
        }),
        expect.objectContaining({
          name: "个人开发 2",
          assignments: { DeepSeek: "direct" }
        })
      ])
    );
  });
  it("retains a partial answer and restores only the prompt into an empty composer", async () => {
    const demo = createDemo({ strict: true });
    const id = existing(demo, { DeepSeek: "direct" });
    const { host, press, stream, session } = await open(demo, "/playground");
    session.switchTo({ model: flash, keyId: id, channel: "direct" });
    stream.mockImplementationOnce(async (_model, _messages, _signal, _trace, text) => {
      text("partial");
      throw new Error("api_error");
    });
    const c = session.current.value;
    c.draft = "my first prompt";
    await session.send();
    expect(host.textContent).toContain("partial");
    c.draft = "unsent draft";
    await nextTick();
    const restore = [...host.querySelectorAll("button")].find(
      (b) => b.textContent?.trim() === "放回输入框"
    )!;
    expect(restore.disabled).toBe(true);
    restore.click();
    expect(c.draft).toBe("unsent draft");
    c.draft = "";
    await press("放回输入框");
    expect(c.draft).toBe("my first prompt");
    expect(stream).toHaveBeenCalledTimes(1);
  });
  it.each(["success", "revision", "authorization", "lost"])(
    "keeps the full assignment list and never rotates on extension (%s)",
    async (fault) => {
      const demo = createDemo({ strict: true });
      const id = existing(demo, { DeepSeek: "direct" });
      for (let i = 1; i < 32; i++) existing(demo, { DeepSeek: "direct" }, String(i));
      const writes: unknown[] = [];
      let revoked = false;
      const { host, press, router, stream, el } = await open(
        demo,
        "/guide?model=" + qwen + "&client=claude&keyId=" + id,
        (next) =>
          async (...args) => {
            const [, , path, body] = args;
            if (body) writes.push([path, body]);
            const result = await next(...args);
            if (revoked && path === "/consumption")
              return { ...(result as object), authorization: "changed" };
            if (fault === "lost" && path.endsWith("/configure"))
              throw new TypeError("connection lost");
            return result;
          }
      );
      await press("为已有 Key 补选厂商");
      await vi.waitFor(() => expect(el("#key-assignment")).not.toBeNull());
      expect(el("#key-assignment")?.textContent).toContain("所有使用这把 Key");
      expect(el(".protection")).toBeNull();
      if (fault === "revision")
        demo.consumer("first", "/keys/" + id + "/configure", {
          revision: 1,
          name: "changed"
        });
      revoked = fault === "authorization";
      await press("确认扩展并继续");
      if (fault !== "success")
        await vi.waitFor(() =>
          expect(
            host.querySelector<HTMLButtonElement>('[form="key-assignment"]')?.disabled
          ).toBe(true)
        );
      const get = () =>
        (demo.consumer("first", "/keys") as { keyId: string }[]).find(
          (k) => k.keyId === id
        );
      if (fault === "revision" || fault === "authorization") {
        await vi.waitFor(() => expect(host.textContent).toContain("已变化"));
        expect(writes).toHaveLength(0);
        expect(get()).toMatchObject({ assignments: { DeepSeek: "direct" } });
      } else {
        if (fault === "lost")
          await vi.waitFor(() => expect(host.textContent).toContain("保存结果未确认"));
        else
          await vi.waitFor(() =>
            expect(router.currentRoute.value.query).toMatchObject({
              keyId: id,
              model: qwen,
              client: "claude"
            })
          );
        const assignments = { DeepSeek: "direct", Qwen: "local-qwen" };
        expect(writes).toEqual([
          [
            "/keys/" + id + "/configure",
            { revision: 1, authorization: demo.authorization("first"), assignments }
          ]
        ]);
        expect(get()).toMatchObject({
          assignments,
          name: "个人开发",
          secretRevision: 1,
          dailyLimitPoints: "12",
          maxConcurrency: 2
        });
        expect(el(".one-time")).toBeNull();
      }
      expect(stream).not.toHaveBeenCalled();
    }
  );
});

it.each(["playground", "desktop"])(
  "inherits the group and resumes the original model for %s without sending",
  async (destination) => {
    const demo = createDemo();
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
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
      "member",
      demo
    );
    const button = (text: string) =>
      Array.from(host.querySelectorAll("button")).find((b) =>
        b.textContent?.includes(text)
      );
    if (destination === "playground") {
      await vi.waitFor(() => expect(host.querySelector(".model-card")).not.toBeNull());
      const card = Array.from(host.querySelectorAll(".model-card")).find((c) =>
        c.textContent?.includes("deepseek-pro")
      )!;
      card.querySelector<HTMLButtonElement>(".primary-action")!.click();
    } else {
      await vi.waitFor(() => expect(button("为 deepseek-pro 创建 Key")).toBeDefined());
      button("为 deepseek-pro 创建 Key")!.click();
    }
    await vi.waitFor(() =>
      expect(host.querySelector("#key-assignment")).not.toBeNull()
    );
    expect(host.querySelector('#key-assignment input[type="radio"]')).toBeNull();
    expect(host.querySelector(".route-review")?.textContent).toContain("DeepSeek Pro");
    expect(button("签发并显示一次")?.disabled).toBe(false);
    host
      .querySelector("#key-assignment")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    const resume =
      destination === "playground" ? "我已保存，开始对话" : "我已保存，继续配置客户端";
    await vi.waitFor(() => expect(button(resume)).toBeDefined());
    button(resume)!.click();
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
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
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
      "member",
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
    await vi.waitFor(() =>
      expect(host.querySelector("#key-assignment")).not.toBeNull()
    );
    expect(host.querySelector("#key-assignment .groups")).toBeNull();
    expect(
      host.querySelector("#key-assignment select:not(.protection select)")
    ).toBeNull();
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
    expect(providers["xa-llm"].models.map((m: { id: string }) => m.id).sort()).toEqual(
      limited
        ? ["deepseek-flash", "deepseek-pro"]
        : [...initial!.playgroundModels].sort()
    );
    expect(stream).not.toHaveBeenCalled();
    expect(api.configuration).not.toHaveBeenCalled();
    expect(host.textContent).not.toContain("xllm_");
  }
);
it.each([false, true])(
  "shows only the selected Key's native operations and draft eligibility (%s)",
  async (supportsDraft) => {
    const demo = createDemo({ strict: true });
    const model = "doubao-seedance-2-0-fast-260128";
    const video = demo.data.value.directory.apiProviders.video;
    video.endpoint = "https://cheapi.cc/doubao/api/v3/contents/generations/tasks";
    if (supportsDraft) video.modelMapping[model] = "doubao-seedance-2-5-260628";
    const catalog = await demo
      .source("first", false, false)
      .catalog(new AbortController().signal);
    vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
      userId: "first",
      role: "member",
      projectIds: ["chat"],
      displayName: "First"
    } as ReturnType<typeof llmIdentity.requireCurrent>);
    const result = demo.consumer("first", "/keys", {
      name: "Motion",
      assignments: { ByteDance: "video" }
    }) as { key: { keyId: string } };
    const { host } = await mount(
      "/guide?model=" + model + "&keyId=" + result.key.keyId,
      false,
      source(),
      vi.fn(),
      catalog,
      "member",
      demo
    );
    await vi.waitFor(() => expect(host.textContent).toContain("暂不支持取消或删除"));
    expect(host.querySelector("pre")?.textContent).toContain('resolution="480p"');
    expect(host.querySelector("pre")?.textContent).toContain("duration=4");
    expect(host.textContent).toContain("base64.b64encode");
    expect(host.textContent).toContain("reference_audio");
    expect(host.textContent).toContain("last_frame_url");
    expect(host.querySelector("pre")?.textContent).toContain("Idempotency-Key");
    expect(host.querySelector("pre")?.textContent).toContain("max_retries=0");
    const toggle = '.video-guide input[name="video-draft"]';
    expect(!!host.querySelector(toggle)).toBe(supportsDraft);
    expect(host.querySelector("pre")?.textContent).not.toContain("draft=True");
    if (supportsDraft) {
      checkField(host, toggle);
      await nextTick();
      expect(host.querySelector("pre")?.textContent).toContain("draft=True");
      expect(host.textContent).not.toContain("doubao-seedance-2-5-260628");
    }
    byLabel(host, "cURL").click();
    await nextTick();
    expect(host.querySelector("pre")?.textContent).toContain('"duration":4');
    expect(host.querySelector("pre")?.textContent?.includes('"draft":true')).toBe(
      supportsDraft
    );
    expect(host.querySelector("pre")?.textContent).toContain("/ark/v3");
    expect(host.textContent).not.toContain("cheapi.cc");
    byLabel(host, "视频 API").click();
    await nextTick();
    expect(host.textContent).not.toContain("DELETE");
  }
);
it("respects a pinned key, hides stale output and never expands an empty Pi subset", async () => {
  const demo = createDemo();
  const directory = await demo
    .source("first", false, false)
    .catalog(new AbortController().signal);
  vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
    userId: "first",
    role: "member",
    projectIds: ["chat"],
    displayName: "First"
  } as ReturnType<typeof llmIdentity.requireCurrent>);
  const group = demo.groups.groupFor("first")!;
  demo.groups
    .reviewGroup({
      ...group,
      recommended: true,
      channels: {
        ...group.channels,
        gateway: { scope: "all", multiplier: "1.0000", models: [] }
      }
    })
    .commit();
  const result = demo.consumer("first", "/keys", {
    name: "First",
    assignments: { DeepSeek: "direct", Qwen: "local-qwen" }
  }) as { key: { keyId: string } };
  const first = result.key.keyId;
  demo.consumer("first", "/keys", {
    name: "Second",
    assignments: { DeepSeek: "gateway" }
  });
  const { host, router } = await mount(
    "/guide?client=pi",
    false,
    source(),
    vi.fn(),
    directory,
    "member",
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
  demo.consumer("first", "/keys/" + first + "/revoke", { revision: 1 });
  button("刷新资格").click();
  await vi.waitFor(() => expect(host.textContent).toContain("已撤销或失效"));
  expect(host.querySelector("pre")).toBeNull();
  expect(router.currentRoute.value.query.keyId).toBe(first);
});
it("keeps copy, alias filtering and model-aware integration samples independent of management reads", async () => {
  const copy = vi.fn(async (_value: string) => {});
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
    expect(clients().map((c) => c.textContent)).toEqual([
      "Claude Code",
      "Codex",
      "Claude Desktop",
      "Pi",
      "Anthropic SDK",
      "HTTP"
    ]);
    const primary = host.querySelector<HTMLButtonElement>(".guide .copy-value")!;
    primary.click();
    expect(copy.mock.lastCall?.[0]).toContain('ANTHROPIC_MODEL="large"');
    expect(copy.mock.lastCall?.[0]).not.toMatch(/xllm_|xak_|DISCOVERY/);
    for (const client of ["http", "sdk"]) {
      await router.push("/llm/guide?model=small&client=" + client);
      await nextTick();
      host.querySelector<HTMLButtonElement>(".guide .copy-value")!.click();
      expect(copy.mock.lastCall?.[0]).toMatch(/"model":\s*"small"/);
      expect(copy.mock.lastCall?.[0]).not.toMatch(/models.list|v1\/models|xllm_|xak_/);
    }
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
      canCreateMembers: true
    },
    "member-issuer"
  );
  expect(host.querySelector(".brand-toggle[aria-label]")).toBeNull();
  expect(host.textContent).toContain("用户组决定可用的渠道和型号");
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

it("retires a Key withdrawn in another tab and links to its original history", async () => {
  const { host, config, api, edit, operations } = await memberSettings();
  const form = await edit("Retired");
  api.mockResolvedValueOnce(Response.json({ code: "key_required" }, { status: 403 }));
  form.dispatchEvent(new Event("submit", { cancelable: true }));
  const link = await vi.waitFor(() => {
    expect(host.querySelector("article")).toBeNull();
    const history = [...host.querySelectorAll("a")].find(
      (link) => link.textContent?.trim() === "查看历史消费"
    );
    expect(history).toBeDefined();
    return history!;
  });
  expect(link.getAttribute("href")).toContain(config.keyId);
  expect(operations()).toHaveLength(1);
});

it("keeps one member Key across history, analysis, recent calls and navigation", async () => {
  const a = "04d7d705-9bb6-4b50-a57e-b9dc03ec1e8d",
    b = "606b9646-bbbc-42ff-9707-78181bfb73f8";
  const rows = sampleCalls(models)
    .slice(0, 4)
    .map((row, i) => ({
      ...row,
      userId: i === 3 ? "bob" : "alice",
      consumptionKeyId: i === 2 ? b : a,
      consumptionKeyName: ["Agent A", "Agent A", "Editor B", "Other account"][i],
      ...(i === 1
        ? { outcome: "rejected" as const, reason: "key_paused", gatewayStatus: 403 }
        : {})
    }));
  const requests: URL[] = [];
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const u = new URL(String(url));
    requests.push(u);
    const path = u.pathname.replace("/api/v1/llm", "");
    const q = u.searchParams;
    if (path === "/usage")
      return Response.json(previewUsage(q, false, models, rows, "alice", false));
    const response = usagePreview(path, q, "alice", false, false, models, rows);
    if ("rows" in response && response.rows)
      for (const line of response.rows) {
        if (line.call.outcome === "completed")
          Object.assign(line, {
            debitStatus: "charged",
            debitedPoints: line.call.consumptionKeyId === a ? "20" : "80"
          });
      }
    return Response.json(response);
  });
  const { host, router } = await mount("/usage?key=" + a, false);
  const button = (name: string) =>
    [...host.querySelectorAll("button")].find(
      (btn) => btn.textContent?.trim() === name
    )!;
  const details = () =>
    host.querySelector('table[aria-label="使用明细"] tbody')?.textContent;
  const onlyA = async () =>
    vi.waitFor(() => {
      expect(details()).toContain("Agent A");
      expect(details()).not.toMatch(/Editor B|Other account/);
    });
  await onlyA();
  expect(requests).toHaveLength(1);
  expect(requests[0].searchParams.get("period")).toBe("today");
  expect(details()).toContain("20");
  button("昨天").click();
  await vi.waitFor(() =>
    expect(router.currentRoute.value.query.period).toBe("yesterday")
  );
  button("本次运行与近期样本").click();
  await vi.waitFor(() =>
    expect(requests.at(-1)?.searchParams.get("consumptionKeyId")).toBe(a)
  );
  await onlyA();
  expect(host.textContent).toContain("账号运行累计（全部 Key）");
  expect(host.textContent).toContain("筛选后 2 次");
  expect(host.textContent).toContain("拒绝");
  button("返回历史统计").click();
  await vi.waitFor(() =>
    expect(requests.at(-1)?.searchParams.get("period")).toBe("yesterday")
  );
  await onlyA();
  button("按模型或渠道分析").click();
  await vi.waitFor(() =>
    expect(requests.at(-1)?.searchParams.get("view")).toBe("analysis")
  );
  expect(requests.at(-1)?.searchParams.get("key")).toBe(a);
  button("返回消费明细").click();
  await onlyA();
  expect(requests.filter((r) => r.pathname.endsWith("/statistics"))).toHaveLength(1);
  const input = host.querySelector<HTMLInputElement>(
    'input[placeholder="Key ID，非密钥"]'
  )!;
  input.value = b;
  input.dispatchEvent(new Event("input"));
  await nextTick();
  input.form!.dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() => expect(router.currentRoute.value.query.key).toBe(b));
  await vi.waitFor(() => expect(details()).toContain("Editor B"));
  expect(details()).not.toContain("Agent A");
  router.back();
  await vi.waitFor(() => expect(router.currentRoute.value.query.key).toBe(a));
  await onlyA();
  router.forward();
  await vi.waitFor(() => expect(router.currentRoute.value.query.key).toBe(b));
  await vi.waitFor(() => expect(details()).toContain("Editor B"));
  button("清除 Key").click();
  await vi.waitFor(() => expect(router.currentRoute.value.query.key).toBeUndefined());
  await vi.waitFor(() => expect(details()).toContain("Agent A"));
  expect(details()).toContain("Editor B");
  expect(details()).not.toContain("Other account");
  expect(requests.every((r) => r.searchParams.get("scope") === "me")).toBe(true);
});

it("keeps history-only filters while changing the recent sample and clearing an exact lookup", async () => {
  const key = "04d7d705-9bb6-4b50-a57e-b9dc03ec1e8d";
  const calls = sampleCalls(models).map((row) => ({ ...row, consumptionKeyId: key }));
  const params: URLSearchParams[] = [];
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const { pathname, searchParams: q } = new URL(String(url));
    params.push(q);
    const path = pathname.replace("/api/v1/llm", "");
    return Response.json(
      path === "/usage"
        ? previewUsage(q, false, models, calls, "alice", false)
        : usagePreview(path, q, "alice", false, false, models, calls)
    );
  });
  const { host, router } = await mount(
    "/usage?key=" +
      key +
      "&streaming=false&period=custom&from=2026-10-01&to=2026-10-04",
    false
  );
  const click = (name: string) =>
    [...host.querySelectorAll("button")]
      .find((btn) => btn.textContent?.trim() === name)!
      .click();
  await vi.waitFor(() => expect(params.at(-1)?.get("streaming")).toBe("false"));
  click("本次运行与近期样本");
  await vi.waitFor(() => expect(host.textContent).toContain("返回历史明细后恢复"));
  const outcome = host.querySelector<HTMLSelectElement>('[aria-label="筛选结果"]')!;
  outcome.value = "rejected";
  outcome.dispatchEvent(new Event("change"));
  await vi.waitFor(() =>
    expect(router.currentRoute.value.query.outcome).toBe("rejected")
  );
  expect(params.at(-1)?.has("streaming")).toBe(false);
  click("返回历史统计");
  await vi.waitFor(() =>
    expect(Object.fromEntries(params.at(-1)!)).toMatchObject({
      key,
      from: "2026-10-01",
      to: "2026-10-05",
      streaming: "false",
      outcome: "rejected"
    })
  );
  await router.push("/llm/usage?key=" + key + "&messageId=exact-request");
  await vi.waitFor(() => expect(params.at(-1)?.get("messageId")).toBe("exact-request"));
  click("今天");
  await vi.waitFor(() =>
    expect(router.currentRoute.value.query.messageId).toBeUndefined()
  );
  expect(params.at(-1)?.get("key")).toBe(key);
});

it("loads latest history independently, reconciles on demand and keeps evidence out of member detail", async () => {
  const rows = sampleCalls(models).filter((r) => r.userId === "alice");
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const parsed = new URL(String(url));
    const path = parsed.pathname.replace("/api/v1/llm", "");
    return Response.json(
      usagePreview(path, parsed.searchParams, "alice", false, false, models, rows)
    );
  });
  const { host, router } = await mount("/usage", false);
  await vi.waitFor(() => expect(host.querySelector(".calls tbody tr")).toBeTruthy());
  expect(host.textContent).toContain("实际消费价值");
  expect(host.textContent).toContain("官方标准价值");
  expect(host.textContent).toContain("历史未启用");
  expect(calls.mock.calls[0][0]).toContain("/usage/history?scope=me");
  expect(calls.mock.calls[0][0]).not.toContain("snapshot");
  expect(calls.mock.calls[0][0]).toContain("observe=true");
  expect(calls.mock.calls[1][0]).toContain("/usage/statistics?scope=me");
  expect(host.textContent).not.toContain("首字 P90");
  [...host.querySelectorAll("button")]
    .find((b) => b.textContent?.includes("核对本次累计"))!
    .click();
  await vi.waitFor(() =>
    expect(calls.mock.calls.at(-1)?.[0]).toContain("snapshot=preview")
  );
  await vi.waitFor(() => expect(host.querySelector(".calls tbody tr")).toBeTruthy());
  expect(calls.mock.calls.at(-1)?.[0]).not.toContain("observe=true");
  const unvalued = host.querySelector<HTMLButtonElement>(".coverage-note button")!;
  expect(unvalued.textContent).toContain("历史未启用");
  unvalued.click();
  await vi.waitFor(() =>
    expect(calls.mock.calls.at(-1)?.[0]).toContain("consumptionPricing=legacy")
  );
  await vi.waitFor(() => expect(host.querySelector(".calls tbody tr")).toBeTruthy());
  expect(calls.mock.calls.at(-1)?.[0]).toContain("outcome=completed");
  host.querySelector<HTMLElement>(".calls tbody tr")!.click();
  await nextTick();
  expect(host.querySelector(".usage-detail")!.textContent).not.toMatch(
    /Worker ID|实际 Provider/
  );
  await router.push("/llm/usage?scope=global&messageId=" + rows[0].messageId);
  await vi.waitFor(() =>
    expect(host.querySelector(".usage-detail")?.textContent).toContain(
      rows[0].messageId!
    )
  );
  expect(calls.mock.calls.at(-1)?.[0]).toContain("scope=me&messageId=");
});

it("keeps detail available if summaries are rebuilding and bypasses statistics on trace", async () => {
  const rows = sampleCalls(models).filter((r) => r.userId === "alice");
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const parsed = new URL(String(url));
    const path = parsed.pathname.replace("/api/v1/llm", "");
    if (path === "/usage/statistics")
      return Response.json({ code: "usage_building" }, { status: 503 });
    return Response.json(
      usagePreview(path, parsed.searchParams, "alice", true, true, models, rows)
    );
  });
  const { host, router } = await mount("/usage", true);
  await vi.waitFor(() => expect(host.querySelector(".calls tbody tr")).toBeTruthy());
  expect(host.textContent).toContain("正在准备累计数据");
  calls.mockClear();
  await router.push("/llm/scheduling?tab=traces");
  await vi.waitFor(() => expect(host.textContent).toContain("历史调用追踪"));
  expect(
    calls.mock.calls.some(([path]) => String(path).includes("/usage/statistics"))
  ).toBe(false);
  expect(
    calls.mock.calls.some(([path]) => String(path).includes("/usage/history"))
  ).toBe(true);
});

it("starts global analysis with a bounded interval and derives trace groups from the returned calls", async () => {
  const rows = sampleCalls(models).filter((r) => r.userId === "alice");
  const requested: URL[] = [];
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const parsed = new URL(String(url));
    requested.push(parsed);
    const path = parsed.pathname.replace("/api/v1/llm", "");
    const data = usagePreview(
      path,
      parsed.searchParams,
      "alice",
      true,
      true,
      models,
      rows
    );
    if ("rows" in data && data.rows) {
      for (const [index, row] of data.rows.entries()) {
        Object.assign(row, {
          groupName: "历史签约组",
          groupId: "vip",
          groupIdentity:
            index % 2
              ? "606b9646-bbbc-42ff-9707-78181bfb73f8"
              : "04d7d705-9bb6-4b50-a57e-b9dc03ec1e8d"
        });
      }
    }
    return Response.json(data);
  });
  const { host, router } = await mount(
    "/usage",
    true,
    source(),
    vi.fn(),
    catalog,
    "admin"
  );
  function click(name: string) {
    [...host.querySelectorAll("button")]
      .find((b) => b.textContent?.trim() === name)!
      .click();
  }
  await vi.waitFor(() => expect(host.querySelector(".calls tbody tr")).toBeTruthy());
  click("全局使用");
  await vi.waitFor(() => expect(host.querySelector(".rank")).toBeTruthy());
  click("按模型或渠道分析");
  await vi.waitFor(() =>
    expect(
      requested.some(
        (r) =>
          r.searchParams.get("view") === "analysis" &&
          r.searchParams.get("period") === "15m" &&
          r.searchParams.get("groupBy") === "model"
      )
    ).toBe(true)
  );
  click("返回基础累计");
  await vi.waitFor(() =>
    expect(
      requested
        .filter((r) => r.pathname.endsWith("/usage/statistics"))
        .at(-1)
        ?.searchParams.get("period")
    ).toBe("7d")
  );
  requested.length = 0;
  await router.push("/llm/scheduling?tab=traces");
  await vi.waitFor(() => expect(host.textContent).toContain("全局调用"));
  click("全局调用");
  const options = () => [
    ...host.querySelectorAll<HTMLOptionElement>(
      'select[aria-label="历史用户组"] option'
    )
  ];
  await vi.waitFor(() => expect(options()).toHaveLength(3));
  expect(
    options()
      .map((o) => o.textContent)
      .join(" ")
  ).toMatch(/606b9646/);
  expect(
    options()
      .map((o) => o.textContent)
      .join(" ")
  ).toMatch(/04d7d705/);
  expect(requested.some((r) => r.pathname.endsWith("/usage/statistics"))).toBe(false);
});

it("keeps account controls reachable when the monthly report fails", async () => {
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url) =>
    String(url).endsWith("/agents")
      ? Response.json([
          {
            userId: "east",
            displayName: "华东团队",
            enabled: true,
            canEnroll: true,
            customers: 12
          }
        ])
      : Response.json({ code: "usage_busy" }, { status: 429 })
  );
  const { host } = await mount(
    "/agents",
    true,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin"
  );
  await vi.waitFor(() => expect(host.textContent).toContain("本月累计暂不可用"));
  const row = host.querySelector(".agency tbody tr");
  expect(row?.textContent).toContain("华东团队");
  expect(row?.textContent).not.toContain("重签密钥");
  expect(host.querySelector('a[href="/?view=users"]')?.textContent).toContain(
    "管理平台账号"
  );
});

it("loads personal usage only on entry and aborts a pending page on departure", async () => {
  const calls = vi
    .spyOn(globalThis, "fetch")
    .mockResolvedValueOnce(Response.json({ enabled: false }));
  const { host, router } = await mount("", false);
  expect(calls).not.toHaveBeenCalled();
  await router.push("/llm/usage?window=runtime");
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

it.each(["member", "admin"])(
  "keeps the recorded upstream 404 separate from current mapping links for %s",
  async (role) => {
    const admin = role === "admin";
    const record = {
      ...sampleCalls(models)[0],
      userId: "alice",
      gatewayStatus: 502,
      upstreamStatus: 404,
      outcome: "upstream_error" as const,
      reason: "upstream_http",
      model: "team/flash",
      requestedModel: "alias",
      actualApiProvider: "gateway",
      upstreamRequestModel: "vendor/flash",
      upstreamModel: undefined,
      receiptVerified: false,
      terminalWritten: false
    };
    vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
      const parsed = new URL(String(url));
      const path = parsed.pathname.replace("/api/v1/llm", "");
      return Response.json(
        path === "/usage"
          ? previewUsage(parsed.searchParams, admin, models, [record], "alice", admin)
          : usagePreview(path, parsed.searchParams, "alice", admin, admin, models, [
              record
            ])
      );
    });
    const query = "messageId=" + record.messageId;
    const { host, router } = await mount(
      "/usage?" + query,
      admin,
      source(),
      vi.fn(),
      catalog,
      role
    );
    const check = async () =>
      vi.waitFor(() => {
        const detail = host.querySelector(".usage-detail")!;
        expect(detail.textContent).toContain("网关 HTTP 502");
        expect(detail.textContent).toMatch(/上游 HTTP\s*404/);
        expect(detail.textContent).toContain("仅凭此状态无法判断");
        const mapping = detail.querySelector("details[open]")!;
        expect(mapping.textContent).toContain("vendor/flash");
        expect(mapping.textContent).toContain("team/flash");
        const links = [...detail.querySelectorAll("a")].map((a) =>
          a.getAttribute("href")
        );
        expect(links.some((link) => link?.includes("tab=actual-models"))).toBe(admin);
        expect(links.some((link) => link?.includes("tab=api-providers"))).toBe(admin);
      });
    await check();
    await router.push("/llm/usage?window=runtime&" + query);
    await vi.waitFor(() => expect(host.querySelector(".recent")).not.toBeNull());
    await check();
  }
);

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
    "/usage?window=runtime&messageId=" + id + "&scope=global",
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
  await router.push("/llm/usage?window=runtime&messageId=missing");
  await vi.waitFor(() => expect(host.textContent).toContain("未找到匹配调用"));
  expect(host.querySelector(".usage-detail")).toBeNull();
  expect(api.preview).not.toHaveBeenCalled();
});
it("rechecks an empty Playground link once using a fresh personal snapshot", async () => {
  const row = sampleCalls(models).find((r) => r.userId === "alice" && r.messageId)!;
  const reads: URLSearchParams[] = [];
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const { pathname, searchParams } = new URL(String(url));
    const visible = reads.length > 0;
    if (pathname.endsWith("/usage/history")) reads.push(searchParams);
    const data = usagePreview(
      pathname.replace("/api/v1/llm", ""),
      searchParams,
      "alice",
      false,
      false,
      models,
      visible ? [row] : []
    );
    return Response.json({ ...data, snapshot: visible ? "committed" : "pending" });
  });
  const { host } = await mount("/usage?messageId=" + row.messageId, false);
  await vi.waitFor(() =>
    expect(host.querySelector(".usage-detail")?.textContent).toContain(row.messageId!)
  );
  expect(calls).toHaveBeenCalledTimes(2);
  expect(reads).toHaveLength(2);
  expect(
    reads.every((q) => !q.has("snapshot") && !q.has("cursor") && !q.has("observe"))
  ).toBe(true);
  for (const q of reads) {
    expect(q.get("scope")).toBe("me");
    expect(q.get("messageId")).toBe(row.messageId);
  }
  expect(calls.mock.calls.every(([url]) => String(url).includes("/usage/"))).toBe(true);
});

it("abandons a pending Playground lookup when leaving usage", async () => {
  const calls = vi.spyOn(globalThis, "fetch").mockImplementation(async (url) => {
    const { pathname, searchParams } = new URL(String(url));
    return Response.json(
      usagePreview(
        pathname.replace("/api/v1/llm", ""),
        searchParams,
        "alice",
        false,
        false,
        models,
        []
      )
    );
  });
  const { router } = await mount("/usage?messageId=missing", false);
  await vi.waitFor(() =>
    expect(calls.mock.calls.at(-1)?.[0]).toContain("/usage/history?")
  );
  await router.push("/llm/");
  const sent = calls.mock.calls.length;
  await new Promise((resolve) => setTimeout(resolve, 450));
  expect(calls).toHaveBeenCalledTimes(sent);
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
      ...(i === 14
        ? {
            outcome: "execution_error" as const,
            reason: "invalid-worker-receipt",
            streaming: true,
            upstreamStatus: 200,
            nativeStop: true,
            receiptVerified: false,
            terminalWritten: false,
            requestedApiProviderName: "历史渠道",
            requestedApiProvider: "channel-a",
            actualApiProvider: "channel-a"
          }
        : {}),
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
  const { host, router, api } = await mount("/usage?window=runtime", "restricted");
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
  await router.push(trace.getAttribute("href")! + "&window=runtime");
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
    "历史渠道",
    "Worker 返回的执行回执无效",
    "已收到 message_stop",
    "本次可能已产生用量",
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
    "/llm/scheduling?tab=traces&window=runtime&messageId=" +
      rows[14].messageId +
      "&scope=global"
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
    "/usage?window=runtime",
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
it.each(["member", "member-issuer", "admin"])(
  "gates detailed supply and local tools for %s",
  async (role) => {
    const fetch = vi
      .spyOn(globalThis, "fetch")
      .mockImplementation(async () => new Response(null, { status: 403 }));
    const { host, api } = await mount(
      "/providers?tab=hosts",
      true,
      source(),
      vi.fn(),
      { ...catalog, consumptionEnabled: true },
      role
    );
    await vi.waitFor(() =>
      expect(api.configuration).toHaveBeenCalledWith(
        expect.anything(),
        role === "admin"
      )
    );
    const remote = host.querySelector('.remote-hosts[aria-label="远程 Host"]');
    if (role === "admin")
      await vi.waitFor(() => expect(remote?.textContent).toContain("审批目录读取失败"));
    expect(
      fetch.mock.calls.some(([path]) => String(path).endsWith("/supply/approvals"))
    ).toBe(role === "admin");
    expect(remote?.textContent?.includes("导入校验摘要") ?? false).toBe(
      role === "admin"
    );
    expect(remote?.textContent ?? "").not.toContain("添加账号");
    expect(remote?.querySelector("[aria-label^='编辑账号']")).toBeFalsy();
    expect(remote?.textContent ?? "").not.toContain("停用并编辑");
    expect(remote?.textContent?.includes("生成远程配置") ?? false).toBe(
      role === "admin"
    );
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
it.each(["stale", "address", "different target", "failed account", "success"])(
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
        if (scenario === "address")
          return Response.json({ code: "address" }, { status: 400 });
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
    const channels = host.querySelectorAll<HTMLButtonElement>(
      "#account-api-channel button"
    );
    expect(Array.from(channels, (c) => c.value)).toEqual(["vendor"]);
    expect(host.textContent).not.toMatch(/Chat Completions|Responses/);
    channels[0].click();
    await vi.waitFor(() =>
      expect(host.querySelector("#supply-edit")?.textContent).toContain(
        channel.endpoint
      )
    );
    const form = host.querySelector<HTMLFormElement>("#supply-edit")!;
    expect(host.querySelector(".channel-edit")).toBeNull();
    expect(form.textContent).toContain(channel.endpoint);
    expect(form.querySelector("input[type=password]")).toBeNull();
    expect(writes).toEqual([]);
    checkField(form, ".choice input[required]");
    await nextTick();
    let account = form;
    const submit = () =>
      account.dispatchEvent(new Event("submit", { cancelable: true }));
    submit();
    if (scenario === "success" || scenario === "failed account") {
      await vi.waitFor(() =>
        expect(host.querySelector("#upstream-key")).not.toBeNull()
      );
      expect(writes).toHaveLength(1);
      expect(bodyList[0]).not.toHaveProperty("apiKey");
      account = host.querySelector<HTMLFormElement>("#supply-edit")!;
      const key = account.querySelector<HTMLInputElement>("input[type=password]")!;
      key.value = "test-upstream-only";
      key.dispatchEvent(new Event("input"));
      checkField(account, 'input[value="small"]');
      checkField(account, ".choice input[required]");
      await nextTick();
      submit();
      await nextTick();
      expect(key.value).toBe("");
    }
    await vi.waitFor(() =>
      expect(host.textContent).toContain(
        scenario === "success"
          ? "已保存，等待启用"
          : scenario === "address"
            ? "无法解析渠道地址"
            : scenario === "failed account"
              ? "已保存的配置会保留"
              : "配置已由其他操作更新"
      )
    );
    expect(writes[0]).toMatch(/\/supply\/channels\/reference$/);
    expect(bodyList[0]).toEqual({
      revision: 2,
      id: expect.stringMatching(uuid),
      definitionId: "vendor",
      definitionRevision: 7
    });
    if (scenario !== "success") {
      submit();
      if (scenario === "failed account") {
        find("刷新核对")!.click();
        await vi.waitFor(() =>
          expect(host.textContent).toContain("当前 Host 未查到这份账号")
        );
      } else {
        expect(host.textContent).toContain("账号未提交");
        expect(host.textContent).not.toContain("核对账号 ID");
        expect(bodyList[0]).not.toHaveProperty("apiKey");
        expect(find("重新读取配置")).toBeTruthy();
      }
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
        id: "vendor-01"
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
  expect(group().querySelector('[role="switch"]')).toBeNull();
  expect(group().textContent).toContain("文本");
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
      host.querySelector<HTMLSelectElement>(
        '.model-batch select[aria-label="模型厂商"]'
      )?.value
    ).toBe("alpha")
  );
  expect(fetch.mock.calls).toHaveLength(before);
});
describe("Channel model selection and account onboarding", () => {
  async function click(host: Element, text: string) {
    const find = () =>
      [...host.querySelectorAll("button")].find(
        (b) => b.textContent?.trim().includes(text) && !b.disabled
      );
    await vi.waitFor(() => expect(find(), text).toBeDefined());
    find()!.click();
    await nextTick();
  }
  async function adopt(host: Element) {
    await vi.waitFor(() =>
      expect(host.querySelector("#supply-edit .choice input[required]")).not.toBeNull()
    );
    expect(host.querySelector("#upstream-key, .credential-options")).toBeNull();
    checkField(host, "#supply-edit .choice input[required]");
    await nextTick();
    host
      .querySelector("#supply-edit")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(host.textContent).toContain("保存账号"));
    return host.querySelector<HTMLFormElement>("#supply-edit")!;
  }
  it("confirms only the selected video destination before saving a separate account on a mixed channel", async () => {
    const demo = createDemo({ strict: true });
    const directory = demo.data.value.directory;
    const { addressMode, authentication, endpoint, modelMapping } =
      directory.apiProviders.video;
    demo.define(
      "apiProviders",
      "mixed",
      {
        displayName: "Three routes",
        protocols: {
          ...directory.apiProviders.direct.protocols,
          seedance: { addressMode, authentication, endpoint, modelMapping }
        }
      },
      directory.revision
    );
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
    await click(host, "Three routes");
    const form = await adopt(host);
    await click(form, "文本服务");
    expect(form.querySelector(".account-targets")?.textContent).toContain("Responses");
    await click(form, "视频服务");
    const targets = form.querySelector(".account-targets")!.textContent;
    expect(targets).toContain("/api/v3/contents/generations/tasks");
    expect(targets).not.toMatch(/Messages|Responses|deepseek/);
    checkField(form, ".choice input[required]");
    await nextTick();
    form.dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(host.textContent).toContain("已保存，等待启用"));
    const installed = demo.managed();
    const account = Object.values(installed.providers).find(
      (p) => installed.apiProviders[p.apiProvider].definitionId === "mixed"
    );
    expect(account).toMatchObject({
      enabled: false,
      installedWorkers: 0,
      modelsByProtocol: { seedance: ["doubao-seedance-2-0-fast-260128"] }
    });
  });
  function observedAccount(provider: string, route?: string, replica = "1") {
    const row = replicaRow("office", provider, replica, ["deepseek-flash"]);
    return {
      ...row,
      providerOwnerStatus: "registered" as const,
      providerUserId: "provider",
      workerProperties: {
        ...row.workerProperties,
        "llm.apiProvider": "deepseek-direct",
        ...(route ? { "llm.qualifiedApiProvider": route } : {})
      }
    };
  }
  it("never proposes a grant from a local name, a conflicting route or an obsolete model", async () => {
    const { inventory } = await import("../src/resources/inventory");
    const { serviceInventory } = await import("../src/resources/serviceInventory");
    const demo = createDemo();
    const workers = [
      observedAccount("unverified"),
      observedAccount("conflict", "deepseek-direct"),
      observedAccount("conflict", "anthropic-direct", "2"),
      observedAccount("stale", "anthropic-direct"),
      observedAccount("partial", "deepseek-direct"),
      observedAccount("partial", undefined, "2")
    ];
    const observed = inventory({
      loading: false,
      errors: [],
      sample: { ...sample, workers }
    });
    const services = serviceInventory(observed, demo.data.value.directory, true);
    const accounts = services.flatMap((g) => g.rows);
    expect(accounts).toHaveLength(4);
    expect(accounts.every((r) => !r.canShare)).toBe(true);
    expect(services.find((g) => !g.id)?.rows.map((a) => a.id)).toEqual([
      "conflict",
      "unverified"
    ]);
    expect(
      serviceInventory(observed, demo.data.value.directory, false).find((g) => !g.id)
        ?.rows
    ).toHaveLength(4);
  });

  it("keeps incomplete registrations separate until the operator refreshes the account list", async () => {
    const demo = createDemo();
    demo.reset(true);
    const account = observedAccount("first", "deepseek-direct");
    const api = source([account]);
    api.preview.mockResolvedValueOnce({
      ...sample,
      returnedCount: 1,
      sampledCount: 1,
      workers: [{ ...account, workerProperties: {} }]
    });
    const { host } = await mount(
      "/providers?tab=services",
      true,
      api,
      vi.fn(),
      { ...catalog, requireQualifiedChannels: true },
      "admin",
      demo
    );
    await vi.waitFor(() => expect(host.textContent).toContain("1 条记录缺少 Host"));
    const accountCard = () =>
      host.querySelector('.service-directory article[aria-label="DeepSeek Official"]');
    expect(accountCard()).toBeNull();
    expect(api.preview).toHaveBeenCalledTimes(1);
    await click(host, "重新核对账号");
    await vi.waitFor(() => expect(accountCard()).not.toBeNull());
    expect(host.textContent).not.toContain("重新核对账号");
    expect(api.preview).toHaveBeenCalledTimes(2);
    await click(accountCard()!, "账号和执行情况");
    expect(host.textContent).toContain("office / first");
  });
  it("opens bounded account details and carries the administrator's explicit trace scope only once", async () => {
    const demo = createDemo();
    const workers = Array.from({ length: 23 }, (_, i) =>
      observedAccount("account-" + i, "deepseek-direct")
    );
    const { host, router, api } = await mount(
      "/providers?tab=services",
      true,
      source(workers),
      vi.fn(),
      { ...catalog, requireQualifiedChannels: true, consumptionEnabled: true },
      "admin",
      demo
    );
    await vi.waitFor(() =>
      expect(host.querySelector(".service-directory .disclose")).not.toBeNull()
    );
    const list = host.querySelector(".service-directory")!;
    const card = [...list.querySelectorAll("article")].find((c) =>
      c.textContent?.includes("23 个账号")
    )!;
    expect(card.textContent).toContain("总容量未知");
    expect(card.querySelector(".account-row")).toBeNull();
    await click(card, "账号和执行情况");
    expect(card.querySelectorAll(".account-row")).toHaveLength(20);
    await click(card, "更多账号");
    expect(card.querySelectorAll(".account-row")).toHaveLength(23);
    const search = list.querySelector<HTMLInputElement>('input[type="search"]')!;
    search.value = "account-22";
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(card.querySelectorAll(".account-row")).toHaveLength(1);
    const row = [...card.querySelectorAll(".account-row")].find((r) =>
      r.textContent?.includes("office / account-22")
    )!;
    expect(row.textContent).toContain("使用与授权");
    expect(row.textContent).not.toContain("管理账号");
    const reads = api.preview.mock.calls.length;
    await click(row, "查看全局调用");
    await vi.waitFor(() => expect(host.querySelector(".usage.ledger")).not.toBeNull());
    const filter = (label: string) =>
      [...host.querySelectorAll(".usage.ledger label")]
        .find((l) => l.textContent?.trim() === label)
        ?.querySelector("input")?.value;
    expect(router.currentRoute.value.fullPath).toBe("/llm/scheduling?tab=traces");
    expect(filter("Host")).toBe("office");
    expect(filter("Provider 实例")).toBe("account-22");
    expect(
      host.querySelector(".ledger .switch [aria-pressed=true]")?.textContent
    ).toContain("全局调用");
    expect(api.preview.mock.calls).toHaveLength(reads);
    await router.push("/llm/usage");
    await router.push("/llm/scheduling?tab=traces&scope=global");
    await vi.waitFor(() =>
      expect(
        host.querySelector(".ledger .switch [aria-pressed=true]")?.textContent
      ).toContain("我的调用")
    );
    expect(filter("Host")).toBe("");
  });

  async function selectOutlets(host: Element, ...ids: string[]) {
    for (const id of ids) {
      const input = () =>
        host.querySelector<HTMLInputElement>('input[aria-label="出口 ' + id + '"]');
      await vi.waitFor(() => expect(input()?.disabled, id).toBe(false));
      expect(input()?.checked).toBe(false);
      checkField(host, 'input[aria-label="出口 ' + id + '"]');
      await nextTick();
      expect(input()?.checked).toBe(true);
    }
  }
  it("removes a drained built-in account and its empty Host channel without changing another Host", async () => {
    const demo = createDemo({ strict: true });
    const id = "gateway-01";
    const view = demo.managed();
    const definition = demo.data.value.directory;
    const channel = view.providers[id].apiProvider;
    const removeChannel = () =>
      demo.modify(
        { action: "remove-channel", id: channel },
        { revision: demo.managed().revision, confirmation: channel }
      );
    demo.modify({ action: "disable", id }, { revision: view.revision });
    expect(() => removeChannel()).toThrow();
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      source([]),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const button = (label: string) =>
      host.querySelector<HTMLButtonElement>('button[aria-label="' + label + '"]');
    await vi.waitFor(() => expect(host.querySelector(".services")).not.toBeNull());
    const expand = host.querySelector<HTMLButtonElement>(
      '.services .stopped[aria-expanded="false"]'
    );
    expand?.click();
    await vi.waitFor(() => expect(button("删除账号 " + id)).not.toBeNull());
    expect(button("删除账号 direct-01")).toBeNull();
    expect(button("删除空渠道 " + channel)).toBeNull();
    // The submit button lives in the drawer footer and targets the form by ID.
    document.body.append(host);
    try {
      button("删除账号 " + id)!.click();
      await click(host, "确认删除账号");
      await vi.waitFor(() =>
        expect(
          demo.managed().retiredIds,
          host.querySelector('[role="alert"]')?.textContent ?? ""
        ).toContain(id)
      );
      await vi.waitFor(() => expect(button("删除空渠道 " + channel)).not.toBeNull());
      button("删除空渠道 " + channel)!.click();
      await click(host, "确认删除空渠道");
      await vi.waitFor(() =>
        expect(demo.managed().apiProviders[channel]).toBeUndefined()
      );
      expect(demo.data.value.directory).toEqual(definition);
      expect(
        demo.data.value.instances.some((p) => p.id === id && p.host !== view.hostKey)
      ).toBe(true);
    } finally {
      host.remove();
    }
  });
  it("imports multiple Magpie channels at one address, keeps one model and skips existing accounts", async () => {
    const demo = createDemo();
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      source([]),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const fetch = vi.spyOn(globalThis, "fetch");
    const state = demo.data.value;
    const before = Object.keys(state.directory.actualModels).length;
    const old = state.instances.length;
    const choose = async () => {
      await click(host, "接入 Magpie");
      await vi.waitFor(() => expect(host.querySelector("#magpie-form")).not.toBeNull());
      host
        .querySelector("#magpie-form")!
        .dispatchEvent(new Event("submit", { cancelable: true }));
      await nextTick();
      for (const [provider, label] of [
        ["copilot", "GitHub Copilot"],
        ["gemini", "Gemini CLI"]
      ]) {
        await click(host.querySelector(".mp")!, label);
        const box = host.querySelector<HTMLInputElement>(
          'input[aria-label="' + provider + '/gemini-3.1-flash-lite"]'
        );
        expect(box).toBeTruthy();
        box!.checked = true;
        box!.dispatchEvent(new Event("change", { bubbles: true }));
        await nextTick();
      }
      await click(host, "下一步");
      await nextTick();
      for (const prefix of ["copilot", "gemini"]) {
        const field = host.querySelector<HTMLInputElement>(
          'input[aria-label="' + prefix + '/gemini-3.1-flash-lite 实际模型 ID"]'
        )!;
        if (!field.value) {
          field.value = "gemini-3.1-flash-lite";
          field.dispatchEvent(new Event("input"));
          await nextTick();
        }
      }
      if (host.textContent?.includes("本次无需保存")) return;
      expect(
        host.querySelector<HTMLButtonElement>(".mp-actions .solid-action")!.disabled
      ).toBe(true);
      checkField(host, 'input[aria-label="已核对网关与资源使用条件"]');
      await nextTick();
    };
    await choose();
    expect(host.textContent).toContain("1 个实际模型");
    expect(host.textContent).toContain("新增 2 个副本");
    await click(host, "确认添加供给");
    await vi.waitFor(() => expect(host.textContent).toContain("接入完成"));
    const created = demo.data.value.instances.slice(old);
    expect(created).toHaveLength(2);
    expect(created.every((p) => p.disabled && p.count === 1)).toBe(true);
    const routes = created.map((p) => demo.managed().apiProviders[p.channel]);
    expect(routes.map((r) => r.modelMapping["gemini-3.1-flash-lite"])).toEqual([
      "copilot/gemini-3.1-flash-lite",
      "gemini/gemini-3.1-flash-lite"
    ]);
    expect(Object.keys(demo.data.value.directory.actualModels)).toHaveLength(before);
    expect(JSON.stringify(demo.data.value)).not.toContain("demo-only");
    await click(host, "完成");
    await choose();
    expect(host.textContent).toContain("新增 0 个副本");
    expect(host.textContent).toContain("本次无需保存");
    expect(host.textContent).not.toContain("确认添加供给");
    const targets = [
      ...host.querySelectorAll<HTMLAnchorElement>(
        '.review a[aria-label^="查看已有账号"]'
      )
    ].map((a) => new URL(a.href).searchParams);
    expect(targets.map((q) => [q.get("host"), q.get("instance")])).toEqual(
      created.map((p) => [p.host, p.id])
    );
    await click(host, "完成");
    expect(demo.data.value.instances).toHaveLength(old + 2);
    expect(fetch).not.toHaveBeenCalled();
  });
  it("confirms a whole Magpie window and preserves the installed replicas", async () => {
    const demo = createDemo({ official: true });
    const sample = await previewObservations(demo.data.value).preview(
      group,
      new AbortController().signal
    );
    const { host } = await mount(
      "/providers?tab=instances&host=runtime-main&instance=magpie-demo",
      true,
      source(sample.workers),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const fetch = vi.spyOn(globalThis, "fetch");
    await click(host, "查看冷却");
    await vi.waitFor(() => expect(host.textContent).toContain("已确认唯一账号"));
    await click(host, "消耗5 小时");
    await vi.waitFor(() => expect(host.textContent).toContain("建议容量 4 / 8"));
    await click(host, "额度设置");
    const select = host.querySelector<HTMLSelectElement>(
      'select[aria-label="额度管理"]'
    )!;
    expect(select.value).toBe("observe");
    select.value = "protect";
    select.dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    const form = host.querySelector("#supply-edit")!;
    await vi.waitFor(() =>
      expect(
        form.querySelectorAll<HTMLInputElement>("input[type=checkbox]").length
      ).toBe(3)
    );
    const checks = form.querySelectorAll<HTMLInputElement>("input[type=checkbox]");
    checks[0].checked = true;
    checks[0].dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    form.dispatchEvent(new Event("submit", { cancelable: true }));
    await nextTick();
    expect(demo.managed().providers["magpie-demo"].quota?.mode).toBe("observe");
    checks[2].checked = true;
    checks[2].dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    form.dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() =>
      expect(demo.managed().providers["magpie-demo"].quota).toEqual({
        mode: "protect",
        source: "magpie",
        accountWindows: ["5h"]
      })
    );
    expect(demo.managed().providers["magpie-demo"].installedWorkers).toBe(8);
    expect(fetch).not.toHaveBeenCalled();
  });
  it("shows official windows, balance and non-disruptive settings in the local preview", async () => {
    const demo = createDemo({ official: true });
    const sample = await previewObservations(demo.data.value).preview(
      group,
      new AbortController().signal
    );
    const { host } = await mount(
      "/providers?tab=instances&host=runtime-main&instance=go-demo",
      true,
      source(sample.workers),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const fetch = vi.spyOn(globalThis, "fetch");
    await click(host, "查看冷却");
    await vi.waitFor(() => expect(host.textContent).toContain("每月"));
    expect(host.textContent).toContain("OpenCode Go 订阅");
    await click(host, "消耗每月");
    await vi.waitFor(() => expect(host.textContent).toContain("目标参与调度 4 / 8"));
    await click(host, "模拟查询异常");
    await vi.waitFor(() => expect(host.textContent).toContain("凭据验证失败"));
    await click(host, "额度设置");
    const select = host.querySelector(
      'select[aria-label="额度管理"]'
    ) as HTMLSelectElement;
    expect(select.value).toBe("protect");
    select.value = "observe";
    select.dispatchEvent(new Event("change", { bubbles: true }));
    await nextTick();
    host
      .querySelector("#supply-edit")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() =>
      expect(demo.managed().providers["go-demo"].quota?.mode).toBe("observe")
    );
    expect(demo.managed().providers["go-demo"].installedWorkers).toBe(8);
    expect(fetch).not.toHaveBeenCalled();
    expect(
      demo.quotaDemo("runtime-main", "balance-demo", "balance")?.quota.balances[0].total
    ).toBe(20);
    expect(
      demo.data.value.instances.find((p) => p.id === "balance-demo")?.quota?.automatic
    ).toBe(0);
  });
  it("applies and clears instance cooldown without changing enabled intent or credentials", async () => {
    const demo = createDemo();
    const sample = await previewObservations(demo.data.value).preview(
      group,
      new AbortController().signal
    );
    const selected = demo.data.value.instances.find(
      (p) => !p.disabled && p.host === "runtime-main"
    )!;
    const path =
      "/providers?tab=instances&host=" + selected.host + "&instance=" + selected.id;
    const { host } = await mount(
      path,
      true,
      source(sample.workers),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const fetch = vi.spyOn(globalThis, "fetch");
    await click(host, "查看冷却");
    await vi.waitFor(() => expect(host.textContent).toContain("目标参与调度 8 / 8"));
    await click(host, "消耗5 小时");
    await vi.waitFor(() => expect(host.textContent).toContain("目标参与调度 4 / 8"));
    await click(host, "消耗5 小时");
    await vi.waitFor(() => expect(host.textContent).toContain("目标参与调度 2 / 8"));
    await click(host, "消耗5 小时");
    await vi.waitFor(() =>
      expect(host.textContent).toContain("8 / 8 个当前副本冷却中")
    );
    expect(host.textContent).toContain("借用 direct-02");
    await click(host, "模拟过期");
    await vi.waitFor(() => expect(host.textContent).toContain("数据过期"));
    await click(host, "刷新额度并充值");
    await vi.waitFor(() => expect(host.textContent).toContain("等待冷却到期"));
    await click(host, "推进 3 分钟");
    await vi.waitFor(() => expect(host.textContent).toContain("复用 direct-01"));
    await click(host, "临时冷却");
    const credential = selected.credential;
    host
      .querySelector(".cooldown form")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(selected.cooldownUntil).toBeGreaterThan(Date.now()));
    expect(selected.disabled).toBeFalsy();
    expect(selected.credential).toBe(credential);
    await click(host, "提前解除");
    host
      .querySelector(".cooldown form")!
      .dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(selected.cooldownUntil).toBeUndefined());
    expect(fetch).not.toHaveBeenCalled();
  });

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
      apiProviders: Object.fromEntries(
        ["one", "two"].map((id) => [
          id,
          {
            definitionId: id,
            definitionRevision: 1,
            endpoint: channel(id).endpoint,
            authentication: "bearer",
            modelMapping: channel(id).modelMapping
          }
        ])
      ),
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
    const chooser = () => host.querySelector("#account-api-channel");
    async function pick(id: string) {
      await vi.waitFor(() => expect(chooser()).not.toBeNull());
      chooser()!
        .querySelector<HTMLButtonElement>('button[value="' + id + '"]')!
        .click();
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
    expect(secret()).toBeNull();
    expect(accountForm.querySelector(".available-models")).toBeNull();
    expect(accountForm.querySelector(".choice input[required]")).toBeNull();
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
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    await click(host.querySelector(".channel-dialog .form-actions")!, "取消");
    await vi.waitFor(() =>
      expect(
        chooser()?.querySelector<HTMLButtonElement>("button[aria-pressed=true]")?.value
      ).toBe("one")
    );
    expect(secret().value).toBe("");
    secret().value = "test-only";
    secret().dispatchEvent(new Event("input"));
    checkField(host, ".choice input[required]");
    await nextTick();
    await click(host, "核对并扩展渠道模型");
    expect(host.querySelector(".channel-edit")).not.toBeNull();
    expect(host.querySelector("#supply-edit")).toBeNull();
    await click(host.querySelector(".channel-edit .form-actions")!, "取消");
    await vi.waitFor(() => expect(chooser()).not.toBeNull());
    expect(secret().value).toBe("");
    expect(host.querySelector(".available-models input:checked")).not.toBeNull();
    expect(host.querySelector(".choice input[required]:checked")).toBeNull();
    expect(host.textContent).not.toContain("OpenCode Go");
    expect(fetch.mock.calls.some(([, init]) => init?.method === "POST")).toBe(false);
  });
  it("offers three prepared services without granting them or registering models during account creation", async () => {
    const demo = createDemo();
    demo.reset(true);
    const directory = demo.data.value.directory;
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const grants = demo.consumer("alice", "/consumption") as Record<string, unknown>;
    const defaults = ["opencode-go", "deepseek-direct", "anthropic-direct"];
    for (const id of defaults) {
      expect(grants[id]).toBeUndefined();
      for (const model of Object.keys(directory.apiProviders[id].modelMapping)) {
        expect(directory.actualModels[model].modelProvider).toBeTruthy();
      }
    }
    expect(
      directory.apiProviders["anthropic-direct"].modelMapping["claude-haiku-5-5"]
    ).toBe("claude-haiku-5-5");
    await click(host, "添加账号");
    await vi.waitFor(() =>
      expect(host.querySelector("#account-api-channel")).not.toBeNull()
    );
    const form = host.querySelector<HTMLFormElement>("#supply-edit")!;
    expect(
      [...form.querySelectorAll<HTMLButtonElement>("#account-api-channel button")]
        .slice(0, 3)
        .map((button) => button.value)
    ).toEqual(defaults);
    await click(form, "OpenCode Go");
    expect(host.querySelector(".channel-edit")).toBeNull();
    const entry = await adopt(host);
    expect(entry.querySelectorAll(".available-models input")).toHaveLength(2);
    expect(
      entry.querySelector<HTMLSelectElement>('select[aria-label="账号使用类型"]')?.value
    ).toBe("subscription");
    expect(demo.managed().providers).toEqual({});
    checkField(entry, 'input[value="glm-5.3"]');
    checkField(entry, ".choice input[required]");
    await nextTick();
    entry.dispatchEvent(new Event("submit", { cancelable: true }));
    await vi.waitFor(() => expect(host.textContent).toContain("已保存，等待启用"));
    expect(demo.data.value.directory).toEqual(directory);
    const instance = Object.values(demo.managed().providers)[0];
    expect(instance.models).toEqual(["glm-5.3"]);
    expect(instance.enabled).toBe(false);
    demo.reset();
    expect(demo.data.value.directory.apiProviders["opencode-go"]).toEqual(
      directory.apiProviders["opencode-go"]
    );
  });
  it("extends an existing channel from the account form without adopting it or expanding the account silently", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const demo = createDemo();
    demo.reset(true);
    const dir = demo.data.value.directory;
    const initial = "claude-haiku-5-5-coding";
    dir.actualModels[initial] = { modelProvider: "Anthropic" };
    dir.apiProviders["opencode-go"].modelMapping = { [initial]: "claude-haiku-5-5" };
    const observations = source();
    observations.configuration.mockResolvedValue({
      ...config,
      models: [
        ...config.models,
        ...[initial, "glm-5.3", "kimi-k3.1-pro"].map((modelId) => ({
          ...config.models[0],
          modelId,
          modelProvider: undefined
        }))
      ]
    });
    const { host } = await mount(
      "/providers?tab=instances",
      true,
      observations,
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await click(host, "添加账号");
    await click(host, "OpenCode Go");
    checkField(host, 'input[value="' + initial + '"]');
    await nextTick();
    await click(host, "核对并扩展渠道模型");
    const editor = host.querySelector(".channel-edit")!;
    await click(editor, "全部候选");
    await selectOutlets(editor, "glm-5.3", "kimi-k3.1-pro");
    await click(editor, "保存渠道");
    await vi.waitFor(() =>
      expect(host.querySelectorAll(".available-models input")).toHaveLength(3)
    );
    expect(host.querySelectorAll(".available-models input:checked")).toHaveLength(1);
    expect(
      host.querySelector(".available-models input:checked")?.getAttribute("value")
    ).toBe(initial);
    expect(demo.data.value.directory.apiProviders["opencode-go"].modelMapping).toEqual({
      [initial]: "claude-haiku-5-5",
      "glm-5.3": "glm-5.3",
      "kimi-k3.1-pro": "kimi-k3.1-pro"
    });
    expect(demo.managed().apiProviders).toEqual({});
    expect(demo.managed().providers).toEqual({});
  });
  it("adopts a Host address once and reuses it for two accounts without credentials", async () => {
    const demo = createDemo({ prepared: false });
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
    const option = '#account-api-channel button[value="local-qwen"]';
    await vi.waitFor(() => expect(host.querySelector(option)).not.toBeNull());
    host.querySelector<HTMLButtonElement>(option)!.click();
    await nextTick();
    const field = host.querySelector<HTMLInputElement>('input[aria-label="服务地址"]')!;
    field.value = "http://qwen:11434";
    field.dispatchEvent(new Event("input"));
    await nextTick();
    const endpoint = field.value + "/v1/messages";
    const references = vi.spyOn(demo, "useDefinition").mockImplementationOnce(() => {
      throw new SupplyFailure("dns_proxy");
    });
    const writes = vi.spyOn(demo, "modify");
    for (let i = 0; i < 2; i++) {
      let form = host.querySelector<HTMLFormElement>("#supply-edit")!;
      expect(form.querySelector("#upstream-key, .credential-options")).toBeNull();
      expect(form.textContent).toContain(endpoint);
      expect(form.textContent).toContain("免认证");
      checkField(form, ".available-models input");
      checkField(form, ".choice input[required]");
      await nextTick();
      if (!i) {
        const count = form.querySelector<HTMLInputElement>(
          'input[aria-label="并发容量"]'
        )!;
        count.value = "3";
        count.dispatchEvent(new Event("input"));
        await nextTick();
        checkField(form, ".choice input[required]");
        await nextTick();
        form.dispatchEvent(new Event("submit", { cancelable: true }));
        await vi.waitFor(() => expect(host.textContent).toContain("账号未提交"));
        expect(host.textContent).toContain("Fake-IP");
        expect(host.textContent).not.toContain("核对账号 ID");
        expect(writes).not.toHaveBeenCalled();
        expect(references).toHaveBeenCalledTimes(1);
        expect(form.querySelector(".choice input[required]:checked")).toBeNull();
        expect(form.querySelector(".available-models input:checked")).not.toBeNull();
        expect(count.value).toBe("3");
        expect(field.matches(":disabled")).toBe(false);
        form = await adopt(host);
        expect(
          form.querySelector<HTMLInputElement>('input[aria-label="并发容量"]')?.value
        ).toBe("3");
        expect(form.querySelector(".available-models input:checked")).not.toBeNull();
        checkField(form, ".choice input[required]");
        await nextTick();
      }
      form.dispatchEvent(new Event("submit", { cancelable: true }));
      await vi.waitFor(() => expect(host.textContent).toContain("已保存，等待启用"));
      if (!i) {
        await click(host, "继续添加账号");
        await vi.waitFor(() =>
          expect(host.querySelector("#supply-edit")).not.toBeNull()
        );
        expect(host.querySelector('input[aria-label="服务地址"]')).toBeNull();
      }
    }
    const current = demo.managed();
    expect(references).toHaveBeenCalledTimes(2);
    expect(Object.values(current.apiProviders)).toEqual([
      expect.objectContaining({ endpoint, authentication: "none", addressMode: "host" })
    ]);
    expect(Object.keys(current.providers)).toHaveLength(2);
    expect(
      Object.values(current.providers).every(
        (p) => !p.credentialConfigured && !p.enabled
      )
    ).toBe(true);
    expect(
      writes.mock.calls.every(
        ([, body]) =>
          !Object.hasOwn(body, "apiKey") && !Object.hasOwn(body, "demoCredential")
      )
    ).toBe(true);
    expect(
      demo.data.value.directory.apiProviders["local-qwen"].endpoint
    ).toBeUndefined();
  });
  it("saves only explicit channel selections and adds an independent subset to each account", async () => {
    const demo = createDemo({ prepared: false });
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
    const choices = host.querySelectorAll<HTMLButtonElement>(
      "#account-api-channel button"
    );
    expect(Array.from(choices, (c) => c.value)).toEqual([
      "direct",
      "gateway",
      "aggregator",
      "local-qwen",
      "research"
    ]);
    expect(host.textContent).not.toContain("OpenCode Go");
    expect(host.textContent).not.toContain("常用服务模板");
    expect(host.querySelector("#supply-edit .available-models")).toBeNull();
    expect(host.querySelector('[aria-label="演示凭据"]')).toBeNull();
    expect(host.textContent).not.toContain("请通过管理 API 登记");
    await click(host, "添加 API 渠道");
    const editor = host.querySelector(".channel-edit")!;
    expect(editor.querySelector("#channel-address")).not.toBeNull();
    expect(host.querySelector(".xa-picker")).toBeNull();
    expect(host.querySelector("select[aria-label='访问方式']")?.textContent).toContain(
      "由 Host 指定地址"
    );
    const actual = host.querySelector<HTMLInputElement>(
      ".channel-edit input[aria-label='实际模型']"
    )!;
    const upstream = host.querySelector<HTMLInputElement>(
      ".channel-edit input[aria-label='上游请求模型']"
    )!;
    actual.value = "small";
    actual.dispatchEvent(new Event("input"));
    await nextTick();
    expect(upstream.value).toBe("small");
    upstream.value = "vendor/one";
    upstream.dispatchEvent(new Event("input"));
    actual.value = "large";
    actual.dispatchEvent(new Event("input"));
    await nextTick();
    expect(upstream.value).toBe("vendor/one");
    await click(host, "OpenCode Go");
    await click(host, "返回手动填写");
    await nextTick();
    expect(
      host.querySelector<HTMLInputElement>(
        ".channel-edit input[aria-label='上游请求模型']"
      )!.value
    ).toBe("vendor/one");
    await click(host, "DeepSeek Official");
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    expect(host.querySelector("#supply-edit")).toBeNull();
    expect(demo.data.value.directory.apiProviders["deepseek-direct"]).toBeUndefined();
    const service = host.querySelector(".channel-edit")!;
    expect(service).toBe(editor);
    expect(host.querySelectorAll(".channel-dialog")).toHaveLength(1);
    const provider = indexSnapshot(JSON.parse(rawCatalog)).providers.get("deepseek")!;
    const flash = provider.get("deepseek-flash")!.model!.id,
      pro = provider.get("deepseek-v4-pro")!.model!.id;
    for (const [actual, upstream] of [
      [flash, "deepseek-flash"],
      [pro, "deepseek-v4-pro"]
    ]) {
      for (const [label, value] of [
        ["实际模型 ID", actual],
        ["上游请求型号", upstream]
      ]) {
        const field = service.querySelector<HTMLInputElement>(
          'input[aria-label="' + label + '"]'
        )!;
        field.value = value;
        field.dispatchEvent(new Event("input"));
      }
      await click(service, "添加型号");
    }
    expect(service.querySelectorAll(".template-editor article")).toHaveLength(2);
    expect(service.textContent).toContain("https://api.deepseek.com/responses");
    await click(service, "保存渠道");
    await vi.waitFor(() =>
      expect(
        host.querySelector<HTMLButtonElement>(
          "#supply-edit #account-api-channel button[aria-pressed=true]"
        )?.value
      ).toBe("deepseek-direct")
    );
    expect(Object.keys(demo.managed().apiProviders)).toHaveLength(0);
    expect(Object.keys(demo.managed().providers)).toHaveLength(0);
    const registered = demo.data.value.directory.revision;
    async function saveAccount(model: string) {
      const form = host.querySelector<HTMLFormElement>("#supply-edit")!;
      for (const input of form.querySelectorAll<HTMLInputElement>(
        ".protocol-models input"
      )) {
        if (input.checked !== (input.value === model)) {
          input.checked = !input.checked;
          input.dispatchEvent(new Event("change", { bubbles: true }));
        }
        await nextTick();
      }
      expect(
        [
          ...form.querySelectorAll<HTMLInputElement>(".protocol-models input:checked")
        ].map((e) => e.value)
      ).toEqual([model, model]);
      checkField(form, ".choice input[required]");
      await nextTick();
      form.dispatchEvent(new Event("submit", { cancelable: true }));
      await vi.waitFor(() => expect(host.textContent).toContain("已保存，等待启用"));
    }
    const form = await adopt(host);
    expect(form.querySelectorAll(".protocol-models input:checked")).toHaveLength(4);
    form.querySelectorAll<HTMLButtonElement>(".quick-count button")[2].click();
    await click(form, "凭据 C");
    const usage = form.querySelector<HTMLSelectElement>(
      'select[aria-label="账号使用类型"]'
    )!;
    usage.value = "subscription";
    usage.dispatchEvent(new Event("change"));
    await nextTick();
    expect(host.querySelector(".account-summary")?.textContent).toContain(
      "2 个模型共享 4 并发"
    );
    expect(
      form.querySelector(".credential-options button[aria-pressed=true]")?.textContent
    ).toContain("凭据 C");
    await saveAccount(flash);
    const original = demo.managed();
    const directory = demo.data.value.directory;
    expect(directory.revision).toBe(registered);
    expect(directory.apiProviders["deepseek-direct"].modelMapping).toEqual({
      [flash]: "deepseek-flash",
      [pro]: "deepseek-v4-pro"
    });
    const [id, p] = Object.entries(original.providers)[0];
    expect(p.models).toEqual([flash]);
    expect(p.modelsByProtocol).toEqual({
      anthropic_messages: [flash],
      openai_responses: [flash]
    });
    expect(p.maxParallel).toBe(4);
    expect(p.usageType).toBe("subscription");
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
    await vi.waitFor(() =>
      expect(
        host.querySelector("#supply-edit .protocol-models input:checked")
      ).not.toBeNull()
    );
    const second = host.querySelector<HTMLFormElement>("#supply-edit")!;
    expect(
      second.querySelector<HTMLInputElement>(".protocol-models input:checked")?.value
    ).toBe(flash);
    expect(second.querySelector(".choice input[required]:checked")).toBeNull();
    expect(
      second.querySelector(".credential-options button[aria-pressed=true]")?.textContent
    ).not.toContain("凭据 C");
    expect(
      second.querySelector<HTMLInputElement>('input[aria-label="并发容量"]')?.value
    ).toBe("4");
    await saveAccount(pro);
    const current = demo.managed();
    expect(current.providers[id]).toEqual(enabled.providers[id]);
    expect(
      Object.values(current.providers).find((v) => v.models.includes(pro))?.apiProvider
    ).toBe(p.apiProvider);
    expect(demo.data.value.directory.revision).toBe(directory.revision);
    expect(current.revision).toBe(enabled.revision + 1);
  });
  it("reuses the same actual model across channels and shows the proposed maker", async () => {
    const demo = createDemo({ prepared: false });
    const api = source();
    api.configuration.mockResolvedValue({
      ...config,
      models: [
        ...config.models,
        {
          ...config.models[0],
          modelId: "claude-haiku-5-5",
          modelProvider: "Anthropic"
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
        host.querySelectorAll("#account-api-channel button[value=gateway]")
      ).toHaveLength(1)
    );
    expect(host.textContent).not.toContain("Anthropic Official");
    await click(host, "添加 API 渠道");
    await click(host, "Anthropic Official");
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    expect(host.querySelector("#supply-edit")).toBeNull();
    expect(
      host.querySelector<HTMLButtonElement>(
        ".channel-edit .form-actions .solid-action"
      )!.disabled
    ).toBe(true);
    await vi.waitFor(() =>
      expect(
        host.querySelector<HTMLInputElement>(
          'input[aria-label="出口 claude-haiku-5-5"]'
        )?.disabled
      ).toBe(false)
    );

    await selectOutlets(host, "claude-sonnet-5-5", "claude-opus-5-5");
    await click(host.querySelector(".channel-edit")!, "保存渠道");
    await vi.waitFor(() => expect(host.querySelector("#supply-edit")).not.toBeNull());
    const form = host.querySelector("#supply-edit")!;
    expect(form.textContent).not.toContain("厂商未指定");
    expect(form.textContent).toContain("Anthropic · 已登记");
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
  it("lists every exit with no preselection and keeps the chosen variant without a Host write", async () => {
    const demo = createDemo({ prepared: false });
    const prior = demo.managed();
    const observations = source();
    observations.configuration.mockResolvedValue({
      ...config,
      models: demo.data.value.models.map((m) => ({
        ...config.models[0],
        modelId: m.id,
        modelProvider: m.maker
      }))
    });
    const { host, api } = await mount(
      "/providers?tab=api-providers",
      true,
      observations,
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await click(host, "添加 API 渠道");
    await vi.waitFor(() =>
      expect(host.querySelector(".definition-form #channel-address")).not.toBeNull()
    );
    expect(host.querySelector(".xa-picker")).toBeNull();
    const name = host.querySelector<HTMLInputElement>("input[aria-label='渠道名称']")!;
    const channelDialog = host.querySelector(".channel-dialog");
    name.value = "My relay";
    name.dispatchEvent(new Event("input"));
    await click(host, "OpenCode Go");
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    expect(host.querySelector<HTMLInputElement>("#channel-address")?.value).toContain(
      "opencode.ai/"
    );
    expect(host.querySelector(".channel-dialog")).toBe(channelDialog);
    expect(host.querySelector("input[aria-label='渠道名称']")).toBe(name);
    const preset = host.querySelector(".channel-edit")!;
    expect(preset.textContent).not.toMatch(/模型厂商 ID|新厂商显示名|补齐模型库信息/);
    const go = indexSnapshot(JSON.parse(rawCatalog)).providers.get("opencode-go")!;
    await vi.waitFor(() =>
      expect(preset.querySelectorAll(".options input")).toHaveLength(go.size)
    );
    expect(preset.querySelectorAll(".options input:checked")).toHaveLength(0);
    expect(
      host.querySelector<HTMLButtonElement>(
        ".channel-edit .form-actions .solid-action"
      )!.disabled
    ).toBe(true);
    expect(preset.textContent).not.toContain("精选");
    await selectOutlets(preset, "glm-5.3-fast", "kimi-k3.1-pro");
    expect(
      preset.querySelector<HTMLInputElement>('[aria-label="出口 glm-5.3"]')!.disabled
    ).toBe(true);
    await click(preset, "从模型库添加");
    expect(preset.querySelectorAll(".makers button[aria-pressed=true]")).toHaveLength(
      2
    );
    expect(
      preset.querySelector<HTMLButtonElement>('.makers button[value="DeepSeek"]')!
        .disabled
    ).toBe(false);
    preset.querySelector<HTMLButtonElement>('.makers button[value="Qwen"]')!.click();
    await nextTick();
    expect(preset.querySelector('[aria-label="移除 Qwen Coder"]')).not.toBeNull();
    expect(preset.querySelector('[aria-label="移除 Qwen3 1.7B"]')).not.toBeNull();
    preset.querySelector<HTMLButtonElement>('.makers button[value="Qwen"]')!.click();
    await nextTick();
    await click(host, "返回手动填写");
    await vi.waitFor(() =>
      expect(
        host.querySelector<HTMLInputElement>("input[aria-label='渠道名称']")?.value
      ).toBe("My relay")
    );
    // Returning to the custom draft never writes a definition.
    expect(demo.data.value.directory.apiProviders["opencode-go"]).toBeUndefined();
    await click(host, "OpenCode Go");
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    expect(host.querySelector("#supply-edit")).toBeNull();
    expect(host.querySelector(".channel-dialog")).toBe(channelDialog);
    expect(
      host.querySelector<HTMLInputElement>('[aria-label="出口 glm-5.3-fast"]')!.checked
    ).toBe(true);
    expect(
      host.querySelector<HTMLInputElement>('[aria-label="出口 kimi-k3.1-pro"]')!.checked
    ).toBe(true);
    checkField(host, 'input[aria-label="出口 glm-5.3-fast"]', false);
    await nextTick();
    await selectOutlets(host, "glm-5.3");
    expect(
      host.querySelector<HTMLInputElement>('[aria-label="出口 glm-5.3-fast"]')!.disabled
    ).toBe(true);
    await click(preset, "保存渠道");
    await vi.waitFor(() =>
      expect(demo.data.value.directory.apiProviders["opencode-go"]).toBeDefined()
    );
    expect(Object.keys(demo.data.value.directory.modelProviders)).toEqual(
      expect.arrayContaining(["Zhipu", "Moonshot"])
    );
    expect(demo.data.value.directory.apiProviders["opencode-go"].modelMapping).toEqual({
      "glm-5.3": "glm-5.3",
      "kimi-k3.1-pro": "kimi-k3.1-pro"
    });
    expect(demo.managed().revision).toEqual(prior.revision);
    expect(api.preview).not.toHaveBeenCalled();
  });
  it("shows the installed model facts, protects channel references and deletes an unused model", async () => {
    const demo = createDemo();
    demo.define(
      "actualModels",
      "unused",
      { modelProvider: "Anthropic", aliases: ["discard-this"] },
      demo.data.value.directory.revision
    );
    const { host, router } = await mount(
      "/providers?tab=actual-models&definition=claude-haiku-5-5",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const remove = () =>
      [...host.querySelectorAll("button")].find(
        (b) => b.textContent?.trim() === "删除实际模型"
      )!;
    await vi.waitFor(() =>
      expect(host.querySelector(".facts")?.textContent).toContain("上下文窗口")
    );
    const facts = host.querySelector(".facts")!.textContent!;
    expect(facts).toContain("文本、图片");
    expect(facts).toContain("官方参考价");
    expect(facts).toContain("models.dev");
    expect(host.textContent).not.toContain("设置价格");
    const mapping = host.querySelector(".model-channels")!;
    expect(mapping.textContent).toContain("上游请求名");
    expect(mapping.querySelector("a")?.getAttribute("href")).toContain(
      "tab=api-providers"
    );
    expect(remove().disabled).toBe(true);
    await router.push("/llm/providers?tab=actual-models&definition=unused");
    await vi.waitFor(() => expect(remove().disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
    remove().click();
    expect(demo.data.value.directory.actualModels.unused).toBeDefined();
    confirm.mockReturnValue(true);
    remove().click();
    await vi.waitFor(() =>
      expect(demo.data.value.directory.actualModels.unused).toBeUndefined()
    );
    expect(catalogOf(demo.data.value, false).models).not.toContain("unused");
    expect(demo.data.value.directory.actualModels["claude-haiku-5-5"]).toBeDefined();
    confirm.mockRestore();
  });
  it("uses registered models immediately and has no publication toggle", async () => {
    const demo = createDemo();
    const before = demo.data.value;
    const { host } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const list = host.querySelector(".maker-list")!;
    const makers = Array.from(
      host.querySelectorAll<HTMLOptionElement>('select[aria-label="厂商"] option'),
      (option) => option.value
    ).filter((value) => value && value !== "@none");
    expect(makers).toEqual(Object.keys(before.directory.modelProviders).sort());
    expect(list.textContent).not.toContain("上架");
    expect(list.querySelector('[role="switch"]')).toBeNull();
    expect(catalogOf(demo.data.value, false).models).toContain("deepseek-pro");
    expect(demo.data.value.directory).toBe(before.directory);
    expect(demo.data.value.instances).toBe(before.instances);
    expect(demo.data.value.channels).toBe(before.channels);
  });
  it("makes new authorized chat models available without a publication or client switch", async () => {
    const demo = createDemo({ prepared: false });
    demo.data.value.models.push({
      id: "glm-5.3",
      maker: "",
      aliases: []
    });
    const observations = source();
    observations.configuration.mockResolvedValue({
      ...config,
      models: [
        ...config.models,
        {
          ...config.models[0],
          modelId: "glm-5.3",
          modelProvider: undefined
        }
      ]
    });
    const { host, api } = await mount(
      "/providers?tab=actual-models",
      true,
      observations,
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    expect(host.textContent).not.toContain("新增厂商");
    await click(host, "添加模型");
    await chooseMaker(host, "Zhipu");
    await vi.waitFor(() =>
      expect(
        host.querySelector('.model-batch input[aria-label="选择 glm-5.3"]')
      ).not.toBeNull()
    );
    checkField(host, '.model-batch input[aria-label="选择 glm-5.3"]');
    await nextTick();
    expect(host.querySelector(".model-batch .review")?.textContent).toContain(
      "glm-5.3"
    );
    await confirmBatch(host);
    await vi.waitFor(() =>
      expect(demo.data.value.directory.actualModels["glm-5.3"]?.modelProvider).toBe(
        "Zhipu"
      )
    );
    expect(demo.data.value.directory.modelProviders.Zhipu.displayName).toBe("Zhipu");
    const after = catalogOf(demo.data.value, false);
    expect(after.models).toContain("glm-5.3");
    expect(after.playgroundModels).toContain("glm-5.3");
    expect(api.preview).not.toHaveBeenCalled();
  });
  async function chooseMaker(root: Element, id: string) {
    const find = () =>
      root.querySelector<HTMLSelectElement>(
        '.model-batch select[aria-label="模型厂商"]'
      );
    await vi.waitFor(() => expect(find()).not.toBeNull());
    const select = find()!;
    select.value = id;
    select.dispatchEvent(new Event("change"));
    await nextTick();
  }
  async function pasteBatch(root: Element, ids: string) {
    if (!root.querySelector("textarea")) await click(root, "粘贴 JSON");
    const input = root.querySelector("textarea")!;
    input.value = ids;
    input.dispatchEvent(new Event("input"));
    await nextTick();
    await click(root, "加入清单");
  }
  it("previews a pasted library batch without writes and keeps selections outside the search result", async () => {
    const demo = createDemo({ prepared: false });
    const prior = demo.data.value.directory;
    const { host } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    expect(host.querySelector('[aria-label="搜索标准模型"]')).toBeNull();
    await click(host, "添加模型");
    await vi.waitFor(() => expect(host.querySelector(".model-batch")).not.toBeNull());
    const dialog = host.querySelector(".model-batch")!;
    await pasteBatch(
      dialog,
      '{"modelProvider":"Anthropic","models":["claude-sonnet-5-5","claude-opus-5-5"]}'
    );
    expect(
      dialog.querySelector<HTMLSelectElement>('select[aria-label="模型厂商"]')?.value
    ).toBe("Anthropic");
    const search = dialog.querySelector<HTMLInputElement>('input[type="search"]')!;
    search.value = "haiku";
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(dialog.querySelectorAll(".review .model-item")).toHaveLength(2);
    expect(demo.data.value.directory).toBe(prior);
    await confirmBatch(dialog);
    await vi.waitFor(() => expect(dialog.textContent).toContain("已完成"));
    expect(demo.data.value.directory.revision).toBe(prior.revision + 1);
    expect(demo.data.value.directory.apiProviders).toEqual(prior.apiProviders);
  });
  it("accepts JSON into the same channel draft and passes the saved subset to a disabled new account", async () => {
    const demo = createDemo({ prepared: false });
    const { host } = await mount(
      "/providers?tab=api-providers",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const prior = demo.data.value.directory;
    const previous = demo.managed().revision;
    await click(host, "添加 API 渠道");
    await click(host, "粘贴 JSON");
    const dialog = host.querySelector(".channel-dialog")!;
    const input = dialog.querySelector<HTMLTextAreaElement>("textarea")!;
    function fill(value: string) {
      input.value = value;
      input.dispatchEvent(new Event("input"));
    }
    fill('{"apiKey":"not-a-key","models":["x"]}');
    await click(dialog, "填入表单");
    expect(input.value).toBe("");
    expect(dialog.textContent).toContain("移除凭据");
    fill(
      JSON.stringify({
        name: "Lab",
        baseUrl: "https://relay.example.org",
        modelProvider: "Fiction",
        modelMapping: { a: "remote/a", b: "remote/b" }
      })
    );
    await click(dialog, "填入表单");
    expect(dialog.querySelector<HTMLInputElement>("#channel-address")?.value).toBe(
      "https://relay.example.org/v1/messages"
    );
    expect(demo.data.value.directory).toBe(prior);
    await click(dialog, "保存渠道");
    await click(host, "为此渠道添加账号");
    await vi.waitFor(() =>
      expect(host.querySelectorAll(".available-models input:checked")).toHaveLength(2)
    );
    expect(demo.managed().revision).toBe(previous);
    expect(demo.data.value.directory.actualModels.a.modelProvider).toBe("Fiction");
    expect(
      Object.values(demo.data.value.directory.apiProviders).find(
        (v) => v.displayName === "Lab"
      )?.modelMapping
    ).toEqual({ a: "remote/a", b: "remote/b" });
    expect(host.querySelector(".choice input[required]:checked")).toBeNull();
  });
  it("registers several models per existing maker, skips conflicts and never touches channels", async () => {
    const demo = createDemo({ prepared: false });
    const { host } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    const initial = demo.data.value.directory;
    await click(host, "添加模型");
    await chooseMaker(host, "Anthropic");
    const dialog = host.querySelector(".model-batch")!;
    await vi.waitFor(() =>
      expect(
        dialog.querySelector('input[aria-label="选择 claude-sonnet-5-5"]')
      ).not.toBeNull()
    );
    expect(dialog.querySelectorAll(".results input:checked")).toHaveLength(0);
    const filter = dialog.querySelector<HTMLInputElement>(
      'input[aria-label="搜索标准模型"]'
    )!;
    filter.value = "5-5";
    filter.dispatchEvent(new Event("input"));
    await nextTick();
    await click(dialog, "全选当前 2");
    expect(dialog.querySelectorAll(".model-item")).toHaveLength(2);
    await pasteBatch(dialog, "org/extra，org/extra\nclaude-haiku-4.5,deepseek-flash");
    expect(dialog.textContent).toContain("忽略 1 个重复");
    expect(dialog.textContent).toContain("已登记 · 跳过");
    expect(dialog.textContent).toContain("已归属 DeepSeek");
    expect(dialog.querySelector<HTMLButtonElement>(".solid-action")!.disabled).toBe(
      true
    );
    expect(demo.data.value.directory.revision).toBe(initial.revision);
    dialog
      .querySelector<HTMLButtonElement>('[aria-label="移除 deepseek-flash"]')!
      .click();
    await nextTick();
    await confirmBatch(dialog);
    await vi.waitFor(() => expect(dialog.textContent).toContain("已完成"));
    const d = demo.data.value.directory;
    expect(d.revision).toBe(initial.revision + 1);
    expect(d.apiProviders).toEqual(initial.apiProviders);
    expect(d.actualModels["claude-haiku-4.5"]).toEqual(
      initial.actualModels["claude-haiku-4.5"]
    );
    const after = catalogOf(demo.data.value, false);
    for (const id of ["claude-sonnet-5-5", "claude-opus-5-5", "org/extra"]) {
      expect(d.actualModels[id].modelProvider).toBe("Anthropic");
      expect(after.playgroundModels).toContain(id);
    }
    await click(dialog, "完成");
    expect(
      host.querySelector('.maker-section[aria-label="Anthropic"]')!.textContent
    ).toContain("org/extra");
  });
  async function confirmBatch(dialog: Element) {
    await click(dialog, "核对变更");
    await vi.waitFor(() => expect(dialog.querySelector(".change")).not.toBeNull());
    await click(dialog, "确认登记");
  }

  it("reconciles a lost batch receipt by reading the entire result without replaying a write", async () => {
    const demo = createDemo();
    const writes: string[] = [];
    const { host } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo,
      (transport) =>
        async (...args) => {
          const result = await transport(...args);
          if (args[2].endsWith("model-library/apply")) {
            writes.push(args[2]);
            throw new Error("response lost");
          }
          return result;
        }
    );
    await click(host, "添加模型");
    await vi.waitFor(() => expect(host.querySelector(".model-batch")).not.toBeNull());
    const dialog = host.querySelector(".model-batch")!;
    await click(dialog, "其他厂商");
    const input = dialog.querySelector<HTMLInputElement>(".custom-maker input")!;
    input.value = "Lab";
    input.dispatchEvent(new Event("input"));
    await nextTick();
    await pasteBatch(dialog, "lab-v1,lab-v2\nlab-v3");
    await confirmBatch(dialog);
    await vi.waitFor(() => expect(dialog.textContent).toContain("保存结果未确认"));
    for (const id of ["lab-v1", "lab-v2", "lab-v3"])
      expect(demo.data.value.directory.actualModels[id].modelProvider).toBe("Lab");
    await click(dialog, "重新核对");
    await vi.waitFor(() => expect(dialog.textContent).toContain("已完成"));
    expect(dialog.textContent).toContain("无变化 4");
    expect(writes).toHaveLength(1);
  });

  it("reviews standard model data, preserves false, and refuses a concurrent change until reviewed again", async () => {
    const demo = createDemo();
    const original = demo.data.value.directory;
    const { host } = await mount(
      "/providers?tab=actual-models",
      true,
      source(),
      vi.fn(),
      catalog,
      "admin",
      demo
    );
    await click(host, "导入 JSON");
    await vi.waitFor(() => expect(host.querySelector(".document")).not.toBeNull());
    const dialog = host.querySelector(".model-batch")!;
    const raw = dialog.querySelector<HTMLTextAreaElement>("textarea")!;
    const id = "qwen3-1.7b";
    const row = {
      id,
      kind: "chat",
      modelProvider: "Qwen",
      profile: { family: "Series Q", capabilities: { toolCalling: false } }
    };
    async function fill(models: unknown[]) {
      raw.value = JSON.stringify({ schemaVersion: 1, models });
      raw.dispatchEvent(new Event("input"));
      await nextTick();
      await click(dialog, "核对变更");
    }
    await fill([{ ...row, price: 0 }]);
    expect(dialog.textContent).toContain("不符合");
    await fill([row]);
    await vi.waitFor(() => expect(dialog.textContent).toContain("true → false"));
    expect(demo.data.value.directory).toBe(original);
    demo.data.value = {
      ...demo.data.value,
      directory: { ...original, profileRevision: 1 }
    };
    await click(dialog, "确认导入");
    await vi.waitFor(() => expect(dialog.textContent).toContain("资料已更新"));
    await click(dialog, "重新核对");
    await vi.waitFor(() => expect(dialog.textContent).toContain("确认导入"));
    expect(demo.data.value.directory.actualModels[id]).toEqual(
      original.actualModels[id]
    );
    await click(dialog, "确认导入");
    await vi.waitFor(() => expect(dialog.textContent).toContain("已完成"));
    const result = demo.data.value.directory;
    expect(result.revision).toBe(original.revision);
    expect(result.profileRevision).toBe(2);
    expect(result.actualModels[id].profile).toMatchObject({
      ...row.profile,
      specifications: { contextWindow: 32768 }
    });
    expect(catalogOf(demo.data.value, false).modelProfiles[id]).toMatchObject(
      row.profile
    );
    expect(result.apiProviders).toEqual(original.apiProviders);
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
  async function newChannel(demo: Demo) {
    const { host } = await mount(
      target,
      true,
      source(),
      vi.fn(),
      { ...assistantCatalog, requireQualifiedChannels: true },
      "admin",
      demo
    );
    await vi.waitFor(
      () => expect(button(host, "添加 API 渠道"), host.textContent ?? "").toBeDefined(),
      { timeout: 5000 }
    );
    button(host, "添加 API 渠道").click();
    await vi.waitFor(() =>
      expect(host.querySelector(".channel-dialog .makers")).not.toBeNull()
    );
    return host.querySelector(".channel-dialog")!;
  }
  it("shows the actual Seedance ID and video label only for a video channel", async () => {
    const host = await newChannel(createDemo({ strict: true }));
    const protocol = "select[aria-label='接口协议']";
    const maker = () =>
      host.querySelector<HTMLButtonElement>(
        '[aria-label="按厂商选择模型"] button[value="ByteDance"]'
      );
    expect(maker()).toBeNull();
    await set(host, protocol, "seedance");
    await set(host, "#channel-address", "https://cheapi.cc/doubao/api/v3");
    expect(host.textContent).toContain(
      "https://cheapi.cc/doubao/api/v3/contents/generations/tasks"
    );
    await vi.waitFor(() => expect(maker()).not.toBeNull());
    maker()!.click();
    await nextTick();
    const choice = host.querySelector('[aria-label="移除 Seedance 2.0 Fast"]')!;
    expect(choice.textContent).toContain("doubao-seedance-2-0-fast-260128");
    expect(choice.getAttribute("title")).toContain("视频");
  });
  it("reviews a namespaced upstream name before a strict channel write and allows a distinct upstream name", async () => {
    const demo = createDemo({ strict: true });
    const actual = "team/flash";
    demo.define(
      "actualModels",
      actual,
      { modelProvider: "DeepSeek", displayName: "Team Flash" },
      demo.data.value.directory.revision
    );
    const draft = await newChannel(demo);
    await set(draft, "input[aria-label='全局渠道 ID']", "lab-prefix");
    await set(draft, "input[aria-label='渠道名称']", "Lab gateway");
    await set(draft, "#channel-address", "https://lab.example.com/v1/messages");
    draft.querySelector<HTMLButtonElement>('.makers button[value="DeepSeek"]')!.click();
    await nextTick();
    expect(
      draft.querySelector('[aria-label="移除 Team Flash"]')?.textContent
    ).toContain(actual);
    expect(draft.querySelector<HTMLDetailsElement>(".advanced-mappings")?.open).toBe(
      true
    );
    expect(draft.textContent).toContain("网关会发送完整名称");
    const field = [
      ...draft.querySelectorAll<HTMLInputElement>("input[aria-label='上游请求模型']")
    ].find((input) => input.value === actual)!;
    field.value = "flash";
    field.dispatchEvent(new Event("input", { bubbles: true }));
    await nextTick();
    expect(draft.textContent).not.toContain("网关会发送完整名称");
    button(draft, "保存渠道").click();
    await vi.waitFor(() =>
      expect(
        demo.data.value.directory.apiProviders["lab-prefix"]?.modelMapping[actual]
      ).toBe("flash")
    );
  });
  it("expands multiple makers to an explicit channel subset and preserves edited names across removal", async () => {
    const demo = createDemo();
    const before = demo.data.value.directory;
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
      expect(host.querySelector(".channel-dialog .makers")).not.toBeNull()
    );
    const draft = host.querySelector(".channel-dialog")!;
    const choose = async (selector: string) => {
      draft.querySelector<HTMLButtonElement>(selector)!.click();
      await nextTick();
    };
    await set(draft, "input[aria-label='全局渠道 ID']", "lab");
    await set(draft, "input[aria-label='渠道名称']", "Lab gateway");
    await set(draft, "#channel-address", "https://lab.example.com/v1/messages");
    await choose('.makers button[value="DeepSeek"]');
    await set(draft, "input[aria-label='上游请求模型']", "vendor/flash");
    await choose('.makers button[value="Qwen"]');
    expect(draft.querySelectorAll(".tokens button")).toHaveLength(5);
    await choose('[aria-label="移除 DeepSeek Flash"]');
    await choose('[aria-label="恢复 DeepSeek Flash"]');
    await choose('[aria-label="移除 DeepSeek Pro"]');
    await choose('[aria-label="移除 Qwen Coder"]');
    expect(draft.querySelector(".draft-total")?.textContent).toContain("已选 3 个模型");
    expect(demo.data.value.directory).toEqual(before);
    button(draft, "保存渠道").click();
    await vi.waitFor(() =>
      expect(demo.data.value.directory.apiProviders.lab).toBeDefined()
    );
    const after = demo.data.value.directory;
    expect(after.apiProviders.lab.modelMapping).toEqual({
      "deepseek-flash": "vendor/flash",
      "qwen3-1.7b": "qwen3-1.7b",
      "qwen3-0.6b": "qwen3-0.6b"
    });
    expect(after.modelProviders).toEqual(before.modelProviders);
    expect(after.actualModels).toEqual(before.actualModels);
    expect(after.desktopMappings).toEqual(before.desktopMappings);
    expect(after.revision).toBe(before.revision + 1);
  });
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
      expect(host.querySelector(".definition-form")).not.toBeNull()
    );
    await set(host, "input[aria-label='全局渠道 ID']", "lab-haiku");
    await set(host, "input[aria-label='渠道名称']", "Lab Haiku");
    await set(
      host,
      ".definition-form input[placeholder^='https']",
      "https://messages.example.com/v1/messages"
    );
    await set(host, "input[aria-label='实际模型']", "claude-haiku-4.5");
    expect(
      host.querySelector<HTMLInputElement>("input[aria-label='上游请求模型']")!.value
    ).toBe("claude-haiku-4.5");
    await set(host, "input[aria-label='上游请求模型']", "lab/haiku");
    expect(host.querySelector("input[aria-label='客户端请求名']")).toBeNull();
    button(host, "配置客户端请求名").click();
    await nextTick();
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
  it("registers an unknown model with its selected maker while retaining the channel draft and enabling the preview model", async () => {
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
    await vi.waitFor(() => expect(host.querySelector(".channel-edit")).not.toBeNull());
    await set(host, "input[aria-label='实际模型']", "gemini-future");
    await set(host, "input[aria-label='上游请求模型']", "copilot/gemini-future");
    await set(host, 'input[aria-label="渠道名称"]', "Local");
    await set(host, 'select[aria-label="访问方式"]', "host");
    await set(host, 'select[aria-label="认证方式"]', "none");
    expect(host.querySelector(".draft-total")?.textContent).toContain(
      "「登记实际模型」"
    );
    button(host, "配置客户端请求名").click();
    await nextTick();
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
      modelProvider: "Google",
      displayName: "gemini-future",
      kind: "chat",
      aliases: []
    });
    expect(demo.data.value.directory.desktopMappings?.Google).toBeUndefined();
    expect(demo.data.value.models.some((m) => m.id === "gemini-future")).toBe(true);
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
      if (path.endsWith("/channels/review"))
        return Response.json({
          groups: [],
          added: [],
          members: 0,
          keys: 0,
          confirmation: "reviewed"
        });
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
      expect(host.querySelector(".definition-form")).not.toBeNull()
    );
    await set(host, "input[aria-label='全局渠道 ID']", "magpie");
    await set(host, "input[aria-label='渠道名称']", "Magpie");
    await set(host, "select[aria-label='访问方式']", "host");
    await nextTick();
    expect(host.querySelector("#channel-address")).toBeNull();
    await set(host, "select[aria-label='按厂商筛选候选模型']", "Google");
    expect(
      host.querySelectorAll("select[aria-label='从已登记模型中添加'] option")
    ).toHaveLength(2);
    await set(host, "select[aria-label='从已登记模型中添加']", gemini);
    button(host, "配置客户端请求名").click();
    await nextTick();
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
    expect(bodies[3]).toMatchObject({
      operation: "update",
      revision: 3,
      confirmation: "reviewed"
    });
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
it("takes an unassigned administrator back to the first Key without provisioning one on their behalf", async () => {
  const demo = createDemo();
  const directory = demo.data.value.directory;
  const member = { id: "alice", name: "Alice", groupId: "", keys: 0 };
  const policy = {
    definitionRevision: directory.revision,
    revision: 1,
    recommended: "",
    groups: demo.keyGroups,
    members: [member]
  };
  const change = {
    confirmation: "reviewed",
    changes: [{ model: "deepseek-flash", from: "", to: "direct" }],
    keys: 0,
    bound: 1,
    boundKeys: 1,
    multipliers: [],
    priceKeys: 0,
    reconfigureKeys: 0,
    users: ["alice"],
    recommended: "",
    available: 1
  };
  const writes: string[] = [];
  vi.spyOn(llmIdentity.current, "value", "get").mockReturnValue({
    userId: "alice"
  } as ReturnType<typeof llmIdentity.requireCurrent>);
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url, options) => {
    const path = String(url);
    if (options?.body) {
      writes.push(path.split("/").pop()!);
      if (path.endsWith("/groups")) member.groupId = "default";
      return Response.json(change);
    }
    if (path.endsWith("/definitions")) return Response.json(directory);
    if (path.endsWith("/keys")) return Response.json([]);
    if (path.endsWith("/consumption"))
      return Response.json({
        groupName: member.groupId,
        defaults: {},
        authorization: "version",
        prices: {},
        enabled: !!member.groupId,
        channels: member.groupId
          ? {
              direct: {
                displayName: "Direct",
                multiplier: "1.0000",
                models: { "deepseek-flash": "DeepSeek" }
              }
            }
          : {}
      });
    return Response.json(policy);
  });
  const { host } = await mount(
    "/keys",
    true,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin"
  );
  const press = async (label: string) => {
    const find = () =>
      [...host.querySelectorAll("button")].find(
        (b) => b.textContent?.trim() === label && !b.disabled
      );
    await vi.waitFor(() => expect(find(), label).toBeDefined());
    find()!.click();
    await nextTick();
  };
  await press("选择分组并继续创建 Key");
  await vi.waitFor(() =>
    expect(host.querySelector('input[value="default"]')).not.toBeNull()
  );
  checkField(host, 'input[value="default"]');
  await press("核对变更");
  await vi.waitFor(() => expect(host.textContent).toContain("目标分组可用 1 个模型"));
  expect(writes).toEqual(["review"]);
  await press("确认授权并继续");
  await vi.waitFor(() => expect(host.querySelector("#key-assignment")).not.toBeNull());
  expect(writes).toEqual(["review", "groups"]);
});

it("deletes an enabled empty group after review and keeps the populated group", async () => {
  const demo = createDemo();
  const { host, router } = await mount(
    "",
    true,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin",
    demo
  );
  await router.push("/llm/providers?tab=model-groups");
  const remove = (name: string) =>
    [...host.querySelectorAll(".group-panel article")]
      .find((a) => a.querySelector("h3")?.textContent === name)
      ?.querySelector<HTMLButtonElement>(".remove");
  await vi.waitFor(() => expect(remove("默认分组")?.disabled).toBe(true));
  expect(remove("轻量接入")?.disabled).toBe(false);
  remove("轻量接入")!.click();
  const confirm = () =>
    [...host.querySelectorAll("button")].find(
      (b) => b.textContent?.trim() === "确认删除分组"
    );
  await vi.waitFor(() => expect(confirm()).toBeDefined());
  expect(demo.keyGroups.some((g) => g.id === "light")).toBe(true);
  confirm()!.click();
  await vi.waitFor(() =>
    expect(demo.keyGroups.some((g) => g.id === "light")).toBe(false)
  );
  expect(demo.groups.groupFor("first")?.id).toBe("default");
});

it("reviews and commits a live single membership against the same definition snapshot", async () => {
  const demo = createDemo();
  const directory = demo.data.value.directory;
  const policy = {
    definitionRevision: directory.revision,
    revision: 6,
    recommended: "default",
    groups: demo.keyGroups,
    members: [{ id: "alice", name: "Alice", groupId: "default", keys: 1 }]
  };
  const change = {
    confirmation: "checked",
    changes: [{ model: "deepseek-flash", from: "direct", to: "aggregator" }],
    keys: 1,
    bound: 1,
    boundKeys: 1,
    multipliers: [],
    priceKeys: 0,
    reconfigureKeys: 0,
    users: ["alice"],
    recommended: "default",
    available: 1
  };
  const writes: unknown[] = [];
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url, options) => {
    if (String(url).endsWith("/definitions")) return Response.json(directory);
    if (!options?.body) return Response.json(policy);
    writes.push(JSON.parse(String(options.body)));
    if (String(url).endsWith("/groups")) policy.members[0].groupId = "light";
    return Response.json(change);
  });
  const { host, router } = await mount(
    "",
    true,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "admin"
  );
  await router.push("/llm/providers?tab=consumer-grants");
  await vi.waitFor(() =>
    expect(host.querySelector('input[value="light"]')).not.toBeNull()
  );
  const light = host.querySelector<HTMLInputElement>('input[value="light"]')!;
  light.checked = true;
  light.dispatchEvent(new Event("change"));
  const press = (label: string) =>
    [...host.querySelectorAll("button")]
      .find((b) => b.textContent?.trim() === label)!
      .click();
  await nextTick();
  press("核对变更");
  await vi.waitFor(() => expect(host.textContent).toContain("确认保存"));
  const expected = {
    userId: "alice",
    groupId: "light",
    revision: 6,
    definitionRevision: directory.revision
  };
  expect(writes).toEqual([expected]);
  press("确认保存");
  await vi.waitFor(() => expect(host.textContent).toContain("保存成功"));
  expect(writes).toEqual([expected, { ...expected, confirmation: "checked" }]);
});

it("issues a key with explicit routes bound to the current authorization", async () => {
  const writes: unknown[] = [];
  vi.spyOn(globalThis, "fetch").mockImplementation(async (url, options) => {
    if (String(url).endsWith("/consumption"))
      return Response.json({
        groupName: "Basic",
        defaults: {},
        authorization: "version",
        prices: {},
        enabled: true,
        channels: {
          direct: {
            displayName: "Direct",
            multiplier: "1.0000",
            models: { "deepseek-flash": "DeepSeek" }
          }
        }
      });
    if (!options?.body) return Response.json([]);
    writes.push(JSON.parse(String(options.body)));
    return Response.json({
      key: {
        name: "Editor",
        assignments: { DeepSeek: "direct" },
        unavailable: [],
        keyId: "00000001-0000-4000-8000-000000000000",
        createdAt: "2026-12-21",
        revision: 1
      },
      token: "xllm_" + "z".repeat(43)
    });
  });
  const { host } = await mount(
    "/keys",
    false,
    source(),
    vi.fn(),
    { ...catalog, consumptionEnabled: true },
    "member"
  );
  await vi.waitFor(() => expect(host.textContent).toContain("Basic"));
  host.querySelector<HTMLButtonElement>(".consumer header .primary")!.click();
  await vi.waitFor(() => expect(host.querySelector("#key-assignment")).not.toBeNull());
  const input = host.querySelector<HTMLInputElement>(
    "#key-assignment input[required]"
  )!;
  input.value = "Editor";
  input.dispatchEvent(new Event("input"));
  await nextTick();
  host
    .querySelector("#key-assignment")!
    .dispatchEvent(new Event("submit", { cancelable: true }));
  await vi.waitFor(() => expect(host.querySelector(".one-time")).not.toBeNull());
  expect(writes).toEqual([
    {
      name: "Editor",
      assignments: { DeepSeek: "direct" },
      authorization: "version",
      dailyLimitPoints: null,
      totalLimitPoints: null,
      maxConcurrency: null,
      expiresAt: null
    }
  ]);
  expect(host.textContent).toContain("Direct");
  expect(host.textContent).not.toContain("z".repeat(43));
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
  expect(host.querySelectorAll(".channel-views a")).toHaveLength(2);
  expect(host.querySelector('a[href*="consumer-grants"]')).toBeNull();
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
  expect(calls.mock.calls.filter(([url]) => url.endsWith("/supply"))).toHaveLength(1);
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
