import {
  providerSupply,
  parseModels,
  deliverySource,
  type Observation,
  type ProviderView,
  type Model
} from "../shared/observations";
import { modelIds, textDimensions } from "../shared/protocols";
import type { Declaration, Summary } from "../supply/summary";
import type { Directory } from "../supply/definitions";

export interface Group {
  id: string;
  host: string;
  instances: ProviderView[];
  models: Set<string>;
  channels: Set<string>;
  samples: number;
  sources: Set<string>;
  declaration?: Summary["apiProviders"][string];
  declared: Set<string>;
}
export interface Supply {
  id: string;
  catalog?: Model;
  declared: Set<string>;
  budget: number;
  supported: Group[];
  instances: ProviderView[];
  channels: Set<string>;
  samples: number;
  protocolSamples?: Map<string, number>;
}
export const coordinate = (host: string, id: string) => JSON.stringify([host, id]);
export function inventory(
  data: Observation,
  sources: Declaration[] = [],
  actualModels: string[] = []
) {
  const byHost = new Map(sources.map((s) => [s.hostKey, s]));
  const observed = providerSupply(data, byHost);
  const channels = new Map<string, Group>(),
    hosts = new Map<string, Group>(),
    models = new Map<string, Supply>();
  const declarations = new Map<string, Summary["providers"][string]>();
  const sampleCounts = {
    hosts: new Set(observed.providers.map((p) => p.host)).size,
    instances: observed.providers.length,
    channels: new Set(
      observed.providers
        .filter((p) => p.apiProvider)
        .map((p) => coordinate(p.host, p.apiProvider!))
    ).size
  };
  const differences = new Map<string, string[]>();
  function group(host: string, id?: string) {
    const index = id ? channels : hosts,
      key = id ? coordinate(host, id) : host;
    if (!index.has(key))
      index.set(key, {
        host,
        id: id ?? host,
        instances: [],
        declared: new Set(),
        models: new Set(),
        channels: new Set(),
        samples: 0,
        sources: new Set()
      });
    return index.get(key)!;
  }
  function supply(id: string) {
    if (!models.has(id))
      models.set(id, {
        id,
        declared: new Set(),
        budget: 0,
        protocolSamples: observed.byProtocol.get(id),
        supported: [],
        instances: [],
        channels: new Set(),
        samples: 0
      });
    return models.get(id)!;
  }
  for (const id of actualModels) supply(id);
  for (const m of data.config?.models ?? []) supply(m.modelId).catalog = m;
  const rows = new Map(observed.providers.map((p) => [p.key, p]));
  for (const [host, snapshot] of byHost) {
    const h = group(host);
    for (const [id, c] of Object.entries(snapshot.apiProviders)) {
      const route = group(host, id);
      route.declaration = c;
      h.channels.add(id);
      for (const model of modelIds(c)) supply(model).supported.push(route);
    }
    for (const [id, p] of Object.entries(snapshot.providers)) {
      const key = coordinate(host, id);
      declarations.set(key, p);
      let row = rows.get(key);
      if (!row) {
        row = {
          key,
          host,
          id,
          apiProvider: p.apiProvider ?? undefined,
          usageType: p.usageType ?? undefined,
          models: new Set(),
          workers: [],
          source: "未知",
          channels: 0,
          routeConflict: false,
          inconsistent: false,
          conflict: false
        };
        observed.providers.push(row);
        rows.set(key, row);
      }
      const route = p.apiProvider ? group(host, p.apiProvider) : undefined;
      h.declared.add(key);
      if (route) {
        route.declared.add(key);
        if (row.apiProvider !== route.id) route.instances.push(row);
      }
      for (const id of p.models) {
        const m = supply(id);
        m.declared.add(key);
        m.budget += p.maxParallel;
        if (!row.models.has(id)) m.instances.push(row);
        if (!row.channels) row.models.add(id);
      }
      for (const w of row.workers) {
        const issues: string[] = [];
        const raw = w.workerProperties;
        const models = parseModels(raw["chat.models"]);
        if ((raw["llm.apiProvider"] ?? null) !== (p.apiProvider ?? null))
          issues.push("渠道");
        if ((raw["llm.usageType"] ?? null) !== (p.usageType ?? null))
          issues.push("使用类型");
        if (
          p.models.length !== models.length ||
          !p.models.every((m) => models.includes(m))
        )
          issues.push("模型");
        if (
          p.modelsByProtocol &&
          !p.modelsByProtocol.seedance &&
          textDimensions.some(({ protocol, property }) => {
            const expected = p.modelsByProtocol?.[protocol] ?? [];
            const actual = parseModels(raw[property]);
            return (
              expected.length !== actual.length ||
              expected.some((id) => !actual.includes(id))
            );
          })
        )
          issues.push("协议型号");
        if (!/^[1-9][0-9]*$/.test(String(raw["llm.replica"])))
          issues.push("副本序号未确认");
        else if (Number(raw["llm.replica"]) > p.maxParallel)
          issues.push("副本序号超出声明，核对历史注册");
        if (deliverySource(w) !== (snapshot.deployment === "remote" ? "远程" : "内置"))
          issues.push("执行来源");
        if (issues.length) differences.set(w.workerId, issues);
      }
    }
  }
  for (const p of observed.providers) {
    const host = group(p.host),
      route = p.apiProvider ? group(p.host, p.apiProvider) : undefined;
    if (route) host.channels.add(route.id);
    for (const g of [host, route]) {
      if (!g) continue;
      g.instances.push(p);
      g.samples += p.channels;
      if (p.channels) g.sources.add(p.source);
      if (p.channels) p.models.forEach((m) => g.models.add(m));
    }
    if (!p.channels) continue;
    for (const id of p.models) {
      const m = supply(id);
      m.instances.push(p);
      if (route) m.channels.add(coordinate(p.host, route.id));
    }
  }
  for (const [id, count] of observed.samplesByModel) supply(id).samples = count;
  return {
    models,
    hosts,
    channels,
    instances: observed.providers,
    unassigned: observed.unassigned,
    ownerReviews: observed.ownerReviews,
    unassociated: observed.unassociated,
    declarations,
    byHost,
    sampleCounts,
    differences,
    observed: !!data.sample
  };
}
export type Inventory = ReturnType<typeof inventory>;
export function sourceLabel(g: Group) {
  return g.sources.size > 1 ? "来源冲突" : ([...g.sources][0] ?? "未观测");
}

// A deployment describes the whole Host. It never authorizes changes.
export function hostDeployment(inv: Inventory, key: string, managedHost?: string) {
  if (key === managedHost) return "built-in";
  const declared = inv.byHost.get(key);
  if (declared) return declared.deployment;
  const host = inv.hosts.get(key);
  if (!host) return undefined;
  const source = sourceLabel(host);
  return source === "远程" ? "remote" : source === "内置" ? "built-in" : "unknown";
}

export function needsReview(inv: Inventory, p: ProviderView) {
  return (
    inv.ownerReviews.has(p.key) ||
    p.conflict ||
    p.inconsistent ||
    p.routeConflict ||
    p.source === "来源冲突" ||
    p.workers.some((w) => inv.differences.has(w.workerId))
  );
}

export function channelName(
  inv: Inventory,
  host: string,
  id: string,
  directory?: Directory
) {
  const ref = inv.channels.get(coordinate(host, id))?.declaration?.definitionId;
  return (ref && directory?.apiProviders[ref]?.displayName) || id;
}
