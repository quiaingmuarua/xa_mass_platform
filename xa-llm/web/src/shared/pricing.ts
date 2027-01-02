import { z } from "zod";

export const captions = {
  input: "普通输入",
  output: "模型输出",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入"
} as const;
export type Category = keyof typeof captions;

const rate = z.string().regex(/^(0|[1-9]\d{0,11})(\.\d{1,6})?$/);
export const priceSchema = z.object({
  revision: z.number().int().nonnegative(),
  conditional: z.boolean().nullish(),
  currency: z.string().nullish(),
  rates: z
    .object({
      input: rate,
      output: rate,
      cacheRead: rate.nullish(),
      cacheWrite: rate.nullish()
    })
    .nullish()
});
export type Price = z.infer<typeof priceSchema>;
export type Rates = NonNullable<Price["rates"]>;
export const multiplierSchema = z
  .string()
  .regex(/^(?:(?:0|[1-9]\d?)(?:\.\d{1,4})?|100(?:\.0{1,4})?)$/);
export const standardMultiplier = "1.0000";

export function units(s: string, places = 16) {
  const [whole, fraction = ""] = s.split(".");
  return BigInt(whole + fraction.padEnd(places, "0"));
}
function decimal(n: bigint, places: number) {
  const digits = n.toString().padStart(places + 1, "0");
  return trim(digits.slice(0, -places) + "." + digits.slice(-places));
}
export function trim(s: string) {
  return s.includes(".") ? s.replace(/0+$/, "").replace(/\.$/, "") : s;
}
export function freePrice(rates: Rates | null | undefined, multiplier: string) {
  return (
    trim(multiplier) === "0" ||
    (!!rates &&
      [rates.input, rates.output, rates.cacheRead, rates.cacheWrite].every(
        (v) => v != null && trim(v) === "0"
      ))
  );
}
export function multiplierLabel(value: string) {
  return trim(value) === "0" ? "免费" : trim(value) + " ×";
}
export function consumptionRate(rate?: string | null, multiplier?: string | null) {
  if (multiplier == null || !multiplierSchema.safeParse(multiplier).success) return;
  const factor = units(multiplier, 4);
  if (factor === 0n) return "0";
  if (rate != null) return decimal(units(rate, 6) * factor, 10);
}

// Effective unit prices have ten places per million tokens, call amounts have sixteen per point.
export function componentAmount(rate: string | undefined, count?: number | null) {
  if (count == null) return;
  if (count === 0) return "0";
  if (rate != null) return decimal(units(rate, 10) * BigInt(count), 16);
}
export function availablePoints(balance: string, spent: string) {
  const remaining = units(balance) - units(spent);
  return remaining > 0n ? decimal(remaining, 16) : "0";
}
export function sumPoints(amounts: string[]) {
  return decimal(
    amounts.reduce((total, value) => total + units(value, 16), 0n),
    16
  );
}
export function points(value?: string | null, full = false) {
  if (value == null) return "—";
  if (full) return value + " 积分";
  const amount = units(value, 16);
  if (amount > 0n && amount < 100000000000000n) return trim(value) + " 积分";
  const cents = (amount + 50000000000000n) / 100000000000000n;
  return (
    (cents / 100n).toLocaleString("en-US") +
    "." +
    String(cents % 100n).padStart(2, "0") +
    " 积分"
  );
}
export function priceSummary(rates: Rates | undefined | null, multiplier: string) {
  if (freePrice(rates, multiplier)) return "当前用户组免费使用";
  if (!rates) return "当前模型缺少标准参考价格";
  return (
    "输入 " +
    points(consumptionRate(rates.input, multiplier), true) +
    " · 输出 " +
    points(consumptionRate(rates.output, multiplier), true) +
    " / 1M Tokens"
  );
}
