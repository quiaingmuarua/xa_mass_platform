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
    mode: z.enum(["single", "reference"]),
    poolName: name,
    models: z
      .array(
        z.strictObject({
          modelId: name,
          queryFunction: name,
          target: z.record(name, z.array(name).min(1)),
          refillCount: z.number().int().positive()
        })
      )
      .min(1)
  })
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
        config.apiBaseUrl.replace(/\/$/, "") + "/v1/chat/configuration",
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
export function resourceGroups(
  models: string[],
  mode: Configuration["mode"],
  workers: WorkerView[]
) {
  const groups = new Map(models.map((id) => [id, [] as WorkerView[]]));
  const other: WorkerView[] = [];
  for (const worker of workers) {
    const value = mode === "single" ? models[0] : worker.workerProperties["chat.model"];
    const group = typeof value === "string" ? groups.get(value) : undefined;
    (group ?? other).push(worker);
  }
  return { groups, other };
}
export function modelBucket(pool: WorkerPoolObserveResponse, model: Model) {
  const target = Object.entries(model.target);
  return pool.buckets.find(
    (bucket) =>
      target.length === Object.keys(bucket.dimensions).length &&
      target.every(([key, values]) => values.includes(bucket.dimensions[key]!))
  );
}
export function alignment(c: Configuration, models: string[], b?: WorkerGroupBindings) {
  const target = b?.targetPools.find((p) => p.poolName === c.poolName);
  const linked = b?.matching.functions;
  const queries = [...new Set(c.models.map((model) => model.queryFunction))];
  const mapped = c.models.map((m) => m.modelId);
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
    ...(c.mode === "reference"
      ? [
          {
            label: "模型维度",
            value: "model ← worker · chat.model（必填）",
            ok:
              b &&
              !!target &&
              queries.includes(target.functionName) &&
              target.dimensions.some(
                (d) =>
                  d.name === "model" &&
                  d.source === "worker" &&
                  d.propertyKey === "chat.model" &&
                  d.required
              )
          }
        ]
      : [])
  ];
}
