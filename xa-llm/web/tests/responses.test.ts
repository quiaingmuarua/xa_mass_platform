import { describe, expect, it } from "vitest";
import { directorySchema } from "@/llm/supply/definitions";
import { responsesAddress } from "@/llm/supply/draft";
import {
  accessSchema,
  eligible,
  personal,
  playgroundChannel
} from "@/llm/consumption/keys";
import { decide, forKey, guideModels } from "@/llm/consumption/access";
import { usageSelection } from "@/llm/usage/selection";
import { entryNames } from "@/llm/usage/usage";

const shared = { displayName: "Flash", modelProvider: "maker" };
const catalog = {
  consumptionEnabled: true,
  models: ["flash"],
  defaultModel: "flash",
  modelProviders: { flash: "maker" },
  playgroundModels: ["flash"]
};
const channel = {
  displayName: "Native",
  addressMode: "fixed",
  authentication: "bearer",
  modelMapping: { flash: "vendor/flash" },
  definitionRevision: 1
};
const key = (target: string, keyId: string) =>
  personal.parse({
    name: target,
    keyId,
    createdAt: "2027-01-01T00:00:00Z",
    revision: 1,
    assignments: { maker: target }
  });

describe("Protocol belongs to the selected channel", () => {
  it("loads mixed definitions and preserves exact Responses targets", () => {
    const directory = {
      schemaVersion: 3,
      revision: 1,
      defaultModel: "flash",
      desktopMappings: {},
      modelProviders: { maker: { displayName: "Maker" } },
      actualModels: { flash: shared },
      apiProviders: {
        official: {
          ...channel,
          protocol: "openai_responses",
          endpoint: "https://api.example.com/responses"
        },
        messages: { ...channel, endpoint: "https://api.example.com/v1/messages" }
      }
    };
    expect(directorySchema.parse(directory).apiProviders.official.protocol).toBe(
      "openai_responses"
    );
    const target = "https://gateway.example.com/path/v1/responses";
    expect(responsesAddress(target)).toBe(target);
    expect(responsesAddress("http://127.0.0.1:9876/responses", true)).toBe(
      "http://127.0.0.1:9876/responses"
    );
    for (const endpoint of [
      "https://api.example.com/v1/messages",
      "https://api.example.com",
      target + "?key=no",
      "https://user@api.example.com/responses",
      "https://api.example.com/a/../responses"
    ]) {
      directory.apiProviders.official.endpoint = endpoint;
      expect(directorySchema.safeParse(directory).success).toBe(false);
    }
  });

  it("offers both protocols in Playground and keeps the Anthropic guide scoped to Messages", () => {
    const offer = {
      displayName: "Channel",
      multiplier: "1.0000",
      models: { flash: "maker" }
    };
    const { channels } = accessSchema.parse({
      groupName: "Team",
      enabled: true,
      prices: {},
      defaults: {},
      authorization: "test",
      channels: {
        code: { ...offer, protocol: "openai_responses" },
        messages: { ...offer, protocol: "anthropic_messages" }
      }
    });
    const code = key("code", "00000000-0000-4000-a000-000000000001");
    const messages = key("messages", "00000000-0000-4000-a000-000000000002");
    expect(eligible(code, channels, "flash")).toBe("code");
    expect(playgroundChannel(code, channels, "flash")).toBe("code");
    expect(forKey(guideModels(catalog), channels, code)).toEqual([]);
    expect(
      decide(catalog, { model: "flash" }, [code, messages], channels)
    ).toMatchObject({
      state: "choose-key",
      matches: [{ key: code }, { key: messages }]
    });
    expect(
      decide(catalog, { model: "flash", keyId: code.keyId }, [code, messages], channels)
    ).toMatchObject({
      state: "ready",
      selected: { channel: "code", protocols: ["openai_responses"] }
    });
    expect(
      decide(
        catalog,
        { model: "flash", keyId: code.keyId, protocol: "anthropic_messages" },
        [code],
        channels
      ).state
    ).toBe("unavailable");
    expect(usageSelection({ entrypoint: "responses" })).toEqual({
      entrypoint: "responses"
    });
    expect(entryNames.responses).toBe("OpenAI Responses");
  });
});
