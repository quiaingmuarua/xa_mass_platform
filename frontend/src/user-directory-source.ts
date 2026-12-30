import { z } from "zod";
import {
  authenticate,
  permission,
  role,
  roleId,
  userId,
  type AuthenticatedUser
} from "./current-user";
import {
  customerManagementPreset,
  type ProjectAccessSubject,
  type RoleDefinition,
  type Permission,
  isRole,
  type NewRole
} from "@/access-policy";
import {
  demoStoragePrefix,
  loginHeaders,
  isAccessKey,
  type Login
} from "@/access-session";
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
  authenticate(accessKey: Login): Promise<AuthenticatedUser>;
  load(accessKey: Login, signal?: AbortSignal): Promise<UserDirectory>;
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
  setEnabled(
    caller: TaskCaller,
    userId: string,
    enabled: boolean
  ): Promise<ConsoleUser>;
  clearKey(caller: TaskCaller, userId: string): Promise<ConsoleUser>;
}
const user = z
  .object({
    userId,
    displayName: z.string().min(1).max(80),
    role: roleId,
    effectivePermissions: z.array(permission),
    projectIds: z.array(z.string().min(1)).max(100),
    workerGroupIds: z.array(z.string().min(1)).max(100).optional(),
    workerProvider: z.boolean().default(false),
    allProjects: z.boolean().optional(),
    enabled: z.boolean(),
    loginProviders: z.array(z.enum(["github", "google"])),
    hasAccessKey: z.boolean()
  })
  .strict();
const issued = z.object({ userId, accessKey: z.string().refine(isAccessKey) }).strict();

const memberGrantConflict =
  "账号和凭据未修改。请先从主机配置 member-permission-grants-json 中移除此账号，重新加载配置后再更改角色。";

export class ApiUserDirectorySource implements UserDirectorySource {
  private async request(path: string, options: RequestInit) {
    const response = await fetch("/api/v1/" + path, {
      ...options,
      signal: options.signal
        ? AbortSignal.any([options.signal, AbortSignal.timeout(10000)])
        : AbortSignal.timeout(10000)
    });
    if (!response.ok) {
      if (response.status === 403) await HttpOriginError.checkDenied(response);
      if (response.status === 409 && path.endsWith("/worker-groups"))
        throw new TaskApiError(409, "Worker 授权已变化，请核对最新分组后再保存。");
      if (response.status === 409 && options.method === "PUT") {
        const conflict = await response.json().catch(() => null);
        if (conflict?.code === 18031) throw new TaskApiError(409, memberGrantConflict);
      }
      throw new TaskApiError(
        response.status,
        response.status === 401
          ? "登录已失效"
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
  async load(accessKey: Login, signal?: AbortSignal): Promise<UserDirectory> {
    const headers = loginHeaders(accessKey);
    const [roles, users] = await Promise.all([
      this.request("roles", { headers, signal }),
      this.request("users", { headers, signal })
    ]);
    const definitions = z.array(role).parse(roles);
    const ids = new Set(definitions.map((entry) => entry.id));
    if (ids.size !== definitions.length || !ids.has("admin") || !ids.has("member"))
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
    const { userId, displayName, role, projectIds, allProjects } = input;
    return this.write(
      caller,
      existingUserId === undefined
        ? "users"
        : "users/" + encodeURIComponent(existingUserId),
      existingUserId === undefined ? "POST" : "PUT",
      user,
      existingUserId === undefined
        ? { userId, displayName, role, projectIds, allProjects }
        : { displayName, role, projectIds, allProjects }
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
  async setEnabled(caller: TaskCaller, target: string, enabled: boolean) {
    return this.write(
      caller,
      "users/" + encodeURIComponent(target) + "/enabled",
      "POST",
      user,
      { enabled }
    );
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

// Mock simulates project grants. Production consumes the Server snapshot directly.
type MemberExtra =
  | "runtime.view"
  | "batch-checks.configuration"
  | "batch-checks.diagnostics";
function mockAccess(
  role: RoleDefinition,
  user: ConsoleUser,
  extra: readonly MemberExtra[]
): RoleDefinition {
  if (role.id === "member") {
    const ids = user.projectIds;
    const platform = ids.some((id) => id !== "chat");
    const permissions = role.permissions.filter((permission) => {
      switch (permission) {
        case "chat.use":
          return ids.includes("chat");
        case "messages.use":
          return ids.includes("messages");
        case "batch-checks.tasks":
          return ids.includes("batch-checks");
        case "console.view":
        case "platform.use":
        case "credits.view":
          return platform;
        default:
          return false;
      }
    });
    if (platform)
      permissions.push(
        ...extra.filter((p) => p === "runtime.view" || ids.includes("batch-checks"))
      );
    let home = "/?view=home";
    if (permissions.includes("console.view")) {
      if (permissions.includes("batch-checks.tasks")) home = "/batch-checks";
      else if (permissions.includes("messages.use")) home = "/messages";
      else if (permissions.includes("runtime.view")) home = "/runtime/workers";
    } else if (permissions.includes("chat.use")) home = "/llm/";
    return { ...role, permissions, home, taskScope: "own", projectScope: "assigned" };
  }
  if (role.projectScope !== "all" || user.allProjects) return role;
  const local: Permission[] = [
    "console.view",
    "projects.manage",
    "projects.observe",
    "chat.use",
    "chat.members.create",
    "messages.use",
    "batch-checks.tasks",
    "batch-checks.configuration",
    "batch-checks.diagnostics"
  ];
  return {
    ...role,
    projectScope: "assigned",
    taskScope: "own",
    home: "/?view=projects",
    permissions: role.permissions.filter((p) => local.includes(p))
  };
}

/** One tab-scoped directory for both demo applications. Isolated tests can omit the cache. */
export class MockUserDirectorySource implements UserDirectorySource {
  private users: ConsoleUser[];
  private readonly roles: RoleDefinition[];
  /** Public fixture markers or digests. Issued plaintext is only returned to the caller. */
  private readonly keys = new Map<string, string>();
  containsUser(userId: string) {
    return this.users.some((user) => user.userId === userId);
  }
  constructor(
    initialUsers = developmentUsers,
    roles = developmentRoles,
    private readonly cache?: Storage,
    private readonly memberGrants: Readonly<Record<string, readonly MemberExtra[]>> = {}
  ) {
    const saved = cache?.getItem(demoStoragePrefix + "directory");
    if (saved) {
      const data = JSON.parse(saved) as UserDirectory & { digests: [string, string][] };
      roles = data.roles;
      initialUsers = data.users;
      for (const [id, digest] of data.digests) this.keys.set(id, digest);
    }
    this.roles = roles.map((role) =>
      Object.freeze({ ...role, permissions: Object.freeze([...role.permissions]) })
    );
    if (!saved)
      for (const entry of initialUsers) this.keys.set(entry.userId, "fixture");
    this.users = initialUsers.map((entry) => this.freeze(entry));
  }
  private persist() {
    this.cache?.setItem(
      demoStoragePrefix + "directory",
      JSON.stringify({ ...this.snapshot(), digests: [...this.keys] })
    );
  }
  // Only an opaque demo session crosses documents. It is bound to the
  // active credential digest and cannot authenticate against the HTTP API.
  sessionReference(key: string | null, user?: string) {
    if (!this.cache) return key;
    const slot = demoStoragePrefix + "session";
    const current = this.cache.getItem(slot);
    if (key && user && current) {
      const session = JSON.parse(current);
      if (
        session.reference === key &&
        session.user === user &&
        session.version === this.keys.get(user)
      )
        return key;
    }
    this.cache.removeItem(slot);
    if (!key || !user || !this.keys.has(user)) return null;
    const reference = "xak_session_" + crypto.randomUUID();
    this.cache.setItem(
      slot,
      JSON.stringify({ reference, user, version: this.keys.get(user) })
    );
    return reference;
  }
  private async digest(key: string) {
    const bytes = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key));
    return Array.from(new Uint8Array(bytes)).join("-");
  }
  private access(user: ConsoleUser) {
    const role = this.roles.find((r) => r.id === user.role);
    if (!role) throw new TaskApiError(403, "用户角色未声明");
    return mockAccess(role, user, this.memberGrants[user.userId] ?? []);
  }
  private freeze(entry: ConsoleUser): ConsoleUser {
    return Object.freeze({
      effectivePermissions: Object.freeze([...this.access(entry).permissions]),
      userId: entry.userId,
      displayName: entry.displayName,
      role: entry.role,
      allProjects: entry.allProjects === true,
      projectIds: Object.freeze([...entry.projectIds]),
      workerGroupIds: Object.freeze([...(entry.workerGroupIds ?? [])]),
      workerProvider: Boolean(entry.workerGroupIds?.length),
      enabled: this.keys.has(entry.userId),
      loginProviders: [],
      hasAccessKey: this.keys.has(entry.userId)
    });
  }
  resolveCaller(
    declared: TaskCaller,
    projectId?: string,
    permission?: Permission
  ): TaskCaller & ProjectAccessSubject {
    const caller = requireCaller(declared);
    const user = this.users.find((user) => user.userId === caller.userId);
    if (!user?.enabled || user.role !== caller.role)
      throw new TaskApiError(403, "用户已停用、不存在或角色已变更");
    const role = this.access(user);
    if (
      projectId &&
      role.projectScope === "assigned" &&
      !user.projectIds.includes(projectId)
    )
      throw new TaskApiError(403, "当前用户未获授权访问此 Project");
    if (permission && !role.permissions.includes(permission))
      throw new TaskApiError(403, "当前用户没有此操作权限");
    return Object.freeze({
      userId: user.userId,
      role: user.role,
      projectIds: user.projectIds,
      access: role
    });
  }
  async authenticate(accessKey: Login): Promise<AuthenticatedUser> {
    if (typeof accessKey !== "string")
      throw new TaskApiError(401, "演示环境仅支持平台密钥");
    const digest = accessKey.startsWith("xak_dev_")
      ? ""
      : this.cache
        ? await this.digest(accessKey)
        : accessKey;
    const session = this.cache?.getItem(demoStoragePrefix + "session");
    const active = session ? JSON.parse(session) : undefined;
    const userId = [...this.keys].find(
      ([id, value]) =>
        (active?.reference === accessKey &&
          active.user === id &&
          value === active.version) ||
        (value === "fixture"
          ? developmentAccessKey(id) === accessKey
          : value === digest)
    )?.[0];
    const user = this.users.find((entry) => entry.userId === userId);
    if (!isAccessKey(accessKey) || !user)
      throw new TaskApiError(401, "访问密钥无效或已被清除");
    return {
      user: { ...user, projectIds: [...user.projectIds] },
      role: this.access(user)
    };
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
  async load(accessKey: Login): Promise<UserDirectory> {
    const identity = await this.authenticate(accessKey);
    if (
      !identity.role.permissions.includes("users.manage") ||
      !identity.role.permissions.includes("platform.manage")
    )
      throw new TaskApiError(403, "无用户管理权限");
    return this.snapshot();
  }
  async createRole(caller: TaskCaller, input: NewRole): Promise<RoleDefinition> {
    this.resolveCaller(caller, undefined, "users.manage");
    this.resolveCaller(caller, undefined, "platform.manage");
    if (
      !isRole(input.id) ||
      ["llm-member", "llm-admin", "llm-agent", "agent-reader"].includes(input.id) ||
      this.roles.some((r) => r.id === input.id)
    )
      throw new Error("角色 ID 无效或已存在");
    const permissions = [...input.permissions];
    if (
      !permissions.length ||
      new Set(permissions).size !== permissions.length ||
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
    this.persist();
    return created;
  }
  /** Used only by the explicit demo Project after its enrollment checks. */
  async enroll(userId: string, displayName: string) {
    if (this.containsUser(userId)) throw new TaskApiError(409, "用户已存在");
    const key = randomAccessKey();
    const digest = this.cache ? await this.digest(key) : key;
    if (this.containsUser(userId)) throw new TaskApiError(409, "用户已存在");
    this.keys.set(userId, digest);
    this.users.push(
      this.freeze({
        userId: normalizeTaskUserId(userId),
        displayName,
        role: "member",
        projectIds: ["chat"]
      })
    );
    this.persist();
    return { userId, displayName, accessKey: key };
  }
  checkJoin(id: string) {
    const current = this.users.find((u) => u.userId === id);
    if (
      !current ||
      !current.hasAccessKey ||
      current.allProjects ||
      current.projectIds.includes("chat") ||
      current.role !== "member" ||
      !this.roles.find((r) => r.id === current.role)?.permissions.includes("chat.use")
    )
      throw new TaskApiError(403, "无法加入当前项目");
    return current;
  }
  join(id: string) {
    const current = this.checkJoin(id);
    this.users = this.users.map((u) =>
      u === current
        ? this.freeze({ ...current, projectIds: [...current.projectIds, "chat"] })
        : u
    );
    this.persist();
  }
  private target(caller: TaskCaller, userId: string) {
    caller = this.resolveCaller(caller, undefined, "users.manage");
    this.resolveCaller(caller, undefined, "platform.manage");
    if (!this.users.some((entry) => entry.userId === userId))
      throw new Error("用户不存在");
    if (userId === caller.userId) throw new Error("请使用其他管理员修改当前登录用户");
  }
  private replace(userId: string) {
    const saved = this.freeze(this.users.find((entry) => entry.userId === userId)!);
    this.users = this.users.map((entry) => (entry.userId === userId ? saved : entry));
    this.persist();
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
    this.resolveCaller(caller, undefined, "platform.manage");
    if (prior && prior.role !== input.role && Object.hasOwn(this.memberGrants, userId))
      throw new TaskApiError(409, memberGrantConflict);
    if (
      customerManagementPreset(definition) &&
      input.projectIds.some((id) => id !== "chat" && !prior?.projectIds.includes(id))
    )
      throw new Error("该项目未开放代理开户");
    const supply = definition.permissions.includes("workers.provide");
    if (
      (input.allProjects &&
        (definition.projectScope !== "all" || input.projectIds.length)) ||
      (supply && input.projectIds.length) ||
      (!supply && prior?.workerGroupIds?.length)
    )
      throw new Error("角色授权范围不正确");
    if (
      !["admin", "member"].includes(definition.id) &&
      !customerManagementPreset(definition)
    ) {
      const expected = definition.permissions.includes("chat.use") ? ["chat"] : [];
      if (JSON.stringify(input.projectIds) !== JSON.stringify(expected))
        throw new Error("角色授权范围不正确");
    }
    if (
      prior &&
      customerManagementPreset(this.roles.find((r) => r.id === prior.role)) !==
        customerManagementPreset(definition)
    )
      throw new Error("请使用独立账号管理客户");
    if (
      prior?.hasAccessKey &&
      (prior.role !== input.role ||
        Boolean(prior.allProjects) !== Boolean(input.allProjects))
    )
      this.keys.delete(userId);
    const saved = this.freeze({
      userId,
      displayName,
      role: input.role,
      allProjects: input.allProjects,
      projectIds: input.projectIds,
      workerGroupIds: prior?.workerGroupIds
    });
    this.users =
      existingUserId === undefined
        ? [...this.users, saved]
        : this.users.map((entry) => (entry.userId === existingUserId ? saved : entry));
    this.persist();
    return saved;
  }
  async providerGroups(caller: TaskCaller) {
    this.resolveCaller(caller, undefined, "users.manage");
    this.resolveCaller(caller, undefined, "platform.manage");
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
      !this.roles
        .find((r) => r.id === target.role)
        ?.permissions.includes("workers.provide") ||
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
    this.persist();
    return saved;
  }
  async issueKey(caller: TaskCaller, userId: string) {
    this.target(caller, userId);
    const accessKey = randomAccessKey();
    this.keys.set(userId, this.cache ? await this.digest(accessKey) : accessKey);
    this.replace(userId);
    return accessKey;
  }
  async clearKey(caller: TaskCaller, userId: string) {
    this.target(caller, userId);
    if (this.keys.has(userId)) throw new Error("请明确停用账号");
    return this.replace(userId);
  }
  async setEnabled(caller: TaskCaller, userId: string, enabled: boolean) {
    if (enabled) throw new Error("请启用并签发密钥");
    this.target(caller, userId);
    this.keys.delete(userId);
    return this.replace(userId);
  }
}
