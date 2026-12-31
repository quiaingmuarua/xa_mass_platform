import { expect, it } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { assigned } from "@/llm/consumption/access";
import { personal, issued } from "@/llm/consumption/keys";
import { protection, protectionChange, statuses } from "@/llm/consumption/protection";

it("preserves stable identity, controls and paused state when rotating a personal key", () => {
  const demo = createDemo();
  const first = issued.parse(
    demo.consumer("first", "/keys", {
      name: "Tool",
      assignments: { DeepSeek: "direct" },
      dailyLimitPoints: "0",
      totalLimitPoints: "10",
      maxConcurrency: 2
    })
  );
  const base = "/keys/" + first.key.keyId;
  demo.consumer("first", base + "/enabled", { revision: 1, enabled: false });
  expect(() => demo.consumer("other", base + "/reset", { revision: 2 })).toThrow();
  const fresh = issued.parse(demo.consumer("first", base + "/reset", { revision: 2 }));
  expect(fresh.token).not.toBe(first.token);
  expect(() => demo.consumer("first", base + "/reset", { revision: 2 })).toThrow();
  const [key] = personal.array().parse(demo.consumer("first", "/keys"));
  expect(key).toMatchObject({
    ...first.key,
    secretResetAt: expect.any(String),
    enabled: false,
    revision: 3,
    secretRevision: 2
  });
  expect(assigned(key)).toEqual({});
  expect(statuses(key, true)).toBe("已暂停 · 今日达限");
  demo.consumer("first", base + "/enabled", { revision: 3, enabled: true });
  expect(assigned(personal.array().parse(demo.consumer("first", "/keys"))[0])).toEqual(
    first.key.assignments
  );
  const before = {
    ...key,
    enabled: true,
    dailyLimitPoints: "10",
    spend: { ...key.spend!, dailyPoints: "9.9999999999999999" }
  };
  expect(statuses(before, true)).toBe("使用中");
  expect(
    statuses(
      { ...before, spend: { ...before.spend, dailyPoints: "10.0000000000000001" } },
      true
    )
  ).toBe("今日达限");
});

it("distinguishes zero, clearing and unchanged expiry without rounding 积分", () => {
  const data = {
    ...protection(),
    daily: "0",
    total: "0.000001",
    expiry: "7",
    concurrency: "1024"
  };
  expect(protectionChange(data, 0)).toEqual({
    dailyLimitPoints: "0",
    totalLimitPoints: "0.000001",
    expiresAt: "1970-01-08T00:00:00.000Z",
    maxConcurrency: 1024
  });
  expect(protectionChange({ ...protection(), expiry: "keep" })).toEqual({
    dailyLimitPoints: null,
    totalLimitPoints: null,
    maxConcurrency: null
  });
  for (const daily of ["-1", "0.0000001", "1e4", "NaN"])
    expect(() => protectionChange({ ...data, daily })).toThrow();
  for (const concurrency of ["0", "1.1", "1025"])
    expect(() => protectionChange({ ...data, concurrency })).toThrow();
});
