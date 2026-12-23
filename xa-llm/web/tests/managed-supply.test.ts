import { describe, expect, it, vi, afterEach } from "vitest";
import { createDemo } from "../src/preview/data";
import {
  managementSchema,
  declared,
  online,
  SupplyFailure
} from "../src/supply/managed";
import * as identity from "../src/identity";
import { previewObservations } from "../src/preview";

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});
describe("managed built-in supply", () => {
  it("keeps strict roles and models fixed, releases capacity, and reserves retired identity", () => {
    const d = createDemo({ strict: true });
    const id = "direct-02";
    const update = (
      action: "configure" | "disable" | "retire",
      values: Record<string, unknown> = {}
    ) => d.modify({ id, action }, { revision: d.managed().revision, ...values });
    const prior = d.managed().providers[id];
    expect(() => update("retire", { confirmation: id })).toThrow();
    expect(() =>
      update("configure", { models: ["deepseek-pro"], maxParallel: 2 })
    ).toThrow();
    update("disable");
    update("configure", { maxParallel: 2 });
    expect(d.managed().providers[id]).toMatchObject({
      models: prior.models,
      enabled: false,
      maxParallel: 2
    });
    expect(() => update("retire", { confirmation: "wrong" })).toThrow();
    update("retire", { confirmation: id });
    expect(d.managed().providers[id]).toBeUndefined();
    expect(d.managed().retiredIds).toEqual([id]);
    expect(() =>
      d.modify(
        { action: "create" },
        {
          revision: d.managed().revision,
          id,
          apiProvider: prior.apiProvider,
          models: prior.models,
          maxParallel: 1
        }
      )
    ).toThrow();
  });
  it("keeps offline credentials and online endpoints out of the common declaration", () => {
    const admin = createDemo().managed();
    expect(managementSchema.safeParse(admin).success).toBe(true);
    expect(managementSchema.safeParse({ ...admin, apiKey: "never" }).success).toBe(
      false
    );
    const first = admin.providers["direct-01"];
    for (const changes of [
      { apiKey: "never" },
      { apiProvider: "unknown" },
      { models: ["missing"] }
    ]) {
      expect(
        managementSchema.safeParse({
          ...admin,
          providers: { p: { ...first, ...changes } }
        }).success
      ).toBe(false);
    }
    expect(JSON.stringify(declared(admin))).not.toMatch(
      /endpoint|https:|credentialFile|apiKey/
    );
  });
  it("models a cold first instance, explicit activation, busy refusal and stopped maintenance", async () => {
    const d = createDemo();
    const channel = "new-channel",
      id = "third",
      model = "model-x";
    const revision = () => d.managed().revision;
    d.modify(
      { action: "channel" },
      {
        revision: revision(),
        id: channel,
        endpoint: "https://synthetic.example.com/v1/messages",
        authentication: "bearer",
        modelMapping: { [model]: "vendor/x" }
      }
    );
    d.modify(
      { action: "create" },
      {
        revision: revision(),
        id,
        apiProvider: channel,
        maxParallel: 3,
        models: [model],
        demoCredential: "fixture A"
      }
    );
    const p = () => d.managed().providers[id];
    expect(p()).toMatchObject({ state: "disabled", installedWorkers: 0 });
    const ids = async () =>
      (
        await previewObservations(d.data.value).preview(
          "chat-workers",
          new AbortController().signal
        )
      ).workers
        .filter((w) => w.workerProperties["llm.providerId"] === id)
        .map((w) => w.workerId);
    expect(await ids()).toHaveLength(0);
    d.modify({ action: "enable", id }, { revision: revision() });
    const original = await ids();
    expect(original).toHaveLength(3);
    const change = () =>
      d.modify(
        { action: "configure", id },
        {
          revision: revision(),
          maxParallel: 1,
          models: [model],
          demoCredential: "fixture B"
        }
      );
    d.simulate(id);
    const rev = revision();
    expect(change).toThrow(SupplyFailure);
    expect(revision()).toBe(rev);
    expect(p().installedWorkers).toBe(3);
    d.modify({ action: "disable", id }, { revision: revision() });
    expect(p()).toMatchObject({ state: "draining", activeExecutions: 1 });
    d.simulate(id);
    change();
    expect(p().enabled).toBe(false);
    d.modify({ action: "enable", id }, { revision: revision() });
    expect(await ids()).toEqual(original.slice(0, 1));
    expect(() => d.modify({ action: "disable", id }, { revision: rev })).toThrow(
      SupplyFailure
    );
    d.reset();
    expect(p()).toBeUndefined();
  });
  it("only submits secrets in one POST body, refuses redirects and never retries an ambiguous write", async () => {
    vi.spyOn(identity, "captureTaskCaller").mockReturnValue({
      role: "admin",
      userId: "proof",
      accessKey: "xak_test_runtime"
    });
    const send = vi.fn().mockRejectedValue(new TypeError("lost"));
    vi.stubGlobal("fetch", send);
    const api = online("https://lab.invalid/api/v1/llm", new AbortController().signal);
    await expect(
      api({ action: "configure", id: "one" }, { revision: 3, apiKey: "synthetic-only" })
    ).rejects.toThrow();
    expect(send).toHaveBeenCalledOnce();
    const [url, opts] = send.mock.calls[0];
    expect(url).toBe("https://lab.invalid/api/v1/llm/supply/instances/one/configure");
    expect(opts).toMatchObject({
      method: "POST",
      redirect: "error",
      cache: "no-store"
    });
    expect(JSON.parse(opts.body)).toEqual({ revision: 3, apiKey: "synthetic-only" });
    expect(JSON.stringify(opts.headers)).not.toContain("synthetic-only");
  });
});

it("separates global edits, adopted local mappings and reset", () => {
  const d = createDemo(),
    original = d.data.value.directory.apiProviders.direct;
  const updated = {
    ...original,
    modelMapping: { "deepseek-flash": "revised", "deepseek-pro": "p2" }
  };
  d.define("apiProviders", "direct", updated, d.data.value.directory.revision);
  expect(d.managed().apiProviders.direct.modelMapping).toEqual(original.modelMapping);
  for (const id of ["direct-01", "direct-02"])
    d.modify({ action: "disable", id }, { revision: d.managed().revision });
  d.useDefinition("runtime-main", "direct", "direct", "", {
    "direct-01": ["deepseek-pro"]
  });
  expect(d.managed().providers["direct-01"]).toMatchObject({
    enabled: false,
    models: ["deepseek-pro"]
  });
  expect(d.managed().apiProviders.direct.definitionRevision).toBe(2);
  d.reset();
  expect(d.managed().apiProviders.direct.modelMapping).toEqual(original.modelMapping);
});
