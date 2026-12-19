import { validId, validMapping } from "./summary";
import type { Directory } from "./definitions";
import type { Management } from "./managed";
import type { Model } from "../shared/observations";

export type Start = { channel?: string; definition?: string; model?: string };
export const presets = [
  {
    id: "opencode-go",
    name: "OpenCode Go",
    description: "编码订阅",
    usage: "subscription",
    auth: "bearer",
    endpoint: "https://opencode.ai/inference/go/anthropic/v1/messages",
    docs: "https://opencode.ai/docs/console/go/",
    coding: true
  },
  {
    id: "deepseek-direct",
    name: "DeepSeek Official",
    description: "官方 API",
    usage: "pay-as-you-go",
    auth: "bearer",
    endpoint: "https://api.deepseek.com/anthropic/v1/messages",
    docs: "https://api-docs.deepseek.com/guides/anthropic_api",
    coding: false
  },
  {
    id: "anthropic-direct",
    name: "Anthropic Official",
    description: "官方 API",
    usage: "pay-as-you-go",
    auth: "x-api-key",
    endpoint: "https://api.anthropic.com/v1/messages",
    docs: "https://platform.claude.com/docs/en/api/overview",
    coding: false
  }
] as const;
export type Preset = (typeof presets)[number];
export function suggestId(channel: string, providers: Management["providers"]) {
  for (let i = 1; ; i++) {
    const suffix = "-" + String(i).padStart(2, "0");
    const id = channel.slice(0, 64 - suffix.length) + suffix;
    if (!Object.hasOwn(providers, id)) return id;
  }
}
export function label(name: string | undefined, id: string) {
  return !name || name === id ? id : name + " · " + id;
}
export type Pair = {
  actual: string;
  upstream: string;
  maker: string;
  makerName: string;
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
        displayName: registered?.displayName ?? undefined
      });
  }
  return { makers, models, mapping, unpublished, problems: [...problems] };
}
