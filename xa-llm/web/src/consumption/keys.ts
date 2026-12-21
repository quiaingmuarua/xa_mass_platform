import { z } from "zod";
import { inject, onBeforeUnmount, ref, provide, type InjectionKey } from "vue";
import { demoKey } from "../preview/key";
import { workspaceRequest, SupplyFailure } from "../supply/managed";
import { llmIdentity } from "../identity";
import { validId, validModel } from "../supply/summary";

const id = z.string().refine(validId);
const revision = z.number().int().nonnegative();
export const personal = z.strictObject({
  keyId: z.string().uuid(),
  name: z.string().max(64),
  createdAt: z.string(),
  revision,
  assignments: z.record(id, id)
});
export const issued = z.strictObject({
  key: personal,
  token: z.string().regex(/^xllm_[\w-]{43}$/)
});
export const grants = z.strictObject({ revision, channels: z.array(id) });
export const approvals = z.strictObject({
  revision,
  approvals: z.array(
    z.strictObject({
      providerUserId: z.string(),
      hostKey: z.string(),
      apiProvider: id,
      definitionId: id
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
  return Object.entries(key.assignments).find(
    ([maker, id]) => choices[id]?.models?.[model] === maker
  )?.[1];
}
function newSnapshot() {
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
  }
  function load(request: (path: string) => Promise<unknown>) {
    if (!pending) {
      const id = generation;
      pending = Promise.all([request("/keys"), request("/consumption")])
        .then(([mine, available]) => {
          const list = z.array(personal).parse(mine),
            allowed = channels.parse(available);
          if (id === generation && !abort.signal.aborted) {
            keys.value = list;
            choices.value = allowed;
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
  return { keys, choices, load, clear, signal: abort.signal };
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
    return data.load(async (path) =>
      demo ? demo.consumer(owner, path) : workspaceRequest(base, data.signal, path)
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
  return {
    keys,
    choices,
    error,
    busy,
    run,
    load,
    request,
    grouped: !!demo?.groups.managed(owner)
  };
}
