import { shallowReactive } from "vue";

export type Permission =
  | "console.view"
  | "users.manage"
  | "credits.view"
  | "credits.manage"
  | "tasks.retention.manage"
  | "runtime.view"
  | "chat.use"
  | "chat.members.create"
  | "messages.use"
  | "batch-checks.tasks"
  | "batch-checks.configuration"
  | "batch-checks.diagnostics"
  | "reference.view"
  | "demo.control";

export interface RoleDefinition {
  readonly id: RoleId;
  readonly label: string;
  readonly permissions: readonly Permission[];
  readonly taskScope: "all" | "own";
  readonly projectScope: "all" | "assigned";
  readonly home: string;
}

export const roleIds = ["admin", "operator", "llm-admin", "llm-member"] as const;
export type RoleId = (typeof roleIds)[number];
export function llmOnly(role: string) {
  return role === "llm-admin" || role === "llm-member";
}
export const roles = shallowReactive({} as Record<RoleId, RoleDefinition>);
export function installRoles(definitions: readonly RoleDefinition[]) {
  for (const role of roleIds)
    if (!definitions.some((d) => d.id === role)) Reflect.deleteProperty(roles, role);
  for (const definition of definitions)
    roles[definition.id] = Object.freeze({
      ...definition,
      permissions: Object.freeze([...definition.permissions])
    });
}
export interface AccessSubject {
  readonly userId: string;
  readonly role: RoleId;
  /** Directory-admitted Mock operation snapshot; never sent as HTTP authority. */
  readonly access?: RoleDefinition;
}
export interface ProjectAccessSubject extends AccessSubject {
  readonly projectIds: readonly string[];
}

// Console feature bindings; these do not add fields to the HTTP caller contract.
const permissionProjects: Partial<Record<Permission, string>> = {
  "chat.use": "chat",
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
export function consoleHome(subject: ProjectAccessSubject): string {
  const home = roles[subject.role].home;
  const preferred = home === "/chat" || home === "/chat/" ? "/llm" : home;
  const binding = projectEntrypoints.find((entry) => entry.path === preferred);
  if (!binding || canUseConsole(subject, binding.permission)) return preferred;
  return (
    projectEntrypoints.find((entry) => canUseConsole(subject, entry.permission))
      ?.path ?? "/?view=home"
  );
}

export function isRole(value: unknown): value is RoleId {
  return roleIds.some((role) => value === role);
}
export function can(subject: AccessSubject | null, permission: Permission): boolean {
  return (
    !!subject &&
    isRole(subject.role) &&
    !!(subject.access ?? roles[subject.role])?.permissions.includes(permission)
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
