import { describe, expect, it, vi } from "vitest";
import { createDemo } from "@/llm/preview/data";
import { asManager } from "./preview-manager";
import {
  applyReference,
  channelDraft,
  definitionWriter,
  localTarget,
  prepareAccountChannel,
  sameRoutes
} from "@/llm/supply/definitions";
import {
  accountScope,
  accountTargets,
  managementSchema,
  validTargets
} from "@/llm/supply/managed";
import { generate, newDraft, selectCapabilities } from "@/llm/supply/draft";
import {
  officialRoutes,
  templateFor,
  importTemplate,
  checkTemplate
} from "@/llm/supply/templates";
import { presets } from "@/llm/supply/references";

const ark = presets.find((s) => s.id === "ark-native")!;
const flash = "deepseek-flash",
  pro = "deepseek-pro",
  movie = "doubao-seedance-2-0-fast-260128";
function template() {
  const routes = officialRoutes(ark);
  routes.anthropic_messages!.modelMapping = { [flash]: "native-m", [pro]: "m2" };
  routes.openai_responses!.modelMapping = { [flash]: "native-r" };
  routes.seedance!.modelMapping = { [movie]: "video" };
  return { id: "multi", displayName: "Multi", protocols: routes };
}
describe("native channel on an installed Host", () => {
  it("round-trips a portable document, validates every pair and rejects disguised duplicates and embedded credentials", () => {
    const directory = createDemo({ strict: true }).data.value.directory;
    const doc = template();
    const raw = JSON.stringify(doc);
    expect(importTemplate(raw)).toEqual(doc);
    expect(checkTemplate(doc, directory).issue).toBe("");
    expect(() => importTemplate(raw.replace('"id":', '"id":"other","id":'))).toThrow(
      "重复"
    );
    expect(() =>
      importTemplate(JSON.stringify({ ...doc, apiKey: "redacted" }))
    ).toThrow("凭据");
    expect(() =>
      importTemplate(raw.replace("/api/v3/responses", "/v1/messages"))
    ).toThrow("openai_responses");
    expect(() => importTemplate(raw.replace('"bearer"', '"x-api-key"'))).toThrow(
      "openai_responses"
    );
    doc.protocols.seedance!.modelMapping = { [flash]: "video" };
    expect(checkTemplate(doc, directory).issue).toContain("模型类型");
  });
  it("does not change the credential destination when a channel is expanded and adopted", async () => {
    const demo = createDemo({ strict: true });
    const signal = new AbortController().signal,
      transport = asManager(demo);
    const write = definitionWriter("", signal, transport);
    const { id, displayName, protocols } = template();
    const first = await write(
      "api-providers",
      id,
      { displayName, protocols: { anthropic_messages: protocols.anthropic_messages } },
      demo.data.value.directory.revision,
      true
    );
    const initial = await prepareAccountChannel(
      "",
      signal,
      transport,
      demo.managed(),
      "installed",
      id,
      first.apiProviders[id]
    );
    demo.modify(
      { action: "create" },
      {
        revision: initial.revision,
        id: "message-only",
        apiProvider: "installed",
        maxParallel: 1,
        models: [flash],
        demoCredential: "demo"
      }
    );
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const second = await write(
      "api-providers",
      id,
      { displayName, protocols },
      first.revision,
      false
    );
    expect(confirm).toHaveBeenCalledWith(
      expect.stringContaining("Responses · " + flash)
    );
    confirm.mockRestore();
    expect(templateFor(id, second.apiProviders[id])).toEqual(template());
    const old = demo.managed();
    expect(old.apiProviders.installed.protocols).toBeUndefined();
    const adopted = await applyReference(
      "",
      signal,
      transport,
      old.hostKey,
      old.revision,
      "installed",
      id,
      second.apiProviders[id],
      {},
      old.apiProviders.installed
    );
    const current = adopted.apiProviders.installed;
    expect(adopted.providers["message-only"].modelsByProtocol).toEqual({
      anthropic_messages: [flash]
    });
    expect(
      accountTargets(current, accountScope(current, adopted.providers["message-only"]))
    ).toEqual([
      expect.objectContaining({
        endpoint: ark.endpoint,
        authentication: "x-api-key",
        modelMapping: { [flash]: "native-m" }
      })
    ]);
    expect(() =>
      demo.modify(
        { action: "verify", id: "message-only" },
        { revision: adopted.revision, protocol: "openai_responses", model: flash }
      )
    ).toThrow();
    expect(validTargets(current, { openai_responses: [pro] })).toBe(false);
    expect(
      validTargets(current, { openai_responses: [flash], seedance: [movie] })
    ).toBe(false);
    const video = { seedance: [movie] };
    expect(accountTargets(current, video)).toEqual([
      expect.objectContaining({ endpoint: ark.video, authentication: "bearer" })
    ]);
    const missing = localTarget(id, second.apiProviders[id], {});
    delete missing.protocols!.seedance;
    expect(sameRoutes(current, missing)).toBe(false);
    const swapped = structuredClone(current);
    swapped.protocols!.openai_responses!.endpoint =
      "https://other.example/v1/responses";
    expect(sameRoutes(current, swapped)).toBe(false);
    const scope = { anthropic_messages: [pro], openai_responses: [flash] };
    demo.modify(
      { action: "create" },
      {
        revision: adopted.revision,
        apiProvider: "installed",
        id: "mixed",
        demoCredential: "demo",
        modelsByProtocol: scope,
        maxParallel: 3
      }
    );
    const ready = managementSchema.parse(demo.managed());
    expect(ready.providers.mixed.modelsByProtocol).toEqual(scope);
    expect(
      demo.modify(
        { action: "verify", id: "mixed" },
        { revision: ready.revision, model: flash, protocol: "openai_responses" }
      )
    ).toMatchObject({ passed: true, upstreamRequestModel: "native-r" });
    expect(() =>
      demo.modify(
        { action: "verify", id: "mixed" },
        { revision: ready.revision, model: flash, protocol: "anthropic_messages" }
      )
    ).toThrow();
    expect(() =>
      demo.modify(
        { action: "verify", id: "mixed" },
        { revision: ready.revision, model: flash }
      )
    ).toThrow();
    demo.modify({ action: "enable", id: "mixed" }, { revision: ready.revision });
    expect(demo.managed().providers.mixed.installedWorkers).toBe(3);
    const file = newDraft();
    file.deployment = "remote";
    file.host = "host";
    file.runtime = "https://runtime.example";
    file.channels = [channelDraft(id, second.apiProviders[id])];
    const p = {
      id: "p",
      models: [],
      usage: "",
      channel: id,
      count: 3,
      awaitHealth: false
    };
    selectCapabilities(p, scope);
    file.instances = [p];
    const result = generate(file, [], false);
    expect(result.files).toHaveLength(2);
    expect(JSON.parse(result.json).providers.p).toMatchObject({
      modelsByProtocol: scope,
      maxParallel: 3,
      apiKeyFile: "credentials/upstream-p.key"
    });
    expect(result.json).toContain("native-r");
    expect(result.json).not.toMatch(/seedance|generations|demoCredential/);
    selectCapabilities(p, { openai_responses: [pro] });
    expect(() => generate(file, [], false)).toThrow("有效的文本");
  });
});
