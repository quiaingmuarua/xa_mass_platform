import { z } from "zod";
import { callerHeaders } from "@/task-caller";
import { captureTaskCaller, expireLogin } from "../identity";
import { validId, validMapping, validModel, type Declaration } from "./summary";
const id = z.string().refine(validId);
const instance = z.strictObject({
  apiProvider: id,
  usageType: z.enum(["subscription", "self-hosted", "pay-as-you-go"]).nullish(),
  models: z.array(z.string().refine(validModel)).min(1).max(100),
  maxParallel: z.number().int().min(1).max(15000),
  credentialConfigured: z.boolean(),
  enabled: z.boolean(),
  installedWorkers: z.number().int().nonnegative(),
  activeExecutions: z.number().int().nonnegative(),
  state: z.enum(["enabled", "disabled", "enabling", "failed", "draining"]),
  verifying: z.boolean()
});
export const managementSchema = z
  .strictObject({
    hostKey: z.string().min(1).max(128),
    available: z.boolean(),
    revision: z.number().int().nonnegative(),
    capturedAt: z.string(),
    apiProviders: z.record(
      id,
      z.strictObject({
        endpoint: z.string().startsWith("https://"),
        authentication: z.enum(["bearer", "x-api-key"]),
        modelMapping: z.record(z.string(), z.string()).refine(validMapping)
      })
    ),
    providers: z.record(id, instance)
  })
  .refine((v) =>
    Object.values(v.providers).every(
      (p) =>
        Object.hasOwn(v.apiProviders, p.apiProvider) &&
        p.models.every((m) =>
          Object.hasOwn(v.apiProviders[p.apiProvider].modelMapping, m)
        )
    )
  );
const verification = z.strictObject({
  passed: z.boolean(),
  result: z.string(),
  status: z.number(),
  model: z.string(),
  upstreamRequestModel: z.string().nullish(),
  upstreamModel: z.string().nullish(),
  durationMillis: z.number()
});
export type Verification = z.infer<typeof verification>;
export type Management = z.infer<typeof managementSchema>;
export const states = {
  enabled: "已启用",
  disabled: "已停用",
  enabling: "启用中",
  failed: "启用失败",
  draining: "排空中"
};
export type Action =
  | "channel"
  | "create"
  | "verify"
  | "enable"
  | "disable"
  | "configure";
export type EditSupply = {
  action: Action;
  id?: string;
  channel?: string;
  replace?: boolean;
};
export function declared(v: Management): Declaration {
  return {
    schemaVersion: 1,
    hostKey: v.hostKey,
    capturedAt: v.capturedAt,
    deployment: "built-in",
    managed: true,
    apiProviders: Object.fromEntries(
      Object.entries(v.apiProviders).map(([id, c]) => [
        id,
        { authentication: c.authentication, modelMapping: c.modelMapping }
      ])
    ),
    providers: Object.fromEntries(
      Object.entries(v.providers).map(([id, p]) => [
        id,
        {
          apiProvider: p.apiProvider,
          usageType: p.usageType,
          models: p.models,
          maxParallel: p.maxParallel,
          credentialConfigured: p.credentialConfigured
        }
      ])
    )
  };
}
const errors: Record<string, string> = {
  busy: "当前实例正在执行、排空或验证。原配置未变，可稍后再试。",
  revision_conflict: "配置已由其他操作更新，请关闭后刷新并重新确认。",
  management_busy: "其他管理操作尚未完成，请刷新状态后再试。",
  duplicate: "当前 Host 中的名称已存在。",
  address: "目标地址不可用或不符合公网 HTTPS 要求。",
  storage_unavailable: "管理存储不可用，请恢复匹配的主密钥和加密配置。",
  install_failed: "配置已保存，执行路由安装失败。请刷新并检查实例后重试。",
  save_failed: "配置未能保存，请刷新后核对当前状态。",
  invalid_supply: "请检查地址、凭据、模型范围和并发预算。",
  model_denied: "仅可验证已授权的普通目录模型。",
  secure_origin_required: "请通过受信门户的 HTTPS 管理入口操作。"
};
export class SupplyFailure extends Error {
  constructor(public readonly code: string) {
    super(
      Object.hasOwn(errors, code)
        ? errors[code]
        : "操作结果未确认，请刷新后核对。请勿自动重复提交。"
    );
  }
}
export function online(base: string, signal: AbortSignal) {
  const caller = captureTaskCaller();
  return async (edit?: EditSupply, body?: Record<string, unknown>) => {
    const suffix = !edit
      ? ""
      : edit.action === "channel"
        ? "/channels"
        : edit.action === "create"
          ? "/instances"
          : "/instances/" + encodeURIComponent(edit.id!) + "/" + edit.action;
    const response = await fetch(base + "/supply" + suffix, {
      method: edit ? "POST" : "GET",
      signal: AbortSignal.any([signal, AbortSignal.timeout(35000)]),
      headers: {
        ...callerHeaders(caller),
        ...(edit ? { "Content-Type": "application/json" } : {})
      },
      redirect: "error",
      cache: "no-store",
      body: edit ? JSON.stringify(body) : undefined
    });
    if (signal.aborted) throw new SupplyFailure("expired");
    if (response.status === 401) expireLogin(caller.accessKey);
    if (response.status === 404 && !edit) return;
    const json = await response.json();
    if (!response.ok) throw new SupplyFailure(json?.code);
    return edit?.action === "verify"
      ? verification.parse(json)
      : managementSchema.parse(json);
  };
}
