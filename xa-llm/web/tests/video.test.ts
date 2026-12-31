import { describe, expect, it } from "vitest";
import { guideModels, requestedModels } from "@/llm/consumption/access";
import { createDemo } from "@/llm/preview/data";
import { directorySchema } from "@/llm/supply/definitions";
import { videoAddress, messagesAddress } from "@/llm/supply/draft";
import { canRemoveAccount, managementSchema } from "@/llm/supply/managed";
import { destination } from "@/llm/router";
import { asManager } from "./preview-manager";
import { operation } from "./http-operations";

const id = "doubao-seedance-2-0-fast-260128";
const signal = new AbortController().signal;

describe("Seedance consumer and operator surfaces", () => {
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
  it("normalizes only a matching fixed New API route and keeps its model and video capability together", () => {
    const host = "https://video.example.com";
    const endpoint = host + "/v1/video/generations";
    for (const base of [host, host + "/v1/", endpoint])
      expect(videoAddress(base, "newapi_video")).toBe(endpoint);
    for (const bad of [
      host + "/v1/videos",
      host + "/api/v3",
      host + "/v1/../v1",
      endpoint + "?q=secret",
      "https://user@video.example.com"
    ])
      expect(videoAddress(bad, "newapi_video")).toBe("");
    expect(videoAddress(endpoint)).toBe("");
    const demo = createDemo({ strict: true });
    const d = directorySchema.parse(demo.data.value.directory);
    const channel = d.apiProviders.video;
    channel.protocol = "newapi_video";
    expect(directorySchema.safeParse(d).success).toBe(false);
    channel.endpoint = endpoint;
    expect(directorySchema.safeParse(d).success).toBe(true);
    channel.modelMapping[id] = "unsupported";
    expect(directorySchema.safeParse(d).success).toBe(false);
  });
  it("preserves video Key intent without advertising the model to any chat client", async () => {
    const demo = createDemo({ strict: true });
    const catalog = await demo.source("alice", false, false).catalog(signal);
    expect(catalog?.videoModels).toEqual([id]);
    expect(catalog?.playgroundModels).not.toContain(id);
    for (const client of [
      "sdk",
      "http",
      "claude",
      "pi",
      "desktop",
      "playground"
    ] as const)
      expect(guideModels(catalog!, client).some((m) => m.id === id)).toBe(false);
    expect(
      requestedModels(catalog!, { destination: "guide", model: id, client: "http" })
    ).toMatchObject([{ id, maker: "ByteDance" }]);
    const login = destination(
      "/llm/usage?kind=video&status=succeeded&model=" + id + "&token=xllm_secret"
    );
    expect(login).toMatchObject({
      query: { kind: "video", status: "succeeded", model: id }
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
      assignments: { ByteDance: "video" }
    })) as { key: { keyId: string } };
    const suffix = "/usage/videos?key=" + issue.key.keyId;
    const data = (await request(base, signal, suffix)) as {
      total: number;
      items: { id: string }[];
    };
    expect(data.total).toBe(1);
    expect(JSON.stringify(data)).not.toContain("https://");
    const media = "/usage/videos/" + data.items[0].id + "/media";
    expect(await request(base, signal, media)).toEqual({});
    const tasks = base + "/ark/v3/contents/generations/tasks";
    for (const path of [
      base + suffix,
      base + media,
      tasks,
      tasks + "/" + data.items[0].id
    ])
      expect(operation(path)).toContain("GET ");
    expect(operation(tasks, { method: "POST" })).toContain("POST ");
    expect(operation(tasks + "/" + data.items[0].id, { method: "DELETE" })).toContain(
      "DELETE "
    );
  });
});
