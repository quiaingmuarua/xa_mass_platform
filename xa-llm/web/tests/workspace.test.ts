import { afterEach, describe, expect, it, vi } from "vitest";
import { createApp, nextTick } from "vue";
import { createMemoryHistory, createRouter } from "vue-router";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { consoleIdentity } from "@/console-identity";
import { chatSessionKey, createChatSession } from "@/llm/chat/session";
import type { ChatSource } from "@/llm/chat/source";
import Workspace from "@/llm/LlmWorkspace.vue";
import {
  alignment,
  configurationSchema,
  createObservations,
  modelBuckets,
  observationSource,
  resourceGroups,
  type Configuration
} from "@/llm/shared/observations";
import type { WorkerGroupBindings } from "@/runtime-viewer/worker-group-bindings";
import type { WorkerPoolObserveResponse } from "@/runtime-viewer/worker-pool-observation";

import type { WorkerView } from "@/runtime-viewer/types";

vi.mock(import("@/llm/shared/observations"), async (importOriginal) => ({
  ...(await importOriginal()),
  observationSource: vi.fn()
}));

const group = "chat-workers";
const models = ["small", "large"];
const catalog = { models, playgroundModels: models, defaultModel: "small" };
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
    network: vi.fn(async () =>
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
  it("groups a bounded cohort by declared model and separates unassigned rows", () => {
    const extra: WorkerView[] = [
      { ...rows[0], workerId: "missing", workerProperties: {} },
      {
        ...rows[0],
        workerId: "retired",
        workerProperties: { "chat.models": JSON.stringify(["retired"]) }
      }
    ];
    const result = resourceGroups(models, [...rows, ...extra]);
    expect(result.byModel.get("small")?.workers).toHaveLength(4);
    expect(result.byModel.get("large")?.workers).toHaveLength(2);
    expect(result.unassigned).toEqual([...rows, ...extra]);
    expect([...result.unknownModels]).toEqual(["retired"]);
    expect(resourceGroups(["preview-chat"], rows).byModel.has("preview-chat")).toBe(
      false
    );
  });
  it("preserves full model IDs and flags conflicting source coordinates without merging IDs", () => {
    const worker = (id: string, model: string) => ({
      ...rows[0],
      workerId: id,
      workerProperties: {
        "llm.hostKey": "lab",
        "llm.providerId": "magpie",
        "llm.replica": "1",
        "chat.models": JSON.stringify([model])
      }
    });
    const full = "google/models/gemini-flash-lite-latest";
    const a = worker("first", full),
      b = worker("second", "bad//id");
    const groups = resourceGroups([full], [a, b, a, rows[1]]);
    const provider = groups.hosts[0].providers[0];
    expect(provider.workers.map((r) => r.workerId)).toEqual(["first", "second"]);
    expect(provider.replicaConflict).toBe(true);
    expect(provider.inconsistentModels).toBe(true);
    expect([...provider.models]).toEqual([full]);
    expect(groups.unassigned).toEqual([rows[1]]);
    expect(groups.byModel.get(full)?.providers.get(provider)).toBe(1);
    for (const bad of ["a/", "/a", "a/../b", "./b", "a?b", "a#b", "a".repeat(129)]) {
      expect(resourceGroups([bad], [worker("id", bad)]).byModel.size).toBe(0);
    }
  });
  it("indexes model membership once and scopes identical provider IDs to each host", () => {
    const groups = resourceGroups(models, [...seven].reverse().concat(seven[1]));
    expect(groups.unique).toHaveLength(7);
    expect(groups.hosts.map((h) => h.providers.length)).toEqual([2, 1]);
    expect(groups.providerCount).toBe(3);
    const small = groups.byModel.get("small")!;
    expect(small.workers).toHaveLength(7);
    expect(small.shared).toBe(3);
    expect([...small.providers.values()]).toEqual([3, 2, 2]);
    expect([...small.providers.keys()].map((p) => [p.hostKey, p.providerId])).toEqual([
      ["host-a", "p1"],
      ["host-a", "p2"],
      ["host-b", "p1"]
    ]);
    expect(groups.byModel.get("large")?.workers).toHaveLength(3);
    expect(groups.byModel.get("large")?.providers.size).toBe(1);
  });
  it("orders replicas numerically and keeps incomplete declarations visible", () => {
    const rows = [
      replicaRow("A", "p", "10", ["a", "b"]),
      replicaRow("A", "p", "2", ["b", "a"]),
      replicaRow("A", "p", "", ["a", "b"]),
      replicaRow("", "p", "1", ["a"]),
      replicaRow("A", "", "1", ["a"])
    ];
    const groups = resourceGroups(["a", "b"], rows);
    const p = groups.hosts[0].providers[0];
    expect(p.workers).toEqual([rows[1], rows[0], rows[2]]);
    expect(p.inconsistentModels).toBe(false);
    expect(groups.unassigned).toEqual(rows.slice(3));
    expect(groups.byModel.get("a")?.unassigned).toEqual(rows.slice(3));
  });
  it("counts shared Workers once globally and includes all matching buckets", () => {
    const shared = {
      ...rows[0],
      workerProperties: { "chat.models": JSON.stringify(["small", "large"]) }
    };
    const result = resourceGroups(models, [shared, shared]);
    expect(result.unique).toHaveLength(1);
    expect(result.byModel.get("small")?.workers).toEqual([shared]);
    expect(result.byModel.get("large")?.workers).toEqual([shared]);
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
    await observed.refresh("resources");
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
  admin = true,
  api = source(),
  stream: ChatSource["stream"] = vi.fn()
) {
  const host = document.createElement("div");
  const session = createChatSession({
    catalog: async () => catalog,
    stream
  });
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: "/llm", component: Workspace },
      { path: "/runtime/workers", component: {} }
    ]
  });
  vi.spyOn(consoleIdentity, "requireCurrent").mockReturnValue({
    userId: "alice",
    displayName: "Alice",
    role: "operator",
    projectIds: ["chat"],
    access: {
      id: "operator",
      label: "Operator",
      taskScope: "own",
      projectScope: "assigned",
      home: "/llm",
      permissions: admin ? ["chat.use", "runtime.view"] : ["chat.use"]
    }
  });
  vi.spyOn(consoleIdentity, "requireCaller").mockReturnValue({
    userId: "alice",
    role: "operator"
  });
  vi.mocked(observationSource).mockReturnValue(api);
  await router.push("/llm" + view);
  const app = createApp(Workspace).use(router);
  app.provide(chatSessionKey, session);
  app.provide(runtimeViewerConfigKey, { mode: "api", apiBaseUrl: "/api" });
  app.mount(host);
  release = () => {
    app.unmount();
    session.dispose();
  };
  await vi.waitFor(() =>
    expect(host.querySelector(".llm-heading, .chat-workspace")).not.toBeNull()
  );
  return { host, api, router, session };
}
it("serves four independent tabs, keeps duplicate candidates and reads configuration lazily", async () => {
  const { host, api, router } = await mount("");
  await vi.waitFor(() => expect(host.textContent).toContain("无法归属的样本"));
  expect(host.querySelectorAll("nav a")).toHaveLength(4);
  expect(host.querySelector(".worker-samples")).toBeNull();
  host.querySelector<HTMLButtonElement>(".host-title")!.click();
  await nextTick();
  expect(host.querySelectorAll(".worker-samples tbody tr")).toHaveLength(6);
  expect(host.textContent).toContain("Connected");
  expect(host.textContent).toContain("Unknown");
  expect(host.textContent).toContain("Recovery");
  host.querySelectorAll<HTMLButtonElement>(".resource-toggle button")[1].click();
  await nextTick();
  expect(host.querySelectorAll(".model-detail tbody tr")).toHaveLength(4);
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
  expect(api.preview).toHaveBeenCalledTimes(2);
  expect(host.textContent).toContain("chat.model");
});
it("navigates both directions and filters locally without extra reads", async () => {
  const { host, api } = await mount("", true, source(seven));
  await vi.waitFor(() => expect(host.querySelectorAll(".provider")).toHaveLength(3));
  expect(
    Array.from(host.querySelectorAll(".llm-metrics strong"), (node) => node.textContent)
  ).toEqual(["2", "3", "7", "3"]);
  expect(host.querySelectorAll(".host-title")).toHaveLength(2);
  expect(host.querySelector(".worker-samples")).toBeNull();
  const search = host.querySelector<HTMLInputElement>("input[type=search]")!;
  for (const q of ["HOST-B", "p2", "large"]) {
    search.value = q;
    search.dispatchEvent(new Event("input"));
    await nextTick();
    expect(host.querySelectorAll(".provider")).toHaveLength(1);
  }
  host.querySelector<HTMLButtonElement>(".models button")!.click();
  await nextTick();
  expect(host.querySelectorAll(".supply tbody tr")).toHaveLength(3);
  expect(host.textContent).toContain("3 个 Worker 还支持其他模型");
  host.querySelectorAll<HTMLButtonElement>(".supply button")[2].click();
  await nextTick();
  expect(host.querySelectorAll(".worker-samples tbody tr")).toHaveLength(2);
  expect(host.querySelector(".worker-samples")?.textContent).toContain("host-b-p1-1");
  for (const read of [api.configuration, api.preview, api.network, api.scheduling])
    expect(read).toHaveBeenCalledTimes(1);
  expect(api.pool).not.toHaveBeenCalled();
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
  const { host } = await mount("", true, api);
  await vi.waitFor(() => expect(host.textContent).toContain("调度暂时不可用"));
  for (const s of [
    "已达采样上限",
    "1 条记录不可读",
    "未准入",
    "副本坐标冲突",
    "模型声明不一致"
  ])
    expect(host.textContent).toContain(s);
  expect(host.querySelector('[data-label="恢复中"]')?.textContent).toBe("—");
  host.querySelector<HTMLButtonElement>(".expand")!.click();
  await nextTick();
  expect(host.querySelectorAll(".worker-samples tbody tr")).toHaveLength(2);
});
it("makes a missing network response different from zero connected Workers", async () => {
  const api = source();
  api.network.mockResolvedValueOnce(
    rows.map((row) => ({ ...row, state: "unknown", readAt: now }))
  );
  const { host } = await mount("", true, api);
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
  await vi.waitFor(() => expect(host.textContent).toContain("未返回可读"));
  expect(api.network).toHaveBeenCalledTimes(2);
  host.querySelectorAll<HTMLButtonElement>(".resource-toggle button")[1].click();
  await nextTick();
  expect(host.textContent).toContain("本次样本中没有对应");
  expect(host.textContent).toContain("未观测到供给");
  expect(host.querySelectorAll(".primary-action")).toHaveLength(2);
});
it("limits consumers to catalog and Chat, retaining a live stream and draft while switching tabs", async () => {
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
  expect(router.currentRoute.value.fullPath).toBe("/llm");
  expect(host.querySelectorAll("nav a")).toHaveLength(2);
  expect(host.querySelector(".resource-toggle, .llm-metrics, .provider")).toBeNull();
  session.current.value.draft = "测试";
  host.querySelectorAll<HTMLButtonElement>(".primary-action")[1].click();
  await vi.waitFor(() => expect(router.currentRoute.value.query.view).toBe("chat"));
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
