import { describe, it, expect, vi } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import { gatewayOrigin, review, saveMagpie, type Selection } from "@/llm/supply/magpie";
import { SupplyFailure } from "@/llm/supply/managed";
import { hostTargetIssue, quotaPreset } from "@/llm/supply/managed";
import { messagesAddress } from "@/llm/supply/draft";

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
  const transport = createPreviewTransport(demo);
  function request() {
    const host = demo.managed(),
      directory = demo.data.value.directory;
    const plan = review(selection, endpoint, directory, host, [], true);
    const ctx = {
      base: "",
      signal: new AbortController().signal,
      transport,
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
  it("requires an explicit choice for a discovered source on a strict Host", async () => {
    const { selection, request, demo } = setup();
    await request().save();
    const plan = () =>
      review(
        selection,
        endpoint,
        demo.data.value.directory,
        { ...demo.managed(), requireQualifiedChannels: true },
        [],
        true
      );
    const pending = plan();
    expect(pending.entries[0].definition).toBe("");
    for (const [i, row] of pending.entries.entries())
      selection[i].definition = row.choices[0];
    expect(plan().entries.every((e) => e.registered && e.existing)).toBe(true);
    selection[0].definition = ":new";
    expect(plan().entries[0]).toMatchObject({ registered: false, linked: false });
  });
  it("keeps private origins on the Host and distinguishes ports when reconnecting", async () => {
    const { selection, demo, request } = setup();
    const endpoint = "http://magpie:20128/v1/messages";
    expect(gatewayOrigin("http://magpie:20128/", true)).toBe("http://magpie:20128");
    expect(gatewayOrigin("http://magpie:20128/other", true)).toBe("");
    expect(gatewayOrigin("http://127.1:3000", true)).toBe("");
    expect(messagesAddress("https://model-gateway:8443/api/v1", false, true)).toBe(
      "https://model-gateway:8443/api/v1/messages"
    );
    const { ctx } = request();
    const secure = { ...ctx.host, upstreamAccess: "private" as const };
    expect(hostTargetIssue(secure, endpoint)).toContain("private-http");
    expect(hostTargetIssue(secure, "http://[::1]:8000")).toBe("");
    expect(
      hostTargetIssue({ ...secure, upstreamAccess: undefined }, endpoint)
    ).toContain("仅允许公网");
    const plan = review(selection, endpoint, ctx.directory, ctx.host, [], true, "host");
    await saveMagpie(plan, endpoint, "private-credential", ctx);
    const deployed = demo.data.value.directory;
    expect(JSON.stringify(deployed)).not.toContain("magpie:20128");
    const latest = demo.managed();
    expect(
      review(selection, endpoint, deployed, latest, [], true, "host").entries.every(
        (e) => e.existing
      )
    ).toBe(true);
    expect(
      review(
        selection,
        endpoint.replace("20128", "20129"),
        deployed,
        latest,
        [],
        true,
        "host"
      ).entries.some((e) => e.existing)
    ).toBe(false);
    expect(
      quotaPreset(
        { ...latest, quotaPresets: { [endpoint]: "magpie" } },
        { endpoint, authentication: "bearer", addressMode: "host" }
      )
    ).toBeUndefined();
    await expect(
      saveMagpie(plan, endpoint.replace("20128", "20129"), "private-credential", ctx)
    ).rejects.toThrow();
    expect(JSON.stringify(demo.data.value)).not.toContain("private-credential");
  });
  it("matches a channel across multiple saved account subsets without choosing a credential or replacing an account", async () => {
    const { demo, selection, request } = setup();
    const [first] = selection;
    first.pairs.push({
      ...first.pairs[0],
      upstream: "copilot/next",
      actual: "magpie-next",
      displayName: "Next"
    });
    await request().save();
    const { ctx, plan } = request();
    const local = plan.entries[0].local;
    const existing = Object.values(ctx.host.providers).find(
      (p) => p.apiProvider === local
    )!;
    existing.models = ["magpie-future"];
    ctx.host.providers.second = { ...existing, models: ["magpie-next"] };
    const matched = () =>
      review(selection, endpoint, ctx.directory, ctx.host, [], true);
    const both = matched();
    expect(both.issues).toEqual([]);
    expect(both.entries[0].existing).toEqual({ tab: "channels", id: local });
    expect(both.seats).toBe(0);
    const writes = vi.spyOn(demo, "modify");
    await saveMagpie(both, endpoint, "test-key", ctx);
    expect(writes).not.toHaveBeenCalled();
    ctx.host.providers.second.models = ["magpie-future"];
    expect(matched().issues.join(" ")).toContain("未覆盖所选型号");
  });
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
    expect(demo.data.value.models.some((m) => m.id === "magpie-future")).toBe(true);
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
