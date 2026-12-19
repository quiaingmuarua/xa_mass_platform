import { z } from "zod";
import { inject, onBeforeUnmount, ref } from "vue";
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
export function useKeys(base: string) {
  const demo = inject(demoKey, null),
    owner = llmIdentity.current.value?.userId ?? "";
  const abort = new AbortController();
  const keys = ref<PersonalKey[]>([]),
    choices = ref<Choices>({}),
    error = ref(""),
    busy = ref(false);
  onBeforeUnmount(() => abort.abort());
  async function request(path: string, body?: Record<string, unknown>) {
    if (import.meta.env.DEV && demo) return demo.consumer(owner, path, body);
    return workspaceRequest(base, abort.signal, path, body);
  }
  async function load() {
    const [mine, available] = await Promise.all([
      request("/keys"),
      request("/consumption")
    ]);
    keys.value = z.array(personal).parse(mine);
    choices.value = channels.parse(available);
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
  return { keys, choices, error, busy, run, load, request };
}
