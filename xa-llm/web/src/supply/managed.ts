import { z } from "zod";
import { callerHeaders } from "@/task-caller";
import { captureTaskCaller, expireLogin } from "../identity";
import {
  referenceFields,
  validId,
  validMapping,
  validModel,
  type Declaration
} from "./summary";
const id = z.string().refine(validId);
export const magpieReading = z.object({
  provider: z.string(),
  readAt: z.string().nullish(),
  confirmation: z.string(),
  candidates: z.array(
    z.object({
      id: z.string(),
      remaining: z.number(),
      limit: z.number(),
      resetAt: z.string()
    })
  ),
  other: z.array(z.object({ reason: z.string(), remaining: z.number().nullish() })),
  balance: z.number().nullish()
});
export type MagpieReading = z.infer<typeof magpieReading>;
export const magpiePolicy = z.object({
  protection: z
    .object({ magpie: magpieReading.nullish(), queryStatus: z.string() })
    .nullish()
});
export const quotaSettings = z.strictObject({
  source: z.literal("magpie").nullish(),
  accountWindows: z.array(z.string()).optional(),
  mode: z.enum(["off", "observe", "protect"]),
  currency: z.enum(["CNY", "USD"]).nullish(),
  referenceBalance: z.number().positive().nullish()
});
export type QuotaSettings = z.infer<typeof quotaSettings>;
export const modeLabel = { off: "关闭", observe: "仅观察", protect: "自动保护" };
export const presetLabel = {
  magpie: "Magpie 订阅额度",
  deepseek: "DeepSeek 官方余额",
  "opencode-go": "OpenCode Go 订阅额度"
};
export function quotaPreset(
  view: Management,
  channel?: { endpoint: string; authentication: string; addressMode?: string }
) {
  if (
    channel?.addressMode === "host" ||
    channel?.authentication !== "bearer" ||
    !view.quotaPresets
  )
    return;
  try {
    return view.quotaPresets[new URL(channel.endpoint).href];
  } catch {
    return;
  }
}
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
  restriction: z.string().optional(),
  verifying: z.boolean(),
  quota: quotaSettings.optional()
});
export const managementSchema = z
  .strictObject({
    hostKey: z.string().min(1).max(128),
    available: z.boolean(),
    requireQualifiedChannels: z.boolean().optional(),
    retiredIds: z.array(id).optional(),
    upstreamAccess: z.enum(["public-only", "private", "private-http"]).optional(),
    officialEnabled: z.boolean().optional(),
    quotaPresets: z
      .record(z.string(), z.enum(["deepseek", "opencode-go", "magpie"]))
      .optional(),
    thresholds: z
      .array(z.object({ remainingPercent: z.number(), capacityPercent: z.number() }))
      .optional(),
    revision: z.number().int().nonnegative(),
    capturedAt: z.string(),
    apiProviders: z.record(
      id,
      z
        .strictObject({
          ...referenceFields,
          addressMode: z.literal("host").optional(),
          endpoint: z.string().regex(/^https?:\/\//),
          authentication: z.enum(["bearer", "x-api-key", "none"]),
          modelMapping: z.record(z.string(), z.string()).refine(validMapping)
        })
        .refine((c) =>
          c.addressMode === "host"
            ? !!c.definitionId && !!c.definitionRevision
            : c.endpoint.startsWith("https://") && c.authentication !== "none"
        )
    ),
    providers: z.record(id, instance)
  })
  .refine((v) =>
    Object.values(v.providers).every(
      (p) =>
        Object.hasOwn(v.apiProviders, p.apiProvider) &&
        p.credentialConfigured ===
          (v.apiProviders[p.apiProvider].authentication !== "none") &&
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
export function hostTargetIssue(view: Management, endpoint: string) {
  if (!view.upstreamAccess || view.upstreamAccess === "public-only")
    return errors.private_disabled;
  if (!endpoint || !URL.canParse(endpoint))
    return "请填写当前 Host 可访问的服务地址，可包含端口和路径前缀。";
  const url = new URL(endpoint);
  const loopback =
    ["localhost", "[::1]"].includes(url.hostname) ||
    /^127\.\d+\.\d+\.\d+$/.test(url.hostname);
  return url.protocol === "http:" && !loopback && view.upstreamAccess !== "private-http"
    ? errors.private_http_disabled
    : "";
}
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
  | "retire"
  | "disable"
  | "configure";
export type EditSupply = {
  action: Action;
  id?: string;
  channel?: string;
  replace?: boolean;
  predecessor?: string;
  quotaOnly?: boolean;
};
export function declared(v: Management): Declaration {
  return {
    schemaVersion: Object.values(v.apiProviders).some((c) => c.definitionId) ? 2 : 1,
    hostKey: v.hostKey,
    capturedAt: v.capturedAt,
    deployment: "built-in",
    managed: true,
    apiProviders: Object.fromEntries(
      Object.entries(v.apiProviders).map(([id, c]) => [
        id,
        {
          authentication: c.authentication,
          modelMapping: c.modelMapping,
          definitionId: c.definitionId,
          definitionRevision: c.definitionRevision
        }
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
  magpie_disabled: "部署未允许此网关读取额度。",
  magpie_confirmation: "额度或账号归属已变化，请刷新实例后重新确认窗口。",
  magpie_authentication: "Gateway Key 验证失败，请检查密钥。",
  magpie_denied: "此 Key 无权读取模型目录。",
  magpie_rate_limit: "网关限流，请稍后手动发现。",
  magpie_upstream: "网关拒绝了目录请求，请确认服务地址与版本。",
  magpie_unreachable:
    "当前 Host 无法连接 Magpie，请核对服务是否运行，以及主机名、端口和网络范围。",
  magpie_timeout: "目录请求超时，请检查网关连接。",
  magpie_invalid: "模型目录格式不兼容，请核对 Magpie 版本。",
  magpie_empty: "没有可接入的聊天模型，请核对 Key 范围与渠道设置。",
  magpie_limit: "模型目录超过 4 MiB 或 10,000 条，请缩小 Key 可见范围。",
  discovery_busy: "已有目录读取正在进行，请稍后重试。",
  invalid_desktop_mapping: "请核对兼容名和已登记的同厂商实际模型。",
  confirm_desktop_change: "请确认停用、删除或改指对已有客户端的影响。",
  model_provider_locked:
    "消费路由已锁定模型厂商。如需调整归属，请使用新的实际模型 ID。",
  channel_denied: "暂无所选渠道的使用资格，请检查最新授权与模型映射。",
  consumption_unavailable: "消费目录暂不可用，请联系管理员核对受保护存储。",
  invalid_group_mapping: "分组中有型号与厂商或渠道不符，请刷新核对。",
  group_unavailable: "分组已停用或不存在，请重新读取。",
  key_limit: "当前账号已达到 32 把个人 Key 的上限。",
  invalid_request: "请检查输入、供给账号资格和渠道映射。",
  unknown_user: "找不到该账号。",
  definitions_disabled: "尚未启用全局定义。",
  definitions_unavailable:
    "定义目录不可用，请恢复匹配的密钥和加密文件。已安装供给不受影响。",
  incompatible_channel: "当前映射不同或已有引用，无法直接关联。",
  fixed_target: "请核对固定地址与认证方式。更换目标需要新建定义。",
  alias_conflict: "该 ID 已用于客户端别名。",
  invalid_definition: "请检查名称、认证方式及模型引用。",
  host_address: "请在首次采用渠道时填写当前 Host 的服务地址。",
  endpoint_invalid: "请核对请求地址、端口和路径。不允许内嵌凭据、查询参数或片段。",
  private_disabled:
    "此 Host 仅允许公网服务。请由部署者将 managed-supply.upstream-access 设为 private 或 private-http。",
  private_http_disabled:
    "当前 Host 的内网连接需要 HTTPS。可信内网使用 HTTP 需由部署者开启 private-http。",
  dns_unresolved: "当前 Host 无法解析域名。请检查 Host 的 DNS、容器网络和服务名。",
  dns_proxy:
    "目标使用了 198.18.0.0/15 保留地址。请核对服务地址和代理 Fake-IP 设置，为 Host 配置真实地址解析。",
  address_private:
    "固定公网地址解析到了本机或内网。请核对 DNS，内部服务请选择由 Host 指定地址。",
  address_mixed: "域名同时返回了不同网络范围的地址。请检查全部 IPv4 和 IPv6 解析记录。",
  address_restricted:
    "目标超出当前渠道的网络范围，或属于禁止访问的特殊地址。请核对访问方式与解析记录。",
  tls: "TLS 连接失败。请确认目标端口提供 HTTPS，并核对证书、主机名和当前 Host 的信任配置。",
  request_too_large: "本次修改超过 128 KiB，请缩小变更范围。",
  busy: "当前实例正在执行、排空或验证。原配置未变，可稍后再试。",
  revision_conflict: "配置已由其他操作更新，请关闭后刷新并重新确认。",
  management_busy: "其他管理操作尚未完成，请刷新状态后再试。",
  duplicate: "当前 Host 中的名称已存在。",
  address: "目标地址不可用或不符合公网 HTTPS 要求。",
  storage_unavailable: "管理存储不可用，请恢复匹配的主密钥和加密配置。",
  install_failed: "配置已保存，执行路由安装失败。请刷新并检查实例后重试。",
  save_failed: "配置未能保存，请刷新后核对当前状态。",
  official_disabled: "部署者尚未允许官方额度查询。",
  append_only: "已有映射不能修改或移除。变更出口时请创建独立的 API 渠道。",
  retired: "该账号 ID 已永久退役，请换用新 ID。",
  immutable_instance: "实例类型、渠道与模型范围已固定。请创建替代账号。",
  channel_unqualified: "请先核对渠道定义、接入版本及审批。",
  invalid_review: "接入核对信息与当前渠道不一致，请重新检查目标版本与映射。",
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
    const json = await supplyRequest(
      base,
      signal,
      suffix,
      edit ? (body ?? {}) : undefined,
      caller
    );
    if (json === undefined) return;
    return edit?.action === "verify"
      ? verification.parse(json)
      : managementSchema.parse(json);
  };
}

export async function supplyRequest(
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller = captureTaskCaller()
): Promise<unknown> {
  return workspaceRequest(base, signal, "/supply" + suffix, body, caller);
}

export async function workspaceRequest(
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller = captureTaskCaller()
): Promise<unknown> {
  const response = await fetch(base + suffix, {
    method: body ? "POST" : "GET",
    signal: AbortSignal.any([signal, AbortSignal.timeout(35000)]),
    headers: {
      ...callerHeaders(caller),
      ...(body ? { "Content-Type": "application/json" } : {})
    },
    redirect: "error",
    cache: "no-store",
    body: body ? JSON.stringify(body) : undefined
  });
  if (signal.aborted) throw new SupplyFailure("expired");
  if (response.status === 401) expireLogin(caller.accessKey);
  if (response.status === 204 && suffix.endsWith("/revoke")) return;
  if (response.status === 404 && !body && suffix.startsWith("/supply")) return;
  const json = await response.json();
  if (!response.ok) throw new SupplyFailure(json?.code);
  if (signal.aborted) throw new SupplyFailure("expired");
  return json;
}
