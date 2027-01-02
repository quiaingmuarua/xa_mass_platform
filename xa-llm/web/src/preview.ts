import { textDimensions } from "./shared/protocols";
import { catalogOf, workerId, type Declarations } from "./preview/data";
import { hosts } from "./preview/edit";
import type { observationSource } from "./shared/observations";
import { demoDirectory } from "@/demo-directory";
import { developmentAccessKey } from "@/development-users";

export const previewKeys = {
  admin: developmentAccessKey("1000"),
  member: developmentAccessKey("alice"),
  agent: developmentAccessKey("east"),
  supplier: developmentAccessKey("host1"),
  viewer: developmentAccessKey("viewer"),
  issuer: developmentAccessKey("owner"),
  consumer: developmentAccessKey("first"),
  guide: developmentAccessKey("guide"),
  empty: developmentAccessKey("empty"),
  fleet: developmentAccessKey("fleet")
};
export function previewAccount(key: string) {
  return demoDirectory().authenticate(
    key === previewKeys.empty || key === previewKeys.fleet ? previewKeys.admin : key
  );
}
export function previewAgents() {
  const { users, roles } = demoDirectory().snapshot();
  return new Map(
    users
      .filter(
        (u) =>
          u.projectIds.includes("chat") &&
          roles
            .find((r) => r.id === u.role)
            ?.permissions.includes("chat.customers.view")
      )
      .map((u) => [
        u.userId,
        {
          name: u.displayName,
          enabled: !!u.enabled,
          canEnroll: roles
            .find((r) => r.id === u.role)!
            .permissions.includes("customers.create")
        }
      ])
  );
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
      const native: Record<string, string[]> =
        p.modelsByProtocol ??
        (data.directory.apiProviders[p.channel]?.protocol === "seedance"
          ? {}
          : { anthropic_messages: p.models });
      const scope: Record<string, string> = {};
      for (const { property, protocol } of textDimensions) {
        const ids = native[protocol];
        if (ids) scope[property] = JSON.stringify(ids);
      }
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
          ...scope,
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
        restricted: false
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
            ["provider", "llm.providerId"],
            ...(data.strict ? [["apiProvider", "llm.qualifiedApiProvider"]] : []),
            ...textDimensions.map((d) => [d.dimension, d.property])
          ].map(([name, propertyKey]) => ({
            name,
            propertyKey,
            source: "worker",
            required: !textDimensions.some((d) => d.dimension === name),
            multiValue:
              name === "model" || textDimensions.some((d) => d.dimension === name)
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
        const declared: Record<string, string> = matches[0].workerProperties;
        const dimensions: Record<string, string> = {};
        for (const { property, dimension } of textDimensions)
          if (declared[property]) dimensions[dimension] = declared[property];
        if (declared["llm.qualifiedApiProvider"])
          dimensions.apiProvider = declared["llm.qualifiedApiProvider"];
        return {
          bucketKey: host + "/" + id,
          dimensions: {
            ...dimensions,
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
