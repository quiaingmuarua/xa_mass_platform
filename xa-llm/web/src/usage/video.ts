import { z } from "zod";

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
