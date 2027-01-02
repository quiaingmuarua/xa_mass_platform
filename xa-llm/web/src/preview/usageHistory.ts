import { WorkspaceApiError } from "../shared/api";
import type { Call } from "../usage/usage";
import { recentMetrics } from "../usage/metrics";
import { previewUsage } from "../usage/preview";
import { accountType } from "./customers";

import {
  componentAmount,
  consumptionRate,
  sumPoints,
  trim,
  type Price
} from "../shared/pricing";

export type PreviewCall = Call & {
  quote?: {
    groupId: string;
    groupIdentity: string;
    groupName: string;
    multiplier: string;
    price: Price;
  };
};

// Only calls admitted in this preview carry a price snapshot. Never reprice old samples.
function estimate({ quote, outcome, tokens }: PreviewCall) {
  if (!quote)
    return {
      price: { revision: 0 },
      consumptionPricing: "legacy",
      pricing: outcome === "rejected" ? "not_applicable" : "unpriced"
    };
  const { price, multiplier } = quote;
  const amount = (factor: string) => {
    const input = componentAmount(
      consumptionRate(price.rates?.input, factor),
      tokens.input
    );
    const output = componentAmount(
      consumptionRate(price.rates?.output, factor),
      tokens.output
    );
    return input != null && output != null ? sumPoints([input, output]) : undefined;
  };
  const complete = outcome === "completed";
  const free = trim(multiplier) === "0";
  const valuePoints = complete && price.rates ? amount("1") : undefined;
  const consumptionPoints = complete
    ? free
      ? "0"
      : price.rates
        ? amount(multiplier)
        : undefined
    : undefined;
  const pricing = !complete
    ? "not_applicable"
    : !price.rates
      ? "unpriced"
      : valuePoints == null
        ? "incomplete"
        : "estimated";
  return {
    ...quote,
    pricing,
    valuePoints,
    consumptionPoints,
    chargeCredits: false,
    debitStatus: !complete ? "not_completed" : free ? "free" : "observation_only",
    consumptionPricing: complete && free ? "free" : pricing
  };
}
export function usagePreview(
  path: string,
  p: URLSearchParams,
  user: string,
  admin: boolean,
  observe: boolean,
  models: string[],
  calls: PreviewCall[],
  agents: ReadonlyMap<string, string> = new Map()
) {
  const now = Date.now(),
    zone = "Asia/Shanghai",
    createdAt = now - 86_400_000;
  if (path === "/usage/storage")
    return {
      status: "ready",
      maxReadWaitMs: 0,
      maxConnectionWaitMs: 0,
      settlement: {
        status: "ready",
        inFlight: 0,
        waiting: 0,
        maxOutstanding: 2048,
        maxWaitMs: 5000
      },
      metering: { paused: 0, total: 0, truncated: false, routes: [] },
      pending: 0,
      dropped: 0,
      zone,
      createdAt,
      rollup: { status: "ready", updatedAt: now }
    };
  const analysis = p.get("view") === "analysis";
  if (
    (!observe && p.has("worker")) ||
    (!observe && !admin && (p.has("host") || p.has("instance")))
  )
    throw new WorkspaceApiError("usage_access_denied", 403);
  const q = new URLSearchParams(p);
  const global = admin && p.get("scope") === "global";
  if (
    !global &&
    (p.has("group") ||
      p.has("agentId") ||
      p.has("customerKind") ||
      ["agent", "group"].includes(p.get("groupBy") ?? ""))
  )
    throw new Error("global_only");
  q.set("limit", "100");
  if (q.get("key")) q.set("consumptionKeyId", q.get("key")!);
  const eligible =
    p.get("period") === "15m"
      ? calls.filter((c) => c.finishedAt >= now - 900000)
      : calls;
  const result = previewUsage(q, admin, models, eligible, user, observe);
  if (!result.enabled) throw new Error("disabled");
  const fields: Record<string, keyof Call> = {
    channel: "actualApiProvider",
    requestedChannel: "requestedApiProvider",
    key: "consumptionKeyId",
    model: "model",
    maker: "modelProvider",
    user: "userId"
  };
  const prices = new Map(result.recent.map((c) => [c.sequence, estimate(c)]));
  const rows = result.recent.filter(
    (c) =>
      (!p.has("streaming") || String(c.streaming) === p.get("streaming")) &&
      (!p.has("callId") || p.get("callId") === "preview-" + c.sequence) &&
      (!p.has("agentId") || agents.get(c.userId) === p.get("agentId")) &&
      (!p.has("customerKind") ||
        p.get("customerKind") ===
          (agents.get(c.userId) ? "managed" : accountType(c.userId, agents))) &&
      (!p.has("group") ||
        p.get("group") === ((c as PreviewCall).quote?.groupIdentity ?? "legacy")) &&
      (!p.has("consumptionPricing") ||
        p.get("consumptionPricing") === prices.get(c.sequence)?.consumptionPricing) &&
      (!p.has("pricing") || p.get("pricing") === prices.get(c.sequence)?.pricing) &&
      Object.keys(fields).every((k) => !p.has(k) || c[fields[k]] === p.get(k)) &&
      (!p.has("host") || c.provider?.split("/")[0] === p.get("host")) &&
      (!p.has("instance") || c.provider?.split("/")[1] === p.get("instance")) &&
      (!p.has("worker") || c.workerId === p.get("worker"))
  );
  const snapshot = "preview";
  if (path === "/usage/history")
    return {
      snapshot,
      gap: false,
      rows: rows.slice(0, Number(p.get("limit")) || 100).map((c) => ({
        callId: "preview-" + c.sequence,
        call: {
          ...c,
          nativeStop: !!c.nativeStop,
          workerId: observe ? c.workerId : undefined
        },
        ...prices.get(c.sequence)
      }))
    };
  const metric = recentMetrics(rows);
  const success = rows.filter((c) => c.outcome === "completed");
  const successful = success.map((c) => prices.get(c.sequence)!);
  const count = (kind: string) =>
    successful.filter((v) => v.consumptionPricing === kind).length;
  const values = successful.flatMap((v) =>
    "valuePoints" in v && v.valuePoints ? [v.valuePoints] : []
  );
  const amounts = successful.flatMap((v) =>
    "consumptionPoints" in v && v.consumptionPoints ? [v.consumptionPoints] : []
  );
  function part(k: keyof Call["tokens"]) {
    const values = success.map((c) => c.tokens[k]).filter((v) => v != null);
    return { tokens: values.reduce((a, b) => a + b, 0), samples: values.length };
  }
  function bucket(id: string | null, subset: Call[]) {
    const good = subset.filter((c) => c.outcome === "completed");
    return {
      id,
      requests: subset.length,
      completed: good.length,
      tokens: good
        .flatMap((c) => Object.values(c.tokens))
        .reduce<number>((a, b) => a + (b ?? 0), 0)
    };
  }
  const key = fields[p.get("groupBy") ?? "model"];
  const ids = rows.map((c) =>
    p.get("groupBy") === "group"
      ? ((c as PreviewCall).quote?.groupIdentity ?? "legacy")
      : p.get("groupBy") === "agent"
        ? accountType(c.userId, agents)
        : String(c[key] ?? "") || null
  );
  return {
    snapshot,
    freshness: { status: analysis ? "exact" : "ready", updatedAt: now },
    gap: false,
    from: createdAt,
    to: now,
    createdAt,
    zone,
    truncated: false,
    totals: {
      requests: rows.length,
      completed: success.length,
      failures: rows.filter((c) => !["completed", "interrupted"].includes(c.outcome))
        .length,
      interruptions: rows.filter((c) => c.outcome === "interrupted").length,
      priced: 0,
      estimated: values.length,
      valuePoints: values.length ? sumPoints(values) : undefined,
      estimatedPoints: values.length ? sumPoints(values) : undefined,
      unpriced: successful.filter((v) => v.pricing === "unpriced").length,
      incomplete: successful.filter((v) => v.pricing === "incomplete").length,
      consumptionValued: amounts.length,
      consumptionPoints: amounts.length ? sumPoints(amounts) : undefined,
      consumptionEstimated: count("estimated"),
      consumptionEstimatedPoints: count("estimated") ? sumPoints(amounts) : undefined,
      free: count("free"),
      consumptionUnpriced: count("unpriced"),
      consumptionIncomplete: count("incomplete"),
      legacy: count("legacy"),
      failedConsumptionValued: 0,
      activeUsers: new Set(success.map((c) => c.userId)).size,
      input: part("input"),
      output: part("output"),
      cacheRead: part("cacheRead"),
      cacheWrite: part("cacheCreation"),
      failedSamples: 0,
      failedValued: 0,
      cacheRatio: metric.cacheRatio,
      cacheSamples: metric.cacheSamples,
      firstP90: analysis ? metric.p90 : null,
      firstSamples: analysis ? metric.textSamples : 0,
      speedP50: analysis ? metric.median : null,
      speedSamples: analysis ? metric.speedSamples : 0
    },
    ranking:
      !analysis && !global
        ? []
        : [...new Set(ids)].map((id) =>
            bucket(
              id,
              rows.filter((_, i) => ids[i] === id)
            )
          ),
    trend: [bucket(String(createdAt), rows)]
  };
}
