import type { Model } from "../shared/observations";
import type { Directory } from "./definitions";
import type { Pair } from "./onboarding";

// Local suggestions only. No catalog enrollment, grants or execution routes.
export const makers = {
  Google: { name: "Google", aliases: ["Gemini"] },
  OpenAI: { name: "OpenAI", aliases: ["GPT"] },
  Qwen: { name: "Alibaba · Qwen", aliases: ["阿里", "通义千问"] },
  MiniMax: { name: "MiniMax", aliases: [] },
  xAI: { name: "xAI", aliases: ["Grok"] },
  Mistral: { name: "Mistral AI", aliases: [] },
  DeepSeek: { name: "DeepSeek", aliases: ["深度求索"] },
  Anthropic: { name: "Anthropic", aliases: ["Claude"] },
  Zhipu: { name: "Zhipu", aliases: ["智谱", "智谱 AI", "GLM"] },
  Moonshot: { name: "Moonshot", aliases: ["月之暗面", "Kimi"] }
};
export type ReferenceModel = {
  id: string;
  name: string;
  maker: keyof typeof makers;
  upstream: string;
};
function model(
  maker: ReferenceModel["maker"],
  id: string,
  name: string,
  upstream = id
): ReferenceModel {
  return { maker, id, name, upstream };
}
export const presets = [
  {
    id: "opencode-go",
    reviewedAt: "2026-12-19",
    models: [
      model("Zhipu", "glm-5.3", "GLM 5.3"),
      model("Moonshot", "kimi-k3.1-pro", "Kimi K3.1 Pro")
    ],
    name: "OpenCode Go",
    description: "编码订阅",
    usage: "subscription",
    auth: "bearer",
    endpoint: "https://opencode.ai/inference/go/anthropic/v1/messages",
    docs: "https://opencode.ai/docs/console/harnesses/claude-code/",
    coding: true
  },
  {
    id: "deepseek-direct",
    reviewedAt: "2026-12-19",
    models: [
      model("DeepSeek", "deepseek-flash", "DeepSeek Flash"),
      model("DeepSeek", "deepseek-pro", "DeepSeek Pro", "deepseek-v4-pro")
    ],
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
    reviewedAt: "2026-12-19",
    models: [
      model("Anthropic", "claude-sonnet-5-5", "Claude Sonnet 5.5"),
      model("Anthropic", "claude-haiku-5-5", "Claude Haiku 5.5"),
      model("Anthropic", "claude-opus-5-5", "Claude Opus 5.5")
    ],
    name: "Anthropic Official",
    description: "官方 API",
    usage: "pay-as-you-go",
    auth: "x-api-key",
    endpoint: "https://api.anthropic.com/v1/messages",
    docs: "https://platform.claude.com/docs/en/models/overview",
    coding: false
  }
] as const;
export type Preset = (typeof presets)[number];

export function templatePairs(
  service: Preset,
  directory: Directory,
  catalog: Model[]
): SuggestedPair[] {
  return service.models.map((model) => {
    const row = resolveReference(
      model,
      directory.actualModels,
      catalog,
      service.coding
    );
    return { ...row, actual: row.conflict ? "" : row.actual };
  });
}

export function keywords(m: ReferenceModel) {
  return [m.id, m.name, m.upstream, m.maker, ...makers[m.maker].aliases];
}
export type SuggestedPair = Pair & { reference?: string; standard?: string };
export function resolveReference(
  m: ReferenceModel,
  models: Directory["actualModels"],
  catalog: Model[],
  coding: boolean
) {
  const known = new Set([...Object.keys(models), ...catalog.map((x) => x.modelId)]);
  const suggested = coding ? m.id + "-coding" : m.id;
  const related = [...new Set([m.id, m.id + "-coding", m.upstream])].filter((id) =>
    known.has(id)
  );
  const local = catalog.find((x) => x.modelId === suggested);
  const stored = Object.hasOwn(models, suggested)
    ? models[suggested].modelProvider
    : undefined;
  const maker = stored ?? local?.modelProvider;
  let conflict = "";
  if (catalog.some((x) => x.aliases?.includes(suggested)))
    conflict = "这是客户端别名，请指定实际模型";
  else if (maker && maker !== m.maker)
    conflict = "已有厂商为 " + maker + "，请核对归属或使用另一 ID";
  else if (related.length > 1 || (related.length && !known.has(suggested)))
    conflict = "请确认本地身份 · " + related.join(" / ");
  else if (local && local.codingOnly !== coding)
    conflict = "本地模型用途不同，请选择独立 ID";
  // A published ID with no owner can be claimed in the reviewed registration.
  return {
    related,
    actual: suggested,
    maker: m.maker,
    upstream: m.upstream,
    makerName: makers[m.maker].name,
    reference: m.id,
    displayName: m.name,
    conflict
  };
}
