import { describe, expect, it } from "vitest";
import { keyOf, refillView, ruleError } from "@/runtime-viewer/pool-refill";
import { refillPreview, scenes } from "@/runtime-viewer/pool-refill-preview";

describe("managed refill targets", () => {
  it("models shared coverage, scarce combinations, other demand and capacity separately", () => {
    for (const i of scenes.keys()) {
      const view = refillPreview(i);
      expect(ruleError(view.policy, view.options)).toBe("");
    }
    expect(refillPreview(0).policy.enabled).toBe(false);
    const scarce = refillPreview(2);
    expect(scarce.coverage.targets.at(-1)?.ready).toBe(2);
    expect(scarce.policy.targets.at(-1)?.count).toBe(5);
    const lower = refillPreview(3);
    expect(lower.policy.sharedCount).toBe(100);
    expect(lower.coverage.stock.readyEntries).toBe(480);
    expect(refillPreview(4).coverage.stock.remainingCapacity).toBe(0);
    expect(refillPreview(4).coverage.targets.at(-1)?.ready).toBe(0);
    expect(refillPreview(5).effectiveDemand).toEqual([]);
    expect(refillPreview(6).effectiveDemand[0].count).toBe(300);
  });

  it("rejects duplicates regardless of dimension order, empty conditions and invalid combinations", () => {
    const { policy, options } = refillPreview(2);
    const first = { model: ["glm-5.3"], apiProvider: ["opencode"] };
    expect(keyOf(first)).toEqual(keyOf(policy.targets.at(-1)!.target));
    const extra = { count: 1, enabled: true, target: first };
    policy.targets.push(extra);
    expect(ruleError(policy, options)).toContain("重复");
    first.apiProvider = ["local"];
    expect(ruleError(policy, options)).toContain("目录");
    policy.targets.at(-1)!.target = {};
    expect(ruleError(policy, options)).toContain("请选择");
    policy.targets.at(-1)!.target = { model: ["glm-5.3"] };
    expect(ruleError(policy, options)).toBe("");
    policy.sharedCount = 1001;
    expect(ruleError(policy, options)).toContain("整数");
  });

  it("refuses unexpected fields in the production response", () => {
    expect(() => refillView.parse({ ...refillPreview(2), expectedScore: 2 })).toThrow();
  });
});
