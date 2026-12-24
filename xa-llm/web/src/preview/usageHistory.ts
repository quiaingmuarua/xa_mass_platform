import type { Call } from "../usage/usage";
import { recentMetrics } from "../usage/metrics";
import { previewUsage } from "../usage/preview";

// Preview seeds predate the administrator's first price. They stay unpriced.
export function usagePreview(
  path: string,
  p: URLSearchParams,
  user: string,
  admin: boolean,
  observe: boolean,
  models: string[],
  calls: Call[]
) {
  const now = Date.now(),
    zone = "Asia/Shanghai",
    createdAt = now - 86_400_000;
  if (path === "/usage/storage")
    return { status: "ready", pending: 0, dropped: 0, zone, createdAt };
  const q = new URLSearchParams(p);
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
  const ids = rows.map((c) => String(c[key] ?? "") || null);
  return {
    snapshot,
    gap: false,
    from: createdAt,
    to: now,
    createdAt,
    zone,
    truncated: false,
    totals: {
      requests: rows.length,
      completed: success.length,
      priced: 0,
      estimated: 0,
      unpriced: success.length,
      incomplete: 0,
      activeUsers: new Set(success.map((c) => c.userId)).size,
      input: part("input"),
      output: part("output"),
      cacheRead: part("cacheRead"),
      cacheWrite: part("cacheCreation"),
      failedSamples: 0,
      failedValued: 0,
      cacheRatio: metric.cacheRatio,
      cacheSamples: metric.cacheSamples,
      firstP90: metric.p90,
      firstSamples: metric.textSamples,
      speedP50: metric.median,
      speedSamples: metric.speedSamples
    },
    ranking: [...new Set(ids)].map((id) =>
      bucket(
        id,
        rows.filter((_, i) => ids[i] === id)
      )
    ),
    trend: [bucket(String(createdAt), rows)]
  };
}
