import { inject, onBeforeUnmount, provide, shallowRef, type InjectionKey } from "vue";
import { useWorkspaceApi } from "../shared/api";
import type { Directory } from "../supply/definitions";
import { makers } from "../supply/references";
import type { Pair } from "../supply/onboarding";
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
export type PriceOffer = {
  provider: string;
  upstream: string;
  conditional: boolean;
  rates: { input: string; output: string; cacheRead?: string; cacheWrite?: string };
};
export type Facts = {
  prices?: PriceOffer[];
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
  const actual = new Map<string, Standard | null>();
  const officialNames = new Map<string, Standard | null>();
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
    for (const offer of facts.prices ?? []) {
      if (offer.provider !== lab) throw new Error("Wrong price provider");
      if (!offer.upstream?.trim()) continue;
      const key = maker.toLowerCase() + ":" + offer.upstream;
      const prior = officialNames.get(key);
      officialNames.set(key, prior === undefined || prior === model ? model : null);
    }
    for (const identity of [id, canonical]) {
      const key = maker.toLowerCase() + ":" + identity;
      actual.set(key, actual.has(key) ? null : model);
    }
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
  // Retain only unambiguous exact identities from the snapshot.
  const hints = new Map<string, { maker: string; name: string } | null>();
  function hint(id: string, maker: string, name: string) {
    if (!hints.has(id)) hints.set(id, { maker, name });
    else if (hints.get(id)?.maker !== maker) hints.set(id, null);
  }
  for (const item of models.values()) {
    hint(item.id, item.maker, item.name);
    hint(item.canonical, item.maker, item.name);
    hint(item.id + "-coding", item.maker, item.name);
  }
  return {
    models,
    byMaker,
    providers,
    order,
    hints,
    actual,
    officialNames,
    date: data.date
  };
}
export type Reference = ReturnType<typeof indexSnapshot>;
const referenceKey: InjectionKey<
  () => {
    snapshot: ReturnType<typeof shallowRef<Reference>>;
    failed: ReturnType<typeof shallowRef<boolean>>;
  }
> = Symbol("llm-model-reference");

export function provideReference(base: string) {
  const { supply } = useWorkspaceApi();
  const snapshot = shallowRef<Reference>();
  const failed = shallowRef(false);
  const controller = new AbortController();
  onBeforeUnmount(() => controller.abort());
  let loading: Promise<void> | undefined;
  provide(referenceKey, () => {
    loading ??= supply(base, controller.signal, "/model-reference")
      .then((source) => {
        snapshot.value = indexSnapshot(source as Snapshot);
      })
      .catch(() => {
        failed.value = true;
      });
    return { snapshot, failed };
  });
}

export function useReference() {
  const load = inject(referenceKey);
  if (!load) throw new Error("Missing model reference provider");
  return load();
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
  function prepare(m: Standard, upstream: string, coding: boolean) {
    const related = identities(m);
    const actual = m.id + (coding ? "-coding" : "");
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
      related.some(
        (id) =>
          id !== actual &&
          (!published.has(id) || published.get(id)?.codingOnly === coding)
      )
    )
      issue = "请核对本地型号";
    const row: Pair = {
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
  endpoint: string,
  installed: {
    endpoint: string;
    authentication: string;
    modelMapping: Record<string, string>;
  }[] = []
) {
  const byExit = new Map<string, Set<string>>();
  for (const route of installed.length
    ? installed
    : Object.values(directory.apiProviders)) {
    if (route.endpoint !== endpoint || route.authentication !== "bearer") continue;
    for (const [id, value] of Object.entries(route.modelMapping)) {
      const ids = byExit.get(value) ?? new Set<string>();
      ids.add(id);
      byExit.set(value, ids);
    }
  }
  const local = localIndex(directory, catalog);
  return (provider: string, upstream: string, displayName: string): Pair => {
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

// The library presents the complete catalog for the chosen maker, plus local entries.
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
              : undefined;
    result.set(o.id, { ...o, reason, coding: published?.codingOnly ?? o.coding });
  }
  for (const m of db?.byMaker.get(owner) ?? []) {
    const ids = index.identities(m);
    if (ids.length) {
      for (const id of ids)
        add({
          id,
          name: m.name,
          coding: index.published.get(id)?.codingOnly ?? false,
          standard: m
        });
    } else add({ id: m.id, name: m.name, coding: false, standard: m });
  }
  for (const m of catalog)
    if (m.modelProvider === owner)
      add({
        id: m.modelId,
        name: directory.actualModels[m.modelId]?.displayName || m.modelId,
        coding: m.codingOnly
      });
  return [...result.values()];
}
