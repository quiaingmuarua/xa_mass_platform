import { z } from "zod";
import {
  authenticate,
  role,
  roleId,
  userId,
  type AuthenticatedUser
} from "./current-user";
import {
  type RoleDefinition,
  type Permission,
  isRole,
  type NewRole
} from "@/access-policy";
import { bearerHeaders, isAccessKey } from "@/access-session";
import {
  developmentAccessKey,
  developmentRoles,
  developmentUsers,
  type ConsoleUser
} from "@/development-users";
import {
  callerHeaders,
  HttpOriginError,
  requireCaller,
  TaskApiError,
  type TaskCaller
} from "@/task-caller";
import { normalizeTaskUserId } from "@/task-user-id";

export interface UserDirectory {
  roles: readonly RoleDefinition[];
  users: readonly ConsoleUser[];
}
export type { AuthenticatedUser } from "./current-user";
export interface UserDirectorySource {
  /** Resolves the key's directory record; a rejected key is a 401 TaskApiError. */
  authenticate(accessKey: string): Promise<AuthenticatedUser>;
  load(accessKey: string): Promise<UserDirectory>;
  providerGroups(caller: TaskCaller): Promise<readonly string[]>;
  replaceWorkerGroups(
    caller: TaskCaller,
    userId: string,
    workerGroupIds: string[],
    expectedWorkerGroupIds?: string[]
  ): Promise<ConsoleUser>;
  createRole(caller: TaskCaller, input: NewRole): Promise<RoleDefinition>;
  save(
    caller: TaskCaller,
    user: ConsoleUser,
    existingUserId?: string
  ): Promise<ConsoleUser>;
  /** Returns the only copy of the new key. */
  issueKey(caller: TaskCaller, userId: string): Promise<string>;
  clearKey(caller: TaskCaller, userId: string): Promise<ConsoleUser>;
}
const user = z
  .object({
    userId,
    displayName: z.string().min(1).max(80),
    role: roleId,
    projectIds: z.array(z.string().min(1)).max(100),
    workerGroupIds: z.array(z.string().min(1)).max(100).optional(),
    workerProvider: z.boolean().default(false),
    hasAccessKey: z.boolean()
  })
  .strict();
const issued = z.object({ userId, accessKey: z.string().refine(isAccessKey) }).strict();

export class ApiUserDirectorySource implements UserDirectorySource {
  private async request(path: string, options: RequestInit) {
    const response = await fetch("/api/v1/" + path, {
      signal: AbortSignal.timeout(10000),
      ...options
    });
    if (!response.ok) {
      if (response.status === 403) await HttpOriginError.checkDenied(response);
      if (response.status === 409 && path.endsWith("/worker-groups"))
        throw new TaskApiError(409, "Worker 授权已变化，请核对最新分组后再保存。");
      throw new TaskApiError(
        response.status,
        response.status === 401
          ? "访问密钥无效或已被清除"
          : response.status === 403
            ? "当前用户没有用户管理权限"
            : response.status === 409
              ? "角色 ID 不可用、目录只读或目录已被外部修改，请刷新核对"
              : `用户目录请求失败 (${response.status})，请检查 userId、角色及 Project，或刷新列表核对。`
      );
    }
    return response.json();
  }
  authenticate = authenticate;
  async load(accessKey: string): Promise<UserDirectory> {
    const headers = bearerHeaders(accessKey);
    const [roles, users] = await Promise.all([
      this.request("roles", { headers }),
      this.request("users", { headers })
    ]);
    const definitions = z.array(role).parse(roles);
    const ids = new Set(definitions.map((entry) => entry.id));
    if (ids.size !== definitions.length || !ids.has("admin") || !ids.has("operator"))
      throw new Error("角色目录不完整");
    const entries = z.array(user).parse(users);
    if (entries.some((entry) => !ids.has(entry.role)))
      throw new Error("存在未声明的用户角色");
    if (new Set(entries.map((entry) => entry.userId)).size !== entries.length)
      throw new Error("用户目录包含重复 userId");
    return { roles: definitions, users: entries };
  }
  private async write<T>(
    caller: TaskCaller,
    path: string,
    method: string,
    schema: z.ZodType<T>,
    body?: unknown
  ) {
    try {
      return schema.parse(
        await this.request(path, {
          method,
          headers: {
            ...(body === undefined ? {} : { "Content-Type": "application/json" }),
            ...callerHeaders(caller)
          },
          ...(body === undefined ? {} : { body: JSON.stringify(body) })
        })
      );
    } catch (error) {
      if (error instanceof TaskApiError || error instanceof HttpOriginError)
        throw error;
      throw new Error("保存结果未确认，请刷新用户列表核对。", { cause: error });
    }
  }
  async createRole(caller: TaskCaller, input: NewRole) {
    return this.write(caller, "roles", "POST", role, input);
  }
  async save(caller: TaskCaller, input: ConsoleUser, existingUserId?: string) {
    const { userId, displayName, role, projectIds } = input;
    return this.write(
      caller,
      existingUserId === undefined
        ? "users"
        : "users/" + encodeURIComponent(existingUserId),
      existingUserId === undefined ? "POST" : "PUT",
      user,
      existingUserId === undefined
        ? { userId, displayName, role, projectIds }
        : { displayName, role, projectIds }
    );
  }
  async providerGroups(caller: TaskCaller) {
    return z
      .array(z.string().min(1))
      .parse(
        await this.request("worker-provider-groups", { headers: callerHeaders(caller) })
      );
  }
  async replaceWorkerGroups(
    caller: TaskCaller,
    userId: string,
    workerGroupIds: string[],
    expectedWorkerGroupIds?: string[]
  ) {
    return this.write(
      caller,
      "users/" + encodeURIComponent(userId) + "/worker-groups",
      "PUT",
      user,
      { workerGroupIds, expectedWorkerGroupIds }
    );
  }
  async issueKey(caller: TaskCaller, target: string) {
    const value = await this.write(
      caller,
      `users/${encodeURIComponent(target)}/access-key`,
      "POST",
      issued
    );
    return value.accessKey;
  }
  async clearKey(caller: TaskCaller, target: string) {
    return this.write(
      caller,
      `users/${encodeURIComponent(target)}/access-key`,
      "DELETE",
      user
    );
  }
}

function randomAccessKey() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return (
    "xak_" +
    btoa(String.fromCharCode(...bytes))
      .replace(/\+/g, "-")
      .replace(/\//g, "_")
      .replace(/=+$/, "")
  );
}

/** App-lifetime simulation of the Server directory; no browser persistence. */
export class MockUserDirectorySource implements UserDirectorySource {
  private users: ConsoleUser[];
  private readonly roles: RoleDefinition[];
  /** userId -> current key. Built-in users start with their public development keys. */
  private readonly keys = new Map<string, string>();
  containsUser(userId: string) {
    return this.users.some((user) => user.userId === userId);
  }
  constructor(initialUsers = developmentUsers, roles = developmentRoles) {
    this.roles = roles.map((role) =>
      Object.freeze({ ...role, permissions: Object.freeze([...role.permissions]) })
    );
    for (const entry of initialUsers)
      this.keys.set(entry.userId, developmentAccessKey(entry.userId));
    this.users = initialUsers.map((entry) => this.freeze(entry));
  }
  private freeze(entry: ConsoleUser): ConsoleUser {
    return Object.freeze({
      userId: entry.userId,
      displayName: entry.displayName,
      role: entry.role,
      projectIds: Object.freeze([...entry.projectIds]),
      workerGroupIds: Object.freeze([...(entry.workerGroupIds ?? [])]),
      workerProvider: Boolean(entry.workerGroupIds?.length),
      hasAccessKey: this.keys.has(entry.userId)
    });
  }
  resolveCaller(
    declared: TaskCaller,
    projectId?: string,
    permission?: Permission
  ): TaskCaller {
    const caller = requireCaller(declared);
    const user = this.users.find((user) => user.userId === caller.userId);
    const role = this.roles.find((role) => role.id === user?.role);
    if (!user || !role || user.role !== caller.role)
      throw new TaskApiError(403, "用户不存在或角色已在用户目录中变化");
    if (
      projectId &&
      role.projectScope === "assigned" &&
      !user.projectIds.includes(projectId)
    )
      throw new TaskApiError(403, "当前用户未获授权访问此 Project");
    if (permission && !role.permissions.includes(permission))
      throw new TaskApiError(403, "当前用户没有此操作权限");
    return Object.freeze({ userId: user.userId, role: user.role, access: role });
  }
  async authenticate(accessKey: string): Promise<AuthenticatedUser> {
    const userId = [...this.keys].find(([, key]) => key === accessKey)?.[0];
    const user = this.users.find((entry) => entry.userId === userId);
    const role = this.roles.find((entry) => entry.id === user?.role);
    if (!isAccessKey(accessKey) || !user || !role)
      throw new TaskApiError(401, "访问密钥无效或已被清除");
    return { user: { ...user, projectIds: [...user.projectIds] }, role };
  }
  /** Mock-internal read used by other Mock sources and fixtures; the API equivalent requires a key. */
  snapshot(): UserDirectory {
    return {
      roles: this.roles,
      users: this.users.map((entry) => ({
        ...entry,
        projectIds: [...entry.projectIds]
      }))
    };
  }
  async load(accessKey: string): Promise<UserDirectory> {
    const identity = await this.authenticate(accessKey);
    if (!identity.role.permissions.includes("users.manage"))
      throw new TaskApiError(403, "无用户管理权限");
    return this.snapshot();
  }
  async createRole(caller: TaskCaller, input: NewRole): Promise<RoleDefinition> {
    this.resolveCaller(caller, undefined, "users.manage");
    if (caller.role !== "admin")
      throw new TaskApiError(403, "只有平台管理员可以新增角色");
    if (!isRole(input.id) || this.roles.some((r) => r.id === input.id))
      throw new Error("角色 ID 无效或已存在");
    const permissions = [...input.permissions];
    if (
      !permissions.length ||
      permissions.some(
        (p) => !["chat.use", "chat.members.create", "runtime.view"].includes(p)
      ) ||
      (permissions.includes("chat.members.create") && !permissions.includes("chat.use"))
    )
      throw new Error("角色能力组合无效");
    if (permissions.includes("runtime.view")) permissions.push("console.view");
    const created: RoleDefinition = {
      ...input,
      permissions,
      taskScope: "own",
      projectScope: "assigned"
    };
    this.roles.push(created);
    return created;
  }
  private target(caller: TaskCaller, userId: string) {
    caller = this.resolveCaller(caller, undefined, "users.manage");
    if (!this.users.some((entry) => entry.userId === userId))
      throw new Error("用户不存在");
    if (userId === caller.userId) throw new Error("请使用其他管理员修改当前登录用户");
  }
  private replace(userId: string) {
    const saved = this.freeze(this.users.find((entry) => entry.userId === userId)!);
    this.users = this.users.map((entry) => (entry.userId === userId ? saved : entry));
    return saved;
  }
  async save(caller: TaskCaller, input: ConsoleUser, existingUserId?: string) {
    caller = this.resolveCaller(caller, undefined, "users.manage");
    const userId = normalizeTaskUserId(input.userId);
    const displayName = input.displayName.trim();
    if (!displayName || displayName.length > 80 || !isRole(input.role))
      throw new Error("用户名称或角色无效");
    if (
      existingUserId === undefined &&
      this.users.some((entry) => entry.userId === userId)
    )
      throw new Error("userId 已存在");
    if (
      existingUserId !== undefined &&
      !this.users.some((entry) => entry.userId === existingUserId)
    )
      throw new Error("用户不存在");
    if (existingUserId !== undefined && userId !== existingUserId)
      throw new Error("已创建用户的 userId 不能修改");
    if (existingUserId === caller.userId)
      throw new Error("请使用其他管理员修改当前登录用户");
    const definition = this.roles.find((r) => r.id === input.role);
    const prior = this.users.find((u) => u.userId === existingUserId);
    if (!definition) throw new Error("未声明的角色");
    if (!definition.permissions.includes("platform.use")) {
      const expected = definition.permissions.includes("chat.use") ? ["chat"] : [];
      if (
        caller.role !== "admin" ||
        prior?.workerGroupIds?.length ||
        JSON.stringify(input.projectIds) !== JSON.stringify(expected)
      )
        throw new Error("角色授权范围不正确");
    }
    if (
      prior?.hasAccessKey &&
      prior.role !== input.role &&
      (!definition.permissions.includes("platform.use") ||
        !this.roles
          .find((r) => r.id === prior.role)
          ?.permissions.includes("platform.use"))
    )
      throw new Error("请先清除原密钥");
    const saved = this.freeze({
      userId,
      displayName,
      role: input.role,
      projectIds: input.projectIds,
      workerGroupIds: prior?.workerGroupIds
    });
    this.users =
      existingUserId === undefined
        ? [...this.users, saved]
        : this.users.map((entry) => (entry.userId === existingUserId ? saved : entry));
    return saved;
  }
  async providerGroups(caller: TaskCaller) {
    if (this.resolveCaller(caller, undefined, "users.manage").role !== "admin")
      throw new TaskApiError(403, "只有管理员可以管理 Worker 授权");
    return ["chat-workers", "llm-host-managers"];
  }
  async replaceWorkerGroups(
    caller: TaskCaller,
    userId: string,
    workerGroupIds: string[],
    expectedWorkerGroupIds?: string[]
  ) {
    const groups = await this.providerGroups(caller);
    this.target(caller, userId);
    const target = this.users.find((entry) => entry.userId === userId);
    if (
      !target ||
      !["admin", "operator"].includes(target.role) ||
      workerGroupIds.length > 100 ||
      new Set(workerGroupIds).size !== workerGroupIds.length ||
      workerGroupIds.some(
        (id) => !groups.includes(id) && !target.workerGroupIds?.includes(id)
      )
    )
      throw new Error("用户或 WorkerGroup 不可授权");
    if (
      expectedWorkerGroupIds &&
      JSON.stringify([...(target.workerGroupIds ?? [])].sort()) !==
        JSON.stringify([...expectedWorkerGroupIds].sort())
    )
      throw new TaskApiError(409, "Worker 授权已变更，请刷新后核对");
    const saved = this.freeze({
      ...target,
      workerGroupIds: [...workerGroupIds].sort()
    });
    this.users = this.users.map((entry) => (entry.userId === userId ? saved : entry));
    return saved;
  }
  async issueKey(caller: TaskCaller, userId: string) {
    this.target(caller, userId);
    const accessKey = randomAccessKey();
    this.keys.set(userId, accessKey);
    this.replace(userId);
    return accessKey;
  }
  async clearKey(caller: TaskCaller, userId: string) {
    this.target(caller, userId);
    this.keys.delete(userId);
    return this.replace(userId);
  }
}
