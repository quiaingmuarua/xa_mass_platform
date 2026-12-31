import { createApp } from "vue";
import { describe, expect, it, vi } from "vitest";
import BusinessReport from "@/llm/usage/BusinessReport.vue";
import { apiTransportKey, WorkspaceApiError } from "@/llm/shared/api";
import {
  type BusinessReport as Report,
  type BusinessTotals,
  tokens
} from "@/llm/usage/business";
import { operation } from "./http-operations";

const empty = { tokens: null, samples: 0 };
const sample: BusinessTotals = {
  requests: 1,
  completed: 1,
  failures: 0,
  interruptions: 0,
  refused: 0,
  tokens: "1",
  input: { tokens: "1", samples: 1 },
  output: empty,
  cacheRead: empty,
  cacheWrite: empty,
  priced: 0,
  estimated: 0,
  unpriced: 0,
  incomplete: 1,
  missingFinal: 1,
  valued: 1,
  free: 1,
  legacy: 0,
  observationOnly: 0,
  unbillable: 0,
  debitCount: 0,
  legacyDebit: 0,
  legacyMeter: 0,
  conditionalCount: 0,
  unattributed: 0,
  anomalies: 1,
  failedTokens: empty,
  failedValued: 0,
  failedConsumptionValued: 0,
  consumptionPoints: "0",
  valuePoints: null,
  debitedPoints: "0"
};
function result(id: string): Report {
  return {
    period: {
      from: "2026-05-01",
      to: "2026-05-02",
      zone: "UTC+08:00",
      fixedSeconds: 28800,
      asOf: 1,
      partialHistory: false,
      catchingUp: false,
      gap: false,
      settlementPending: false
    },
    groupBy: "user",
    snapshot: id,
    users: sample,
    global: sample,
    instances: sample,
    agents: sample,
    rows: [{ subject: { kind: "user", userId: id }, totals: sample }],
    matches: 2,
    nextCursor: "next",
    trend: [{ day: "2026-05-01", totals: sample }],
    differences: []
  };
}
describe("business report", () => {
  it("replaces an obsolete page, continues sparse history and clears the cut on revocation", async () => {
    const queries: URLSearchParams[] = [];
    const host = document.createElement("div");
    document.body.append(host);
    const app = createApp(BusinessReport, { base: "/api/v1/llm" });
    app.provide(apiTransportKey, async (base, _, suffix) => {
      const query = new URL(base + suffix, "https://workspace.test").searchParams;
      expect(operation(base + suffix)).toMatch(
        /^GET .*\/usage\/(history|reconciliation)$/
      );
      queries.push(query);
      switch (queries.length) {
        case 1:
          return result("first");
        case 2:
          throw new WorkspaceApiError("usage_snapshot_changed", 409);
        case 3:
          return result("renewed");
        case 4:
          return {
            snapshot: "renewed",
            rows: [],
            nextCursor: "continue",
            scanLimited: true,
            gap: false
          };
        default:
          throw new WorkspaceApiError("forbidden", 403);
      }
    });
    const button = (name: string) =>
      [...host.querySelectorAll("button")].find((b) => b.textContent?.trim() === name)!;
    try {
      app.mount(host);
      await vi.waitFor(() => expect(button("first")).toBeTruthy());
      expect(host.textContent).toContain("缺最终用量 1");
      expect(host.textContent).toContain("0.00 积分");
      expect(host.textContent).toContain("—");
      button("下一页").click();
      await vi.waitFor(() => expect(button("renewed")).toBeTruthy());
      expect(queries[1]?.get("cursor")).toBe("next");
      expect(queries[2]?.has("cursor")).toBe(false);
      expect(queries[2]?.get("to")).toBe("2026-05-02");
      expect(button("first")).toBeUndefined();
      expect(host.textContent).toContain("期间内有新记录");
      button("查看原始调用").click();
      await vi.waitFor(() => expect(button("继续查询")).toBeTruthy());
      expect(queries[3]?.get("reconciliation")).toBe("renewed");
      expect(host.textContent).not.toContain("没有更多匹配调用");
      button("继续查询").click();
      await vi.waitFor(() => expect(host.textContent).toContain("不再具备"));
      expect(queries[4]?.get("cursor")).toBe("continue");
      expect(queries.every((q) => !q.has("observe"))).toBe(true);
      expect(button("renewed")).toBeUndefined();
      expect(host.querySelector("table")).toBeNull();
    } finally {
      app.unmount();
      host.remove();
    }
  });
  it("keeps an unknown token sum distinct from a reported zero and a large exact total", () => {
    expect(tokens(null)).toBe("—");
    expect(tokens("0")).toBe("0");
    expect(tokens("100000000000000001")).toBe("100,000,000,000,000,001");
  });
});
