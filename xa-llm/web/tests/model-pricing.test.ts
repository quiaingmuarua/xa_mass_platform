import { it, expect } from "vitest";
import { indexSnapshot } from "@/llm/reference/catalog";
import {
  priceMatch,
  referenceModel,
  suggestions,
  suggested
} from "@/llm/reference/pricing";
import { points, until } from "@/llm/usage/history";
import {
  componentAmount,
  consumptionRate,
  multiplierLabel,
  multiplierSchema,
  priceSummary
} from "@/llm/shared/pricing";

it("prices a unique official upstream only when no exact identity is shadowed", () => {
  const offer = (upstream: string, input = "0.15") => ({
    provider: "deepseek",
    upstream,
    conditional: true,
    rates: { input, output: "0.6" }
  });
  const db = indexSnapshot({
    format: 1,
    date: "2026-12-24",
    labs: ["deepseek"],
    providers: {},
    models: {
      "deepseek/current": {
        name: "Flash",
        prices: [
          offer("deepseek-flash"),
          offer("deepseek-flash", "0.150000"),
          offer("same"),
          offer("old")
        ]
      },
      "deepseek/other": { name: "Other", prices: [offer("same")] },
      "deepseek/old": { name: "Old" },
      "deepseek/unclear": {
        name: "Review",
        prices: [offer("diff"), offer("diff", "2")]
      }
    }
  });
  const match = (id: string) => priceMatch(db, "DeepSeek", id);
  expect(match("deepseek-flash")).toMatchObject({
    status: "official",
    rates: { input: "0.15" }
  });
  expect(match("current-coding")?.status).toBe("exact");
  expect(match("deepseek-flash-coding")?.status).toBe("missing");
  expect(priceMatch(db, "other", "deepseek-flash")?.status).toBe("missing");
  for (const id of ["same", "old", "diff"]) {
    expect(match(id)?.status).toBe("ambiguous");
    expect(match(id)?.rates).toBeUndefined();
  }
  expect(db.actual.has("deepseek:deepseek-flash")).toBe(false);
});

it("keeps points exact down to 10^-16 and separates free, zero and absent offers", () => {
  expect(consumptionRate("0.000001", "0.0001")).toBe("0.0000000001");
  expect(componentAmount("0.0000000001", 1)).toBe("0.0000000000000001");
  expect(points("0.0000000000000001")).toBe("0.0000000000000001 积分");
  expect(points("9007199254740993.505")).toBe("9,007,199,254,740,993.51 积分");
  expect(points("0")).toBe("0.00 积分");
  expect(consumptionRate("0", "0.5000")).toBe("0");
  expect(consumptionRate(undefined, "0.0000")).toBe("0");
  expect(consumptionRate(undefined, "1")).toBeUndefined();
  expect(consumptionRate("1.500000", null)).toBeUndefined();
  expect(componentAmount(undefined, null)).toBeUndefined();
  expect(multiplierLabel("0.0000")).toBe("免费");
  expect(multiplierLabel("1.0000")).toBe("1 ×");
  expect(priceSummary(null, "0")).toContain("免费");
  expect(priceSummary(null, "1")).toContain("缺少标准");
  expect(consumptionRate("999999999999.999999", "99.9999")).toBe(
    "99999899999999.9999000001"
  );
  expect(componentAmount(consumptionRate("0.1", "0.3"), 90000)).toBe("0.0027");
  for (const input of [
    "-1",
    "101",
    "0.00001",
    "100.0001",
    "1e2",
    " 1",
    "1.",
    "",
    null,
    1
  ]) {
    expect(multiplierSchema.safeParse(input).success).toBe(false);
  }
  expect(multiplierSchema.parse("100.0000")).toBe("100.0000");
});

it("only offers matching lab prices, keeping zero and missing fields distinct", () => {
  const offer = {
    provider: "anthropic",
    upstream: "haiku",
    conditional: true,
    rates: { input: "1", output: "5", cacheRead: "0" }
  };
  const db = indexSnapshot({
    format: 1,
    date: "2026-12-24",
    models: { "anthropic/haiku": { name: "Haiku", prices: [offer] } },
    providers: {},
    labs: ["anthropic"]
  });
  expect(suggestions(db, "Anthropic", "haiku")).toEqual([offer]);
  expect(suggestions(db, "OpenAI", "haiku")).toEqual([]);
  expect(
    suggested([offer, { ...offer, rates: { input: "3", output: "5" } }])
  ).toBeUndefined();
  expect(referenceModel(db, "Anthropic", "anthropic/haiku-coding")?.name).toBe("Haiku");
  expect(referenceModel(db, "Anthropic", "copilot/haiku")).toBeUndefined();
  expect(suggested([offer])?.cacheRead).toBe("0");
  expect(suggested([offer])?.cacheWrite).toBeUndefined();
  expect(points("0.000000000001")).toBe("0.000000000001 积分");
  expect(points(null)).toBe("—");
  expect(until("2024-02-29")).toBe("2024-03-01");
});

it("uses the card number directly, regardless of the currency label", () => {
  expect(consumptionRate("1", "1")).toBe("1");
  expect(consumptionRate("1", "0.6")).toBe("0.6");
  expect(priceSummary({ input: "1", output: "5" }, "1")).toContain(
    "输入 1 积分 · 输出 5 积分"
  );
});
