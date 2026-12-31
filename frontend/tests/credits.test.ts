import { afterEach, describe, expect, it, vi } from "vitest";
import { MockUserDirectorySource } from "@/user-directory-source";
import { MockCreditSource } from "@/credits/mock-source";
import { apiPoints } from "@/credits/points";
import {
  transactionSchema,
  MAX_CREDITS,
  normalizeAdjustment,
  type CreditAdjustment
} from "@/credits/model";
import { developmentUsers } from "@/development-users";
import { ADMIN, OPERATOR_A } from "./identity-fixture";
import { routeAllowed } from "@/router/access";
import { consoleRoutes } from "@/router";

afterEach(() => vi.unstubAllGlobals());
const input = (delta: number, reason = "manual"): CreditAdjustment => ({
  requestId: crypto.randomUUID(),
  delta,
  reason
});
function setup() {
  const directory = new MockUserDirectorySource();
  return { directory, source: new MockCreditSource(directory, () => 1000) };
}
describe("credit account facts", () => {
  it("reads canonical UUID identities accepted by Server without imposing a UUID version", () => {
    const requestId = "11111111-2222-3333-4444-555555555555";
    expect(
      transactionSchema.parse({
        sequence: 1,
        requestId,
        userId: "1001",
        actorUserId: "1000",
        delta: 1,
        balanceBefore: 0,
        balanceAfter: 1,
        reason: "canonical UUID",
        createdAtMillis: 1
      }).requestId
    ).toBe(requestId);
  });
  it("starts at zero, applies exact integers and preserves rejected receipts", async () => {
    const { source } = setup();
    expect((await source.account(OPERATOR_A, "1001")).balance).toBe(0);
    const rejected = input(-1);
    await expect(source.adjust(ADMIN, "1001", rejected)).rejects.toMatchObject({
      status: 409
    });
    await source.adjust(ADMIN, "1001", input(MAX_CREDITS));
    await expect(source.adjust(ADMIN, "1001", input(1))).rejects.toMatchObject({
      status: 409
    });
    await expect(source.adjust(ADMIN, "1001", rejected)).rejects.toMatchObject({
      status: 409
    });
    expect(
      await source.adjustment(OPERATOR_A, "1001", rejected.requestId)
    ).toMatchObject({ status: "rejected", balanceAtDecision: 0 });
    await source.adjust(ADMIN, "1001", input(-MAX_CREDITS));
    expect((await source.account(OPERATOR_A, "1001")).balance).toBe(0);
    for (const delta of [0, 1.5, MAX_CREDITS + 1, NaN])
      expect(() => normalizeAdjustment(input(delta))).toThrow();
    expect(() => normalizeAdjustment(input(1, "   "))).toThrow();
  });
  it("concurrent debits cannot overdraw and duplicate requests cannot double charge", async () => {
    const { source } = setup();
    await source.adjust(ADMIN, "1001", input(100));
    const outcomes = await Promise.allSettled([
      source.adjust(ADMIN, "1001", input(-60)),
      source.adjust(ADMIN, "1001", input(-60))
    ]);
    expect(outcomes.filter((o) => o.status === "fulfilled")).toHaveLength(1);
    expect((await source.account(OPERATOR_A, "1001")).balance).toBe(40);
    const request = input(1);
    await Promise.all(
      Array.from({ length: 10 }, () => source.adjust(ADMIN, "1001", request))
    );
    expect(await source.account(OPERATOR_A, "1001")).toMatchObject({
      balance: 41,
      latestSequence: 3
    });
    await expect(
      source.adjust(ADMIN, "1001", { ...request, delta: 2 })
    ).rejects.toMatchObject({ status: 409, errorCode: 18005 });
  });
  it("paginates by sequence across new inserts and equal timestamps", async () => {
    const { source } = setup();
    for (let i = 0; i < 105; i++) await source.adjust(ADMIN, "1001", input(1));
    const first = await source.transactions(OPERATOR_A, "1001");
    await source.adjust(ADMIN, "1001", input(1));
    const second = await source.transactions(OPERATOR_A, "1001", first.nextCursor!);
    const third = await source.transactions(OPERATOR_A, "1001", second.nextCursor!);
    expect(
      [...first.entries, ...second.entries, ...third.entries].map((t) => t.sequence)
    ).toEqual(Array.from({ length: 105 }, (_, i) => 105 - i));
    expect(third.nextCursor).toBeNull();
    await expect(
      source.transactions(ADMIN, "1002", first.nextCursor!)
    ).rejects.toMatchObject({ status: 400 });
  });
  it("uses current permissions and preserves the same wallet through withdrawal and regrant", async () => {
    const { source, directory } = setup();
    await source.adjust(ADMIN, "1000", input(1));
    await expect(source.account(OPERATOR_A, "1002")).rejects.toMatchObject({
      status: 403
    });
    await expect(source.adjust(OPERATOR_A, "1001", input(1))).rejects.toMatchObject({
      status: 403
    });
    await expect(
      source.adjust({ ...OPERATOR_A, role: "admin" }, "1001", input(1))
    ).rejects.toMatchObject({ status: 403 });
    await source.adjust(ADMIN, "1001", input(100));
    await directory.save(
      ADMIN,
      { ...developmentUsers[1]!, displayName: "renamed", projectIds: [] },
      "1001"
    );
    await expect(source.account(OPERATOR_A, "1001")).rejects.toMatchObject({
      status: 403
    });
    await directory.save(
      ADMIN,
      { ...developmentUsers[1]!, projectIds: ["messages"] },
      "1001"
    );
    expect((await source.account(OPERATOR_A, "1001")).balance).toBe(100);
    await directory.setEnabled(ADMIN, "1001", false);
    await directory.save(
      ADMIN,
      { ...developmentUsers[1]!, role: "admin", allProjects: true, projectIds: [] },
      "1001"
    );
    await expect(source.account(OPERATOR_A, "1001")).rejects.toMatchObject({
      status: 403
    });
    await expect(
      source.account({ ...OPERATOR_A, role: "admin" }, "1001")
    ).rejects.toMatchObject({ status: 403 });
    await directory.issueKey(ADMIN, "1001");
    expect(
      (await source.account({ ...OPERATOR_A, role: "admin" }, "1001")).balance
    ).toBe(100);
    const root = consoleRoutes.find((route) => route.path === "/")!;
    expect(
      routeAllowed(developmentUsers[1]!, {
        meta: root.meta!,
        query: { view: "credits" }
      })
    ).toBe(true);
  });
});
it("uses authenticated 积分 requests, exact decimals and reports an unconfirmed write", async () => {
  const send = apiPoints("/api");
  const fetcher = vi
    .fn()
    .mockRejectedValueOnce(new Error("lost"))
    .mockResolvedValueOnce(new Response("{}", { status: 403 }));
  vi.stubGlobal("fetch", fetcher);
  const body = {
    requestId: crypto.randomUUID(),
    kind: "grant" as const,
    amountPoints: "1.000001",
    reason: "test",
    reference: ""
  };
  await expect(send(ADMIN, "1001", "/adjustments", body)).rejects.toThrow("lost");
  expect(fetcher.mock.calls[0]?.[0]).toBe("/api/v1/credits/accounts/1001/adjustments");
  expect(fetcher.mock.calls[0]?.[1].body).toBe(JSON.stringify(body));
  expect(fetcher.mock.calls[0]?.[1].headers.Authorization).toBeTruthy();
  await expect(send(ADMIN, "1001", "")).rejects.toThrow("403");
});
