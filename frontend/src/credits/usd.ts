import type { InjectionKey } from "vue";
import { z } from "zod";
import { callerHeaders, requireCaller, type TaskCaller } from "@/task-caller";
import { normalizeTaskUserId } from "@/task-user-id";

export const usd = z.string().regex(/^-?\d+(?:\.\d{1,16})?$/);
export const balanceSchema = z.object({
  currency: z.literal("USD"),
  availableUsd: usd.nullish(),
  settledUsd: usd,
  pendingUsd: usd,
  reservedUsd: usd,
  reconciling: z.boolean()
});
export const categories = {
  topup: "充值",
  grant: "赠送",
  return: "返还",
  correction: "纠错"
};
export type Adjustment = {
  requestId: string;
  kind: keyof typeof categories;
  amountUsd: string;
  reason: string;
  reference: string;
};
export const receiptSchema = z.object({
  requestId: z.string().uuid(),
  userId: z.string(),
  actor: z.string(),
  kind: z.enum(["topup", "grant", "return", "correction"]),
  amountUsd: usd,
  reason: z.string(),
  reference: z.string(),
  applied: z.boolean(),
  afterUsd: usd,
  beforeUsd: usd,
  createdAt: z.number()
});
export const adjustmentsSchema = z.object({
  rows: z.array(receiptSchema),
  nextCursor: z.string().nullish()
});
export type UsdTransport = (
  caller: TaskCaller,
  id: string,
  path: string,
  input?: Adjustment
) => Promise<unknown>;
export const usdSource: InjectionKey<UsdTransport> = Symbol("usd-accounts");

export function apiUsd(base: string): UsdTransport {
  return async (caller, id, path, input) => {
    const response = await fetch(
      base +
        "/v1/credits/accounts/" +
        encodeURIComponent(normalizeTaskUserId(id)) +
        path,
      {
        method: input ? "POST" : "GET",
        headers: {
          ...callerHeaders(requireCaller(caller)),
          ...(input ? { "Content-Type": "application/json" } : {})
        },
        body: input ? JSON.stringify(input) : undefined,
        signal: AbortSignal.timeout(10000),
        cache: "no-store"
      }
    );
    if (!response.ok) throw new Error("HTTP " + response.status);
    return response.json();
  };
}
