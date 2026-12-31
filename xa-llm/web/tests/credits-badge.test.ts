import { createApp, nextTick } from "vue";
import { expect, it, vi } from "vitest";
import CreditsBadge from "@/llm/shared/CreditsBadge.vue";
import { apiTransportKey } from "@/llm/shared/api";

it("withholds a stale posted balance until the wallet is reconciled", async () => {
  const host = document.createElement("div");
  document.body.appendChild(host);
  const app = createApp(CreditsBadge, { base: "/api/v1/llm", page: "usage", epoch: 0 });
  let reconciling = true;
  app.provide(apiTransportKey, async () => ({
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
  app.mount(host);
  try {
    await nextTick();
    await vi.waitFor(() => expect(host.textContent).toContain("核对中"));
    host.querySelector<HTMLButtonElement>(".credit-badge")!.click();
    await vi.waitFor(() => expect(document.body.textContent).toContain("付费调用暂停"));
    expect(document.body.textContent).not.toContain("12.34");
    reconciling = false;
    document.querySelector<HTMLButtonElement>(".credits button")!.click();
    await vi.waitFor(() =>
      expect(document.body.textContent).toContain("已结算 7 积分")
    );
    expect(document.body.textContent).not.toContain("付费调用暂停");
  } finally {
    app.unmount();
    host.remove();
  }
});
