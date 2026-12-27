import { validId, validMapping } from "./summary";
import type { Directory } from "./definitions";
import type { Model } from "../shared/observations";

import type { Preset } from "./references";
export type Start = {
  preset?: Preset["id"] | "custom";
  predecessor?: string;
  channel?: string;
  definition?: string;
  model?: string;
  models?: string[];
};
export function suggestId(channel: string, providers: Record<string, unknown>) {
  const used = new Set(Object.keys(providers).map((k) => k.toLowerCase()));
  for (let i = 1; ; i++) {
    const suffix = "-" + String(i).padStart(2, "0");
    const id = channel.slice(0, 64 - suffix.length) + suffix;
    if (!used.has(id.toLowerCase())) return id;
  }
}
export function shortIdentity(id: string) {
  return /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/i.test(
    id
  )
    ? id.slice(0, 8)
    : id;
}
export function label(name: string | undefined, id: string) {
  return !name || name === id ? id : name + " · " + id;
}
export type Pair = {
  actual: string;
  upstream: string;
  maker: string;
  makerName: string;
  displayName?: string;
};
export type Registration = {
  id: string;
  maker: string;
  update: boolean;
  displayName?: string;
};
export function inspect(
  pairs: Pair[],
  directory: Directory,
  catalog: Model[],
  coding: boolean,
  personal: boolean
) {
  const makers = new Map<string, string>(),
    models = new Map<string, Registration>();
  const catalogById = new Map(catalog.map((m) => [m.modelId, m]));
  const aliases = new Set(catalog.flatMap((m) => m.aliases ?? []));
  const mapping = Object.fromEntries(pairs.map((p) => [p.actual, p.upstream]));
  const problems = new Set<string>();
  const unpublished = new Set<string>();
  if (Object.keys(mapping).length !== pairs.length)
    problems.add("同一实际模型只能映射一次");
  if (!validMapping(mapping))
    problems.add("请填写 1–100 组合法的模型名称，不能串联映射");
  for (const p of pairs) {
    const id = p.actual;
    if (!id) continue;
    const model = catalogById.get(id);
    if (aliases.has(id)) problems.add(id + " 是客户端别名，请使用实际模型 ID");
    if (!model) unpublished.add(id);
    else if (coding && !model.codingOnly)
      problems.add(id + " 用于普通请求，请改选独立的仅编码模型 ID");
    const registered = Object.hasOwn(directory.actualModels, id)
      ? directory.actualModels[id]
      : undefined;
    const maker = registered?.modelProvider || p.maker;
    if (
      !registered?.modelProvider &&
      model?.modelProvider &&
      maker &&
      maker !== model.modelProvider
    )
      problems.add(id + " 的目录厂商为 " + model.modelProvider + "，请核对实际模型 ID");
    if (!maker && !personal && registered) continue;
    if (!validId(maker)) {
      problems.add("请为 " + id + " 确认模型厂商 ID");
      continue;
    }
    if (!Object.hasOwn(directory.modelProviders, maker)) {
      const name = p.makerName || maker;
      if (makers.has(maker) && makers.get(maker) !== name)
        problems.add("请统一 " + maker + " 的厂商显示名");
      makers.set(maker, name);
    }
    if (!registered?.modelProvider)
      models.set(id, {
        id,
        maker,
        update: !!registered,
        displayName: registered?.displayName ?? p.displayName
      });
  }
  return { makers, models, mapping, unpublished, problems: [...problems] };
}
