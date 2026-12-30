import type { ProjectAccessSubject, RoleDefinition } from "./access-policy";

export interface ConsoleUser extends ProjectAccessSubject {
  readonly displayName: string;
  readonly workerGroupIds?: readonly string[];
  readonly workerProvider?: boolean;
  /** Directory reads report only whether a key exists, never key material. */
  readonly hasAccessKey?: boolean;
  readonly enabled?: boolean;
  readonly loginProviders?: readonly string[];
}

/** The documented public development key of a built-in user; Mock and local runs only. */
export function developmentAccessKey(userId: string) {
  return `xak_dev_${userId}`;
}
/** Explicit Mock fixtures. Real API mode never uses these defaults. */
export const developmentRoles: readonly RoleDefinition[] = [
  {
    id: "admin",
    label: "管理员",
    permissions: [
      "platform.use",
      "platform.manage",
      "projects.manage",
      "projects.observe",
      "console.view",
      "users.manage",
      "credits.view",
      "credits.manage",
      "tasks.retention.manage",
      "runtime.view",
      "messages.use",
      "batch-checks.tasks",
      "batch-checks.configuration",
      "batch-checks.diagnostics",
      "reference.view",
      "demo.control"
    ],
    taskScope: "all",
    projectScope: "all",
    home: "/runtime/workers"
  },
  {
    id: "member",
    label: "普通成员",
    permissions: [
      "platform.use",
      "console.view",
      "credits.view",
      "chat.use",
      "batch-checks.tasks",
      "messages.use"
    ],
    taskScope: "own",
    projectScope: "assigned",
    home: "/?view=home"
  },
  {
    id: "supplier",
    label: "供应商",
    permissions: ["workers.provide"],
    taskScope: "own",
    projectScope: "assigned",
    home: "/?view=supply"
  },
  {
    id: "agent",
    label: "代理商",
    permissions: ["chat.customers.view", "customers.create"],
    taskScope: "own",
    projectScope: "assigned",
    home: "/llm/customers"
  }
];

// Development data only. Neither pages nor permission rules depend on these IDs.
export const developmentUsers: readonly ConsoleUser[] = Object.freeze([
  Object.freeze({
    userId: "1000",
    displayName: "管理员",
    role: "admin",
    allProjects: true,
    projectIds: Object.freeze([])
  }),
  Object.freeze({
    userId: "1001",
    displayName: "用户 A",
    role: "member",
    projectIds: Object.freeze(["batch-checks", "messages"])
  }),
  Object.freeze({
    userId: "1002",
    displayName: "用户 B",
    role: "member",
    projectIds: Object.freeze(["batch-checks", "messages"])
  })
]);
