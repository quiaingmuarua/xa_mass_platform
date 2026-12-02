import { sessionAuthHeaders } from "@/access-session";
import axios from "axios";
import { z } from "zod";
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

export const workerPoolFixedWindowSchema = z.strictObject({
  poolName: nonEmpty,
  functionName: nonEmpty,
  timestampProperty: nonEmpty,
  countProperty: nonEmpty,
  windowMillis: z.number().int().positive(),
  maxCount: z.number().int().positive(),
  feedback: z.strictObject({
    observationEventName: z.literal("worker.assigned"),
    messageEvents: z.array(nonEmpty).min(1)
  })
});

export const workerPoolSummaryEntrySchema = z.strictObject({
  workerGroupId: nonEmpty,
  poolName: nonEmpty,
  poolKind: z.enum([
    "builtin",
    "fixed_window",
    "qualified_country",
    "partitioned_lease"
  ]),
  queryFunctions: z.array(nonEmpty),
  fixedWindow: workerPoolFixedWindowSchema.nullable(),
  stock: workerPoolStockSchema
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
  poolKind: z.enum([
    "builtin",
    "fixed_window",
    "qualified_country",
    "partitioned_lease"
  ]),
  queryFunctions: z.array(nonEmpty),
  fixedWindow: workerPoolFixedWindowSchema.nullable(),
  observedAt: isoDateTime,
  processLocal: z.boolean(),
  candidateTtlMillis: z.number().int().positive(),
  summary: workerPoolStockSchema,
  buckets: z.array(workerPoolBucketSummarySchema),
  bucketsTruncated: z.boolean(),
  samples: z.array(workerPoolSampledWorkerSchema),
  samplesTruncated: z.boolean()
});

export type CandidateBudgetView = z.infer<typeof candidateBudgetSchema>;
export type WorkerPoolStockView = z.infer<typeof workerPoolStockSchema>;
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

const MOCK_FIXTURES: MockPoolFixture[] = [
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
      stock: {
        bucketCount: 2,
        totalEntries: 24,
        readyEntries: 19,
        deferredEntries: 4,
        expiredPendingEntries: 1,
        remainingCapacity: 976
      }
    },
    buckets: [
      {
        bucketKey: "default",
        totalEntries: 16,
        readyEntries: 14,
        deferredEntries: 1,
        expiredPendingEntries: 1
      },
      {
        bucketKey: "priority-us",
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
      stock: {
        bucketCount: 1,
        totalEntries: 6,
        readyEntries: 6,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 994
      }
    },
    buckets: [
      {
        bucketKey: "default",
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
      stock: {
        bucketCount: 0,
        totalEntries: 0,
        readyEntries: 0,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 1000
      }
    },
    buckets: [],
    samples: []
  }
];

function buildMockSummary(): WorkerPoolSummaryResponse {
  return workerPoolSummaryResponseSchema.parse({
    observedAt: new Date().toISOString(),
    processLocal: true,
    candidateTtlMillis: 60_000,
    budget: {
      resident: 30,
      peakResident: 64,
      processCapacity: 10_000,
      perEligibilityCapacity: 1_000,
      activeEligibilities: 2,
      maxEligibilities: 100,
      admitted: 1420,
      consumed: 1368,
      expiredUnused: 22,
      capacityLimited: 0,
      replacedDeferred: 3
    },
    pools: MOCK_FIXTURES.map((item) => structuredClone(item.entry))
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
    observedAt: new Date(now).toISOString(),
    processLocal: true,
    candidateTtlMillis: 60_000,
    summary: structuredClone(fixture.entry.stock),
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
