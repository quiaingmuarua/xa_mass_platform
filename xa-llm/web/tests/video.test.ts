import { describe, expect, it } from "vitest";
import { guideModels, requestedModels } from "@/llm/consumption/access";
import { createDemo } from "@/llm/preview/data";
import { directorySchema } from "@/llm/supply/definitions";
import { videoAddress, messagesAddress } from "@/llm/supply/draft";
import { canRemoveAccount, managementSchema } from "@/llm/supply/managed";
import { quoteSchema, videoPresets } from "@/llm/shared/video";
import { loadPolicy } from "@/llm/consumption/policy";
import { destination } from "@/llm/router";
import { asManager } from "./preview-manager";
import { operation } from "./http-operations";

const id = "doubao-seedance-2-0-fast-260128";
const signal = new AbortController().signal;

describe("Seedance consumer and operator surfaces", () => {
  it("limits the video form to the intersection of catalog and quote presets", () => {
    expect(
      videoPresets({
        specifications: {
          resolutions: ["720p", "1080p"],
          aspectRatios: ["9:16"],
          minDurationSeconds: 5,
          maxDurationSeconds: 13
        }
      })
    ).toEqual({ resolutions: ["720p"], ratios: ["9:16"], durations: [8] });
    expect(
      videoPresets({ specifications: { resolutions: ["1080p"] } }).resolutions
    ).toEqual([]);
  });
  it("keeps the fixed bearer endpoint and the model protocol together", () => {
    const base = "https://video.example.com/api/v3";
    const endpoint = base + "/contents/generations/tasks";
    expect(videoAddress(base)).toBe(endpoint);
    expect(videoAddress(endpoint)).toBe(endpoint);
    for (const bad of [
      "http://localhost/api/v3",
      base + "/v1/messages",
      base + "?token=a",
      "https://name@video.example.com/api/v3",
      base + "/../api/v3"
    ])
      expect(videoAddress(bad)).toBe("");
    expect(messagesAddress(endpoint, true)).toBe("");
    const demo = createDemo({ strict: true });
    const d = directorySchema.parse(demo.data.value.directory);
    expect(d.actualModels[id].kind).toBe("video");
    expect(d.apiProviders.video.protocol).toBe("seedance");
    d.apiProviders.video.authentication = "x-api-key";
    expect(directorySchema.safeParse(d).success).toBe(false);
    d.apiProviders.video.authentication = "bearer";
    d.actualModels[id].kind = "chat";
    expect(directorySchema.safeParse(d).success).toBe(false);
  });
  it("accepts CheAPI as a fixed Seedance origin without widening the path allow-list", () => {
    const host = "https://cheapi.cc";
    const base = host + "/doubao/api/v3";
    const endpoint = base + "/contents/generations/tasks";
    for (const input of [host, base + "/", endpoint])
      expect(videoAddress(input)).toBe(endpoint);
    expect(videoAddress("https://video.example.com/doubao/api/v3")).toBe(
      "https://video.example.com/doubao/api/v3/contents/generations/tasks"
    );
    for (const bad of [
      host + "/v1/videos",
      host + "/v1/video/generations",
      host + "/proxy/doubao/api/v3",
      host + "/doubao/%2e%2e/api/v3",
      endpoint + "?q=secret",
      "https://user@cheapi.cc/doubao/api/v3",
      "https://cheapi.cc:8443/doubao/api/v3"
    ])
      expect(videoAddress(bad)).toBe("");
    const demo = createDemo({ strict: true });
    const d = directorySchema.parse(demo.data.value.directory);
    const channel = d.apiProviders.video;
    channel.endpoint = endpoint;
    expect(directorySchema.safeParse(d).success).toBe(true);
    channel.protocol = "anthropic_messages";
    expect(directorySchema.safeParse(d).success).toBe(false);
  });
  it("preserves video Key intent without advertising the model to any chat client", async () => {
    const demo = createDemo({ strict: true });
    const catalog = await demo.source("alice", false, false).catalog(signal);
    expect(catalog?.videoModels).toEqual([id]);
    expect(catalog?.playgroundModels).not.toContain(id);
    expect(guideModels(catalog!).some((m) => m.id === id)).toBe(false);
    expect(
      requestedModels(catalog!, { destination: "guide", model: id, client: "http" })
    ).toMatchObject([{ id, maker: "ByteDance" }]);
    const login = destination(
      "/llm/usage?kind=video&status=succeeded&billing=review&model=" +
        id +
        "&token=xllm_secret"
    );
    expect(login).toMatchObject({
      query: { kind: "video", status: "succeeded", billing: "review", model: id }
    });
    expect(JSON.stringify(login)).not.toContain("xllm_secret");
  });
  it("admits stopping new work without disabling lookup and blocks retirement with outstanding videos", () => {
    const demo = createDemo({ strict: true });
    const status = managementSchema.parse(demo.managed());
    const seat = "video-01";
    demo.modify(
      { id: seat, action: "configure" },
      { revision: status.revision, stopVideo: true }
    );
    const stopped = managementSchema.parse(demo.managed()).providers[seat];
    expect(stopped.enabled).toBe(true);
    expect(stopped.video?.stopped).toBe(true);
    const disabled = {
      ...stopped,
      enabled: false,
      state: "disabled" as const,
      installedWorkers: 0
    };
    expect(canRemoveAccount(disabled)).toBe(true);
    for (const field of ["queued", "running", "uncertain"])
      expect(
        canRemoveAccount({ ...disabled, video: { ...stopped.video!, [field]: 1 } })
      ).toBe(false);
  });
  it("matches the native HTTP methods and exercises the preview usage projection", async () => {
    const demo = createDemo({ strict: true });
    const request = asManager(demo);
    const base = "/api/v1/llm";
    const issue = (await request(base, signal, "/keys", {
      name: "Video",
      authorization: demo.authorization("1000"),
      assignments: { ByteDance: "video" }
    })) as { key: { keyId: string } };
    const policy = await loadPolicy(base, signal, request);
    const rates = await policy.videoPrices();
    expect(rates.channels.video[id].standard).toEqual({ base: "37", reference: "22" });
    const body = {
      model: id,
      duration: 4,
      resolution: "480p",
      ratio: "16:9",
      content: [{ type: "text", text: "estimate" }]
    };
    await expect(request(base, signal, "/usage/videos/quote", body)).rejects.toThrow();
    const offer = quoteSchema.parse(
      await request(
        base,
        signal,
        "/usage/videos/quote",
        body,
        undefined,
        issue.key.keyId
      )
    );
    expect(offer).toMatchObject({
      estimatedTokens: 40595,
      unitPricePoints: "37",
      mode: "observation_only",
      reservedPoints: "0"
    });
    const suffix = "/usage/videos?key=" + issue.key.keyId;
    const data = (await request(base, signal, suffix)) as {
      total: number;
      items: { id: string }[];
    };
    expect(data).toMatchObject({ total: 0, items: [] });
    expect(JSON.stringify(data)).not.toContain("https://");
    const sampleId = "cgt-" + "a".repeat(32);
    const media = "/usage/videos/" + sampleId + "/media";
    const tasks = base + "/ark/v3/contents/generations/tasks";
    for (const path of [base + suffix, base + media, tasks, tasks + "/" + sampleId])
      expect(operation(path)).toContain("GET ");
    expect(operation(tasks, { method: "POST" })).toContain("POST ");
    expect(operation(tasks + "/" + sampleId, { method: "DELETE" })).toContain(
      "DELETE "
    );
  });
});
