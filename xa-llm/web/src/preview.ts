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
const coding = "claude-haiku-5-5";

export function previewChat() {
  return {
    ...createChatMock().source,
    catalog: async () => ({
      models,
      aliases,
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
      endpointManagerId: "local",
      workerId: "preview-" + i + "-" + j,
      workerProperties: {
        "llm.hostKey": i === 1 || i === 2 ? "gcp-reference" : "llm-lab",
        "llm.providerId": id,
        "llm.replica": String(j + 1),
        "chat.models": JSON.stringify([models[i]])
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
    network: async () =>
      workers.map(({ workerId, endpointManagerId }) => ({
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
      buckets: providers.map((id, i) => {
        const matches = workers.filter(
          (w) => w.workerProperties["llm.providerId"] === id
        );
        return {
          bucketKey: id,
          dimensions: {
            model: JSON.stringify([models[i]]),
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
