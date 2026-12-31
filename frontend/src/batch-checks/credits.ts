import { z } from "zod";
import { pricePoints } from "./points";
const money = z.string().regex(/^-?\d+(?:\.\d{1,16})?$/);
const transactionSchema = z.object({
  sequence: z.number().int().positive(),
  requestId: z.string(),
  userId: z.string(),
  actorUserId: z.string(),
  createdAtMillis: z.number().int(),
  taskId: z.string(),
  checkId: z.string(),
  unitPricePoints: pricePoints,
  quantity: z.number().int().positive(),
  amountPoints: money,
  balanceBeforePoints: money,
  balanceAfterPoints: money
});

const count = z.number().int().min(0).max(Number.MAX_SAFE_INTEGER);
export const checkCreditsSchema = z.object({
  taskId: z.string(),
  userId: z.string(),
  unitPricePoints: pricePoints,
  itemCount: count,
  seedCount: count,
  amountPoints: money,
  balancePoints: money.nullable(),
  status: z.enum([
    "ready",
    "rejected",
    "debit_unconfirmed",
    "charged",
    "started",
    "closed"
  ]),
  requestId: z.string().nullable(),
  requestStatus: z.enum(["not_observed", "applied", "rejected"]),
  rejectionCode: z.string().nullable(),
  transaction: transactionSchema.nullable()
});
export type CheckCredits = z.infer<typeof checkCreditsSchema>;
export interface CheckCreditConfirmation {
  readonly requestId: string;
  readonly expectedSeedCount: number;
  readonly expectedAmountPoints: string;
}
export class CheckStartUnconfirmed extends Error {
  constructor() {
    super("扣款或启动结果未确认。请核对原请求或继续原操作，不要新建一笔启动请求。");
  }
}
