import type { Call, UsagePage, UsageResult } from "./usage";

function validCount(value: number | null): value is number {
  return value != null && value >= 0 && Number.isSafeInteger(value);
}

// Messages counts uncached input, writes and reads separately. Missing fields
// are unknown, so both sides of the fraction must use the same complete rows.
export function cacheInput({ tokens }: Call) {
  const { input, cacheRead, cacheCreation } = tokens;
  if (!validCount(input) || !validCount(cacheRead) || !validCount(cacheCreation))
    return;
  const total = input + cacheRead + cacheCreation;
  if (!Number.isSafeInteger(total)) return;
  return { total, read: cacheRead, ratio: total ? cacheRead / total : null };
}

export function outputSpeed(call: Call) {
  const output = call.tokens.output;
  if (
    call.outcome !== "completed" ||
    !validCount(output) ||
    !(call.durationMs > 0) ||
    !Number.isFinite(call.durationMs)
  )
    return;
  const speed = (output * 1000) / call.durationMs;
  return Number.isFinite(speed) ? speed : undefined;
}

export function speedLabel(speed?: number) {
  return speed == null
    ? "—"
    : speed.toLocaleString("en-US", {
        minimumFractionDigits: 1,
        maximumFractionDigits: 1
      });
}

export function recentMetrics(rows: Call[]) {
  const delays: number[] = [],
    speeds: number[] = [];
  let completed = 0,
    input = 0,
    read = 0,
    cacheSamples = 0,
    readSamples = 0,
    hits = 0;
  for (const row of rows) {
    if (row.outcome !== "completed") continue;
    completed++;
    const first = row.firstTextMs;
    if (
      row.streaming === true &&
      first != null &&
      Number.isFinite(first) &&
      first >= 0 &&
      first <= row.durationMs
    )
      delays.push(first);
    const speed = outputSpeed(row);
    if (speed != null) speeds.push(speed);
    if (validCount(row.tokens.cacheRead)) {
      readSamples++;
      if (row.tokens.cacheRead > 0) hits++;
    }
    const cache = cacheInput(row);
    if (cache?.total && Number.isSafeInteger(input + cache.total)) {
      read += cache.read;
      input += cache.total;
      cacheSamples++;
    }
  }
  delays.sort((a, b) => a - b);
  speeds.sort((a, b) => a - b);
  const mid = Math.floor(speeds.length / 2);
  return {
    total: rows.length,
    completed,
    success: rows.length ? completed / rows.length : null,
    p90: delays[Math.ceil(delays.length * 0.9) - 1],
    textSamples: delays.length,
    median: !speeds.length
      ? undefined
      : speeds.length % 2
        ? speeds[mid]
        : (speeds[mid - 1] + speeds[mid]) / 2,
    speedSamples: speeds.length,
    input,
    read,
    cacheSamples,
    cacheRatio: input ? read / input : null,
    hits,
    readSamples
  };
}

// Usage cursors already bind identity, filters and the Runtime generation.
// Read each page once. Use the same bounded set for analysis and local paging.
export async function readRecent(
  query: URLSearchParams,
  signal: AbortSignal,
  load: (params: URLSearchParams) => Promise<UsageResult>
) {
  const params = new URLSearchParams(query);
  params.set("limit", "100");
  const first = await load(params);
  if (!first.enabled) return first;
  const recent: Call[] = [];
  let page: UsagePage = first;
  const cursors = new Set<string>();
  for (;;) {
    signal.throwIfAborted();
    if (
      page.view !== "recent" ||
      page.scope !== query.get("scope") ||
      page.startedAt !== first.startedAt ||
      (page.model ?? "") !== (query.get("model") ?? "")
    )
      throw new Error("用量范围已变化，请刷新");
    for (const call of page.recent) {
      if (recent.length && call.sequence >= recent[recent.length - 1].sequence)
        throw new Error("调用列表顺序已变化，请刷新");
      recent.push(call);
    }
    if (!page.nextCursor) break;
    // At most 1,000 retained global calls, 100 per request.
    if (cursors.size >= 9 || !page.recent.length || cursors.has(page.nextCursor))
      throw new Error("调用分页异常，请刷新");
    cursors.add(page.nextCursor);
    params.set("cursor", page.nextCursor);
    const next = await load(params);
    if (!next.enabled) return next;
    page = next;
  }
  return { ...first, recent, nextCursor: undefined };
}
