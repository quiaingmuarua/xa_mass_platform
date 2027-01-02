import {
  mappings,
  modelIds,
  textDimensions,
  type ModelScope
} from "../shared/protocols";
import { parseModels } from "../shared/observations";
import { accountScope, type Management } from "../supply/managed";
import type { Directory } from "../supply/definitions";
import { coordinate, needsReview, type Inventory } from "./inventory";

// Only suggest pairs confirmed across this account's observed Workers.
// Decode each dimension once per sample, even for a large model mapping.
function observedScope(
  workers: Inventory["instances"][number]["workers"],
  models: string[]
) {
  const scope: ModelScope = {};
  if (!workers.length) return scope;
  for (const { protocol, property } of textDimensions) {
    let common = models;
    for (const w of workers) {
      const supported = new Set(parseModels(w.workerProperties[property]));
      common = common.filter((m) => supported.has(m));
      if (!common.length) break;
    }
    if (common.length) scope[protocol] = common;
  }
  return scope;
}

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
    modelsByProtocol: ModelScope;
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
    const template = directory.apiProviders[id];
    const adopted =
      installed && managed?.available && managed.apiProviders[installed.apiProvider];
    // A single-route Host may predate per-protocol declarations. Never
    // inherit a newer composite template from just its list of model IDs.
    const modelsByProtocol: ModelScope =
      adopted && installed
        ? accountScope(adopted, installed)
        : (declaration?.modelsByProtocol ??
          (template && !template.protocols
            ? { [template.protocol ?? "anthropic_messages"]: models }
            : observedScope(p.workers, models)));
    const mapping = new Set(
      mappings(template, modelsByProtocol).map((pair) => pair.id)
    );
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
      modelsByProtocol,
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
