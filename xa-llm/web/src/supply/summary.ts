import { z } from "zod";
import type { InjectionKey, Ref } from "vue";

export const validId = (s: string) => /^[a-zA-Z0-9_-]{1,64}$/.test(s);
export const validModel = (s: string) =>
  s.length <= 128 &&
  s
    .split("/")
    .every((part) => part !== "." && part !== ".." && /^[a-zA-Z0-9_.-]+$/.test(part));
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
export const channel = z.strictObject({
  ...referenceFields,
  authentication: auth,
  modelMapping: z.record(model, model).refine(validMapping)
});
export const provider = z.strictObject({
  apiProvider: id.nullish(),
  authentication: auth.nullish(),
  usageType: z.enum(["subscription", "pay-as-you-go", "self-hosted"]).nullish(),
  models: z
    .array(model)
    .min(1)
    .max(100)
    .refine((a) => a.length === new Set(a).size),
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
    apiProviders: z.record(id, channel),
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
          p.models.every((m) => Object.hasOwn(c.modelMapping, m)) &&
          (c.definitionId
            ? p.credentialConfigured === (c.authentication !== "none")
            : c.authentication !== "none" || !p.credentialConfigured)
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
