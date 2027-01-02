import { sumPoints } from "../shared/pricing";
import { estimate } from "./meter";
import { previewAgents } from "../preview";
import { customerCsv, WorkspaceApiError } from "../shared/api";
import type { Call } from "../usage/usage";
import type { Demo } from "./data";

// Use the same synthetic identities and pre-pricing records as the other Preview views.
export function accountType(id: string, owners: ReadonlyMap<string, string>) {
  if (owners.get(id)) return "agent:" + owners.get(id);
  return owners.has(id) ? "direct" : "other";
}
export function agentPreview(demo: Demo, owners: Map<string, string>, monthly = false) {
  return Array.from(previewAgents(), ([userId, a]) => {
    const customers = Array.from(owners)
      .filter(([, id]) => id === userId)
      .map(([id]) => id);
    const entry = {
      userId,
      displayName: a.name,
      enabled: a.enabled,
      canEnroll: a.canEnroll,
      customers: customers.length
    };
    if (!monthly) return entry;
    const start = new Date().toISOString().slice(0, 7);
    const done = demo.records.value.filter(
      (c) =>
        c.outcome === "completed" &&
        customers.includes(c.userId) &&
        (!demo.fixedGroups || new Date(c.finishedAt).toISOString().startsWith(start))
    );
    const m = metric(done);
    return {
      ...entry,
      month: {
        freshness: { status: "ready", updatedAt: Date.now() },
        activeCustomers: new Set(done.map((c) => c.userId)).size,
        completed: done.length,
        valued: m.valued,
        consumptionPoints: m.consumptionPoints,
        debitedPoints: m.debitedPoints,
        gap: false
      }
    };
  });
}

function metric(rows: Call[]) {
  const ok = rows.filter((r) => r.outcome === "completed");
  const sum = (key: keyof Call["tokens"]) => {
    const values = ok.flatMap((c) => c.tokens[key] ?? []);
    return values.length ? values.reduce((a, b) => a + b, 0) : null;
  };
  const amounts = {
    input: sum("input"),
    output: sum("output"),
    cacheRead: sum("cacheRead"),
    cacheWrite: sum("cacheCreation")
  };
  const prices = ok.map(estimate);
  const count = (key: string) =>
    prices.filter((c) => c.consumptionPricing === key).length;
  const values = prices.flatMap((q) =>
    "consumptionPoints" in q && q.consumptionPoints ? [q.consumptionPoints] : []
  );
  const debits = prices.flatMap((q) =>
    "debitedPoints" in q && q.debitedPoints ? [q.debitedPoints] : []
  );
  const all = Object.values(amounts).flatMap((v) => v ?? []);
  const failed = rows
    .filter((r) => r.outcome !== "completed")
    .map((r) =>
      [
        r.tokens.input,
        r.tokens.output,
        r.tokens.cacheRead,
        r.tokens.cacheCreation
      ].flatMap((v) => v ?? [])
    )
    .filter((values) => values.length);
  return {
    requests: rows.length,
    completed: ok.length,
    ...amounts,
    tokens: all.length ? all.reduce((a, b) => a + b, 0) : null,
    valued: values.length,
    consumptionPoints: values.length ? sumPoints(values) : undefined,
    debitedPoints: values.length ? sumPoints(debits) : undefined,
    free: count("free"),
    estimated: count("estimated"),
    unpriced: count("unpriced"),
    incomplete: count("incomplete"),
    legacy: count("legacy"),
    failedSamples: failed.length,
    failedTokens: failed.length ? failed.flat().reduce((a, b) => a + b, 0) : null,
    lastCall: rows[0]?.finishedAt
  };
}
function customerPricing(row: Call) {
  const q = estimate(row);
  return "debitStatus" in q
    ? {
        consumptionPricing: q.consumptionPricing,
        debitStatus: q.debitStatus,
        consumptionPoints: q.consumptionPoints,
        debitedPoints: q.debitedPoints
      }
    : { consumptionPricing: q.consumptionPricing };
}
function outcome(row: Call) {
  return row.outcome === "completed"
    ? "completed"
    : row.outcome === "interrupted"
      ? "interrupted"
      : "failed";
}
export function customerPreview(
  demo: Demo,
  owners: Map<string, string>,
  agent: string,
  path: string,
  p: URLSearchParams
) {
  const owner = agent || p.get("agentId");
  if (agent && (p.has("agentId") || p.has("customerKind")))
    throw new WorkspaceApiError("invalid_usage_query", 400);
  const roster = demo.groupUsers.filter(
    (u) =>
      accountType(u.id, owners) !== "other" &&
      (!owner || owners.get(u.id) === owner) &&
      (!p.has("user") || u.id === p.get("user")) &&
      (!p.has("customerKind") ||
        !!owners.get(u.id) === (p.get("customerKind") === "managed")) &&
      (u.name + " " + u.id)
        .toLowerCase()
        .includes((p.get("search") || "").toLowerCase())
  );
  if (p.has("user") && !roster.length)
    throw new WorkspaceApiError("customer_unavailable", 404);
  if (path === "/customers" && p.get("view") === "directory") {
    const start = (Number(p.get("page") ?? "1") - 1) * 50;
    return {
      total: roster.length,
      rows: roster
        .slice(start, start + 50)
        .map((u) => ({ userId: u.id, displayName: u.name }))
    };
  }
  const names = new Map(roster.map((u) => [u.id, u.name]));
  const now = Date.now(),
    day = 86400000,
    offset = demo.fixedGroups ? 0 : 28800000;
  const today = Math.floor((now + offset) / day) * day - offset;
  const month = new Date(today + offset);
  month.setUTCDate(1);
  const first = month.getTime() - offset;
  month.setUTCMonth(month.getUTCMonth() - 1);
  const period = p.get("period");
  const from =
    period === "15m"
      ? now - 900000
      : p.has("from")
        ? Date.parse(p.get("from")!) - offset
        : period === "today"
          ? today
          : period === "yesterday"
            ? today - day
            : period === "month"
              ? first
              : period === "previous"
                ? month.getTime() - offset
                : today - (period === "30d" ? 29 : 6) * day;
  const to =
    period === "15m"
      ? now
      : p.has("to")
        ? Date.parse(p.get("to")!) - offset
        : period === "yesterday"
          ? today
          : period === "previous"
            ? first
            : today + day;
  const window = {
    snapshot: "preview-customers",
    zone: demo.fixedGroups ? "UTC" : "Asia/Shanghai",
    gap: false,
    from,
    to
  };
  const calls = demo.records.value.filter(
    (c) =>
      names.has(c.userId) &&
      c.finishedAt >= from &&
      c.finishedAt < to &&
      (!p.has("model") || p.get("model") === c.model) &&
      (!p.has("outcome") || p.get("outcome") === outcome(c)) &&
      (!p.has("consumptionPricing") ||
        p.get("consumptionPricing") === estimate(c).consumptionPricing)
  );
  if (path === "/customers/history" && !p.has("user"))
    throw new WorkspaceApiError("customer_required", 400);
  if (path === "/customers/history")
    return {
      ...window,
      rows: calls.map((c) => ({
        userId: c.userId,
        displayName: names.get(c.userId),
        outcome: outcome(c),
        finishedAt: c.finishedAt,
        input: c.tokens.input,
        output: c.tokens.output,
        cacheRead: c.tokens.cacheRead,
        cacheWrite: c.tokens.cacheCreation,
        ...customerPricing(c),
        model: c.model
      }))
    };
  const analysis = p.get("view") === "analysis";
  const freshness = { status: analysis ? "exact" : "ready", updatedAt: Date.now() };
  if (path === "/customers/statistics") {
    function point(id: string, rows: Call[], name?: string) {
      const { requests, completed, tokens, consumptionPoints, debitedPoints } =
        metric(rows);
      return {
        id,
        requests,
        completed,
        tokens,
        consumptionPoints,
        debitedPoints,
        name
      };
    }
    const step =
      period === "15m" ? 60000 : analysis && to - from === day ? 3600000 : day;
    return {
      ...window,
      freshness,
      customers: names.size,
      totals: metric(calls),
      activeCustomers: new Set(
        calls.filter((c) => c.outcome === "completed").map((c) => c.userId)
      ).size,
      users: [...new Set(calls.map((c) => c.userId))].map((id) =>
        point(
          id,
          calls.filter((c) => c.userId === id),
          names.get(id)
        )
      ),
      models: !analysis
        ? []
        : [...new Set(calls.map((c) => c.model))].map((id) =>
            point(
              id || "",
              calls.filter((c) => c.model === id)
            )
          ),
      trend: Array.from({ length: Math.min(62, (to - from) / step) }, (_, i) =>
        point(
          String(from + i * step),
          calls.filter((c) => Math.floor((c.finishedAt - from) / step) === i)
        )
      )
    };
  }
  const rows = roster
    .map((u) => ({
      userId: u.id,
      displayName: u.name,
      grouped: !!demo.groups.groupFor(u.id),
      ...(!agent ? { agentId: owners.get(u.id) || undefined } : {}),
      usage: metric(calls.filter((c) => c.userId === u.id))
    }))
    .filter((r) =>
      p.get("activity") === "unused"
        ? !r.usage.requests
        : p.get("activity") === "active"
          ? r.usage.completed
          : p.get("activity") === "unassigned"
            ? !r.grouped
            : true
    );
  if (path === "/customers/export") {
    // Only use amounts from calls carrying their own admission snapshots.
    const csv =
      "\uFEFF客户 ID,请求数,成功调用,Token,实际消费 积分,历史未启用\r\n" +
      rows
        .map(
          (r) =>
            [
              r.userId,
              r.usage.requests,
              r.usage.completed,
              r.usage.tokens,
              r.usage.consumptionPoints ?? "",
              r.usage.legacy
            ].join(",") + "\r\n"
        )
        .join("");
    return customerCsv(new TextEncoder().encode(csv), rows.length, false);
  }
  return { ...window, freshness, total: rows.length, rows };
}
