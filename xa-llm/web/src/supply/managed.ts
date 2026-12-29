import { z } from "zod";
import { captureTaskCaller } from "../identity";
import {
  apiErrors,
  supplyRequest,
  workspaceRequest,
  WorkspaceApiError,
  type WorkspaceTransport
} from "../shared/api";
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
export const modeLabel = {
  off: "关闭",
  observe: "仅观察",
  protect: "自动保护"
};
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
  video: z
    .strictObject({
      stopped: z.boolean(),
      queued: z.number().int().nonnegative(),
      running: z.number().int().nonnegative(),
      uncertain: z.number().int().nonnegative(),
      checkedAt: z.number().int().nullish(),
      largestBatch: z.number().int().min(0).max(20).optional(),
      ignoredResults: z.number().int().nonnegative().optional()
    })
    .optional(),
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
    return apiErrors.private_disabled;
  if (!endpoint || !URL.canParse(endpoint))
    return "请填写当前 Host 可访问的服务地址，可包含端口和路径前缀。";
  const url = new URL(endpoint);
  const loopback =
    ["localhost", "[::1]"].includes(url.hostname) ||
    /^127\.\d+\.\d+\.\d+$/.test(url.hostname);
  return url.protocol === "http:" && !loopback && view.upstreamAccess !== "private-http"
    ? apiErrors.private_http_disabled
    : "";
}
export function canRemoveAccount(p: Management["providers"][string]) {
  return (
    p.state === "disabled" &&
    !p.enabled &&
    (!p.video || !(p.video.queued + p.video.running + p.video.uncertain)) &&
    !p.verifying &&
    !p.activeExecutions &&
    !p.installedWorkers
  );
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
  | "remove-channel"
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
export { WorkspaceApiError as SupplyFailure, supplyRequest, workspaceRequest };

export function online(
  base: string,
  signal: AbortSignal,
  transport?: WorkspaceTransport
) {
  const caller = transport ? undefined : captureTaskCaller();
  return async (edit?: EditSupply, body?: Record<string, unknown>) => {
    const suffix = !edit
      ? ""
      : edit.action === "channel"
        ? "/channels"
        : edit.action === "remove-channel"
          ? "/channels/" + encodeURIComponent(edit.id!) + "/remove"
          : edit.action === "create"
            ? "/instances"
            : "/instances/" + encodeURIComponent(edit.id!) + "/" + edit.action;
    const json = await supplyRequest(
      base,
      signal,
      suffix,
      edit ? (body ?? {}) : undefined,
      caller,
      transport
    );
    if (json === undefined) return;
    return edit?.action === "verify"
      ? verification.parse(json)
      : managementSchema.parse(json);
  };
}
