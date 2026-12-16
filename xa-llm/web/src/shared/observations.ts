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
    maxActiveSessions: z.number().int().min(1).max(4096),
    maxRequestBytes: z.number().int().min(1).max(2097152),
    maxInflightInputBytes: z.number().int().min(1).max(268435456),
    executionLeaseMillis: z.number().int().positive(),
    models: z
      .array(
        z.strictObject({
          modelId: name,
          queryFunction: name,
          target: z
            .record(name, z.array(name))
            .refine((t) =>
              Object.entries(t).every(([k, v]) =>
                k === "source"
                  ? v.length <= 100 &&
                    new Set(v).size === v.length &&
                    v.every((id) => /^[A-Za-z0-9_-]{1,64}$/.test(id))
                  : v.length > 0
              )
            ),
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
      .map(([k, v]) => k + " = " + (v.join(", ") || "不接纳来源"))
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

export function resourceGroups(
  models: string[],
  workers: WorkerView[],
  rules: Model[] = []
) {
  const sources = new Map(rules.map((m) => [m.modelId, m.target.source]));
  const groups = new Map(models.map((id) => [id, [] as WorkerView[]]));
  const other: WorkerView[] = [];
  const unique = [...new Map(workers.map((row) => [row.workerId, row])).values()];
  for (const worker of unique) {
    const ids = workerModels(worker);
    const source = worker.workerProperties["llm.source"];
    let unmapped = !ids.length;
    for (const id of ids) {
      const allowed = sources.get(id);
      if (
        !groups.has(id) ||
        (allowed && (typeof source !== "string" || !allowed.includes(source)))
      )
        unmapped = true;
      else groups.get(id)?.push(worker);
    }
    if (unmapped) other.push(worker);
  }
  return { groups, other, unique };
}

export function declaredSources(workers: WorkerView[]) {
  interface Source {
    host: string;
    provider: string;
    rows: WorkerView[];
    replicas: Map<string, number>;
    models: Set<string>;
  }
  const grouped = new Map<string, Source>();
  for (const worker of new Map(workers.map((w) => [w.workerId, w])).values()) {
    const fields = worker.workerProperties;
    const host = fields["llm.hostKey"],
      provider = fields["llm.providerId"],
      ordinal = fields["llm.replica"];
    const known =
      typeof host === "string" &&
      host.trim() &&
      typeof provider === "string" &&
      provider.trim() &&
      typeof ordinal === "string" &&
      /^[1-9][0-9]*$/.test(ordinal);
    const key = known ? JSON.stringify([host, provider]) : "";
    let source = grouped.get(key);
    if (!source) {
      source = {
        host: known ? String(host) : "来源未知",
        provider: known ? String(provider) : "",
        rows: [],
        replicas: new Map(),
        models: new Set()
      };
      grouped.set(key, source);
    }
    source.rows.push(worker);
    for (const model of workerModels(worker)) source.models.add(model);
    if (known)
      source.replicas.set(
        String(ordinal),
        (source.replicas.get(String(ordinal)) ?? 0) + 1
      );
  }
  return Array.from(grouped, ([key, value]) => ({
    key,
    ...value,
    conflict: Array.from(value.replicas.values()).some((n) => n > 1)
  }));
}

export function modelBuckets(pool: WorkerPoolObserveResponse, model: Model) {
  const target = Object.entries(model.target);
  return pool.buckets.filter((bucket) =>
    target.every(([key, values]) => {
      if (key === "source")
        return values.some((value) => value === bucket.dimensions[key]);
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
      value: c.models.some((m) => m.target.source?.length)
        ? "model ← chat.models · source ← llm.source"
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
        (!c.models.some((m) => m.target.source?.length) ||
          target.dimensions.some(
            (d) =>
              d.name === "source" &&
              d.source === "worker" &&
              d.propertyKey === "llm.source" &&
              !d.multiValue &&
              !d.required
          ))
    }
  ];
}
