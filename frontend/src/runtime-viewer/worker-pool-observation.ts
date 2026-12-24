import { sessionAuthHeaders } from "@/access-session";
import axios from "axios";
import { z } from "zod";
import { listMockControlPlanePools, type PoolInstanceView } from "./pool-directory";
import type { RuntimeViewerConfig } from "./types";

const nonEmpty = z.string().min(1);
const isoDateTime = z.string().datetime({ offset: true });

export const candidateBudgetSchema = z.strictObject({
  resident: z.number().int().min(0),
  peakResident: z.number().int().min(0),
  processCapacity: z.number().int().positive(),
  perEligibilityCapacity: z.number().int().positive(),
  activeEligibilities: z.number().int().min(0),
  maxEligibilities: z.number().int().positive(),
  admitted: z.number().int().min(0),
  consumed: z.number().int().min(0),
  expiredUnused: z.number().int().min(0),
  capacityLimited: z.number().int().min(0),
  replacedDeferred: z.number().int().min(0)
});

export const workerPoolStockSchema = z.strictObject({
  bucketCount: z.number().int().min(0),
  totalEntries: z.number().int().min(0),
  readyEntries: z.number().int().min(0),
  deferredEntries: z.number().int().min(0),
  expiredPendingEntries: z.number().int().min(0),
  remainingCapacity: z.number().int().min(0)
});

export const poolQualificationSchema = z.strictObject({
  evaluated: z.number().int().min(0),
  admittedReady: z.number().int().min(0),
  admittedDeferred: z.number().int().min(0),
  skippedMissingDimension: z.number().int().min(0),
  skippedWindowLimit: z.number().int().min(0),
  skippedQualityThreshold: z.number().int().min(0),
  skippedLongCooldown: z.number().int().min(0),
  skippedMalformed: z.number().int().min(0),
  capacityRefused: z.number().int().min(0)
});

export const targetPoolDimensionSchema = z.strictObject({
  name: nonEmpty,
  source: z.enum(["worker", "platform"]),
  propertyKey: nonEmpty,
  required: z.boolean(),
  multiValue: z.boolean().optional()
});

export const targetPoolWindowSchema = z.strictObject({
  timestampProperty: nonEmpty,
  countProperty: nonEmpty,
  windowMillis: z.number().int().positive(),
  maxCount: z.number().int().positive()
});

export const qualityThresholdSchema = z.strictObject({
  scoreProperty: nonEmpty,
  minScore: z.number(),
  maxScore: z.number().nullable().optional()
});

export const targetPoolMetaSchema = z.strictObject({
  dimensions: z.array(targetPoolDimensionSchema),
  fixedWindow: targetPoolWindowSchema.nullable(),
  cooldownUntilProperty: nonEmpty.nullable(),
  quality: qualityThresholdSchema.nullable().optional()
});

export const workerPoolFixedWindowSchema = z.strictObject({
  poolName: nonEmpty,
  functionName: nonEmpty,
  timestampProperty: nonEmpty,
  countProperty: nonEmpty,
  windowMillis: z.number().int().positive(),
  maxCount: z.number().int().positive(),
  feedback: z.strictObject({
    observationEventName: z.literal("worker.assigned"),
    messageEvents: z.array(nonEmpty)
  })
});

export const poolKindSchema = z.enum([
  "builtin",
  "fixed_window",
  "target_pool",
  "quality",
  "qualified_country"
]);

export const workerPoolSummaryEntrySchema = z.strictObject({
  workerGroupId: nonEmpty,
  poolName: nonEmpty,
  poolKind: poolKindSchema,
  queryFunctions: z.array(nonEmpty),
  fixedWindow: workerPoolFixedWindowSchema.nullable(),
  targetPool: targetPoolMetaSchema.nullable(),
  quality: qualityThresholdSchema.nullable().optional(),
  stock: workerPoolStockSchema,
  qualification: poolQualificationSchema,
  refillSource: z.enum(["default", "managed", "incompatible"]).nullish()
});

export const workerPoolSummaryResponseSchema = z.strictObject({
  observedAt: isoDateTime,
  processLocal: z.boolean(),
  candidateTtlMillis: z.number().int().positive(),
  budget: candidateBudgetSchema,
  pools: z.array(workerPoolSummaryEntrySchema)
});

export const workerPoolBucketSummarySchema = z.strictObject({
  bucketKey: nonEmpty,
  dimensions: z.record(z.string(), z.string()),
  totalEntries: z.number().int().min(0),
  readyEntries: z.number().int().min(0),
  deferredEntries: z.number().int().min(0),
  expiredPendingEntries: z.number().int().min(0)
});

export const workerPoolSampledWorkerSchema = z.strictObject({
  workerId: nonEmpty,
  bucketKey: nonEmpty,
  admittedAt: isoDateTime,
  ttlRemainingMillis: z.number().int().min(0),
  ready: z.boolean(),
  availableAt: isoDateTime.nullable(),
  expiredPending: z.boolean()
});

export const workerPoolObserveResponseSchema = z.strictObject({
  workerGroupId: nonEmpty,
  poolName: nonEmpty,
  poolKind: poolKindSchema,
  queryFunctions: z.array(nonEmpty),
  fixedWindow: workerPoolFixedWindowSchema.nullable(),
  targetPool: targetPoolMetaSchema.nullable(),
  quality: qualityThresholdSchema.nullable().optional(),
  observedAt: isoDateTime,
  processLocal: z.boolean(),
  candidateTtlMillis: z.number().int().positive(),
  summary: workerPoolStockSchema,
  qualification: poolQualificationSchema,
  buckets: z.array(workerPoolBucketSummarySchema),
  bucketsTruncated: z.boolean(),
  samples: z.array(workerPoolSampledWorkerSchema),
  samplesTruncated: z.boolean()
});

export type CandidateBudgetView = z.infer<typeof candidateBudgetSchema>;
export type WorkerPoolStockView = z.infer<typeof workerPoolStockSchema>;
export type PoolQualificationView = z.infer<typeof poolQualificationSchema>;
export type QualityThresholdView = z.infer<typeof qualityThresholdSchema>;
export type TargetPoolMetaView = z.infer<typeof targetPoolMetaSchema>;
export type WorkerPoolFixedWindow = z.infer<typeof workerPoolFixedWindowSchema>;
export type WorkerPoolSummaryEntry = z.infer<typeof workerPoolSummaryEntrySchema>;
export type WorkerPoolSummaryResponse = z.infer<typeof workerPoolSummaryResponseSchema>;
export type WorkerPoolBucketSummary = z.infer<typeof workerPoolBucketSummarySchema>;
export type WorkerPoolSampledWorker = z.infer<typeof workerPoolSampledWorkerSchema>;
export type WorkerPoolObserveResponse = z.infer<typeof workerPoolObserveResponseSchema>;

export interface WorkerPoolObserveQuery {
  workerGroupId: string;
  poolName: string;
  bucketLimit?: number;
  sampleLimit?: number;
  bucketKey?: string;
}

export interface WorkerPoolObservationSource {
  loadSummary(signal?: AbortSignal): Promise<WorkerPoolSummaryResponse>;
  observePool(
    query: WorkerPoolObserveQuery,
    signal?: AbortSignal
  ): Promise<WorkerPoolObserveResponse>;
}

interface MockPoolFixture {
  entry: WorkerPoolSummaryEntry;
  buckets: WorkerPoolBucketSummary[];
  samples: Array<{
    workerId: string;
    bucketKey: string;
    ageMillis: number;
    ready: boolean;
    deferMillis?: number;
    expiredPending: boolean;
  }>;
}

const ZERO_QUALIFICATION: PoolQualificationView = {
  evaluated: 0,
  admittedReady: 0,
  admittedDeferred: 0,
  skippedMissingDimension: 0,
  skippedWindowLimit: 0,
  skippedQualityThreshold: 0,
  skippedLongCooldown: 0,
  skippedMalformed: 0,
  capacityRefused: 0
};

const MOCK_FIXTURES: MockPoolFixture[] = [
  {
    entry: {
      workerGroupId: "chat-workers",
      poolName: "chat-model-target",
      poolKind: "target_pool",
      refillSource: "managed",
      queryFunctions: ["chat.model"],
      fixedWindow: null,
      targetPool: {
        dimensions: [
          {
            name: "model",
            source: "worker",
            propertyKey: "chat.models",
            required: true,
            multiValue: true
          },
          {
            name: "apiProvider",
            source: "worker",
            propertyKey: "llm.qualifiedApiProvider",
            required: true
          },
          {
            name: "host",
            source: "worker",
            propertyKey: "llm.hostKey",
            required: false
          },
          {
            name: "provider",
            source: "worker",
            propertyKey: "llm.providerId",
            required: false
          }
        ],
        fixedWindow: null,
        cooldownUntilProperty: null
      },
      stock: {
        bucketCount: 5,
        totalEntries: 312,
        readyEntries: 312,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 688
      },
      qualification: { ...ZERO_QUALIFICATION, evaluated: 312, admittedReady: 312 }
    },
    buckets: [
      ["deepseek", "flash,pro", 261],
      ["opencode", "glm-5.3,kimi", 2],
      ["opencode", "kimi", 28],
      ["magpie", "haiku", 20],
      ["local", "qwen3-0.6b", 1]
    ].map(([channel, models, n], index) => ({
      bucketKey: "demo-" + index,
      dimensions: {
        apiProvider: String(channel),
        model: JSON.stringify(String(models).split(","))
      },
      totalEntries: Number(n),
      readyEntries: Number(n),
      deferredEntries: 0,
      expiredPendingEntries: 0
    })),
    samples: []
  },
  {
    entry: {
      workerGroupId: "app-a-sim",
      poolName: "batch-check-target",
      poolKind: "target_pool",
      queryFunctions: ["worker.batch-check.target"],
      fixedWindow: null,
      targetPool: {
        dimensions: [
          { name: "country", source: "worker", propertyKey: "country", required: true },
          { name: "device", source: "worker", propertyKey: "device", required: true }
        ],
        fixedWindow: {
          timestampProperty: "lastAssignedAt",
          countProperty: "windowAssignmentCount",
          windowMillis: 60_000,
          maxCount: 10
        },
        cooldownUntilProperty: "batchCheckCooldownUntil"
      },
      stock: {
        bucketCount: 2,
        totalEntries: 8,
        readyEntries: 6,
        deferredEntries: 2,
        expiredPendingEntries: 0,
        remainingCapacity: 992
      },
      qualification: {
        evaluated: 42,
        admittedReady: 28,
        admittedDeferred: 5,
        skippedMissingDimension: 2,
        skippedWindowLimit: 4,
        skippedQualityThreshold: 0,
        skippedLongCooldown: 3,
        skippedMalformed: 0,
        capacityRefused: 0
      }
    },
    buckets: [
      {
        bucketKey: '["US","android"]',
        dimensions: { country: "US", device: "android" },
        totalEntries: 5,
        readyEntries: 4,
        deferredEntries: 1,
        expiredPendingEntries: 0
      },
      {
        bucketKey: '["GB","ios"]',
        dimensions: { country: "GB", device: "ios" },
        totalEntries: 3,
        readyEntries: 2,
        deferredEntries: 1,
        expiredPendingEntries: 0
      }
    ],
    samples: [
      ...Array.from({ length: 4 }, (_, idx) => ({
        workerId: `app-sim-us-${String(idx + 1).padStart(2, "0")}`,
        bucketKey: '["US","android"]',
        ageMillis: 3_000 + idx * 1_200,
        ready: true,
        expiredPending: false
      })),
      ...Array.from({ length: 2 }, (_, idx) => ({
        workerId: `app-sim-gb-${String(idx + 1).padStart(2, "0")}`,
        bucketKey: '["GB","ios"]',
        ageMillis: 5_000 + idx * 1_500,
        ready: true,
        expiredPending: false
      })),
      {
        workerId: "app-sim-us-cool-01",
        bucketKey: '["US","android"]',
        ageMillis: 8_000,
        ready: false,
        deferMillis: 24_000,
        expiredPending: false
      },
      {
        workerId: "app-sim-gb-cool-01",
        bucketKey: '["GB","ios"]',
        ageMillis: 10_000,
        ready: false,
        deferMillis: 19_000,
        expiredPending: false
      }
    ]
  },
  {
    entry: {
      workerGroupId: "scenario-phone-number-workers",
      poolName: "phone-window-demo",
      poolKind: "fixed_window",
      queryFunctions: ["worker.phone-window-demo"],
      fixedWindow: {
        poolName: "phone-window-demo",
        functionName: "worker.phone-window-demo",
        timestampProperty: "demoAssignedAt",
        countProperty: "demoAssignmentCount",
        windowMillis: 60_000,
        maxCount: 10,
        feedback: {
          observationEventName: "worker.assigned",
          messageEvents: ["extension.worker.phonenumber.original-carrier"]
        }
      },
      targetPool: null,
      stock: {
        bucketCount: 2,
        totalEntries: 24,
        readyEntries: 19,
        deferredEntries: 4,
        expiredPendingEntries: 1,
        remainingCapacity: 976
      },
      qualification: { ...ZERO_QUALIFICATION }
    },
    buckets: [
      {
        bucketKey: "default",
        dimensions: {},
        totalEntries: 16,
        readyEntries: 14,
        deferredEntries: 1,
        expiredPendingEntries: 1
      },
      {
        bucketKey: "priority-us",
        dimensions: {},
        totalEntries: 8,
        readyEntries: 5,
        deferredEntries: 3,
        expiredPendingEntries: 0
      }
    ],
    samples: [
      ...Array.from({ length: 14 }, (_, idx) => ({
        workerId: `sim-phone-${String(idx + 1).padStart(3, "0")}`,
        bucketKey: "default",
        ageMillis: 4_000 + idx * 1_500,
        ready: true,
        expiredPending: false
      })),
      ...Array.from({ length: 5 }, (_, idx) => ({
        workerId: `sim-phone-us-${String(idx + 1).padStart(2, "0")}`,
        bucketKey: "priority-us",
        ageMillis: 7_500 + idx * 2_000,
        ready: true,
        expiredPending: false
      })),
      {
        workerId: "sim-phone-cool-01",
        bucketKey: "default",
        ageMillis: 12_000,
        ready: false,
        deferMillis: 18_000,
        expiredPending: false
      },
      ...Array.from({ length: 3 }, (_, idx) => ({
        workerId: `sim-phone-us-cool-${idx + 1}`,
        bucketKey: "priority-us",
        ageMillis: 16_000 + idx * 1_000,
        ready: false,
        deferMillis: 12_000 + idx * 4_000,
        expiredPending: false
      })),
      {
        workerId: "sim-phone-stale-99",
        bucketKey: "default",
        ageMillis: 64_000,
        ready: false,
        expiredPending: true
      }
    ]
  },
  {
    entry: {
      workerGroupId: "android-demo-workers",
      poolName: "device-window",
      poolKind: "fixed_window",
      queryFunctions: ["worker.device.available"],
      fixedWindow: {
        poolName: "device-window",
        functionName: "worker.device.available",
        timestampProperty: "deviceAssignedAt",
        countProperty: "deviceAssignmentCount",
        windowMillis: 60_000,
        maxCount: 10,
        feedback: {
          observationEventName: "worker.assigned",
          messageEvents: ["extension.worker.android.string.digest"]
        }
      },
      targetPool: null,
      stock: {
        bucketCount: 1,
        totalEntries: 6,
        readyEntries: 6,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 994
      },
      qualification: { ...ZERO_QUALIFICATION }
    },
    buckets: [
      {
        bucketKey: "default",
        dimensions: {},
        totalEntries: 6,
        readyEntries: 6,
        deferredEntries: 0,
        expiredPendingEntries: 0
      }
    ],
    samples: Array.from({ length: 6 }, (_, idx) => ({
      workerId: `android-demo-${String(idx + 1).padStart(2, "0")}`,
      bucketKey: "default",
      ageMillis: 3_000 + idx * 3_500,
      ready: true,
      expiredPending: false
    }))
  },
  {
    entry: {
      workerGroupId: "scenario-phone-number-workers",
      poolName: "any",
      poolKind: "builtin",
      queryFunctions: ["worker.any"],
      fixedWindow: null,
      targetPool: null,
      stock: {
        bucketCount: 0,
        totalEntries: 0,
        readyEntries: 0,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 1000
      },
      qualification: { ...ZERO_QUALIFICATION }
    },
    buckets: [],
    samples: []
  }
];

function mockPoolKindFor(type: string): WorkerPoolSummaryEntry["poolKind"] {
  switch (type) {
    case "WINDOW":
      return "fixed_window";
    case "TARGET":
      return "target_pool";
    case "QUALITY":
      return "quality";
    default:
      return "builtin";
  }
}

function buildMockDynamicEntry(
  pool: PoolInstanceView,
  workerGroupId: string
): WorkerPoolSummaryEntry {
  const kind = mockPoolKindFor(pool.type);
  const spec = pool.spec as Record<string, unknown>;
  let fixedWindow: WorkerPoolFixedWindow | null = null;
  let targetPool: TargetPoolMetaView | null = null;
  if (pool.type === "WINDOW") {
    if (
      typeof spec.timestampProperty === "string" &&
      typeof spec.countProperty === "string" &&
      typeof spec.windowMillis === "number" &&
      typeof spec.maxCount === "number"
    ) {
      fixedWindow = {
        poolName: pool.poolName,
        functionName: pool.functionName,
        timestampProperty: spec.timestampProperty,
        countProperty: spec.countProperty,
        windowMillis: spec.windowMillis,
        maxCount: spec.maxCount,
        feedback: {
          observationEventName: "worker.assigned",
          messageEvents: []
        }
      };
    }
  } else if (pool.type === "TARGET") {
    const rawDims = Array.isArray(spec.dimensions) ? spec.dimensions : [];
    const dimensions = rawDims
      .filter((d): d is Record<string, unknown> => Boolean(d && typeof d === "object"))
      .map((d) => ({
        name: String(d.name ?? ""),
        source: d.source === "platform" ? ("platform" as const) : ("worker" as const),
        propertyKey: String(d.propertyKey ?? ""),
        required: Boolean(d.required),
        multiValue: d.multiValue === true
      }));
    const rawFw =
      spec.fixedWindow && typeof spec.fixedWindow === "object"
        ? (spec.fixedWindow as Record<string, unknown>)
        : null;
    const rawQuality = spec.quality as Record<string, unknown> | undefined;
    const targetQuality: QualityThresholdView | null =
      rawQuality &&
      typeof rawQuality.scoreProperty === "string" &&
      typeof rawQuality.minScore === "number"
        ? {
            scoreProperty: rawQuality.scoreProperty,
            minScore: rawQuality.minScore,
            maxScore:
              typeof rawQuality.maxScore === "number" ? rawQuality.maxScore : null
          }
        : null;
    targetPool = {
      dimensions,
      fixedWindow:
        rawFw &&
        typeof rawFw.timestampProperty === "string" &&
        typeof rawFw.countProperty === "string" &&
        typeof rawFw.windowMillis === "number" &&
        typeof rawFw.maxCount === "number"
          ? {
              timestampProperty: rawFw.timestampProperty,
              countProperty: rawFw.countProperty,
              windowMillis: rawFw.windowMillis,
              maxCount: rawFw.maxCount
            }
          : null,
      cooldownUntilProperty:
        typeof spec.cooldownUntilProperty === "string"
          ? spec.cooldownUntilProperty
          : null,
      quality: targetQuality
    };
  }
  const quality: QualityThresholdView | null =
    pool.type === "QUALITY" &&
    typeof spec.scoreProperty === "string" &&
    typeof spec.minScore === "number"
      ? {
          scoreProperty: spec.scoreProperty,
          minScore: spec.minScore,
          maxScore: typeof spec.maxScore === "number" ? spec.maxScore : null
        }
      : null;
  return {
    workerGroupId,
    poolName: pool.poolName,
    poolKind: kind,
    queryFunctions: pool.functionName ? [pool.functionName] : [],
    fixedWindow,
    targetPool,
    quality,
    stock: {
      bucketCount: 0,
      totalEntries: 0,
      readyEntries: 0,
      deferredEntries: 0,
      expiredPendingEntries: 0,
      remainingCapacity: 1000
    },
    qualification: structuredClone(ZERO_QUALIFICATION)
  };
}

function buildMockSummary(): WorkerPoolSummaryResponse {
  const entries = MOCK_FIXTURES.map((item) => structuredClone(item.entry));
  const seen = new Set(entries.map((e) => `${e.workerGroupId}::${e.poolName}`));
  for (const dynPool of listMockControlPlanePools()) {
    for (const groupId of dynPool.workerGroupIds) {
      const key = `${groupId}::${dynPool.poolName}`;
      if (!seen.has(key)) {
        seen.add(key);
        entries.push(buildMockDynamicEntry(dynPool, groupId));
      }
    }
  }
  return workerPoolSummaryResponseSchema.parse({
    observedAt: new Date().toISOString(),
    processLocal: true,
    candidateTtlMillis: 60_000,
    budget: {
      resident: 350,
      peakResident: 350,
      processCapacity: 10_000,
      perEligibilityCapacity: 1_000,
      activeEligibilities: 4,
      maxEligibilities: 100,
      admitted: 1774,
      consumed: 1401,
      expiredUnused: 23,
      capacityLimited: 0,
      replacedDeferred: 3
    },
    pools: entries
  });
}

function buildMockObservation(
  query: WorkerPoolObserveQuery
): WorkerPoolObserveResponse {
  const fixture = MOCK_FIXTURES.find(
    (item) =>
      item.entry.workerGroupId === query.workerGroupId &&
      item.entry.poolName === query.poolName
  );
  if (!fixture) {
    const dynPool = listMockControlPlanePools().find(
      (p) =>
        p.poolName === query.poolName && p.workerGroupIds.includes(query.workerGroupId)
    );
    if (dynPool) {
      const entry = buildMockDynamicEntry(dynPool, query.workerGroupId);
      return workerPoolObserveResponseSchema.parse({
        workerGroupId: entry.workerGroupId,
        poolName: entry.poolName,
        poolKind: entry.poolKind,
        queryFunctions: [...entry.queryFunctions],
        fixedWindow: entry.fixedWindow,
        targetPool: entry.targetPool,
        quality: entry.quality ?? null,
        observedAt: new Date().toISOString(),
        processLocal: true,
        candidateTtlMillis: 60_000,
        summary: structuredClone(entry.stock),
        qualification: structuredClone(entry.qualification),
        buckets: [],
        bucketsTruncated: false,
        samples: [],
        samplesTruncated: false
      });
    }
    throw new Error(
      `Pool ${query.poolName} is not enabled for WorkerGroup ${query.workerGroupId}`
    );
  }
  const now = Date.now();
  const bucketLimit = Math.min(50, Math.max(1, query.bucketLimit ?? 20));
  const sampleLimit = Math.min(50, Math.max(1, query.sampleLimit ?? 20));
  const filterKey = query.bucketKey?.trim() ? query.bucketKey.trim() : undefined;
  const buckets = fixture.buckets.slice(0, bucketLimit);
  const matchingSamples = filterKey
    ? fixture.samples.filter((s) => s.bucketKey === filterKey)
    : fixture.samples;
  const sliced = matchingSamples.slice(0, sampleLimit).map((s) => ({
    workerId: s.workerId,
    bucketKey: s.bucketKey,
    admittedAt: new Date(now - s.ageMillis).toISOString(),
    ttlRemainingMillis: s.expiredPending ? 0 : Math.max(0, 60_000 - s.ageMillis),
    ready: s.ready,
    availableAt: s.deferMillis ? new Date(now + s.deferMillis).toISOString() : null,
    expiredPending: s.expiredPending
  }));
  return workerPoolObserveResponseSchema.parse({
    workerGroupId: fixture.entry.workerGroupId,
    poolName: fixture.entry.poolName,
    poolKind: fixture.entry.poolKind,
    queryFunctions: [...fixture.entry.queryFunctions],
    fixedWindow: fixture.entry.fixedWindow
      ? structuredClone(fixture.entry.fixedWindow)
      : null,
    targetPool: fixture.entry.targetPool
      ? structuredClone(fixture.entry.targetPool)
      : null,
    quality: fixture.entry.quality ? structuredClone(fixture.entry.quality) : null,
    observedAt: new Date(now).toISOString(),
    processLocal: true,
    candidateTtlMillis: 60_000,
    summary: structuredClone(fixture.entry.stock),
    qualification: structuredClone(fixture.entry.qualification),
    buckets: structuredClone(buckets),
    bucketsTruncated: fixture.buckets.length > buckets.length,
    samples: sliced,
    samplesTruncated: matchingSamples.length > sliced.length
  });
}

export function createWorkerPoolObservationSource(
  config: RuntimeViewerConfig
): WorkerPoolObservationSource {
  if (config.mode === "mock") {
    return {
      async loadSummary() {
        return buildMockSummary();
      },
      async observePool(query) {
        return buildMockObservation(query);
      }
    };
  }
  const client = axios.create({ baseURL: config.apiBaseUrl, timeout: 5000 });
  return {
    async loadSummary(signal?: AbortSignal) {
      const response = await client.get("/v1/runtime-view/worker-pools/summary", {
        signal,
        headers: {
          "X-Request-Id": `worker-pools-summary-${crypto.randomUUID()}`,
          ...sessionAuthHeaders()
        }
      });
      return workerPoolSummaryResponseSchema.parse(response.data);
    },
    async observePool(query: WorkerPoolObserveQuery, signal?: AbortSignal) {
      const response = await client.post(
        `/v1/runtime-view/worker-groups/${encodeURIComponent(query.workerGroupId)}/pools:observe`,
        {
          poolName: query.poolName,
          ...(query.bucketLimit !== undefined
            ? { bucketLimit: query.bucketLimit }
            : {}),
          ...(query.sampleLimit !== undefined
            ? { sampleLimit: query.sampleLimit }
            : {}),
          ...(query.bucketKey?.trim() ? { bucketKey: query.bucketKey.trim() } : {})
        },
        {
          signal,
          headers: {
            "X-Request-Id": `worker-pools-observe-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        }
      );
      return workerPoolObserveResponseSchema.parse(response.data);
    }
  };
}
