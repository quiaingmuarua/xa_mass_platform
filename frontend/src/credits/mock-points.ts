import { can } from "@/access-policy";
import type { PointsTransport, receiptSchema } from "./points";
import type { z } from "zod";

import type { MockCreditSource } from "./mock-source";
import { CreditSubmissionUnknown } from "./model";

// Console and Batch Checks share this single demo account. Integer units are micro-积分.
export function mockPoints(accounts: MockCreditSource): PointsTransport {
  const receipts = new Map<string, z.infer<typeof receiptSchema>>();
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
    const value = BigInt((await accounts.account(caller, id)).balance);
    if (!path)
      return {
        currency: "POINTS",
        availablePoints: money(value),
        settledPoints: money(value),
        pendingPoints: "0",
        reservedPoints: "0",
        reconciling: false
      };
    if (input) {
      const prev = receipts.get(input.requestId);
      if (prev) {
        if (
          prev.userId !== id ||
          prev.actor !== caller.userId ||
          prev.amountPoints !== input.amountPoints ||
          prev.kind !== input.kind ||
          prev.reason !== input.reason ||
          prev.reference !== input.reference
        )
          throw new Error("HTTP 409");
        return prev;
      }
      const [whole, decimal = ""] = input.amountPoints.replace("-", "").split(".");
      const delta =
        Number(whole + decimal.padEnd(6, "0")) *
        (input.amountPoints.startsWith("-") ? -1 : 1);
      let lost = false;
      try {
        await accounts.adjust(caller, id, {
          requestId: input.requestId,
          reason: input.reason,
          delta
        });
      } catch (failure) {
        lost = failure instanceof CreditSubmissionUnknown;
        if (
          !lost &&
          !(failure instanceof Error && "status" in failure && failure.status === 409)
        )
          throw failure;
      }
      const decision = await accounts.adjustment(caller, id, input.requestId);
      if (decision.status === "not_observed") throw new Error("HTTP 409");
      const applied = decision.status === "applied";
      const next = applied ? BigInt(decision.transaction.balanceAfter) : value;
      const row = {
        ...input,
        userId: id,
        actor: caller.userId,
        beforePoints: money(value),
        afterPoints: money(applied ? next : value),
        createdAt: Date.now(),
        applied
      };
      receipts.set(input.requestId, row);
      if (lost) throw new CreditSubmissionUnknown();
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
