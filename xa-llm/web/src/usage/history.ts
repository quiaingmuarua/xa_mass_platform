import { z } from "zod";
import type { Call } from "./usage";

const count = z.number().int().nonnegative().safe();
const money = z
  .string()
  .regex(/^\d+(\.\d{1,12})?$/)
  .nullish();
const optional = z
  .string()
  .nullish()
  .transform((x) => x ?? undefined);
const portion = z.object({ tokens: count.nullish(), samples: count, valueUsd: money });
const bucket = z.object({
  id: z.string().nullish(),
  name: z.string().nullish(),
  requests: count,
  completed: count,
  tokens: count.nullish(),
  valueUsd: money
});
export const reportSchema = z.object({
  snapshot: z.string(),
  from: count,
  to: count,
  zone: z.string(),
  createdAt: count,
  gap: z.boolean(),
  totals: z.object({
    requests: count,
    completed: count,
    activeUsers: count,
    priced: count,
    estimated: count,
    unpriced: count,
    incomplete: count,
    valueUsd: money,
    estimatedUsd: money,
    input: portion,
    output: portion,
    cacheRead: portion,
    cacheWrite: portion,
    failedTokens: count.nullish(),
    failedUsd: money,
    failedSamples: count,
    failedValued: count,
    cacheRatio: z.number().nullable().optional(),
    cacheSamples: count,
    firstP90: z.number().nullish(),
    firstSamples: count,
    speedP50: z.number().nullish(),
    speedSamples: count
  }),
  trend: z.array(bucket).max(100),
  ranking: z.array(bucket).max(100),
  truncated: z.boolean()
});
const callSchema = z.object({
  sequence: count,
  userId: z.string(),
  startedAt: count,
  finishedAt: count,
  durationMs: z.number(),
  firstTextMs: z.number().nullish(),
  requestedModel: optional,
  model: optional,
  streaming: z.boolean().nullish(),
  inputBytes: count.nullish().transform((x) => x ?? undefined),
  messageId: optional,
  taskId: optional,
  submitted: z.boolean(),
  workerId: optional,
  selection: z
    .enum(["initial", "independent", "borrowed", "reused"])
    .nullish()
    .transform((x) => x ?? undefined),
  provider: optional,
  preferredProvider: optional,
  upstreamStatus: count.nullish().transform((x) => x ?? undefined),
  upstreamRequestModel: optional,
  upstreamModel: optional,
  apiProvider: optional,
  usageType: optional,
  stopReason: optional,
  gatewayStatus: count,
  nativeStop: z.boolean(),
  receiptVerified: z.boolean(),
  terminalWritten: z.boolean(),
  writeFailed: z.boolean(),
  outcome: z.enum([
    "completed",
    "rejected",
    "timeout",
    "upstream_error",
    "execution_error",
    "interrupted",
    "unknown"
  ]),
  reason: optional,
  tokens: z.object({
    input: count.nullable(),
    output: count.nullable(),
    cacheRead: count.nullable(),
    cacheCreation: count.nullable()
  }),
  consumptionKeyId: optional,
  consumptionKeyName: optional,
  modelProvider: optional,
  requestedApiProvider: optional,
  requestedApiProviderName: optional,
  actualApiProvider: optional,
  appliedDefinitionRevision: count.nullish().transform((x) => x ?? undefined),
  entrypoint: z
    .enum(["native", "desktop", "playground"])
    .nullish()
    .transform((x) => x ?? undefined),
  desktopModelProvider: optional
}) satisfies z.ZodType<Call>;
export const pricingLabels = {
  priced: "标准计价",
  estimated: "简化估值",
  unpriced: "未计价",
  incomplete: "计价不完整",
  not_applicable: "无可确认用量"
};
const line = z.object({
  callId: z.string(),
  call: callSchema,
  price: z.object({
    revision: count,
    rates: z
      .object({
        input: z.string(),
        output: z.string(),
        cacheRead: optional,
        cacheWrite: optional
      })
      .nullish()
  }),
  pricing: z.enum(["priced", "estimated", "unpriced", "incomplete", "not_applicable"]),
  valueUsd: money
});
export const historySchema = z.object({
  snapshot: z.string(),
  rows: z.array(line).max(100),
  gap: z.boolean(),
  nextCursor: z.string().nullish()
});
export const healthSchema = z.object({
  status: z.enum(["ready", "delayed", "error"]),
  createdAt: count.nullish(),
  lastWrite: count.nullish(),
  oldestAt: count.nullish(),
  pending: count,
  dropped: count,
  gapFrom: count.nullish(),
  gapTo: count.nullish(),
  bytes: count.nullish(),
  zone: z.string()
});
export type Report = z.infer<typeof reportSchema>;
export type Line = z.infer<typeof line>;
export type Page = z.infer<typeof historySchema>;
export function usd(n?: string | null, full = false) {
  if (n == null) return "—";
  return (
    "$" +
    (full || Number(n) < 0.01
      ? n
      : Number(n).toLocaleString("en-US", {
          minimumFractionDigits: 2,
          maximumFractionDigits: 2
        }))
  );
}
export function totalTokens(t: Report["totals"]) {
  const parts = [t.input, t.output, t.cacheRead, t.cacheWrite]
    .map((x) => x.tokens)
    .filter((n) => n != null);
  return parts.length ? parts.reduce((a, b) => a + b, 0) : null;
}
export function until(day: string) {
  const d = new Date(day + "T00:00:00Z");
  d.setUTCDate(d.getUTCDate() + 1);
  return d.toISOString().slice(0, 10);
}
