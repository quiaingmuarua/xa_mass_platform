import { textDimensions } from "./protocols";
import { shallowRef } from "vue";
import { expireLogin } from "../identity";
import { summarySchema } from "../supply/summary";
import { z } from "zod";
import { callerHeaders, type TaskCaller } from "@/task-caller";
import { createRuntimeViewerDataSource } from "@/runtime-viewer/data-source";
import { createWorkerStatusDataSource } from "@/worker-status/data-source";
import {
  createWorkerGroupBindingsLoader,
  type WorkerGroupBindings
} from "@/runtime-viewer/worker-group-bindings";
import {
  createWorkerPoolObservationSource,
  type WorkerPoolObserveResponse
} from "@/runtime-viewer/worker-pool-observation";
import type {
  RuntimeViewerConfig,
  WorkerPreviewResponse,
  WorkerView
} from "@/runtime-viewer/types";
import type {
  WorkerNetworkObservation,
  WorkerSchedulingObservation
} from "@/worker-status/types";

const name = z.string().min(1);
const instant = z.number().int().nonnegative().nullish();
export const lifecycleSchema = z.strictObject({
  enabled: z.boolean(),
  channelId: name,
  intervalMillis: z.number().int().positive(),
  state: z.enum([
    "DISABLED",
    "NOT_CREATED",
    "SERVING",
    "PREPARING",
    "DRAINING",
    "WAITING_FOR_PURGE",
    "PURGING",
    "DEFERRED",
    "BLOCKED",
    "UNAVAILABLE"
  ]),
  currentTaskId: name.nullish(),
  currentUses: z.number().int().nonnegative(),
  otherTaskId: name.nullish(),
  otherUses: z.number().int().nonnegative(),
  createdAt: instant,
  nextRotationAt: instant,
  closedAt: instant,
  purgeAt: instant,
  switchedAt: instant,
  drainedAt: instant,
  purgedAt: instant,
  observedAt: z.number().int().nonnegative()
});
export type Lifecycle = z.infer<typeof lifecycleSchema>;

export const configurationSchema = z
  .strictObject({
    lifecycle: lifecycleSchema.optional(),
    builtInSupply: summarySchema.refine((s) => s.deployment === "built-in").nullish(),
    projectId: name,
    workerGroupId: name,
    eventCode: name,
    defaultModel: z.string(),
    poolName: name,
    candidateCount: z.number().int().positive(),
    providerAffinity: z.boolean(),
    maxActiveSessions: z.number().int().min(1).max(4096),
    maxRequestBytes: z.number().int().min(1).max(33554432),
    maxInflightInputBytes: z.number().int().min(1).max(268435456),
    executionLeaseMillis: z.number().int().positive(),
    models: z.array(
      z.strictObject({
        modelId: name,
        configuredModelProvider: z
          .string()
          .regex(/^[a-zA-Z0-9_-]{1,64}$/)
          .optional(),
        modelProvider: z
          .string()
          .regex(/^[a-zA-Z0-9_-]{1,64}$/)
          .optional(),
        aliases: z.array(name).optional(),
        queryFunction: name,
        target: z.record(name, z.array(name).min(1)),
        allowed: z.boolean(),
        restricted: z.boolean()
      })
    )
  })
  .refine((c) => !c.defaultModel || c.models.some((m) => m.modelId === c.defaultModel))
  .refine((c) => c.maxInflightInputBytes >= c.maxRequestBytes)
  .refine((c) => new Set(c.models.map((m) => m.modelId)).size === c.models.length);
export type Configuration = z.infer<typeof configurationSchema>;
export type Model = Configuration["models"][number];
export type ObservationView =
  | "definitions"
  | "models"
  | "providers"
  | "scheduling"
  | "configuration";
export interface Observation {
  config?: Configuration;
  sample?: WorkerPreviewResponse;
  network?: Map<string, WorkerNetworkObservation>;
  scheduling?: Map<string, WorkerSchedulingObservation>;
  bindings?: WorkerGroupBindings;
  pool?: WorkerPoolObserveResponse;
  errors: string[];
  loading: boolean;
}

export function observationSource(config: RuntimeViewerConfig, caller: TaskCaller) {
  const runtime = createRuntimeViewerDataSource(config, caller);
  const status = createWorkerStatusDataSource(config);
  const pools = createWorkerPoolObservationSource(config);
  return {
    async configuration(signal: AbortSignal, detailed: boolean | "lifecycle" = false) {
      const res = await fetch(
        config.apiBaseUrl.replace(/\/$/, "") +
          "/v1/llm/configuration" +
          (detailed === "lifecycle"
            ? "?include=lifecycle"
            : detailed
              ? "?include=supply"
              : ""),
        {
          headers: callerHeaders(caller),
          signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
          cache: "no-store"
        }
      );
      if (res.status === 401 && !signal.aborted)
        expireLogin(caller.browser ?? caller.accessKey);
      if (!res.ok) throw new Error("无法读取应用声明");
      return configurationSchema.parse(await res.json());
    },
    bindings: createWorkerGroupBindingsLoader(config),
    preview: (group: string, signal: AbortSignal, limit: 100 | 1000 = 100) =>
      runtime.previewWorkers(group, limit, signal),
    network: (workers: WorkerView[], signal: AbortSignal) =>
      status.observeNetwork(workers, signal),
    scheduling: (group: string, ids: string[], signal: AbortSignal) =>
      status.observeScheduling(group, ids, signal),
    async pool(c: Configuration, signal: AbortSignal) {
      const pool = await pools.observePool(
        {
          workerGroupId: c.workerGroupId,
          poolName: c.poolName,
          bucketLimit: 50,
          sampleLimit: 50
        },
        signal
      );
      if (pool.workerGroupId !== c.workerGroupId || pool.poolName !== c.poolName)
        throw new Error("候选池身份不一致");
      return pool;
    }
  };
}

// Every refresh starts a new sample. A failed axis cannot inherit a value from an older cohort.
export function createObservations(
  source: ReturnType<typeof observationSource>,
  runtimeView = true
) {
  const state = shallowRef<Observation>({ errors: [], loading: false });
  let request: AbortController | undefined;
  function clear() {
    request?.abort();
    state.value = { errors: [], loading: false };
  }
  async function refresh(
    view: ObservationView,
    detailed = false,
    limit: 100 | 1000 = 100
  ) {
    clear();
    request = new AbortController();
    const signal = request.signal;
    const publish = (next: Partial<Observation>) => {
      if (!signal.aborted) state.value = { ...state.value, ...next };
    };
    async function read<T>(section: string, load: () => Promise<T>) {
      try {
        const value = await load();
        if (!signal.aborted) return value;
      } catch {
        publish({ errors: [...state.value.errors, section] });
      }
    }
    publish({ loading: true });
    const config = await read("应用声明", () =>
      source.configuration(signal, view === "configuration" ? "lifecycle" : detailed)
    );
    if (config) {
      publish({ config });
      if (!runtimeView) return publish({ loading: false });
      const group = config.workerGroupId;
      async function sampleWorkers() {
        const sample = await read("Worker 样本", () =>
          source.preview(group, signal, limit)
        );
        if (!sample || signal.aborted) return;
        publish({ sample });
        const rows = sample.workers;
        if (!rows.length || view !== "scheduling") return;
        const remote = rows.filter((row) => deliverySource(row) === "远程");
        await Promise.all([
          remote.length &&
            read("Adapter 连接", () => source.network(remote, signal)).then((items) =>
              publish({
                network: items && new Map(items.map((o) => [o.workerId, o]))
              })
            ),
          read("Kernel 调度", () =>
            source.scheduling(
              group,
              rows.map((w) => w.workerId),
              signal
            )
          ).then((items) =>
            publish({
              scheduling: items && new Map(items.map((o) => [o.workerId, o]))
            })
          )
        ]);
      }
      await Promise.all([
        view !== "configuration" && view !== "definitions" && sampleWorkers(),
        view === "configuration" &&
          read("平台绑定", () => source.bindings(group, signal)).then((bindings) =>
            publish({ bindings })
          ),
        view === "scheduling" &&
          read("候选池", () => source.pool(config, signal)).then((pool) =>
            publish({ pool })
          )
      ]);
    }
    publish({ loading: false });
  }
  return { state, refresh, clear };
}

export function clock(value?: string | null) {
  return value ? new Date(value).toLocaleTimeString("zh-CN", { hour12: false }) : "—";
}
export function targetText(model: Model) {
  return (
    Object.entries(model.target)
      .map(([k, v]) => k + " = " + v.join(", "))
      .join(" · ") || "任意属性"
  );
}
export function parseModels(value: unknown): string[] {
  if (typeof value !== "string") return [];
  try {
    const ids: unknown = JSON.parse(value);
    if (
      !Array.isArray(ids) ||
      !ids.length ||
      ids.length > 100 ||
      !ids.every(
        (id) =>
          typeof id === "string" &&
          id.length <= 128 &&
          id
            .split("/")
            .every(
              (part: string) =>
                part !== "." && part !== ".." && /^[a-zA-Z0-9_.-]+$/.test(part)
            )
      )
    )
      return [];
    return [...new Set<string>(ids)];
  } catch {
    return [];
  }
}

export function deliverySource(worker: WorkerView) {
  if (worker.endpointManagerId === "system-builtin") return "内置";
  return worker.endpointManagerId ? "远程" : "未知";
}

export function modelSources(sample?: WorkerPreviewResponse) {
  const sources = new Map<string, Set<string>>();
  for (const row of sample?.workers ?? []) {
    if (row.providerOwnerStatus === "unassociated") continue;
    for (const id of parseModels(row.workerProperties["chat.models"])) {
      const seen = sources.get(id) ?? new Set<string>();
      seen.add(deliverySource(row));
      sources.set(id, seen);
    }
  }
  return sources;
}

export function usageTypeLabel(type?: string) {
  switch (type) {
    case "subscription":
      return "订阅";
    case "pay-as-you-go":
      return "按量";
    case "self-hosted":
      return "自托管";
    default:
      return "—";
  }
}

// One row per Host-scoped Provider. Counts refer only to this preview.
export interface ProviderView {
  key: string;
  host: string;
  id: string;
  apiProvider?: string;
  usageType?: string;
  routeConflict: boolean;
  models: Set<string>;
  workers: WorkerView[];
  channels: number;
  source: ReturnType<typeof deliverySource> | "来源冲突";
  inconsistent: boolean;
  conflict: boolean;
}

export function coolingSamples(p: ProviderView, now = Date.now()) {
  return p.workers.filter((w) => {
    const until = w.platformProperties["llm.cooldownUntil"];
    return typeof until === "number" && until > now;
  }).length;
}

export interface OwnerReview {
  host: string;
  id: string;
  conflict: boolean;
  workers: WorkerView[];
}

export function providerSupply(
  data: Observation,
  declaredHosts: ReadonlyMap<string, { deployment: string }> = new Map()
) {
  const providers = new Map<string, ProviderView>();
  const samplesByModel = new Map<string, number>();
  const byProtocol = new Map<string, Map<string, number>>();
  const ordinals = new Map<string, Set<string>>();
  const hosts = new Set<string>();
  const owners = new Map<string, Set<string>>();
  const unique = new Map<string, WorkerView>();
  const ownerReviews = new Map<string, OwnerReview>();
  const unassociated: WorkerView[] = [];
  // Check the entire bounded sample before attaching any Worker to a Host or a declaration.
  for (const worker of data.sample?.workers ?? []) {
    if (unique.has(worker.workerId)) continue;
    unique.set(worker.workerId, worker);
    const host = worker.workerProperties["llm.hostKey"];
    if (typeof host !== "string" || !host.trim()) continue;
    const status = worker.providerOwnerStatus;
    // An unbound registration (e.g. a pre-Provider replica) is not another supplier.
    if (status !== "registered" && status !== "built-in") continue;
    const keys = owners.get(host) ?? new Set<string>();
    keys.add(status === "registered" ? "user:" + worker.providerUserId : status);
    owners.set(host, keys);
  }
  let unassigned = 0;
  for (const worker of unique.values()) {
    if (worker.providerOwnerStatus === "unassociated") {
      unassociated.push(worker);
      continue;
    }
    const p = worker.workerProperties;
    const source = deliverySource(worker);
    const models = parseModels(p["chat.models"]);
    for (const model of models)
      samplesByModel.set(model, (samplesByModel.get(model) ?? 0) + 1);
    for (const { property, name } of textDimensions) {
      for (const id of parseModels(p[property])) {
        if (!models.includes(id)) continue;
        const counts = byProtocol.get(id) ?? new Map<string, number>();
        counts.set(name, (counts.get(name) ?? 0) + 1);
        byProtocol.set(id, counts);
      }
    }
    const host = p["llm.hostKey"],
      id = p["llm.providerId"];
    if (
      typeof host !== "string" ||
      !host.trim() ||
      typeof id !== "string" ||
      !id.trim()
    ) {
      unassigned++;
      continue;
    }
    const key = JSON.stringify([host, id]);
    const status = worker.providerOwnerStatus;
    const deployment = declaredHosts.get(host)?.deployment;
    const conflict =
      (owners.get(host)?.size ?? 0) > 1 ||
      (!!status &&
        status !== "unknown" &&
        !!deployment &&
        (deployment === "built-in") !== (status === "built-in"));
    if (conflict || status === "unknown") {
      const review = ownerReviews.get(key) ?? {
        host,
        id,
        conflict,
        workers: [] as WorkerView[]
      };
      review.conflict ||= conflict;
      review.workers.push(worker);
      ownerReviews.set(key, review);
      continue;
    }
    const channel = p["llm.apiProvider"],
      rawType = p["llm.usageType"];
    const apiProvider =
      typeof channel === "string" && /^[a-zA-Z0-9_-]{1,64}$/.test(channel)
        ? channel
        : undefined;
    const usageType =
      typeof rawType === "string" && usageTypeLabel(rawType) !== "—"
        ? rawType
        : undefined;
    let row = providers.get(key);
    if (!row) {
      row = {
        key,
        host,
        id,
        apiProvider,
        usageType,
        routeConflict: false,
        models: new Set(),
        source,
        workers: [],
        channels: 0,
        inconsistent: false,
        conflict: false
      };
      providers.set(key, row);
      hosts.add(host);
      ordinals.set(key, new Set());
    }
    if (row.apiProvider !== apiProvider || row.usageType !== usageType) {
      row.routeConflict = true;
      row.apiProvider = row.usageType = undefined;
    }
    if (row.source !== source) row.source = "来源冲突";
    const replica = p["llm.replica"];
    if (typeof replica === "string" && /^[1-9][0-9]*$/.test(replica)) {
      const slots = ordinals.get(key)!;
      if (slots.has(replica)) row.conflict = true;
      slots.add(replica);
    }
    if (
      row.channels &&
      (models.length !== row.models.size ||
        models.some((model) => !row.models.has(model)))
    )
      row.inconsistent = true;
    for (const model of models) row.models.add(model);
    row.workers.push(worker);
    row.channels++;
  }
  return {
    hosts: [...hosts].sort(),
    samplesByModel,
    byProtocol,
    ownerReviews,
    unassociated,
    unassigned,
    providers: [...providers.values()].sort(
      (a, b) => a.host.localeCompare(b.host) || a.id.localeCompare(b.id)
    )
  };
}

export function modelBuckets(pool: WorkerPoolObserveResponse, model: Model) {
  const target = Object.entries(model.target);
  return pool.buckets.filter((bucket) =>
    target.every(([key, values]) => {
      const ids = parseModels(bucket.dimensions[key]);
      return values.some((value) => ids.includes(value));
    })
  );
}

export function alignment(c: Configuration, models: string[], b?: WorkerGroupBindings) {
  const target = b?.targetPools.find((p) => p.poolName === c.poolName);
  const linked = b?.matching.functions;
  const queries = [...new Set(c.models.map((model) => model.queryFunction))];
  const mapped = c.models.filter((m) => m.allowed).map((m) => m.modelId);
  return [
    {
      label: "模型目录",
      value: mapped.join(" · "),
      ok: mapped.length === models.length && mapped.every((id) => models.includes(id))
    },
    {
      label: "Project",
      value: c.projectId,
      ok: b?.projects.some((p) => p.projectId === c.projectId)
    },
    {
      label: "Worker Group",
      value: c.workerGroupId,
      ok: b && b.workerGroup?.workerGroupId === c.workerGroupId
    },
    {
      label: "执行事件",
      value: c.eventCode,
      ok: b && !!b.workerGroup?.eventCodes.includes(c.eventCode)
    },
    {
      label: "候选池",
      value: c.poolName,
      ok: b?.matching.pools.includes(c.poolName)
    },
    {
      label: "查询函数",
      value: queries.join(", "),
      ok:
        linked &&
        queries.every((name) =>
          linked.some((q) => q.name === name && q.poolName === c.poolName)
        )
    },

    {
      label: "模型维度",
      value: c.providerAffinity
        ? "model ← chat.models · host ← llm.hostKey · provider ← llm.providerId"
        : "model ← worker · chat.models（必填集合）",
      ok:
        b &&
        !!target &&
        queries.includes(target.functionName) &&
        target.dimensions.some(
          (d) =>
            d.name === "model" &&
            d.source === "worker" &&
            d.propertyKey === "chat.models" &&
            d.multiValue === true &&
            d.required
        ) &&
        (!c.providerAffinity ||
          [
            ["host", "llm.hostKey"],
            ["provider", "llm.providerId"]
          ].every(([field, property]) =>
            target.dimensions.some(
              (d) =>
                d.name === field &&
                d.source === "worker" &&
                d.propertyKey === property &&
                !d.multiValue &&
                d.required
            )
          ))
    }
  ];
}
