import type { ChatCatalog } from "../chat/source";
import type { Choices, PersonalKey } from "./keys";
export const clients = {
  claude: "Claude Code",
  desktop: "Claude Desktop",
  pi: "Pi",
  sdk: "Anthropic SDK",
  http: "HTTP"
} as const;
export type Client = keyof typeof clients;
export type GuideIntent = {
  destination: "guide";
  client: Client;
  model?: string;
  maker?: string;
  native?: boolean;
  keyId?: string;
  selectedModels?: string[];
};
export type ConnectionIntent =
  | GuideIntent
  | { destination: "playground"; model: string; keyId?: string };

export type GuideModel = {
  id: string;
  maker: string;
  name: string;
  coding: boolean;
  aliases: string[];
  desktop: string[];
};

export function guideModels(catalog: ChatCatalog, client: Client | "playground") {
  const ordinary = new Set(catalog.playgroundModels);
  const models: GuideModel[] = [];
  for (const id of new Set(catalog.models)) {
    if (catalog.videoModels?.includes(id)) continue;
    const coding = !ordinary.has(id);
    if (coding && client !== "claude") continue;
    models.push({
      id,
      coding,
      maker: catalog.modelProviders?.[id] ?? "",
      name: catalog.modelDisplayNames?.[id] || id,
      aliases: catalog.aliases?.[id] ?? [],
      desktop: catalog.desktopAliases?.[id] ?? []
    });
  }
  return models;
}

// The server authorizes an actual model for exactly one assigned channel of its maker.
export function channelFor(
  assignments: Record<string, string>,
  choices: Choices,
  id: string,
  maker: string
) {
  const channel = Object.hasOwn(assignments, maker) ? assignments[maker] : undefined;
  return maker && channel && choices[channel]?.models?.[id] === maker
    ? channel
    : undefined;
}
export function assigned(key: PersonalKey) {
  if (key.enabled === false || key.expired) return {};
  return key.effectiveAssignments ?? key.assignments;
}
export function forKey(models: GuideModel[], choices: Choices, key: PersonalKey) {
  return models.filter((m) => channelFor(assigned(key), choices, m.id, m.maker));
}

// For an issuance with no individual target the chosen channel must cover at
// least one model the requested client can use. Extra makers remain optional.
export function requestedModels(catalog: ChatCatalog, goal: ConnectionIntent) {
  if (
    goal.destination === "guide" &&
    goal.model &&
    catalog.videoModels?.includes(goal.model)
  ) {
    const id = goal.model;
    return [
      {
        id,
        maker: catalog.modelProviders?.[id] ?? "",
        name: catalog.modelDisplayNames?.[id] || id,
        coding: false,
        aliases: catalog.aliases?.[id] ?? [],
        desktop: []
      }
    ];
  }
  const client = goal.destination === "guide" ? goal.client : "playground";
  const mapped = goal.destination === "guide" && client === "desktop" && !goal.native;
  return guideModels(catalog, client).filter(
    (m) =>
      (!goal.model || m.id === goal.model) &&
      (goal.destination !== "guide" || !goal.maker || m.maker === goal.maker) &&
      (!mapped || m.desktop.length > 0)
  );
}
export function coversRequest(
  models: GuideModel[],
  choices: Choices,
  assignments: Record<string, string>
) {
  return models.some((m) => !!channelFor(assignments, choices, m.id, m.maker));
}
export type AccessDecision =
  | { state: "ready"; keyId?: string; channel?: string }
  | { state: "choose-key"; keyIds: string[] }
  | { state: "create-key"; channels: string[] }
  | { state: "coding-only" }
  | { state: "unavailable"; reason: string };
export function decide(
  catalog: ChatCatalog,
  model: string,
  keys: PersonalKey[],
  choices: Choices,
  selected?: string
): AccessDecision {
  const unavailable = (reason: string): AccessDecision => ({
    state: "unavailable",
    reason
  });
  if (!catalog.models.includes(model))
    return unavailable("当前模型不在可用范围，请核对用户组和个人 Key 的渠道选择。");
  if (!catalog.playgroundModels.includes(model)) return { state: "coding-only" };
  if (!catalog.consumptionEnabled) return { state: "ready" };
  const maker = catalog.modelProviders?.[model];
  if (!maker) return unavailable("模型缺少厂商归属，请联系管理员。");
  if (selected) {
    const key = keys.find((k) => k.keyId === selected);
    if (!key) return unavailable("原 Key 已失效或撤销，请重新选择。");
    if (key.enabled === false || key.expired)
      return unavailable(
        key.enabled === false
          ? "个人 Key 已暂停，请恢复或重新选择。"
          : "个人 Key 已过期，请延长有效期或重新选择。"
      );
    const channel = channelFor(assigned(key), choices, model, maker);
    if (channel) return { state: "ready", keyId: selected, channel };
    const preferred = assigned(key)[maker];
    return unavailable(
      !preferred
        ? "当前 Key 未分配该厂商。"
        : choices[preferred]
          ? "所选渠道未提供此模型。"
          : "当前渠道授权不可用，请核对授权。"
    );
  }
  const channels = Object.keys(choices).filter(
    (id) => choices[id].models[model] === maker
  );
  if (!channels.length)
    return unavailable("没有获准且支持此模型的渠道，请联系管理员核对渠道授权。");
  const matches = keys.filter((key) =>
    channelFor(assigned(key), choices, model, maker)
  );
  if (!matches.length) return { state: "create-key", channels };
  if (matches.length > 1)
    return { state: "choose-key", keyIds: matches.map((k) => k.keyId) };
  return {
    state: "ready",
    keyId: matches[0].keyId,
    channel: assigned(matches[0])[maker]
  };
}
export function explanation(result: AccessDecision) {
  switch (result.state) {
    case "ready":
      return "";
    case "unavailable":
      return result.reason;
    case "choose-key":
      return "有 " + result.keyIds.length + " 把可用 Key，请选择本次输入去向。";
    case "create-key":
      return "有 " + result.channels.length + " 个渠道支持此模型，请先创建个人 Key。";
    case "coding-only":
      return "仅限编码用途，请在接入指南中选择支持的编码客户端。";
  }
}
