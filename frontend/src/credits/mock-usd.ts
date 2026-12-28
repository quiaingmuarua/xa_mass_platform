import { can } from "@/access-policy";
import type { UsdTransport, receiptSchema } from "./usd";
import type { z } from "zod";

export function mockUsd(): UsdTransport {
  const receipts = new Map<string, z.infer<typeof receiptSchema>>();
  const balances = new Map<string, bigint>();
  const money = (value: bigint) =>
    (value / 1000000n).toString() +
    "." +
    (value % 1000000n).toString().padStart(6, "0");
  return async (caller, id, path, input) => {
    if (
      !can(caller, "credits.view") ||
      ((id !== caller.userId || input) && !can(caller, "credits.manage"))
    )
      throw new Error("HTTP 403");
    const value = balances.get(id) ?? 0n;
    if (!path)
      return {
        currency: "USD",
        availableUsd: money(value),
        settledUsd: money(value),
        pendingUsd: "0",
        reservedUsd: "0",
        reconciling: false
      };
    if (input) {
      const prev = receipts.get(input.requestId);
      if (prev) {
        if (
          prev.userId !== id ||
          prev.actor !== caller.userId ||
          prev.amountUsd !== input.amountUsd ||
          prev.kind !== input.kind ||
          prev.reason !== input.reason ||
          prev.reference !== input.reference
        )
          throw new Error("HTTP 409");
        return prev;
      }
      const [whole, decimal = ""] = input.amountUsd.replace("-", "").split(".");
      const next =
        value +
        BigInt(whole + decimal.padEnd(6, "0")) *
          (input.amountUsd.startsWith("-") ? -1n : 1n);
      const applied = next >= 0n;
      if (applied) balances.set(id, next);
      const row = {
        ...input,
        userId: id,
        actor: caller.userId,
        beforeUsd: money(value),
        afterUsd: money(applied ? next : value),
        createdAt: Date.now(),
        applied
      };
      receipts.set(input.requestId, row);
      return row;
    }
    if (path.startsWith("/adjustments/")) {
      const row = receipts.get(path.slice(13));
      if (row?.userId !== id) throw new Error("HTTP 404");
      return row;
    }
    const cursor = new URLSearchParams(path.split("?")[1]).get("cursor");
    const list = [...receipts.values()].reverse().filter((r) => r.userId === id);
    const offset = cursor ? list.findIndex((r) => r.requestId === cursor) + 1 : 0;
    const rows = list.slice(offset, offset + 20);
    return {
      rows,
      nextCursor: offset + rows.length < list.length ? rows.at(-1)?.requestId : null
    };
  };
}
