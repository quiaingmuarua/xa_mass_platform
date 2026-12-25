import { coolingSamples } from "../shared/observations";
import type { Directory } from "../supply/definitions";
import type { ApprovalsSnapshot } from "../supply/approvals";
import { capacity, origin } from "../supply/summary";
import {
  channelName,
  coordinate,
  hostDeployment,
  needsReview,
  type Inventory
} from "./inventory";

// One index per snapshot. An unassigned channel mapping does not provide a model.
export function remoteDirectory(
  inv: Inventory,
  directory?: Directory,
  managedHost?: string,
  approvals: ApprovalsSnapshot["approvals"] = []
) {
  // Approval identifies a supplier and a Host, never an instance, capacity or live connection.
  const bindings = new Map<string, typeof approvals>();
  for (const item of approvals) {
    const key = coordinate(item.hostKey, item.providerUserId);
    const list = bindings.get(key) ?? [];
    list.push(item);
    bindings.set(key, list);
  }
  const result = [];
  for (const h of inv.hosts.values()) {
    const deployment = hostDeployment(inv, h.id, managedHost);
    if (deployment === "built-in") continue;
    const declaration = inv.byHost.get(h.id);
    const channels = new Map(
      [...h.channels].map((id) => {
        const definition = inv.channels.get(coordinate(h.id, id))?.declaration
          ?.definitionId;
        const name = channelName(inv, h.id, id, directory);
        return [
          id,
          { id, name, search: [id, definition, name].join(" ").toLowerCase() }
        ];
      })
    );
    const models = new Set<string>();
    const uncertain =
      deployment !== "remote" ||
      h.sources.size > 1 ||
      h.sources.has("来源冲突") ||
      h.sources.has("内置");
    const accounts = h.instances.map((p) => {
      const saved = inv.declarations.get(p.key);
      const id = saved ? saved.apiProvider : p.apiProvider;
      const channel = id ? channels.get(id) : undefined;
      // Use the declaration where available. Conflicting observations belong
      // in the detail comparison, not in the advertised model set.
      const ids = saved?.models ?? [...p.models];
      for (const model of ids) models.add(model);
      const mismatch = uncertain || needsReview(inv, p) || (!!declaration && !saved);
      return {
        cooling: coolingSamples(p),
        id: p.id,
        channel,
        models: ids,
        usage: saved ? (saved.usageType ?? undefined) : p.usageType,
        budget: saved?.maxParallel,
        mismatch,
        search: [
          p.id,
          channel?.search,
          ...ids,
          ...ids.map((m) => directory?.actualModels[m]?.displayName)
        ]
          .join(" ")
          .toLowerCase()
      };
    });
    const mismatch = uncertain || accounts.some((a) => a.mismatch);
    const partial =
      !!declaration &&
      h.instances.some(
        (p) => p.channels < (inv.declarations.get(p.key)?.maxParallel ?? 0)
      );
    const sample = h.instances.find((p) => p.workers.length)?.workers[0];
    const owner =
      sample?.providerOwnerStatus === "registered" ? sample.providerUserId : undefined;
    const rowKey = owner ? coordinate(h.id, owner) : h.id;
    if (owner) bindings.delete(rowKey);
    result.push({
      id: h.id,
      rowKey,
      owner,
      approvalOnly: false,
      accounts,
      channels,
      modelCount: models.size,
      uncertain,
      mismatch,
      budget: declaration ? capacity(declaration) : undefined,
      source: declaration ? origin(declaration) : "仅有观察",
      status: uncertain
        ? "来源待核对"
        : mismatch
          ? "存在差异"
          : !declaration
            ? "仅有观察"
            : !h.samples
              ? "仅有声明"
              : partial
                ? "部分覆盖"
                : "样本相符"
    });
  }
  for (const [rowKey, entries] of bindings) {
    const { hostKey: id, providerUserId: owner } = entries[0];
    const channels = new Map(
      entries.map(({ apiProvider, definitionId }) => {
        const name = directory?.apiProviders[definitionId]?.displayName ?? apiProvider;
        return [
          apiProvider,
          {
            id: apiProvider,
            name,
            search: [apiProvider, definitionId, name].join(" ").toLowerCase()
          }
        ];
      })
    );
    const pending = entries.some((entry) => !entry.review);
    result.push({
      id,
      rowKey,
      owner,
      approvalOnly: true,
      channels,
      accounts: [],
      modelCount: 0,
      budget: undefined,
      uncertain: true,
      mismatch: pending,
      source: "渠道审批",
      status: pending ? "待核准" : "仅有审批"
    });
  }
  return result.sort((a, b) => a.id.localeCompare(b.id, undefined, { numeric: true }));
}

export type RemoteHost = ReturnType<typeof remoteDirectory>[number];
export function filterHosts(
  hosts: RemoteHost[],
  filters: { search: string; channel: string; usage: string; attention: boolean }
) {
  const { channel, usage, attention } = filters;
  const words = filters.search.trim().toLowerCase().split(/\s+/).filter(Boolean);
  return hosts.flatMap((host) => {
    if (attention && !host.mismatch) return [];
    if (channel && !host.channels.has(channel)) return [];
    const key = [host.id, host.owner].join(" ").toLowerCase();
    const remaining = words.filter((q) => !key.includes(q));
    const matches = (text: string) => remaining.every((q) => text.includes(q));
    const matching =
      !attention && !channel && !usage && !remaining.length
        ? host.accounts
        : host.accounts.filter(
            (a) =>
              (!attention || a.mismatch) &&
              (!channel || a.channel?.id === channel) &&
              (!usage || a.usage === usage) &&
              matches(a.search)
          );
    // Keep empty Hosts and unused channels discoverable without manufacturing an account.
    const matchChannels =
      matching.length || usage || attention
        ? []
        : [...host.channels.values()].filter(
            (c) => (!channel || c.id === channel) && matches(c.search)
          );
    if (
      !matching.length &&
      !matchChannels.length &&
      !(
        (host.uncertain || !host.accounts.length) &&
        !remaining.length &&
        !channel &&
        !usage
      )
    )
      return [];
    return [{ host, matching, matchChannels }];
  });
}
