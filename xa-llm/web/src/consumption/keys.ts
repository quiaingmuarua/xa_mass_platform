import { z } from "zod";
import { chatSessionKey } from "../chat/session";
import { assigned, supports } from "./access";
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
import { multiplierSchema, priceSchema, type Price } from "../shared/pricing";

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
export type PersonalKey = z.infer<typeof personal>;
export type KeySeed = { channel: string; models: string[] };
export type Choices = z.infer<typeof channels>;
export function eligible(key: PersonalKey, choices: Choices, model: string) {
  return Object.entries(assigned(key)).find(
    ([maker, id]) => choices[id]?.models?.[model] === maker
  )?.[1];
}
export function playgroundChannel(key: PersonalKey, choices: Choices, model: string) {
  const channel = eligible(key, choices, model);
  return channel && supports(choices[channel], model) ? channel : undefined;
}
function newSnapshot() {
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
          const access = accessSchema.parse(available);
          const list = z.array(personal).parse(mine);
          if (id === generation && !signal.aborted) {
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
  const { keys, choices } = data;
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
      Object.values(choices.value).some((c) =>
        Object.keys(c.models).some(
          (m) =>
            (!models.has(m) && (!supports(c, m, "seedance") || catalog.videoEnabled)) ||
            (supports(c, m) && !playground.has(m))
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
    if (Object.keys(choices.value).length) return "";
    const g = data.membership.value;
    if (!g) return "你尚未加入用户组。";
    if (!g.enabled) return "分组「" + g.name + "」已停用。";
    return "分组「" + g.name + "」暂时没有可用型号，请核对用户组与渠道映射。";
  });
  return {
    groupGap,
    publishKeys: data.publishKeys,
    keys,
    choices,
    prices: data.prices,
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
