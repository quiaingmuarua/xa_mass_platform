import { modelIds } from "../supply/summary";
import type { Directory } from "../supply/definitions";
import type { Management } from "../supply/managed";
import { coordinate, needsReview, type Inventory } from "./inventory";

// A channel listed in the catalog may have no accounts. A Worker reports
// Host-local names, which are not enough to link a remote account to a channel.
export function serviceInventory(
  inv: Inventory,
  directory: Directory,
  strict: boolean,
  managed?: Management
) {
  type Account = {
    host: string;
    id: string;
    models: string[];
    count?: number;
    samples: number;
    conflict: boolean;
    local?: string;
    installed?: Management["providers"][string];
    canShare: boolean;
  };
  const index = new Map<string, Account[]>(
    Object.keys(directory.apiProviders).map((id) => [id, []])
  );
  for (const p of inv.instances) {
    const declaration = inv.declarations.get(p.key);
    const local = declaration?.apiProvider ?? p.apiProvider;
    const ref =
      local && inv.channels.get(coordinate(p.host, local))?.declaration?.definitionId;
    const seen = new Set<string>();
    let samples = 0;
    if (strict) {
      for (const worker of p.workers) {
        const id = worker.workerProperties["llm.qualifiedApiProvider"];
        if (typeof id === "string" && id) {
          seen.add(id);
          samples++;
        }
      }
    }
    const conflict =
      needsReview(inv, p) ||
      seen.size > 1 ||
      (!!ref && seen.size > 0 && !seen.has(ref));
    const candidate = ref || seen.values().next().value;
    const id =
      !conflict && candidate && Object.hasOwn(directory.apiProviders, candidate)
        ? candidate
        : "";
    const rows = index.get(id) ?? [];
    const installed =
      managed?.available &&
      managed.hostKey === p.host &&
      Object.hasOwn(managed.providers, p.id)
        ? managed.providers[p.id]
        : undefined;
    const models = declaration?.models ?? [...p.models];
    const mapping = new Set(modelIds(directory.apiProviders[id]));
    // Never suggest an authorization from an ambiguous observation or an
    // obsolete model mapping. The live group editor reviews the proposed scope.
    const canShare =
      !!mapping.size &&
      models.length > 0 &&
      models.every((model) => mapping.has(model)) &&
      (installed
        ? installed.state === "enabled"
        : samples > 0 && samples === p.workers.length);
    rows.push({
      host: p.host,
      id: p.id,
      local: ref && !conflict ? local : undefined,
      models,
      installed,
      canShare,
      count: declaration?.maxParallel,
      samples: id ? samples : 0,
      conflict
    });
    index.set(id, rows);
  }
  return [...index].map(([id, rows]) => {
    const def = directory.apiProviders[id];
    const budget =
      rows.length && rows.every((r) => r.local && r.count != null)
        ? rows.reduce((sum, r) => sum + r.count!, 0)
        : undefined;
    return {
      id,
      rows,
      name: def?.displayName ?? "尚未核对归属",
      models: rows.length ? [...new Set(rows.flatMap((r) => r.models))] : modelIds(def),
      budget,
      enabled: rows.filter((r) => r.installed?.state === "enabled").length,
      managed: rows.filter((r) => r.installed).length,
      hosts: new Set(rows.map((p) => p.host)).size
    };
  });
}
