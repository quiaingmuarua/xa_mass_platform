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

export interface RoleDefinition {
  readonly id: RoleId;
  readonly label: string;
  readonly permissions: readonly Permission[];
  readonly taskScope: "all" | "own";
  readonly projectScope: "all" | "assigned";
  readonly home: string;
}

export type RoleId = string;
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
    value !== "service"
  );
}
// Only role templates from the directory need scoping. /me is already the admitted snapshot.
export function scopedRole(role: RoleDefinition, allProjects: boolean): RoleDefinition {
  if (role.projectScope !== "all" || allProjects) return role;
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
export function can(subject: AccessSubject | null, permission: Permission): boolean {
  return (
    !!subject &&
    isRole(subject.role) &&
    (!subject.access || subject.access.id === subject.role) &&
    !!(
      subject.access ??
      (roles[subject.role] &&
        scopedRole(roles[subject.role], subject.allProjects !== false))
    )?.permissions.includes(permission)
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
