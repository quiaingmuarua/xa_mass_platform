import type { Call } from "../usage/usage";

export function validCount(value: number | null): value is number {
  return value != null && value >= 0 && Number.isSafeInteger(value);
}

// Messages counts uncached input, writes and reads separately. Missing fields
// are unknown, so both sides of the fraction must use the same complete rows.
export function cacheInput({ tokens }: Pick<Call, "tokens">) {
  const { input, cacheRead, cacheCreation } = tokens;
  if (!validCount(input) || !validCount(cacheRead) || !validCount(cacheCreation))
    return;
  const total = input + cacheRead + cacheCreation;
  if (!Number.isSafeInteger(total)) return;
  return { total, read: cacheRead, ratio: total ? cacheRead / total : null };
}
