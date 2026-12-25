import type { Reference, PriceOffer } from "./catalog";

import { trim } from "../shared/pricing";
export type Rates = PriceOffer["rates"];
export const official: Record<string, string> = {
  anthropic: "https://platform.claude.com/docs/en/about-claude/pricing",
  deepseek: "https://api-docs.deepseek.com/quick_start/pricing/",
  openai: "https://openai.com/api/pricing/",
  google: "https://ai.google.dev/gemini-api/docs/pricing"
};
export function priceMatch(
  db: Reference | undefined,
  maker: string | null | undefined,
  id: string
) {
  if (!db || !maker) return;
  const key = maker.toLowerCase() + ":" + id;
  const base = id.endsWith("-coding") ? key.slice(0, -7) : key;
  const lookup = db.actual.has(key) ? key : base;
  const exact = db.actual.has(lookup);
  const model = exact ? db.actual.get(lookup) : db.officialNames.get(key);
  const rates = suggested(model?.prices ?? []);
  const conflict =
    model === null || (!rates && (model?.prices?.length || db.officialNames.has(key)));
  const status = rates
    ? exact
      ? "exact"
      : "official"
    : conflict
      ? "ambiguous"
      : "missing";
  return { model: model ?? undefined, status, rates };
}
export function referenceModel(
  db: Reference | undefined,
  maker: string | null | undefined,
  id: string
) {
  return priceMatch(db, maker, id)?.model;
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
        .map((n) => (n == null ? "—" : "$" + trim(n)))
        .join(" / ")
    : "暂无参考价";
}
export function suggested(offers: PriceOffer[]) {
  const first = offers[0]?.rates;
  return first && offers.every((o) => label(o.rates) === label(first))
    ? first
    : undefined;
}
