import type { Directory } from "../supply/definitions";
import type { KeySeed } from "./keys";

export type ModelGroup = {
  id: string;
  name: string;
  description: string;
  enabled: boolean;
  revision: number;
  assignments: Record<string, string>;
};
export type GroupDraft = ModelGroup & { recommended: boolean };
export type GroupStart = {
  user?: string;
  group?: string;
  service?: KeySeed;
  create?: boolean;
};
export type MakerRoutes = Map<string, Map<string, string[]>>;

// Only exact, registered maker/channel pairs are eligible for group design.
// Disabled models remain in the definition, independent of account capacity.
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
  const pairs = Object.entries(draft.assignments);
  if (!pairs.length || pairs.length > 100) return "请选择 1–100 个厂商。";
  // A stale mapping must not prevent suspension. Only unchanged pairs can
  // stay unresolved while disabled, and restoration checks every pair.
  const prior = groups.find((g) => g.id === draft.id);
  const missing = pairs.find(
    ([maker, channel]) =>
      !channel ||
      (!routes.get(maker)?.has(channel) &&
        (draft.enabled || prior?.assignments[maker] !== channel))
  );
  if (missing) return "请为 " + missing[0] + " 选择支持该厂商的渠道，或移除该厂商。";
  return "";
}

export function serviceMakers(directory: Directory, service: KeySeed) {
  const mapping = directory.apiProviders[service.channel]?.modelMapping;
  if (!mapping) return [];
  return [
    ...new Set(
      service.models.flatMap((model) => {
        const maker = directory.actualModels[model]?.modelProvider;
        return Object.hasOwn(mapping, model) && maker ? [maker] : [];
      })
    )
  ];
}
export function coversService(
  group: ModelGroup,
  service: KeySeed,
  directory: Directory
) {
  const makers = serviceMakers(directory, service);
  return (
    group.enabled &&
    !!makers.length &&
    makers.every((m) => group.assignments[m] === service.channel)
  );
}
