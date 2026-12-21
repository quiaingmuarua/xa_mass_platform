import {
  SupplyFailure,
  type Management,
  type EditSupply,
  type Verification
} from "../supply/managed";
import { makers, presets } from "../supply/references";
import type { PersonalKey, Choices } from "../consumption/keys";
import type { Declaration } from "../supply/summary";
import {
  type Directory,
  type Definition,
  directorySchema,
  sameMapping
} from "../supply/definitions";
import { shallowRef } from "vue";
import type { Call } from "../usage/usage";
import { createChatMock } from "../chat/mock";
import type { ChatSource } from "../chat/source";
import { sampleCalls } from "../usage/preview";
import { changeListing, hosts } from "./edit";

export interface Listing {
  id: string;
  maker: string;
  aliases: string[];
  coding: boolean;
  listed: boolean;
}
export interface Channel {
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
  // An older offline summary can disagree with the current Host.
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
function listing(id: string, maker = "", coding = false): Listing {
  return { id, maker, aliases: [], coding, listed: true };
}
const [local, lab, edge] = hosts;
// The preview lists new definitions immediately. Host accounts and personal
// grants remain separate, and a preset's coding restriction stays explicit.
function prepareDirectory(directory: Directory, models: Listing[]) {
  for (const service of presets) {
    const modelMapping: Record<string, string> = {};
    for (const item of service.models) {
      // This fixture already exposes the unsuffixed Haiku 5.5 ID as coding only.
      const id = service.coding
        ? item.id + "-coding"
        : item.id === "claude-haiku-5-5"
          ? "claude-haiku-5-5-general"
          : item.id;
      directory.modelProviders[item.maker] ??= { displayName: makers[item.maker].name };
      if (!Object.hasOwn(directory.actualModels, id))
        models.push(listing(id, item.maker, service.coding));
      directory.actualModels[id] ??= {
        displayName: item.name,
        modelProvider: item.maker
      };
      modelMapping[id] = item.upstream;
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
}
function initial(fleet = false, prepared = true) {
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
    ...listing(id, maker, id === e || id === h),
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
    usage: string
  ) {
    instances.push({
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
  supply(local, "direct-01", "direct", [a, b], 8, "pay-as-you-go");
  supply(local, "direct-02", "direct", [a], 4, "pay-as-you-go");
  supply(local, "gateway-01", "gateway", [a, f, "future-model"], 3, "subscription");
  supply(edge, "qwen-01", "local-qwen", [c, d, "qwen-next"], 3, "self-hosted");
  supply(edge, "qwen-02", "local-qwen", [h, c], 2, "self-hosted");
  supply(edge, "research-01", "research", [d, c], 2, "self-hosted");
  supply(edge, "legacy", "", [d], 1, "");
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
      models.map((m) => [m.id, { modelProvider: m.maker || undefined }])
    ),
    apiProviders: {}
  };
  const labels = new Map([
    [f, "Gemini 3.1 Flash Lite"],
    [g, "Claude Haiku 4.5"],
    [a, "DeepSeek Flash"],
    [b, "DeepSeek Pro"],
    [c, "Qwen 3 1.7B"],
    [d, "Qwen 3 0.6B"]
  ]);
  for (const [model, name] of labels) directory.actualModels[model].displayName = name;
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
    if (route.id === "direct" || route.id === "aggregator") {
      route.definitionId = route.id;
      route.definitionRevision = 1;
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
  return { models, channels, instances, defaultModel: a, directory };
}
export type Declarations = ReturnType<typeof initial>;
export function workerId(p: Instance, ordinal: number) {
  return p.workerPrefix + String(ordinal).padStart(5, "0");
}
export function catalogOf(data: Declarations, manager: boolean) {
  const active = data.models.filter((m) => m.listed);
  const models = active.map((m) => m.id),
    playgroundModels = active.filter((m) => !m.coding).map((m) => m.id);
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
    ...(manager
      ? {
          memberModels: playgroundModels,
          memberCodingOnlyModels: active.filter((m) => m.coding).map((m) => m.id)
        }
      : {})
  };
}
function binding(data: Declarations, model: string, index = 0, required?: string) {
  const matches = data.instances.filter(
    (p) =>
      !p.disabled &&
      p.models.includes(model) &&
      (!required ||
        data.channels.some(
          (c) => c.host === p.host && c.id === p.channel && c.definitionId === required
        ))
  );
  const p = matches[index % matches.length];
  if (!p) return;
  const channel = data.channels.find((c) => c.host === p.host && c.id === p.channel);
  const upstreamRequestModel = channel?.mapping[model] ?? model;
  return {
    workerId: workerId(p, 1),
    provider: p.host + "/" + p.id,
    apiProvider: p.channel || undefined,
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
  const models = data.models
    .filter((m) => m.listed && binding(data, m.id))
    .map((m) => m.id);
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
// Document-local group grants. Keys continue to store concrete maker/channel pairs.
const groupUsers = [
  { id: "1000", name: "平台管理员" },
  { id: "first", name: "新消费者" },
  { id: "guide", name: "多渠道接入" }
];
type PreviewAccess = {
  revision: number;
  groups?: string[];
  channels: string[]; // Separate direct grants, e.g. from account setup.
};
const keyGroups: {
  id: string;
  name: string;
  recommended?: boolean;
  assignments: Record<string, string>;
}[] = [
  {
    id: "default",
    name: "默认分组",
    recommended: true,
    assignments: {
      Anthropic: "aggregator",
      DeepSeek: "direct",
      Google: "aggregator",
      Qwen: "local-qwen"
    }
  },
  {
    id: "development",
    name: "开发与研究",
    assignments: { DeepSeek: "direct", Qwen: "local-qwen" }
  },
  {
    id: "aggregate",
    name: "统一出口",
    assignments: {
      Anthropic: "aggregator",
      DeepSeek: "aggregator",
      Google: "aggregator"
    }
  },
  {
    id: "light",
    name: "轻量接入",
    assignments: { DeepSeek: "gateway", Google: "gateway", Qwen: "research" }
  },
  {
    id: "official",
    name: "官方直连",
    assignments: { Anthropic: "anthropic-direct", DeepSeek: "deepseek-direct" }
  },
  {
    id: "coding",
    name: "编码订阅",
    assignments: { Zhipu: "opencode-go", Moonshot: "opencode-go" }
  }
];

// One volatile scenario per preview document. Snapshot call facts at dispatch.
export function createDemo({ prepared = true } = {}) {
  const data = shallowRef(initial(false, prepared));
  const chat = createChatMock();
  let version = 0;
  const busy = new Set<string>();
  let sequence = 6000;
  let epoch = 0;
  const records = shallowRef<Call[]>(history(data.value));
  function reset(empty: boolean | "fleet" = false) {
    epoch++;
    version++;
    busy.clear();
    personal.clear();
    access.clear();
    resetGuide();
    approvals = [];
    const state = initial(empty === "fleet", prepared);
    if (empty === true) {
      state.channels = state.channels.filter((c) => c.host !== local);
      state.instances = state.instances.filter((p) => p.host !== local);
      if (!prepared)
        state.models.push(
          listing("glm-5.3-coding", "Zhipu", true),
          listing("kimi-k3.1-pro-coding", "Moonshot", true)
        );
      state.models.push(listing("flash-coding", "", true));
    }
    data.value = state;
    records.value = empty === true ? [] : history(data.value);
    chat.controls.selectScenario("complete");
  }
  const seededChannels = Object.keys(data.value.directory.apiProviders).filter(
    (id) => !presets.some((p) => p.id === id)
  );
  const personal = new Map<string, PersonalKey[]>(),
    access = new Map<string, PreviewAccess>();
  function grantsFor(user: string): PreviewAccess {
    return (
      access.get(user) ??
      (groupUsers.some((u) => u.id === user)
        ? {
            revision: 0,
            groups: ["default", "development", "aggregate", "light"],
            channels: []
          }
        : { revision: 0, channels: seededChannels })
    );
  }
  function assignedGroups(user: string) {
    const ids = grantsFor(user).groups;
    return ids ? keyGroups.filter((g) => ids.includes(g.id)) : keyGroups;
  }
  function saveGroups(user: string, revision: number, groups: string[]) {
    const prior = grantsFor(user);
    if (revision !== prior.revision) throw new SupplyFailure("revision_conflict");
    if (!prior.groups || groups.some((id) => !keyGroups.some((g) => g.id === id)))
      throw new SupplyFailure("channel_denied");
    access.set(user, {
      ...prior,
      revision: revision + 1,
      groups: [...new Set(groups)]
    });
  }
  function groupChannels(ids: string[] = []) {
    return keyGroups
      .filter((g) => ids.includes(g.id))
      .flatMap((g) => Object.values(g.assignments));
  }
  function grantList(a: PreviewAccess) {
    return {
      revision: a.revision,
      channels: [...new Set([...a.channels, ...groupChannels(a.groups)])]
    };
  }
  function permits(a: PreviewAccess, maker: string, channel: string) {
    return (
      a.channels.includes(channel) ||
      keyGroups.some(
        (g) => a.groups?.includes(g.id) && g.assignments[maker] === channel
      )
    );
  }
  function choicesFor(user: string, allowed = grantsFor(user)): Choices {
    const dir = data.value.directory;
    return Object.fromEntries(
      grantList(allowed).channels.flatMap((id) => {
        const channel = dir.apiProviders[id];
        if (!channel) return [];
        const models: Record<string, string> = {};
        for (const m of data.value.models) {
          const maker = dir.actualModels[m.id]?.modelProvider;
          if (
            maker &&
            visibleTo(user, m) &&
            Object.hasOwn(channel.modelMapping, m.id) &&
            permits(allowed, maker, id)
          )
            models[m.id] = maker;
        }
        return Object.keys(models).length
          ? [[id, { displayName: channel.displayName, models }]]
          : [];
      })
    );
  }
  let approvals: Record<string, unknown>[] = [];
  // This fixture has access to the coding-only Anthropic entry, but not the other subscription.
  function visibleTo(user: string, m: Listing) {
    return m.listed && (user !== "guide" || m.id !== "claude-haiku-4.5");
  }
  function resetGuide() {
    const plans: [string, Record<string, string>][] = [
      ["开发与研究", { DeepSeek: "direct", Qwen: "local-qwen" }],
      ["Flash 轻量账号", { DeepSeek: "gateway" }],
      ["编码专用", { Anthropic: "aggregator" }],
      ["已失去渠道授权", { Mistral: "retired" }]
    ];
    personal.set(
      "guide",
      plans.map(([name, assignments], i) => ({
        name,
        assignments,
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
    if (path.startsWith("/consumption/grants/")) {
      const target = decodeURIComponent(path.split("/").at(-1)!);
      const prior = grantsFor(target);
      if (body) {
        if (body.revision !== prior.revision)
          throw new SupplyFailure("revision_conflict");
        // Provider onboarding adds one explicit channel. Keep the other
        // channels scoped to the makers selected by the administrator.
        const channels = body.channels as string[];
        const grouped = new Set(groupChannels(prior.groups));
        if ([...grouped].some((id) => !channels.includes(id)))
          throw new SupplyFailure("channel_denied");
        access.set(target, {
          ...prior,
          revision: prior.revision + 1,
          channels: channels.filter(
            (id) => !grouped.has(id) || prior.channels.includes(id)
          )
        });
      }
      return grantList(grantsFor(target));
    }
    if (path === "/consumption") return choicesFor(user);
    const keys = personal.get(user) ?? [];
    if (!body) return keys;
    const old = keys.find((k) => k.keyId === path.split("/")[2]);
    if (path !== "/keys" && (!old || old.revision !== body.revision))
      throw new SupplyFailure("revision_conflict");
    if (old && path.endsWith("/revoke")) {
      personal.set(
        user,
        keys.filter((k) => k !== old)
      );
      return;
    }
    const available = consumer(user, "/consumption") as Choices;
    if (
      !Object.entries(body.assignments as Record<string, string>).every(([maker, id]) =>
        Object.values(available[id]?.models ?? {}).includes(maker)
      )
    )
      throw new SupplyFailure("channel_denied");
    const key = {
      keyId: old?.keyId ?? crypto.randomUUID(),
      name: String(body.name),
      createdAt: old?.createdAt ?? new Date().toISOString(),
      revision: (old?.revision ?? 0) + 1,
      assignments: body.assignments as Record<string, string>
    };
    personal.set(user, [key, ...keys.filter((k) => k !== old)]);
    return old ? key : { key, token: "xllm_preview".padEnd(48, "0") };
  }
  function source(userId: string, manager: boolean, observe: boolean): ChatSource {
    const personalMode = groupUsers.some((u) => u.id === userId);
    return {
      catalog: async () => ({
        ...catalogOf(
          userId === "guide"
            ? {
                ...data.value,
                models: data.value.models.filter((m) => visibleTo(userId, m))
              }
            : data.value,
          manager
        ),
        consumptionEnabled: personalMode || undefined
      }),
      async stream(model, messages, signal, trace, text, _session, keyId) {
        const startedAt = Date.now(),
          run = epoch;
        const listing = data.value.models.find(
          (m) => visibleTo(userId, m) && m.id === model
        );
        if (!listing || listing.coding) throw new Error("当前模型未开放试用");
        const key = personal.get(userId)?.find((k) => k.keyId === keyId);
        const maker =
          data.value.directory.actualModels[model]?.modelProvider ?? undefined;
        const required = maker && key?.assignments[maker];
        if (personalMode && !key) throw new Error("请选择支持此模型的个人 Key");
        if (
          keyId &&
          (!required ||
            !data.value.directory.apiProviders[required]?.modelMapping[model] ||
            !maker ||
            !permits(grantsFor(userId), maker, required))
        )
          throw new Error("该 Key 无法使用此模型");
        const actual = binding(data.value, model, 0, required);
        const scenario = chat.controls.scenario;
        let completed = false;
        try {
          if (!actual) {
            trace.messageId = crypto.randomUUID();
            trace.status = 504;
            throw new Error("模拟请求等待绑定超时，当前没有支持该模型的实例");
          }
          trace.workerId = actual.workerId;
          await chat.source.stream(model, messages, signal, trace, text);
          completed = true;
        } finally {
          if (run === epoch) {
            const finishedAt = Date.now();
            const outcome = completed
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
            const row: Call = {
              ...actual,
              ...(key
                ? {
                    consumptionKeyId: keyId,
                    consumptionKeyName: key.name,
                    requestedApiProvider: required,
                    actualApiProvider: actual ? required : undefined,
                    modelProvider: maker
                  }
                : {}),
              entrypoint: "playground",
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
              submitted: true,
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
              reason: !actual ? "binding" : undefined,
              tokens: {
                input: trace.inputTokens ?? null,
                output: trace.outputTokens ?? null,
                cacheCreation: null,
                cacheRead: null
              }
            };
            records.value = [row, ...records.value].slice(0, 1000);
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
  function managed(): Management {
    const state = data.value;
    const apiProviders: Management["apiProviders"] = Object.fromEntries(
      state.channels
        .filter((c) => c.host === local)
        .map((c) => [
          c.id,
          {
            authentication: c.auth,
            modelMapping: c.mapping,
            endpoint: c.endpoint,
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
            models: p.models,
            maxParallel: p.count,
            credentialConfigured: true,
            usageType: (p.usage ||
              null) as Management["providers"][string]["usageType"],
            enabled: !p.disabled,
            verifying: false,
            state: p.draining ? "draining" : p.disabled ? "disabled" : "enabled",
            installedWorkers: p.disabled ? 0 : p.count,
            activeExecutions: busy.has(p.id) ? 1 : 0
          }
        ])
    );
    return {
      hostKey: local,
      available: true,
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
      return {
        passed: true,
        status: 200,
        model,
        upstreamRequestModel: current.apiProviders[p.apiProvider].modelMapping[model],
        upstreamModel: "demo-result",
        durationMillis: 82,
        result: "verified"
      };
    }
    if (action === "channel") {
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
      if (action === "create" && old) throw new SupplyFailure("duplicate");
      if (busy.has(id) && action !== "disable") throw new SupplyFailure("busy");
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
      if (action === "disable" || action === "enable") {
        p.disabled = action === "disable";
        p.draining = p.disabled && busy.has(id);
      } else {
        p.count = Number(body.maxParallel);
        p.models = body.models as string[];
        p.usage = String(body.usageType ?? "");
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
    revision: number,
    coding = false
  ) {
    const d = data.value.directory;
    if (revision !== d.revision) throw new SupplyFailure("revision_conflict");
    if (kind === "apiProviders") {
      const was = d.apiProviders[id];
      values.definitionRevision = was
        ? was.definitionRevision +
          Number(
            !sameMapping(
              was.modelMapping,
              values.modelMapping as Definition["modelMapping"]
            )
          )
        : 1;
    }
    const directory = directorySchema.parse({
      ...d,
      revision: d.revision + 1,
      [kind]: { ...d[kind], [id]: values }
    });
    const state = data.value;
    const next =
      kind === "actualModels" && !state.models.some((m) => m.id === id)
        ? changeListing(
            state,
            listing(id, directory.actualModels[id].modelProvider ?? "", coding),
            { type: "models" },
            false
          )
        : state;
    data.value = { ...next, directory };
    return directory;
  }
  function setEnabled(id: string, listed: boolean) {
    const current = data.value.models.find((m) => m.id === id);
    if (!current) throw new Error("请刷新后核对模型。");
    data.value = changeListing(
      data.value,
      { ...current, listed },
      { type: "models", id },
      false
    );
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
    endpoint: string,
    changes: Record<string, string[]>
  ) {
    const state = data.value,
      def = state.directory.apiProviders[definitionId];
    const prior = state.channels.find((c) => c.id === id && c.host === host);
    if (
      prior?.definitionId &&
      (prior.definitionId !== definitionId ||
        (prior.definitionRevision ?? 0) >= def.definitionRevision)
    )
      throw new SupplyFailure("revision_conflict");
    if (prior && def.addressMode === "fixed" && prior.endpoint !== def.endpoint)
      throw new SupplyFailure("fixed_target");
    const next: Channel = {
      host,
      id,
      definitionId,
      definitionRevision: def.definitionRevision,
      auth: def.authentication === "x-api-key" ? "x-api-key" : "bearer",
      anonymous: def.authentication === "none",
      endpoint: def.endpoint ?? prior?.endpoint ?? endpoint,
      mapping: { ...def.modelMapping }
    };
    version++;
    data.value = {
      ...state,
      channels: [...state.channels.filter((c) => c.host !== host || c.id !== id), next],
      instances: state.instances.map((p) =>
        p.host === host && p.channel === id && Object.hasOwn(changes, p.id)
          ? { ...p, models: changes[p.id] }
          : p
      )
    };
    return managed();
  }
  return {
    data,
    keyGroups,
    groupUsers,
    assignedGroups,
    grantsFor,
    saveGroups,
    choicesFor,
    protocolPlaceholders: ["Chat Completions", "Responses"] as const,
    desktop,
    consumer,
    define,
    setEnabled,
    useDefinition,
    records,
    reset,
    resetConsumer(user = "first") {
      epoch++;
      chat.controls.selectScenario("complete");
      if (user === "guide") {
        resetGuide();
        return;
      }
      personal.delete("first");
      records.value = records.value.filter((r) => r.userId !== "first");
    },
    source,
    supplies,
    managed,
    modify,
    simulate,
    controls: chat.controls
  };
}
export type Demo = ReturnType<typeof createDemo>;
