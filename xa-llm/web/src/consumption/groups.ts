import type { ConnectionIntent } from "./access";
import type { Directory } from "../supply/definitions";
import type { KeySeed } from "./keys";

export type GroupRoutes = Record<string, { channel: string; models: string[] }>;
export type ModelGroup = {
  id: string;
  name: string;
  description: string;
  enabled: boolean;
  revision: number;
  routes: GroupRoutes;
};
export type GroupDraft = ModelGroup & { recommended: boolean };
export type GroupStart = {
  returnKey?: boolean;
  goal?: ConnectionIntent;
  user?: string;
  group?: string;
  service?: KeySeed;
  create?: boolean;
};
export type MakerRoutes = Map<string, Map<string, string[]>>;

function configured(group?: ModelGroup) {
  return new Map(
    group?.enabled
      ? Object.values(group.routes).flatMap((r) =>
          r.models.map((model) => [model, r.channel] as const)
        )
      : []
  );
}
export function routeChanges(before?: ModelGroup, after?: ModelGroup) {
  const a = configured(before),
    b = configured(after);
  return [...new Set([...a.keys(), ...b.keys()])]
    .filter((id) => a.get(id) !== b.get(id))
    .map((model) => ({ model, from: a.get(model), to: b.get(model) }));
}

export function makerRoutes(directory: Directory): MakerRoutes {
  const routes: MakerRoutes = new Map();
  for (const [channel, definition] of Object.entries(directory.apiProviders)) {
    for (const model of Object.keys(definition.modelMapping)) {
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

export function commonChannels(routes: MakerRoutes, maker: string, selected: string[]) {
  return [...(routes.get(maker) ?? [])]
    .filter(([, supported]) => selected.every((m) => supported.includes(m)))
    .map(([channel]) => channel);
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
  const prior = groups.find((g) => g.id === draft.id);
  const pairs = Object.entries(draft.routes);
  if (!pairs.length || pairs.length > 100) return "请勾选模型，最多包含 100 个厂商。";
  const seen = new Set<string>();
  for (const [maker, { channel, models }] of pairs) {
    if (!models.length || !channel)
      return "请为 " + maker + " 选择覆盖全部勾选型号的渠道。";
    const old = prior?.routes[maker];
    for (const model of models) {
      if (seen.has(model)) return "同一模型只能选择一次。";
      seen.add(model);
      // Allow suspending a group with broken mappings, never adding or restoring them.
      if (
        !routes.get(maker)?.get(channel)?.includes(model) &&
        (draft.enabled || old?.channel !== channel || !old.models.includes(model))
      )
        return maker + " 的渠道无法覆盖 " + model + "，请换渠道或移除此型号。";
    }
  }
  return "";
}

export function serviceRoutes(directory: Directory, service: KeySeed) {
  const mapping = directory.apiProviders[service.channel]?.modelMapping;
  const result: GroupRoutes = Object.create(null);
  for (const model of new Set(service.models)) {
    const maker = directory.actualModels[model]?.modelProvider;
    if (mapping && Object.hasOwn(mapping, model) && maker)
      (result[maker] ??= { channel: service.channel, models: [] }).models.push(model);
  }
  return result;
}

export function coversService(
  group: ModelGroup,
  service: KeySeed,
  directory: Directory
) {
  const routes = serviceRoutes(directory, service);
  return (
    group.enabled &&
    !!service.models.length &&
    Object.values(routes).flatMap((r) => r.models).length ===
      new Set(service.models).size &&
    Object.entries(routes).every(
      ([m, r]) =>
        group.routes[m]?.channel === service.channel &&
        r.models.every((id) => group.routes[m].models.includes(id))
    )
  );
}
