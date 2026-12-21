import { shallowRef, type ShallowRef } from "vue";
import type { Choices, PersonalKey } from "../consumption/keys";
import {
  groupProblem,
  makerRoutes,
  type GroupDraft,
  type ModelGroup
} from "../consumption/groups";
import type { Declarations, Listing } from "./data";
import { SupplyFailure } from "../supply/managed";
import { validId } from "../supply/summary";
import { presets } from "../supply/references";

const initialUsers = [
  { id: "1000", name: "平台管理员" },
  { id: "first", name: "新消费者" },
  { id: "guide", name: "多渠道接入" }
];

function seed(prepared: boolean): ModelGroup[] {
  const flash = "deepseek-flash",
    pro = "deepseek-pro";
  const route = (channel: string, ...models: string[]) => ({ channel, models });
  function group(id: string, name: string, routes: ModelGroup["routes"]): ModelGroup {
    return { id, name, routes, description: "", enabled: true, revision: 1 };
  }
  return [
    group("default", "默认分组", {
      DeepSeek: route("direct", flash, pro),
      Anthropic: route("aggregator", "claude-haiku-4.5", "claude-haiku-5-5"),
      Google: route("aggregator", "gemini-3.1-flash-lite"),
      Qwen: route("local-qwen", "qwen3-1.7b", "qwen3-0.6b", "qwen-coder")
    }),
    group("development", "开发与研究", {
      DeepSeek: route("direct", flash, pro),
      Qwen: route("research", "qwen3-1.7b")
    }),
    group("aggregate", "统一出口", {
      DeepSeek: route("aggregator", flash, pro),
      Anthropic: route("aggregator", "claude-haiku-4.5", "claude-haiku-5-5"),
      Google: route("aggregator", "gemini-3.1-flash-lite")
    }),
    group("light", "轻量接入", { DeepSeek: route("aggregator", flash) }),
    ...(prepared
      ? [
          group("official", "官方直连", {
            Anthropic: route(
              "anthropic-direct",
              "claude-sonnet-5-5",
              "claude-haiku-5-5-general",
              "claude-opus-5-5"
            ),
            DeepSeek: route("deepseek-direct", flash, pro)
          }),
          group("coding", "编码订阅", {
            Zhipu: route("opencode-go", "glm-5.3-coding"),
            Moonshot: route("opencode-go", "kimi-k3.1-pro-coding")
          })
        ]
      : [])
  ];
}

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

export function createGroupAccess(
  data: ShallowRef<Declarations>,
  personal: Map<string, PersonalKey[]>
) {
  const groupUsers = [...initialUsers];
  const prepared = Object.hasOwn(data.value.directory.apiProviders, "opencode-go");
  const directory = shallowRef(seed(prepared));
  const recommended = shallowRef("default");
  const members = shallowRef(new Map(initialUsers.map((u) => [u.id, "default"])));
  let version = 0;
  const managed = (user: string) => groupUsers.some((u) => u.id === user);
  const groupFor = (user: string) =>
    directory.value.find((g) => g.id === members.value.get(user));
  const keyCount = (user: string) => personal.get(user)?.length ?? 0;
  function addMember(id: string, name: string) {
    if (!managed(id)) {
      groupUsers.push({ id, name });
      version++;
    }
  }
  function reset() {
    legacy.clear();
    members.value = new Map(initialUsers.map((u) => [u.id, "default"]));
    directory.value = seed(prepared);
    recommended.value = "default";
    version++;
  }
  function assign(
    user: string,
    id: string,
    expected: number,
    expectedData: Declarations
  ) {
    if (expected !== version || data.value !== expectedData)
      throw new SupplyFailure("revision_conflict");
    if (
      !managed(user) ||
      (id && !directory.value.some((g) => g.id === id && g.enabled))
    )
      throw new SupplyFailure("channel_denied");
    const next = new Map(members.value);
    if (id) next.set(user, id);
    else next.delete(user);
    members.value = next;
    version++;
  }
  // Keep old direct-channel fixtures isolated from the personal group scenario.
  const legacy = new Map<string, { revision: number; channels: string[] }>();
  const seededChannels = Object.keys(data.value.directory.apiProviders).filter(
    (id) => !presets.some((p) => p.id === id)
  );
  function legacyGrant(user: string, body?: Record<string, unknown>) {
    if (managed(user)) throw new SupplyFailure("channel_denied");
    const prior = legacy.get(user) ?? { revision: 0, channels: seededChannels };
    if (!body) return prior;
    if (body.revision !== prior.revision) throw new SupplyFailure("revision_conflict");
    const next = {
      revision: prior.revision + 1,
      channels: [...(body.channels as string[])]
    };
    legacy.set(user, next);
    return next;
  }
  function visibleTo(user: string, m: Listing) {
    return m.listed && (user !== "guide" || m.id !== "claude-haiku-4.5");
  }
  function choicesFor(
    user: string,
    group: ModelGroup | null | undefined = groupFor(user)
  ): Choices {
    const dir = data.value.directory;
    const result: Choices = Object.create(null);
    const direct = managed(user) ? undefined : legacyGrant(user).channels;
    for (const m of data.value.models) {
      const maker = dir.actualModels[m.id]?.modelProvider;
      if (!maker || !visibleTo(user, m)) continue;
      const route = group?.enabled ? group.routes[maker] : undefined;
      const ids = direct ?? (route?.models.includes(m.id) ? [route.channel] : []);
      for (const id of ids) {
        const channel = dir.apiProviders[id];
        if (!channel || !Object.hasOwn(channel.modelMapping, m.id)) continue;
        (result[id] ??= {
          displayName: channel.displayName,
          models: Object.create(null)
        }).models[m.id] = maker;
      }
    }
    return result;
  }
  // This projection keeps the existing guide and Playground readers working.
  // No destination or model scope is saved on a personal group credential.
  function assignmentsFor(user: string) {
    return Object.fromEntries(
      Object.entries(choicesFor(user)).flatMap(([id, c]) =>
        Object.values(c.models).map((maker) => [maker, id])
      )
    );
  }
  function reviewGroup(draft: GroupDraft) {
    const groups = directory.value,
      prior = groups.find((g) => g.id === draft.id);
    if ((prior?.revision ?? 0) !== draft.revision)
      throw new SupplyFailure("revision_conflict");
    const problem = groupProblem(draft, groups, makerRoutes(data.value.directory));
    if (!validId(draft.id) || problem || (!prior && groups.length >= 128))
      throw new Error(problem || "请核对分组 ID 和数量上限（128）。");
    const next: ModelGroup = {
      id: draft.id,
      name: draft.name.trim(),
      description: draft.description.trim(),
      enabled: draft.enabled,
      revision: draft.revision + 1,
      routes: Object.fromEntries(
        Object.entries(draft.routes).map(([maker, r]) => [
          maker,
          { channel: r.channel, models: [...r.models] }
        ])
      )
    };
    const updated = prior
      ? groups.map((g) => (g === prior ? next : g))
      : [...groups, next];
    const defaultId =
      next.enabled && draft.recommended
        ? next.id
        : recommended.value === next.id
          ? ""
          : recommended.value;
    const changes = routeChanges(prior, next);
    const bound = groupUsers.filter((u) => members.value.get(u.id) === next.id);
    const affected = bound.filter((u) => {
      const before = choicesFor(u.id, prior ?? null),
        after = choicesFor(u.id, next);
      return changes.some(
        (c) =>
          (c.from && before[c.from]?.models[c.model]) ||
          (c.to && after[c.to]?.models[c.model])
      );
    });
    const impact = {
      bound: bound.length,
      users: affected.map((u) => u.name),
      keys: affected.reduce((sum, u) => sum + keyCount(u.id), 0)
    };
    const revision = version,
      state = data.value;
    return {
      impact,
      changes,
      defaultId,
      commit() {
        if (version !== revision || data.value !== state)
          throw new SupplyFailure("revision_conflict");
        directory.value = updated;
        recommended.value = defaultId;
        version++;
        return next;
      }
    };
  }
  return {
    groupUsers,
    directory,
    recommended,
    managed,
    groupFor,
    assign,
    addMember,
    keyCount,
    choicesFor,
    assignmentsFor,
    visibleTo,
    legacyGrant,
    reviewGroup,
    reset,
    get version() {
      return version;
    },
    keyChanged() {
      version++;
    }
  };
}
