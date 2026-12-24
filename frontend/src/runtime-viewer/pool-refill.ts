import axios from "axios";
import { z } from "zod";
import { sessionAuthHeaders } from "@/access-session";
import type { RuntimeViewerConfig } from "./types";
import {
  workerPoolStockSchema,
  type WorkerPoolSummaryEntry
} from "./worker-pool-observation";

const number = z.number().int().nonnegative();
const target = z.record(z.string(), z.array(z.string()));
const demand = z.strictObject({ target, count: number.min(1).max(1000) });
const rule = demand.extend({ enabled: z.boolean() });
const policy = z.strictObject({
  revision: number,
  enabled: z.boolean(),
  sharedCount: number.min(1).max(1000),
  targets: z.array(rule).max(99)
});
const labels = z.record(z.string(), z.string());
export const refillView = z.strictObject({
  service: z.string(),
  defaultCount: number,
  policy,
  compatible: z.boolean(),
  writable: z.boolean(),
  observedRevision: number.nullish(),
  observedAtMillis: number.nullish(),
  active: z.boolean().nullish(),
  otherDemand: z.array(demand),
  effectiveDemand: z.array(demand),
  coverage: z.strictObject({
    observedAtMillis: number,
    stock: workerPoolStockSchema,
    cooldown: z.boolean(),
    targets: z.array(
      z.strictObject({
        target,
        ready: number,
        deferred: number,
        expiredPending: number,
        counted: number
      })
    )
  }),
  options: z
    .strictObject({
      primaryDimension: z.string(),
      secondaryDimension: z.string(),
      primary: labels,
      secondary: labels,
      supported: target
    })
    .nullish(),
  modifiedBy: z.string().nullish(),
  modifiedAt: number
});
export type RefillView = z.infer<typeof refillView>;
export type RefillPolicy = z.infer<typeof policy>;
export type Target = z.infer<typeof target>;
export function keyOf(query: Target) {
  return JSON.stringify(Object.entries(query).sort(([a], [b]) => a.localeCompare(b)));
}
export function ruleError(input: RefillPolicy, options: RefillView["options"]) {
  if (!policy.safeParse(input).success)
    return "水位需为 1 至 1,000 的整数，最多 99 条附加目标。";
  const seen = new Set<string>();
  for (const [index, row] of input.targets.entries()) {
    const primary = row.target.apiProvider?.[0],
      secondary = row.target.model?.[0];
    if (!primary && !secondary)
      return "第 " + (index + 1) + " 行请选择渠道或实际模型。";
    if (
      options &&
      ((primary && !Object.hasOwn(options.primary, primary)) ||
        (secondary && !Object.hasOwn(options.secondary, secondary)) ||
        (primary && secondary && !options.supported[primary]?.includes(secondary)))
    )
      return "第 " + (index + 1) + " 行已不符合应用目录，请修改或移除。";
    const key = keyOf(row.target);
    if (seen.has(key)) return "第 " + (index + 1) + " 行与已有目标重复，请合并。";
    seen.add(key);
  }
  return "";
}
export async function requestRefill(
  config: RuntimeViewerConfig,
  entry: WorkerPoolSummaryEntry,
  signal: AbortSignal,
  value?: RefillPolicy
) {
  const path =
    "/v1/pools/" +
    encodeURIComponent(entry.poolName) +
    "/worker-groups/" +
    encodeURIComponent(entry.workerGroupId) +
    "/refill-policy";
  const response = await axios.request({
    baseURL: config.apiBaseUrl,
    url: path,
    method: value ? "PUT" : "GET",
    data: value,
    signal,
    timeout: 7000,
    headers: {
      "X-Request-Id": "pool-refill-" + crypto.randomUUID(),
      ...sessionAuthHeaders()
    }
  });
  return refillView.parse(response.data);
}
