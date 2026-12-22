import { shallowRef } from "vue";
import type { Directory } from "../supply/definitions";
import {
  makers,
  presets,
  resolveReference,
  type Preset,
  type SuggestedPair
} from "../supply/references";
import { validId, validModel } from "../supply/summary";
import type { Model } from "../shared/observations";

const labs: Record<string, keyof typeof makers> = {
  anthropic: "Anthropic",
  openai: "OpenAI",
  google: "Google",
  deepseek: "DeepSeek",
  moonshotai: "Moonshot",
  zhipuai: "Zhipu",
  alibaba: "Qwen",
  minimax: "MiniMax",
  xai: "xAI",
  mistral: "Mistral"
};
export type Facts = {
  name: string;
  family?: string;
  released?: string;
  updated?: string;
  context?: number;
  output?: number;
  tools?: boolean;
  images?: boolean;
  reasoning?: boolean;
};
type SourceEntry = { name: string; canonical?: string };
type Snapshot = {
  date: string;
  format: number;
  labs: string[];
  models: Record<string, Facts>;
  providers: Record<string, Record<string, SourceEntry>>;
};
export type Standard = Facts & {
  canonical: string;
  lab: string;
  maker: string;
  makerName: string;
  id: string;
  search: string;
};
export type Outlet = { upstream: string; name: string; model?: Standard };
export function indexSnapshot(data: Snapshot) {
  if (data.format !== 1) throw new Error("Unsupported reference version");
  const models = new Map<string, Standard>();
  const byMaker = new Map<string, Standard[]>();
  for (const [canonical, facts] of Object.entries(data.models)) {
    const pos = canonical.indexOf("/");
    const lab = canonical.slice(0, pos),
      id = canonical.slice(pos + 1);
    const local = Object.hasOwn(labs, lab) ? labs[lab] : undefined;
    const maker = local ?? lab,
      title = local ? makers[local].name : lab;
    const model = {
      ...facts,
      canonical,
      lab,
      id,
      maker,
      makerName: title,
      search: [
        maker,
        title,
        canonical,
        facts.name,
        facts.family,
        ...(local ? makers[local].aliases : [])
      ]
        .join(" ")
        .toLowerCase()
    };
    models.set(canonical, model);
    const group = byMaker.get(maker) ?? [];
    group.push(model);
    byMaker.set(maker, group);
  }
  const providers = new Map<string, Map<string, Outlet>>();
  for (const [provider, entries] of Object.entries(data.providers)) {
    const items = new Map<string, Outlet>();
    for (const [id, item] of Object.entries(entries)) {
      const model = item.canonical ? models.get(item.canonical) : undefined;
      if (item.canonical && !model) throw new Error("Invalid model reference");
      items.set(id, { upstream: id, name: item.name, model });
    }
    providers.set(provider, items);
  }
  const order: string[] = data.labs.map((lab) => labs[lab]);
  for (const list of byMaker.values())
    list.sort(
      (a, b) =>
        (b.released ?? "").localeCompare(a.released ?? "") ||
        a.name.localeCompare(b.name)
    );
  // Only exact canonical names, reviewed local IDs and unique standard IDs can seed a form.
  const hints = new Map<string, { maker: string; name: string } | null>();
  function hint(id: string, maker: string, name: string) {
    if (!hints.has(id)) hints.set(id, { maker, name });
    else if (hints.get(id)?.maker !== maker) hints.set(id, null);
  }
  for (const item of models.values()) {
    hint(item.id, item.maker, item.name);
    hint(item.canonical, item.maker, item.name);
  }
  for (const preset of presets)
    for (const m of preset.models)
      hint(m.id + (preset.coding ? "-coding" : ""), m.maker, m.name);
  return { models, byMaker, providers, order, hints, date: data.date };
}
export type Reference = ReturnType<typeof indexSnapshot>;
const snapshot = shallowRef<Reference>();
const failed = shallowRef(false);
let loading: Promise<void> | undefined;
export function useReference() {
  if (!loading)
    loading = import("./models.catalog?raw")
      .then(({ default: source }) => {
        snapshot.value = indexSnapshot(JSON.parse(source));
      })
      .catch(() => {
        failed.value = true;
      });
  return { snapshot, failed };
}
export function providerFor(preset: Preset) {
  return preset.id === "opencode-go"
    ? "opencode-go"
    : preset.id === "anthropic-direct"
      ? "anthropic"
      : "deepseek";
}

export function localIndex(directory: Directory, catalog: Model[]) {
  const published = new Map(catalog.map((m) => [m.modelId, m]));
  const aliases = new Set(catalog.flatMap((m) => m.aliases ?? []));
  const local = new Set([...Object.keys(directory.actualModels), ...published.keys()]);
  function identities(m: Standard) {
    return [
      ...new Set([m.id, m.id + "-coding", m.canonical, m.canonical + "-coding"])
    ].filter((k) => local.has(k));
  }
  function prepare(m: Standard, upstream: string, coding: boolean, preferred?: string) {
    const related = identities(m);
    const actual = preferred ?? m.id + (coding ? "-coding" : "");
    const target = published.get(actual);
    const owner = directory.actualModels[actual]?.modelProvider;
    let issue = "";
    if (
      !validModel(actual) ||
      !validModel(upstream) ||
      !validId(m.maker) ||
      Object.hasOwn(Object.prototype, actual)
    )
      issue = "名称格式不兼容";
    else if (aliases.has(actual)) issue = "已用作客户端别名";
    else if (
      (owner && owner !== m.maker) ||
      (target?.modelProvider && target.modelProvider !== m.maker)
    )
      issue = "厂商归属不同";
    else if (target && target.codingOnly !== coding) issue = "模型用途不同";
    else if (
      !preferred &&
      related.some(
        (id) =>
          id !== actual &&
          (!published.has(id) || published.get(id)?.codingOnly === coding)
      )
    )
      issue = "请核对本地型号";
    const row: SuggestedPair = {
      actual: issue ? "" : actual,
      upstream,
      maker: m.maker,
      makerName: m.makerName,
      displayName: m.name
    };
    return { row, issue, related };
  }
  return { published, aliases, local, identities, prepare };
}

// An adopted mapping must survive a reference update, including custom local IDs.
export function magpieResolver(
  ref: Reference | undefined,
  directory: Directory,
  catalog: Model[],
  endpoint: string
) {
  const byExit = new Map<string, Set<string>>();
  for (const route of Object.values(directory.apiProviders)) {
    if (
      route.addressMode !== "fixed" ||
      route.endpoint !== endpoint ||
      route.authentication !== "bearer"
    )
      continue;
    for (const [id, value] of Object.entries(route.modelMapping)) {
      const ids = byExit.get(value) ?? new Set<string>();
      ids.add(id);
      byExit.set(value, ids);
    }
  }
  const local = localIndex(directory, catalog);
  return (provider: string, upstream: string, displayName: string): SuggestedPair => {
    const existing = byExit.get(upstream);
    const part = upstream.slice(provider.length + 1);
    if (existing?.size === 1) {
      const actual = [...existing][0],
        known = directory.actualModels[actual];
      const maker =
        known?.modelProvider ?? local.published.get(actual)?.modelProvider ?? "";
      return {
        actual,
        maker,
        makerName: directory.modelProviders[maker]?.displayName ?? maker,
        upstream,
        displayName: known?.displayName ?? displayName
      };
    }
    const item =
      provider === "copilot"
        ? ref?.providers.get("github-copilot")?.get(part)
        : provider === "google" && part.startsWith("models/")
          ? ref?.providers.get("google")?.get(part.slice(7))
          : undefined;
    if (item?.model && !existing) {
      const { row } = local.prepare(item.model, upstream, false);
      return row;
    }
    // Unknown providers need an explicit choice even when the suffix resembles a deployed model.
    return {
      upstream,
      actual: !existing && !local.local.has(part) && validModel(part) ? part : "",
      maker: "",
      makerName: "",
      displayName
    };
  };
}

// Use the same exact-ID suggestions for the library and a custom API channel.
// A reviewed channel alias can have a different local ID or a coding-only twin.
export function modelChoices(
  db: Reference | undefined,
  directory: Directory,
  catalog: Model[],
  owner: string
) {
  const index = localIndex(directory, catalog);
  type Option = {
    id: string;
    name: string;
    coding: boolean;
    standard?: Standard;
    reason?: string;
    featured: boolean;
  };
  const result = new Map<string, Option>();
  function add(o: Option) {
    if (result.has(o.id)) return;
    const published = index.published.get(o.id);
    const registered = directory.actualModels[o.id]?.modelProvider;
    const declared = registered || published?.modelProvider;
    const reason =
      !validModel(o.id) || Object.hasOwn(Object.prototype, o.id)
        ? "请指定合法 ID"
        : index.aliases.has(o.id)
          ? "与入口别名冲突"
          : declared && declared !== owner
            ? "厂商冲突"
            : registered
              ? "已登记"
              : o.reason;
    result.set(o.id, { ...o, reason, coding: published?.codingOnly ?? o.coding });
  }
  for (const preset of presets)
    for (const m of preset.models) {
      if (m.maker !== owner) continue;
      const hint = resolveReference(m, directory.actualModels, catalog, preset.coding);
      const standard = db?.providers.get(providerFor(preset))?.get(m.upstream)?.model;
      add({
        id: hint.actual,
        name: m.name,
        coding: preset.coding,
        featured: true,
        reason: hint.conflict,
        standard
      });
    }
  for (const m of db?.byMaker.get(owner) ?? []) {
    const ids = index.identities(m);
    if (ids.length) {
      for (const id of ids)
        add({
          id,
          name: m.name,
          coding: index.published.get(id)?.codingOnly ?? false,
          standard: m,
          featured: false
        });
    } else add({ id: m.id, name: m.name, coding: false, standard: m, featured: false });
  }
  for (const m of catalog)
    if (m.modelProvider === owner)
      add({
        id: m.modelId,
        name: directory.actualModels[m.modelId]?.displayName || m.modelId,
        coding: m.codingOnly,
        featured: false
      });
  const rank = (row: Option) =>
    (row.reason ? 8 : 0) +
    (index.published.has(row.id) ? 0 : 2) +
    (row.featured ? 0 : 1);
  return [...result.values()].sort((a, b) => rank(a) - rank(b));
}
