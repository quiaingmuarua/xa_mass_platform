import {
  results,
  type Call,
  type Outcome,
  type UsageResult,
  type Summary
} from "./usage";
const loaded = Date.now();
const outcomes = Object.keys(results) as Outcome[];

export function sampleCalls(models: string[]): Call[] {
  const all = ["1000", "alice", "llmci"];
  return Array.from({ length: 76 }, (_, i) => {
    const status = Math.floor(i / 3) % 13;
    const outcome: Outcome =
      status % 2 === 0 ? "completed" : outcomes[(status + 1) / 2];
    const rejected = outcome === "rejected";
    const m = rejected ? undefined : models[Math.floor(i / 3) % models.length];
    const end = loaded - 8000 - 34913 * i;
    const ms = rejected ? 8 : 1280 + i * 119;
    const selected = (["reused", "independent", "initial", "borrowed"] as const)[i % 4];
    const delivered = outcome === "completed";
    const assigned = !rejected && outcome !== "timeout" && outcome !== "unknown";
    return {
      sequence: 5230 - i,
      userId: all[i % 3],
      startedAt: end - ms,
      finishedAt: end,
      durationMs: ms,
      firstTextMs: assigned && i % 5 !== 4 ? 318 + 7 * i : null,
      requestedModel: m === "deepseek-flash" ? "claude-sonnet-5" : m,
      model: m,
      streaming: m ? i % 5 !== 4 : undefined,
      entrypoint: "native",
      inputBytes: 10548 + 457 * i,
      messageId: rejected
        ? undefined
        : "e9251fcb-4745-4bd8-a693-" + String(5230 - i).padStart(12, "0"),
      taskId: rejected ? undefined : i < 39 ? "rpc-demo-current" : "rpc-demo-previous",
      submitted: !rejected && outcome !== "unknown",
      selection: assigned ? selected : undefined,
      upstreamStatus: assigned ? (outcome === "upstream_error" ? 429 : 200) : undefined,
      stopReason: delivered ? "end_turn" : undefined,
      gatewayStatus: rejected
        ? 403
        : outcome === "timeout"
          ? 504
          : outcome === "upstream_error"
            ? 429
            : delivered || outcome === "interrupted"
              ? 200
              : 502,
      receiptVerified: delivered,
      terminalWritten: delivered,
      writeFailed: outcome === "interrupted",
      outcome,
      reason: (
        {
          rejected: "model_access",
          execution_error: "receipt",
          upstream_error: "upstream_http",
          interrupted: "delivery",
          timeout: "binding",
          unknown: "result"
        } as Partial<Record<Outcome, string>>
      )[outcome],
      tokens: {
        input: assigned ? 12421 + i * 318 : null,
        output: delivered ? 216 + i : null,
        // Include reported zeros, writes and missing fields for each demo user.
        cacheRead: !assigned || i % 11 === 5 ? null : i % 5 === 1 ? 0 : 8064,
        cacheCreation: !assigned || i % 7 === 2 ? null : i % 4 === 0 ? 0 : 1024
      }
    };
  });
}

export function previewUsage(
  query: URLSearchParams,
  admin: boolean,
  models: string[],
  records?: Call[],
  user = admin ? "1000" : "alice",
  observe = admin,
  allHistory = false
): UsageResult {
  const preview = new URLSearchParams(location.search).get("usage");
  if (preview === "off") return { enabled: false };
  if (preview === "error") throw new Error("preview");
  const scope = admin && query.get("scope") === "global" ? "global" : "me";
  const view = scope === "global" && query.get("view") === "users" ? "users" : "recent";
  const model = query.get("model") || undefined;
  const from = Number(query.get("cursor") ?? 0);
  const pageSize = Math.min(100, Number(query.get("limit")) || 12);
  const sample = preview === "empty" ? [] : (records ?? sampleCalls(models));
  const all = [...new Set(sample.map((row) => row.userId))];
  function visible(row: Call) {
    if (observe) return row;
    const copy = { ...row };
    delete copy.workerId;
    delete copy.taskId;
    delete copy.apiProvider;
    delete copy.usageType;
    if (!admin) delete copy.provider;
    delete copy.preferredProvider;
    return copy;
  }
  const scopeRows = sample.filter((r) => scope === "global" || r.userId === user);
  const data = scopeRows.filter((r) => !model || r.model === model);
  const list = data.filter(
    (r) =>
      (!query.has("entrypoint") || r.entrypoint === query.get("entrypoint")) &&
      (!query.has("outcome") || query.get("outcome") === r.outcome) &&
      (!query.has("consumptionKeyId") ||
        query.get("consumptionKeyId") === r.consumptionKeyId) &&
      (!query.has("apiProvider") ||
        query.get("apiProvider") === r.requestedApiProvider) &&
      (!query.has("messageId") || query.get("messageId") === r.messageId)
  );
  const users = all
    .filter((id) => data.some((r) => r.userId === id))
    .map((userId) => ({
      userId,
      summary: summary(data.filter((r) => r.userId === userId))
    }));
  return {
    enabled: true,
    scope,
    view,
    model,
    snapshotAt: Date.now(),
    startedAt: loaded - 3610000,
    summary: summary(data),
    active: 0,
    peak: data.length ? 6 : 0,
    coverage: {
      missingUser: false,
      modelLimit: preview === "partial",
      missedUsers: 0,
      missedPairs: 0
    },
    retention: {
      retained: scopeRows.length,
      evicted: preview === "partial" ? 17 : 0,
      oldestAt: scopeRows.at(-1)?.finishedAt,
      latestAt: scopeRows[0]?.finishedAt
    },
    users: view === "users" ? users : [],
    recent:
      view === "recent"
        ? (allHistory ? list : list.slice(from, from + pageSize)).map(visible)
        : [],
    nextCursor:
      view === "recent" && from + pageSize < list.length
        ? String(from + pageSize)
        : undefined
  };
}
function summary(rows: Call[]): Summary {
  const done = rows.filter((r) => r.outcome === "completed");
  const finished = rows.length;
  const text = rows.filter((r) => r.firstTextMs != null);
  const count = (predicate: (row: Call) => unknown) => rows.filter(predicate).length;
  const submitted = count((r) => r.submitted);
  function totals(source: Call[]) {
    function field(name: keyof Call["tokens"]) {
      const values = source.map((r) => r.tokens[name]).filter((v) => v != null);
      return { total: values.reduce((a, b) => a + b, 0), samples: values.length };
    }
    return {
      input: field("input"),
      output: field("output"),
      cacheRead: field("cacheRead"),
      cacheCreation: field("cacheCreation")
    };
  }
  return {
    started: finished,
    finished,
    submitted,
    admitted: count((r) => r.messageId),
    bound: count((r) => r.workerId),
    upstream: count((r) => r.upstreamStatus),
    verified: done.length,
    terminal: done.length,
    outcomes: Object.fromEntries(
      outcomes.map((o) => [o, count((r) => r.outcome === o)])
    ) as Record<Outcome, number>,
    independent: count((r) => r.selection === "independent"),
    initial: count((r) => r.selection === "initial"),
    reused: count((r) => r.selection === "reused"),
    borrowed: count((r) => r.selection === "borrowed"),
    unattributed: count((r) => !r.model),
    tokenOverflows: 0,
    successRate: finished ? done.length / finished : null,
    admissionRate: finished ? count((r) => r.messageId) / finished : null,
    submittedCompletionRate: submitted ? done.length / submitted : null,
    averageMs: done.length
      ? done.reduce((v, r) => v + r.durationMs, 0) / done.length
      : null,
    averageFirstTextMs: text.length
      ? text.reduce((v, r) => v + (r.firstTextMs ?? 0), 0) / text.length
      : null,
    firstTextSamples: text.length,
    tokens: totals(done),
    partialTokens: totals(rows.filter((r) => r.outcome !== "completed"))
  };
}
