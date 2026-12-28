import { normalizeTaskUserId } from "@/task-user-id";
import {
  can,
  canAccessTask,
  isRole,
  taskScope,
  type Permission,
  type AccessSubject
} from "@/access-policy";
import {
  loginHeaders,
  isAccessKey,
  type Login,
  type BrowserSession
} from "@/access-session";

export class HttpOriginError extends Error {
  static readonly code = 18023;
  static readonly hint = "当前入口不允许此请求，请从本次启动或部署提供的地址打开。";
  static async checkDenied(response: Response) {
    if ((await response.json().catch(() => null))?.code === this.code)
      throw new HttpOriginError();
  }
  constructor() {
    super(HttpOriginError.hint);
  }
}

/**
 * A captured login. `accessKey` is non-enumerable so that copies, snapshots and serialization never carry it;
 * requests made for this caller authenticate as this login even after another login replaces the session.
 */
export type TaskCaller = AccessSubject & {
  readonly accessKey?: string;
  readonly browser?: BrowserSession;
};

export class TaskApiError extends Error {
  constructor(
    public readonly status: number,
    message: string,
    public readonly taskId?: string
  ) {
    super(
      status === 403
        ? `${message}，请刷新页面或退出后重新登录。`
        : status === 401
          ? `${message}，请使用有效访问密钥重新登录。`
          : message
    );
  }
}

/** Attaches an access key without making it enumerable. */
export function withAccessKey<T extends object>(
  value: T,
  accessKey: Login | undefined
): T {
  if (accessKey !== undefined)
    Object.defineProperty(
      value,
      typeof accessKey === "string" ? "accessKey" : "browser",
      { value: accessKey, enumerable: false }
    );
  return value;
}

export function requireCaller(caller: TaskCaller): TaskCaller {
  if (!caller || typeof caller.userId !== "string" || !isRole(caller.role))
    throw new TaskApiError(400, "调用方无效");
  try {
    // Effective access belongs to this login only. Neither the key nor the
    // authorization snapshot is part of the serialized consumer identity.
    const value = withAccessKey(
      { userId: normalizeTaskUserId(caller.userId), role: caller.role },
      caller.browser ?? caller.accessKey
    );
    if (caller.access)
      Object.defineProperty(value, "access", {
        value: caller.access,
        enumerable: false
      });
    return Object.freeze(value);
  } catch (error) {
    throw new TaskApiError(400, (error as Error).message);
  }
}

export function callerHeaders(caller: TaskCaller): Record<string, string> {
  const { accessKey, browser } = requireCaller(caller);
  if (browser) return loginHeaders(browser);
  if (!isAccessKey(accessKey)) throw new TaskApiError(401, "当前登录没有访问密钥");
  return loginHeaders(accessKey);
}

export function requireCallerPermission(caller: TaskCaller, permission: Permission) {
  if (!can(requireCaller(caller), permission))
    throw new TaskApiError(403, "当前用户没有此操作权限");
}

export function requireTaskCaller(caller: TaskCaller, task: { userId?: string }) {
  const value = requireCaller(caller);
  if (!canAccessTask(value, task))
    throw new TaskApiError(403, "当前开发身份不能访问此任务");
}

export function selectTaskUser(
  caller: TaskCaller,
  requested?: string
): string | undefined {
  const actor = requireCaller(caller);
  const selected = requested === undefined ? undefined : normalizeTaskUserId(requested);
  if (taskScope(actor) === "own") {
    if (selected !== undefined) requireTaskCaller(actor, { userId: selected });
    return actor.userId;
  }
  return selected;
}
