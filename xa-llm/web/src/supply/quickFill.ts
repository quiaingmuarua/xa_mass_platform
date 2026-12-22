import { z } from "zod";
import type { Model } from "../shared/observations";
import type { Directory } from "./definitions";
import { messagesAddress } from "./draft";
import { validId, validMapping, validModel } from "./summary";
import type { SuggestedPair } from "./references";

const clean = z
  .string()
  .trim()
  .min(1)
  .max(128)
  .regex(/^[^\p{Cc}]+$/u);
const safeId = (s: string) => !Object.hasOwn(Object.prototype, s);
const model = clean.refine((s) => safeId(s) && validModel(s));
const maker = clean.refine((s) => safeId(s) && validId(s));
const item = z.strictObject({
  id: model,
  name: clean.optional(),
  modelProvider: maker.optional(),
  upstreamModel: model.optional()
});
const payload = z.strictObject({
  modelProvider: maker.optional(),
  models: z
    .array(z.union([model, item]))
    .min(1)
    .max(100)
    .optional(),
  modelMapping: z.record(model, model).optional(),
  name: clean.optional(),
  baseUrl: clean.optional(),
  endpoint: clean.optional(),
  authentication: z.enum(["bearer", "x-api-key"]).optional()
});

export type Fill = {
  name?: string;
  endpoint?: string;
  authentication?: "bearer" | "x-api-key";
  rows: SuggestedPair[];
};

// A paste is never an API body. Only copy the fields that the same form can edit.
export function quickFill(
  raw: string,
  channel: boolean,
  directory: Directory,
  catalog: Model[],
  selectedMaker = ""
): Fill {
  if (raw.length > 65536)
    throw new Error("请分批填入，每批最多 100 个型号、65536 个字符。");
  if (
    /(?:^|["'\s])(?:sk-|xak_|Bearer\s)[^\s"']+|"(?:api[_-]?key[s]?|gatewayKey|secret|token|authorization|password)"\s*:/i.test(
      raw
    )
  )
    throw new Error("请移除凭据。API Key 只在添加账号时填写。");
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    throw new Error("JSON 格式有误，请检查引号、逗号和括号。");
  }
  // Public list metadata describes the distributor. Never infer a local maker
  // or split upstream namespaces from owned_by.
  if (!channel && value && typeof value === "object" && Object.hasOwn(value, "data")) {
    const list = z
      .strictObject({
        object: z.literal("list").optional(),
        data: z
          .array(
            z.strictObject({
              id: model,
              object: z.literal("model").optional(),
              created: z.number().optional(),
              owned_by: clean.optional(),
              display_name: clean.optional()
            })
          )
          .min(1)
          .max(100)
      })
      .safeParse(value);
    if (!list.success)
      throw new Error("请检查模型列表中的 data 和 id，或只粘贴需要的 ID。");
    value = list.data.data.map((m) => ({ id: m.id, name: m.display_name }));
  }
  const result = payload.safeParse(Array.isArray(value) ? { models: value } : value);
  if (!result.success)
    throw new Error("请按示例填写，检查字段、ID 和显示名称。每批最多 100 个型号。");
  const d = result.data;
  if (!!d.models === !!d.modelMapping)
    throw new Error("请提供一份 models 列表或 modelMapping 映射。");
  if (
    !channel &&
    (d.modelMapping || d.name || d.baseUrl || d.endpoint || d.authentication)
  )
    throw new Error(
      "模型库只接收 modelProvider 和 models。请到 API 渠道填写映射和地址。"
    );
  if (d.baseUrl && d.endpoint) throw new Error("baseUrl 与 endpoint 只需填写一个。");
  const address = d.baseUrl ?? d.endpoint;
  const endpoint = address ? messagesAddress(address, !!d.endpoint) : undefined;
  if (address && !endpoint)
    throw new Error("请提供公网 HTTPS baseUrl 或以 /v1/messages 结尾的完整 endpoint。");
  const items =
    d.models ??
    Object.entries(d.modelMapping ?? {}).map(([id, upstreamModel]) => ({
      id,
      upstreamModel
    }));
  if (!items.length || items.length > 100) throw new Error("每批需要 1–100 个型号。");
  const rows = new Map<string, SuggestedPair>();
  const published = new Map(catalog.map((m) => [m.modelId, m.modelProvider]));
  for (const [i, entry] of items.entries()) {
    const m: z.infer<typeof item> = typeof entry === "string" ? { id: entry } : entry;
    if (!channel && m.upstreamModel) throw new Error("请在 API 渠道填写上游名称。");
    const existing = directory.actualModels[m.id]?.modelProvider || published.get(m.id);
    const owner = m.modelProvider ?? d.modelProvider ?? selectedMaker;
    if (owner && existing && owner !== existing)
      throw new Error("第 " + (i + 1) + " 个型号已有其他厂商，请核对归属。");
    const id = owner || existing || "";
    if (channel && !id)
      throw new Error("请为第 " + (i + 1) + " 个型号指定 modelProvider。");
    const row: SuggestedPair = {
      actual: m.id,
      upstream: m.upstreamModel ?? m.id,
      maker: id,
      makerName: directory.modelProviders[id]?.displayName ?? id,
      displayName: m.name ?? directory.actualModels[m.id]?.displayName ?? m.id
    };
    const prior = rows.get(m.id);
    if (
      prior &&
      (prior.maker !== id ||
        prior.displayName !== row.displayName ||
        prior.upstream !== row.upstream)
    )
      throw new Error("同一个实际模型有不同的配置，请保留一份。");
    rows.set(m.id, row);
  }
  if (!channel && new Set([...rows.values()].map((r) => r.maker)).size > 1)
    throw new Error("一次登记一个厂商。请分别填入不同厂商的模型。");
  if (
    channel &&
    !validMapping(
      Object.fromEntries([...rows.values()].map((r) => [r.actual, r.upstream]))
    )
  )
    throw new Error("请检查上游名称，渠道不支持串联映射。");
  return {
    name: d.name,
    endpoint,
    authentication: d.authentication,
    rows: [...rows.values()]
  };
}
