import { z } from "zod";
import { chatSessionKey } from "../chat/session";
import { consumptionGroupsKey } from "../shared/context";
import { assigned, supports, type NativeProtocol } from "./access";
import {
  computed,
  inject,
  onBeforeUnmount,
  ref,
  provide,
  type InjectionKey
} from "vue";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { grantedModels } from "../shared/protocols";
import { validId, validModel } from "../supply/summary";
import {
  multiplierSchema,
  priceSchema,
  consumptionRate,
  freePrice,
  units,
  type Price
} from "../shared/pricing";

const id = z.string().refine(validId);
const revision = z.number().int().nonnegative();
export const personal = z.strictObject({
  keyId: z.string().uuid(),
  name: z.string().max(64),
  createdAt: z.string(),
  revision,
  enabled: z.boolean().optional(),
  expired: z.boolean().optional(),
  expiresAt: z.string().nullish(),
  dailyLimitPoints: z.string().nullish(),
  totalLimitPoints: z.string().nullish(),
  maxConcurrency: z.number().int().min(1).max(1024).nullish(),
  secretRevision: revision.optional(),
  secretResetAt: z.string().nullish(),
  spend: z
    .strictObject({
      trackingSince: z.string().nullish(),
      reportingDay: z.string(),
      reportingZone: z.string(),
      dailyPoints: z.string().nullish(),
      reservedPoints: z.string().optional(),
      totalPoints: z.string().nullish(),
      activeCalls: revision,
      lastUsedAt: z.string().nullish(),
      available: z.boolean()
    })
    .optional(),
  unavailable: z.array(id).optional(),
  effectiveAssignments: z.record(id, id).optional(),
  assignments: z.record(id, id)
});
export const issued = z.strictObject({
  key: personal,
  token: z.string().regex(/^xllm_[\w-]{43}$/)
});
export const groupKey = personal.extend({
  groupIdentity: z.uuid(),
  groupName: z.string(),
  groupState: z.enum(["active", "removed", "disabled", "restore"])
});
export const groupIssued = issued.extend({ key: groupKey });
const channels = z.record(
  id,
  z
    .strictObject({
      displayName: z.string(),
      multiplier: multiplierSchema,
      protocol: z
        .enum(["anthropic_messages", "seedance", "openai_responses"])
        .optional(),
      modelsByProtocol: grantedModels.optional(),
      videoDeleteSupported: z.boolean().optional(),
      videoDraftModels: z.array(z.string().refine(validModel)).optional(),
      models: z.record(z.string().refine(validModel), id)
    })
    .refine((c) => {
      if (!c.modelsByProtocol) return true;
      const models = new Set(Object.values(c.modelsByProtocol).flat());
      return (
        models.size === Object.keys(c.models).length &&
        Object.keys(c.models).every((m) => models.has(m))
      );
    })
);
export const accessSchema = z.strictObject({
  groupName: z.string(),
  enabled: z.boolean(),
  channels,
  prices: z.record(z.string().refine(validModel), priceSchema),
  defaults: z.record(id, id),
  authorization: z.string()
});
const groupAccess = z.object({
  groupIdentity: z.string().uuid(),
  name: z.string(),
  enabled: z.boolean(),
  chargeCredits: z.boolean(),
  userConcurrency: revision,
  active: revision,
  multiplier: multiplierSchema,
  channels,
  prices: z.record(z.string(), priceSchema),
  pending: z.array(
    z.object({
      maker: z.string(),
      from: id,
      to: id,
      models: z.array(z.string()),
      affected: revision
    })
  )
});
export type ConsumptionGroup = z.infer<typeof groupAccess>;
const summarySchema = z.object({
  recent: z.array(z.string()),
  today: revision,
  paid: z.string(),
  balance: z.string()
});
const accessGroups = z.strictObject({
  revision,
  authorization: z.string(),
  groups: z.array(groupAccess),
  official: z.record(z.string(), priceSchema),
  summary: summarySchema.optional()
});

export function groupOffers(
  group: ConsumptionGroup,
  model: string,
  protocol?: NativeProtocol,
  channel?: string
) {
  if (!group.enabled) return;
  return Object.entries(group.channels).find(
    ([id, c]) =>
      (!channel || channel === id) &&
      Object.hasOwn(c.models, model) &&
      (!protocol || supports(c, model, protocol))
  )?.[0];
}
export function groupModelsList(group: ConsumptionGroup) {
  return Object.values(group.channels).flatMap((c) => Object.keys(c.models));
}
export function quoteFor(group: ConsumptionGroup, model: string) {
  const channel = groupOffers(group, model);
  const rates = group.prices[model]?.rates;
  const video = !!channel && supports(group.channels[channel], model, "seedance");
  const free = freePrice(rates, group.multiplier);
  const input = consumptionRate(rates?.input, group.multiplier),
    output = consumptionRate(rates?.output, group.multiplier);
  const label = free
    ? "免费"
    : video
      ? "按视频规格计价"
      : input != null && output != null
        ? "输入 " + input + " · 输出 " + output + " 积分 / 百万 Token"
        : "价格待确认";
  return {
    input,
    output,
    free,
    channel,
    label: group.chargeCredits || free ? label : "仅统计 · " + label
  };
}
export function priceRange(groups: ConsumptionGroup[], model: string, video = false) {
  const quotes = groups.map((g) => quoteFor(g, model));
  if (!quotes.length) return "";
  if (quotes.every((q) => q.free)) return "免费";
  if (video) return "按视频规格计价";
  const paid = quotes.filter((q) => !q.free);
  const range = (field: "input" | "output") => {
    const values = paid
      .map((q) => q[field])
      .filter((v) => v != null)
      .sort((a, b) => Number(units(a, 10) - units(b, 10)));
    return values[0] === values.at(-1) ? values[0] : values[0] + "–" + values.at(-1);
  };
  const missing = paid.some((q) => q.input == null || q.output == null);
  return (
    (paid.length !== quotes.length ? "含免费组 · " : "") +
    (missing ? "价格待确认" : "入 " + range("input") + " · 出 " + range("output"))
  );
}
export function pendingMaker(g: ConsumptionGroup, m: string) {
  const channel = groupOffers(g, m);
  return channel && g.pending.some((p) => p.maker === g.channels[channel].models[m]);
}
export function resolution(
  groups: ConsumptionGroup[],
  keys: PersonalKey[],
  model: string,
  protocol: NativeProtocol | undefined,
  group?: string,
  keyId?: string,
  channel?: string
) {
  const offers = groups.filter(
    (g) =>
      (!group || g.groupIdentity === group) &&
      groupOffers(g, model, protocol, channel) &&
      !pendingMaker(g, model)
  );
  const byGroup = new Map(offers.map((g) => [g.groupIdentity, g.channels]));
  const matches = keys.filter((k) => {
    const channels = k.groupIdentity && byGroup.get(k.groupIdentity);
    return channels && eligible(k, channels, model);
  });
  const key = keyId
    ? matches.find((k) => k.keyId === keyId)
    : offers.length === 1 && matches.length === 1
      ? matches[0]
      : undefined;
  return { offers, matches, key, invalid: !!keyId && !key };
}
export function initialChoices(choices: Choices, defaults: Record<string, string>) {
  const options = new Map<string, Set<string>>();
  for (const [id, c] of Object.entries(choices))
    for (const maker of Object.values(c.models)) {
      if (!options.has(maker)) options.set(maker, new Set());
      options.get(maker)!.add(id);
    }
  return Object.fromEntries(
    [...options].map(([maker, ids]) => [
      maker,
      ids.size === 1 ? [...ids][0] : ids.has(defaults[maker]) ? defaults[maker] : ""
    ])
  );
}
export type PersonalKey = z.infer<typeof personal> &
  Partial<Pick<z.infer<typeof groupKey>, "groupIdentity" | "groupName" | "groupState">>;
export type KeySeed = { channel: string; models: string[] };
export type Choices = z.infer<typeof channels>;
export function eligible(key: PersonalKey, choices: Choices, model: string) {
  return Object.entries(assigned(key)).find(
    ([maker, id]) => choices[id]?.models?.[model] === maker
  )?.[1];
}
export function playgroundChannel(key: PersonalKey, choices: Choices, model: string) {
  const channel = eligible(key, choices, model);
  return channel &&
    (supports(choices[channel], model) ||
      supports(choices[channel], model, "openai_responses"))
    ? channel
    : undefined;
}
function newSnapshot() {
  const fixed = inject(consumptionGroupsKey, false);
  const summary = ref<z.infer<typeof summarySchema>>(),
    official = ref<Record<string, Price>>({});
  const groups = ref<ConsumptionGroup[]>([]),
    revision = ref(0);
  const remembered = new Map<string, string>();
  function remember(client: string, key: PersonalKey) {
    if (!key.groupIdentity) return;
    remembered.set(client + "/" + key.groupIdentity, key.keyId);
    remembered.set(client + "/", key.keyId);
  }
  function recall(client: string, identity = "") {
    return remembered.get(client + "/" + identity);
  }
  const defaults = ref<Record<string, string>>({}),
    authorization = ref("");
  const membership = ref<{ name: string; enabled: boolean }>();
  const prices = ref<Record<string, Price>>({});
  const keys = ref<PersonalKey[]>([]),
    choices = ref<Choices>({});
  let pending: Promise<void> | undefined;
  let reader: AbortSignal | undefined;
  let generation = 0;
  function publishKeys(list: PersonalKey[]) {
    // A read started before the confirmed edit must not replace it.
    generation++;
    pending = undefined;
    keys.value = list;
  }
  function clear() {
    publishKeys([]);
    groups.value = [];
    remembered.clear();
    official.value = {};
    summary.value = undefined;
    choices.value = {};
    prices.value = {};
    membership.value = undefined;
    defaults.value = {};
    authorization.value = "";
  }
  function load(request: (path: string) => Promise<unknown>, signal: AbortSignal) {
    // A departing view's in-flight grants may predate a change to the selected Key.
    if (!pending || reader?.aborted) {
      const id = ++generation;
      reader = signal;
      pending = Promise.all([request("/keys"), request("/consumption")])
        .then(([mine, available]) => {
          const access = fixed
            ? accessGroups.parse(available)
            : accessSchema.parse(available);
          const list = fixed
            ? groupKey.array().parse(mine)
            : personal.array().parse(mine);
          if (id === generation && !signal.aborted) {
            if ("groups" in access) {
              official.value = access.official;
              summary.value = access.summary;
              groups.value = access.groups;
              revision.value = access.revision;
              authorization.value = access.authorization;
              keys.value = list;
              return;
            }
            defaults.value = access.defaults;
            authorization.value = access.authorization;
            keys.value = list;
            choices.value = access.channels;
            prices.value = access.prices;
            membership.value = access.groupName
              ? { name: access.groupName, enabled: access.enabled }
              : undefined;
          }
        })
        .finally(() => {
          if (id === generation) pending = undefined;
        });
    }
    return pending;
  }
  onBeforeUnmount(clear);
  return {
    keys,
    fixed,
    groups,
    revision,
    remember,
    recall,
    summary,
    official,
    choices,
    prices,
    membership,
    defaults,
    authorization,
    load,
    publishKeys,
    clear
  };
}
const snapshot: InjectionKey<ReturnType<typeof newSnapshot>> =
  Symbol("personal consumption");
export function provideKeys() {
  const data = newSnapshot();
  provide(snapshot, data);
  return data;
}
export function useKeys(base: string) {
  const api = useWorkspaceApi();
  const abort = new AbortController();
  const data = inject(snapshot, null) ?? newSnapshot();
  const { keys, fixed, groups } = data;
  const scope = ref("");
  const byIdentity = (id?: string) => groups.value.find((g) => g.groupIdentity === id);
  const chosen = computed(() => byIdentity(scope.value));
  const choices = computed<Choices>(() =>
    fixed ? (chosen.value?.channels ?? {}) : data.choices.value
  );
  const prices = computed(() =>
    fixed ? (chosen.value?.prices ?? {}) : data.prices.value
  );
  const forKey = (key?: PersonalKey) =>
    fixed ? (byIdentity(key?.groupIdentity)?.channels ?? {}) : data.choices.value;
  const visible = computed(() =>
    groups.value.filter((g) => g.enabled && Object.keys(g.channels).length > 0)
  );
  const error = ref(""),
    busy = ref(false);
  onBeforeUnmount(() => abort.abort());
  async function request(path: string, body?: Record<string, unknown>) {
    abort.signal.throwIfAborted();
    const result = await api.request(base, abort.signal, path, body);
    abort.signal.throwIfAborted();
    return result;
  }
  const session = inject(chatSessionKey, null);
  async function load() {
    const { signal } = abort;
    await data.load((path) => api.request(base, signal, path), signal);
    signal.throwIfAborted();
    // A grant can change in another tab. Refresh the login's catalog once if
    // this response includes a new model or new Playground eligibility.
    const catalog = session?.catalog.value;
    if (!session || !catalog?.consumptionEnabled) return;
    const models = new Set(catalog.models),
      playground = new Set(catalog.playgroundModels);
    if (
      (fixed
        ? visible.value.flatMap((g) => Object.values(g.channels))
        : Object.values(choices.value)
      ).some((c) =>
        Object.keys(c.models).some(
          (m) =>
            (!models.has(m) && (!supports(c, m, "seedance") || catalog.videoEnabled)) ||
            ((supports(c, m) || supports(c, m, "openai_responses")) &&
              !playground.has(m))
        )
      )
    ) {
      await session.load(true, true);
      signal.throwIfAborted();
    }
  }
  async function run(fn: () => Promise<void>) {
    if (busy.value) return;
    busy.value = true;
    error.value = "";
    try {
      await fn();
    } catch (e) {
      if (!abort.signal.aborted)
        error.value =
          e instanceof WorkspaceApiError
            ? e.message
            : "读取或保存未确认，请刷新核对。请勿重复签发。";
    } finally {
      busy.value = false;
    }
  }
  const groupGap = computed(() => {
    if (fixed)
      return visible.value.length
        ? ""
        : groups.value.length
          ? "当前消费组已停用或没有可用型号。"
          : "你还没有加入消费组。";
    if (Object.keys(choices.value).length) return "";
    const g = data.membership.value;
    if (!g) return "你尚未加入用户组。";
    if (!g.enabled) return "分组「" + g.name + "」已停用。";
    return "分组「" + g.name + "」暂时没有可用型号，请核对用户组与渠道映射。";
  });
  return {
    summary: data.summary,
    official: data.official,
    groupGap,
    fixed,
    groups,
    scope,
    chosen,
    byIdentity,
    forKey,
    visible,
    revision: data.revision,
    remember: data.remember,
    recall: data.recall,
    publishKeys: data.publishKeys,
    keys,
    choices,
    prices,
    error,
    busy,
    run,
    load,
    request,
    membership: data.membership,
    defaults: data.defaults,
    authorization: data.authorization,
    grouped: true
  };
}
