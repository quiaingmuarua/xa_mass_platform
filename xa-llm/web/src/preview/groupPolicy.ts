import { z } from "zod";
import { estimate } from "./meter";
import { sumPoints } from "../shared/pricing";
import { WorkspaceApiError } from "../shared/api";
import { modelIds, validId } from "../supply/summary";
import { priceSchema, multiplierSchema, trim, type Price } from "../shared/pricing";
import {
  grants,
  groupModels,
  type GroupDirectory,
  type GroupReview,
  type FixedGroup
} from "../consumption/groups";
import type { ConsumptionGroup } from "../consumption/keys";
import { previewPrice, previewReference } from "./library";
import type { Demo } from "./data";
import type { Reference } from "../reference/catalog";

const id = z.string().refine(validId);
const list = z.array(z.string()).refine((v) => new Set(v).size === v.length);
const draft = z.strictObject({
  id,
  revision: z.number().int().nonnegative(),
  enabled: z.boolean(),
  name: z.string().trim().min(1).max(64),
  description: z.string().max(180),
  multiplier: multiplierSchema,
  userConcurrency: z.number().int().min(1).max(1024),
  chargeCredits: z.boolean(),
  routes: z.record(
    id,
    z.strictObject({
      channel: id,
      scope: z.enum(["all", "selected"]),
      models: list,
      videoEnabled: z.boolean()
    })
  )
});
const rates = priceSchema.shape.rates.unwrap().unwrap().required();
const edit = z.discriminatedUnion("action", [
  z.strictObject({ action: z.literal("save"), draft }),
  z.strictObject({ action: z.literal("member"), user: z.string(), groups: list }),
  z.strictObject({ action: z.literal("members"), identity: z.uuid(), users: list }),
  z.strictObject({ action: z.literal("delete"), identity: z.uuid() }),
  z.strictObject({
    action: z.literal("price"),
    model: z.string(),
    channel: id,
    rates: rates.refine((v) => v.cacheRead != null && v.cacheWrite != null)
  })
]);
function price(d: Demo, ref: Reference, channel: string, model: string): Price {
  return (
    d.groups.channelPrice(channel, model) ??
    previewPrice(
      ref,
      d.data.value.directory.actualModels[model]?.modelProvider ?? "",
      model
    )
  );
}
export async function memberAccess(d: Demo, user: string) {
  const ref = await previewReference();
  const official: Record<string, Price> = Object.create(null);
  const groups = d.groups.groupsFor(user).map((g): ConsumptionGroup => {
    const channels = d.groups.choicesFor(user, g);
    const prices: Record<string, Price> = Object.create(null);
    for (const [id, c] of Object.entries(channels))
      for (const m of Object.keys(c.models))
        if (!c.modelsByProtocol?.seedance?.includes(m)) {
          prices[m] = price(d, ref, id, m);
          official[m] ??= previewPrice(ref, c.models[m], m);
        }
    const pending = d.groups.held(user, g.groupIdentity).map((change) => ({
      ...change,
      models: Object.entries(channels[change.to]?.models ?? {})
        .filter(([, maker]) => maker === change.maker)
        .map(([m]) => m),
      affected: d.groups
        .keysFor(user, g.groupIdentity)
        .filter((k) => k.groupState !== "restore").length
    }));
    return {
      groupIdentity: g.groupIdentity,
      name: g.name,
      enabled: g.enabled,
      chargeCredits: !!g.chargeCredits,
      userConcurrency: g.userConcurrency!,
      active: d.meter.active(user, g.groupIdentity),
      multiplier: g.multiplier!,
      channels,
      prices,
      pending
    };
  });
  const own = d.records.value.filter((c) => c.userId === user);
  const date = new Date().toISOString().slice(0, 10);
  const calls = own.filter(
    (c) => new Date(c.finishedAt).toISOString().slice(0, 10) === date
  );
  const debits = calls.flatMap((c) => {
    const v = estimate(c);
    return "debitedPoints" in v && v.debitedPoints ? [v.debitedPoints] : [];
  });
  const summary = own.length
    ? {
        recent: [...new Set(own.flatMap((c) => c.model ?? []))].slice(0, 4),
        today: calls.length,
        paid: sumPoints(debits),
        balance: d.meter.balance(user).availablePoints
      }
    : undefined;
  return {
    groups,
    official,
    summary,
    authorization: d.authorization(user),
    revision: d.groups.version
  };
}
type Eligible = (id: string) => string;
function directory(d: Demo, ref: Reference, eligibility: Eligible): GroupDirectory {
  const dir = d.data.value.directory;
  const users = d.groupUsers.map((u) => ({
    ...u,
    eligible: eligibility(u.id) === "eligible",
    groups: d.groups.groupsFor(u.id).map((g) => g.groupIdentity),
    keys: Object.fromEntries(
      d.keyGroups.map((g) => [
        g.groupIdentity,
        d.groups.keysFor(u.id, g.groupIdentity).length
      ])
    )
  }));
  const prices: Record<string, Price> = {};
  for (const [id, c] of Object.entries(dir.apiProviders))
    for (const m of modelIds(c))
      if (dir.actualModels[m]?.kind !== "video")
        prices[id + "/" + m] = price(d, ref, id, m);
  return {
    revision: d.groups.version,
    definitionRevision: dir.revision,
    groups: d.keyGroups as FixedGroup[],
    users,
    prices
  };
}
const fail = (code = "invalid_request"): never => {
  throw new WorkspaceApiError(code, 409);
};
function prepare(d: Demo, op: z.infer<typeof edit>, eligibility: Eligible) {
  const groups = d.groups,
    dir = d.data.value.directory;
  const r: GroupReview = {
    title: "",
    added: [],
    removed: [],
    prices: [],
    switches: [],
    users: 0,
    keys: 0,
    confirmations: 0,
    confirmation: ""
  };
  let apply: () => void;
  const find = (identity: string) =>
    d.keyGroups.find((g) => g.groupIdentity === identity) ?? fail("group_unavailable");
  const members = (identity: string) =>
    d.groupUsers.filter((u) => groups.groupFor(u.id, identity));
  if (op.action === "save") {
    const g = op.draft;
    const prior = d.keyGroups.find((v) => v.id === g.id);
    const reviewed = groups.reviewGroup({
      ...g,
      defaults: {},
      channels: {},
      recommended: false
    });
    r.title = (prior ? "修改" : "创建") + "「" + g.name + "」";
    const before = groupModels(prior, dir),
      after = groupModels({ ...g, channels: {}, defaults: {} }, dir);
    r.added = after.filter((m) => !before.includes(m));
    r.removed = before.filter((m) => !after.includes(m));
    r.prices = before.filter(
      (m) =>
        after.includes(m) &&
        (trim(prior!.multiplier!) !== trim(g.multiplier) ||
          prior!.chargeCredits !== g.chargeCredits ||
          reviewed.switches.some((s) => s.maker === dir.actualModels[m]?.modelProvider))
    );
    r.switches = reviewed.switches;
    r.users = reviewed.impact.bound;
    r.keys = reviewed.impact.boundKeys;
    r.confirmations = reviewed.confirmations;
    apply = reviewed.commit;
  } else if (op.action === "delete") {
    const g = find(op.identity);
    if (
      members(op.identity).length ||
      d.groupUsers.some((u) => groups.keysFor(u.id, op.identity).length)
    )
      fail("group_bound");
    r.title = "删除「" + g.name + "」";
    apply = () => {
      groups.directory.value = d.keyGroups.filter((v) => v !== g);
      groups.keyChanged();
    };
  } else if (op.action === "price") {
    if (
      !modelIds(dir.apiProviders[op.channel]).includes(op.model) ||
      dir.actualModels[op.model]?.kind === "video"
    )
      fail();
    r.title = "调整 " + op.channel + " 的型号基价";
    r.prices = [op.model];
    const affected = new Set<string>();
    for (const g of d.keyGroups)
      if (
        grants(g, dir).some(
          (v) => v.channel === op.channel && v.active.includes(op.model)
        )
      ) {
        for (const u of members(g.groupIdentity)) {
          affected.add(u.id);
          r.keys += groups.keysFor(u.id, g.groupIdentity).length;
        }
      }
    r.users = affected.size;
    apply = () => {
      groups.priceChanged(op.channel, op.model, op.rates);
    };
  } else {
    const changes = new Map<string, string[]>();
    if (op.action === "member") {
      if (!groups.managed(op.user)) fail();
      op.groups.forEach(find);
      r.title = "修改 " + op.user + " 的消费组";
    } else {
      r.title = "修改「" + find(op.identity).name + "」成员";
      if (op.users.some((u) => !groups.managed(u))) fail();
    }
    for (const u of d.groupUsers) {
      if (op.action === "member" && u.id !== op.user) continue;
      const before = groups.groupsFor(u.id).map((g) => g.groupIdentity);
      const after =
        op.action === "member"
          ? op.groups
          : op.users.includes(u.id)
            ? [...new Set([...before, op.identity])]
            : before.filter((i) => i !== op.identity);
      const added = after.filter((i) => !before.includes(i)),
        removed = before.filter((i) => !after.includes(i));
      if (
        added.length &&
        (eligibility(u.id) !== "eligible" || added.some((i) => !find(i).enabled))
      )
        fail("channel_denied");
      if (!added.length && !removed.length) continue;
      const label = (i: string) =>
        op.action === "member" ? find(i).name : u.name + " (" + u.id + ")";
      r.added.push(...added.map(label));
      r.removed.push(...removed.map(label));
      for (const i of [...added, ...removed]) r.keys += groups.keysFor(u.id, i).length;
      changes.set(u.id, after);
    }
    r.users = changes.size;
    apply = () => {
      for (const [u, ids] of changes) groups.setMembership(u, ids);
    };
  }
  return { review: r, apply };
}

// Retain only the last reviewed command per operator, never persist the confirmation.
export function createGroupPolicy(d: Demo) {
  const pending = new Map<string, { confirmation: string; command: string }>();
  return async (
    user: string,
    eligibility: Eligible,
    review: boolean,
    body?: Record<string, unknown>
  ) => {
    if (!body && !review) return directory(d, await previewReference(), eligibility);
    if (
      !body ||
      body.revision !== d.groups.version ||
      body.definitionRevision !== d.data.value.directory.revision
    )
      fail("revision_conflict");
    const parsed = edit.safeParse(body!.change);
    if (!parsed.success) throw new WorkspaceApiError("invalid_request", 400);
    const { review: impact, apply } = prepare(d, parsed.data, eligibility);
    const command = JSON.stringify([
      body!.revision,
      body!.definitionRevision,
      parsed.data,
      impact
    ]);
    if (review) {
      const confirmation = crypto.randomUUID();
      pending.set(user, { command, confirmation });
      return { ...impact, confirmation };
    }
    const expected = pending.get(user);
    if (
      !expected ||
      body!.confirmation !== expected.confirmation ||
      command !== expected.command
    )
      fail("revision_conflict");
    pending.delete(user);
    apply();
    return { saved: true };
  };
}
