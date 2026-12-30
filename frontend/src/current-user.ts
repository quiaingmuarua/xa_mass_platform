import { z } from "zod";
import { type RoleDefinition, isRole } from "@/access-policy";
import { loginHeaders, isAccessKey, type Login } from "@/access-session";
import type { ConsoleUser } from "@/development-users";
import { HttpOriginError, TaskApiError } from "@/task-caller";
import { normalizeTaskUserId } from "@/task-user-id";

export interface AuthenticatedUser {
  user: ConsoleUser;
  role: RoleDefinition;
}

/** Compare an admitted login with a fresh /me snapshot before reusing a mounted view. */
export function sameAccess(
  current: ConsoleUser,
  { user, role }: AuthenticatedUser
): boolean {
  const previous = current.access;
  return (
    !!previous &&
    current.userId === user.userId &&
    previous.id === role.id &&
    previous.taskScope === role.taskScope &&
    previous.projectScope === role.projectScope &&
    JSON.stringify(current.projectIds) === JSON.stringify(user.projectIds) &&
    JSON.stringify(current.workerGroupIds ?? []) ===
      JSON.stringify(user.workerGroupIds ?? []) &&
    previous.permissions.length === role.permissions.length &&
    previous.permissions.every((p) => role.permissions.includes(p))
  );
}

export const roleId = z.string().refine(isRole);
export const permission = z.enum([
  "platform.use",
  "platform.manage",
  "projects.manage",
  "projects.observe",
  "workers.provide",
  "customers.create",
  "console.view",
  "users.manage",
  "credits.view",
  "credits.manage",
  "tasks.retention.manage",
  "runtime.view",
  "messages.use",
  "chat.use",
  "chat.members.create",
  "chat.customers.view",
  "batch-checks.tasks",
  "batch-checks.configuration",
  "batch-checks.diagnostics",
  "reference.view",
  "demo.control"
]);
export const role = z
  .object({
    id: roleId,
    label: z.string().min(1),
    permissions: z.array(permission),
    taskScope: z.enum(["all", "own"]),
    projectScope: z.enum(["all", "assigned"]),
    home: z
      .string()
      .startsWith("/")
      .refine((value) => !value.startsWith("//"))
  })
  .strict();
export const userId = z.string().refine((value) => {
  try {
    return normalizeTaskUserId(value) === value;
  } catch {
    return false;
  }
});

const me = z
  .object({
    userId,
    displayName: z.string().min(1).max(80),
    role,
    projectIds: z.array(z.string().min(1)).max(100),
    workerGroupIds: z.array(z.string().min(1)).max(100).optional(),
    workerProvider: z.boolean().default(false)
  })
  .strict();

export async function authenticate(accessKey: Login): Promise<AuthenticatedUser> {
  if (typeof accessKey === "string" && !isAccessKey(accessKey))
    throw new TaskApiError(401, "访问密钥格式无效");
  const response = await fetch("/api/v1/me", {
    headers: loginHeaders(accessKey),
    cache: "no-store",
    redirect: "error",
    signal: AbortSignal.timeout(10000)
  });
  if (response.status === 403) await HttpOriginError.checkDenied(response);
  if (!response.ok)
    throw new TaskApiError(
      response.status,
      response.status === 401
        ? typeof accessKey === "string"
          ? "访问密钥无效或已撤销"
          : "登录已失效"
        : "无法确认当前身份"
    );
  const value = me.parse(await response.json());
  const { role, ...user } = value;
  return { user: { ...user, role: role.id }, role };
}
