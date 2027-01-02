import { shallowRef } from "vue";
import { demoDirectory } from "@/demo-directory";
import { authenticate, sameAccess } from "@/current-user";
import {
  accessKeyStorageKey,
  type Login,
  isAccessKey,
  setSessionAccessKey
} from "@/access-session";
import { canUseConsole, consoleHome, installRoles } from "@/access-policy";
import {
  withAccessKey,
  requireCaller,
  HttpOriginError,
  TaskApiError,
  type TaskCaller
} from "@/task-caller";
import type { ConsoleUser } from "@/development-users";

const current = shallowRef<ConsoleUser>();
let accessKey: Login | undefined;
function remember(key?: Login, id?: string) {
  accessKey = key;

  try {
    const saved = __LLM_DEMO__
      ? demoDirectory().sessionReference(typeof key === "string" ? key : null, id)
      : typeof key === "string"
        ? key
        : null;
    setSessionAccessKey(key ?? null, saved);
    if (saved) sessionStorage.setItem(accessKeyStorageKey, saved);
    else sessionStorage.removeItem(accessKeyStorageKey);
  } catch {
    /* The login still works until navigation. */
  }
}

export async function resolveAccount(key: Login) {
  if (typeof key !== "string") return authenticate(key);
  if (!isAccessKey(key)) throw new Error("请输入有效的 Access Key");
  if (import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock" && !__LLM_DEMO__)
    throw new Error("XA LLM 未启用");
  return __LLM_DEMO__
    ? (await import("./preview")).previewAccount(key)
    : authenticate(key);
}

let attempt = 0;
export const llmIdentity = {
  restoreError: undefined as unknown,
  current,
  requireCurrent() {
    if (!current.value) throw new Error("请先登录 XA LLM");
    return current.value;
  },
  requireCaller(): TaskCaller {
    const { userId, role, access } = this.requireCurrent();
    return requireCaller(withAccessKey({ userId, role, access }, accessKey));
  },
  async login(raw: Login) {
    const key = typeof raw === "string" ? raw.trim() : raw;
    const version = ++attempt;
    const { user, role } = await resolveAccount(key);
    if (version !== attempt) throw new Error("登录已取消");
    const account = { ...user, access: role };
    if (canUseConsole(account, "workers.provide")) {
      // Console revalidates the same credential. Never mount a consumption workspace for supply.
      remember(key, user.userId);
      location.replace(consoleHome(account));
      return "console";
    }
    if (
      !canUseConsole(account, "chat.use") &&
      !canUseConsole(account, "chat.customers.view")
    )
      throw new TaskApiError(403, "当前账号没有 XA LLM 使用权限");
    installRoles([role]);
    remember(key, user.userId);
    current.value = account;
    return "workspace";
  },
  logout() {
    attempt++;
    current.value = undefined;
    installRoles([]);
    remember();
  }
};
export function captureTaskCaller() {
  return llmIdentity.requireCaller();
}
export function expireLogin(callerKey: Login | undefined) {
  if (accessKey && callerKey === accessKey) {
    llmIdentity.logout();
    location.replace("/llm/login");
  }
}
// Refresh only after a permission denial. Never retry the original operation.
let checking: Promise<void> | undefined;
let checkingAt = -1;
export function recheckLogin(callerKey?: Login) {
  const login = current.value;
  if (!login || !callerKey || accessKey !== callerKey) return;
  if (checking && checkingAt === attempt) return checking;
  const observed = attempt;
  checkingAt = observed;
  checking = resolveAccount(callerKey)
    .then(
      (admitted) => {
        if (observed === attempt && !sameAccess(login, admitted))
          expireLogin(callerKey);
      },
      (error) => {
        if (
          observed === attempt &&
          error instanceof TaskApiError &&
          error.status === 401
        )
          expireLogin(callerKey);
      }
    )
    .finally(() => {
      if (checkingAt === observed) checking = undefined;
    });
  return checking;
}

export function storedKey() {
  try {
    return sessionStorage.getItem(accessKeyStorageKey);
  } catch {
    return null;
  }
}
export function loginError(e: unknown) {
  if (e instanceof HttpOriginError) return e.message;
  if (e instanceof TaskApiError)
    return e.status === 401
      ? e.message
      : e.status === 403
        ? "当前账号没有 XA LLM 使用权限"
        : "暂时无法读取身份，请重试";
  return "暂时无法读取身份，请检查网络后重试";
}
