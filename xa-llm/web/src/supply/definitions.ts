import { z } from "zod";
import {
  routeEntries,
  nativeName,
  type Protocol,
  type Routes
} from "../shared/protocols";
import { profileSchema } from "../shared/modelProfile";
import {
  validId,
  validModel,
  validMapping,
  mappings,
  unpackRoutes,
  type Declaration
} from "./summary";
import {
  messagesAddress,
  responsesAddress,
  validEndpoint,
  videoAddress,
  type ChannelDraft
} from "./draft";
import {
  managementSchema,
  type InstalledChannel,
  supplyRequest,
  SupplyFailure,
  type Management
} from "./managed";
import type { WorkspaceTransport } from "../shared/api";
import type { DefinitionTab } from "../pages";
import type { Registration } from "./onboarding";
import {
  libraryPath,
  reviewSchema,
  type ModelDocument,
  type Review
} from "../reference/library";

const id = z.string().refine(validId),
  model = z.string().refine(validModel);
const label = z
  .string()
  .min(1)
  .max(128)
  .refine((v) => v.trim() !== "" && !/\p{Cc}/u.test(v));
const native = z.strictObject({
  addressMode: z.enum(["host", "fixed"]),
  authentication: z.enum(["none", "bearer", "x-api-key"]),
  endpoint: z.string().nullish(),
  modelMapping: z.record(model, model).refine(validMapping)
});
export const protocolRoutes = z
  .strictObject({
    anthropic_messages: native.refine((r) =>
      r.addressMode === "host"
        ? r.endpoint == null
        : !!r.endpoint?.startsWith("https:") &&
          validEndpoint(r.endpoint) &&
          r.authentication !== "none"
    ),
    openai_responses: native.refine(
      (r) =>
        r.authentication === "bearer" &&
        (r.addressMode === "host"
          ? r.endpoint == null
          : !!r.endpoint && !!responsesAddress(r.endpoint))
    ),
    seedance: native.refine(
      (r) =>
        r.addressMode === "fixed" &&
        r.authentication === "bearer" &&
        !!r.endpoint &&
        videoAddress(r.endpoint) === r.endpoint
    )
  })
  .partial();
const channel = z.preprocess(
  (raw) => unpackRoutes(raw, true),
  native
    .extend({
      protocols: protocolRoutes
        .refine((routes) => Object.keys(routes).length > 1)
        .optional(),
      displayName: label,
      protocol: z
        .enum(["anthropic_messages", "openai_responses", "seedance"])
        .optional(),
      definitionRevision: z.number().int().positive()
    })
    .refine(
      ({ protocols, protocol, addressMode, endpoint, authentication, modelMapping }) =>
        !!protocols ||
        protocolRoutes.shape[protocol ?? "anthropic_messages"].safeParse({
          addressMode,
          endpoint,
          authentication,
          modelMapping
        }).success
    )
);
const desktop = z.strictObject({
  enabled: z.boolean(),
  models: z
    .record(model, model)
    .refine((v) => Object.keys(v).length > 0 && Object.keys(v).length <= 100)
});
export const directorySchema = z
  .strictObject({
    schemaVersion: z.union([z.literal(1), z.literal(2), z.literal(3)]),
    defaultModel: z.string().optional(),
    desktopMappings: z.record(id, desktop).optional(),
    makersLocked: z.boolean().optional(),
    revision: z.number().int().nonnegative(),
    profileRevision: z.int().nonnegative().optional(),
    modelProviders: z.record(id, z.strictObject({ displayName: label })),
    actualModels: z.record(
      model,
      z.strictObject({
        displayName: label.nullish(),
        profile: profileSchema.optional(),
        modelProvider: id.nullish(),
        kind: z.enum(["chat", "video"]).optional(),
        aliases: z.array(model).optional()
      })
    ),
    apiProviders: z.record(id, channel)
  })
  .refine(
    (d) =>
      (d.schemaVersion === 1
        ? !Object.keys(d.desktopMappings ?? {}).length
        : !!d.desktopMappings) &&
      Object.entries(d.desktopMappings ?? {}).every(
        ([maker, mapping]) =>
          Object.hasOwn(d.modelProviders, maker) &&
          Object.values(mapping.models).every(
            (target) => d.actualModels[target]?.modelProvider === maker
          )
      ) &&
      Object.values(d.actualModels).every(
        (m) => !m.modelProvider || Object.hasOwn(d.modelProviders, m.modelProvider)
      ) &&
      Object.values(d.apiProviders).every((c) =>
        mappings(c).every(
          ({ id, protocol }) =>
            Object.hasOwn(d.actualModels, id) &&
            (d.actualModels[id]?.kind === "video") === (protocol === "seedance")
        )
      )
  );
export type Directory = z.infer<typeof directorySchema>;
export type Definition = z.infer<typeof channel>;
export const paths: Record<DefinitionTab, string> = {
  "api-providers": "channels",
  "actual-models": "models",
  "model-providers": "model-providers"
};
export type Endpoints = Routes<string>;
export function hostAddress(p: Protocol, value = "") {
  return p === "openai_responses"
    ? responsesAddress(value.trim(), true)
    : messagesAddress(value, false, true);
}
export function localTarget(
  id: string,
  d: Definition,
  endpoints: Endpoints
): InstalledChannel {
  const entries = routeEntries(d).map(
    ([protocol, r]) =>
      [
        protocol,
        {
          addressMode: r.addressMode,
          authentication: r.authentication,
          modelMapping: r.modelMapping,
          endpoint:
            r.addressMode === "host" ? (endpoints[protocol] ?? "") : (r.endpoint ?? "")
        }
      ] as const
  );
  return {
    definitionId: id,
    definitionRevision: d.definitionRevision,
    ...entries[0][1],
    ...(d.protocols
      ? { protocols: Object.fromEntries(entries) }
      : { protocol: entries[0][0] })
  };
}
export function sameRoutes(a: InstalledChannel, b: InstalledChannel) {
  const expected = routeEntries(a),
    actual = routeEntries(b);
  return (
    expected.length === actual.length &&
    expected.every(([name, r], i) => {
      const [key, other] = actual[i];
      return (
        name === key &&
        (r.addressMode ?? "fixed") === (other.addressMode ?? "fixed") &&
        r.endpoint === other.endpoint &&
        r.authentication === other.authentication &&
        sameMapping(r.modelMapping, other.modelMapping)
      );
    })
  );
}
export type Reference = { host: string; local?: string; definition?: string };
export function channelDraft(id: string, c: Definition, local = id): ChannelDraft {
  const text = routeEntries(c).filter(([p]) => p !== "seedance");
  if (!text.length) throw new Error("视频服务需要受管内置 Host");
  if (c.protocols) {
    const protocols = Object.fromEntries(
      text.map(([p, r]) => [p, { ...r, endpoint: r.endpoint ?? "" }])
    );
    return {
      id: local,
      definitionId: id,
      definitionRevision: c.definitionRevision,
      protocols,
      auth: c.authentication,
      endpoint: c.endpoint ?? "",
      pairs: []
    };
  }
  return {
    ...(c.protocol ? { protocol: c.protocol } : {}),
    id: local,
    definitionId: id,
    definitionRevision: c.definitionRevision,
    fixed: c.addressMode === "fixed",
    auth: c.authentication,
    endpoint: c.endpoint ?? "",
    pairs: Object.entries(c.modelMapping)
  };
}
export function sameMapping(a: Record<string, string>, b: Record<string, string>) {
  return (
    Object.keys(a).length === Object.keys(b).length &&
    Object.entries(a).every(([k, v]) => Object.hasOwn(b, k) && b[k] === v)
  );
}
export function compare(
  s: Declaration,
  local: string,
  definition: string,
  c: Definition,
  managed?: Management
) {
  const previous = s.apiProviders[local];
  const instances = Object.entries(s.providers).filter(
    ([, p]) => p.apiProvider === local
  );
  const issues: string[] = [];
  const live = managed?.hostKey === s.hostKey ? managed : undefined;
  const configured = live?.apiProviders[local];
  const targets = new Map(routeEntries(c));
  const before = routeEntries(previous);
  // Redacted legacy summaries omit the single protocol. The live reference or
  // a single immutable definition disambiguates that one route.
  const single = configured?.protocol ?? (c.protocols ? undefined : c.protocol);
  let equal = targets.size === before.length;
  for (const [k, prior] of before) {
    const name = previous.protocols ? k : (single ?? k);
    const next = targets.get(name);
    const installed = configured && new Map(routeEntries(configured)).get(name);
    if (!next || prior.authentication !== next.authentication) {
      issues.push(nativeName(name) + " · 认证方式不一致");
      equal = false;
      continue;
    }
    if (
      configured &&
      (!installed ||
        (installed.addressMode ?? "fixed") !== next.addressMode ||
        (next.addressMode === "fixed" && installed.endpoint !== next.endpoint))
    )
      issues.push(nativeName(name) + " · 受管地址不同或需要由 Host 自行配置");
    if (!sameMapping(prior.modelMapping, next.modelMapping)) equal = false;
    if (
      Object.entries(prior.modelMapping).some(([m, up]) => next.modelMapping[m] !== up)
    )
      issues.push(nativeName(name) + " · 已有映射不可修改或移除");
  }
  if (previous.definitionId && previous.definitionId !== definition)
    issues.push("不可改绑其他定义");
  if (!previous.definitionId && !equal) issues.push("关联要求完整模型映射一致");
  if (
    previous.definitionRevision &&
    previous.definitionRevision >= c.definitionRevision
  )
    issues.push(
      previous.definitionRevision === c.definitionRevision && equal
        ? "当前已是最新版本"
        : "版本或映射冲突，请核对实际文件"
    );
  for (const [id, p] of instances) {
    if (
      !previous.protocols &&
      p.credentialConfigured !== (previous.authentication !== "none")
    )
      issues.push(id + " · 凭据状态与认证方式不符");
    const state = live?.providers[id];
    if (
      previous.definitionId &&
      state &&
      (state.enabled ||
        state.verifying ||
        state.state !== "disabled" ||
        state.installedWorkers ||
        state.activeExecutions)
    )
      issues.push(id + " · 请先停用并等待执行、终态和验证结束");
  }
  return { previous, instances, issues };
}
export function fragment(
  local: string,
  definition: string,
  c: Definition,
  adopt: boolean,
  changes: Record<string, string[]>
) {
  return JSON.stringify(
    {
      apiProviders: {
        [local]: {
          definitionId: definition,
          definitionRevision: c.definitionRevision,
          authentication: adopt ? undefined : c.authentication,
          modelMapping: adopt ? c.modelMapping : undefined
        }
      },
      providers: Object.keys(changes).length
        ? Object.fromEntries(
            Object.entries(changes).map(([k, models]) => [k, { models }])
          )
        : undefined
    },
    null,
    2
  );
}
export function downloadJSON(file: string, json: string) {
  const url = URL.createObjectURL(new Blob([json], { type: "application/json" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = file;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export function definitionWriter(
  base: string,
  signal: AbortSignal,
  transport?: WorkspaceTransport
) {
  return async (
    tab: DefinitionTab,
    id: string,
    data: Record<string, unknown>,
    revision: number,
    create: boolean
  ) => {
    if (!create && tab === "api-providers") {
      const impact = z
        .object({
          groups: z.array(z.string()),
          added: z.array(z.string()),
          members: z.number(),
          keys: z.number(),
          confirmation: z.string(),
          addedByProtocol: z.record(z.string(), z.array(z.string())).optional(),
          reviewHosts: z.array(z.string()).default([]),
          upgradeHosts: z.array(z.string()).default([])
        })
        .parse(
          await supplyRequest(
            base,
            signal,
            "/definitions/channels/review",
            {
              operation: "update",
              id,
              revision,
              ...data
            },
            undefined,
            transport
          )
        );
      if (impact.upgradeHosts.length) {
        const error = new SupplyFailure("host_upgrade_required");
        error.message += " · " + impact.upgradeHosts.join("、");
        throw error;
      }
      const additions = impact.addedByProtocol
        ? Object.entries(impact.addedByProtocol).map(
            ([p, models]) => nativeName(p) + " · " + models.join("、")
          )
        : impact.added;
      if (
        additions.length &&
        !window.confirm(
          [
            "确认扩展渠道？已有账号保持当前范围。",
            ...additions,
            "受影响用户组 · " + (impact.groups.join("、") || "无"),
            impact.members + " 名成员，" + impact.keys + " 把个人 Key（含暂停的授权）",
            ...impact.reviewHosts.map((h) => "需要采用并重新核准 · " + h)
          ].join("\n")
        )
      )
        throw new SupplyFailure("cancelled");
      if (impact.confirmation) data = { ...data, confirmation: impact.confirmation };
    }
    return directorySchema.parse(
      await supplyRequest(
        base,
        signal,
        "/definitions/" + paths[tab],
        {
          operation: create ? "create" : "update",
          id,
          revision,
          ...data
        },
        undefined,
        transport
      )
    );
  };
}

// The picker, JSON editor and onboarding forms all use the same reviewed transaction.
export function modelLibrary(
  base: string,
  signal: AbortSignal,
  transport?: WorkspaceTransport
) {
  const post = (op: string, body: Record<string, unknown>) => {
    signal.throwIfAborted();
    return supplyRequest(
      base,
      signal,
      libraryPath + "/" + op,
      body,
      undefined,
      transport
    );
  };
  async function review(directory: Directory, document: ModelDocument) {
    const revision = directory.revision,
      profileRevision = directory.profileRevision ?? 0;
    const request = { revision, profileRevision, document };
    if (
      document.models.length > 100 ||
      (document.modelProviders?.length ?? 0) > 100 ||
      new TextEncoder().encode(
        JSON.stringify({ ...request, confirmation: "0".repeat(64) })
      ).length > 131072
    )
      throw new SupplyFailure("model_batch_too_large");
    const result = reviewSchema.parse(await post("review", request));
    signal.throwIfAborted();
    const expected = [
      ...(document.modelProviders ?? []).map((p) => "provider:" + p.id),
      ...document.models.map((m) => "model:" + m.id)
    ];
    if (
      result.revision !== revision ||
      result.profileRevision !== profileRevision ||
      result.changes.length !== expected.length ||
      result.changes.some((c, i) => c.type + ":" + c.id !== expected[i])
    )
      throw new SupplyFailure("revision_conflict");
    return result;
  }
  async function apply(
    document: ModelDocument,
    { revision, profileRevision, confirmation, changes }: Review
  ) {
    const next = directorySchema.parse(
      await post("apply", { revision, profileRevision, document, confirmation })
    );
    signal.throwIfAborted();
    if (
      next.revision !==
        revision + Number(changes.some((c) => c.operation === "create")) ||
      next.profileRevision !==
        profileRevision + Number(changes.some((c) => c.operation !== "unchanged")) ||
      document.models.some(
        (m) =>
          next.actualModels[m.id]?.modelProvider !== m.modelProvider ||
          (next.actualModels[m.id]?.kind ?? "chat") !== m.kind
      ) ||
      document.modelProviders?.some(
        (p) => next.modelProviders[p.id]?.displayName !== p.displayName
      )
    )
      throw new SupplyFailure("revision_conflict");
    return next;
  }
  // Channel setup has already shown the pending additions. Never authorize a rename or overwrite here.
  async function register(
    directory: Directory,
    makers: ReadonlyMap<string, string>,
    models: Iterable<Registration>,
    video = false
  ) {
    const document: ModelDocument = {
      schemaVersion: 1,
      modelProviders: Array.from(makers, ([id, displayName]) => ({ id, displayName })),
      models: Array.from(models, (m) => ({
        id: m.id,
        modelProvider: m.maker,
        displayName: m.displayName || m.id,
        kind: m.kind ?? (video ? "video" : "chat")
      }))
    };
    if (!makers.size && !document.models.length) return directory;
    const result = await review(directory, document);
    if (result.changes.some((c) => c.operation !== "create"))
      throw new SupplyFailure("revision_conflict");
    return apply(document, result);
  }
  return { review, apply, register };
}

// Check the Host response before a subsequent account write may carry a secret.
export async function prepareAccountChannel(
  base: string,
  signal: AbortSignal,
  transport: WorkspaceTransport | undefined,
  host: Management,
  local: string,
  definition: string,
  def: Definition,
  previous?: Management["apiProviders"][string],
  hostEndpoint?: string | Endpoints
) {
  const endpoints =
    typeof hostEndpoint === "string"
      ? { [def.protocol ?? "anthropic_messages"]: hostEndpoint }
      : (hostEndpoint ?? {});
  const target = localTarget(definition, def, endpoints);
  if (routeEntries(target).some(([, r]) => !r.endpoint))
    throw new SupplyFailure("host_address");
  const result = await applyReference(
    base,
    signal,
    transport,
    host.hostKey,
    host.revision,
    local,
    definition,
    def,
    endpoints,
    previous
  );
  if (signal.aborted) throw new SupplyFailure("expired");
  const actual = result.apiProviders[local];
  if (
    !result.available ||
    result.hostKey !== host.hostKey ||
    actual?.definitionId !== definition ||
    actual.definitionRevision !== def.definitionRevision ||
    !sameRoutes(target, actual)
  )
    throw new SupplyFailure("revision_conflict");
  return result;
}

export async function applyReference(
  base: string,
  signal: AbortSignal,
  transport: WorkspaceTransport | undefined,
  host: string,
  revision: number | undefined,
  local: string,
  definition: string,
  def: Definition,
  endpoint: string | Endpoints,
  previous?: Declaration["apiProviders"][string],
  updates: Record<string, string[]> = {}
) {
  const adopt = !!previous?.definitionId;
  const suffix = previous
    ? "/channels/" + encodeURIComponent(local) + (adopt ? "/adopt" : "/link")
    : "/channels/reference";
  const addresses =
    typeof endpoint === "string"
      ? def.addressMode === "host" && !previous
        ? { endpoint }
        : {}
      : Object.keys(endpoint).length
        ? { endpoints: endpoint }
        : {};
  const body = {
    revision,
    definitionId: definition,
    definitionRevision: def.definitionRevision,
    ...(!previous
      ? { id: local, ...addresses }
      : adopt
        ? {
            currentDefinitionRevision: previous.definitionRevision,
            ...addresses,
            ...(Object.keys(updates).length ? { modelsByProvider: updates } : {})
          }
        : {})
  };
  if (new TextEncoder().encode(JSON.stringify(body)).length > 131072)
    throw new SupplyFailure("request_too_large");
  const result = managementSchema.parse(
    await supplyRequest(base, signal, suffix, body, undefined, transport)
  );
  if (
    result.hostKey !== host ||
    result.apiProviders[local]?.definitionId !== definition ||
    result.apiProviders[local].definitionRevision !== def.definitionRevision
  )
    throw new SupplyFailure("revision_conflict");
  return result;
}
