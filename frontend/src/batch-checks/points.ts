import { z } from "zod";

const rate = /^(0|[1-9][0-9]{0,9})(\.[0-9]{1,6})?$/;
export function micros(value: string) {
  if (!rate.test(value)) return NaN;
  const [whole, part = ""] = value.split(".");
  const n = Number(whole + part.padEnd(6, "0"));
  return Number.isSafeInteger(n) ? n : NaN;
}
export const pricePoints = z
  .string()
  .refine((value) => value === "" || micros(value) > 0);
export function points(units: number) {
  if (!Number.isSafeInteger(units) || units < 0) throw new Error("金额超出范围");
  const digits = String(units).padStart(7, "0");
  const fraction = digits.slice(-6).replace(/0+$/, "");
  return digits.slice(0, -6) + (fraction ? "." + fraction : "");
}
