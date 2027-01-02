import { WorkspaceApiError } from "../shared/api";
import type { Call } from "../usage/usage";
import { recentMetrics } from "../usage/metrics";
import { previewUsage } from "../usage/preview";
import { accountType } from "./customers";

import { sumPoints } from "../shared/pricing";
import { estimate, type PreviewCall } from "./meter";

const dayMs = 86400000;
export function interval(p: URLSearchParams, now: number) {
  const stamp = new Date(now);
  const today = Date.UTC(
    stamp.getUTCFullYear(),
    stamp.getUTCMonth(),
    stamp.getUTCDate()
  );
  const end = today + dayMs;
  const month = Date.UTC(stamp.getUTCFullYear(), stamp.getUTCMonth(), 1);
  if (p.has("from") && p.has("to"))
    return [Date.parse(p.get("from")!), Date.parse(p.get("to")!)];
  switch (p.get("period")) {
    case "today":
      return [today, end];
    case "yesterday":
      return [today - dayMs, today];
    case "7d":
      return [end - 7 * dayMs, end];
    case "30d":
      return [end - 30 * dayMs, end];
    case "month":
      return [month, end];
    case "previous":
      return [Date.UTC(stamp.getUTCFullYear(), stamp.getUTCMonth() - 1, 1), month];
    case "15m":
      return [now - 900000, now + 1];
    default:
      return [0, now + 1];
  }
}
export function usagePreview(
  path: string,
  p: URLSearchParams,
  user: string,
  admin: boolean,
  observe: boolean,
  models: string[],
  calls: PreviewCall[],
  agents: ReadonlyMap<string, string> = new Map(),
  fixed = false
) {
  const now = Date.now(),
    zone = fixed ? "UTC" : "Asia/Shanghai",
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
    ((!fixed && p.has("group")) ||
      p.has("agentId") ||
      p.has("customerKind") ||
      (fixed ? ["agent"] : ["agent", "group"]).includes(p.get("groupBy") ?? ""))
  )
    throw new Error("global_only");
  q.set("limit", "100");
  if (q.get("key")) q.set("consumptionKeyId", q.get("key")!);
  const [from, to] = interval(p, now);
  const eligible = fixed
    ? calls.filter((c) => c.finishedAt >= from && c.finishedAt < to)
    : p.get("period") === "15m"
      ? calls.filter((c) => c.finishedAt >= now - 900000)
      : calls;
  if (fixed) q.delete("cursor");
  const result = previewUsage(q, admin, models, eligible, user, observe, fixed);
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
  const cursor = fixed ? Math.max(0, Number(p.get("cursor")) || 0) : 0;
  const limit = Math.min(100, Number(p.get("limit")) || 100);
  if (path === "/usage/history")
    return {
      snapshot,
      gap: false,
      nextCursor:
        fixed && cursor + limit < rows.length ? String(cursor + limit) : undefined,
      rows: rows.slice(cursor, cursor + limit).map((c) => ({
        postingDay: fixed
          ? new Date(c.finishedAt).toISOString().slice(0, 10)
          : undefined,
        finalOutput: fixed ? c.tokens.output != null : undefined,
        callId: "preview-" + c.sequence,
        call: {
          ...c,
          quote: undefined,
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
  const debits = (data: Call[]) =>
    data.flatMap((c) => {
      const q = prices.get(c.sequence);
      return q && "debitedPoints" in q && q.debitedPoints ? [q.debitedPoints] : [];
    });
  const charged = debits(rows);
  const dimension = p.get("groupBy");
  function bucket(id: string | null, subset: Call[]) {
    const good = subset.filter((c) => c.outcome === "completed");
    return {
      id,
      ...(fixed
        ? {
            name:
              dimension === "group"
                ? (subset[0] as PreviewCall)?.quote?.groupName
                : dimension === "key"
                  ? subset[0]?.consumptionKeyName
                  : undefined,
            debitedPoints: sumPoints(debits(subset)),
            consumptionPoints: sumPoints(
              good.flatMap((c) => {
                const q = prices.get(c.sequence);
                return q && "consumptionPoints" in q && q.consumptionPoints
                  ? [q.consumptionPoints]
                  : [];
              })
            )
          }
        : {}),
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
  const series = new Map<number, Call[]>();
  if (fixed && from > 0 && to > from && to - from <= 62 * dayMs) {
    const step = to - from <= dayMs ? 3600000 : dayMs;
    for (let t = from; t < to; t += step) series.set(t, []);
    for (const row of rows)
      series.get(from + Math.floor((row.finishedAt - from) / step) * step)?.push(row);
  }
  const rankings = new Map<string | null, Call[]>();
  if (analysis || global)
    ids.forEach((id, i) => {
      if (!rankings.has(id)) rankings.set(id, []);
      rankings.get(id)!.push(rows[i]);
    });
  return {
    snapshot,
    freshness: { status: analysis ? "exact" : "ready", updatedAt: now },
    gap: false,
    from: fixed && from ? from : createdAt,
    to: fixed ? to : now,
    createdAt,
    zone,
    truncated: rankings.size > 100,
    totals: {
      ...(fixed
        ? { debitedPoints: sumPoints(charged), debitCount: charged.length }
        : {}),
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
    ranking: [...rankings]
      .map(([id, items]) => bucket(id, items))
      .sort((a, b) => Number(b.debitedPoints ?? 0) - Number(a.debitedPoints ?? 0))
      .slice(0, 100),
    trend: fixed
      ? [...series].map(([t, items]) => bucket(String(t), items))
      : [bucket(String(createdAt), rows)]
  };
}
