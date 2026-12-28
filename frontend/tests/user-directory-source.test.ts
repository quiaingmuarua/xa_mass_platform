import { can, consoleHome, roles } from "@/access-policy";
import { afterEach, expect, it, vi } from "vitest";
import {
  ApiUserDirectorySource,
  MockUserDirectorySource,
  type UserDirectory,
  type UserDirectorySource
} from "@/user-directory-source";
import { accessKeyStorageKey, createConsoleIdentity } from "@/console-identity";
import { developmentRoles, developmentUsers } from "@/development-users";
import { TaskApiError } from "@/task-caller";
import { ADMIN, OPERATOR_A, devKey } from "./identity-fixture";

afterEach(() => vi.unstubAllGlobals());

it("explains a concurrent Worker grant edit without retrying the replacement", async () => {
  const fetcher = vi.fn().mockResolvedValue(new Response("{}", { status: 409 }));
  vi.stubGlobal("fetch", fetcher);
  await expect(
    new ApiUserDirectorySource().replaceWorkerGroups(
      ADMIN,
      "supplier",
      [],
      ["chat-workers"]
    )
  ).rejects.toThrow("Worker 授权已变化");
  expect(fetcher).toHaveBeenCalledOnce();
  expect(JSON.parse(fetcher.mock.calls[0][1].body)).toEqual({
    workerGroupIds: [],
    expectedWorkerGroupIds: ["chat-workers"]
  });
});

it("separates Worker grants from user edits, key changes and disabled groups", async () => {
  const mock = new MockUserDirectorySource();
  const id = "1002";
  const all = [...(await mock.providerGroups(ADMIN))];
  await expect(mock.replaceWorkerGroups(OPERATOR_A, id, all)).rejects.toThrow();
  await expect(mock.replaceWorkerGroups(ADMIN, ADMIN.userId, all)).rejects.toThrow();
  await expect(mock.replaceWorkerGroups(ADMIN, id, ["other"])).rejects.toThrow();
  await expect(mock.replaceWorkerGroups(ADMIN, id, all)).rejects.toThrow();
  await mock.setEnabled(ADMIN, id, false);
  await mock.save(
    ADMIN,
    { userId: id, displayName: "Supplier", role: "supplier", projectIds: [] },
    id
  );
  const user = await mock.replaceWorkerGroups(ADMIN, id, all);
  const changed = await mock.save(
    ADMIN,
    { ...user, displayName: "Supplier", projectIds: [], workerGroupIds: [] },
    id
  );
  expect(changed.workerGroupIds).toEqual(all);
  const key = await mock.issueKey(ADMIN, id);
  expect((await mock.authenticate(key)).user.workerGroupIds).toEqual(all);
  vi.spyOn(mock, "providerGroups").mockResolvedValue(["llm-host-managers"]);
  const reduced = await mock.replaceWorkerGroups(ADMIN, id, ["llm-host-managers"]);
  expect(reduced.workerProvider).toBe(true);
  await expect(mock.replaceWorkerGroups(ADMIN, id, all)).rejects.toThrow();
  await mock.replaceWorkerGroups(ADMIN, id, [], ["llm-host-managers"]);
  await expect(
    mock.replaceWorkerGroups(ADMIN, id, ["llm-host-managers"], ["llm-host-managers"])
  ).rejects.toThrow("Worker 授权已变更");
  expect((await mock.authenticate(key)).user).toMatchObject({
    workerProvider: false,
    workerGroupIds: []
  });
});

it("a stale directory read cannot remove a just-confirmed user", async () => {
  const mock = new MockUserDirectorySource();
  let resolve!: (value: UserDirectory) => void;
  let hold = false;
  const initial = await mock.load(devKey("1000"));
  const source: UserDirectorySource = {
    authenticate: (key) => mock.authenticate(key),
    createRole: (caller, input) => mock.createRole(caller, input),
    providerGroups: (caller) => mock.providerGroups(caller),
    replaceWorkerGroups: (caller, id, groups) =>
      mock.replaceWorkerGroups(caller, id, groups),
    load: (key) =>
      hold
        ? new Promise((done) => {
            resolve = done;
          })
        : mock.load(key),
    save: async (_caller, input) => ({ ...input, hasAccessKey: false }),
    issueKey: (caller, userId) => mock.issueKey(caller, userId),
    setEnabled: (caller, id, enabled) => mock.setEnabled(caller, id, enabled),
    clearKey: (caller, userId) => mock.clearKey(caller, userId)
  };
  const identity = createConsoleIdentity(undefined, [], source);
  await identity.login(devKey("1000"));
  hold = true;
  const read = identity.load(true);
  await identity.saveUser({
    userId: "userc",
    displayName: "C",
    role: "operator",
    projectIds: ["messages"]
  });
  await vi.waitFor(() => expect(resolve).toBeTypeOf("function"));
  resolve(initial);
  await read;
  expect(identity.users.some((entry) => entry.userId === "userc")).toBe(true);
});
function storage() {
  const values = new Map<string, string>();
  return {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => {
      values.set(key, value);
    },
    removeItem: (key: string) => {
      values.delete(key);
    }
  };
}
it("independent API clients authenticate by key and read the shared Server directory", async () => {
  const keys = new Map(
    developmentUsers.map((entry) => [devKey(entry.userId), entry.userId])
  );
  let users = developmentUsers.map((entry) => ({
    ...entry,
    projectIds: [...entry.projectIds],
    enabled: true,
    loginProviders: [] as string[],
    hasAccessKey: true
  }));
  const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
    const headers = (init?.headers ?? {}) as Record<string, string>;
    const actor = keys.get(String(headers.Authorization).replace(/^Bearer /, ""));
    if (!actor) return Response.json({ code: 18008 }, { status: 401 });
    if (url.endsWith("/access-key") && init?.method === "POST") {
      const userId = url.split("/").at(-2)!;
      const accessKey = "xak_" + "k".repeat(43);
      keys.set(accessKey, userId);
      users = users.map((entry) =>
        entry.userId === userId ? { ...entry, hasAccessKey: true } : entry
      );
      return Response.json({ userId, accessKey });
    }
    if (init?.method === "POST") {
      const user = {
        ...JSON.parse(String(init.body)),
        enabled: false,
        loginProviders: [],
        hasAccessKey: false
      };
      users.push(user);
      return Response.json(user);
    }
    if (init?.method === "PUT") {
      const grants = url.endsWith("/worker-groups");
      const userId = url.split("/").at(grants ? -2 : -1);
      const changed = {
        ...users.find((entry) => entry.userId === userId),
        ...JSON.parse(String(init.body))
      };
      if (grants) changed.workerProvider = changed.workerGroupIds.length > 0;
      users = users.map((entry) => (entry.userId === userId ? changed : entry));
      return Response.json(changed);
    }
    if (url.endsWith("/me")) {
      const user = users.find((entry) => entry.userId === actor)!;
      const role = developmentRoles.find((entry) => entry.id === user.role)!;
      return Response.json({
        userId: user.userId,
        displayName: user.displayName,
        role,
        projectIds: user.projectIds,
        workerGroupIds: user.workerGroupIds,
        workerProvider: user.workerProvider
      });
    }
    return Response.json(url.endsWith("roles") ? developmentRoles : users);
  });
  vi.stubGlobal("fetch", fetcher);
  const first = createConsoleIdentity(undefined, [], new ApiUserDirectorySource());
  expect(first.users).toEqual([]);
  expect(await first.load()).toBe(true);
  expect(first.current.value).toBeNull();
  await first.login(devKey("1000"));
  // Another browser links the user after the initial anonymous route and manual login.
  const target = users.find((entry) => entry.userId === "1001")!;
  const links = () =>
    first.users.find((entry) => entry.userId === target.userId)?.loginProviders;
  target.loginProviders = ["github"];
  expect(links()).toEqual([]);
  fetcher.mockClear();
  await Promise.all([first.load(true), first.load(true)]);
  expect(fetcher.mock.calls.filter(([url]) => url.endsWith("/users"))).toHaveLength(1);
  expect(links()).toEqual(["github"]);
  target.loginProviders = [];
  await first.load(true);
  expect(links()).toEqual([]);
  const user = {
    userId: "userc",
    displayName: "C",
    role: "operator" as const,
    projectIds: ["messages"],
    workerProvider: true,
    workerGroupIds: ["chat-workers"]
  };
  await first.saveUser(user);
  await first.replaceWorkerGroups("userc", user.workerGroupIds);
  const key = await first.issueAccessKey("userc");
  const tabStorage = storage();
  const second = createConsoleIdentity(tabStorage, [], new ApiUserDirectorySource());
  await second.login(key);
  expect(tabStorage.getItem(accessKeyStorageKey)).toBe(key);
  const refreshed = createConsoleIdentity(tabStorage, [], new ApiUserDirectorySource());
  await refreshed.load();
  expect(refreshed.requireCurrent()).toEqual(user);
  await first.saveUser(
    { ...user, displayName: "Renamed", projectIds: ["batch-checks"] },
    "userc"
  );
  await second.load(true);
  expect(second.current.value).toBeNull();
  expect(second.error.value).toMatch(/角色|权限/);
  second.logout();
  await second.login(key);
  expect(second.requireCurrent().displayName).toBe("Renamed");
  expect(second.requireCurrent().projectIds).toEqual(["batch-checks"]);
  const writes = fetcher.mock.calls.filter(([, init]) => init?.method);
  expect(writes.map(([url, init]) => [url, init!.method])).toEqual([
    ["/api/v1/users", "POST"],
    ["/api/v1/users/userc/worker-groups", "PUT"],
    ["/api/v1/users/userc/access-key", "POST"],
    ["/api/v1/users/userc", "PUT"]
  ]);
  expect(writes[3]![1]!.headers).toMatchObject({
    Authorization: `Bearer ${devKey("1000")}`
  });
  expect(JSON.parse(String(writes[3]![1]!.body))).not.toHaveProperty("userId");
  expect(JSON.parse(String(writes[3]![1]!.body))).not.toHaveProperty("workerProvider");
  expect(JSON.parse(String(writes[3]![1]!.body))).not.toHaveProperty("workerGroupIds");
  expect(JSON.parse(String(writes[1]![1]!.body))).toEqual({
    workerGroupIds: ["chat-workers"]
  });
  for (const [, init] of fetcher.mock.calls)
    expect(String(init?.body ?? "")).not.toContain("xak_");
});
it("does not substitute built-in Mock users on API failure and keeps 401 and 403 definite", async () => {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockResolvedValue(new Response("{}", { status: 503 }))
  );
  const restoring = storage();
  restoring.setItem(accessKeyStorageKey, devKey("1000"));
  const identity = createConsoleIdentity(restoring, [], new ApiUserDirectorySource());
  expect(await identity.load()).toBe(false);
  expect(identity.users).toEqual([]);
  expect(restoring.getItem(accessKeyStorageKey)).toBe(devKey("1000"));
  await expect(identity.login(devKey("1000"))).rejects.toMatchObject({ status: 503 });
  vi.stubGlobal(
    "fetch",
    vi.fn().mockResolvedValue(new Response("{}", { status: 401 }))
  );
  expect(await identity.load(true)).toBe(true);
  expect(identity.current.value).toBeNull();
  expect(restoring.getItem(accessKeyStorageKey)).toBeNull();
  vi.stubGlobal(
    "fetch",
    vi.fn().mockResolvedValue(new Response("{}", { status: 403 }))
  );
  await expect(
    new ApiUserDirectorySource().save(ADMIN, developmentUsers[1]!)
  ).rejects.toMatchObject({ status: 403 });
  await expect(
    new ApiUserDirectorySource().issueKey(ADMIN, "1001")
  ).rejects.toBeInstanceOf(TaskApiError);
});

const newRole = {
  id: "model-reader",
  label: "Model reader",
  permissions: ["chat.use"],
  home: "/llm/"
} as const;

it.each(["demotion", "permission removal"] as const)(
  "expires the old workspace before publishing a refreshed directory after %s",
  async (change) => {
    const tab = storage();
    const source = new MockUserDirectorySource();
    const identity = createConsoleIdentity(tab, [], source);
    await identity.login(devKey("1000"));
    const generation = identity.generation.value;
    const role =
      change === "demotion"
        ? developmentRoles[1]!
        : {
            ...developmentRoles[0]!,
            permissions: developmentRoles[0]!.permissions.filter(
              (p) => p !== "users.manage"
            )
          };
    vi.spyOn(source, "authenticate").mockResolvedValue({
      user: { ...developmentUsers[0]!, role: role.id },
      role
    });
    const directory = vi.spyOn(source, "load");
    await identity.load(true);
    expect(directory).not.toHaveBeenCalled();
    expect(can(identity.current.value, "users.manage")).toBe(false);
    expect(identity.current.value).toBeNull();
    expect(identity.generation.value).toBe(generation + 1);
    expect(identity.users).toHaveLength(0);
    expect(Object.keys(roles)).toHaveLength(0);
    expect(tab.getItem(accessKeyStorageKey)).toBeNull();
  }
);

it.each(["createRole", "save", "issueKey", "clearKey"] as const)(
  "clears the current login and directory when %s returns 401",
  async (method) => {
    const tab = storage();
    const source = new MockUserDirectorySource();
    const identity = createConsoleIdentity(tab, [], source);
    await identity.login(devKey("1000"));
    const generation = identity.generation.value;
    vi.spyOn(source, method).mockRejectedValue(new TaskApiError(401, "revoked"));
    const write = {
      createRole: () => identity.createRole(newRole),
      save: () => identity.saveUser(developmentUsers[1]!, "1001"),
      issueKey: () => identity.issueAccessKey("1001"),
      clearKey: () => identity.clearAccessKey("1001")
    };
    await expect(write[method]()).rejects.toMatchObject({ status: 401 });
    expect(identity.current.value).toBeNull();
    expect(identity.generation.value).toBe(generation + 1);
    expect(identity.users).toHaveLength(0);
    expect(Object.keys(roles)).toHaveLength(0);
    expect(tab.getItem(accessKeyStorageKey)).toBeNull();
  }
);

it("preserves a later login on a late 401 and keeps 403 and 409 local to the operation", async () => {
  const tab = storage();
  const source = new MockUserDirectorySource();
  const identity = createConsoleIdentity(tab, [], source);
  await identity.login(devKey("1000"));
  let reject!: (e: Error) => void;
  const create = vi.spyOn(source, "createRole").mockImplementationOnce(
    () =>
      new Promise((_, rejectRequest) => {
        reject = rejectRequest;
      })
  );
  const pending = identity.createRole(newRole);
  identity.logout();
  await identity.login(devKey("1000"));
  const current = identity.requireCurrent();
  const generation = identity.generation.value;
  reject(new TaskApiError(401, "old key"));
  await expect(pending).rejects.toMatchObject({ status: 401 });
  for (const status of [403, 409]) {
    create.mockRejectedValueOnce(new TaskApiError(status, "denied"));
    await expect(identity.createRole(newRole)).rejects.toMatchObject({ status });
  }
  expect(identity.requireCurrent()).toBe(current);
  expect(identity.generation.value).toBe(generation);
  expect(identity.users.length).toBeGreaterThan(1);
  expect(tab.getItem(accessKeyStorageKey)).toBe(devKey("1000"));
});

it("loads only the authenticated snapshot for arbitrary role IDs and forgets the previous directory", async () => {
  const fetcher = vi.fn(async () =>
    Response.json({
      userId: "userc",
      displayName: "C",
      role: {
        id: "other-lead",
        label: "Other",
        permissions: ["chat.use", "chat.members.create"],
        taskScope: "own",
        projectScope: "assigned",
        home: "/llm/"
      },
      projectIds: ["chat"],
      workerProvider: false
    })
  );
  vi.stubGlobal("fetch", fetcher);
  const identity = createConsoleIdentity(undefined, [], new ApiUserDirectorySource());
  await identity.login(devKey("1000"));
  expect(fetcher.mock.calls).toHaveLength(1);
  expect(Object.keys(roles)).toEqual(["other-lead"]);
  expect(can(identity.requireCurrent(), "chat.members.create")).toBe(true);
  expect(can(identity.requireCurrent(), "platform.use")).toBe(false);
  expect(consoleHome(identity.requireCurrent())).toBe("/llm/");
  identity.logout();
  expect(Object.keys(roles)).toHaveLength(0);
});
it("adds and assigns a read-only role without granting Task access", async () => {
  const source = new MockUserDirectorySource();
  const identity = createConsoleIdentity(undefined, [], source);
  await identity.login(devKey("1000"));
  const role = await identity.createRole({
    id: "ops-read",
    label: "Observer",
    permissions: ["runtime.view"],
    home: "/runtime/workers"
  });
  expect(role.permissions).toEqual(["runtime.view", "console.view"]);
  await identity.saveUser({
    userId: "ops1",
    displayName: "Read",
    role: role.id,
    projectIds: []
  });
  const key = await identity.issueAccessKey("ops1");
  identity.logout();
  await identity.login(key);
  expect(identity.users.map((user) => user.userId)).toEqual(["ops1"]);
  expect(consoleHome(identity.requireCurrent())).toBe("/runtime/workers");
  expect(can(identity.requireCurrent(), "platform.use")).toBe(false);
  await expect(
    identity.createRole({
      id: "another",
      label: "Another",
      permissions: ["runtime.view"],
      home: "/runtime/workers"
    })
  ).rejects.toThrow();
});
