import { MockUserDirectorySource } from "@/user-directory-source";
import { ADMIN, devKey, OPERATOR_A } from "./identity-fixture";
import { consoleIdentity } from "@/console-identity";
import { developmentRoles } from "@/development-users";
import taskWireFixture from "./fixtures/server-task-view.json";
import { taskViewSchema } from "@/runtime-viewer/schemas";
import { afterEach, expect, it, vi } from "vitest";
import { computed } from "vue";
import { createProjectSource, type ProjectSource } from "@/task-management/projects";
import { createProjectWorkspace } from "@/task-management/workspace";
import { task } from "./fixtures";
afterEach(() => vi.unstubAllGlobals());
it("raw previews retain old snapshots on failure and discard cross-task late responses", async () => {
  let release!: (value: unknown) => void;
  const current = {
    results: [
      {
        messageId: "b",
        item: null,
        result: { status: "succeeded", opaqueResultPayload: "原文\n" }
      }
    ],
    truncated: true
  };
  const source = {
    results: vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            release = resolve;
          })
      )
      .mockResolvedValueOnce(current)
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  const old = workspace.loadResults("p", "a");
  await workspace.loadResults("p", "b");
  release({ results: [], truncated: false });
  await old;
  expect(workspace.results.value.value).toEqual(current);
  const time = workspace.results.value.readAt;
  vi.mocked(source.results).mockRejectedValueOnce(new Error("offline"));
  await workspace.loadResults("p", "b");
  expect(workspace.results.value.stale).toBe(true);
  expect(workspace.results.value.readAt).toBe(time);
  expect(workspace.results.value.value).toEqual(current);
  workspace.dispose();
});
it("first asynchronous loads notify computed list and Group consumers", async () => {
  const source = {
    tasks: vi.fn().mockResolvedValue({
      projectId: "p",
      truncated: false,
      tasks: [
        {
          taskId: "one",
          createdAtMillis: 1,
          retention: null,
          scoreBand: null,
          task: null
        }
      ]
    }),
    groups: vi.fn().mockResolvedValue([
      {
        workerGroupId: "g",
        workerGroup: null,
        matching: { pools: [], functions: [{ name: "workerId", poolName: null }] }
      }
    ])
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  const count = computed(() => workspace.windows.p?.value?.tasks.length ?? 0);
  const groups = computed(() => workspace.groups.p?.value?.length ?? 0);
  const pending = Promise.all([workspace.loadTasks("p"), workspace.loadGroups("p")]);
  expect(count.value).toBe(0);
  expect(groups.value).toBe(0);
  await pending;
  expect(count.value).toBe(1);
  expect(groups.value).toBe(1);
});
it("reads startup Projects and complete backend-shaped TaskViews with null projections", async () => {
  const descriptor = {
    ...task("t", "g"),
    projectId: "p",
    name: "named",
    metadata: { scenario: "test" }
  };
  const fetcher = vi
    .fn()
    .mockResolvedValueOnce(
      new Response(JSON.stringify([{ projectId: "p", workerGroupIds: ["g"] }]))
    )
    .mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          projectId: "p",
          truncated: true,
          tasks: [
            {
              taskId: "t",
              createdAtMillis: 12,
              task: descriptor,
              retention: null,
              scoreBand: "pre_review"
            },
            {
              taskId: "missing",
              createdAtMillis: 10,
              task: null,
              retention: null,
              scoreBand: null
            }
          ]
        })
      )
    );
  vi.stubGlobal("fetch", fetcher);
  const source = createProjectSource("/api", "api", ADMIN);
  expect(await source.list()).toHaveLength(1);
  fetcher.mockResolvedValueOnce(
    new Response(JSON.stringify({ t: { total: 2, countsByTag: { "1": 2 } } }))
  );
  expect((await source.tasks("p")).tasks[0]?.task).toEqual(descriptor);
  expect(fetcher.mock.calls.map((call) => call[0])).toEqual([
    "/api/v1/projects",
    "/api/v1/projects/p/tasks?limit=100",
    "/api/v1/projects/p/tasks:stats"
  ]);
});
it("Mock has a consistent directory and no service requests", async () => {
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  const source = createProjectSource(
    "/api",
    "mock",
    ADMIN,
    new MockUserDirectorySource()
  );
  const projects = await source.list();
  expect(projects.map((project) => project.projectId)).toEqual(
    expect.arrayContaining(["messages", "batch-checks"])
  );
  expect(projects.filter((p) => p.agentEnrollment).map((p) => p.projectId)).toEqual([
    "chat"
  ]);
  for (const project of projects) {
    const result = await source.tasks(project.projectId);
    expect(result.tasks.every((row) => row.task?.projectId === project.projectId)).toBe(
      true
    );
    const groups = await source.groups(project.projectId);
    expect(groups.map((group) => group.workerGroupId)).toEqual(project.workerGroupIds);
    for (const row of result.tasks)
      expect(await source.task(project.projectId, row.taskId)).toEqual(row);
  }
  expect(fetcher).not.toHaveBeenCalled();
});
it("late detail responses cannot overwrite another task; refresh failure retains snapshot and time", async () => {
  let resolveOld!: (value: unknown) => void;
  const current = {
    taskId: "new",
    task: null,
    createdAtMillis: 2,
    retention: null,
    scoreBand: null
  };
  const source = {
    task: vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveOld = resolve;
          })
      )
      .mockResolvedValueOnce(current)
      .mockRejectedValueOnce(new Error("unavailable"))
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  const first = workspace.loadDetail("p", "old");
  await workspace.loadDetail("p", "new");
  const readAt = workspace.detail.value.readAt;
  resolveOld({ ...current, taskId: "old" });
  await first;
  expect(workspace.detail.value.value?.taskId).toBe("new");
  await workspace.loadDetail("p", "new");
  expect(workspace.detail.value).toMatchObject({
    value: current,
    readAt,
    stale: true,
    error: "unavailable"
  });
  workspace.dispose();
});
it("failed task reads do not erase the directory or Group capabilities", async () => {
  const source = {
    list: vi.fn().mockResolvedValue([{ projectId: "p", workerGroupIds: ["g"] }]),
    tasks: vi.fn().mockRejectedValue(new Error("bad Task response")),
    groups: vi.fn().mockResolvedValue([])
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  await workspace.loadDirectory();
  await Promise.all([workspace.loadTasks("p"), workspace.loadGroups("p")]);
  expect(workspace.directory.value?.[0]?.projectId).toBe("p");
  expect(workspace.groups.p?.stale).toBe(false);
  expect(workspace.windows.p?.error).toBe("bad Task response");
  workspace.dispose();
});

it("reads the current Mock grants for discovery and refuses revoked and unknown Groups alike", async () => {
  const directory = new MockUserDirectorySource();
  const source = createProjectSource("/api", "mock", OPERATOR_A, directory);
  expect((await source.list()).map((p) => p.projectId)).toEqual([
    "batch-checks",
    "messages"
  ]);
  await directory.save(
    ADMIN,
    { ...OPERATOR_A, displayName: "A", projectIds: ["scenario-workers"] },
    OPERATOR_A.userId
  );
  const groups = await source.groups("scenario-workers");
  expect(groups.some((g) => g.workerGroup?.eventCodes.length)).toBe(true);
  await directory.save(
    ADMIN,
    { ...OPERATOR_A, displayName: "A", projectIds: [] },
    OPERATOR_A.userId
  );
  expect(
    (await directory.authenticate(devKey(OPERATOR_A.userId))).role.permissions
  ).toEqual([]);
  await expect(source.list()).rejects.toMatchObject({ status: 403 });
  for (const id of ["scenario-workers", "unknown"])
    await expect(source.groups(id)).rejects.toMatchObject({ status: 403 });
});

it("separates project observations, platform observations and task ownership in Mock", async () => {
  const projects = ["scenario-workers"];
  const local = { userId: "local", role: "admin" };
  const reader = { userId: "reader", role: "viewer" };
  const directory = new MockUserDirectorySource(
    [local, reader, OPERATOR_A].map(({ userId, role }) => ({
      userId,
      role,
      displayName: userId,
      projectIds: projects
    })),
    [
      ...developmentRoles.filter((role) => role.id === "admin"),
      ...["viewer", "member"].map((id) => ({
        id,
        label: id,
        permissions:
          id === "viewer" ? (["runtime.view"] as const) : (["platform.use"] as const),
        projectScope: "assigned" as const,
        taskScope: "own" as const,
        home: "/runtime/workers"
      }))
    ],
    undefined,
    { [OPERATOR_A.userId]: ["runtime.view"] }
  );
  const admin = createProjectSource("/api", "mock", local, directory);
  expect((await admin.list()).map((p) => p.projectId)).toEqual(projects);
  const groups = await admin.groups("scenario-workers");
  expect(groups.some((g) => g.matching.functions.length)).toBe(true);
  expect(groups.every((g) => g.workerGroup === null)).toBe(true);
  const ops = createProjectSource("/api", "mock", OPERATOR_A, directory);
  expect((await ops.list()).find((p) => p.projectId === "chat")).toBeDefined();
  expect((await ops.list()).some((p) => p.agentEnrollment)).toBe(false);
  expect((await ops.groups("pool-validation")).some((g) => g.workerGroup)).toBe(true);
  await expect(ops.tasks("pool-validation")).rejects.toMatchObject({ status: 403 });
  const fleet = createProjectSource("/api", "mock", reader, directory);
  await expect(fleet.list()).rejects.toMatchObject({ status: 403 });
  await expect(fleet.groups("scenario-workers")).rejects.toMatchObject({ status: 403 });
});

it("discards denied HTTP snapshots but preserves a stale Group preview on a transient error", async () => {
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  const workspace = createProjectWorkspace(createProjectSource("/api", "api", ADMIN));
  fetcher.mockResolvedValueOnce(
    Response.json([{ projectId: "p", workerGroupIds: [] }])
  );
  await workspace.loadDirectory();
  fetcher.mockResolvedValueOnce(Response.json([]));
  await workspace.loadGroups("p");
  fetcher.mockResolvedValueOnce(new Response(null, { status: 503 }));
  await workspace.loadGroups("p");
  expect(workspace.groups.p).toMatchObject({ stale: true, value: [] });
  fetcher.mockImplementation(() => new Response(null, { status: 403 }));
  await workspace.loadGroups("p");
  expect(workspace.groups.p?.value).toBeUndefined();
  expect(workspace.groups.p?.readAt).toBeUndefined();
  expect(workspace.groups.p?.stale).toBe(false);
  await workspace.loadDirectory();
  expect(workspace.directory.value).toBeUndefined();
  expect(workspace.directory.stale).toBe(false);
  expect(workspace.directory.error).toContain("403");
  expect(fetcher).toHaveBeenCalledTimes(5);
  workspace.dispose();
});

it("drops cached directory and Group details on logout even if an old refresh arrives late", async () => {
  await consoleIdentity.login(devKey("1000"));
  let release!: (rows: unknown[]) => void;
  const source = {
    list: vi.fn().mockResolvedValue([{ projectId: "p", workerGroupIds: [] }]),
    groups: vi
      .fn()
      .mockResolvedValueOnce([])
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            release = resolve;
          })
      )
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  await workspace.loadDirectory();
  await workspace.loadGroups("p");
  const pending = workspace.loadGroups("p");
  consoleIdentity.logout();
  release([{ workerGroupId: "old" }]);
  await pending;
  expect(workspace.directory.value).toBeUndefined();
  expect(workspace.groups.p).toBeUndefined();
  workspace.dispose();
});

it("accepts the exact DTO fixture asserted by the Server serializer", () => {
  expect(taskViewSchema.parse(taskWireFixture)).toEqual(taskWireFixture);
  expect(() => taskViewSchema.parse({ ...taskWireFixture, unknown: true })).toThrow();
});

it("a pre-mutation read cannot make an invalidated snapshot fresh again", async () => {
  const current = {
    taskId: "rpc",
    task: null,
    createdAtMillis: 2,
    retention: null,
    scoreBand: null
  };
  let release!: (value: unknown) => void;
  const source = {
    task: vi
      .fn()
      .mockResolvedValueOnce(current)
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            release = resolve;
          })
      )
  } as unknown as ProjectSource;
  const workspace = createProjectWorkspace(source);
  await workspace.loadDetail("p", "rpc");
  const time = workspace.detail.value.readAt;
  const old = workspace.loadDetail("p", "rpc");
  workspace.invalidateDetail();
  release({ ...current, createdAtMillis: 999 });
  await old;
  expect(workspace.detail.value).toMatchObject({
    value: current,
    readAt: time,
    stale: true,
    loading: false
  });
});
