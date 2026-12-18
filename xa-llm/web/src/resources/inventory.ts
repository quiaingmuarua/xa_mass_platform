import {
  providerSupply,
  type Observation,
  type ProviderView,
  type Model
} from "../shared/observations";
import type { Channel, Declarations, Instance } from "../preview/data";

export interface Group {
  id: string;
  host: string;
  instances: ProviderView[];
  models: Set<string>;
  channels: Set<string>;
  samples: number;
  sources: Set<string>;
  declaration?: Channel;
}
export interface Supply {
  id: string;
  catalog?: Model;
  instances: ProviderView[];
  channels: Set<string>;
  samples: number;
}
export const coordinate = (host: string, id: string) => JSON.stringify([host, id]);
export function inventory(data: Observation, demo?: Declarations) {
  const observed = providerSupply(data);
  const channels = new Map<string, Group>(),
    hosts = new Map<string, Group>(),
    models = new Map<string, Supply>();
  const declarations = new Map<string, Instance>();
  function group(host: string, id?: string) {
    const index = id ? channels : hosts,
      key = id ? coordinate(host, id) : host;
    if (!index.has(key))
      index.set(key, {
        host,
        id: id ?? host,
        instances: [],
        models: new Set(),
        channels: new Set(),
        samples: 0,
        sources: new Set()
      });
    return index.get(key)!;
  }
  function supply(id: string) {
    if (!models.has(id))
      models.set(id, { id, instances: [], channels: new Set(), samples: 0 });
    return models.get(id)!;
  }
  for (const m of data.config?.models ?? []) supply(m.modelId).catalog = m;
  if (demo) {
    for (const c of demo.channels) {
      group(c.host, c.id).declaration = c;
      group(c.host).channels.add(c.id);
    }
    const seen = new Set(observed.providers.map((p) => p.key));
    for (const p of demo.instances) {
      const key = coordinate(p.host, p.id);
      declarations.set(key, p);
      if (!seen.has(key))
        observed.providers.push({
          key,
          host: p.host,
          id: p.id,
          apiProvider: p.channel || undefined,
          usageType: p.usage || undefined,
          routeConflict: false,
          models: new Set(p.models),
          channels: 0,
          workers: [],
          source: "未知",
          connected: undefined,
          paused: undefined,
          recovering: undefined,
          inconsistent: false,
          conflict: false
        });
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
      g.sources.add(p.source);
      p.models.forEach((m) => g.models.add(m));
    }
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
    declarations,
    observed: !!data.sample
  };
}
export type Inventory = ReturnType<typeof inventory>;
export function sourceLabel(g: Group) {
  return g.sources.size > 1 ? "来源冲突" : ([...g.sources][0] ?? "未观测");
}
