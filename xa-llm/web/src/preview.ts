import { catalogOf, workerId, type Declarations } from "./preview/data";
import { hosts } from "./preview/edit";
import type { observationSource } from "./shared/observations";
import { TaskApiError } from "@/task-caller";
import {
  developmentAccessKey,
  developmentUsers,
  developmentRoles
} from "@/development-users";
import type { AuthenticatedUser } from "@/current-user";
export const previewKeys = {
  admin: "xak_dev_1000",
  viewer: "xak_dev_viewer",
  "llm-admin": "xak_dev_owner",
  agent: "xak_dev_agent",
  member: "xak_dev_alice",
  consumer: "xak_dev_first",
  guide: "xak_dev_guide",
  empty: "xak_dev_empty",
  fleet: "xak_dev_fleet"
};
const temporary = new Map<
  string,
  { userId: string; displayName: string; agent?: boolean }
>();
export const previewAgents = new Map([["east", { name: "华东团队", enabled: true }]]);
let originalAgentKey = true;
async function previewHash(key: string) {
  const bytes = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key));
  return new Uint8Array(bytes).join("-");
}
export async function previewAccount(key: string): Promise<AuthenticatedUser> {
  const operator = developmentUsers.find(
    (u) => u.role === "operator" && developmentAccessKey(u.userId) === key
  );
  if (operator) {
    const role = developmentRoles.find((r) => r.id === operator.role)!;
    return {
      user: { ...operator, projectIds: [...operator.projectIds, "chat"] },
      role: { ...role, permissions: [...role.permissions, "chat.use"] }
    };
  }
  const viewer = key === previewKeys.viewer;
  const created =
    key === previewKeys.agent && originalAgentKey
      ? { userId: "east", displayName: "华东团队", agent: true }
      : temporary.get(await previewHash(key));
  if (created?.agent) {
    const agent = previewAgents.get(created.userId);
    if (!agent?.enabled) throw new TaskApiError(401, "无效的预览密钥");
    return {
      user: {
        userId: created.userId,
        displayName: agent.name,
        role: "llm-agent",
        projectIds: []
      },
      role: {
        id: "llm-agent",
        label: "代理商",
        permissions: ["chat.customers.view"],
        home: "/llm/",
        taskScope: "own",
        projectScope: "assigned"
      }
    };
  }
  const consumer = key === previewKeys.consumer,
    guide = key === previewKeys.guide;
  const admin =
      key === previewKeys.admin ||
      key === previewKeys.empty ||
      key === previewKeys.fleet,
    owner = key === previewKeys["llm-admin"];
  if (
    !consumer &&
    !guide &&
    !admin &&
    !viewer &&
    !owner &&
    key !== previewKeys.member &&
    !created
  )
    throw new TaskApiError(401, "无效的预览密钥");
  const id = viewer ? "viewer" : admin ? "admin" : owner ? "llm-admin" : "llm-member";
  const label = viewer
    ? "资源观察员"
    : admin
      ? "平台管理员"
      : owner
        ? "应用管理员"
        : guide
          ? "多渠道接入"
          : consumer
            ? "新消费者"
            : "团队成员";
  return {
    user: {
      userId:
        created?.userId ??
        (viewer
          ? "viewer"
          : admin
            ? "1000"
            : owner
              ? "owner"
              : guide
                ? "guide"
                : consumer
                  ? "first"
                  : "alice"),
      displayName: created?.displayName ?? label,
      role: id,
      projectIds: admin ? [] : ["chat"]
    },
    role: admin
      ? {
          ...developmentRoles[0],
          permissions: [
            ...developmentRoles[0].permissions,
            "chat.use",
            "chat.members.create"
          ]
        }
      : {
          id,
          label,
          permissions: viewer
            ? ["chat.use", "runtime.view", "console.view"]
            : owner
              ? ["chat.use", "chat.members.create"]
              : ["chat.use"],
          taskScope: "own",
          projectScope: "assigned",
          home: "/llm/"
        }
  };
}
export async function previewCreate(
  userId: string,
  displayName: string,
  agent = false
) {
  if (
    ["1000", "owner", "alice", "viewer", "first", "guide"].includes(userId) ||
    previewAgents.has(userId) ||
    [...temporary.values()].some((u) => u.userId === userId)
  )
    throw new TaskApiError(409, "用户 ID 不可用于开通");
  if (agent) previewAgents.set(userId, { name: displayName, enabled: true });
  return previewIssue(userId, displayName, agent);
}
export async function previewIssue(
  userId: string,
  displayName: string,
  agent: boolean
) {
  if (userId === "east") originalAgentKey = false;
  for (const [hash, u] of temporary) if (u.userId === userId) temporary.delete(hash);
  const accessKey = "xak_preview_" + crypto.randomUUID();
  temporary.set(await previewHash(accessKey), { userId, displayName, agent });
  return { userId, displayName, accessKey };
}

export function previewObservations(
  data: Declarations
): ReturnType<typeof observationSource> {
  const workerGroupId = "chat-workers",
    poolName = "chat-model-target",
    functionName = "worker.chat.model";
  const settings = catalogOf(data, false);
  function sampleWorkers(limit: number) {
    let remaining = limit;
    return data.instances.flatMap((p) => {
      const count = p.disabled ? 0 : Math.min(remaining, p.count);
      remaining -= count;
      const definition = data.channels.find(
        (c) => c.host === p.host && c.id === p.channel
      )?.definitionId;
      const models = JSON.stringify(p.models);
      return Array.from({ length: count }, (_, j) => ({
        workerGroupId,
        endpointManagerId: p.host === hosts[0] ? "system-builtin" : "runtime-websocket",
        workerId: workerId(p, j + 1),
        workerProperties: {
          "llm.hostKey": p.host,
          "llm.providerId": p.id,
          ...(data.strict && definition
            ? { "llm.qualifiedApiProvider": definition }
            : {}),
          ...(p.channel ? { "llm.apiProvider": p.channel } : {}),
          ...(p.usage ? { "llm.usageType": p.usage } : {}),
          "llm.replica": String(j + 1),
          "chat.models": models
        },
        platformProperties: p.cooldownUntil
          ? { "llm.cooldownUntil": p.cooldownUntil }
          : p.quota && j < p.quota.automatic
            ? { "llm.cooldownUntil": Date.now() + p.quota.until - p.quota.now }
            : ({} as Record<string, number>)
      }));
    });
  }
  const workers = sampleWorkers(100);
  const providers = data.instances.filter((p) =>
    workers.some((w) => w.workerId === workerId(p, 1))
  );
  const now = () => new Date().toISOString();
  return {
    configuration: async () => ({
      projectId: "chat",
      workerGroupId,
      poolName,
      eventCode: "turn",
      defaultModel: settings.defaultModel,
      candidateCount: 32,
      providerAffinity: true,
      maxActiveSessions: 64,
      maxRequestBytes: 4194304,
      maxInflightInputBytes: 33554432,
      executionLeaseMillis: 60000,
      models: settings.models.map((modelId) => ({
        modelId,
        modelProvider: settings.modelProviders[modelId],
        aliases: settings.aliases[modelId] ?? [],
        queryFunction: functionName,
        target: { model: [modelId] },
        allowed: true,
        restricted: false,
        codingOnly: !settings.playgroundModels.includes(modelId)
      }))
    }),
    preview: async (_group, _signal, limit = 100) => {
      const sample = limit === 100 ? workers : sampleWorkers(limit);
      return {
        workerGroupId,
        generatedAt: now(),
        sampleLimit: limit,
        sampledCount: sample.length,
        returnedCount: sample.length,
        unreadableCount: 0,
        workers: sample
      };
    },
    network: async (remote) =>
      remote.map(({ workerId, endpointManagerId }) => ({
        workerId,
        endpointManagerId,
        state: "connected" as const,
        readAt: now()
      })),
    scheduling: async () =>
      workers.map(({ workerId }) => ({
        workerId,
        workerGroupId,
        state: "hot-score-overdue" as const,
        readAt: now()
      })),
    bindings: async () => ({
      workerGroupId,
      readAt: now(),
      workerGroup: { workerGroupId, eventCodes: ["turn"], attributes: {} },
      projects: [{ projectId: "chat" }],
      matching: { pools: [poolName], functions: [{ name: functionName, poolName }] },
      targetPools: [
        {
          poolName,
          functionName,
          fixedWindow: null,
          cooldownUntilProperty: "llm.cooldownUntil",
          dimensions: [
            ["model", "chat.models"],
            ["host", "llm.hostKey"],
            ["provider", "llm.providerId"]
          ].map(([name, propertyKey]) => ({
            name,
            propertyKey,
            source: "worker",
            required: true,
            multiValue: name === "model"
          }))
        }
      ],
      fixedWindowPools: [],
      feedbackProjections: []
    }),
    pool: async () => ({
      workerGroupId,
      poolName,
      observedAt: now(),
      processLocal: true,
      poolKind: "target_pool",
      queryFunctions: [functionName],
      fixedWindow: null,
      targetPool: null,
      candidateTtlMillis: 60000,
      bucketsTruncated: false,
      samplesTruncated: false,
      summary: {
        bucketCount: providers.length,
        totalEntries: workers.length,
        readyEntries: workers.length,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 100 - workers.length
      },
      qualification: {
        evaluated: workers.length,
        admittedReady: workers.length,
        admittedDeferred: 0,
        skippedMissingDimension: 0,
        skippedWindowLimit: 0,
        skippedQualityThreshold: 0,
        skippedLongCooldown: 0,
        skippedMalformed: 0,
        capacityRefused: 0
      },
      buckets: providers.map(({ id, host }) => {
        const matches = workers.filter(
          (w) =>
            w.workerProperties["llm.providerId"] === id &&
            w.workerProperties["llm.hostKey"] === host
        );
        return {
          bucketKey: host + "/" + id,
          dimensions: {
            model: matches[0].workerProperties["chat.models"],
            host: matches[0].workerProperties["llm.hostKey"],
            provider: id
          },
          totalEntries: matches.length,
          readyEntries: matches.length,
          deferredEntries: 0,
          expiredPendingEntries: 0
        };
      }),
      samples: workers.map((w) => ({
        bucketKey:
          w.workerProperties["llm.hostKey"] +
          "/" +
          w.workerProperties["llm.providerId"],
        workerId: w.workerId,
        admittedAt: now(),
        ready: true,
        expiredPending: false,
        availableAt: null,
        ttlRemainingMillis: 50000
      }))
    })
  };
}
