import { afterEach, describe, expect, it, vi } from "vitest";
import { demoStoragePrefix } from "@/access-session";
import { MockUserDirectorySource } from "@/user-directory-source";
import { loadBusinessDemo } from "@/llm/preview/session";
import { demoDirectory, demoLogins, offerCapacity, resetDemo } from "@/demo-directory";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import { issued } from "@/llm/consumption/keys";
import type { TaskCaller } from "@/task-caller";

describe("Project enrollment using the shared demo directory", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    sessionStorage.removeItem("unrelated");
    for (const key of Object.keys(sessionStorage))
      if (key.startsWith(demoStoragePrefix)) sessionStorage.removeItem(key);
  });
  it("requires the original tab, authenticates the new login, and keeps business state free of credentials", async () => {
    vi.stubGlobal("__LLM_DEMO__", true);
    const identities = await Promise.all(
      demoLogins.map(
        async (item) => (await demoDirectory().authenticate(item.key)).user
      )
    );
    const [admin, user, supplier, agent] = identities;
    expect(new Set(identities.map((u) => u.role)).size).toBe(4);
    const demo = createDemo({ strict: true });
    expect(() => offerCapacity(user.userId, true)).toThrow();
    offerCapacity(supplier.userId, true);
    loadBusinessDemo(demo);
    expect(
      demo.data.value.instances.some(
        (i) => i.host === "supplier-chat" && i.id === supplier.userId
      )
    ).toBe(true);
    const transport = createPreviewTransport(demo);
    const signal = new AbortController().signal;
    const send = (path: string, body?: Record<string, unknown>, caller?: TaskCaller) =>
      transport("", signal, path, body, caller);
    const policy = "/agents/east/offers";
    const { revision } = (await send(policy, undefined, admin)) as {
      revision: string;
    };
    await expect(
      send(policy, { revision, groups: ["default"] }, agent)
    ).rejects.toThrow();
    await expect(send("/keys", undefined, supplier)).rejects.toThrow();
    await send(policy, { revision, groups: ["default"] }, admin);
    const [, offer] = (await send("/enrollments/offers", undefined, agent)) as {
      id: string;
      revision: string;
    }[];
    const applicant = { userId: "joiner", displayName: "Joiner", role: "member" };
    const directory = demoDirectory();
    await directory.save(admin, { ...applicant, projectIds: ["messages"] });
    const existingKey = await directory.issueKey(admin, applicant.userId);
    const existing = (await directory.authenticate(existingKey)).user;
    const request = (await send(
      "/enrollments/request",
      { userId: applicant.userId, displayName: applicant.displayName },
      existing
    )) as { code: string; secret: string };
    await directory.save(
      admin,
      { ...applicant, projectIds: ["messages", "chat"] },
      applicant.userId
    );
    await expect(
      send(
        "/enrollments/confirm",
        { code: request.code, offer: offer.id, revision: offer.revision },
        agent
      )
    ).rejects.toMatchObject({ status: 409 });
    expect(
      await send(
        "/enrollments/status",
        { code: request.code, secret: request.secret },
        existing
      )
    ).toMatchObject({
      state: "pending"
    });
    const start = (await send("/enrollments/request", {
      userId: "dora",
      displayName: "Dora"
    })) as { code: string; secret: string };
    const confirm = {
      code: start.code,
      offer: offer.id,
      revision: offer.revision
    };
    await expect(send("/enrollments/confirm", confirm, user)).rejects.toThrow();
    await expect(
      send("/enrollments/confirm", { ...confirm, agentId: "other" }, agent)
    ).rejects.toThrow();
    expect(await send("/enrollments/confirm", confirm, agent)).toBeUndefined();
    await expect(send("/enrollments/confirm", confirm, agent)).rejects.toThrow();
    await expect(
      send("/enrollments/claim", {
        code: start.code,
        revision: offer.revision,
        secret: start.code
      })
    ).rejects.toThrow();
    expect(demoDirectory().containsUser("dora")).toBe(false);
    const claim = {
      code: start.code,
      secret: start.secret,
      revision: offer.revision
    };
    const { accessKey } = (await send("/enrollments/claim", claim)) as {
      accessKey: string;
    };
    await expect(send("/enrollments/claim", claim)).rejects.toThrow();
    const ref = demoDirectory().sessionReference(accessKey, "dora")!;
    expect(ref).not.toBe(accessKey);
    const reopened = new MockUserDirectorySource([], [], sessionStorage);
    const customer = (await reopened.authenticate(ref)).user;
    expect(customer.userId).toBe("dora");
    const { key, token } = issued.parse(
      await send(
        "/keys",
        {
          name: "CLI",
          authorization: demo.authorization(customer.userId),
          assignments: { DeepSeek: "direct" }
        },
        customer
      )
    );
    await demo
      .source(customer.userId, false, false)
      .stream(
        "deepseek-flash",
        [{ role: "user", content: "private-draft-813" }],
        signal,
        {},
        vi.fn(),
        undefined,
        key.keyId,
        "direct"
      );
    expect(demo.records.value.find((r) => r.userId === "dora")).toMatchObject({
      provider: expect.stringMatching(/^supplier-chat/),
      receiptVerified: true,
      terminalWritten: true,
      consumptionKeyId: key.keyId
    });
    window.dispatchEvent(new Event("pagehide"));
    const snapshot = JSON.stringify(Object.values(sessionStorage));
    for (const sensitive of [
      start.secret,
      start.code,
      accessKey,
      token,
      "private-draft-813"
    ])
      expect(snapshot).not.toContain(sensitive);
    demoDirectory().sessionReference(null);
    await expect(reopened.authenticate(ref)).rejects.toMatchObject({
      status: 401
    });
    const next = createDemo({ strict: true });
    loadBusinessDemo(next);
    const read = createPreviewTransport(next);
    expect(
      await read("", signal, "/customers?user=dora", undefined, agent)
    ).toMatchObject({
      total: 1,
      rows: [{ userId: "dora", usage: { completed: 1 } }]
    });
    await expect(
      read("", signal, "/customers?user=dora", undefined, customer)
    ).rejects.toThrow();
    await expect(read("", signal, "/enrollments/status", claim)).rejects.toThrow();

    const replace = vi.fn();
    vi.stubGlobal("location", { pathname: "/llm/agents", replace });
    vi.stubGlobal(
      "confirm",
      vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    );
    sessionStorage.setItem("unrelated", "kept");
    resetDemo();
    expect(replace).not.toHaveBeenCalled();
    expect(sessionStorage.getItem(demoStoragePrefix + "business")).toContain("dora");
    resetDemo();
    expect(replace).toHaveBeenCalledWith("/llm/login");
    window.dispatchEvent(new Event("pagehide"));
    expect(
      Object.keys(sessionStorage).filter((k) => k.startsWith("xa-mass.demo."))
    ).toEqual([]);
    expect(sessionStorage.getItem("unrelated")).toBe("kept");
  });
});
