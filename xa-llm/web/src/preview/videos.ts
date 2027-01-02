import { z } from "zod";
import { WorkspaceApiError } from "../shared/api";
import { componentAmount, consumptionRate, trim, sumPoints } from "../shared/pricing";
import { videoPresets, type VideoTask, type VideoQuote } from "../shared/video";
import type { createMeter } from "./meter";
import type { Demo } from "./data";
import type { PersonalKey } from "../consumption/keys";

export const videoModel = "doubao-seedance-2-0-fast-260128";
const spec = z.object({
  model: z.literal(videoModel),
  duration: z.union([z.literal(4), z.literal(8)]),
  resolution: z.enum(["480p", "720p"]),
  ratio: z.enum(["16:9", "9:16", "1:1"]),
  content: z.tuple([z.object({ type: z.literal("text"), text: z.string().optional() })])
});
export function reviewVideo(
  demo: Demo,
  user: string,
  keyId: string | undefined,
  body: Record<string, unknown>
) {
  const key = (demo.consumer(user, "/keys") as PersonalKey[]).find(
    (k) => k.keyId === keyId
  );
  const group = demo.groups.groupFor(user, key?.groupIdentity);
  if (
    !group?.enabled ||
    !group.channels.video?.videoEnabled ||
    !demo
      .choicesFor(user, group)
      .video?.modelsByProtocol?.seedance?.includes(videoModel) ||
    key?.assignments.ByteDance !== "video" ||
    key.enabled === false ||
    key.expired ||
    (key.groupState && key.groupState !== "active") ||
    (key.effectiveAssignments && key.effectiveAssignments.ByteDance !== "video")
  )
    throw new WorkspaceApiError("key_required", 403);
  const input = spec.safeParse(body);
  if (!input.success || body.draft || (!demo.fixedGroups && group.chargeCredits))
    throw new WorkspaceApiError("video_price_unavailable", 503);
  const { duration, resolution, ratio } = input.data;
  const available = videoPresets(
    demo.data.value.directory.actualModels[videoModel]?.profile
  );
  if (
    !available.resolutions.includes(resolution) ||
    !available.ratios.includes(ratio) ||
    !available.durations.includes(duration)
  )
    throw new WorkspaceApiError("video_price_unavailable", 503);
  const pixels =
    resolution === "480p" ? (ratio === "1:1" ? 640 * 640 : 864 * 496) : 1280 * 720;
  const tokens = Math.ceil(((duration * 24 + 1) * pixels) / 1024);
  const multiplier = group.channels.video.multiplier;
  const mode =
    trim(multiplier) === "0"
      ? "free"
      : group.chargeCredits
        ? "paid"
        : "observation_only";
  const quote: VideoQuote = {
    version: [
      demo.authorization(user),
      key.keyId,
      key.revision,
      resolution,
      ratio,
      duration
    ].join("/"),
    upstreamModel: videoModel,
    currency: "CNY",
    resolution,
    ratio,
    videoInput: false,
    draft: false,
    inputSecondsLimit: 0,
    outputSecondsLimit: duration,
    automaticDuration: false,
    pixels,
    minimumTokens: 0,
    estimatedTokens: tokens,
    unitPricePoints: "37",
    groupName: group.name,
    groupIdentity: group.groupIdentity,
    multiplier,
    mode,
    reservedPoints:
      mode === "paid"
        ? componentAmount(consumptionRate("37", multiplier), tokens)!
        : "0"
  };
  return { key, quote, limit: group.userConcurrency ?? 2 };
}

type Task = {
  owner: string;
  fingerprint: string;
  row: VideoTask;
  finish: "failed" | "expired" | "succeeded";
};

export function createVideoTasks(meter: ReturnType<typeof createMeter>) {
  const tasks = new Map<string, Task>();
  const pending = new Set<Task>();
  function finish(task: Task, status: Task["finish"] | "cancelled", at: number) {
    if (!pending.delete(task)) return;
    const row = task.row,
      q = row.quote!;
    // Independent simulated usage. Never use the reservation as a settlement.
    const tokens =
      status === "succeeded"
        ? Math.floor((q.pixels * q.outputSecondsLimit * 24) / 1024 / 1000) * 1000
        : 0;
    const amount = componentAmount(
      consumptionRate(q.unitPricePoints!, q.multiplier),
      tokens
    )!;
    const debit = q.mode === "paid" && tokens ? amount : "0";
    meter.settleVideo(row.id, debit);
    row.status = status;
    row.finishedAt = at;
    row.updatedAt = Math.floor(at / 1000);
    row.billing = !tokens ? "released" : q.mode === "paid" ? "settled" : q.mode;
    if (tokens) row.totalTokens = row.completionTokens = tokens;
    row.receipt = {
      status: row.billing,
      recordedAt: at,
      debitedPoints: debit,
      valuePoints: componentAmount(q.unitPricePoints!, tokens),
      consumptionPoints: amount
    };
  }
  function advance() {
    const now = Date.now();
    for (const task of pending) {
      const row = task.row;
      if (now >= row.submittedAt + 6000)
        finish(task, task.finish, row.submittedAt + 6000);
      else if (now >= row.submittedAt + 2000) {
        row.status = "running";
        row.updatedAt = row.createdAt + 2;
      }
    }
  }
  function find(user: string, id: string, global = false) {
    const task = tasks.get(id);
    if (!task || (!global && task.owner !== user))
      throw new WorkspaceApiError("not_found", 404);
    return task;
  }
  async function submit(
    demo: Demo,
    user: string,
    keyId: string | undefined,
    body: Record<string, unknown>,
    signal: AbortSignal
  ) {
    if (!demo.fixedGroups || !z.uuid().safeParse(body.requestId).success)
      throw new WorkspaceApiError("invalid_video_request", 400);
    const specInput = spec.safeParse(body);
    const prompt = specInput.success && specInput.data.content[0].text;
    if (!prompt || !prompt.trim() || new TextEncoder().encode(prompt).length > 4096)
      throw new WorkspaceApiError("invalid_video_request", 400);
    const id = "cgt-" + String(body.requestId).replaceAll("-", "").toLowerCase();
    const bytes = new TextEncoder().encode(
      JSON.stringify([id, keyId, body.version, specInput.data])
    );
    const fingerprint = Array.from(
      new Uint8Array(await crypto.subtle.digest("SHA-256", bytes))
    ).join("-");
    signal.throwIfAborted();
    if (tasks.has(id)) {
      const old = find(user, id);
      if (old.fingerprint !== fingerprint)
        throw new WorkspaceApiError("revision_conflict", 409);
      return old.row;
    }
    advance();
    const { quote, key, limit } = reviewVideo(demo, user, keyId, body);
    if (quote.version !== body.version)
      throw new WorkspaceApiError("revision_conflict", 409);
    if (
      [...pending].filter(
        (t) => t.owner === user && t.row.quote?.groupIdentity === quote.groupIdentity
      ).length >= limit
    )
      throw new WorkspaceApiError("group_concurrency_limit", 429);
    const now = Date.now();
    const row: VideoTask = {
      id,
      model: videoModel,
      keyId: key.keyId,
      channel: "video",
      status: "queued",
      submittedAt: now,
      createdAt: Math.floor(now / 1000),
      updatedAt: Math.floor(now / 1000),
      lateEvidence: false,
      deleted: false,
      details: {
        duration: quote.outputSecondsLimit,
        ratio: quote.ratio,
        resolution: quote.resolution,
        generate_audio: false
      },
      quote,
      billing: quote.mode === "paid" ? "reserved" : quote.mode
    };
    const task: Task = {
      row,
      owner: user,
      fingerprint,
      finish:
        body.scenario === "failed"
          ? "failed"
          : body.scenario === "expired"
            ? "expired"
            : "succeeded"
    };
    meter.reserveVideo(id, user, key, quote.reservedPoints);
    tasks.set(id, task);
    pending.add(task);
    return row;
  }
  function cancel(user: string, id: string) {
    advance();
    const task = find(user, id);
    if (task.row.status !== "queued")
      throw new WorkspaceApiError("video_state_changed", 409);
    finish(task, "cancelled", Date.now());
    return task.row;
  }
  function read(user: string, pathname: string, q: URLSearchParams, host: string) {
    const global = q.get("scope") === "global";
    const present = ({ owner, row }: Task) =>
      global ? { ...row, userId: owner, host, instance: "video-01" } : row;
    const id = pathname.split("/")[3];
    if (id) {
      const task = find(user, id, global);
      if (pathname.endsWith("/media")) return {};
      return present(task);
    }
    const items = [...tasks.values()]
      .reverse()
      .filter((t) => global || t.owner === user)
      .map(present)
      .filter((row) =>
        Object.entries({
          model: row.model,
          key: row.keyId,
          status: row.status,
          billing: row.billing,
          host: row.host,
          instance: row.instance
        }).every(([key, value]) => !q.has(key) || q.get(key) === value)
      );
    const offset = Math.max(0, (Number(q.get("page")) || 1) - 1) * 25;
    return {
      canWaive: false,
      total: items.length,
      items: items.slice(offset, offset + 25)
    };
  }
  function summary(user: string, [start, end]: number[]) {
    const done = [...tasks.values()].filter(
      (t) =>
        t.owner === user &&
        t.row.finishedAt != null &&
        t.row.finishedAt >= start &&
        t.row.finishedAt < end
    );
    return {
      count: done.length,
      debitedPoints: sumPoints(done.map((t) => t.row.receipt!.debitedPoints))
    };
  }
  function restore(saved?: Task[]) {
    tasks.clear();
    pending.clear();
    for (const task of saved ?? []) {
      tasks.set(task.row.id, task);
      if (!task.row.receipt) pending.add(task);
    }
    advance();
  }
  return {
    advance,
    submit,
    cancel,
    read,
    summary,
    restore,
    snapshot: () => [...tasks.values()]
  };
}
