import { z } from "zod";
import type { Profile } from "./modelProfile";

// The Playground can quote only these presets, even when a model supports more.
export function videoPresets(profile?: Profile | null) {
  const specs = profile?.specifications;
  return {
    resolutions: ["480p", "720p"].filter(
      (x) => specs?.resolutions?.includes(x) ?? true
    ),
    ratios: ["16:9", "9:16", "1:1"].filter(
      (x) => specs?.aspectRatios?.includes(x) ?? true
    ),
    durations: [4, 8].filter(
      (x) =>
        x >= (specs?.minDurationSeconds ?? 0) &&
        x <= (specs?.maxDurationSeconds ?? Infinity)
    )
  };
}

export const billing = {
  reserved: "已预留",
  settled: "已结算",
  released: "已释放",
  waived: "已免收",
  review: "待核实",
  free: "免费",
  observation_only: "仅统计",
  legacy: "历史未计费"
};
const count = z.number().int().nonnegative();
const points = z.string().regex(/^\d+(?:\.\d{1,16})?$/);
export const quoteSchema = z.strictObject({
  version: z.string(),
  upstreamModel: z.string().nullish(),
  currency: z.literal("CNY"),
  resolution: z.string(),
  ratio: z.string(),
  videoInput: z.boolean(),
  draft: z.boolean(),
  inputSecondsLimit: count,
  outputSecondsLimit: count,
  automaticDuration: z.boolean(),
  pixels: count,
  minimumTokens: count.nullish(),
  estimatedTokens: count.nullish(),
  unitPricePoints: points.nullish(),
  groupIdentity: z.string().uuid().nullish(),
  groupName: z.string(),
  multiplier: points,
  mode: z.enum(["paid", "free", "observation_only"]),
  reservedPoints: points
});
export const receiptSchema = z.strictObject({
  status: z.enum(["settled", "released", "waived", "free", "observation_only"]),
  valuePoints: points.nullish(),
  consumptionPoints: points.nullish(),
  debitedPoints: points,
  postingDay: z.string().nullish(),
  recordedAt: count,
  actor: z.string().nullish(),
  reason: z.string().nullish(),
  requestId: z.string().uuid().nullish()
});
export type VideoQuote = z.infer<typeof quoteSchema>;

export const statuses = {
  submitting: "提交中",
  uncertain: "待核对",
  rejected: "已拒绝",
  queued: "排队中",
  running: "生成中",
  succeeded: "已完成",
  expired: "已过期",
  failed: "失败",
  cancelled: "已取消"
};

export const video = z.strictObject({
  id: z.string().regex(/^cgt-[a-f0-9]{32}$/),
  keyId: z.string().uuid(),
  model: z.string(),
  channel: z.string(),
  status: z.enum(Object.keys(statuses) as (keyof typeof statuses)[]),
  submittedAt: count,
  createdAt: count,
  updatedAt: count,
  details: z.record(z.string(), z.union([z.string(), z.boolean(), z.number()])),
  completionTokens: count.nullish(),
  totalTokens: count.nullish(),
  error: z.string().nullish(),
  userId: z.string().nullish(),
  host: z.string().nullish(),
  instance: z.string().nullish(),
  billing: z.enum(Object.keys(billing) as (keyof typeof billing)[]),
  quote: quoteSchema.nullish(),
  receipt: receiptSchema.nullish(),
  review: z.string().nullish(),
  checkedAt: count.nullish(),
  finishedAt: count.nullish(),
  lateEvidence: z.boolean(),
  deleted: z.boolean()
});
export type VideoTask = z.infer<typeof video>;
