import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import CreditsBadge from "@/llm/shared/CreditsBadge.vue";
import { apiTransportKey } from "@/llm/shared/api";

function mountBadge(transport: () => Promise<unknown>) {
  const host = document.createElement("div");
  document.body.appendChild(host);
  const app = createApp(CreditsBadge, {
    base: "/api/v1/llm",
    page: "usage",
    epoch: 0
  });
  app.provide(apiTransportKey, transport);
  app.mount(host);
  return {
    host,
    cleanup() {
      app.unmount();
      host.remove();
    }
  };
}

it("withholds a stale posted balance until the wallet is reconciled", async () => {
  let reconciling = true;
  const { host, cleanup } = mountBadge(async () => ({
    chargeCredits: true,
    activeCalls: 0,
    maxConcurrentCalls: 4,
    settlementStatus: "ready",
    balance: {
      availablePoints: reconciling ? null : "7",
      pendingPoints: "0",
      settledPoints: reconciling ? "12.34" : "7",
      reconciling
    }
  }));
  try {
    await nextTick();
    await vi.waitFor(() => expect(host.textContent).toContain("核对中"));
    host.querySelector<HTMLButtonElement>(".credit-badge")!.click();
    await vi.waitFor(() =>
      expect(document.body.textContent).toContain("付费调用暂停")
    );
    expect(document.body.textContent).not.toContain("12.34");
    reconciling = false;
    document.querySelector<HTMLButtonElement>(".credits button")!.click();
    await vi.waitFor(() =>
      expect(document.body.textContent).toContain("已结算 7 积分")
    );
    expect(document.body.textContent).not.toContain("付费调用暂停");
  } finally {
    cleanup();
  }
});

it("wraps the observation-only suffix in a span so narrow mobile toolbars stay compact", async () => {
  const { host, cleanup } = mountBadge(async () => ({
    chargeCredits: false,
    activeCalls: 0,
    maxConcurrentCalls: 4,
    settlementStatus: "ready",
    balance: {
      availablePoints: "0",
      pendingPoints: "0",
      settledPoints: "0",
      reconciling: false
    }
  }));
  try {
    await nextTick();
    await vi.waitFor(() =>
      expect(host.textContent).toContain("仅统计 · 不扣积分")
    );
    const span = host.querySelector(".credit-badge span");
    expect(span?.textContent).toBe(" · 不扣积分");
  } finally {
    cleanup();
  }
});
