import {
  validModel,
  nativeNames,
  protocolModels,
  type Channel,
  type Mapping
} from "../shared/protocols";
import { z } from "zod";
import type { InjectionKey, Ref } from "vue";

export const validId = (s: string) => /^[a-zA-Z0-9_-]{1,64}$/.test(s);
export {
  validModel,
  modelIds,
  nativeName,
  mappings,
  protocolModels
} from "../shared/protocols";
export const validMapping = (mapping: Record<string, string>) => {
  const names = Object.keys(mapping);
  return (
    names.length > 0 &&
    names.length <= 100 &&
    names.every(
      (k) =>
        validModel(k) &&
        validModel(mapping[k]) &&
        (!Object.hasOwn(mapping, mapping[k]) || mapping[mapping[k]] === mapping[k])
    )
  );
};
const id = z.string().refine(validId);
const model = z.string().refine(validModel);
const auth = z.enum(["bearer", "x-api-key", "none"]);
export function authenticationLabel(value?: string | null) {
  return value === "none"
    ? "免认证"
    : value === "bearer"
      ? "Bearer"
      : value || "未确认";
}
export const referenceFields = {
  definitionId: id.nullish(),
  definitionRevision: z.number().int().positive().nullish()
};
export const routeFields = {
  authentication: auth,
  modelMapping: z.record(model, model).refine(validMapping)
};
// The flat projection is for legacy single-route forms only. Use routeEntries
// for all delivery targets, including verification and credential confirmation.
export function unpackRoutes(raw: unknown, definition = false) {
  if (
    !raw ||
    typeof raw !== "object" ||
    !("protocols" in raw) ||
    !raw.protocols ||
    typeof raw.protocols !== "object"
  )
    return raw;
  if (
    "endpoint" in raw ||
    "authentication" in raw ||
    "modelMapping" in raw ||
    "protocol" in raw
  )
    return raw;
  const { protocols, ...rest } = raw;
  const names = Object.keys(protocols);
  if (!names.length || names.some((n) => !nativeNames.safeParse(n).success)) return raw;
  const name = names.includes("anthropic_messages")
    ? "anthropic_messages"
    : names.includes("openai_responses")
      ? "openai_responses"
      : "seedance";
  const route = (protocols as Record<string, unknown>)[name];
  if (!route || typeof route !== "object") return raw;
  return {
    ...rest,
    ...route,
    ...(definition && names.length === 1 && name !== "anthropic_messages"
      ? { protocol: name }
      : {}),
    ...(names.length > 1 ? { protocols } : {})
  };
}

const route = z.strictObject(routeFields);
export const channel = z.strictObject({
  ...referenceFields,
  ...routeFields,
  protocols: z
    .partialRecord(nativeNames, route)
    .refine((value) => Object.keys(value).length > 1)
    .optional()
});
export const declaredChannel = z.preprocess((raw) => unpackRoutes(raw), channel);

export function validSelection(
  c: Channel & {
    authentication: string;
    protocols?: Partial<
      Record<z.infer<typeof nativeNames>, Mapping & { authentication: string }>
    >;
  },
  p: {
    models: string[];
    modelsByProtocol?: z.infer<typeof protocolModels> | null;
    credentialConfigured: boolean;
  },
  installed = false
) {
  const scope = p.modelsByProtocol;
  if (!scope)
    return (
      !c.protocols &&
      p.models.every((m) => Object.hasOwn(c.modelMapping, m)) &&
      p.credentialConfigured === (c.authentication !== "none")
    );
  const ids = new Set(Object.values(scope).flat());
  if (ids.size !== p.models.length || p.models.some((m) => !ids.has(m))) return false;
  let auth = false;
  for (const [name, models] of Object.entries(scope)) {
    // Redacted single-route summaries may omit the protocol. Management
    // returns it for every non-Messages installation.
    if (installed && !c.protocols && name !== (c.protocol ?? "anthropic_messages"))
      return false;
    const route = c.protocols ? c.protocols[nativeNames.parse(name)] : c;
    if (!route || !models.every((m) => Object.hasOwn(route.modelMapping, m)))
      return false;
    auth ||= route.authentication !== "none";
  }
  return auth === p.credentialConfigured;
}
export const provider = z.strictObject({
  apiProvider: id.nullish(),
  authentication: auth.nullish(),
  usageType: z.enum(["subscription", "pay-as-you-go", "self-hosted"]).nullish(),
  models: z
    .array(model)
    .min(1)
    .max(100)
    .refine((a) => a.length === new Set(a).size),
  modelsByProtocol: protocolModels.nullish(),
  maxParallel: z.number().int().positive().max(15000),
  credentialConfigured: z.boolean()
});
export const summarySchema = z
  .strictObject({
    schemaVersion: z.union([z.literal(1), z.literal(2)]),
    hostKey: z
      .string()
      .regex(/^[^/\p{Cc}]{1,128}$/u)
      .refine((k) => !!k.trim()),
    deployment: z.enum(["built-in", "remote"]),
    capturedAt: z.iso.datetime({ offset: true }),
    apiProviders: z.record(id, declaredChannel),
    providers: z.record(id, provider)
  })
  .refine((s) => {
    const entries = Object.values(s.providers);
    return (
      Object.values(s.apiProviders).every(
        (c) => (c.definitionId == null) === (c.definitionRevision == null)
      ) &&
      (s.schemaVersion === 2) ===
        Object.values(s.apiProviders).some((c) => !!c.definitionId) &&
      entries.length > 0 &&
      entries.reduce((n, p) => n + p.maxParallel, 0) <= 15000 &&
      entries.every((p) => {
        if (!p.apiProvider)
          return (
            !!p.authentication &&
            p.credentialConfigured === (p.authentication !== "none")
          );
        const c =
          Object.hasOwn(s.apiProviders, p.apiProvider) && s.apiProviders[p.apiProvider];
        return (
          c &&
          p.authentication == null &&
          (c.definitionId
            ? validSelection(c, p)
            : p.models.every((m) => Object.hasOwn(c.modelMapping, m)) &&
              (c.authentication !== "none" || !p.credentialConfigured))
        );
      })
    );
  });
export type Summary = z.infer<typeof summarySchema>;
export type Declaration = Summary & {
  managed?: boolean;
  importedAt?: string;
  demo?: boolean;
};
export const supplyKey: InjectionKey<Ref<Declaration[]>> = Symbol("supply");
export function origin(s: Declaration) {
  if (s.managed) return "当前受管配置";
  return s.demo
    ? "演示配置"
    : s.deployment === "remote"
      ? "离线校验摘要"
      : "当前启动声明";
}
export function capacity(s: Summary) {
  return Object.values(s.providers).reduce((n, p) => n + p.maxParallel, 0);
}
export async function readSummary(file: File): Promise<Declaration> {
  if (file.size > 4 * 1024 * 1024) throw new Error("摘要不能超过 4 MiB");
  try {
    const raw = JSON.parse(
      new TextDecoder("utf-8", { fatal: true }).decode(await file.arrayBuffer())
    );
    const s = summarySchema.parse(raw);
    if (s.deployment === "remote")
      return { ...s, importedAt: new Date().toISOString() };
  } catch {
    /* Never forward parser diagnostics or file contents. */
  }
  throw new Error(
    "请选择独立 Host 生成的版本 1 或 2 脱敏摘要。请勿导入原始配置或凭据。"
  );
}
