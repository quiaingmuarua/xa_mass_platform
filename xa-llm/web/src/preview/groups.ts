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

// Document-local group grants. Keys continue to store concrete maker/channel pairs.
const initialUsers = [
  { id: "1000", name: "平台管理员" },
  { id: "first", name: "新消费者" },
  { id: "guide", name: "多渠道接入" }
];
type PreviewAccess = {
  revision: number;
  groups?: string[];
  channels: string[]; // Separate direct grants, e.g. from account setup.
};
const initialGroups: Pick<ModelGroup, "id" | "name" | "assignments">[] = [
  {
    id: "default",
    name: "默认分组",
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

function seed() {
  return initialGroups.map((group) => ({
    ...group,
    assignments: { ...group.assignments },
    description: "",
    enabled: true,
    revision: 1
  }));
}

export function createGroupAccess(
  data: ShallowRef<Declarations>,
  personal: Map<string, PersonalKey[]>
) {
  const groupUsers = [...initialUsers];
  const directory = shallowRef<ModelGroup[]>(seed());
  const recommended = shallowRef("default");
  let version = 0;
  const access = new Map<string, PreviewAccess>();
  const seededChannels = Object.keys(data.value.directory.apiProviders).filter(
    (id) => !presets.some((p) => p.id === id)
  );

  function addMember(id: string, name: string) {
    if (!groupUsers.some((u) => u.id === id)) groupUsers.push({ id, name });
  }
  function reset() {
    access.clear();
    directory.value = seed();
    recommended.value = "default";
    version++;
  }
  function grantsFor(user: string): PreviewAccess {
    if (access.has(user)) return access.get(user)!;
    if (initialUsers.some((u) => u.id === user))
      return {
        revision: 0,
        groups: ["default", "development", "aggregate", "light"],
        channels: user === "guide" ? ["gateway"] : []
      };
    if (groupUsers.some((u) => u.id === user))
      return { revision: 0, groups: [], channels: [] };
    return { revision: 0, channels: seededChannels };
  }
  function assignedGroups(user: string) {
    const ids = grantsFor(user).groups;
    return directory.value
      .filter((g) => g.enabled && (!ids || ids.includes(g.id)))
      .map((g) => ({ ...g, recommended: g.id === recommended.value }))
      .sort((a, b) => Number(b.recommended) - Number(a.recommended));
  }
  function saveGroups(
    user: string,
    revision: number,
    ids: string[],
    direct = grantsFor(user).channels,
    expected = version
  ) {
    const prior = grantsFor(user);
    if (revision !== prior.revision || expected !== version)
      throw new SupplyFailure("revision_conflict");
    if (
      !prior.groups ||
      new Set(ids).size !== ids.length ||
      ids.length > 32 ||
      ids.some(
        (id) =>
          !directory.value.some(
            (g) => g.id === id && (g.enabled || prior.groups?.includes(id))
          )
      ) ||
      direct.some((id) => !prior.channels.includes(id))
    )
      throw new SupplyFailure("channel_denied");
    access.set(user, {
      revision: revision + 1,
      groups: [...ids],
      channels: [...new Set(direct)]
    });
    version++;
  }
  function permits(
    a: PreviewAccess,
    maker: string,
    channel: string,
    groups = directory.value
  ) {
    return (
      a.channels.includes(channel) ||
      groups.some(
        (g) => g.enabled && a.groups?.includes(g.id) && g.assignments[maker] === channel
      )
    );
  }
  function grantList(a: PreviewAccess) {
    const grouped = directory.value
      .filter((g) => g.enabled && a.groups?.includes(g.id))
      .flatMap((g) => Object.values(g.assignments));
    return {
      revision: a.revision,
      channels: [...new Set([...a.channels, ...grouped])]
    };
  }
  function legacyGrant(target: string, body?: Record<string, unknown>) {
    const prior = grantsFor(target);
    if (body) {
      if (body.revision !== prior.revision)
        throw new SupplyFailure("revision_conflict");
      // The old grant form is only exercised by channel-only compatibility fixtures.
      if (prior.groups) throw new SupplyFailure("channel_denied");
      access.set(target, {
        revision: prior.revision + 1,
        channels: [...(body.channels as string[])]
      });
      version++;
    }
    return grantList(grantsFor(target));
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
  // This fixture has access to the coding-only Anthropic entry, but not the other subscription.
  function visibleTo(user: string, m: Listing) {
    return m.listed && (user !== "guide" || m.id !== "claude-haiku-4.5");
  }

  function reviewGroup(draft: GroupDraft) {
    const groups = directory.value;
    const prior = groups.find((g) => g.id === draft.id);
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
      assignments: { ...draft.assignments },
      revision: draft.revision + 1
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
    const before = prior?.enabled ? prior.assignments : {},
      after = next.enabled ? next.assignments : {};
    const changes = [
      ...new Set([...Object.keys(before), ...Object.keys(after)])
    ].flatMap((maker) => {
      const from = Object.hasOwn(before, maker) ? before[maker] : undefined;
      const to = Object.hasOwn(after, maker) ? after[maker] : undefined;
      return from === to ? [] : [{ maker, from, to }];
    });
    const impact = {
      bound: 0,
      lost: 0,
      kept: 0,
      gained: 0,
      blockedKeys: 0,
      restoredKeys: 0
    };
    for (const user of groupUsers) {
      const grant = grantsFor(user.id);
      if (!grant.groups?.includes(next.id)) continue;
      impact.bound++;
      const lost = changes.filter(
        (c) => c.from && !permits(grant, c.maker, c.from, updated)
      );
      const gained = changes.filter(
        (c) => c.to && !permits(grant, c.maker, c.to, groups)
      );
      if (lost.length) impact.lost++;
      else if (changes.some((c) => c.from)) impact.kept++;
      if (gained.length) impact.gained++;
      for (const k of personal.get(user.id) ?? []) {
        if (lost.some((c) => k.assignments[c.maker] === c.from)) impact.blockedKeys++;
        if (gained.some((c) => k.assignments[c.maker] === c.to)) impact.restoredKeys++;
      }
    }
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
    addMember,
    grantsFor,
    assignedGroups,
    saveGroups,
    permits,
    choicesFor,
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
