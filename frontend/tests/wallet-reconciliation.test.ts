import { afterEach, expect, it, vi } from "vitest";
import { developmentUsers } from "@/development-users";
import { routeAllowed } from "@/router/access";
import { consoleRoutes } from "@/router";
import { siteDay, siteTime } from "@/report-calendar";
import { formatPoints, walletReports } from "@/credits/reconciliation";
import { ADMIN } from "./identity-fixture";

afterEach(() => vi.unstubAllGlobals());

it("only admits platform managers with both wallet permissions", () => {
  const root = consoleRoutes.find((route) => route.path === "/")!;
  const location = { meta: root.meta!, query: { view: "reconciliation" } };
  const [admin, member] = developmentUsers;
  expect(routeAllowed(admin!, location)).toBe(true);
  expect(routeAllowed(null, location)).toBe(false);
  expect(routeAllowed(member!, location)).toBe(false);
  expect(
    routeAllowed(
      {
        ...admin!,
        allProjects: false,
        projectIds: ["chat", "messages", "batch-checks"]
      },
      location
    )
  ).toBe(false);
  for (const permission of ["credits.view", "credits.manage"] as const)
    expect(
      routeAllowed(
        {
          ...admin!,
          effectivePermissions: ["console.view", "platform.manage", permission]
        },
        location
      )
    ).toBe(false);
});

it("leaves exact credits as text and uses the site calendar across DST", () => {
  expect(formatPoints("-10000000000000001.0000000000000001")).toBe(
    "-10,000,000,000,000,001.0000000000000001"
  );
  expect(formatPoints(null)).toBe("—");
  expect(siteDay(Date.parse("2026-03-09T03:59:59Z"), "America/New_York")).toBe(
    "2026-03-08"
  );
  expect(siteDay(Date.parse("2026-03-09T04:00:00Z"), "America/New_York")).toBe(
    "2026-03-09"
  );
});

it("formats the pinned Java offset for clocks and day boundaries without changing the zone label", () => {
  const midnight = Date.parse("2026-12-30T16:00:00Z");
  for (const zone of ["UTC+08:00", "GMT+08:00", "UT+08:00"]) {
    expect(siteDay(midnight - 1, zone, 28800)).toBe("2026-12-30");
    expect(siteDay(midnight, zone, 28800)).toBe("2026-12-31");
    expect(siteTime(midnight, zone, 28800)).toContain("00:00:00");
  }
  expect(siteDay(Date.parse("2026-12-31T00:00:00Z"), "GMT-10:30", -37800)).toBe(
    "2026-12-30"
  );
  expect(siteDay(Date.parse("2026-12-30T18:29:40Z"), "+05:30:20", 19820)).toBe(
    "2026-12-31"
  );
});

it("fetches independent cuts, preserving evidence flags and scoped pagination", async () => {
  const period = {
    from: "2026-12-30",
    to: "2026-12-30",
    zone: "Asia/Shanghai",
    asOf: 1,
    enabledAt: 1,
    coveredFrom: "2026-12-30",
    partialHistory: true,
    catchingUp: true,
    missingEvidence: false,
    gapFrom: 1,
    gapTo: 2
  };
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(
      Response.json({
        period,
        accounts: 120,
        matches: 120,
        discrepancies: 1,
        reconciling: 1,
        rows: [],
        nextCursor: "abc"
      })
    )
    .mockResolvedValueOnce(
      Response.json({
        period,
        userId: "1001",
        source: "llm",
        dayAmounts: {
          incomingPoints: "7",
          outgoingPoints: "0.0000000000000001",
          openingPoints: "0",
          closingPoints: "6.9999999999999999",
          sourcesPoints: { topup: "7", llm: "-0.0000000000000001" },
          incomingDifferencePoints: "0",
          discrepancyDays: 0,
          brokenContinuity: false
        },
        rows: [
          {
            source: "llm",
            id: "original",
            amountPoints: "-0.0000000000000001",
            occurredAt: 1,
            postingDay: "2026-12-30"
          }
        ]
      })
    )
    .mockResolvedValueOnce(new Response(null, { status: 403 }));
  vi.stubGlobal("fetch", fetcher);
  const reader = walletReports("/api", ADMIN),
    signal = new AbortController().signal;
  const page = await reader.overview({ filter: "all", cursor: "a+b=" }, signal);
  expect(page.period).toEqual(period);
  expect(fetcher.mock.calls[0]![0]).toBe(
    "/api/v1/credits/reconciliation?filter=all&cursor=a%2Bb%3D"
  );
  expect(fetcher.mock.calls[0]![1].cache).toBe("no-store");
  const receipts = await reader.receipts(
    "1001",
    { day: period.from, source: "llm" },
    signal
  );
  expect(receipts.rows[0]?.amountPoints).toBe("-0.0000000000000001");
  expect(receipts.dayAmounts?.sourcesPoints.topup).toBe("7");
  expect(receipts.projectedDebitPoints).toBeUndefined();
  await expect(reader.statement("1001", {}, signal)).rejects.toMatchObject({
    status: 403
  });
});
