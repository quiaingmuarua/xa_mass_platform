import { describe, it, expect, vi } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { gatewayOrigin, review, saveMagpie, type Selection } from "@/llm/supply/magpie";
import { SupplyFailure } from "@/llm/supply/managed";

const endpoint = "https://magpie.example.com/v1/messages";
function setup() {
  const demo = createDemo();
  const selection: Selection[] = ["copilot", "gemini"].map((provider) => ({
    provider,
    maxParallel: 2,
    pairs: [
      {
        upstream: provider + "/future",
        actual: "magpie-future",
        maker: "Google",
        makerName: "Google",
        displayName: "Future"
      }
    ]
  }));
  function request() {
    const host = demo.managed(),
      directory = demo.data.value.directory;
    const plan = review(selection, endpoint, directory, host, [], true);
    const ctx = {
      base: "",
      signal: new AbortController().signal,
      demo,
      directory,
      host,
      progress: vi.fn(),
      changed: vi.fn(),
      updated: vi.fn(),
      complete: vi.fn()
    };
    return { plan, ctx, save: () => saveMagpie(plan, endpoint, "test-key", ctx) };
  }
  return { demo, selection, request };
}
describe("Magpie import", () => {
  it("keeps only HTTPS root addresses", () => {
    expect(gatewayOrigin("https://MAGPIE.example.com:443/")).toBe(
      "https://magpie.example.com"
    );
    for (const url of [
      "https://example.com/other",
      "https://example.com/path/..",
      "http://example.com",
      "https://example.com:80",
      "https://user@example.com",
      "https://127.0.0.1",
      "https://example.com/?x"
    ]) {
      expect(gatewayOrigin(url)).toBe("");
    }
  });
  it("blocks conflicting makers and invalid budgets before any write", async () => {
    const { selection, request } = setup();
    selection[0].pairs[0].maker = "Other";
    selection[1].maxParallel = 0;
    const { plan, ctx, save } = request();
    expect(plan.issues.join()).toContain("厂商归属冲突");
    expect(plan.issues.join()).toContain("并发副本");
    await expect(save()).rejects.toThrow();
    expect(ctx.changed).not.toHaveBeenCalled();
  });
  it("stops after an uncertain save, reads back and skips the confirmed instance on resumption", async () => {
    const { demo, request } = setup();
    const prior = demo.data.value.instances.length;
    const modify = demo.modify;
    const writes = vi.spyOn(demo, "modify").mockImplementationOnce((op, body) => {
      modify(op, body);
      throw new SupplyFailure("unknown");
    });
    const first = request();
    expect(first.plan.registrations.size).toBe(1);
    await expect(first.save()).rejects.toThrow();
    expect(writes).toHaveBeenCalledTimes(1);
    expect(first.ctx.complete).not.toHaveBeenCalled();
    expect(demo.data.value.instances).toHaveLength(prior + 1);
    expect(demo.data.value.models.find((m) => m.id === "magpie-future")?.listed).toBe(
      false
    );
    const resume = request();
    expect(resume.plan.entries[0].existing).toBeTruthy();
    expect(resume.plan.registrations.size).toBe(0);
    await resume.save();
    expect(writes).toHaveBeenCalledTimes(2);
    expect(demo.data.value.instances).toHaveLength(prior + 2);
    expect(JSON.stringify(demo.data.value)).not.toContain("test-key");
  });
  it("never sends credentials to an unexpected Host reference or after concurrent changes", async () => {
    const { demo, request } = setup();
    const real = demo.useDefinition;
    vi.spyOn(demo, "useDefinition").mockImplementationOnce((...args) => {
      const result = real(...args);
      result.apiProviders[args[1]].endpoint = "https://other.example.com/v1/messages";
      return result;
    });
    const writes = vi.spyOn(demo, "modify");
    await expect(request().save()).rejects.toThrow();
    expect(writes).not.toHaveBeenCalled();
    const stale = request();
    demo.define(
      "modelProviders",
      "Other",
      { displayName: "Other" },
      demo.data.value.directory.revision
    );
    stale.ctx.signal = AbortSignal.abort();
    await expect(stale.save()).rejects.toThrow();
    expect(writes).not.toHaveBeenCalled();
  });
});
