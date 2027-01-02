import { z } from "zod";
import { routeEntries, type ModelScope } from "../shared/protocols";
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
  unpackRoutes,
  protocolModels,
  routeFields,
  validSelection,
  validId,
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
  modelsByProtocol: protocolModels.optional(),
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
const installed = z.strictObject({
  ...routeFields,
  addressMode: z.enum(["host", "fixed"]).optional(),
  endpoint: z.string().regex(/^https?:\/\//)
});
const secure = (r: z.infer<typeof installed>) =>
  r.addressMode === "host" ||
  (r.endpoint.startsWith("https://") && r.authentication !== "none");
const reference = z.preprocess(
  (raw) => unpackRoutes(raw, true),
  installed
    .extend({
      ...referenceFields,
      protocol: z
        .enum(["anthropic_messages", "openai_responses", "seedance"])
        .optional(),
      protocols: z
        .strictObject({
          anthropic_messages: installed,
          openai_responses: installed.refine(
            (r) =>
              secure(r) &&
              r.authentication === "bearer" &&
              r.endpoint.endsWith("/responses")
          ),
          seedance: installed.refine(
            (r) =>
              r.addressMode !== "host" &&
              r.authentication === "bearer" &&
              r.endpoint.startsWith("https://") &&
              r.endpoint.endsWith("/api/v3/contents/generations/tasks")
          )
        })
        .partial()
        .refine((routes) => Object.keys(routes).length > 1)
        .optional()
    })
    .refine((c) =>
      (c.protocols ? Object.values(c.protocols) : [c]).every(
        (r) =>
          secure(r) &&
          (r.addressMode !== "host" || (!!c.definitionId && !!c.definitionRevision))
      )
    )
);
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
    apiProviders: z.record(id, reference),
    providers: z.record(id, instance)
  })
  .refine((v) =>
    Object.values(v.providers).every(
      (p) =>
        Object.hasOwn(v.apiProviders, p.apiProvider) &&
        validSelection(v.apiProviders[p.apiProvider], p, true)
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
export type InstalledChannel = Management["apiProviders"][string];
export type Account = Management["providers"][string];

export function accountScope(
  channel: InstalledChannel,
  account?: Pick<Account, "models" | "modelsByProtocol">
): ModelScope {
  if (account?.modelsByProtocol) return account.modelsByProtocol;
  if (account && channel.protocols) return {};
  return Object.fromEntries(
    routeEntries(channel).map(([name, r]) => [
      name,
      account?.models ?? Object.keys(r.modelMapping)
    ])
  );
}

export function accountTargets(channel: InstalledChannel, scope: ModelScope) {
  return routeEntries(channel).flatMap(([protocol, r]) => {
    const ids = scope[protocol];
    if (!ids?.length) return [];
    return [
      {
        protocol,
        endpoint: r.endpoint,
        authentication: r.authentication,
        modelMapping: Object.fromEntries(ids.map((id) => [id, r.modelMapping[id]]))
      }
    ];
  });
}
export type AccountTarget = ReturnType<typeof accountTargets>[number];
export function validTargets(channel: InstalledChannel, scope: ModelScope) {
  const targets = accountTargets(channel, scope);
  return (
    protocolModels.safeParse(scope).success &&
    new Set(Object.values(scope).flat()).size <= 100 &&
    targets.length === Object.keys(scope).length &&
    targets.every(
      (t) =>
        t.endpoint &&
        Object.keys(t.modelMapping).length === scope[t.protocol]?.length &&
        Object.values(t.modelMapping).every(
          (id) => typeof id === "string" && validModel(id)
        )
    )
  );
}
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
  scopeOnly?: boolean;
};
function summaryRoute({ authentication, modelMapping }: z.infer<typeof installed>) {
  return { authentication, modelMapping };
}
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
          ...(c.protocols
            ? {
                protocols: Object.fromEntries(
                  Object.entries(c.protocols).map(([name, route]) => [
                    name,
                    summaryRoute(route)
                  ])
                )
              }
            : {}),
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
          modelsByProtocol: p.modelsByProtocol,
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
