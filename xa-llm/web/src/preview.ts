// Used only by the local llm-preview Vite mode. No network or stored provider data.
import { createChatMock } from "./chat/mock";
import type { observationSource } from "./shared/observations";

const models = [
  "deepseek-flash",
  "qwen3-0.6b",
  "qwen3-1.7b",
  "claude-haiku-5-5",
  "google/models/gemini-3.1-flash-lite",
  "copilot/claude-haiku-4.5"
];
const aliases = { "deepseek-flash": ["claude-sonnet-5"] };
const modelProviders: Record<string, string> = {
  "deepseek-flash": "DeepSeek",
  "qwen3-0.6b": "Qwen",
  "qwen3-1.7b": "Qwen",
  "claude-haiku-5-5": "Anthropic",
  "google/models/gemini-3.1-flash-lite": "Google"
};
const coding = "claude-haiku-5-5";

import { TaskApiError } from "@/task-caller";
import { developmentRoles } from "@/development-users";
import type { AuthenticatedUser } from "@/current-user";
export const previewKeys = {
  admin: "xak_dev_1000",
  "llm-admin": "xak_dev_owner",
  member: "xak_dev_alice",
  consumer: "xak_dev_alice"
};
const temporary = new Map<string, { userId: string; displayName: string }>();
async function previewHash(key: string) {
  const bytes = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key));
  return new Uint8Array(bytes).join("-");
}
export async function previewAccount(key: string): Promise<AuthenticatedUser> {
  const created = temporary.get(await previewHash(key));
  const admin = key === previewKeys.admin,
    owner = key === previewKeys["llm-admin"];
  if (!admin && !owner && key !== previewKeys.member && !created)
    throw new TaskApiError(401, "无效的预览密钥");
  const id = admin ? "admin" : owner ? "llm-admin" : "llm-member";
  const label = admin ? "平台管理员" : owner ? "应用管理员" : "团队成员";
  return {
    user: {
      userId: created?.userId ?? (admin ? "1000" : owner ? "owner" : "alice"),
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
          permissions: owner ? ["chat.use", "chat.members.create"] : ["chat.use"],
          taskScope: "own",
          projectScope: "assigned",
          home: "/llm/"
        }
  };
}
export async function previewCreate(userId: string, displayName: string) {
  if (
    ["1000", "owner", "alice"].includes(userId) ||
    [...temporary.values()].some((u) => u.userId === userId)
  )
    throw new TaskApiError(409, "用户 ID 不可用于开通");
  const accessKey = "xak_preview_" + crypto.randomUUID();
  temporary.set(await previewHash(accessKey), { userId, displayName });
  return { userId, displayName, accessKey };
}
export function previewChat(canCreateMembers = false) {
  return {
    ...createChatMock().source,
    catalog: async () => ({
      canCreateMembers,
      ...(canCreateMembers ? { memberModels: [], memberCodingOnlyModels: [] } : {}),
      models,
      aliases,
      modelProviders,
      defaultModel: models[0],
      playgroundModels: models.filter((id) => id !== coding)
    })
  };
}

export function previewObservations(): ReturnType<typeof observationSource> {
  const workerGroupId = "chat-workers",
    poolName = "chat-model-target",
    functionName = "worker.chat.model";
  const providers = [
    "deepseek-direct",
    "provider-a",
    "provider-b",
    "opencode-go",
    "google-free",
    "github-copilot"
  ];
  const workers = providers.flatMap((id, i) =>
    Array.from({ length: [6, 2, 1, 1, 1, 1][i] }, (_, j) => ({
      workerGroupId,
      endpointManagerId: i === 0 || i === 4 ? "system-builtin" : "runtime-websocket",
      workerId: "preview-" + i + "-" + j,
      workerProperties: {
        "llm.hostKey":
          i === 0 || i === 4
            ? "runtime-main"
            : i === 1 || i === 2
              ? "gcp-reference"
              : "llm-lab",
        "llm.providerId": id,
        ...(i === 5
          ? {}
          : {
              "llm.apiProvider": [
                "direct",
                "local-qwen",
                "local-qwen",
                "aggregator",
                "gateway"
              ][i],
              "llm.usageType": [
                "pay-as-you-go",
                "self-hosted",
                "self-hosted",
                "subscription",
                "subscription"
              ][i]
            }),
        "llm.replica": String(j + 1),
        "chat.models": JSON.stringify(i === 3 ? [models[i], models[0]] : [models[i]])
      },
      platformProperties: {}
    }))
  );
  const now = () => new Date().toISOString();
  return {
    configuration: async () => ({
      projectId: "chat",
      workerGroupId,
      poolName,
      eventCode: "turn",
      defaultModel: models[0],
      candidateCount: 32,
      providerAffinity: true,
      maxActiveSessions: 64,
      maxRequestBytes: 262144,
      maxInflightInputBytes: 16777216,
      executionLeaseMillis: 60000,
      models: models.map((modelId) => ({
        modelId,
        modelProvider: modelProviders[modelId],
        aliases: modelId === models[0] ? aliases["deepseek-flash"] : [],
        queryFunction: functionName,
        target: { model: [modelId] },
        allowed: true,
        restricted: modelId === coding,
        codingOnly: modelId === coding
      }))
    }),
    preview: async () => ({
      workerGroupId,
      generatedAt: now(),
      sampleLimit: 100,
      sampledCount: workers.length,
      returnedCount: workers.length,
      unreadableCount: 0,
      workers
    }),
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
        state: ["preview-0-4", "preview-0-5", "preview-4-0"].includes(workerId)
          ? ("paused" as const)
          : ("hot-score-overdue" as const),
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
          cooldownUntilProperty: null,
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
      buckets: providers.map((id) => {
        const matches = workers.filter(
          (w) => w.workerProperties["llm.providerId"] === id
        );
        return {
          bucketKey: id,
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
        bucketKey: w.workerProperties["llm.providerId"],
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
