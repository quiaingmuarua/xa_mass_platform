import type { Reference, PriceOffer } from "../reference/catalog";

export const captions = {
  input: "普通输入",
  output: "输出",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入"
} as const;
export type Rates = PriceOffer["rates"];
export const official: Record<string, string> = {
  anthropic: "https://platform.claude.com/docs/en/about-claude/pricing",
  deepseek: "https://api-docs.deepseek.com/quick_start/pricing/",
  openai: "https://openai.com/api/pricing/",
  google: "https://ai.google.dev/gemini-api/docs/pricing"
};
export function referenceModel(
  db: Reference | undefined,
  maker: string | null | undefined,
  id: string
) {
  if (!db || !maker) return;
  const key = maker.toLowerCase() + ":" + id;
  const lookup = !db.actual.has(key) && id.endsWith("-coding") ? key.slice(0, -7) : key;
  return db.actual.get(lookup) ?? undefined;
}
export function suggestions(
  db: Reference | undefined,
  maker: string | null | undefined,
  id: string
) {
  return referenceModel(db, maker, id)?.prices ?? [];
}
export function label(r?: Rates | null) {
  return r
    ? [r.input, r.output, r.cacheRead, r.cacheWrite]
        .map((n) => (n == null ? "—" : "$" + Number(n).toString()))
        .join(" / ")
    : "暂无参考价";
}
export function suggested(offers: PriceOffer[]) {
  const first = offers[0]?.rates;
  return first && offers.every((o) => label(o.rates) === label(first))
    ? first
    : undefined;
}
