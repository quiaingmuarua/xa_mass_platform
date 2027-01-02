import {
  SupplyFailure,
  accountScope,
  validTargets,
  accountTargets,
  type Management,
  type QuotaSettings,
  type EditSupply,
  type Verification
} from "../supply/managed";
import { type ModelScope, protocolModels, routeEntries } from "../shared/protocols";
import { makers, presets } from "../supply/references";
import {
  createMeter,
  checkFixedWrite,
  sampleTokens,
  type Simulation,
  estimate,
  type PreviewCall
} from "./meter";
import { createGroupAccess } from "./groups";
import { supports } from "../consumption/access";
import type { PersonalKey } from "../consumption/keys";
import type { Declaration } from "../supply/summary";
import {
  type Directory,
  type Definition,
  directorySchema,
  localTarget,
  protocolRoutes,
  type Endpoints,
  sameMapping
} from "../supply/definitions";
import { shallowRef } from "vue";
import { previewPrice, previewReference, seedProfiles } from "./library";
import { mergeFacts } from "../reference/profile";
import { referenceModel } from "../reference/pricing";
import type { Reference } from "../reference/catalog";
import { createVideoTasks } from "./videos";
import { createChatMock, mockResponse } from "../chat/mock";
import type { ChatSource, Diagnostics } from "../chat/source";
import { sampleCalls } from "../usage/preview";
import { changeListing, hosts } from "./edit";

export interface Listing {
  id: string;
  maker: string;
  aliases: string[];
}
export interface Channel {
  protocols?: Management["apiProviders"][string]["protocols"];
  anonymous?: boolean;
  definitionId?: string;
  definitionRevision?: number;
  host: string;
  id: string;
  endpoint: string;
  auth: "bearer" | "x-api-key";
  mapping: Record<string, string>;
}
export interface Instance {
  modelsByProtocol?: ModelScope;
  stopVideo?: boolean;
  // An older offline summary can disagree with the current Host.
  settings?: QuotaSettings;
  cooldownUntil?: number;
  quota?: {
    remaining: number[];
    expired: boolean;
    failed?: boolean;
    now: number;
    automatic: number;
    until: number;
  };
  checkedCount?: number;
  disabled?: boolean;
  draining?: boolean;
  workerPrefix: string;
  host: string;
  id: string;
  channel: string;
  models: string[];
  count: number;
  credential: string;
  usage: string;
}
function listing(id: string, maker = ""): Listing {
  return { id, maker, aliases: [] };
}
const [local, lab, edge] = hosts;
// An existing demo deployment with saved mappings, independent of the catalog picker.
const savedRoutes = {
  "opencode-go": [
    ["glm-5.3", "Zhipu", "GLM 5.3", "glm-5.3"],
    ["kimi-k3.1-pro", "Moonshot", "Kimi K3.1 Pro", "kimi-k3.1-pro"]
  ],
  "deepseek-direct": [
    ["deepseek-flash", "DeepSeek", "DeepSeek Flash", "deepseek-flash"],
    ["deepseek-pro", "DeepSeek", "DeepSeek Pro", "deepseek-v4-pro"]
  ],
  "anthropic-direct": [
    ["claude-sonnet-5-5", "Anthropic", "Claude Sonnet 5.5", "claude-sonnet-5-5"],
    ["claude-haiku-5-5", "Anthropic", "Claude Haiku 5.5", "claude-haiku-5-5"],
    ["claude-opus-5-5", "Anthropic", "Claude Opus 5.5", "claude-opus-5-5"]
  ]
} as const;
function prepareDirectory(directory: Directory, models: Listing[]) {
  for (const service of presets) {
    if (service.id === "ark-native") continue;
    const modelMapping: Record<string, string> = {};
    for (const [id, maker, name, upstream] of savedRoutes[service.id]) {
      directory.modelProviders[maker] ??= { displayName: makers[maker].name };
      if (!Object.hasOwn(directory.actualModels, id)) models.push(listing(id, maker));
      directory.actualModels[id] ??= {
        displayName: name,
        modelProvider: maker
      };
      modelMapping[id] = upstream;
    }
    directory.apiProviders[service.id] = {
      displayName: service.name,
      addressMode: "fixed",
      authentication: service.auth,
      endpoint: service.endpoint,
      definitionRevision: 1,
      modelMapping
    };
  }
  // Catalog and Key access are independent of an online Provider.
  directory.apiProviders["deepseek-responses"] = {
    displayName: "DeepSeek Codex",
    addressMode: "fixed",
    authentication: "bearer",
    endpoint: "https://api.deepseek.com/responses",
    protocol: "openai_responses",
    definitionRevision: 1,
    modelMapping: { "deepseek-flash": "deepseek-flash" }
  };
}
const officialTargets = {
  "https://magpie.example.com/v1/messages": "magpie",
  "https://api.deepseek.com/anthropic/v1/messages": "deepseek",
  "https://opencode.ai/inference/go/anthropic/v1/messages": "opencode-go"
} as const;
function initial(
  fleet = false,
  prepared = true,
  official = false,
  strict = false,
  fixedGroups = false
) {
  const a = "deepseek-flash",
    b = "deepseek-pro",
    c = "qwen3-1.7b",
    d = "qwen3-0.6b",
    e = "claude-haiku-5-5",
    f = "gemini-3.1-flash-lite",
    g = "claude-haiku-4.5",
    h = "qwen-coder",
    i = "mistral-small";
  const models: Listing[] = [
    [a, "DeepSeek"],
    [b, "DeepSeek"],
    [c, "Qwen"],
    [d, "Qwen"],
    [e, "Anthropic"],
    [f, "Google"],
    [g, "Anthropic"],
    [h, "Qwen"],
    [i, "Mistral"]
  ].map(([id, maker]) => ({
    ...listing(id, maker),
    aliases: id === a ? ["claude-sonnet-5"] : []
  }));
  const channels: Channel[] = [];
  const instances: Instance[] = [];
  function route(
    host: string,
    id: string,
    mapping: Record<string, string>,
    auth: Channel["auth"] = "bearer"
  ) {
    channels.push({
      host,
      id,
      mapping,
      auth,
      endpoint: "https://" + id + ".example.com/v1/messages"
    });
  }
  route(local, "direct", { [a]: "deepseek-v4-flash", [b]: "deepseek-v4-pro" });
  if (strict && prepared)
    channels[channels.length - 1].endpoint =
      "https://api.deepseek.com/anthropic/v1/messages";
  route(local, "gateway", {
    [f]: "google/models/gemini-3.1-flash-lite",
    [a]: "vendor/deepseek-v4-flash",
    "future-model": "vendor/future"
  });
  route(
    lab,
    "aggregator",
    {
      [a]: "vendor/deepseek-v4-flash",
      [b]: "vendor/deepseek-v4-pro",
      [e]: "anthropic/haiku",
      [f]: "google/models/gemini-3.1-flash-lite",
      [g]: "copilot/claude-haiku-4.5"
    },
    "x-api-key"
  );
  route(lab, "gateway", { [f]: "google/flash", [g]: "vendor/haiku-45" });
  route(edge, "local-qwen", {
    [c]: c,
    [d]: d,
    [h]: "qwen/coder",
    "qwen-next": "qwen/next"
  });
  route(edge, "research", { [c]: "qwen/1.7b", [d]: "qwen/0.6b" });
  function supply(
    host: string,
    id: string,
    channel: string,
    models: string[],
    count: number,
    usage: string,
    modelsByProtocol?: Instance["modelsByProtocol"]
  ) {
    instances.push({
      ...(strict && prepared && modelsByProtocol ? { modelsByProtocol } : {}),
      workerPrefix: crypto.randomUUID().slice(0, -5),
      host,
      id,
      channel,
      models,
      count,
      usage,
      credential: "模拟凭据 " + String(instances.length + 1).padStart(2, "0")
    });
  }
  supply(lab, "primary", "aggregator", [a, b, e], 5, "subscription");
  supply(lab, "backup", "aggregator", [a, g, f], 3, "subscription");
  supply(lab, "gateway-01", "gateway", [f, g], 4, "pay-as-you-go");
  supply(local, "direct-01", "direct", [a, b], 8, "pay-as-you-go", {
    anthropic_messages: [a, b],
    openai_responses: [a]
  });
  supply(local, "direct-02", "direct", [a], 4, "pay-as-you-go", {
    anthropic_messages: [a]
  });
  supply(local, "gateway-01", "gateway", [a, f, "future-model"], 3, "subscription");
  supply(edge, "qwen-01", "local-qwen", [c, d, "qwen-next"], 3, "self-hosted");
  supply(edge, "qwen-02", "local-qwen", [h, c], 2, "self-hosted");
  supply(edge, "research-01", "research", [d, c], 2, "self-hosted");
  supply(edge, "legacy", "", [d], 1, "");
  if (official) {
    for (const [url, preset] of Object.entries(officialTargets)) {
      const isGo = preset === "opencode-go";
      const isMagpie = preset === "magpie";
      const id = isMagpie ? "magpie-demo" : isGo ? "go-demo" : "balance-demo";
      channels.push({
        host: local,
        id,
        auth: "bearer",
        mapping: {
          [a]: isMagpie
            ? "sim-a/fake-flash"
            : isGo
              ? "deepseek-v4-flash"
              : "deepseek-flash"
        },
        endpoint: url
      });
      supply(
        local,
        id,
        id,
        [a],
        8,
        isGo || isMagpie ? "subscription" : "pay-as-you-go"
      );
      instances[instances.length - 1].settings = isMagpie
        ? { mode: "observe", source: "magpie" }
        : isGo
          ? { mode: "protect" }
          : { mode: "observe", currency: "CNY", referenceBalance: 100 };
      if (isGo) supply(local, "go-peer", id, [a], 4, "subscription");
    }
  }
  const directory: Directory = {
    revision: 1,
    schemaVersion: 2,
    desktopMappings: {
      DeepSeek: { enabled: true, models: { "claude-sonnet-5": a, "claude-opus-5": b } },
      Qwen: { enabled: false, models: { "claude-sonnet-5": c } }
    },
    modelProviders: Object.fromEntries(
      models.filter((m) => m.maker).map((m) => [m.maker, { displayName: m.maker }])
    ),
    actualModels: Object.fromEntries(
      models.map((m) => [
        m.id,
        {
          modelProvider: m.maker || undefined,
          aliases: m.aliases
        }
      ])
    ),
    apiProviders: {}
  };
  if (prepared) prepareDirectory(directory, models);
  for (const route of channels) {
    for (const key of Object.keys(route.mapping)) {
      if (Object.hasOwn(directory.actualModels, key)) continue;
      directory.actualModels[key] = {};
      models.push(listing(key));
    }
    if (route.id === "gateway" && route.host !== local) continue;
    const host = route.id === "local-qwen";
    directory.apiProviders[route.id] = {
      displayName: host
        ? "Local Qwen"
        : route.id === "direct"
          ? "DeepSeek Direct"
          : route.id,
      addressMode: host ? "host" : "fixed",
      authentication: host ? "none" : route.auth,
      endpoint: host ? undefined : route.endpoint,
      modelMapping: { ...route.mapping },
      definitionRevision: 1
    };
    if (strict && prepared && route.id === "direct") {
      route.protocols = directory.apiProviders.direct.protocols = {
        anthropic_messages: {
          addressMode: "fixed",
          authentication: "bearer",
          endpoint: route.endpoint,
          modelMapping: { ...route.mapping }
        },
        openai_responses: {
          addressMode: "fixed",
          authentication: "bearer",
          endpoint: "https://api.deepseek.com/responses",
          modelMapping: { [a]: "deepseek-flash" }
        }
      };
    }
    if (
      route.id === "direct" ||
      route.id === "aggregator" ||
      (strict && route.host === local)
    ) {
      route.definitionId = route.id;
      route.definitionRevision = 1;
    }
  }
  if (strict && prepared) {
    const model = "doubao-seedance-2-0-fast-260128";
    models.push(listing(model, "ByteDance"));
    directory.modelProviders.ByteDance = { displayName: "ByteDance" };
    directory.actualModels[model] = {
      modelProvider: "ByteDance",
      kind: "video"
    };
    const endpoint = "https://video.example.com/api/v3/contents/generations/tasks";
    directory.apiProviders.video = {
      displayName: "Seedance 视频",
      addressMode: "fixed",
      authentication: "bearer",
      protocol: "seedance",
      endpoint,
      definitionRevision: 1,
      modelMapping: { [model]: model }
    };
    channels.push({
      host: local,
      id: "video",
      mapping: { [model]: model },
      auth: "bearer",
      endpoint,
      definitionId: "video",
      definitionRevision: 1
    });
    supply(
      local,
      "video-01",
      "video",
      [model],
      2,
      "pay-as-you-go",
      fixedGroups ? { seedance: [model] } : undefined
    );
    if (fixedGroups) {
      models.push(
        listing("doubao-text", "ByteDance"),
        listing("gpt-example", "OpenAI")
      );
      directory.actualModels["doubao-text"] = {
        modelProvider: "ByteDance",
        displayName: "Doubao Text"
      };
      directory.modelProviders.OpenAI = { displayName: "OpenAI" };
      directory.actualModels["gpt-example"] = {
        modelProvider: "OpenAI",
        displayName: "GPT Example"
      };
      // A published route without an instance remains discoverable.
      directory.apiProviders["openai-demo"] = {
        displayName: "OpenAI Direct",
        protocol: "openai_responses",
        addressMode: "fixed",
        authentication: "bearer",
        endpoint: "https://openai.example.com/v1/responses",
        modelMapping: { "gpt-example": "gpt-example" },
        definitionRevision: 1
      };
      const video = directory.apiProviders.video;
      video.displayName = "火山方舟";
      const routes = {
        seedance: {
          addressMode: "fixed",
          authentication: "bearer",
          endpoint,
          modelMapping: { [model]: model }
        },
        anthropic_messages: {
          addressMode: "fixed",
          authentication: "x-api-key",
          endpoint: "https://video.example.com/api/compatible/v1/messages",
          modelMapping: { "doubao-text": "doubao-text" }
        },
        openai_responses: {
          addressMode: "fixed",
          authentication: "bearer",
          endpoint: "https://video.example.com/api/v3/responses",
          modelMapping: { "doubao-text": "doubao-text" }
        }
      } satisfies NonNullable<Channel["protocols"]>;
      video.modelMapping["doubao-text"] = "doubao-text";
      delete video.protocol;
      const installed = channels.at(-1)!;
      installed.mapping = video.modelMapping;
      installed.protocols = video.protocols = routes;
      supply(local, "ark-text", "video", ["doubao-text"], 3, "pay-as-you-go", {
        anthropic_messages: ["doubao-text"],
        openai_responses: ["doubao-text"]
      });
    }
  }
  if (fleet) {
    // The original two remote Hosts have seven accounts. Add 193 across 28
    // Hosts with repeated local IDs, and keep the normal observation limit.
    const templates = channels.filter((c) => c.host === lab || c.host === edge);
    for (let n = 1; n <= 28; n++) {
      const host =
        ["north", "south", "east", "west"][(n - 1) % 4] +
        "-node-" +
        String(n).padStart(2, "0");
      const machine = n % 2 ? lab : edge;
      for (const ch of templates)
        if (ch.host === machine)
          channels.push({ ...ch, host, mapping: { ...ch.mapping } });
      for (let j = 1; j <= (n === 28 ? 4 : 7); j++) {
        const key = String(j).padStart(2, "0");
        if (machine === lab) {
          if (j % 3)
            supply(
              host,
              "subscription-" + key,
              "aggregator",
              j % 2 ? [a, b] : [a, e],
              2,
              "subscription"
            );
          else supply(host, "gateway-" + key, "gateway", [f, g], 1, "pay-as-you-go");
        } else {
          supply(
            host,
            "local-" + key,
            j % 3 ? "local-qwen" : "research",
            j % 2 ? [c, d] : [c],
            2,
            "self-hosted"
          );
        }
      }
    }
    const changed = instances.find(
      (p) => p.host === "north-node-01" && p.id === "subscription-01"
    )!;
    changed.checkedCount = 1;
  }
  const state = { models, channels, instances, defaultModel: a, directory, strict };
  seedProfiles(directory);
  connectDemoQwen(state);
  return state;
}
export type Declarations = ReturnType<typeof initial>;

// The two seeded edge-node accounts use the anonymous Host-local definition.
// Older tab snapshots have the same mapping but lack the adopted reference.
function connectDemoQwen({ channels, instances, directory }: Declarations) {
  const route = channels.find((c) => c.host === edge && c.id === "local-qwen");
  const def = directory.apiProviders["local-qwen"];
  if (
    !route ||
    route.definitionId ||
    route.endpoint !== "https://local-qwen.example.com/v1/messages" ||
    def?.addressMode !== "host" ||
    def.authentication !== "none" ||
    def.definitionRevision !== 1 ||
    !sameMapping(route.mapping, def.modelMapping)
  )
    return;
  route.definitionId = route.id;
  route.definitionRevision = def.definitionRevision;
  route.anonymous = true;
  for (const p of instances)
    if (p.host === route.host && p.channel === route.id) p.credential = "";
}
export function workerId(p: Instance, ordinal: number) {
  return p.workerPrefix + String(ordinal).padStart(5, "0");
}
export function catalogOf(data: Declarations, manager: boolean, reference?: Reference) {
  const active = data.models;
  const models = active.map((m) => m.id),
    videoModels = active
      .filter((m) => data.directory.actualModels[m.id]?.kind === "video")
      .map((m) => m.id),
    playgroundModels = active
      .filter((m) => !videoModels.includes(m.id))
      .map((m) => m.id);
  return {
    models,
    defaultModel: data.defaultModel,
    desktopAliases: Object.fromEntries(
      active.map((m) => [
        m.id,
        Object.values(data.directory.desktopMappings ?? {}).flatMap((v) =>
          v.enabled ? Object.keys(v.models).filter((k) => v.models[k] === m.id) : []
        )
      ])
    ),
    playgroundModels,
    ...(videoModels.length ? { videoEnabled: true, videoModels } : {}),
    aliases: Object.fromEntries(
      active.filter((m) => m.aliases.length).map((m) => [m.id, m.aliases])
    ),
    modelProviders: Object.fromEntries(
      active.flatMap((m) => {
        const value = data.directory.actualModels[m.id];
        const maker = value ? value.modelProvider : m.maker;
        return maker ? [[m.id, maker]] : [];
      })
    ),
    modelProfiles: Object.fromEntries(
      active.flatMap(({ id }) => {
        const m = data.directory.actualModels[id];
        const facts = mergeFacts(
          m?.profile,
          m?.kind === "video"
            ? undefined
            : referenceModel(reference, m?.modelProvider, id)
        );
        return Object.keys(facts).length ? [[id, facts]] : [];
      })
    ),
    modelDisplayNames: Object.fromEntries(
      active.flatMap((m) =>
        data.directory.actualModels[m.id]?.displayName
          ? [[m.id, data.directory.actualModels[m.id].displayName!]]
          : []
      )
    ),
    providerDisplayNames: Object.fromEntries(
      active.flatMap((m) => {
        const id = data.directory.actualModels[m.id]?.modelProvider;
        return id ? [[id, data.directory.modelProviders[id].displayName]] : [];
      })
    ),
    canCreateMembers: manager,
    ...(manager ? {} : {})
  };
}
function binding(
  data: Declarations,
  model: string,
  index = 0,
  required?: string,
  protocol: "anthropic_messages" | "openai_responses" = "anthropic_messages"
) {
  const matches = data.instances.filter(
    (p) =>
      !p.disabled &&
      !p.draining &&
      (p.cooldownUntil ?? 0) <= Date.now() &&
      (p.quota?.automatic ?? 0) < p.count &&
      p.models.includes(model) &&
      (!p.modelsByProtocol || p.modelsByProtocol[protocol]?.includes(model)) &&
      ((!required && !data.strict) ||
        data.channels.some(
          (c) =>
            c.host === p.host &&
            c.id === p.channel &&
            !!c.definitionId &&
            (c.protocols
              ? !!c.protocols[protocol]?.modelMapping[model]
              : protocol ===
                  (c.endpoint.endsWith("/responses")
                    ? "openai_responses"
                    : "anthropic_messages") && !!c.mapping[model]) &&
            (!required || c.definitionId === required)
        ))
  );
  const p = matches[index % matches.length];
  if (!p) return;
  const channel = data.channels.find((c) => c.host === p.host && c.id === p.channel);
  const upstreamRequestModel =
    channel?.protocols?.[protocol]?.modelMapping[model] ??
    channel?.mapping[model] ??
    model;
  return {
    workerId: workerId(p, 1 + (p.quota?.automatic ?? 0)),
    provider: p.host + "/" + p.id,
    apiProvider: p.channel || undefined,
    ...(data.strict && channel?.definitionId
      ? {
          actualApiProvider: channel.definitionId,
          appliedDefinitionRevision: channel.definitionRevision
        }
      : {}),
    usageType:
      p.usage === "subscription" ||
      p.usage === "pay-as-you-go" ||
      p.usage === "self-hosted"
        ? p.usage
        : undefined,
    upstreamRequestModel,
    upstreamModel: upstreamRequestModel.split("/").at(-1) + "-demo"
  };
}
function history(data: Declarations) {
  const models = data.models.filter((m) => binding(data, m.id)).map((m) => m.id);
  return sampleCalls(models).map((row, i) => {
    if (!row.upstreamStatus || !row.model) return row;
    const actual = binding(data, row.model, i)!;
    return {
      ...row,
      ...actual,
      preferredProvider:
        row.selection === "reused"
          ? actual.provider
          : row.selection === "borrowed"
            ? binding(data, row.model, i + 1)?.provider
            : undefined
    };
  });
}
// One volatile scenario per preview document. Snapshot call facts at dispatch.
function discoverMagpie(origin: string) {
  const models = [
    ["copilot", "claude-haiku-4.5", "gemini-3.1-flash-lite", "gpt-example"],
    ["gemini", "gemini-3.1-flash-lite", "gemini-example"],
    ["codex", "gpt-example", "gpt-mini-example"],
    ["claude", "claude-haiku-4.5"],
    ["google", "models/gemini-3.1-flash-lite"]
  ];
  return {
    endpoint: origin + "/v1/messages",
    excluded: 2,
    providers: models.map(([id, ...list]) => ({
      id,
      models: list.map((name) => ({ id: id + "/" + name, displayName: name }))
    }))
  };
}
export function createDemo({
  prepared = true,
  official = false,
  fixedGroups = false,
  strict = fixedGroups
}: {
  prepared?: boolean;
  official?: boolean;
  fixedGroups?: boolean;
  strict?: boolean;
} = {}) {
  const data = shallowRef(initial(false, prepared, official, strict, fixedGroups));
  const chat = createChatMock();
  let version = 0;
  const busy = new Set<string>();
  const retired = new Set<string>();
  let sequence = 6000;
  let epoch = 0;
  const records = shallowRef<PreviewCall[]>(fixedGroups ? [] : history(data.value));
  const meter = createMeter();
  const videos = createVideoTasks(meter);
  function reset(empty: boolean | "fleet" = false) {
    epoch++;
    version++;
    busy.clear();
    retired.clear();
    personal.clear();
    calls.clear();
    used.clear();
    meter.reset();
    videos.restore();
    approvals = [];
    const state = initial(empty === "fleet", prepared, official, strict, fixedGroups);
    if (empty === true) {
      state.channels = state.channels.filter((c) => c.host !== local);
      state.instances = state.instances.filter((p) => p.host !== local);
      if (!prepared)
        state.models.push(
          listing("glm-5.3", "Zhipu"),
          listing("kimi-k3.1-pro", "Moonshot")
        );
      state.models.push(listing("flash-extra"));
    }
    data.value = state;
    groups.reset();
    resetGuide();
    records.value = fixedGroups || empty === true ? [] : history(data.value);
    chat.controls.selectScenario("complete");
  }
  const personal = new Map<string, PersonalKey[]>();
  const calls = new Map<string, number>();
  const used = new Map<string, string>();
  function viewKey(key: PersonalKey, user: string): PersonalKey {
    const group = groups.groupFor(user, key.groupIdentity);
    const state = !group
      ? "removed"
      : !group.enabled
        ? "disabled"
        : key.groupState === "restore"
          ? "restore"
          : "active";
    return {
      ...key,
      ...(fixedGroups
        ? {
            groupState: state as PersonalKey["groupState"],
            groupName:
              group?.name ??
              groups.directory.value.find((g) => g.groupIdentity === key.groupIdentity)
                ?.name,
            assignments: state === "active" ? groups.bindings(user, group) : {}
          }
        : {}),
      enabled: key.enabled !== false,
      expired: !!key.expiresAt && Date.parse(key.expiresAt) <= Date.now(),
      spend: {
        trackingSince: key.createdAt,
        reportingDay: new Date().toISOString().slice(0, 10),
        reportingZone: "UTC",
        ...meter.spend(key.keyId),
        ...(fixedGroups ? { reservedPoints: meter.reserved(user, key.keyId) } : {}),
        available: true,
        activeCalls: calls.get(key.keyId) ?? 0,
        lastUsedAt: used.get(key.keyId)
      }
    };
  }
  const groups = createGroupAccess(data, personal, fixedGroups);
  const { groupUsers, choicesFor } = groups;
  function authorization(user: string) {
    if (fixedGroups)
      return `groups:${user}:${groups.version}:${data.value.directory.revision}`;
    const group = groups.groupFor(user);
    return `preview:${group?.groupIdentity}:${group?.revision}:${data.value.directory.revision}`;
  }
  let approvals: Record<string, unknown>[] = [];
  function resetGuide() {
    personal.set(
      "guide",
      ["开发环境", "本机客户端"].map((name, i) => ({
        name,
        ...(fixedGroups
          ? { groupIdentity: groups.directory.value[i]?.groupIdentity }
          : {}),
        assignments: fixedGroups
          ? Object.create(null)
          : {
              DeepSeek: "direct",
              Qwen: "local-qwen",
              Anthropic: "aggregator",
              Google: "aggregator"
            },
        revision: 1,
        keyId: "0000000" + (i + 1) + "-0000-4000-8000-000000000000",
        createdAt: new Date().toISOString()
      }))
    );
    records.value = records.value.filter((r) => r.userId !== "guide");
  }
  resetGuide();
  function consumer(
    user: string,
    path: string,
    body?: Record<string, unknown>
  ): unknown {
    const dir = data.value.directory;
    if (path === "/supply/definitions") return dir;
    if (path.startsWith("/supply/approvals")) {
      if (body) {
        const same = (v: Record<string, unknown>) =>
          ["providerUserId", "hostKey", "apiProvider"].every((k) => body[k] === v[k]);
        if (path.endsWith("/remove")) approvals = approvals.filter((a) => !same(a));
        else {
          if (approvals.some(same)) throw new SupplyFailure("duplicate");
          const item = { ...body };
          delete item.revision;
          approvals.push(item);
        }
      }
      return { revision: version++, approvals };
    }
    if (path === "/consumption") return choicesFor(user);
    if (path !== "/keys" && !path.startsWith("/keys/"))
      throw new SupplyFailure("channel_denied");
    const keys = personal.get(user) ?? [];
    const view = (key: PersonalKey) => viewKey(key, user);
    if (!body) return keys.map(view);
    if (fixedGroups) checkFixedWrite(path, body);
    const old = keys.find((k) => k.keyId === path.split("/")[2]);
    if (path !== "/keys" && (!old || old.revision !== body.revision))
      throw new SupplyFailure("revision_conflict");
    const identity = old?.groupIdentity ?? String(body.groupIdentity ?? "");
    if (fixedGroups && (!old || path.endsWith("/restore"))) {
      const g = identity && groups.groupFor(user, identity);
      if (body.authorization !== authorization(user))
        throw new SupplyFailure("revision_conflict");
      if (!g || !g.enabled || !Object.keys(choicesFor(user, g)).length)
        throw new SupplyFailure("channel_denied");
      if (old) {
        if (old.groupState !== "restore") throw new SupplyFailure("revision_conflict");
        delete old.groupState;
        old.revision++;
        groups.keyChanged();
        return view(old);
      }
    }
    if (old && path.endsWith("/revoke")) {
      used.delete(old.keyId);
      personal.set(
        user,
        keys.filter((k) => k !== old)
      );
      groups.keyChanged(user, old.groupIdentity);
      return;
    }
    if (old && (path.endsWith("/enabled") || path.endsWith("/reset"))) {
      old.revision++;
      groups.keyChanged();
      if (path.endsWith("/enabled")) {
        old.enabled = body.enabled === true;
        return view(old);
      }
      old.secretRevision = (old.secretRevision ?? 1) + 1;
      old.secretResetAt = new Date().toISOString();
      return {
        key: view(old),
        token: "xllm_preview" + crypto.randomUUID().replaceAll("-", "").padEnd(36, "0")
      };
    }
    const available = choicesFor(user);
    if (!old && keys.length >= 32) throw new SupplyFailure("key_limit");
    const assignments = (body.assignments ?? old?.assignments ?? {}) as Record<
      string,
      string
    >;
    if (
      !fixedGroups &&
      (((!old || body.assignments) && !Object.keys(assignments).length) ||
        Object.keys(assignments).length > 100 ||
        ((!old || body.assignments) &&
          !Object.entries(assignments).every(([maker, id]) =>
            Object.values(available[id]?.models ?? {}).includes(maker)
          )))
    )
      throw new SupplyFailure("channel_denied");
    const key: PersonalKey = {
      ...(fixedGroups ? { groupIdentity: identity } : {}),
      keyId: old?.keyId ?? crypto.randomUUID(),
      name: String(body.name ?? old?.name).trim(),
      enabled: old?.enabled ?? true,
      secretRevision: old?.secretRevision ?? 1,
      secretResetAt: old?.secretResetAt,
      ...Object.fromEntries(
        ["expiresAt", "dailyLimitPoints", "totalLimitPoints", "maxConcurrency"].map(
          (field) => [
            field,
            Object.hasOwn(body, field) ? body[field] : old?.[field as keyof PersonalKey]
          ]
        )
      ),
      createdAt: old?.createdAt ?? new Date().toISOString(),
      revision: (old?.revision ?? 0) + 1,
      ...(old?.unavailable && !body.assignments
        ? { unavailable: old.unavailable }
        : {}),
      assignments: { ...assignments }
    };
    groups.keyChanged();
    personal.set(user, [key, ...keys.filter((k) => k !== old)]);
    return old
      ? view(key)
      : {
          key: view(key),
          token:
            "xllm_preview" + crypto.randomUUID().replaceAll("-", "").padEnd(36, "0")
        };
  }
  function source(
    userId: string,
    manager: boolean,
    observe: boolean,
    canCreateMembers = manager,
    simulation?: Simulation
  ): ChatSource {
    const personalMode = strict || groupUsers.some((u) => u.id === userId);
    return {
      catalog: async () => {
        const reference = await previewReference();
        // Keep the administrator's deployment catalog for supply configuration.
        const state = data.value;
        if (!personalMode || manager)
          return {
            ...catalogOf(state, canCreateMembers, reference),
            requireQualifiedChannels: strict,
            consumptionEnabled: personalMode || undefined
          };
        const text = groups
          .groupsFor(userId)
          .flatMap((g) => Object.values(choicesFor(userId, g)));
        const allowed = new Set(text.flatMap((c) => Object.keys(c.models)));
        const visible = catalogOf(
          { ...state, models: state.models.filter((m) => allowed.has(m.id)) },
          false,
          reference
        );

        return {
          ...visible,
          playgroundModels: visible.playgroundModels.filter((m) =>
            text.some((c) => supports(c, m) || supports(c, m, "openai_responses"))
          ),
          canCreateMembers,
          requireQualifiedChannels: strict,
          consumptionEnabled: true,
          defaultModel: allowed.has(state.defaultModel)
            ? state.defaultModel
            : (visible.playgroundModels[0] ?? visible.models[0] ?? "")
        };
      },
      async stream(
        model,
        messages,
        signal,
        trace,
        text,
        _session,
        keyId,
        expectedChannel,
        task = { protocol: "anthropic_messages", steps: [trace], tools: [] }
      ) {
        if (!simulation) {
          const { execute } = await import("../chat/gateway");
          return execute(
            "/api/v1/llm",
            model,
            messages.length ? messages : [{ role: "user", content: "模拟请求" }],
            signal,
            trace,
            text,
            _session,
            keyId,
            expectedChannel,
            task,
            async (body, step, abort) => (await dispatch(body, step, abort)) as Response
          );
        }
        await dispatch({}, trace, signal);
        async function dispatch(
          body: Record<string, unknown>,
          trace: Diagnostics,
          signal: AbortSignal
        ) {
          videos.advance();
          const startedAt = Date.now(),
            run = epoch;
          const ref = fixedGroups ? await previewReference() : undefined;
          signal.throwIfAborted();
          if (run !== epoch) throw new SupplyFailure("expired");
          const listing = data.value.models.find((m) => m.id === model);
          if (!listing || data.value.directory.actualModels[model]?.kind === "video")
            throw new Error("当前模型无法在 Playground 中对话");
          if (task.authorization && task.authorization !== authorization(userId))
            throw new Error("消费授权已变化，请核对后重新选择。");
          const key = personal.get(userId)?.find((k) => k.keyId === keyId);
          const maker =
            data.value.directory.actualModels[model]?.modelProvider ?? undefined;
          const group = groups.groupFor(userId, key?.groupIdentity);
          const granted = choicesFor(userId, group ?? null);
          const selected = key && viewKey(key, userId);
          const required = maker && selected?.assignments[maker];
          const protocol = simulation
            ? simulation.entry === "responses"
              ? "openai_responses"
              : "anthropic_messages"
            : task.protocol;
          if (simulation && (!key || simulation.groupIdentity !== key.groupIdentity))
            throw new SupplyFailure("channel_denied");
          if (personalMode && !key) throw new Error("请选择支持此模型的个人 Key");
          if (
            keyId &&
            (!required ||
              !maker ||
              !supports(granted[required], model, protocol) ||
              granted[required]?.models[model] !== maker)
          )
            throw new Error("该 Key 无法使用此模型");
          if (expectedChannel && required !== expectedChannel)
            throw new Error("渠道已变更，请刷新后另开会话。");
          if (key) {
            if (key.enabled === false || selected?.expired)
              throw new Error("个人 Key 已暂停或过期");
            const active = calls.get(key.keyId) ?? 0;
            if (key.maxConcurrency && active >= key.maxConcurrency)
              throw new Error("这把 Key 的并发已满");
          }
          const failure = simulation?.outcome;
          const rejected = failure === "rejected";
          const actual =
            failure === "timeout" || rejected
              ? undefined
              : binding(data.value, model, 0, required, protocol);
          const keyName = key?.name;
          const quote =
            required && group && maker
              ? {
                  groupId: group.id,
                  groupName: group.name,
                  groupIdentity: group.groupIdentity,
                  multiplier: granted[required].multiplier,
                  ...(fixedGroups ? { chargeCredits: !!group.chargeCredits } : {})
                }
              : undefined;
          const price =
            quote && maker && required
              ? (groups.channelPrice(required, model) ??
                previewPrice(ref ?? (await previewReference()), maker, model))
              : undefined;
          signal.throwIfAborted();
          if (run !== epoch) throw new SupplyFailure("expired");

          const finish =
            fixedGroups && key && group && price && !rejected
              ? meter.enter(
                  userId,
                  group,
                  key,
                  price,
                  simulation
                    ? sampleTokens
                    : { input: 12, output: 10, cacheRead: 0, cacheCreation: 0 }
                )
              : undefined;
          const scenario = failure ?? chat.controls.scenario;
          let completed = false,
            streaming = false;
          if (key) {
            calls.set(key.keyId, (calls.get(key.keyId) ?? 0) + 1);
            used.set(key.keyId, new Date(startedAt).toISOString());
          }
          try {
            if (rejected) {
              trace.status = 403;
              trace.failure = "admission";
              trace.messageId = crypto.randomUUID();
              return;
            }
            if (!actual) {
              trace.messageId = crypto.randomUUID();
              trace.status = 504;
              trace.failure = "binding";
              throw new Error("模拟请求等待绑定超时，当前没有支持该模型的实例");
            }
            trace.workerId = actual.workerId;
            if (simulation) {
              trace.messageId = crypto.randomUUID();
              trace.status = 200;
              trace.inputTokens = sampleTokens.input;
              await new Promise((resolve) => setTimeout(resolve, 180));
              signal.throwIfAborted();
              if (failure === "disconnect") return;
              if (failure !== "unmetered") trace.outputTokens = sampleTokens.output;
              trace.stopReason =
                protocol === "openai_responses" ? "completed" : "end_turn";
            } else {
              const result = mockResponse(
                body,
                protocol,
                task.steps.length,
                signal,
                scenario,
                trace,
                (success) => {
                  completed = success;
                  if (success) {
                    trace.status = 200;
                    trace.inputTokens = 12;
                    trace.outputTokens = 10;
                    trace.stopReason =
                      protocol === "openai_responses" ? "completed" : "end_turn";
                  }
                  settle();
                }
              );
              streaming = true;
              return result;
            }
            completed = true;
          } finally {
            if (!streaming) settle();
          }
          function settle() {
            const finishedAt = Date.now();
            if (run === epoch) {
              if (key) {
                const left = (calls.get(key.keyId) ?? 1) - 1;
                if (left) calls.set(key.keyId, left);
                else calls.delete(key.keyId);
              }
              const outcome = rejected
                ? "rejected"
                : failure === "disconnect"
                  ? "interrupted"
                  : completed
                    ? "completed"
                    : signal.aborted
                      ? "interrupted"
                      : !actual
                        ? "timeout"
                        : scenario === "upstream"
                          ? "upstream_error"
                          : "execution_error";
              trace.workerId = actual?.workerId;
              trace.provider = observe ? actual?.provider : undefined;
              trace.selection = actual ? "independent" : undefined;
              if (actual && scenario !== "upstream")
                trace.responseModel = actual.upstreamModel;
              const row: PreviewCall = {
                quote: quote && price ? { ...quote, price } : undefined,
                nativeStop: completed,
                ...actual,
                ...(key
                  ? {
                      consumptionKeyId: keyId,
                      consumptionKeyName: keyName,
                      requestedApiProvider: required,
                      actualApiProvider: actual ? required : undefined,
                      modelProvider: maker
                    }
                  : {}),
                entrypoint:
                  simulation?.entry ??
                  (protocol === "openai_responses" ? "responses" : "native"),
                sequence: ++sequence,
                userId,
                startedAt,
                finishedAt,
                durationMs: finishedAt - startedAt,
                firstTextMs: trace.firstDataMs,
                requestedModel: model,
                model,
                streaming: true,
                messageId: trace.messageId,
                taskId: observe ? "rpc-demo-current" : undefined,
                submitted: !rejected,
                selection: actual ? "independent" : undefined,
                upstreamStatus: actual ? trace.status : undefined,
                upstreamModel:
                  scenario === "upstream" ? undefined : actual?.upstreamModel,
                stopReason: trace.stopReason,
                gatewayStatus: trace.status ?? 502,
                receiptVerified: completed,
                terminalWritten: completed,
                writeFailed: false,
                outcome,
                reason: rejected ? "denied" : !actual ? "binding" : undefined,
                tokens: {
                  input: trace.inputTokens ?? null,
                  output: trace.outputTokens ?? null,
                  cacheCreation: fixedGroups ? 0 : null,
                  cacheRead: simulation
                    ? sampleTokens.cacheRead
                    : fixedGroups
                      ? 0
                      : null
                }
              };
              finish?.(row);
              if (fixedGroups) {
                const charge = estimate(row);
                if ("debitedPoints" in charge) trace.debited = charge.debitedPoints;
                trace.verified = completed;
                if ("debitStatus" in charge)
                  trace.settlement =
                    charge.debitStatus === "charged"
                      ? "扣款 " + charge.debitedPoints + " 积分"
                      : charge.debitStatus === "free"
                        ? "免费"
                        : charge.debitStatus === "observation_only"
                          ? "仅统计"
                          : "未扣款";
              }
              records.value = [row, ...records.value].slice(0, 1000);
            }
          }
        }
      }
    };
  }
  function supplies(): Declaration[] {
    const state = data.value;
    const groups = new Map<string, { channels: Channel[]; instances: Instance[] }>();
    function entry(id: string) {
      if (!groups.has(id)) groups.set(id, { channels: [], instances: [] });
      return groups.get(id)!;
    }
    hosts.forEach(entry);
    for (const c of state.channels) entry(c.host).channels.push(c);
    for (const p of state.instances) entry(p.host).instances.push(p);
    return [...groups].map(([hostKey, { channels, instances }]) => ({
      demo: true,
      hostKey,
      schemaVersion: channels.some((c) => c.definitionId) ? 2 : 1,
      deployment: hostKey === local ? "built-in" : "remote",
      capturedAt: "",
      apiProviders: Object.fromEntries(
        channels.map((c) => [
          c.id,
          {
            authentication:
              c.anonymous || (!c.definitionId && c.endpoint.startsWith("http:"))
                ? "none"
                : c.auth,
            definitionId: c.definitionId,
            definitionRevision: c.definitionRevision,
            ...protocolSummary(c),
            modelMapping: c.mapping
          }
        ])
      ),
      providers: Object.fromEntries(
        instances.map((p): [string, Declaration["providers"][string]] => [
          p.id,
          {
            apiProvider: p.channel || undefined,
            authentication: p.channel ? undefined : "none",
            models: p.models,
            modelsByProtocol: p.modelsByProtocol,
            usageType:
              p.usage === "subscription" ||
              p.usage === "pay-as-you-go" ||
              p.usage === "self-hosted"
                ? p.usage
                : undefined,
            maxParallel: p.checkedCount ?? p.count,
            credentialConfigured: !!p.credential
          }
        ])
      )
    }));
  }
  function protocolSummary(c: Channel) {
    if (!c.protocols) return {};
    return {
      protocols: Object.fromEntries(
        Object.entries(c.protocols).map(([name, { authentication, modelMapping }]) => [
          name,
          { authentication, modelMapping }
        ])
      )
    };
  }
  function managed(): Management {
    const state = data.value;
    const apiProviders: Management["apiProviders"] = Object.fromEntries(
      state.channels
        .filter((c) => c.host === local)
        .map((c) => [
          c.id,
          {
            authentication: c.anonymous ? "none" : c.auth,
            ...(c.definitionId &&
            state.directory.apiProviders[c.definitionId]?.addressMode === "host"
              ? { addressMode: "host" as const }
              : {}),
            modelMapping: c.mapping,
            endpoint: c.endpoint,
            protocols: c.protocols,
            ...(!c.protocols && c.definitionId
              ? { protocol: state.directory.apiProviders[c.definitionId]?.protocol }
              : {}),
            definitionId: c.definitionId,
            definitionRevision: c.definitionRevision
          }
        ])
    );
    const providers: Management["providers"] = Object.fromEntries(
      state.instances
        .filter((p) => p.host === local)
        .map((p): [string, Management["providers"][string]] => [
          p.id,
          {
            apiProvider: p.channel,
            quota: p.settings,
            models: p.models,
            modelsByProtocol: p.modelsByProtocol,
            maxParallel: p.count,
            credentialConfigured: p.modelsByProtocol
              ? accountTargets(apiProviders[p.channel], p.modelsByProtocol).some(
                  (t) => t.authentication !== "none"
                )
              : apiProviders[p.channel]?.authentication !== "none",
            usageType: (p.usage ||
              null) as Management["providers"][string]["usageType"],
            enabled: !p.disabled,
            verifying: false,
            state: p.draining ? "draining" : p.disabled ? "disabled" : "enabled",
            installedWorkers: p.disabled ? 0 : p.count,
            ...(p.modelsByProtocol?.seedance ||
            state.directory.apiProviders[apiProviders[p.channel]?.definitionId ?? ""]
              ?.protocol === "seedance"
              ? {
                  video: {
                    stopped: !!p.stopVideo,
                    queued: 0,
                    running: 0,
                    uncertain: 0,
                    largestBatch: 0,
                    ignoredResults: 0
                  }
                }
              : {}),
            activeExecutions: busy.has(p.id) ? 1 : 0
          }
        ])
    );
    return {
      hostKey: local,
      available: true,
      requireQualifiedChannels: strict,
      retiredIds: [...retired],
      upstreamAccess: "private-http",
      officialEnabled: true,
      quotaPresets: officialTargets,
      thresholds: [
        { remainingPercent: 20, capacityPercent: 50 },
        { remainingPercent: 5, capacityPercent: 25 }
      ],
      apiProviders,
      providers,
      revision: version,
      capturedAt: ""
    };
  }
  function simulate(id: string) {
    if (busy.has(id)) busy.delete(id);
    else busy.add(id);
    data.value = {
      ...data.value,
      instances: data.value.instances.map((p) =>
        p.host === local && p.id === id ? { ...p, draining: false } : p
      )
    };
  }
  function modify(
    edit: EditSupply,
    body: Record<string, unknown>
  ): Management | Verification {
    const state = data.value;
    const id = edit.id ?? String(body.id);
    const action = edit.action;
    if (body.revision !== version) throw new SupplyFailure("revision_conflict");
    const current = managed();
    if (action === "verify") {
      const p = current.providers[id],
        model = String(body.model);
      if (!p || p.enabled || p.state !== "disabled")
        throw new SupplyFailure("not_verifiable");
      const c = current.apiProviders[p.apiProvider];
      const targets = accountTargets(c, accountScope(c, p));
      const target = targets.find(
        (t) =>
          t.protocol ===
          (body.protocol ?? (targets.length === 1 ? targets[0].protocol : ""))
      );
      if (!target || !Object.hasOwn(target.modelMapping, model))
        throw new SupplyFailure("not_verifiable");
      return {
        passed: true,
        status: 200,
        model,
        upstreamRequestModel: target.modelMapping[model],
        upstreamModel: "demo-result",
        durationMillis: 82,
        result: "verified"
      };
    }
    if (action === "remove-channel") {
      if (!Object.hasOwn(current.apiProviders, id) || body.confirmation !== id)
        throw new SupplyFailure("invalid_supply");
      if (Object.values(current.providers).some((p) => p.apiProvider === id))
        throw new SupplyFailure("channel_not_empty");
      data.value = {
        ...state,
        channels: state.channels.filter((c) => c.host !== local || c.id !== id)
      };
      version++;
      return managed();
    }
    if (action === "channel") {
      if (strict) throw new SupplyFailure("channel_unqualified");
      if (Object.hasOwn(current.apiProviders, id)) throw new SupplyFailure("duplicate");
      data.value = {
        ...state,
        channels: [
          ...state.channels,
          {
            host: local,
            id,
            auth: body.authentication as Channel["auth"],
            mapping: body.modelMapping as Channel["mapping"],
            endpoint: String(body.endpoint)
          }
        ]
      };
    } else {
      const old = state.instances.find((p) => p.host === local && p.id === id);
      if (action === "retire") {
        if (!old?.disabled || old.draining || busy.has(id) || body.confirmation !== id)
          throw new SupplyFailure("busy");
        retired.add(id);
        data.value = { ...state, instances: state.instances.filter((x) => x !== old) };
        version++;
        return managed();
      }
      if (retired.has(id)) throw new SupplyFailure("retired");
      if (
        strict &&
        action === "create" &&
        !current.apiProviders[String(body.apiProvider)]?.definitionId
      )
        throw new SupplyFailure("channel_unqualified");
      if (strict && old && (body.models || Object.hasOwn(body, "usageType")))
        throw new SupplyFailure("immutable_instance");
      if (action === "create" && old) throw new SupplyFailure("duplicate");
      if (busy.has(id) && action !== "disable" && !edit.quotaOnly)
        throw new SupplyFailure("busy");
      const p: Instance = old
        ? { ...old }
        : {
            host: local,
            id,
            workerPrefix: crypto.randomUUID().slice(0, -5),
            count: 1,
            usage: "",
            channel: String(body.apiProvider),
            models: [],
            credential: "",
            disabled: true
          };
      if (body.quota) p.settings = body.quota as Instance["settings"];
      if (action === "disable" || action === "enable") {
        p.disabled = action === "disable";
        p.draining = p.disabled && busy.has(id);
      } else if (!edit.quotaOnly) {
        if (typeof body.stopVideo === "boolean") p.stopVideo = body.stopVideo;
        if (body.maxParallel) p.count = Number(body.maxParallel);
        if (body.modelsByProtocol) {
          const selected = protocolModels.safeParse(body.modelsByProtocol);
          const route = current.apiProviders[p.channel];
          if (
            !selected.success ||
            !route ||
            body.models ||
            !validTargets(route, selected.data)
          )
            throw new SupplyFailure("invalid_supply");
          if (old && (!old.disabled || old.draining || busy.has(id)))
            throw new SupplyFailure("busy");
          if (old && (selected.data.seedance || current.providers[id].video))
            throw new SupplyFailure("immutable_instance");
          p.modelsByProtocol = selected.data;
          p.models = [...new Set(Object.values(selected.data).flat())];
        } else if (body.models) {
          if (current.apiProviders[p.channel]?.protocols)
            throw new SupplyFailure("invalid_supply");
          p.models = body.models as string[];
        }
        if (Object.hasOwn(body, "usageType")) p.usage = String(body.usageType ?? "");
        if (body.demoCredential) p.credential = String(body.demoCredential);
      }
      data.value = {
        ...state,
        instances: old
          ? state.instances.map((x) => (x === old ? p : x))
          : [...state.instances, p]
      };
    }
    version++;
    return managed();
  }
  function define(
    kind: keyof Pick<Directory, "actualModels" | "modelProviders" | "apiProviders">,
    id: string,
    values: Record<string, unknown>,
    revision: number
  ) {
    const d = data.value.directory;
    if (revision !== d.revision) throw new SupplyFailure("revision_conflict");
    if (
      kind !== "apiProviders" &&
      Object.hasOwn(d[kind], id) &&
      (values.profileRevision ?? 0) !== (d.profileRevision ?? 0)
    )
      throw new SupplyFailure("revision_conflict");
    delete values.profileRevision;
    if (kind === "apiProviders") {
      const was = d.apiProviders[id];
      if (values.protocols) {
        const next = protocolRoutes.parse(values.protocols);
        if (was)
          for (const [name, r] of routeEntries(was)) {
            const target = next[name];
            if (
              !target ||
              target.endpoint !== r.endpoint ||
              target.authentication !== r.authentication ||
              target.addressMode !== r.addressMode
            )
              throw new SupplyFailure("fixed_target");
            if (
              Object.entries(r.modelMapping).some(
                ([m, up]) => target.modelMapping[m] !== up
              )
            )
              throw new SupplyFailure("append_only");
          }
        values.definitionRevision = was
          ? was.definitionRevision +
            Number(
              Object.keys(next).length !== routeEntries(was).length ||
                routeEntries(was).some(
                  ([p, r]) => !sameMapping(r.modelMapping, next[p]!.modelMapping)
                )
            )
          : 1;
      } else {
        if (
          was &&
          (was.protocols ||
            (was.protocol ?? "anthropic_messages") !==
              (values.protocol ?? "anthropic_messages") ||
            was.endpoint !== values.endpoint ||
            was.authentication !== values.authentication ||
            was.addressMode !== values.addressMode)
        )
          throw new SupplyFailure("fixed_target");
        const mapping = values.modelMapping as Definition["modelMapping"];
        if (
          strict &&
          was &&
          Object.entries(was.modelMapping).some(([m, u]) => mapping[m] !== u)
        )
          throw new SupplyFailure("append_only");
        values.definitionRevision = was
          ? was.definitionRevision + Number(!sameMapping(was.modelMapping, mapping))
          : 1;
      }
    }
    let state = data.value;
    if (kind === "actualModels") {
      const prior = state.models.find((m) => m.id === id);
      const maker = String(values.modelProvider ?? "");
      if (
        !maker ||
        !Object.hasOwn(d.modelProviders, maker) ||
        (prior?.maker && prior.maker !== maker)
      )
        throw new SupplyFailure("model_provider_locked");
      if (prior && d.actualModels[id]?.kind === "video") values.kind = "video";
      const m = prior ? { ...prior } : listing(id, maker);
      m.maker = maker;
      if (Array.isArray(values.aliases)) m.aliases = values.aliases;
      state = changeListing(
        state,
        m,
        { type: "models", id: prior?.id },
        values.defaultModel === true
      );
      if (values.defaultModel === false && state.defaultModel === id)
        state = { ...state, defaultModel: "" };
      values = {
        ...values,
        aliases: m.aliases,
        profile: d.actualModels[id]?.profile
      };
      delete values.defaultModel;
    }
    const was = d.actualModels[id];
    const existing = kind !== "apiProviders" && Object.hasOwn(d[kind], id);
    const access =
      !existing ||
      (kind === "actualModels" &&
        (was.modelProvider !== values.modelProvider ||
          JSON.stringify(was.aliases ?? []) !== JSON.stringify(values.aliases) ||
          data.value.defaultModel !== state.defaultModel));
    const renamed = existing && d[kind][id].displayName !== values.displayName;
    const directory = directorySchema.parse({
      ...d,
      defaultModel: state.defaultModel,
      revision: d.revision + Number(access),
      profileRevision: (d.profileRevision ?? 0) + Number(renamed),
      [kind]: { ...d[kind], [id]: values }
    });
    data.value = { ...state, directory };
    return directory;
  }
  function desktop(directory: Directory) {
    if (directory.revision !== data.value.directory.revision + 1)
      throw new SupplyFailure("revision_conflict");
    data.value = { ...data.value, directory: directorySchema.parse(directory) };
  }
  function useDefinition(
    host: string,
    id: string,
    definitionId: string,
    endpoint: string | Endpoints,
    changes: Record<string, string[]>
  ) {
    const state = data.value,
      def = state.directory.apiProviders[definitionId];
    const prior = state.channels.find((c) => c.id === id && c.host === host);
    const affected = state.instances.filter((p) => p.channel === id && p.host === host);
    if (
      strict &&
      prior &&
      affected.some((p) => !p.disabled || p.draining || busy.has(p.id))
    )
      throw new SupplyFailure("busy");
    if (strict && Object.keys(changes).length)
      throw new SupplyFailure("immutable_instance");
    if (
      prior?.definitionId &&
      (prior.definitionId !== definitionId ||
        (prior.definitionRevision ?? 0) >= def.definitionRevision)
    )
      throw new SupplyFailure("revision_conflict");
    const before = managed().apiProviders[id];
    const addresses = {
      ...(typeof endpoint === "string"
        ? { [def.protocol ?? "anthropic_messages"]: endpoint }
        : endpoint)
    };
    if (prior && before)
      for (const [p, r] of routeEntries(before)) addresses[p] = r.endpoint;
    const target = localTarget(definitionId, def, addresses);
    if (routeEntries(target).some(([, r]) => !r.endpoint))
      throw new SupplyFailure("host_address");
    if (prior && before)
      for (const [p, r] of routeEntries(before)) {
        const next = new Map(routeEntries(target)).get(p);
        if (
          !next ||
          r.endpoint !== next.endpoint ||
          r.authentication !== next.authentication
        )
          throw new SupplyFailure("fixed_target");
      }
    const next: Channel = {
      host,
      id,
      definitionId,
      definitionRevision: def.definitionRevision,
      auth: target.authentication === "x-api-key" ? "x-api-key" : "bearer",
      anonymous: target.authentication === "none",
      endpoint: target.endpoint,
      mapping: { ...target.modelMapping },
      protocols: target.protocols
    };
    version++;
    data.value = {
      ...state,
      channels: [...state.channels.filter((c) => c.host !== host || c.id !== id), next],
      instances: state.instances.map((p) =>
        p.host !== host || p.channel !== id
          ? p
          : Object.hasOwn(changes, p.id)
            ? { ...p, models: changes[p.id] }
            : target.protocols && before
              ? { ...p, modelsByProtocol: accountScope(before, p) }
              : p
      )
    };
    return managed();
  }
  // Isolated preview clock and simulated upstream inputs. Never contact a real supplier.
  function quotaDemo(host: string, id: string, action?: string) {
    const row = data.value.instances.find((p) => p.host === host && p.id === id);
    if (!row || row.disabled || row.usage === "self-hosted") return;
    const state = (row.quota ??= {
      remaining: [100, 100, 100],
      expired: false,
      now: Date.now(),
      automatic: 0,
      until: 0
    });
    const endpoint = data.value.channels.find(
      (c) => c.host === host && c.id === row.channel
    )?.endpoint;
    const source = endpoint
      ? officialTargets[endpoint as keyof typeof officialTargets]
      : undefined;
    const mode = row.settings?.mode ?? (source ? "off" : "protect");
    if (mode === "off") return;
    const deep = source === "deepseek";
    const magpie = source === "magpie";
    const labels = magpie
      ? ["5h", "weekly"]
      : source === "opencode-go"
        ? ["5h", "weekly", "monthly"]
        : ["5h", "weekly", "balance"];
    if (action) state.failed = action === "failure";
    const index = labels.indexOf(action ?? "");
    if (index >= 0) {
      const value = state.remaining[index];
      state.remaining[index] = value > 20 ? 20 : value > 5 ? 5 : 0;
      state.expired = false;
    }
    if (action === "expire") state.expired = true;
    if (action === "reset") {
      state.remaining = [100, 100, 100];
      state.expired = false;
    }
    if (action === "advance") {
      state.now += 180000;
      if (state.now >= state.until) state.automatic = 0;
    }
    const amount = state.remaining[2];
    const reference = row.settings?.referenceBalance;
    const least = deep
      ? amount === 0
        ? 0
        : reference && row.settings?.currency === "CNY"
          ? (amount * 100) / reference
          : 100
      : Math.min(
          ...state.remaining.filter(
            (_, i) =>
              !magpie ||
              (i < 2 &&
                (mode === "observe" ||
                  row.settings?.accountWindows?.includes(labels[i])))
          )
        );
    const percent = least === 0 ? 0 : least <= 5 ? 25 : least <= 20 ? 50 : 100;
    const keep = Math.ceil((row.count * percent) / 100);
    if (
      action &&
      mode === "protect" &&
      !state.failed &&
      !state.expired &&
      (row.cooldownUntil ?? 0) <= Date.now() &&
      keep < row.count
    ) {
      state.automatic = Math.max(state.automatic, row.count - keep);
      state.until = state.now + 180000;
    }
    const status = state.expired
      ? "stale"
      : state.automatic > row.count - keep
        ? "recovering"
        : !percent
          ? "exhausted"
          : percent < 100
            ? "protecting"
            : "normal";
    const alternative = data.value.instances.find(
      (other) =>
        other !== row &&
        other.host === host &&
        other.channel === row.channel &&
        other.models.includes(row.models[0]) &&
        !other.disabled &&
        (other.cooldownUntil ?? 0) <= Date.now() &&
        (other.quota?.automatic ?? 0) < other.count
    );
    const problem = state.expired || state.failed;
    return {
      status: state.failed
        ? "unknown"
        : mode === "observe" && !state.expired
          ? "observing"
          : status,
      queryStatus: state.failed ? "authentication" : state.expired ? "stale" : "ok",
      mode,
      source,
      magpie:
        magpie && !state.failed
          ? {
              provider: "sim-a",
              readAt: new Date(state.now - (state.expired ? 180000 : 0)).toISOString(),
              confirmation: "preview",
              other: [],
              candidates: labels.map((id, i) => ({
                id,
                remaining: state.remaining[i],
                limit: 100,
                resetAt: new Date(state.now + (i ? 168 : 5) * 3600000).toISOString()
              }))
            }
          : undefined,
      currency: row.settings?.currency,
      referenceBalance: reference,
      checkedAt: state.now,
      capacityPercent: problem ? null : percent,
      targetCapacity: problem ? null : keep,
      reason:
        problem || percent === 100
          ? null
          : deep
            ? amount
              ? "balance"
              : "unavailable"
            : labels[state.remaining.indexOf(least)],
      quota: {
        observedAt: new Date(state.now - (state.expired ? 180000 : 0)).toISOString(),
        windows: deep
          ? []
          : labels
              .slice(0, source ? 3 : 2)
              .map((key, i) => ({
                id: key,
                remaining: state.remaining[i],
                limit: 100,
                resetAt: source
                  ? new Date(state.now + [3, 48, 360][i] * 3600000).toISOString()
                  : null
              }))
              .filter(
                (w) =>
                  !magpie ||
                  mode === "observe" ||
                  row.settings?.accountWindows?.includes(w.id)
              ),
        available: amount > 0,
        limited: deep ? [] : labels.filter((_, i) => !state.remaining[i]),
        balances: deep
          ? [
              {
                currency: "CNY",
                total: amount,
                granted: amount / 5,
                toppedUp: (amount * 4) / 5
              }
            ]
          : [],
        balance: source ? null : { remaining: state.remaining[2], reference: 100 }
      },
      demoSelection:
        state.automatic >= row.count || (row.cooldownUntil ?? 0) > Date.now()
          ? alternative
            ? "借用 " + alternative.id
            : "等待可用供给"
          : "复用 " + id
    };
  }
  // An absent entry is a non-customer. An empty owner is a direct customer.
  const customers = new Map([
    ["alice", "east"],
    ["first", ""],
    ["guide", ""]
  ]);
  const offers = new Map<string, Record<string, string>>();
  function snapshot() {
    return {
      data: {
        ...data.value,
        instances: data.value.instances.map((p) => ({
          ...p,
          credential: p.credential ? "模拟凭据" : ""
        }))
      },
      schema: fixedGroups ? 2 : 1,
      meter: meter.snapshot(),
      videos: videos.snapshot(),
      used: [...used],
      groups: groups.snapshot(),
      personal: [...personal],
      records: records.value,
      customers: [...customers],
      offers: [...offers],
      retired: [...retired],
      sequence,
      version,
      approvals
    };
  }
  function restore(previous: ReturnType<typeof snapshot>) {
    // Project saved mock entries onto today's shape before strict transport validation.
    const models = previous.data.directory.actualModels;
    for (const [
      id,
      { modelProvider, displayName, aliases, kind, profile }
    ] of Object.entries(models))
      models[id] = { modelProvider, displayName, aliases, kind, profile };
    previous.data.models = previous.data.models.map(({ id, maker, aliases }) => ({
      id,
      maker,
      aliases
    }));
    seedProfiles(previous.data.directory);
    connectDemoQwen(previous.data);
    data.value = previous.data;
    groups.restore(previous.groups);
    personal.clear();
    calls.clear();
    used.clear();
    meter.restore(previous.meter);
    videos.restore(previous.videos);
    for (const [id, t] of previous.used ?? []) used.set(id, t);
    for (const [user, keys] of previous.personal) personal.set(user, keys);
    records.value = previous.records;
    customers.clear();
    for (const [id, owner] of previous.customers) customers.set(id, owner);
    for (const [id, ids] of previous.offers) offers.set(id, ids);
    for (const id of previous.retired) retired.add(id);
    sequence = previous.sequence;
    version = previous.version;
    approvals = previous.approvals;
  }
  return {
    data,
    customers,
    offers,
    snapshot,
    restore,
    discoverMagpie,
    fixedGroups,
    meter,
    videos,
    quotaDemo,
    groups,
    get keyGroups() {
      return groups.directory.value;
    },
    authorization,
    groupUsers,
    choicesFor,
    desktop,
    consumer,
    define,
    useDefinition,
    records,
    reset,
    source,
    supplies,
    managed,
    modify,
    simulate,
    controls: chat.controls
  };
}
export type Demo = ReturnType<typeof createDemo>;
