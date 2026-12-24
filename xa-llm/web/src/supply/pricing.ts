import { z } from "zod";
import type { Reference, PriceOffer } from "../reference/catalog";

export const captions = {
  input: "普通输入",
  output: "输出",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入"
} as const;
const decimal = z.string().regex(/^(0|[1-9]\d{0,11})(\.\d{1,6})?$/);
export const rates = z
  .object({
    input: decimal,
    output: decimal,
    cacheRead: decimal.nullish(),
    cacheWrite: decimal.nullish()
  })
  .strict();
export const price = z
  .object({ revision: z.number().int().nonnegative(), rates: rates.nullish() })
  .strict();
export const priceList = z.object({ prices: z.record(z.string(), price) }).strict();
export type Price = z.infer<typeof price>;
export type Rates = z.infer<typeof rates>;
export type Draft = Record<keyof typeof captions, string>;
export function draft(r?: Rates | null): Draft {
  return {
    input: r?.input ?? "",
    output: r?.output ?? "",
    cacheRead: r?.cacheRead ?? "",
    cacheWrite: r?.cacheWrite ?? ""
  };
}
export function parseDraft(d: Draft) {
  return rates.safeParse({
    ...d,
    cacheRead: d.cacheRead || undefined,
    cacheWrite: d.cacheWrite || undefined
  });
}
export const official: Record<string, string> = {
  anthropic: "https://platform.claude.com/docs/en/about-claude/pricing",
  deepseek: "https://api-docs.deepseek.com/quick_start/pricing/",
  openai: "https://openai.com/api/pricing/",
  google: "https://ai.google.dev/gemini-api/docs/pricing"
};
export function suggestions(
  db: Reference | undefined,
  maker: string | null | undefined,
  id: string
): PriceOffer[] {
  if (!db || !maker) return [];
  const key = id.replace(/-coding$/, "");
  const matches = [...db.models.values()].filter(
    (m) =>
      m.maker.toLowerCase() === maker.toLowerCase() &&
      (key === m.id || key === m.canonical)
  );
  return matches.length === 1 ? (matches[0].prices ?? []) : [];
}
export function label(r?: Rates | null) {
  return r
    ? [r.input, r.output, r.cacheRead, r.cacheWrite]
        .map((n) => (n == null ? "—" : "$" + Number(n).toString()))
        .join(" / ")
    : "未配置标准价格";
}
export function suggested(offers: PriceOffer[]) {
  const first = offers[0]?.rates;
  return first && offers.every((o) => label(o.rates) === label(first))
    ? first
    : undefined;
}
