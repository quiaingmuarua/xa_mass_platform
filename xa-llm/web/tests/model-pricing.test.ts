import { it, expect } from "vitest";
import { indexSnapshot } from "@/llm/reference/catalog";
import { draft, parseDraft, price, suggestions, suggested } from "@/llm/supply/pricing";
import { usd, until } from "@/llm/usage/history";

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
  const form = draft(offer.rates);
  expect(form.cacheRead).toBe("0");
  expect(form.cacheWrite).toBe("");
  expect(parseDraft(form).success).toBe(true);
  expect(parseDraft({ ...form, output: "1e-3" }).success).toBe(false);
  expect(() =>
    price.parse({ rates: { input: "-1", output: "0" }, revision: 0 })
  ).toThrow();
  expect(usd("0.000000000001")).toBe("$0.000000000001");
  expect(usd(null)).toBe("—");
  expect(until("2024-02-29")).toBe("2024-03-01");
});
