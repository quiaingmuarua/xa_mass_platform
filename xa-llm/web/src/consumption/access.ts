import type { ChatCatalog } from "../chat/source";
import type { Choices, ConsumptionGroup, PersonalKey } from "./keys";
import type { Destination } from "../chat/session";
import { textDimensions, type Protocol } from "../shared/protocols";
export type NativeProtocol = Protocol;
export const textProtocols = textDimensions.map((p) => p.protocol);

export function supports(
  choice: Choices[string] | undefined,
  model: string,
  protocol: NativeProtocol = "anthropic_messages"
) {
  if (!choice || !Object.hasOwn(choice.models, model)) return false;
  return choice.modelsByProtocol
    ? !!choice.modelsByProtocol[protocol]?.includes(model)
    : (choice.protocol ?? "anthropic_messages") === protocol;
}
export function protocolLabel(
  choice: Choices[string] | undefined,
  model?: string,
  maker?: string
) {
  if (!choice) return "";
  const has = (name: NativeProtocol) =>
    model
      ? supports(choice, model, name)
      : Object.keys(choice.models).some(
          (id) => (!maker || choice.models[id] === maker) && supports(choice, id, name)
        );
  return [
    has("anthropic_messages") && "Messages",
    has("openai_responses") && "Responses",
    has("seedance") && "Seedance"
  ]
    .filter(Boolean)
    .join(" · ");
}

export const clients = {
  claude: "Claude Code",
  codex: "Codex",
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
  group?: string;
  protocol?: "responses" | "messages";
  channel?: string;
};
export function guideLocation(goal: GuideIntent) {
  return {
    path: "/llm/guide",
    query: {
      model: goal.model,
      group: goal.group,
      maker: goal.maker,
      keyId: goal.keyId,
      client: goal.client,
      protocol: goal.protocol,
      channel: goal.channel,
      native: goal.native ? "1" : undefined
    }
  };
}

export type ConnectionIntent =
  | GuideIntent
  | {
      destination: "playground";
      protocol?: "messages" | "responses";
      model: string;
      keyId?: string;
      channel?: string;
      group?: string;
    };

export function protocolFor(goal?: ConnectionIntent, video = false): NativeProtocol {
  if (video) return "seedance";
  if (goal?.destination === "playground" && goal.protocol === "responses")
    return "openai_responses";
  return goal?.destination === "guide" &&
    (goal.client === "codex" ||
      (goal.client === "http" && goal.protocol === "responses"))
    ? "openai_responses"
    : "anthropic_messages";
}

export function matchingChannels(
  choices: Choices,
  model: string,
  maker: string,
  protocol: NativeProtocol,
  channel?: string
) {
  return Object.keys(choices).filter(
    (id) =>
      (!channel || id === channel) &&
      supports(choices[id], model, protocol) &&
      choices[id].models[model] === maker
  );
}

// An extension must be strictly additive, including unavailable or suspended destinations.
export function canExtend(key: PersonalKey, maker: string, choices: Choices) {
  return (
    !key.groupIdentity &&
    !!maker &&
    key.enabled !== false &&
    !key.expired &&
    !key.unavailable?.length &&
    !Object.hasOwn(key.assignments, maker) &&
    Object.keys(key.assignments).length < 100 &&
    Object.entries(key.assignments).every(
      ([m, id]) =>
        assigned(key)[m] === id &&
        choices[id] &&
        Object.values(choices[id].models).includes(m)
    )
  );
}

export type GuideModel = {
  id: string;
  maker: string;
  name: string;
  aliases: string[];
  desktop: string[];
};

export function guideModels(catalog: ChatCatalog) {
  const models: GuideModel[] = [];
  for (const id of new Set(catalog.models)) {
    if (catalog.videoModels?.includes(id)) continue;
    models.push({
      id,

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
  maker: string,
  protocol: NativeProtocol = "anthropic_messages",
  expected?: string
) {
  const channel = Object.hasOwn(assignments, maker) ? assignments[maker] : undefined;
  return maker &&
    channel &&
    (!expected || expected === channel) &&
    supports(choices[channel], id, protocol) &&
    choices[channel]?.models?.[id] === maker
    ? channel
    : undefined;
}
export function assigned(key: PersonalKey) {
  if (
    key.enabled === false ||
    key.expired ||
    (key.groupState && key.groupState !== "active")
  )
    return {};
  return key.effectiveAssignments ?? key.assignments;
}
export function forKey(
  models: GuideModel[],
  choices: Choices,
  key: PersonalKey,
  protocol: NativeProtocol = "anthropic_messages",
  expected?: string
) {
  const routes = assigned(key);
  return models.filter((m) =>
    channelFor(routes, choices, m.id, m.maker, protocol, expected)
  );
}

// For an issuance with no individual target the chosen channel must cover at
// least one model the requested client can use. Extra makers remain optional.
export function requestedModels(catalog: ChatCatalog, goal: ConnectionIntent) {
  if (goal.model && catalog.videoModels?.includes(goal.model)) {
    const id = goal.model;
    return [
      {
        id,
        maker: catalog.modelProviders?.[id] ?? "",
        name: catalog.modelDisplayNames?.[id] || id,
        aliases: catalog.aliases?.[id] ?? [],
        desktop: []
      }
    ];
  }
  const client = goal.destination === "guide" ? goal.client : "playground";
  const mapped = goal.destination === "guide" && client === "desktop" && !goal.native;
  return guideModels(catalog).filter(
    (m) =>
      (!goal.model || m.id === goal.model) &&
      (goal.destination !== "guide" || !goal.maker || m.maker === goal.maker) &&
      (!mapped || m.desktop.length > 0)
  );
}
export function coversRequest(
  models: GuideModel[],
  choices: Choices,
  assignments: Record<string, string>,
  protocol: NativeProtocol = "anthropic_messages",
  expected?: string
) {
  return models.some(
    (m) => !!channelFor(assignments, choices, m.id, m.maker, protocol, expected)
  );
}
// A choice is one complete route. Never combine a grant from one group
// with a protocol, assignment or price from another one.
export type ConsumptionTarget = {
  model: string;
  keyId?: string;
  group?: string;
  channel?: string;
  protocol?: NativeProtocol;
};
type Offer = {
  group?: ConsumptionGroup;
  channel: string;
  choice: Choices[string];
  protocols: NativeProtocol[];
};
export type RouteMatch = Offer & { key: PersonalKey };

export function decide(
  catalog: ChatCatalog,
  target: ConsumptionTarget,
  keys: PersonalKey[],
  choices: Choices,
  groups?: ConsumptionGroup[]
) {
  const { model, protocol, keyId } = target;
  const maker = catalog.modelProviders?.[model];
  const video = catalog.videoModels?.includes(model);
  const requested: NativeProtocol[] = video ? ["seedance"] : textProtocols;
  const offers: Offer[] = [];
  const matches: RouteMatch[] = [];
  const reject = (reason: string) => ({
    state: "unavailable" as const,
    offers,
    matches,
    reason,
    selected: undefined
  });
  if (!catalog.models.includes(model))
    return reject("当前模型不在可用范围，请核对用户组和个人 Key 的渠道选择。");
  if (!video && !catalog.playgroundModels.includes(model))
    return reject("当前模型不支持 Playground 对话。");
  if (!catalog.consumptionEnabled && !groups)
    return {
      state: "ready" as const,
      offers,
      matches,
      selected: undefined,
      reason: ""
    };
  if (!maker) return reject("模型缺少厂商归属，请联系管理员。");
  const byGroup = new Map<string | undefined, Map<string, Offer>>();
  function add(channels: Choices, group?: ConsumptionGroup) {
    if (target.group && group?.groupIdentity !== target.group) return;
    if (group && (!group.enabled || group.pending.some((p) => p.maker === maker)))
      return;
    const byChannel = new Map<string, Offer>();
    for (const [channel, choice] of Object.entries(channels)) {
      if (target.channel && channel !== target.channel) continue;
      if (!Object.hasOwn(choice.models, model) || choice.models[model] !== maker)
        continue;
      const protocols = requested.filter((p) => supports(choice, model, p));
      if (!protocols.length || (protocol && !protocols.includes(protocol))) continue;
      const offer = { group, channel, choice, protocols };
      offers.push(offer);
      byChannel.set(channel, offer);
    }
    if (byChannel.size) byGroup.set(group?.groupIdentity, byChannel);
  }
  if (groups) for (const group of groups) add(group.channels, group);
  else add(choices);
  for (const key of keys) {
    const channel = assigned(key)[maker];
    const offer = channel && byGroup.get(key.groupIdentity)?.get(channel);
    if (offer) matches.push({ ...offer, key });
  }
  const selected = keyId
    ? matches.find((m) => m.key.keyId === keyId)
    : matches.length === 1 && byGroup.size === 1
      ? matches[0]
      : undefined;
  if (keyId && !selected) {
    const k = keys.find((k) => k.keyId === keyId);
    if (!k) return reject("原 Key 已失效或撤销，请重新选择。");
    if (k.enabled === false) return reject("个人 Key 已暂停，请恢复或重新选择。");
    if (k.expired) return reject("个人 Key 已过期，请延长有效期或重新选择。");
    if (k.groupState && k.groupState !== "active")
      return reject("当前 Key 的消费组不可用，请核对成员资格或恢复 Key。");
    if (target.group && target.group !== k.groupIdentity)
      return reject("当前 Key 不属于指定的消费组，请重新选择。");
    if (!assigned(k)[maker])
      return reject("当前 Key 未分配该厂商，或渠道授权需要确认。");
    return reject("所选 Key 不支持当前型号、协议或指定渠道，请重新选择。");
  }
  if (!offers.length)
    return reject("没有获准且支持此型号和协议的渠道，请核对授权或待确认的渠道。");
  const state = selected
    ? "ready"
    : !matches.length && byGroup.size === 1
      ? "create-key"
      : "choose-key";
  return { state, offers, matches, selected, reason: "" };
}

export function destinationFor(
  model: string,
  match: RouteMatch,
  authorization: string,
  protocol: NativeProtocol = match.protocols[0]
): Destination {
  if (!match.protocols.includes(protocol)) throw new Error("当前消费身份不支持此协议");
  return {
    model,
    channel: match.channel,
    keyId: match.key.keyId,
    group: match.group?.groupIdentity,
    authorization,
    ...(protocol === "seedance" ? { video: true } : { protocol })
  };
}
