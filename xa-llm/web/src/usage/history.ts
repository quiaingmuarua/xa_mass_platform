import { z } from "zod";
import type { Call } from "./usage";
import { priceSchema, multiplierSchema } from "../shared/pricing";
import { count, consumptionAmount as consumption, freshness } from "../shared/agents";
export { points } from "../shared/pricing";

export const periods = {
  today: "今天",
  yesterday: "昨天",
  "7d": "近7天",
  "30d": "近30天",
  month: "本月",
  previous: "上月",
  custom: "自定义"
};
const money = z
  .string()
  .regex(/^\d+(\.\d{1,12})?$/)
  .nullish();
const optional = z
  .string()
  .nullish()
  .transform((x) => x ?? undefined);
const portion = z.object({
  tokens: count.nullish(),
  samples: count,
  valuePoints: consumption,
  priorValueUsd: money,
  consumptionPoints: consumption
});
const bucket = z.object({
  debitedPoints: consumption,
  id: z.string().nullish(),
  name: z.string().nullish(),
  groupId: z.string().nullish(),
  activeCustomers: count.nullish(),
  requests: count,
  completed: count,
  tokens: count.nullish(),
  valuePoints: consumption,
  priorValueUsd: money,
  consumptionPoints: consumption
});
export const reportSchema = z.object({
  freshness,
  snapshot: z.string(),
  from: count,
  to: count,
  zone: z.string(),
  fixedSeconds: z.number().int().nullish(),
  createdAt: count,
  gap: z.boolean(),
  totals: z.object({
    requests: count,
    completed: count,
    failures: count,
    interruptions: count,
    activeUsers: count,
    priced: count,
    estimated: count,
    unpriced: count,
    incomplete: count,
    valuePoints: consumption,
    priorValueUsd: money,
    estimatedPoints: consumption,
    priorEstimatedUsd: money,
    priorFailedUsd: money,
    consumptionPoints: consumption,
    debitedPoints: consumption,
    debitCount: count.optional(),
    consumptionEstimatedPoints: consumption,
    consumptionValued: count,
    consumptionEstimated: count,
    free: count,
    consumptionUnpriced: count,
    consumptionIncomplete: count,
    legacy: count,
    failedConsumptionPoints: consumption,
    failedConsumptionValued: count,
    input: portion,
    output: portion,
    cacheRead: portion,
    cacheWrite: portion,
    failedTokens: count.nullish(),
    failedPoints: consumption,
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
    .enum(["native", "desktop", "playground", "responses"])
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
export const consumptionLabels = {
  priced: "完整计价",
  estimated: "简化估值",
  free: "免费",
  unpriced: "缺少标准价",
  incomplete: "计价不完整",
  not_applicable: "不适用",
  legacy: "历史未启用消费定价"
};
const line = z.object({
  callId: z.string(),
  finalOutput: z.boolean().nullish(),
  pricingReason: optional,
  postingDay: z.iso.date().nullish(),
  agency: optional,
  call: callSchema,
  price: priceSchema,
  groupIdentity: z.string().uuid().nullish(),
  groupId: optional,
  groupName: optional,
  multiplier: multiplierSchema.nullish(),
  debitedPoints: consumption,
  chargeCredits: z.boolean().nullish(),
  debitStatus: z
    .enum([
      "charged",
      "observation_only",
      "free",
      "legacy",
      "not_admitted",
      "unbillable",
      "not_completed"
    ])
    .optional(),
  consumptionPricing: z.enum([
    "priced",
    "estimated",
    "free",
    "unpriced",
    "incomplete",
    "not_applicable",
    "legacy"
  ]),
  consumptionPoints: consumption,
  pricing: z.enum(["priced", "estimated", "unpriced", "incomplete", "not_applicable"]),
  valuePoints: consumption,
  originalValue: money
});
export const debitLabels = {
  charged: "已扣款",
  free: "免费",
  observation_only: "仅统计",
  legacy: "历史未启用扣款",
  not_admitted: "未进入付费执行",
  unbillable: "缺少计量依据，未扣款",
  not_completed: "未完整交付，未扣款"
};
export const historySchema = z.object({
  snapshot: z.string(),
  rows: z.array(line).max(100),
  scanLimited: z.boolean().optional(),
  readAt: count.optional(),
  gap: z.boolean(),
  nextCursor: z.string().nullish()
});
export const healthSchema = z.object({
  metering: z
    .object({
      paused: count,
      total: count,
      truncated: z.boolean(),
      routes: z
        .array(
          z.object({
            model: z.string(),
            channel: z.string(),
            streaming: z.boolean(),
            status: z.enum(["paused", "resumed", "observed"]),
            reason: z.string(),
            reasons: z.record(z.string(), count),
            consecutive: count,
            remainingMs: count,
            ageMs: count,
            host: z.string().nullish(),
            instance: z.string().nullish(),
            priceRevision: count
          })
        )
        .max(20)
    })
    .optional(),
  maxReadWaitMs: count,
  maxConnectionWaitMs: count,
  settlement: z
    .object({
      status: z.string(),
      inFlight: count,
      waiting: count,
      oldestMs: count.nullish(),
      maxOutstanding: count,
      maxWaitMs: count,
      reason: z.string().nullish()
    })
    .optional(),
  rollup: z.object({
    status: z.enum(["ready", "delayed", "building", "error"]),
    updatedAt: count.nullish(),
    through: count.nullish(),
    coveredFrom: z.iso.date().nullish(),
    walletThrough: count.nullish(),
    pendingSince: count.nullish(),
    error: z.string().nullish()
  }),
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
export type Health = z.infer<typeof healthSchema>;
export type Report = z.infer<typeof reportSchema>;
export type Line = z.infer<typeof line>;

// Both the guide's recent list and an individual browser step must identify
// the same consumer route. Only a known Message ID identifies a specific send.
export function matchesDelivery(
  line: Line,
  target: {
    keyId: string;
    model: string;
    channel: string;
    entry: string;
    groupIdentity?: string;
    messageId?: string;
  }
) {
  const { call } = line;
  return (
    (!target.messageId || call.messageId === target.messageId) &&
    (!target.groupIdentity || line.groupIdentity === target.groupIdentity) &&
    call.consumptionKeyId === target.keyId &&
    call.model === target.model &&
    call.requestedApiProvider === target.channel &&
    call.entrypoint === target.entry
  );
}
export function confirmedDelivery(call: Line["call"]) {
  return (
    call.submitted &&
    call.outcome === "completed" &&
    !!call.requestedApiProvider &&
    call.actualApiProvider === call.requestedApiProvider &&
    call.nativeStop &&
    call.receiptVerified &&
    call.terminalWritten &&
    !call.writeFailed
  );
}
export type Page = z.infer<typeof historySchema>;
export function agencyName(value: string) {
  if (value === "direct") return "直营客户";
  if (value === "other") return "其他账户";
  if (value === "unknown") return "历史归属未确认";
  return "代理商 " + value.replace(/^agent:/, "");
}
export function groupName(id: string | null | undefined, name?: string | null) {
  if (id === "legacy") return "历史未记录分组";
  if (id === "unassigned") return "未确定分组";
  return name || id || "未归属";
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
