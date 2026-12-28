import { WorkspaceApiError } from "../shared/api";
import type { Call } from "../usage/usage";
import { recentMetrics } from "../usage/metrics";
import { previewUsage } from "../usage/preview";
import { accountType } from "./customers";

// Preview history predates group pricing. Never relabel it with the current policy.
export function usagePreview(
  path: string,
  p: URLSearchParams,
  user: string,
  admin: boolean,
  observe: boolean,
  models: string[],
  calls: Call[],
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
  const result = previewUsage(q, admin, models, calls, user, observe);
  if (!result.enabled) throw new Error("disabled");
  const fields: Record<string, keyof Call> = {
    channel: "actualApiProvider",
    requestedChannel: "requestedApiProvider",
    key: "consumptionKeyId",
    model: "model",
    maker: "modelProvider",
    user: "userId"
  };
  const rows = result.recent.filter(
    (c) =>
      (!p.has("streaming") || String(c.streaming) === p.get("streaming")) &&
      (!p.has("callId") || p.get("callId") === "preview-" + c.sequence) &&
      (!p.has("agentId") || agents.get(c.userId) === p.get("agentId")) &&
      (!p.has("customerKind") ||
        p.get("customerKind") ===
          (agents.get(c.userId) ? "managed" : accountType(c.userId, agents))) &&
      (!p.has("group") || p.get("group") === "legacy") &&
      (!p.has("consumptionPricing") || p.get("consumptionPricing") === "legacy") &&
      (!p.has("pricing") ||
        p.get("pricing") ===
          (c.outcome === "rejected" ? "not_applicable" : "unpriced")) &&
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
      rows: rows.map((c) => ({
        callId: "preview-" + c.sequence,
        call: {
          ...c,
          nativeStop: !!c.nativeStop,
          workerId: observe ? c.workerId : undefined
        },
        price: { revision: 0 },
        consumptionPricing: "legacy",
        pricing: c.outcome === "rejected" ? "not_applicable" : "unpriced"
      }))
    };
  const metric = recentMetrics(rows);
  const success = rows.filter((c) => c.outcome === "completed");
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
      ? "legacy"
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
      estimated: 0,
      unpriced: success.length,
      incomplete: 0,
      consumptionValued: 0,
      consumptionEstimated: 0,
      free: 0,
      consumptionUnpriced: 0,
      consumptionIncomplete: 0,
      legacy: success.length,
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
