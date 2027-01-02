import { z } from "zod";
import { WorkspaceApiError } from "../shared/api";
import {
  trim,
  freePrice,
  consumptionRate,
  componentAmount,
  availablePoints,
  sumPoints,
  units,
  type Price
} from "../shared/pricing";
import type { PersonalKey } from "../consumption/keys";
import type { Call } from "../usage/usage";
import type { SavedGroup } from "./groups";

const revision = z.number().int().positive();
const limit = z
  .string()
  .regex(/^(0|[1-9]\d{0,17})(\.\d{1,6})?$/)
  .nullish();
const settings = z.strictObject({
  name: z.string().trim().min(1).max(64),
  dailyLimitPoints: limit,
  totalLimitPoints: limit,
  maxConcurrency: z.number().int().min(1).max(1024).nullish(),
  expiresAt: z.iso
    .datetime()
    .refine((s) => Date.parse(s) > Date.now())
    .nullish()
});
const edit = z.strictObject({ revision });
const actions = {
  create: settings.extend({ groupIdentity: z.uuid(), authorization: z.string() }),
  configure: settings.partial().extend({ revision }),
  enabled: edit.extend({ enabled: z.boolean() }),
  reset: edit,
  revoke: edit,
  restore: edit.extend({ authorization: z.string() })
};
export function checkFixedWrite(path: string, body: Record<string, unknown>) {
  const action =
    path === "/keys"
      ? "create"
      : path.match(
          /^\/keys\/[a-f0-9-]+\/(configure|enabled|reset|revoke|restore)$/
        )?.[1];
  if (!action || !actions[action as keyof typeof actions].safeParse(body).success)
    throw new WorkspaceApiError("invalid_request", 400);
}

export const simulationSchema = z.strictObject({
  requestId: z.uuid(),
  groupIdentity: z.uuid(),
  keyId: z.uuid(),
  model: z.string(),
  channel: z.string(),
  entry: z.enum(["responses", "native", "desktop"]),
  outcome: z.enum(["complete", "rejected", "timeout", "disconnect", "unmetered"])
});
export type Simulation = z.infer<typeof simulationSchema>;
export const sampleTokens = {
  input: 8928,
  output: 58,
  cacheRead: 6400,
  cacheCreation: 0
};

type Totals = { day: string; daily: string; total: string };
const today = () => new Date().toISOString().slice(0, 10);

// The two concurrent limits are independent of wallet charging. Keep in-flight holds
// out of the tab snapshot and release the exact ticket taken on entry.
export function createMeter() {
  const usage = new Map<string, Totals>();
  const wallets = new Map<string, string>();
  const active = new Map<string, number>();
  const holds = new Map<
    string,
    { user: string; keyId: string; amount: string; video?: boolean }
  >();
  const slot = (user: string, group: string) => user + "/" + group;
  function spend(keyId: string) {
    const s = usage.get(keyId);
    return {
      totalPoints: s?.total ?? "0",
      dailyPoints: s?.day === today() ? s.daily : "0"
    };
  }
  function pending(user: string, id?: string, video?: boolean) {
    return sumPoints(
      [...holds.values()]
        .filter(
          (t) =>
            t.user === user &&
            (!id || id === t.keyId) &&
            (video == null || !!t.video === video)
        )
        .map((t) => t.amount)
    );
  }
  function balance(user: string) {
    const settledPoints = availablePoints("100", wallets.get(user) ?? "0");
    const pendingPoints = pending(user, undefined, false),
      heldPoints = pending(user, undefined, true);
    return {
      currency: "POINTS",
      settledPoints,
      pendingPoints,
      availablePoints: availablePoints(
        settledPoints,
        sumPoints([pendingPoints, heldPoints])
      ),
      heldPoints,
      reconciling: false
    };
  }
  function checkBalance(user: string, key: PersonalKey, amount: string) {
    const { dailyPoints, totalPoints } = spend(key.keyId);
    if (units(amount) > 0n) {
      const next = units(pending(user, key.keyId)) + units(amount);
      if (
        key.dailyLimitPoints &&
        units(dailyPoints) + next > units(key.dailyLimitPoints)
      )
        throw new WorkspaceApiError("key_daily_limit_reached", 429);
      if (
        key.totalLimitPoints &&
        units(totalPoints) + next > units(key.totalLimitPoints)
      )
        throw new WorkspaceApiError("key_total_limit_reached", 429);
      if (units(balance(user).availablePoints) < units(amount))
        throw new WorkspaceApiError("preview_low_balance", 409);
    }
  }
  // Only a wallet preview. Closing its owning view releases it without admitting a task.
  function reserveVideo(
    user: string,
    key: PersonalKey,
    amount: string,
    signal: AbortSignal
  ) {
    signal.throwIfAborted();
    const ticket = "video/" + key.keyId;
    if (holds.has(ticket)) throw new WorkspaceApiError("revision_conflict", 409);
    checkBalance(user, key, amount);
    const hold = { user, keyId: key.keyId, amount, video: true };
    holds.set(ticket, hold);
    signal.addEventListener(
      "abort",
      () => {
        if (holds.get(ticket) === hold) holds.delete(ticket);
      },
      { once: true }
    );
  }
  function enter(
    user: string,
    group: SavedGroup,
    key: PersonalKey,
    price: Price,
    tokens: PreviewCall["tokens"]
  ) {
    const bucket = slot(user, group.groupIdentity),
      count = active.get(bucket) ?? 0;
    if (count >= (group.userConcurrency ?? 4))
      throw new WorkspaceApiError("group_concurrency_limit", 429);
    const amount = group.chargeCredits
      ? amountFor(price, group.multiplier!, tokens)
      : "0";
    if (amount == null) throw new WorkspaceApiError("missing_group_price", 409);
    checkBalance(user, key, amount);
    const ticket = crypto.randomUUID();
    active.set(bucket, count + 1);
    holds.set(ticket, { user, keyId: key.keyId, amount });
    return (row: PreviewCall) => {
      if (!holds.delete(ticket)) return;
      const left = (active.get(bucket) ?? 1) - 1;
      if (left) active.set(bucket, left);
      else active.delete(bucket);
      const result = estimate(row);
      if (!("debitedPoints" in result) || !result.debitedPoints) return;
      const debit = result.debitedPoints;
      const prior = spend(key.keyId);
      usage.set(key.keyId, {
        day: today(),
        daily: sumPoints([prior.dailyPoints, debit]),
        total: sumPoints([prior.totalPoints, debit])
      });
      wallets.set(user, sumPoints([wallets.get(user) ?? "0", debit]));
    };
  }
  function reset() {
    usage.clear();
    wallets.clear();
    active.clear();
    holds.clear();
  }
  function snapshot() {
    return { usage: [...usage], wallets: [...wallets] };
  }
  function restore(value?: ReturnType<typeof snapshot>) {
    reset();
    for (const [id, v] of value?.wallets ?? []) wallets.set(id, v);
    for (const [id, v] of value?.usage ?? []) usage.set(id, v);
  }
  return {
    enter,
    reserveVideo,
    reserved: (user: string, id: string) => pending(user, id, true),
    balance,
    spend,
    active: (user: string, identity: string) => active.get(slot(user, identity)) ?? 0,
    reset,
    snapshot,
    restore
  };
}
export type PreviewCall = Call & {
  quote?: {
    chargeCredits?: boolean;
    groupId: string;
    groupIdentity: string;
    groupName: string;
    multiplier: string;
    price: Price;
  };
};

// Only calls admitted in this preview carry a price snapshot. Never reprice old samples.
export function amountFor(price: Price, multiplier: string, tokens: Call["tokens"]) {
  if (trim(multiplier) === "0") return "0";
  if (!price.rates) return;
  const parts = (["input", "output", "cacheRead", "cacheWrite"] as const).map((kind) =>
    componentAmount(
      consumptionRate(price.rates?.[kind], multiplier),
      tokens[kind === "cacheWrite" ? "cacheCreation" : kind]
    )
  );
  return parts.every((p) => p != null) ? sumPoints(parts) : undefined;
}
export function estimate({
  quote,
  outcome,
  tokens,
  receiptVerified,
  terminalWritten
}: PreviewCall) {
  if (!quote)
    return {
      price: { revision: 0 },
      consumptionPricing: "legacy",
      pricing: outcome === "rejected" ? "not_applicable" : "unpriced"
    };
  const { price, multiplier } = quote;
  const sample = quote.chargeCredits != null;
  const observed = sample ? tokens : { ...tokens, cacheRead: 0, cacheCreation: 0 };
  const complete =
    outcome === "completed" && (!sample || (receiptVerified && terminalWritten));
  const free = freePrice(price.rates, multiplier);
  const valuePoints = complete ? amountFor(price, "1", observed) : undefined;
  const consumptionPoints = complete
    ? free
      ? "0"
      : amountFor(price, multiplier, observed)
    : undefined;
  const debitStatus = !complete
    ? "not_completed"
    : free
      ? "free"
      : consumptionPoints == null
        ? "unbillable"
        : quote.chargeCredits
          ? "charged"
          : "observation_only";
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
    chargeCredits: !!quote.chargeCredits,
    debitStatus,
    debitedPoints: debitStatus === "charged" ? consumptionPoints : undefined,
    consumptionPricing: complete && free ? "free" : pricing
  };
}
