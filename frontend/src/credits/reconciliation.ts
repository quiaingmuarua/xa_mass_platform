import { z } from "zod";
import { balanceSchema, categories, usd } from "./usd";
import {
  callerHeaders,
  requireCaller,
  TaskApiError,
  type TaskCaller
} from "@/task-caller";
import { normalizeTaskUserId } from "@/task-user-id";

export const sourceNames: Record<string, string> = {
  topup: categories.topup,
  grant: categories.grant,
  return: categories.return,
  correction_in: "正向纠错",
  transfer_in: "邀请转入",
  transfer_out: "邀请转出",
  correction_out: "负向纠错",
  llm: "XA LLM",
  batch: "Batch Checks"
};
const date = z.iso.date();
const period = z.object({
  from: date,
  to: date,
  zone: z.string(),
  asOf: z.number(),
  enabledAt: z.number(),
  coveredFrom: date.nullish(),
  partialHistory: z.boolean(),
  catchingUp: z.boolean(),
  missingEvidence: z.boolean(),
  gapFrom: z.number().nullish(),
  gapTo: z.number().nullish()
});
const amounts = z.object({
  openingUsd: usd,
  incomingUsd: usd,
  outgoingUsd: usd,
  closingUsd: usd,
  sourcesUsd: z.record(z.string(), usd),
  incomingDifferenceUsd: usd,
  outgoingDifferenceUsd: usd.nullish(),
  expectedClosingUsd: usd.nullish(),
  balanceDifferenceUsd: usd.nullish(),
  finishedOutsideUsd: usd.nullish(),
  postedOutsideUsd: usd.nullish(),
  discrepancyDays: z.number(),
  brokenContinuity: z.boolean()
});
const account = z.object({
  userId: z.string(),
  amounts: amounts.nullish(),
  reconciling: z.boolean()
});
const overview = z.object({
  period,
  totals: amounts.nullish(),
  accounts: z.number(),
  discrepancies: z.number(),
  reconciling: z.number(),
  matches: z.number(),
  rows: z.array(account),
  nextCursor: z.string().nullish()
});
const statement = z.object({
  period,
  account,
  days: z.array(z.object({ day: date, amounts })),
  live: balanceSchema
});
const receipts = z.object({
  period,
  userId: z.string(),
  source: z.string(),
  nextCursor: z.string().nullish(),
  rawDebitUsd: usd.nullish(),
  projectedDebitUsd: usd.nullish(),
  rows: z.array(
    z.object({
      source: z.string(),
      id: z.string(),
      amountUsd: usd,
      occurredAt: z.number(),
      postingDay: date.nullish(),
      related: z.string().nullish()
    })
  )
});
export type Overview = z.infer<typeof overview>;
export type AccountStatement = z.infer<typeof statement>;
export type Receipts = z.infer<typeof receipts>;
export type Amounts = z.infer<typeof amounts>;
export type Period = z.infer<typeof period>;

export function formatUsd(value?: string | null) {
  if (value == null) return "—";
  const [whole, part] = value.split(".");
  return whole!.replace(/\B(?=(\d{3})+(?!\d))/g, ",") + (part ? "." + part : "");
}
export function siteDay(ms: number, zone: string) {
  return new Intl.DateTimeFormat("sv-SE", {
    timeZone: zone === "Z" ? "UTC" : zone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit"
  }).format(ms);
}
export function siteTime(ms: number, zone: string) {
  return new Intl.DateTimeFormat("zh-CN", {
    timeZone: zone === "Z" ? "UTC" : zone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false
  }).format(ms);
}

type Selection = Record<string, string | undefined>;
export function walletReports(base: string, caller: TaskCaller) {
  async function read<T>(
    path: string,
    params: Selection,
    schema: z.ZodType<T>,
    signal: AbortSignal
  ) {
    const query = new URLSearchParams();
    for (const [k, v] of Object.entries(params)) if (v) query.set(k, v);
    const response = await fetch(
      base + "/v1/credits/reconciliation" + path + "?" + query,
      {
        headers: callerHeaders(requireCaller(caller)),
        method: "GET",
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(60000)])
      }
    );
    if (!response.ok) throw new TaskApiError(response.status, "无法读取钱包对账记录");
    return schema.parse(await response.json());
  }
  return {
    overview: (query: Selection, signal: AbortSignal) =>
      read("", query, overview, signal),
    statement: (id: string, query: Selection, signal: AbortSignal) =>
      read("/" + normalizeTaskUserId(id), query, statement, signal),
    receipts: (id: string, query: Selection, signal: AbortSignal) =>
      read("/" + normalizeTaskUserId(id) + "/receipts", query, receipts, signal)
  };
}
