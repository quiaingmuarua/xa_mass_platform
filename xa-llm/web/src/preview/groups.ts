import { modelIds } from "../supply/summary";
import { shallowRef, type ShallowRef } from "vue";
import type { Choices, PersonalKey } from "../consumption/keys";
import {
  grants,
  fixedGrants,
  type FixedRoutes,
  groupProblem,
  routeChanges,
  makerRoutes,
  type GroupDraft,
  type ModelGroup
} from "../consumption/groups";
import type { Declarations } from "./data";
import { SupplyFailure } from "../supply/managed";
import { singleVideoLookup } from "../supply/draft";
import { validId } from "../supply/summary";
import {
  multiplierSchema,
  standardMultiplier,
  trim,
  type Rates
} from "../shared/pricing";

export type SavedGroup = ModelGroup & { groupIdentity: string };
const localQwenMultiplier = "0.0000";

const initialUsers = [
  { id: "1000", name: "平台管理员" },
  { id: "first", name: "新消费者" },
  { id: "guide", name: "多渠道接入" }
];

function seed(prepared: boolean, video: boolean): SavedGroup[] {
  const flash = "deepseek-flash",
    pro = "deepseek-pro";
  const route = (channel: string, ...models: string[]) => ({ channel, models });
  function group(
    id: string,
    name: string,
    routes: Record<string, ReturnType<typeof route>>
  ): SavedGroup {
    const channels: ModelGroup["channels"] = Object.create(null);
    for (const r of Object.values(routes))
      (channels[r.channel] ??= {
        scope: "selected",
        ...(r.channel === "video" ? { videoEnabled: true } : {}),
        models: [],
        multiplier:
          r.channel === "local-qwen" ? localQwenMultiplier : standardMultiplier
      }).models.push(...r.models);
    return {
      id,
      groupIdentity: crypto.randomUUID(),
      name,
      channels,
      defaults: {},
      description: "",
      enabled: true,
      revision: 1
    };
  }
  return [
    group("default", "默认分组", {
      DeepSeek: route("direct", flash, pro),
      ...(video
        ? { ByteDance: route("video", "doubao-seedance-2-0-fast-260128") }
        : {}),
      Anthropic: route("aggregator", "claude-haiku-4.5", "claude-haiku-5-5"),
      Google: route("aggregator", "gemini-3.1-flash-lite"),
      Qwen: route("local-qwen", "qwen3-1.7b", "qwen3-0.6b", "qwen-coder")
    }),
    group("light", "轻量接入", { DeepSeek: route("aggregator", flash) }),
    ...(prepared
      ? [
          group("coding", "编码订阅", {
            DeepSeek: route("deepseek-responses", flash),
            Zhipu: route("opencode-go", "glm-5.3"),
            Moonshot: route("opencode-go", "kimi-k3.1-pro")
          })
        ]
      : [])
  ];
}

function fixedSeed(d: Declarations["directory"]): SavedGroup[] {
  const group = (
    id: string,
    name: string,
    userConcurrency: number,
    multiplier: string,
    targets: Record<string, string>
  ): SavedGroup => {
    const routes: FixedRoutes = {};
    for (const [maker, channel] of Object.entries(targets)) {
      if (d.apiProviders[channel])
        routes[maker] = {
          channel,
          scope: "all",
          models: [],
          videoEnabled: channel === "video"
        };
    }
    return {
      id,
      name,
      groupIdentity: crypto.randomUUID(),
      description: "",
      enabled: true,
      chargeCredits: true,
      userConcurrency,
      revision: 1,
      routes,
      multiplier,
      defaults: {},
      channels: fixedGrants(routes, multiplier, d)
    };
  };
  return [
    group("direct", "官方直连组", 10, "1", {
      DeepSeek: "direct",
      OpenAI: "openai-demo",
      Qwen: "local-qwen"
    }),
    group("value", "经济组", 5, "0.8", {
      DeepSeek: "aggregator",
      Anthropic: "aggregator",
      Google: "aggregator"
    }),
    group("local", "本地模型组", 3, "1", { Qwen: "local-qwen" }),
    group("media", "多媒体组", 2, "1", { ByteDance: "video" })
  ].filter((g) => Object.keys(g.routes!).length);
}
export function createGroupAccess(
  data: ShallowRef<Declarations>,
  personal: Map<string, PersonalKey[]>,
  fixed = false
) {
  const groupUsers = [...initialUsers];
  if (data.value.strict)
    groupUsers.push(
      { id: "owner", name: "应用管理员" },
      { id: "alice", name: "团队成员" },
      { id: "viewer", name: "资源观察员" }
    );
  const prepared = Object.hasOwn(data.value.directory.apiProviders, "opencode-go");
  const initial = () =>
    fixed
      ? fixedSeed(data.value.directory)
      : seed(prepared, !!data.value.directory.apiProviders.video);
  const directory = shallowRef(initial());
  const recommended = shallowRef(fixed ? "" : "default");
  function initialMembership() {
    return new Map<string, string[]>(
      groupUsers.map(({ id }) => [
        id,
        directory.value
          .filter((g) =>
            !fixed
              ? g.id === "default"
              : id === "alice" || id === "first" || id === "guide" || id === "1000"
                ? true
                : g.id === "local"
          )
          .map((g) => g.groupIdentity)
      ])
    );
  }
  const members = shallowRef(initialMembership());
  type Change = { maker: string; from: string; to: string };
  const pending = new Map<string, Change[]>();
  const slot = (user: string, identity: string) => user + "/" + identity;
  const prices = new Map<string, Rates>();
  const priceVersions = new Map<string, number>();
  const free = { input: "0", output: "0", cacheRead: "0", cacheWrite: "0" };
  function seedPrices() {
    prices.clear();
    priceVersions.clear();
    if (!fixed) return;
    for (const id of modelIds(data.value.directory.apiProviders["local-qwen"]))
      prices.set("local-qwen/" + id, free);
    for (const id of ["deepseek-flash", "deepseek-pro"]) {
      prices.set("direct/" + id, {
        input: id.endsWith("flash") ? "0.15" : "0.5",
        output: id.endsWith("flash") ? "0.6" : "2",
        cacheRead: "0.03",
        cacheWrite: "0.1"
      });
      prices.set("aggregator/" + id, {
        input: id.endsWith("flash") ? "0.125" : "0.45",
        output: id.endsWith("flash") ? "0.5" : "1.8",
        cacheRead: "0.02",
        cacheWrite: "0.1"
      });
    }
    prices.set("openai-demo/gpt-example", {
      input: "1",
      output: "4",
      cacheRead: "0.1",
      cacheWrite: "1"
    });
    prices.set("video/doubao-text", {
      input: "0.1",
      output: "0.4",
      cacheRead: "0.02",
      cacheWrite: "0.1"
    });
  }
  seedPrices();
  let version = 0;
  function channelPrice(channel: string, model: string) {
    const id = channel + "/" + model;
    const rates = prices.get(id);
    return rates
      ? { rates, currency: "POINTS", revision: priceVersions.get(id) ?? 1 }
      : undefined;
  }
  function priceChanged(channel: string, model: string, rates: Rates) {
    const id = channel + "/" + model;
    prices.set(id, rates);
    priceVersions.set(id, (priceVersions.get(id) ?? 1) + 1);
    version++;
  }
  const managed = (user: string) => groupUsers.some((u) => u.id === user);
  const groupsFor = (user: string) =>
    directory.value.filter((g) => members.value.get(user)?.includes(g.groupIdentity));
  const groupFor = (user: string, identity?: string) =>
    identity
      ? groupsFor(user).find((g) => g.groupIdentity === identity)
      : groupsFor(user)[0];
  const held = (user: string, identity: string) =>
    pending.get(slot(user, identity)) ?? [];
  const keysFor = (user: string, identity: string) =>
    (personal.get(user) ?? []).filter((k) => !fixed || k.groupIdentity === identity);
  function bindings(user: string, group?: SavedGroup) {
    if (!group?.enabled) return {};
    const blocked = new Set(held(user, group.groupIdentity).map((c) => c.maker));
    return Object.fromEntries(
      Object.entries(group.routes ?? {})
        .filter(([maker]) => !blocked.has(maker))
        .map(([m, r]) => [m, r.channel])
    );
  }
  function confirm(user: string, identity: string, maker: string, expected: number) {
    const g = groupFor(user, identity);
    const changes = held(user, identity);
    if (
      !g?.enabled ||
      version !== expected ||
      !changes.some((c) => c.maker === maker && c.to === g.routes?.[maker]?.channel)
    )
      throw new SupplyFailure("revision_conflict");
    pending.set(
      slot(user, identity),
      changes.filter((c) => c.maker !== maker)
    );
    version++;
  }
  function setMembership(user: string, ids: string[]) {
    if (!managed(user) || new Set(ids).size !== ids.length)
      throw new SupplyFailure("invalid_request");
    const current = members.value.get(user) ?? [];
    if (
      ids.some(
        (id) =>
          !directory.value.some(
            (g) => g.groupIdentity === id && (g.enabled || current.includes(id))
          )
      )
    )
      throw new SupplyFailure("channel_denied");
    if (fixed)
      for (const id of current) {
        if (ids.includes(id)) continue;
        pending.delete(slot(user, id));
        for (const key of keysFor(user, id)) {
          key.groupState = "restore";
          key.revision++;
        }
      }
    members.value = new Map(members.value).set(user, [...ids]);
    version++;
  }
  const keyCount = (user: string) => personal.get(user)?.length ?? 0;
  function addMember(id: string, name: string) {
    if (!managed(id)) {
      groupUsers.push({ id, name });
      version++;
    }
  }
  function reset() {
    pending.clear();
    directory.value = initial();
    members.value = initialMembership();
    seedPrices();
    recommended.value = fixed ? "" : "default";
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
    const selected = directory.value.find((g) => g.id === id);
    setMembership(user, selected ? [selected.groupIdentity] : []);
    if (!fixed) prune(user, groupFor(user));
  }
  function choicesFor(
    user: string,
    group: ModelGroup | null | undefined = groupFor(user)
  ): Choices {
    const dir = data.value.directory;
    const result: Choices = Object.create(null);
    if (!group?.enabled) return result;
    for (const { channel: id, active: models, multiplier } of grants(group, dir)) {
      const channel = dir.apiProviders[id];
      if (!channel) continue;
      const choices = Object.create(null);
      const available = new Set(modelIds(channel));
      const routes = channel.protocols ?? {
        [channel.protocol ?? "anthropic_messages"]: channel
      };
      for (const model of models) {
        const maker = dir.actualModels[model]?.modelProvider;
        if (!maker || !available.has(model)) continue;
        for (const [name, route] of Object.entries(routes))
          if (Object.hasOwn(route.modelMapping, model))
            (choices[name] ??= []).push(model);
        (result[id] ??= {
          displayName: channel.displayName,
          modelsByProtocol: choices,
          multiplier,
          models: Object.create(null)
        }).models[model] = maker;
        const video = routes.seedance;
        if (video?.modelMapping[model]) {
          result[id].videoDeleteSupported = !singleVideoLookup(video.endpoint);
          if (
            singleVideoLookup(video.endpoint) &&
            video.modelMapping[model] === "doubao-seedance-2-5-260628"
          )
            (result[id].videoDraftModels ??= []).push(model);
        }
      }
    }
    return result;
  }
  function prune(user: string, group?: ModelGroup) {
    const available = choicesFor(user, group ? { ...group, enabled: true } : null);
    for (const key of personal.get(user) ?? []) {
      const lost = Object.keys(key.assignments).filter(
        (m) => !Object.values(available[key.assignments[m]]?.models ?? {}).includes(m)
      );
      if (lost.length) {
        for (const m of lost) delete key.assignments[m];
        key.unavailable = [...new Set([...(key.unavailable ?? []), ...lost])];
        key.revision++;
      }
    }
  }
  function pricing(
    prior: ModelGroup | undefined,
    next: ModelGroup | undefined,
    users: string[]
  ) {
    const multipliers = Object.entries(next?.channels ?? {}).flatMap(([channel, g]) => {
      const from = prior?.channels[channel]?.multiplier ?? "";
      return trim(from) === trim(g.multiplier)
        ? []
        : [{ channel, from, to: g.multiplier }];
    });
    const keys = users.flatMap((u) => personal.get(u) ?? []);
    const priceKeys =
      prior?.enabled && next?.enabled
        ? keys.filter((k) =>
            Object.values(k.assignments).some((id) =>
              multipliers.some((m) => m.channel === id && m.from)
            )
          ).length
        : 0;
    const active = choicesFor("", next ? { ...next, enabled: true } : null);
    const reconfigureKeys = keys.filter((k) =>
      Object.entries(k.assignments).some(
        ([maker, id]) => !Object.values(active[id]?.models ?? {}).includes(maker)
      )
    ).length;
    return { multipliers, priceKeys, reconfigureKeys };
  }
  function reviewGroup(draft: GroupDraft) {
    const groups = directory.value,
      prior = groups.find((g) => g.id === draft.id);
    if ((prior?.revision ?? 0) !== draft.revision)
      throw new SupplyFailure("revision_conflict");
    if (fixed) {
      const routes = draft.routes;
      if (
        !routes ||
        !Object.keys(routes).length ||
        Object.keys(routes).length > 100 ||
        !multiplierSchema.safeParse(draft.multiplier).success ||
        !Number.isInteger(draft.userConcurrency) ||
        (draft.userConcurrency ?? 0) < 1 ||
        (draft.userConcurrency ?? 0) > 1024
      )
        throw new SupplyFailure("invalid_request");
      const directory = data.value.directory;
      const index = makerRoutes(directory);
      for (const [maker, r] of Object.entries(routes)) {
        const models = index.get(maker)?.get(r.channel);
        if (
          !models ||
          !["all", "selected"].includes(r.scope) ||
          !Array.isArray(r.models) ||
          (r.scope === "all" && r.models.length > 0) ||
          r.models.some((m) => !models.includes(m)) ||
          (r.scope === "selected" &&
            (!r.models.length ||
              (!r.videoEnabled &&
                r.models.some((m) => directory.actualModels[m]?.kind === "video")))) ||
          new Set(r.models).size !== r.models.length ||
          !(r.scope === "all" ? models : r.models).some(
            (m) => r.videoEnabled || directory.actualModels[m]?.kind !== "video"
          )
        )
          throw new SupplyFailure("channel_denied");
      }
      draft = {
        ...draft,
        defaults: {},
        recommended: false,
        channels: fixedGrants(routes, draft.multiplier!, directory)
      };
    }
    const problem = groupProblem(draft, groups, makerRoutes(data.value.directory));
    if (!validId(draft.id) || problem || (!prior && groups.length >= 128))
      throw new Error(problem || "请核对分组 ID 和数量上限（128）。");
    const next: SavedGroup = {
      id: draft.id,
      groupIdentity: prior?.groupIdentity ?? crypto.randomUUID(),
      ...(fixed
        ? {
            routes: JSON.parse(JSON.stringify(draft.routes)),
            multiplier: draft.multiplier
          }
        : {}),
      name: draft.name.trim(),
      description: draft.description.trim(),
      enabled: draft.enabled,
      chargeCredits: !!draft.chargeCredits,
      userConcurrency: draft.userConcurrency ?? 4,
      revision: draft.revision + 1,
      channels: JSON.parse(JSON.stringify(draft.channels)),
      defaults: { ...draft.defaults }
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
    const changes = routeChanges(prior, next, data.value.directory);
    if (
      prior &&
      !fixed &&
      prior.name === next.name &&
      prior.description === next.description &&
      prior.enabled === next.enabled &&
      JSON.stringify(prior.defaults) === JSON.stringify(next.defaults) &&
      Object.keys(prior.channels).length === Object.keys(next.channels).length &&
      Object.entries(next.channels).every(
        ([id, g]) =>
          prior.channels[id]?.scope === g.scope &&
          !!prior.channels[id]?.videoEnabled === !!g.videoEnabled &&
          JSON.stringify(prior.channels[id].models) === JSON.stringify(g.models)
      )
    )
      next.revision = prior.revision;
    const bound = groupUsers.filter((u) =>
      members.value.get(u.id)?.includes(next.groupIdentity)
    );
    const switches = Object.entries(next.routes ?? {}).flatMap(([maker, r]) => {
      const from = prior?.routes?.[maker]?.channel;
      return from && from !== r.channel ? [{ maker, from, to: r.channel }] : [];
    });
    const affected = fixed
      ? []
      : bound.filter((u) => {
          const before = choicesFor(u.id, prior ?? null),
            after = choicesFor(u.id, next);
          return changes.some(
            (c) =>
              (c.from && before[c.from]?.models[c.model]) ||
              (c.to && after[c.to]?.models[c.model])
          );
        });
    const impact = {
      ...(fixed
        ? { multipliers: [], priceKeys: 0, reconfigureKeys: 0 }
        : pricing(
            prior,
            next,
            bound.map((u) => u.id)
          )),
      bound: bound.length,
      boundKeys: bound.reduce(
        (sum, u) => sum + keysFor(u.id, next.groupIdentity).length,
        0
      ),
      users: affected.map((u) => u.name),
      keys: affected
        .flatMap((u) => personal.get(u.id) ?? [])
        .filter((key) =>
          changes.some((change) => {
            const maker =
              data.value.directory.actualModels[change.model]?.modelProvider;
            return maker && key.assignments[maker] === (change.from || change.to);
          })
        ).length
    };
    // Compute each user's unconfirmed origin once, for both the impact and commit.
    const outgoing = new Map<string, Change[]>();
    let confirmations = 0;
    if (fixed)
      for (const { id: user } of bound) {
        const id = next.groupIdentity;
        if (!keysFor(user, id).some((k) => k.groupState !== "restore")) continue;
        const deferred = new Map(
          held(user, id)
            .filter((c) => next.routes?.[c.maker])
            .map((c) => [c.maker, c])
        );
        for (const change of switches) {
          const from = deferred.get(change.maker)?.from ?? change.from;
          if (change.to === from) deferred.delete(change.maker);
          else deferred.set(change.maker, { ...change, from });
        }
        if (switches.some((s) => deferred.has(s.maker))) confirmations++;
        outgoing.set(user, [...deferred.values()]);
      }
    const revision = version,
      state = data.value;
    return {
      impact,
      switches,
      confirmations,
      changes,
      defaultId,
      commit() {
        if (version !== revision || data.value !== state)
          throw new SupplyFailure("revision_conflict");
        directory.value = updated;
        recommended.value = defaultId;
        for (const u of bound) {
          if (!fixed) prune(u.id, next);
          else {
            const key = slot(u.id, next.groupIdentity),
              changes = outgoing.get(u.id);
            if (changes?.length) pending.set(key, changes);
            else pending.delete(key);
          }
        }
        version++;
        return next;
      }
    };
  }
  function snapshot() {
    return {
      groupUsers,
      directory: directory.value,
      recommended: recommended.value,
      members: [...members.value],
      pending: [...pending],
      prices: [...prices],
      priceVersions: [...priceVersions],
      version
    };
  }
  function restore(previous: ReturnType<typeof snapshot>) {
    // A price-only edit keeps the routing revision. Unlike the seed, every
    // reviewed group has an explicit billing policy, even in observation mode.
    const preset = previous.directory.find(
      (g) => g.id === "default" && g.revision === 1 && g.chargeCredits == null
    );
    const qwen = preset?.channels["local-qwen"];
    if (qwen?.multiplier === standardMultiplier) qwen.multiplier = localQwenMultiplier;
    directory.value = previous.directory;
    recommended.value = previous.recommended;
    members.value = new Map(
      previous.members.map(([u, ids]) => [
        u,
        Array.isArray(ids)
          ? ids
          : previous.directory.filter((g) => g.id === ids).map((g) => g.groupIdentity)
      ])
    );
    pending.clear();
    prices.clear();
    for (const [k, v] of previous.pending ?? []) pending.set(k, v);
    for (const [k, v] of previous.prices ?? []) prices.set(k, v);
    priceVersions.clear();
    for (const [k, v] of previous.priceVersions ?? []) priceVersions.set(k, v);
    groupUsers.splice(0, groupUsers.length, ...previous.groupUsers);
    version = previous.version;
  }
  return {
    snapshot,
    restore,
    groupUsers,
    directory,
    recommended,
    managed,
    groupFor,
    groupsFor,
    held,
    bindings,
    confirm,
    keysFor,
    channelPrice,
    priceChanged,
    setMembership,
    assign,
    addMember,
    keyCount,
    choicesFor,
    pricing,
    reviewGroup,
    reset,
    get version() {
      return version;
    },
    keyChanged(user?: string, identity?: string) {
      if (user && identity && !keysFor(user, identity).length)
        pending.delete(slot(user, identity));
      version++;
    }
  };
}
