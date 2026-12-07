import { sessionAuthHeaders } from "@/access-session";
import axios from "axios";
import { reactive } from "vue";
import { z } from "zod";
import { workerGroupViewSchema } from "./schemas";
import { MOCK_WORKER_GROUPS } from "./mock-data";
import { MOCK_PROJECTS, MOCK_AGENT_GROUPS } from "./mock-projects";
import type { RuntimeViewerConfig } from "./types";

const name = z.string().min(1);
export const workerGroupBindingsSchema = z.strictObject({
  workerGroupId: name,
  workerGroup: workerGroupViewSchema.nullable(),
  matching: z.strictObject({
    pools: z.array(name),
    functions: z.array(z.strictObject({ name, poolName: name.nullable() }))
  }),
  fixedWindowPools: z.array(
    z.strictObject({
      poolName: name,
      functionName: name,
      timestampProperty: name,
      countProperty: name,
      windowMillis: z.number().int().positive(),
      maxCount: z.number().int().positive(),
      feedback: z.strictObject({
        observationEventName: z.literal("worker.assigned"),
        messageEvents: z.array(name).min(1)
      })
    })
  ),
  targetPools: z.array(
    z.strictObject({
      poolName: name,
      functionName: name,
      dimensions: z.array(
        z.strictObject({
          name,
          source: z.enum(["worker", "platform"]),
          propertyKey: name,
          required: z.boolean()
        })
      ),
      fixedWindow: z
        .strictObject({
          timestampProperty: name,
          countProperty: name,
          windowMillis: z.number().int().positive(),
          maxCount: z.number().int().positive()
        })
        .nullable(),
      cooldownUntilProperty: name.nullable()
    })
  ),
  feedbackProjections: z.array(
    z.strictObject({
      kind: name,
      observationEvents: z.array(name),
      messageEvents: z.array(name),
      targetProperties: z.array(name),
      parameters: z.record(z.string(), z.number().int())
    })
  ),
  projects: z.array(
    z.strictObject({
      projectId: name
    })
  ),
  readAt: z.string().datetime({ offset: true })
});
export const projectTopologySchema = z.strictObject({
  projectId: name,
  workerGroupIds: z.array(name),
  poolBindings: z
    .array(
      z.strictObject({
        poolName: name,
        allPoolGroups: z.boolean(),
        workerGroupIds: z.array(name)
      })
    )
    .default([]),
  targetedBindings: z
    .array(
      z.strictObject({
        workerGroupIds: z.array(name),
        functions: z.array(name)
      })
    )
    .default([]),
  exclusiveInputOwner: name.nullable()
});
export const workerGroupBindingsDirectorySchema = z.strictObject({
  workerGroupIds: z.array(name),
  projects: z.array(projectTopologySchema).optional(),
  readAt: z.string().datetime({ offset: true })
});
export type ProjectTopology = z.infer<typeof projectTopologySchema>;
export type WorkerGroupBindings = z.infer<typeof workerGroupBindingsSchema>;
export type WorkerGroupBindingsDirectory = z.infer<
  typeof workerGroupBindingsDirectorySchema
>;
export type WorkerGroupBindingsLoader = (
  group: string,
  signal?: AbortSignal
) => Promise<WorkerGroupBindings>;

export function mockWorkerGroupBindings(workerGroupId: string): WorkerGroupBindings {
  const batchCheckSimGroup =
    workerGroupId === "app-a-sim" || workerGroupId === "app-b-sim"
      ? {
          workerGroupId,
          attributes: { source: "mock-preview" },
          eventCodes: [
            "extension.worker.app.registration.check",
            "extension.worker.message.send"
          ]
        }
      : workerGroupId === "demo-sim"
        ? {
            workerGroupId,
            attributes: { source: "mock-preview" },
            eventCodes: [
              "extension.worker.string.md5",
              "extension.worker.string.md5.batch",
              "extension.worker.string.sha1",
              "extension.worker.string.base64.encode",
              "extension.worker.phonenumber.original-carrier",
              "extension.worker.phonenumber.original-carrier.batch",
              "extension.worker.integer.uint32-prime",
              "extension.worker.sms.number.lease",
              "extension.worker.message.send"
            ]
          }
        : null;
  const workerGroup =
    batchCheckSimGroup ??
    MOCK_WORKER_GROUPS.find((group) => group.workerGroupId === workerGroupId) ??
    MOCK_AGENT_GROUPS.find((group) => group.workerGroupId === workerGroupId)
      ?.workerGroup ??
    null;
  const anyEnabled =
    batchCheckSimGroup !== null ||
    MOCK_WORKER_GROUPS.some((group) => group.workerGroupId === workerGroupId);
  const window =
    workerGroupId === "scenario-phone-number-workers"
      ? {
          poolName: "phone-window-demo",
          functionName: "worker.phone-window-demo",
          timestampProperty: "demoAssignedAt",
          countProperty: "demoAssignmentCount",
          windowMillis: 60000,
          maxCount: 10,
          feedback: {
            observationEventName: "worker.assigned" as const,
            messageEvents: ["extension.worker.phonenumber.original-carrier"]
          }
        }
      : workerGroupId === "android-demo-workers"
        ? {
            poolName: "device-window",
            functionName: "worker.device.available",
            timestampProperty: "deviceAssignedAt",
            countProperty: "deviceAssignmentCount",
            windowMillis: 60000,
            maxCount: 10,
            feedback: {
              observationEventName: "worker.assigned" as const,
              messageEvents: ["extension.worker.android.string.digest"]
            }
          }
        : null;
  const extraPools =
    workerGroupId === "demo-sim"
      ? ["country", "messaging"]
      : workerGroupId === "app-a-sim" || workerGroupId === "app-b-sim"
        ? ["messaging"]
        : [];
  const extraFunctions =
    workerGroupId === "demo-sim"
      ? [
          { name: "worker.country", poolName: "country" },
          { name: "worker.messaging.available", poolName: "messaging" },
          { name: "worker.phone", poolName: null }
        ]
      : workerGroupId === "app-a-sim" || workerGroupId === "app-b-sim"
        ? [{ name: "worker.messaging.available", poolName: "messaging" }]
        : [];
  const targetPools: WorkerGroupBindings["targetPools"] =
    workerGroupId === "app-a-sim" || workerGroupId === "app-b-sim"
      ? [
          {
            poolName: "batch-check-target",
            functionName: "worker.batch-check.target",
            dimensions: [
              {
                name: "country",
                source: "worker",
                propertyKey: "country",
                required: true
              },
              {
                name: "device",
                source: "worker",
                propertyKey: "device",
                required: true
              }
            ],
            fixedWindow: {
              timestampProperty: "lastAssignedAt",
              countProperty: "windowAssignmentCount",
              windowMillis: 60000,
              maxCount: 10
            },
            cooldownUntilProperty: "batchCheckCooldownUntil"
          }
        ]
      : [];
  const feedbackProjections: WorkerGroupBindings["feedbackProjections"] = [
    ...(window
      ? [
          {
            kind: "assignment_window",
            observationEvents: [window.feedback.observationEventName],
            messageEvents: [...window.feedback.messageEvents],
            targetProperties: [window.timestampProperty, window.countProperty],
            parameters: { windowMillis: window.windowMillis, maxCount: window.maxCount }
          }
        ]
      : []),
    ...(workerGroupId === "app-a-sim" || workerGroupId === "app-b-sim"
      ? [
          {
            kind: "assignment_window",
            observationEvents: ["worker.assigned"],
            messageEvents: ["extension.worker.app.registration.check"],
            targetProperties: ["lastAssignedAt", "windowAssignmentCount"],
            parameters: { windowMillis: 60000 }
          },
          {
            kind: "failure_cooldown",
            observationEvents: [
              "worker.execution.failed",
              "worker.execution.succeeded"
            ],
            messageEvents: ["extension.worker.app.registration.check"],
            targetProperties: [
              "batchCheckConsecutiveFailures",
              "batchCheckCooldownUntil"
            ],
            parameters: { failureThreshold: 3, cooldownMillis: 30000 }
          }
        ]
      : [])
  ];
  return structuredClone({
    workerGroupId,
    workerGroup,
    readAt: new Date().toISOString(),
    projects: MOCK_PROJECTS.filter((p) => p.workerGroupIds.includes(workerGroupId)).map(
      ({ projectId }) => ({ projectId })
    ),
    matching: {
      pools: [
        ...(anyEnabled ? ["any"] : []),
        ...extraPools,
        ...(window ? [window.poolName] : []),
        ...targetPools.map((p) => p.poolName)
      ],
      functions: [
        { name: "workerId", poolName: null },
        ...(anyEnabled ? [{ name: "worker.any", poolName: "any" }] : []),
        ...extraFunctions,
        ...(window ? [{ name: window.functionName, poolName: window.poolName }] : []),
        ...targetPools.map((p) => ({ name: p.functionName, poolName: p.poolName }))
      ]
    },
    fixedWindowPools: window ? [window] : [],
    targetPools,
    feedbackProjections
  });
}
export function createWorkerGroupBindingsDirectoryLoader(config: RuntimeViewerConfig) {
  if (config.mode === "mock")
    return async (_signal?: AbortSignal): Promise<WorkerGroupBindingsDirectory> => ({
      workerGroupIds: [
        ...new Set([
          ...MOCK_WORKER_GROUPS.map((g) => g.workerGroupId),
          ...MOCK_PROJECTS.flatMap((p) => p.workerGroupIds)
        ])
      ].sort(),
      projects: MOCK_PROJECTS.map((p) => ({
        projectId: p.projectId,
        workerGroupIds: [...p.workerGroupIds],
        poolBindings: p.poolBindings.map((b) => ({
          poolName: b.poolName,
          allPoolGroups: b.allPoolGroups,
          workerGroupIds: [...b.workerGroupIds]
        })),
        targetedBindings: p.targetedBindings.map((b) => ({
          workerGroupIds: [...b.workerGroupIds],
          functions: [...b.functions]
        })),
        exclusiveInputOwner:
          p.projectId === "messages"
            ? "message-campaigns"
            : p.projectId === "batch-checks"
              ? "batch-checks"
              : null
      })),
      readAt: new Date().toISOString()
    });
  const client = axios.create({ baseURL: config.apiBaseUrl, timeout: 5000 });
  return async (signal?: AbortSignal) =>
    workerGroupBindingsDirectorySchema.parse(
      (
        await client.get("/v1/runtime-view/worker-groups/bindings", {
          signal,
          headers: {
            "X-Request-Id": `group-directory-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        })
      ).data
    );
}
export function createWorkerGroupBindingsLoader(
  config: RuntimeViewerConfig
): WorkerGroupBindingsLoader {
  if (config.mode === "mock") return async (group) => mockWorkerGroupBindings(group);
  const client = axios.create({ baseURL: config.apiBaseUrl, timeout: 5000 });
  return async (group, signal) => {
    const response = await client.get(
      `/v1/runtime-view/worker-groups/${encodeURIComponent(group)}/bindings`,
      {
        signal,
        headers: {
          "X-Request-Id": `group-bindings-${crypto.randomUUID()}`,
          ...sessionAuthHeaders()
        }
      }
    );
    const value = workerGroupBindingsSchema.parse(response.data);
    if (
      value.workerGroupId !== group ||
      (value.workerGroup !== null && value.workerGroup.workerGroupId !== group)
    )
      throw new Error("Group 绑定响应身份不一致");
    return value;
  };
}

export function createWorkerGroupBindingsState(load: WorkerGroupBindingsLoader) {
  interface Entry {
    snapshot?: WorkerGroupBindings;
    loading: boolean;
    stale: boolean;
    error: string;
  }
  const entries = reactive<Record<string, Entry>>({});
  const requests = new Map<string, AbortController>();
  let disposed = false;
  function entry(group: string): Entry {
    if (!entries[group]) entries[group] = { loading: false, stale: false, error: "" };
    return entries[group];
  }
  async function refresh(group: string) {
    if (disposed) return;
    requests.get(group)?.abort();
    const request = new AbortController();
    requests.set(group, request);
    const state = entry(group);
    state.loading = true;
    state.error = "";
    try {
      const snapshot = await load(group, request.signal);
      if (disposed || requests.get(group) !== request) return;
      if (snapshot.workerGroupId !== group) throw new Error("Group 绑定响应身份不一致");
      state.snapshot = snapshot;
      state.stale = false;
    } catch {
      if (disposed || requests.get(group) !== request || request.signal.aborted) return;
      state.stale = true;
      state.error = "资源绑定读取失败，请手动重试。已有快照保持不变。";
    } finally {
      if (requests.get(group) === request) {
        state.loading = false;
        requests.delete(group);
      }
    }
  }
  function dispose() {
    disposed = true;
    requests.forEach((request) => request.abort());
    requests.clear();
  }
  return { entry, refresh, dispose };
}
