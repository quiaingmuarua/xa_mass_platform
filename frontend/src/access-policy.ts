import { shallowReactive } from "vue";

export type Permission =
  | "platform.use"
  | "platform.manage"
  | "projects.manage"
  | "projects.observe"
  | "workers.provide"
  | "customers.create"
  | "console.view"
  | "users.manage"
  | "credits.view"
  | "credits.manage"
  | "tasks.retention.manage"
  | "runtime.view"
  | "chat.use"
  | "chat.members.create"
  | "chat.customers.view"
  | "messages.use"
  | "batch-checks.tasks"
  | "batch-checks.configuration"
  | "batch-checks.diagnostics"
  | "reference.view"
  | "demo.control";

export const permissionLabels: Record<Permission, string> = {
  "chat.customers.view": "查看所属客户消费",
  "chat.use": "使用模型",
  "chat.members.create": "开通成员",
  "runtime.view": "运行观测",
  "console.view": "Console 入口",
  "platform.use": "平台业务",
  "platform.manage": "全平台管理",
  "projects.manage": "项目管理",
  "projects.observe": "项目观测",
  "workers.provide": "向授权 WorkerGroup 提供执行资源",
  "customers.create": "开通获授权项目的客户",
  "users.manage": "用户管理",
  "credits.manage": "平台钱包管理",
  "credits.view": "查看 USD 余额",
  "tasks.retention.manage": "任务留存",
  "messages.use": "消息任务",
  "batch-checks.tasks": "批量检查",
  "batch-checks.configuration": "检查配置",
  "batch-checks.diagnostics": "检查诊断",
  "reference.view": "查看参考",
  "demo.control": "演示控制"
};

export interface RoleDefinition {
  readonly id: RoleId;
  readonly label: string;
  readonly permissions: readonly Permission[];
  readonly taskScope: "all" | "own";
  readonly projectScope: "all" | "assigned";
  readonly home: string;
}

// The account editor keeps the agent and legacy customer-reader categories separate
// from business accounts. Operation checks use can() and the relevant Project.
export function customerManagementPreset(role?: RoleDefinition): boolean {
  return (
    role?.id === "agent" ||
    (role?.taskScope === "own" &&
      role.projectScope === "assigned" &&
      role.home === "/llm/customers" &&
      role.permissions.length === 1 &&
      role.permissions[0] === "chat.customers.view")
  );
}

export type RoleId = string;
// Directory presentation only. This list never grants access.
export const commonRoleLabels: ReadonlyMap<RoleId, string> = new Map([
  ["admin", "管理员"],
  ["member", "普通成员"],
  ["supplier", "供应商"],
  ["agent", "代理商"]
]);
export const roles = shallowReactive(
  Object.create(null) as Record<RoleId, RoleDefinition>
);
export type NewRole = Pick<RoleDefinition, "id" | "label" | "permissions" | "home">;
export function installRoles(definitions: readonly RoleDefinition[]) {
  const incoming = new Set(definitions.map((d) => d.id));
  for (const role of Object.keys(roles))
    if (!incoming.has(role)) Reflect.deleteProperty(roles, role);
  for (const definition of definitions)
    roles[definition.id] = Object.freeze({
      ...definition,
      permissions: Object.freeze([...definition.permissions])
    });
}
export interface AccessSubject {
  readonly userId: string;
  readonly role: RoleId;
  readonly allProjects?: boolean;
  /** Saved account permissions. Logins rely on /me. */
  readonly effectivePermissions?: readonly Permission[];
  /** Directory-admitted Mock operation snapshot; never sent as HTTP authority. */
  readonly access?: RoleDefinition;
}
export interface ProjectAccessSubject extends AccessSubject {
  readonly projectIds: readonly string[];
}

// Console feature bindings; these do not add fields to the HTTP caller contract.
const permissionProjects: Partial<Record<Permission, string>> = {
  "chat.use": "chat",
  "chat.customers.view": "chat",
  "customers.create": "chat",
  "chat.members.create": "chat",
  "messages.use": "messages",
  "batch-checks.tasks": "batch-checks",
  "batch-checks.configuration": "batch-checks",
  "batch-checks.diagnostics": "batch-checks"
};
export const projectEntrypoints = [
  {
    projectId: "batch-checks",
    permission: "batch-checks.tasks",
    path: "/batch-checks"
  },
  { projectId: "messages", permission: "messages.use", path: "/messages" },
  { projectId: "chat", permission: "chat.use", path: "/llm" }
] as const;

export function projectScope(subject: AccessSubject): "all" | "assigned" {
  if (subject.allProjects === false) return "assigned";
  return (subject.access ?? roles[subject.role]).projectScope;
}
export function canAccessProject(subject: ProjectAccessSubject, projectId: string) {
  return projectScope(subject) === "all" || subject.projectIds.includes(projectId);
}
export function canUseConsole(
  subject: ProjectAccessSubject | null,
  permission: Permission
) {
  const project = permissionProjects[permission];
  return (
    can(subject, permission) &&
    !!subject &&
    (!project || canAccessProject(subject, project))
  );
}
export function canReconcileWallets(subject: AccessSubject | null) {
  return (
    !!subject &&
    can(subject, "platform.manage") &&
    projectScope(subject) === "all" &&
    can(subject, "credits.view") &&
    can(subject, "credits.manage")
  );
}
export function consoleHome(subject: ProjectAccessSubject): string {
  if (can(subject, "workers.provide")) return "/?view=supply";
  if (can(subject, "projects.observe") && !can(subject, "platform.manage"))
    return "/?view=projects";
  if (canUseConsole(subject, "chat.customers.view")) return "/llm/customers";
  const home = (subject.access ?? roles[subject.role]).home;
  if (home === "/llm/customers") return "/?view=home";
  if (home === "/llm/" && canUseConsole(subject, "chat.use")) return home;
  const preferred = home === "/chat" || home === "/chat/" ? "/llm" : home;
  const binding = projectEntrypoints.find((entry) => entry.path === preferred);
  if (!binding || canUseConsole(subject, binding.permission)) return preferred;
  return (
    projectEntrypoints.find((entry) => canUseConsole(subject, entry.permission))
      ?.path ?? "/?view=home"
  );
}

export function isRole(value: unknown): value is RoleId {
  return (
    typeof value === "string" &&
    /^[a-z][a-z0-9-]{2,47}$/.test(value) &&
    value !== "service" &&
    value !== "operator"
  );
}
export function can(subject: AccessSubject | null, permission: Permission): boolean {
  if (!subject || !isRole(subject.role)) return false;
  if (subject.access)
    return (
      subject.access.id === subject.role &&
      subject.access.permissions.includes(permission)
    );
  if (subject.effectivePermissions)
    return subject.effectivePermissions.includes(permission);
  const template = roles[subject.role];
  return (
    !!template &&
    !(template.projectScope === "all" && subject.allProjects === false) &&
    template.permissions.includes(permission)
  );
}
export function taskScope(subject: AccessSubject): "all" | "own" {
  return (subject.access ?? roles[subject.role]).taskScope;
}
export function canAccessTask(
  subject: AccessSubject,
  task: { userId?: string }
): boolean {
  return taskScope(subject) === "all" || subject.userId === task.userId;
}
