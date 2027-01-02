import { modelIds } from "../supply/summary";
import { shallowRef, type ShallowRef } from "vue";
import type { Choices, PersonalKey } from "../consumption/keys";
import {
  grants,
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
import { standardMultiplier, trim } from "../shared/pricing";

type SavedGroup = ModelGroup & { groupIdentity: string };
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

export function createGroupAccess(
  data: ShallowRef<Declarations>,
  personal: Map<string, PersonalKey[]>
) {
  const groupUsers = [...initialUsers];
  if (data.value.strict)
    groupUsers.push(
      { id: "owner", name: "应用管理员" },
      { id: "alice", name: "团队成员" },
      { id: "viewer", name: "资源观察员" }
    );
  const prepared = Object.hasOwn(data.value.directory.apiProviders, "opencode-go");
  const directory = shallowRef(
    seed(prepared, !!data.value.directory.apiProviders.video)
  );
  const recommended = shallowRef("default");
  const members = shallowRef(new Map(groupUsers.map((u) => [u.id, "default"])));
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
    members.value = new Map(groupUsers.map((u) => [u.id, "default"]));
    directory.value = seed(prepared, !!data.value.directory.apiProviders.video);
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
    prune(user, groupFor(user));
    version++;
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
    const problem = groupProblem(draft, groups, makerRoutes(data.value.directory));
    if (!validId(draft.id) || problem || (!prior && groups.length >= 128))
      throw new Error(problem || "请核对分组 ID 和数量上限（128）。");
    const next: SavedGroup = {
      id: draft.id,
      groupIdentity: prior?.groupIdentity ?? crypto.randomUUID(),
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
      ...pricing(
        prior,
        next,
        bound.map((u) => u.id)
      ),
      bound: bound.length,
      boundKeys: bound.reduce((sum, u) => sum + keyCount(u.id), 0),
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
        for (const u of bound) prune(u.id, next);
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
    members.value = new Map(previous.members);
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
    keyChanged() {
      version++;
    }
  };
}
