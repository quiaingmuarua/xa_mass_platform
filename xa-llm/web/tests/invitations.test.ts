import { afterEach, expect, it, vi } from "vitest";
import { createApp } from "vue";
import { activeProviders, takeInvitation } from "@/access-session";
import { apiTransportKey, workspaceRequest } from "@/llm/shared/api";
import { llmIdentity } from "@/llm/identity";
import { router } from "@/llm/router";
import Invitation from "@/llm/login/Invitation.vue";
import { management } from "@/llm/shared/invitations";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";

const token = "x".repeat(43);
afterEach(() => {
  activeProviders.value = [];
  sessionStorage.clear();
  llmIdentity.logout();
  vi.unstubAllGlobals();
});
it("opens an anonymous invitation without leaking the token to the router, login or GET requests", async () => {
  await router.push("/llm/invite#" + token);
  expect(router.currentRoute.value.name).toBe("invite");
  const request = vi.fn().mockResolvedValue({
    invitation: {
      direct: false,
      group: "Standard",
      sponsor: "East",
      models: ["Flash"],
      playground: true,
      chargeCredits: true,
      giftPoints: "1.25",
      revision: 2,
      status: "ready"
    },
    existing: false
  });
  activeProviders.value = ["github", "google"];
  const app = createApp(Invitation);
  app.provide(apiTransportKey, request);
  const host = document.createElement("div");
  app.mount(host);
  try {
    await vi.waitFor(() => expect(host.textContent).toContain("1.25 积分"));
    expect(location.hash).toBe("");
    expect(takeInvitation()).toBeFalsy();
    expect(request).toHaveBeenCalledTimes(1);
    expect(request.mock.calls[0][3]).toEqual({ token });
    expect(host.textContent).toContain("使用 GitHub 继续");
    expect(host.textContent).not.toContain("确认开通");
  } finally {
    app.unmount();
  }
});
it("separates the public Project route from authenticated link edits", async () => {
  const fetch = vi.fn().mockImplementation(() => Promise.resolve(Response.json({})));
  vi.stubGlobal("fetch", fetch);
  const signal = new AbortController().signal;
  await workspaceRequest("/api/v1/llm", signal, "/invitations/preview", { token });
  expect(fetch.mock.calls[0][0]).toBe("/api/v1/projects/chat/invitations/preview");
  expect(fetch.mock.calls[0][1].headers.Authorization).toBeUndefined();
  await workspaceRequest(
    "/api/v1/llm",
    signal,
    "/invitations/rotate",
    { revision: 1 },
    { userId: "east", role: "agent", accessKey: "xak_testvalue" }
  );
  expect(fetch.mock.calls[1][0]).toBe("/api/v1/llm/invitations/rotate");
});
it("uses the current agent's own preview offers and invalidates stale edits", async () => {
  const transport = createPreviewTransport(createDemo({ strict: true }));
  const read = async (body?: Record<string, unknown>, suffix = "") =>
    management.parse(
      await transport(
        "/api/v1/llm",
        new AbortController().signal,
        "/invitations" + suffix,
        body,
        { userId: "east", role: "agent" }
      )
    );
  expect((await read()).options).toHaveLength(0);
  const admin = { userId: "1000", role: "admin" };
  const policy = async (body?: Record<string, unknown>) =>
    (await transport(
      "/api/v1/llm",
      new AbortController().signal,
      "/agents/east/offers",
      body,
      admin
    )) as { revision: string; groups: { id: string }[] };
  const before = await policy();
  await policy({ revision: before.revision, groups: [before.groups[0].id] });
  const current = await read();
  expect(current.direct).toBe(false);
  const option = current.options[0];
  expect(option).toBeDefined();
  const draft = {
    revision: 0,
    group: option.id,
    authorization: option.authorization,
    giftPoints: "1.25",
    maxEnrollments: 5
  };
  const created = await read(draft);
  await expect(read(draft)).rejects.toMatchObject({ status: 409 });
  const rotated = await read({ revision: 1 }, "/rotate");
  expect(rotated.invitation?.token).not.toBe(created.invitation?.token);
  expect(rotated.invitation?.giftPoints).toBe("1.25");
});
