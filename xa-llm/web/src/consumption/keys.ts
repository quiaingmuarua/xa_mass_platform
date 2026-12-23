import { z } from "zod";
import {
  computed,
  inject,
  onBeforeUnmount,
  ref,
  provide,
  type InjectionKey
} from "vue";
import { demoKey } from "../preview/key";
import { workspaceRequest, SupplyFailure } from "../supply/managed";
import { llmIdentity } from "../identity";
import { validId, validModel, channel, provider } from "../supply/summary";

const id = z.string().refine(validId);
const revision = z.number().int().nonnegative();
export const personal = z.strictObject({
  keyId: z.string().uuid(),
  name: z.string().max(64),
  createdAt: z.string(),
  revision,
  unavailable: z.array(id).optional(),
  effectiveAssignments: z.record(id, id).optional(),
  assignments: z.record(id, id)
});
export const issued = z.strictObject({
  key: personal,
  token: z.string().regex(/^xllm_[\w-]{43}$/)
});
const binding = channel.extend({
  definitionId: id,
  definitionRevision: z.number().int().positive(),
  addressMode: z.enum(["fixed", "host"]),
  endpointDigest: z.string().regex(/^[a-f0-9]{64}$/),
  fingerprint: z.string().regex(/^v1:[a-f0-9]{64}$/)
});
export const channelReview = z
  .strictObject({
    schemaVersion: z.literal(1),
    hostKey: z.string().min(1).max(128),
    authenticationMode: z.literal("provider"),
    apiProviders: z.record(id, binding),
    providers: z.record(id, provider)
  })
  .refine((r) =>
    Object.values(r.providers).every(
      (p) =>
        !!p.apiProvider &&
        Object.hasOwn(r.apiProviders, p.apiProvider) &&
        p.models.every((m) =>
          Object.hasOwn(r.apiProviders[p.apiProvider!].modelMapping, m)
        )
    )
  );
export const approvals = z.strictObject({
  revision,
  approvals: z.array(
    z.strictObject({
      providerUserId: z.string(),
      hostKey: z.string(),
      apiProvider: id,
      definitionId: id,
      review: binding.nullish()
    })
  )
});
const channels = z.record(
  id,
  z.strictObject({
    displayName: z.string(),
    models: z.record(z.string().refine(validModel), id)
  })
);
const accessSchema = z.strictObject({
  groupName: z.string(),
  enabled: z.boolean(),
  channels,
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
export function requestedAssignments(seed: KeySeed, choices: Choices) {
  const offered = Object.hasOwn(choices, seed.channel)
    ? choices[seed.channel].models
    : {};
  return Object.fromEntries(
    seed.models
      .filter((model) => Object.hasOwn(offered, model))
      .map((model) => [offered[model], seed.channel])
  );
}
export type Choices = z.infer<typeof channels>;
export function eligible(key: PersonalKey, choices: Choices, model: string) {
  return Object.entries(key.effectiveAssignments ?? key.assignments).find(
    ([maker, id]) => choices[id]?.models?.[model] === maker
  )?.[1];
}
function newSnapshot() {
  const defaults = ref<Record<string, string>>({}),
    authorization = ref("");
  const membership = ref<{ name: string; enabled: boolean }>();
  const keys = ref<PersonalKey[]>([]),
    choices = ref<Choices>({});
  const abort = new AbortController();
  let pending: Promise<void> | undefined;
  let generation = 0;
  function clear() {
    generation++;
    pending = undefined;
    keys.value = [];
    choices.value = {};
    membership.value = undefined;
    defaults.value = {};
    authorization.value = "";
  }
  function load(request: (path: string) => Promise<unknown>, live: boolean) {
    if (!pending) {
      const id = generation;
      pending = Promise.all([request("/keys"), request("/consumption")])
        .then(([mine, available]) => {
          const access = live ? accessSchema.parse(available) : undefined;
          const allowed = access?.channels ?? channels.parse(available);
          const list = z.array(personal).parse(mine);
          if (id === generation && !abort.signal.aborted) {
            defaults.value = access?.defaults ?? {};
            authorization.value = access?.authorization ?? "";
            keys.value = list;
            choices.value = allowed;
            membership.value = access?.groupName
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
  onBeforeUnmount(() => {
    abort.abort();
    clear();
  });
  return {
    keys,
    choices,
    membership,
    defaults,
    authorization,
    load,
    clear,
    signal: abort.signal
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
  const demo = inject(demoKey, null),
    owner = llmIdentity.current.value?.userId ?? "";
  const abort = new AbortController();
  const data = inject(snapshot, null) ?? newSnapshot();
  const { keys, choices } = data;
  const error = ref(""),
    busy = ref(false);
  onBeforeUnmount(() => abort.abort());
  async function request(path: string, body?: Record<string, unknown>) {
    if (demo) return demo.consumer(owner, path, body);
    return workspaceRequest(base, abort.signal, path, body);
  }
  function load() {
    return data.load(
      async (path) =>
        demo ? demo.consumer(owner, path) : workspaceRequest(base, data.signal, path),
      !demo
    );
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
          e instanceof SupplyFailure
            ? e.message
            : "读取或保存未确认，请刷新核对。请勿重复签发。";
    } finally {
      busy.value = false;
    }
  }
  const grouped = !demo || demo.groups.managed(owner);
  const groupGap = computed(() => {
    if (!grouped || Object.keys(choices.value).length) return "";
    const g = demo ? demo.groups.groupFor(owner) : data.membership.value;
    if (!g) return "你尚未加入用户组。";
    if (!g.enabled) return "分组「" + g.name + "」已停用。";
    return "分组「" + g.name + "」暂时没有可用型号，请核对用户组与渠道映射。";
  });
  return {
    groupGap,
    keys,
    choices,
    error,
    busy,
    run,
    load,
    request,
    membership: data.membership,
    defaults: computed(
      () => demo?.groups.groupFor(owner)?.defaults ?? data.defaults.value
    ),
    authorization: data.authorization,
    grouped
  };
}
