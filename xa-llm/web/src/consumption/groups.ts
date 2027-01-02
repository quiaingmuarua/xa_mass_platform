import { mappings, modelIds } from "../shared/protocols";
import { protocolFor, type ConnectionIntent, type GuideIntent } from "./access";
import type { Directory } from "../supply/definitions";
import type { KeySeed } from "./keys";
import { multiplierSchema, type Price, type Rates } from "../shared/pricing";

export type Grants = Record<
  string,
  {
    scope: "all" | "selected";
    models: string[];
    multiplier: string;
    videoEnabled?: boolean;
  }
>;
export type FixedRoute = {
  channel: string;
  scope: "all" | "selected";
  models: string[];
  videoEnabled: boolean;
};
export type FixedRoutes = Record<string, FixedRoute>;
export type GroupSettings = {
  id: string;
  name: string;
  description: string;
  revision: number;
  enabled: boolean;
  userConcurrency: number;
  chargeCredits: boolean;
  multiplier: string;
  routes: FixedRoutes;
};
export type FixedGroup = GroupSettings & { groupIdentity: string };
export type GroupDirectory = {
  revision: number;
  definitionRevision: number;
  groups: FixedGroup[];
  users: {
    id: string;
    name: string;
    eligible: boolean;
    groups: string[];
    keys: Record<string, number>;
  }[];
  prices: Record<string, Price>;
};
export type GroupEdit =
  | { action: "save"; draft: GroupSettings }
  | { action: "delete"; identity: string }
  | { action: "member"; user: string; groups: string[] }
  | { action: "members"; identity: string; users: string[] }
  | {
      action: "price";
      channel: string;
      model: string;
      rates: Rates;
    };
export type GroupReview = {
  title: string;
  added: string[];
  removed: string[];
  switches: { maker: string; from: string; to: string }[];
  prices: string[];
  users: number;
  keys: number;
  confirmations: number;
  confirmation: string;
};
export type ModelGroup = {
  routes?: FixedRoutes;
  multiplier?: string;
  id: string;
  name: string;
  description: string;
  enabled: boolean;
  chargeCredits?: boolean;
  userConcurrency?: number;
  revision: number;
  channels: Grants;
  defaults: Record<string, string>;
};
export type GroupDraft = ModelGroup & { recommended: boolean };
export type GroupStart = {
  returnKey?: boolean;
  extend?: boolean;
  goal?: ConnectionIntent;
  user?: string;
  group?: string;
  service?: KeySeed;
  create?: boolean;
};
export type MakerRoutes = Map<string, Map<string, string[]>>;

// Resolve "all" inside one maker. An aggregator never grants its other makers implicitly.
export function fixedGrants(
  routes: FixedRoutes,
  multiplier: string,
  d: Directory
): Grants {
  const channels: Grants = Object.create(null);
  for (const [maker, r] of Object.entries(routes)) {
    const ids = modelIds(d.apiProviders[r.channel]).filter(
      (m) => d.actualModels[m]?.modelProvider === maker
    );
    const selected = ids.filter(
      (m) =>
        (r.scope === "all" || r.models.includes(m)) &&
        (r.videoEnabled || d.actualModels[m].kind !== "video")
    );
    const grant = (channels[r.channel] ??= {
      scope: "selected",
      models: [],
      multiplier,
      videoEnabled: false
    });
    grant.models.push(...selected);
    grant.videoEnabled ||= r.videoEnabled;
  }
  return channels;
}
export function grants(group: ModelGroup | undefined, d: Directory) {
  const channels = group?.routes
    ? fixedGrants(group.routes, group.multiplier!, d)
    : (group?.channels ?? {});
  return Object.entries(channels).map(([channel, g]) => {
    const models = g.scope === "all" ? modelIds(d.apiProviders[channel]) : g.models;
    const active = g.videoEnabled
      ? models
      : models.filter((m) => d.actualModels[m]?.kind !== "video");
    return {
      channel,
      scope: g.scope,
      stopped: active.length < models.length,
      multiplier: g.multiplier,
      models,
      active
    };
  });
}
export function groupModels(group: ModelGroup | undefined, d: Directory) {
  return [...new Set(grants(group, d).flatMap((r) => r.active))];
}
export function routeChanges(
  before: ModelGroup | undefined,
  after: ModelGroup | undefined,
  d: Directory
) {
  const rows = (g: ModelGroup | undefined) =>
    g?.enabled
      ? grants(g, d).flatMap((r) =>
          r.active.map((model) => ({ model, channel: r.channel }))
        )
      : [];
  const diff = (a: typeof left, b: typeof left) =>
    a.filter((x) => !b.some((y) => y.model === x.model && y.channel === x.channel));
  const left = rows(before),
    right = rows(after);
  return [
    ...diff(left, right).map((x) => ({ model: x.model, from: x.channel, to: "" })),
    ...diff(right, left).map((x) => ({ model: x.model, to: x.channel, from: "" }))
  ];
}

export function makerRoutes(directory: Directory): MakerRoutes {
  const routes: MakerRoutes = new Map();
  for (const [channel, definition] of Object.entries(directory.apiProviders)) {
    for (const model of modelIds(definition)) {
      const maker = directory.actualModels[model]?.modelProvider;
      if (!maker || !Object.hasOwn(directory.modelProviders, maker)) continue;
      if (!routes.has(maker)) routes.set(maker, new Map());
      const channels = routes.get(maker)!;
      if (!channels.has(channel)) channels.set(channel, []);
      channels.get(channel)!.push(model);
    }
  }
  return routes;
}

export function optionsFor(channels: Grants, routes: MakerRoutes) {
  const result = new Map<string, string[]>();
  const selected = new Set(Object.keys(channels));
  for (const [maker, choices] of routes) {
    const allowed = [...choices]
      .filter(
        ([id, models]) =>
          selected.has(id) &&
          (channels[id].scope === "all" ||
            models.some((m) => channels[id].models.includes(m)))
      )
      .map(([id]) => id);
    if (allowed.length) result.set(maker, allowed);
  }
  return result;
}

export function groupProblem(
  draft: GroupDraft,
  groups: ModelGroup[],
  routes: MakerRoutes
) {
  if (!draft.name.trim() || draft.name.trim().length > 64)
    return "请填写 1–64 个字符的分组名称。";
  if (
    groups.some(
      (g) =>
        g.id !== draft.id && g.name.toLowerCase() === draft.name.trim().toLowerCase()
    )
  )
    return "分组名称已存在，请换一个名称。";
  if (draft.description.length > 180) return "说明不能超过 180 个字符。";
  const entries = Object.entries(draft.channels);
  if (!entries.length || entries.length > 100) return "请选择 1–100 个 API 渠道。";
  for (const [id, grant] of entries) {
    if (!multiplierSchema.safeParse(grant.multiplier).success)
      return "消费倍率须为 0–100，最多 4 位小数。";
    const supported = new Set([...routes.values()].flatMap((r) => r.get(id) ?? []));
    if (
      !draft.enabled &&
      groups.some(
        (g) =>
          g.id === draft.id && JSON.stringify(g.channels[id]) === JSON.stringify(grant)
      )
    )
      continue;
    if (new Set(grant.models).size !== grant.models.length)
      return "同一型号只能选择一次。";
    const invalid = grant.models.find((m) => !supported.has(m));
    if (invalid) return "请核对渠道型号 " + invalid;
    if (!supported.size) return "渠道缺少有效型号，请先核对模型映射。";
    if (
      grant.scope === "selected" &&
      (!grant.models.length || grant.models.some((m) => !supported.has(m)))
    )
      return "请为限定范围的渠道选择有效型号。";
  }
  const options = optionsFor(draft.channels, routes);
  if (Object.entries(draft.defaults).some(([m, c]) => !options.get(m)?.includes(c)))
    return "请核对默认渠道。";
  return "";
}

export function serviceGoal(
  directory: Directory,
  service: KeySeed,
  model = service.models[0]
): GuideIntent {
  const channel = service.channel;
  const pairs = mappings(
    directory.apiProviders[channel],
    service.modelsByProtocol
  ).filter((m) => m.id === model);
  const client = pairs.some((m) => m.protocol === "anthropic_messages")
    ? "claude"
    : pairs.some((m) => m.protocol === "openai_responses")
      ? "codex"
      : "http";
  return { destination: "guide", model, channel, client };
}

export function targetRoutes(directory: Directory, goal?: ConnectionIntent) {
  if (!goal?.model) return [];
  const protocol = protocolFor(
    goal,
    directory.actualModels[goal.model]?.kind === "video"
  );
  return Object.entries(directory.apiProviders).flatMap(([channel, api]) =>
    (!goal.channel || goal.channel === channel) &&
    mappings(api).some((r) => r.protocol === protocol && r.id === goal.model)
      ? [{ channel, models: [goal.model!] }]
      : []
  );
}

export function coversService(
  group: ModelGroup,
  service: KeySeed,
  directory: Directory
) {
  const offered = grants(group, directory).find((r) => r.channel === service.channel);
  return (
    group.enabled &&
    !!offered &&
    !!service.models.length &&
    service.models.every((m) => offered.active.includes(m))
  );
}
