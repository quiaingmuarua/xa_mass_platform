import { createApp, nextTick } from "vue";
import ElementPlus from "element-plus";
import { afterEach, expect, it, vi } from "vitest";
import { consoleIdentity, consoleUserSource } from "@/console-identity";
import { developmentRoles, developmentUsers } from "@/development-users";
import UserManagementView from "@/views/UserManagementView.vue";
import { createTaskSession, taskSessionKey } from "@/task-workbench/session";
import { createProjectSource, ProjectRequestError } from "@/task-management/projects";
import { MockUserDirectorySource } from "@/user-directory-source";
import { ADMIN, devKey } from "./identity-fixture";

afterEach(() => {
  consoleIdentity.logout();
  vi.restoreAllMocks();
});

async function mountDirectory() {
  await consoleIdentity.login(devKey("1000"));
  vi.spyOn(consoleUserSource, "load").mockResolvedValue({
    roles: [
      ...developmentRoles,
      {
        id: "agent-reader",
        label: "客户只读",
        permissions: ["chat.customers.view"],
        projectScope: "assigned",
        taskScope: "own",
        home: "/llm/customers"
      }
    ],
    users: [
      ...developmentUsers,
      {
        userId: "local",
        displayName: "Local",
        role: "admin",
        enabled: true,
        allProjects: false,
        projectIds: ["messages"],
        effectivePermissions: [
          "console.view",
          "projects.manage",
          "messages.use",
          "chat.use",
          "chat.members.create",
          "batch-checks.tasks"
        ]
      },
      {
        userId: "reader",
        displayName: "Reader",
        role: "agent-reader",
        projectIds: ["chat"]
      }
    ]
  });
  await consoleIdentity.loadDirectory(true);
  const host = document.createElement("div");
  document.body.append(host);
  const app = createApp(UserManagementView).use(ElementPlus);
  if (!(consoleUserSource instanceof MockUserDirectorySource))
    throw new Error("Expected a Mock directory");
  const source = createProjectSource("/api", "mock", ADMIN, consoleUserSource);
  const list = vi.spyOn(source, "list");
  const session = createTaskSession(source, { prepareTask: vi.fn() }, "mock");
  await session.ensureDirectory();
  app.provide(taskSessionKey, session);
  app.mount(host);
  await nextTick();
  return {
    host,
    list,
    session,
    close: () => {
      app.unmount();
      session.dispose();
      host.remove();
    }
  };
}

it("reuses the Console project list and blocks scoped edits after access is withdrawn until a successful retry", async () => {
  const { host, list, session, close } = await mountDirectory();
  try {
    const button = (name: string) =>
      [...host.querySelectorAll("button")].find((b) => b.textContent?.trim() === name);
    expect(list).toHaveBeenCalledOnce();
    list.mockRejectedValueOnce(new ProjectRequestError(403));
    button("刷新用户")!.click();
    await vi.waitFor(() =>
      expect(host.textContent).toContain("Project 请求失败 (403)")
    );
    expect(session.directory.value).toBeUndefined();
    expect(list).toHaveBeenCalledTimes(2);
    const edit = () =>
      host.querySelector<HTMLButtonElement>('[aria-label="编辑用户 local"]')!.click();
    edit();
    const save = () =>
      document.querySelector<HTMLButtonElement>('button[form="console-user-form"]');
    await vi.waitFor(() => expect(save()?.disabled).toBe(true));
    button("取消")!.click();
    await vi.waitFor(() => expect(save()).toBeNull());
    button("重试 Project 目录")!.click();
    await vi.waitFor(() => expect(session.directory.value).toBeDefined());
    edit();
    await vi.waitFor(() => expect(save()?.disabled).toBe(false));
    expect(list).toHaveBeenCalledTimes(3);
  } finally {
    close();
  }
});

it("shows the saved administrator's usable Project permissions, including the correct count", async () => {
  const { host, close } = await mountDirectory();
  try {
    host.querySelector<HTMLButtonElement>('[aria-label="编辑用户 local"]')!.click();
    await vi.waitFor(() => {
      const details = document.querySelector(".permission-details")?.textContent;
      expect(details).toContain("3 项");
      expect(details).toContain("Console 入口 · 项目管理 · 消息任务");
      expect(details).not.toMatch(/批量检查|开通成员|使用模型/);
    });
    const saved = document.querySelector(".permission-details")!;
    const full = saved.parentElement!.querySelector<HTMLInputElement>(
      'input[type="checkbox"]'
    )!;
    full.click();
    await nextTick();
    expect(full.checked).toBe(true);
    expect(saved.textContent).toContain("3 项");
    expect(saved.textContent).not.toMatch(/批量检查|开通成员|使用模型/);
  } finally {
    close();
  }
});

it("keeps advanced presets and role creation accessible outside the four daily roles", async () => {
  const { host, close } = await mountDirectory();
  try {
    const button = (name: string) =>
      [...host.querySelectorAll("button")].find(
        (b) => (b.getAttribute("aria-label") ?? b.textContent?.trim()) === name
      );
    button("角色管理")!.click();
    await nextTick();
    await vi.waitFor(() => expect(host.textContent).toContain("普通成员"));
    for (const preset of developmentRoles)
      expect(host.textContent).toContain(preset.label);
    expect(host.textContent).not.toContain("客户只读");
    expect(button("新增角色")).toBeUndefined();
    button("高级角色")!.click();
    await vi.waitFor(() => expect(host.textContent).toContain("客户只读"));
    expect(host.textContent).toContain("查看所属客户消费");
    expect(button("新增角色")).toBeDefined();
    button("常用角色")!.click();
    await vi.waitFor(() => expect(host.textContent).not.toContain("客户只读"));
    expect(button("新增角色")).toBeUndefined();
    expect(consoleUserSource.load).toHaveBeenCalledOnce();
  } finally {
    close();
  }
});
