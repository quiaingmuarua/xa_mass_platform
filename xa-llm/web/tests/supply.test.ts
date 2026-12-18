import {
  channelDraft,
  compare,
  fragment,
  directorySchema,
  type Definition
} from "../src/supply/definitions";
import { expect, it, vi } from "vitest";
import { newDraft, generate, validate, type Existing } from "../src/supply/draft";
import {
  capacity,
  summarySchema,
  readSummary,
  type Summary
} from "../src/supply/summary";
import { inventory } from "../src/resources/inventory";
import { configurationSchema } from "../src/shared/observations";

const channel = {
  authentication: "x-api-key" as const,
  modelMapping: { a: "upstream/a", future: "b" }
};
const instance = {
  apiProvider: "gateway",
  models: ["a"],
  credentialConfigured: true,
  maxParallel: 200
};
const summary: Summary = {
  hostKey: "lab",
  schemaVersion: 1,
  deployment: "remote",
  capturedAt: "2026-01-01T12:00:00Z",
  apiProviders: { gateway: channel, unused: channel },
  providers: { first: instance }
};
const existing: Existing = {
  id: "lab",
  channels: new Set(["gateway", "unused"]),
  instances: [{ id: "first" }],
  declaration: summary
};
function draft() {
  const d = newDraft();
  d.host = "lab";
  d.channels = [
    {
      id: "gateway",
      auth: "x-api-key",
      endpoint: "https://fixture.invalid/v1/messages",
      pairs: Object.entries(channel.modelMapping)
    }
  ];
  d.instances = ["first", "second"].map((id, i) => ({
    id,
    usage: "subscription",
    count: 2,
    channel: "gateway",
    models: i ? ["a"] : ["a", "future"],
    awaitHealth: false
  }));
  return d;
}
it("exports native settings, per-instance files and only one budget per instance", () => {
  const d = draft();
  const built = generate(d, [], false);
  expect(built.file).toBe("builtin.json");
  expect(JSON.parse(built.json)).toEqual({
    hostKey: "lab",
    apiProviders: { gateway: { ...channel, endpoint: d.channels[0].endpoint } },
    providers: {
      first: {
        apiProvider: "gateway",
        apiKeyFile: "credentials/upstream-first.key",
        models: ["a", "future"],
        usageType: "subscription",
        maxParallel: 2
      },
      second: {
        apiProvider: "gateway",
        apiKeyFile: "credentials/upstream-second.key",
        models: ["a"],
        usageType: "subscription",
        maxParallel: 2
      }
    }
  });
  d.deployment = "remote";
  d.runtime = "https://worker.invalid";
  d.instances[0].awaitHealth = true;
  for (const access of ["provider", "basic", "local"] as const) {
    d.access = access;
    if (access === "local") {
      expect(validate(d, 4, [], false)).toMatch(/回环/);
      d.runtime = "http://127.0.0.1:18500";
      d.channels[0].endpoint = "http://127.0.0.1:18501/v1/messages";
    }
    const result = generate(d, [], false);
    const json = JSON.parse(result.json);
    expect(result.file).toBe("worker.json");
    expect(result.files.length).toBe(access === "local" ? 0 : 3);
    expect(json.providerAccessKeyFile).toBe(
      access === "provider" ? "credentials/runtime.key" : undefined
    );
    expect(json.gatewayCredentialFile).toBe(
      access === "basic" ? "credentials/gateway.json" : undefined
    );
    expect(json.providers.first.awaitHealth).toBe(true);
    expect(json.statusFile).toBe("worker-status.json");
    expect(result.json).not.toMatch(/模拟|secret|apiKeys|clientWorkerKeys/);
  }
});
it("only adds absent objects and refuses guessed mappings and known overcommit", () => {
  const d = draft();
  d.deployment = "remote";
  d.instances.shift();
  d.channels = [];
  const fragment = generate(d, [existing], true);
  expect(fragment.file).toBe("worker.additions.fragment.json");
  expect(Object.keys(JSON.parse(fragment.json))).toEqual(["providers"]);
  expect(fragment.json).not.toContain("first");
  expect(() => generate(d, [existing], false)).toThrow();
  expect(() => generate(d, [{ ...existing, declaration: undefined }], true)).toThrow();
  d.instances[0].count = 14801;
  expect(() => generate(d, [existing], true)).toThrow(/15000/);
  d.instances[0].count = 1;
  d.instances[0].id = "first";
  expect(() => generate(d, [existing], true)).toThrow();
  d.instances[0].id = "second";
  d.channels = draft().channels;
  expect(() => generate(d, [existing], true)).toThrow();
  d.channels[0].id = d.instances[0].channel = "fresh";
  expect(Object.keys(JSON.parse(generate(d, [existing], true).json))).toEqual([
    "apiProviders",
    "providers"
  ]);
});
it("rejects conflicting files, invalid endpoints, mappings and instance subsets", () => {
  for (const id of ["FIRST", "../x", "", "x".repeat(65)]) {
    const d = draft();
    d.instances[1].id = id;
    expect(() => generate(d, [], false)).toThrow();
  }
  for (const address of [
    "http://private.invalid/v1/messages",
    "https://x@y/v1/messages",
    "https://x/v1/messages?token=f",
    "https://x/invalid"
  ]) {
    const d = draft();
    d.channels[0].endpoint = address;
    expect(() => generate(d, [], false)).toThrow();
  }
  const d = draft();
  d.channels[0].pairs.pop();
  expect(() => generate(d, [], false)).toThrow(/子集/);
  d.channels[0].pairs.push(["a", "a"]);
  expect(() => generate(d, [], false)).toThrow(/重复/);
});
it("validates the local-only remote projection, never accepts raw configs or a mismatched deployment", async () => {
  const file = (x: unknown) =>
    ({
      size: 1,
      arrayBuffer: async () => new TextEncoder().encode(JSON.stringify(x)).buffer
    }) as File;
  const fetcher = vi.spyOn(globalThis, "fetch");
  try {
    const imported = await readSummary(file(summary));
    expect(imported.importedAt).toBeTruthy();
    expect(capacity(imported)).toBe(200);
    for (const bad of [
      JSON.parse(generate(draft(), [], false).json),
      { ...summary, deployment: "built-in" },
      { ...summary, schemaVersion: 2 },
      { ...summary, endpoint: "secret" },
      { ...summary, providers: { one: { ...instance, apiKeyFile: "private" } } },
      { ...summary, apiProviders: { gateway: { ...channel, endpoint: "private" } } },
      { ...summary, providers: { one: { ...instance, models: ["unmapped"] } } }
    ]) {
      await expect(readSummary(file(bad))).rejects.toThrow(/摘要/);
    }
    await expect(readSummary({ size: 4194305 } as File)).rejects.toThrow(/4 MiB/);
    expect(fetcher).not.toHaveBeenCalled();
  } finally {
    fetcher.mockRestore();
  }
  expect(
    summarySchema.safeParse({
      ...summary,
      providers: { one: { ...instance, apiProvider: "missing" } }
    }).success
  ).toBe(false);
  expect(configurationSchema.safeParse({ builtInSupply: summary }).success).toBe(false);
});
it("does not credit unused routes or infer worker counts from a declaration", () => {
  const inv = inventory({ loading: false, errors: [] }, [
    summary,
    { ...summary, hostKey: "other" }
  ]);
  expect(inv.sampleCounts).toEqual({ hosts: 0, channels: 0, instances: 0 });
  expect(inv.declarations.size).toBe(2);
  expect(inv.models.get("future")?.budget).toBe(0);
  expect(inv.models.get("a")?.budget).toBe(400);
  expect(inv.models.get("a")?.samples).toBe(0);
  expect(inv.models.get("future")?.supported).toHaveLength(4);
});

it("uses the same definition twice and keeps authenticated and anonymous loopback deployments distinct", () => {
  const d = draft();
  const definition: Definition = {
    displayName: "Local",
    addressMode: "host",
    authentication: "bearer",
    modelMapping: { a: "u" },
    definitionRevision: 2
  };
  const small = channelDraft("qwen", definition, "gateway");
  small.endpoint = "http://127.0.0.1:9000/v1/messages";
  d.channels = [
    small,
    { ...small, id: "other", endpoint: "http://127.0.0.1:9001/v1/messages" }
  ];
  d.instances = [{ ...d.instances[0], channel: "gateway", models: ["a"], id: "first" }];
  const generated = JSON.parse(generate(d, [], false).json);
  expect(generated.providers.first.apiKeyFile).toBe("credentials/upstream-first.key");
  expect(generated.apiProviders.other).toMatchObject({
    definitionId: "qwen",
    definitionRevision: 2,
    authentication: "bearer"
  });
  d.channels[0].auth = "none";
  expect(
    JSON.parse(generate(d, [], false).json).providers.first.apiKeyFile
  ).toBeUndefined();
  d.channels[0].endpoint = "https://example.com/v1/messages";
  expect(validate(d, 4, [], false)).toBeTruthy();
});
it("rejects mixed credentials for a link and builds a minimal complete replacement fragment", () => {
  const d: Definition = {
    ...channel,
    displayName: "Gateway",
    addressMode: "host",
    definitionRevision: 3
  };
  const mixed = {
    ...summary,
    providers: { first: instance, second: { ...instance, credentialConfigured: false } }
  };
  expect(compare(mixed, "gateway", "global", d).issues.join()).toContain("second");
  const linked = {
    ...mixed,
    schemaVersion: 2,
    apiProviders: {
      gateway: { ...channel, definitionId: "global", definitionRevision: 2 }
    }
  };
  expect(summarySchema.safeParse(linked).success).toBe(false);
  const valid = { ...linked, providers: { first: instance } };
  expect(summarySchema.safeParse(valid).success).toBe(true);
  expect(summarySchema.safeParse({ ...valid, schemaVersion: 1 }).success).toBe(false);
  const update = JSON.parse(
    fragment("gateway", "global", { ...d, modelMapping: { pro: "up/pro" } }, true, {
      first: ["pro"]
    })
  );
  expect(update).toEqual({
    apiProviders: {
      gateway: {
        definitionId: "global",
        definitionRevision: 3,
        modelMapping: { pro: "up/pro" }
      }
    },
    providers: { first: { models: ["pro"] } }
  });
});
it("never trusts local endpoints or dangling references in global data", () => {
  const c = {
    displayName: "Local",
    addressMode: "host",
    authentication: "none",
    modelMapping: { a: "a" },
    definitionRevision: 1
  };
  const d = {
    schemaVersion: 1,
    revision: 2,
    modelProviders: {},
    actualModels: { a: {} },
    apiProviders: { qwen: c }
  };
  expect(directorySchema.safeParse(d).success).toBe(true);
  for (const invalid of [
    { ...d, actualModels: {} },
    {
      ...d,
      apiProviders: { qwen: { ...c, endpoint: "http://127.0.0.1:9000/v1/messages" } }
    },
    { ...d, apiKey: "no" }
  ])
    expect(directorySchema.safeParse(invalid).success).toBe(false);
});
