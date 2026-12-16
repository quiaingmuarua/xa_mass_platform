import { shallowRef } from "vue";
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
export const configurationSchema = z
  .strictObject({
    projectId: name,
    workerGroupId: name,
    eventCode: name,
    defaultModel: name,
    poolName: name,
    candidateCount: z.number().int().positive(),
    providerAffinity: z.boolean(),
    maxActiveSessions: z.number().int().min(1).max(4096),
    maxRequestBytes: z.number().int().min(1).max(2097152),
    maxInflightInputBytes: z.number().int().min(1).max(268435456),
    executionLeaseMillis: z.number().int().positive(),
    models: z
      .array(
        z.strictObject({
          modelId: name,
          queryFunction: name,
          target: z.record(name, z.array(name).min(1)),
          allowed: z.boolean(),
          restricted: z.boolean(),
          codingOnly: z.boolean()
        })
      )
      .min(1)
  })
  .refine((c) => c.maxInflightInputBytes >= c.maxRequestBytes)
  .refine((c) => new Set(c.models.map((m) => m.modelId)).size === c.models.length);
export type Configuration = z.infer<typeof configurationSchema>;
export type Model = Configuration["models"][number];
export type ObservationView = "resources" | "scheduling" | "configuration";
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
    async configuration(signal: AbortSignal) {
      const res = await fetch(
        config.apiBaseUrl.replace(/\/$/, "") + "/v1/llm/configuration",
        {
          headers: callerHeaders(caller),
          signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
          cache: "no-store"
        }
      );
      if (!res.ok) throw new Error("无法读取应用声明");
      return configurationSchema.parse(await res.json());
    },
    bindings: createWorkerGroupBindingsLoader(config),
    preview: (group: string, signal: AbortSignal) =>
      runtime.previewWorkers(group, 100, signal),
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
export function createObservations(source: ReturnType<typeof observationSource>) {
  const state = shallowRef<Observation>({ errors: [], loading: false });
  let request: AbortController | undefined;
  function clear() {
    request?.abort();
    state.value = { errors: [], loading: false };
  }
  async function refresh(view: ObservationView) {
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
    const config = await read("应用声明", () => source.configuration(signal));
    if (config) {
      publish({ config });
      const group = config.workerGroupId;
      async function sampleWorkers() {
        const sample = await read("Worker 样本", () => source.preview(group, signal));
        if (!sample) return;
        publish({ sample });
        const rows = sample.workers;
        if (!rows.length) return;
        await Promise.all([
          read("Adapter 连接", () => source.network(rows, signal)).then((items) =>
            publish({ network: items && new Map(items.map((o) => [o.workerId, o])) })
          ),
          read("Kernel 调度", () =>
            source.scheduling(
              group,
              rows.map((w) => w.workerId),
              signal
            )
          ).then((items) =>
            publish({ scheduling: items && new Map(items.map((o) => [o.workerId, o])) })
          )
        ]);
      }
      await Promise.all([
        view !== "configuration" && sampleWorkers(),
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
export function workerRoute(group: string, worker?: string) {
  return { path: "/runtime/workers", query: { view: "workers", group, worker } };
}
export function bindingsRoute(group: string) {
  return { path: "/runtime/workers", query: { view: "bindings", group } };
}
function parseModels(value: unknown): string[] {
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

export function workerModels(worker: WorkerView) {
  return parseModels(worker.workerProperties["chat.models"]);
}

export interface HostView {
  hostKey: string;
  providers: ProviderView[];
}

export interface ProviderView {
  hostKey: string;
  providerId: string;
  workers: WorkerView[];
  models: Set<string>;
  replicas: Map<string, number>;
  replicaConflict: boolean;
  inconsistentModels: boolean;
}

export function replica(row: WorkerView) {
  const ordinal = row.workerProperties["llm.replica"];
  return typeof ordinal === "string" && /^[1-9][0-9]*$/.test(ordinal)
    ? ordinal
    : undefined;
}

// Both views use the same sample. A model membership counts once per Worker,
// even if the Provider's other replicas declare a different set of models.
export function resourceGroups(declared: string[], workers: WorkerView[]) {
  const hosts = new Map<string, HostView>();
  const providers = new Map<string, ProviderView>();
  const byModel = new Map<
    string,
    {
      workers: WorkerView[];
      providers: Map<ProviderView, number>;
      unassigned: WorkerView[];
      shared: number;
    }
  >();
  const unique = [...new Map(workers.map((row) => [row.workerId, row])).values()];
  const unassigned: WorkerView[] = [];
  const workerDeclarations = new Map<string, string[]>();
  const unknownModels = new Set<string>();
  const catalog = new Set(declared);
  for (const worker of unique) {
    const ids = workerModels(worker);
    workerDeclarations.set(worker.workerId, ids);
    const hostKey = worker.workerProperties["llm.hostKey"];
    const providerId = worker.workerProperties["llm.providerId"];
    if (
      typeof hostKey !== "string" ||
      !hostKey.trim() ||
      typeof providerId !== "string" ||
      !providerId.trim()
    ) {
      unassigned.push(worker);
      continue;
    }
    const key = JSON.stringify([hostKey, providerId]);
    let host = hosts.get(hostKey);
    if (!host) {
      host = { hostKey, providers: [] };
      hosts.set(hostKey, host);
    }
    let provider = providers.get(key);
    if (!provider) {
      provider = {
        hostKey,
        providerId,
        workers: [],
        models: new Set(),
        replicas: new Map(),
        inconsistentModels: false,
        replicaConflict: false
      };
      providers.set(key, provider);
      host.providers.push(provider);
    }
    const seen = provider.models;
    if (
      provider.workers.length &&
      (seen.size !== ids.length || ids.some((id) => !seen.has(id)))
    ) {
      provider.inconsistentModels = true;
    }
    provider.workers.push(worker);
    for (const id of ids) seen.add(id);
    const ordinal = replica(worker);
    if (ordinal) {
      if (provider.replicas.has(ordinal)) provider.replicaConflict = true;
      provider.replicas.set(ordinal, (provider.replicas.get(ordinal) ?? 0) + 1);
    }
  }
  function indexWorker(worker: WorkerView, provider?: ProviderView) {
    const ids = workerDeclarations.get(worker.workerId)!;
    for (const id of ids) {
      if (!catalog.has(id)) unknownModels.add(id);
      let group = byModel.get(id);
      if (!group) {
        group = { workers: [], providers: new Map(), unassigned: [], shared: 0 };
        byModel.set(id, group);
      }
      group.workers.push(worker);
      if (ids.length > 1) group.shared++;
      if (provider)
        group.providers.set(provider, (group.providers.get(provider) ?? 0) + 1);
      else group.unassigned.push(worker);
    }
  }
  const ordered = [...hosts.values()].sort((a, b) =>
    a.hostKey.localeCompare(b.hostKey)
  );
  for (const host of ordered) {
    host.providers.sort((a, b) => a.providerId.localeCompare(b.providerId));
    for (const provider of host.providers) {
      provider.workers.sort(
        (a, b) =>
          Number(replica(a) ?? Infinity) - Number(replica(b) ?? Infinity) ||
          a.workerId.localeCompare(b.workerId)
      );
      for (const worker of provider.workers) indexWorker(worker, provider);
    }
  }
  for (const worker of unassigned) indexWorker(worker);
  return {
    unique,
    hosts: ordered,
    providerCount: providers.size,
    unassigned,
    workerDeclarations,
    byModel,
    unknownModels
  };
}

export type ResourceGroups = ReturnType<typeof resourceGroups>;

export function observedCount(
  data: Observation,
  workers: WorkerView[],
  axis: "network" | "scheduling"
) {
  const states = data[axis];
  if (!states) return;
  let count = 0;
  for (const worker of workers) {
    const state = states.get(worker.workerId)?.state;
    if (state === undefined) return;
    if (state === (axis === "network" ? "connected" : "recovery")) count++;
  }
  return count;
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
    { label: "候选池", value: c.poolName, ok: b?.matching.pools.includes(c.poolName) },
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
