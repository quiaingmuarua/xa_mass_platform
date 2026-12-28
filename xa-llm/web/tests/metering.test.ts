import { createApp } from "vue";
import { expect, it, vi } from "vitest";
import SettlementHealth from "@/llm/usage/SettlementHealth.vue";
import { healthSchema } from "@/llm/usage/history";
import { readReply } from "@/llm/chat/source";

const traceFor = vi.hoisted(() => vi.fn());
vi.mock("@/llm/shared/journey", () => ({ useJourney: () => ({ traceFor }) }));

it("distinguishes a local SSE pause from a healthy writer and passes only scoped filters to traces", () => {
  const health = healthSchema.parse({
    maxReadWaitMs: 0,
    maxConnectionWaitMs: 0,
    zone: "Asia/Shanghai",
    status: "ready",
    pending: 0,
    dropped: 0,
    rollup: { status: "ready" },
    settlement: {
      status: "ready",
      inFlight: 128,
      waiting: 32,
      oldestMs: 84,
      maxOutstanding: 2048,
      maxWaitMs: 5000
    },
    metering: {
      paused: 1,
      total: 1,
      truncated: false,
      routes: [
        {
          model: "demo",
          channel: "primary",
          streaming: true,
          status: "paused",
          reason: "missing_cache_read_price",
          reasons: { missing_cache_read_price: 4, missing_final_usage: 1 },
          consecutive: 5,
          remainingMs: 37001,
          ageMs: 22000,
          host: "test-host",
          instance: "acct",
          priceRevision: 20261224
        }
      ]
    }
  });
  const host = document.createElement("div");
  const app = createApp(SettlementHealth, { health, traceable: true });
  app.mount(host);
  try {
    expect(host.querySelector("details")?.open).toBe(true);
    for (const note of [
      "160 / 2048",
      "38 秒",
      "流式 SSE",
      "缺少缓存读取价格",
      "缺少最终输出用量",
      "test-host / acct",
      "2026-12-24"
    ])
      expect(host.textContent).toContain(note);
    host.querySelector("button")!.click();
    expect(traceFor).toHaveBeenCalledWith({
      model: "demo",
      requestedChannel: "primary",
      streaming: "true"
    });
  } finally {
    app.unmount();
  }
});

it("shows a bounded retry hint without initiating a retry", async () => {
  const client = vi.fn();
  const response = new Response(null, {
    status: 503,
    headers: {
      "X-XA-Access-Reason": "metering_unavailable",
      "X-XA-Metering-Retry-After": "38"
    }
  });
  await expect(readReply(response, {}, client)).rejects.toThrow("38 秒后恢复准入");
  expect(client).not.toHaveBeenCalled();
});
