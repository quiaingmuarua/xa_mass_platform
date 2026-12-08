import { sessionAuthHeaders } from "@/access-session";
import axios from "axios";
import { reactive } from "vue";
import { z } from "zod";
import { workerGroupViewSchema } from "./schemas";
import { MOCK_WORKER_GROUPS } from "./mock-data";
import { MOCK_PROJECTS, MOCK_AGENT_GROUPS } from "./mock-projects";
import type { RuntimeViewerConfig } from "./types";

const name = z.string().min(1);
export const PROJECT_ID_PATTERN = /^[a-z0-9][a-z0-9_-]{0,63}$/;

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

export const poolOptionSchema = z.strictObject({
  poolName: name,
  workerGroupIds: z.array(name)
});

export const groupTargetedCapabilitiesSchema = z.strictObject({
  workerGroupId: name,
  functions: z.array(name)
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
  exclusiveInputOwner: name.nullable(),
  source: z.enum(["control-plane", "config", "module"]).default("config"),
  editable: z.boolean().default(false)
});

export const workerGroupBindingsDirectorySchema = z.strictObject({
  workerGroupIds: z.array(name),
  projects: z.array(projectTopologySchema).optional(),
  availablePools: z.array(poolOptionSchema).optional(),
  groupTargetedCapabilities: z.array(groupTargetedCapabilitiesSchema).optional(),
  projectDirectoryWritable: z.boolean().optional(),
  readAt: z.string().datetime({ offset: true })
});

export const projectViewResponseSchema = z.strictObject({
  projectId: name,
  workerGroupIds: z.array(name),
  poolBindings: z.array(
    z.strictObject({
      poolName: name,
      allPoolGroups: z.boolean(),
      workerGroupIds: z.array(name)
    })
  ),
  targetedBindings: z.array(
    z.strictObject({
      workerGroupIds: z.array(name),
      functions: z.array(name)
    })
  )
});

export type PoolOption = z.infer<typeof poolOptionSchema>;
export type GroupTargetedCapabilities = z.infer<typeof groupTargetedCapabilitiesSchema>;
export type ProjectTopology = z.infer<typeof projectTopologySchema>;
export type WorkerGroupBindings = z.infer<typeof workerGroupBindingsSchema>;
export type WorkerGroupBindingsDirectory = z.infer<
  typeof workerGroupBindingsDirectorySchema
>;
export type ProjectViewResponse = z.infer<typeof projectViewResponseSchema>;

export interface PoolBindingInput {
  poolName: string;
  workerGroupIds: string[];
  allPoolGroups: boolean;
}

export interface TargetedBindingInput {
  workerGroupIds: string[];
  functions: string[];
}

export interface CreateProjectInput {
  projectId: string;
  poolBindings: PoolBindingInput[];
  targetedBindings: TargetedBindingInput[];
}

export interface UpdateProjectInput {
  poolBindings: PoolBindingInput[];
  targetedBindings: TargetedBindingInput[];
}

export interface ProjectDirectoryMutator {
  create(input: CreateProjectInput): Promise<ProjectViewResponse>;
  update(projectId: string, input: UpdateProjectInput): Promise<ProjectViewResponse>;
  remove(projectId: string): Promise<void>;
}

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

function buildMockMatchingCatalog(allGroupIds: string[]): {
  availablePools: PoolOption[];
  groupTargetedCapabilities: GroupTargetedCapabilities[];
} {
  const poolMap = new Map<string, Set<string>>();
  const groupTargetedCapabilities: GroupTargetedCapabilities[] = [];
  for (const groupId of allGroupIds) {
    const detail = mockWorkerGroupBindings(groupId);
    for (const pool of detail.matching.pools) {
      if (!poolMap.has(pool)) poolMap.set(pool, new Set());
      poolMap.get(pool)!.add(groupId);
    }
    groupTargetedCapabilities.push({
      workerGroupId: groupId,
      functions: detail.matching.functions
        .filter((fn) => fn.poolName === null)
        .map((fn) => fn.name)
        .sort()
    });
  }
  const availablePools = [...poolMap.entries()]
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([poolName, groups]) => ({
      poolName,
      workerGroupIds: [...groups].sort()
    }));
  return { availablePools, groupTargetedCapabilities };
}

export function createWorkerGroupBindingsDirectoryLoader(config: RuntimeViewerConfig) {
  if (config.mode === "mock")
    return async (_signal?: AbortSignal): Promise<WorkerGroupBindingsDirectory> => {
      const workerGroupIds = [
        ...new Set([
          ...MOCK_WORKER_GROUPS.map((g) => g.workerGroupId),
          ...MOCK_PROJECTS.flatMap((p) => p.workerGroupIds)
        ])
      ].sort();
      const { availablePools, groupTargetedCapabilities } =
        buildMockMatchingCatalog(workerGroupIds);
      return {
        workerGroupIds,
        projects: MOCK_PROJECTS.map((p) => {
          const exclusiveInputOwner =
            p.exclusiveInputOwner !== undefined
              ? p.exclusiveInputOwner
              : p.projectId === "messages"
                ? "message-campaigns"
                : p.projectId === "batch-checks"
                  ? "batch-checks"
                  : null;
          const source = p.source ?? (exclusiveInputOwner ? "module" : "control-plane");
          return {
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
            exclusiveInputOwner,
            source,
            editable: source === "control-plane" && exclusiveInputOwner === null
          };
        }),
        availablePools,
        groupTargetedCapabilities,
        projectDirectoryWritable: true,
        readAt: new Date().toISOString()
      };
    };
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

function resolveMockBindings(
  poolBindings: PoolBindingInput[],
  targetedBindings: TargetedBindingInput[]
): Omit<ProjectViewResponse, "projectId"> {
  if (poolBindings.length === 0 && targetedBindings.length === 0) {
    throw new Error("请至少配置 1 条 Pool 策略绑定或无 Pool 定向调度规则。");
  }
  const allKnownGroups = [
    ...new Set([
      ...MOCK_WORKER_GROUPS.map((g) => g.workerGroupId),
      ...MOCK_PROJECTS.flatMap((p) => p.workerGroupIds)
    ])
  ].sort();
  const { availablePools } = buildMockMatchingCatalog(allKnownGroups);
  const poolIndex = new Map(availablePools.map((p) => [p.poolName, p.workerGroupIds]));

  const seenPools = new Set<string>();
  const resolvedPools: ProjectViewResponse["poolBindings"] = [];
  const unionGroups = new Set<string>();
  for (const item of poolBindings) {
    if (!item.poolName || seenPools.has(item.poolName)) {
      throw new Error(`Pool 绑定名称为空或重复：${item.poolName}`);
    }
    seenPools.add(item.poolName);
    const eligible = poolIndex.get(item.poolName) ?? [];
    const groups = item.allPoolGroups ? [...eligible] : [...item.workerGroupIds];
    if (groups.length === 0) {
      throw new Error(`Pool ${item.poolName} 至少需要匹配一个 WorkerGroup。`);
    }
    for (const g of groups) {
      if (!eligible.includes(g)) {
        throw new Error(
          `WorkerGroup ${g} 未在 Matching 中启用 Pool ${item.poolName}。`
        );
      }
      unionGroups.add(g);
    }
    resolvedPools.push({
      poolName: item.poolName,
      allPoolGroups: item.allPoolGroups,
      workerGroupIds: groups
    });
  }

  const seenTargetedGroups = new Set<string>();
  const resolvedTargeted: ProjectViewResponse["targetedBindings"] = [];
  for (const item of targetedBindings) {
    if (item.workerGroupIds.length === 0) {
      throw new Error("无 Pool 定向规则至少需要选择一个 WorkerGroup。");
    }
    for (const g of item.workerGroupIds) {
      if (seenTargetedGroups.has(g)) {
        throw new Error(`WorkerGroup ${g} 在无 Pool 定向规则中重复声明。`);
      }
      seenTargetedGroups.add(g);
      unionGroups.add(g);
    }
    resolvedTargeted.push({
      workerGroupIds: [...item.workerGroupIds],
      functions: [...item.functions]
    });
  }

  return {
    workerGroupIds: [...unionGroups],
    poolBindings: resolvedPools,
    targetedBindings: resolvedTargeted
  };
}

function mapProjectWriteError(cause: unknown, fallback: string): Error {
  if (axios.isAxiosError(cause)) {
    const status = cause.response?.status;
    const data = cause.response?.data as
      | { code?: number; message?: string; requestId?: string }
      | undefined;
    const code = data?.code;
    const suffix = data?.requestId ? ` (requestId: ${data.requestId})` : "";
    if (status === 403 || code === 12013) {
      return new Error(`仅管理员账号可以管理 Project。${suffix}`);
    }
    if (code === 18014) {
      return new Error(`请先在用户管理中撤销该 Project 的显式授权。${suffix}`);
    }
    if (code === 18015) {
      return new Error(
        `该 Project 仍有热 Task 引用，请先关闭常驻 RPC 并等待任务热数据回收。${suffix}`
      );
    }
    if (status === 409 || code === 18012) {
      return new Error(
        `操作被拒绝：Project 目录当前为只读模式、目标 Project 由 Scenario 模块托管，或 Project ID 已存在。${suffix}`
      );
    }
    if (status === 400 || code === 18011 || code === 19001) {
      return new Error(
        `Project 标识或绑定配置无效，请检查 Pool、WorkerGroup 与定向函数是否匹配启动配置。${suffix}`
      );
    }
    if (status === 503 || code === 18013) {
      return new Error(
        `控制面存储或依赖暂时不可用，当前内存快照未变更，请刷新后重试。${suffix}`
      );
    }
  }
  return cause instanceof Error ? cause : new Error(fallback);
}

export function createProjectDirectoryMutator(
  config: RuntimeViewerConfig
): ProjectDirectoryMutator {
  if (config.mode === "mock") {
    return {
      async create(input: CreateProjectInput): Promise<ProjectViewResponse> {
        if (
          !PROJECT_ID_PATTERN.test(input.projectId) ||
          input.projectId === "default"
        ) {
          throw new Error(
            "Project ID 需符合 ^[a-z0-9][a-z0-9_-]{0,63}$ 且不可为 default。"
          );
        }
        if (MOCK_PROJECTS.some((p) => p.projectId === input.projectId)) {
          throw new Error(`Project ${input.projectId} 已存在。`);
        }
        const resolved = resolveMockBindings(
          input.poolBindings,
          input.targetedBindings
        );
        MOCK_PROJECTS.push({
          projectId: input.projectId,
          ...resolved,
          source: "control-plane",
          exclusiveInputOwner: null
        });
        return { projectId: input.projectId, ...resolved };
      },
      async update(
        projectId: string,
        input: UpdateProjectInput
      ): Promise<ProjectViewResponse> {
        const index = MOCK_PROJECTS.findIndex((p) => p.projectId === projectId);
        if (index < 0) {
          throw new Error(`未找到 Project：${projectId}`);
        }
        const target = MOCK_PROJECTS[index]!;
        const exclusive =
          target.exclusiveInputOwner !== undefined
            ? target.exclusiveInputOwner
            : projectId === "messages" || projectId === "batch-checks"
              ? projectId
              : null;
        if (target.source === "module" || exclusive !== null) {
          throw new Error(`Project ${projectId} 由 Scenario 模块托管，不可在此编辑。`);
        }
        const resolved = resolveMockBindings(
          input.poolBindings,
          input.targetedBindings
        );
        MOCK_PROJECTS[index] = {
          ...target,
          ...resolved,
          source: "control-plane",
          exclusiveInputOwner: null
        };
        return { projectId, ...resolved };
      },
      async remove(projectId: string): Promise<void> {
        const index = MOCK_PROJECTS.findIndex((p) => p.projectId === projectId);
        if (index < 0) return;
        const target = MOCK_PROJECTS[index]!;
        const exclusive =
          target.exclusiveInputOwner !== undefined
            ? target.exclusiveInputOwner
            : projectId === "messages" || projectId === "batch-checks"
              ? projectId
              : null;
        if (target.source === "module" || exclusive !== null) {
          throw new Error(`Project ${projectId} 由 Scenario 模块托管，不可删除。`);
        }
        MOCK_PROJECTS.splice(index, 1);
      }
    };
  }
  const client = axios.create({ baseURL: config.apiBaseUrl, timeout: 8000 });
  return {
    async create(input: CreateProjectInput): Promise<ProjectViewResponse> {
      try {
        const response = await client.post("/v1/projects", input, {
          headers: {
            "X-Request-Id": `project-create-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        });
        return projectViewResponseSchema.parse(response.data);
      } catch (cause) {
        throw mapProjectWriteError(cause, "创建 Project 失败");
      }
    },
    async update(
      projectId: string,
      input: UpdateProjectInput
    ): Promise<ProjectViewResponse> {
      try {
        const response = await client.put(
          `/v1/projects/${encodeURIComponent(projectId)}`,
          input,
          {
            headers: {
              "X-Request-Id": `project-update-${crypto.randomUUID()}`,
              ...sessionAuthHeaders()
            }
          }
        );
        return projectViewResponseSchema.parse(response.data);
      } catch (cause) {
        throw mapProjectWriteError(cause, "更新 Project 绑定失败");
      }
    },
    async remove(projectId: string): Promise<void> {
      try {
        await client.delete(`/v1/projects/${encodeURIComponent(projectId)}`, {
          headers: {
            "X-Request-Id": `project-delete-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        });
      } catch (cause) {
        throw mapProjectWriteError(cause, "删除 Project 失败");
      }
    }
  };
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
