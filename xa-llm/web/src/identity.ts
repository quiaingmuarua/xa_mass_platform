import { shallowRef } from "vue";
import { ApiUserDirectorySource } from "@/user-directory-source";
import {
  accessKeyStorageKey,
  isAccessKey,
  setSessionAccessKey
} from "@/access-session";
import { canUseConsole, installRoles } from "@/access-policy";
import { withAccessKey, TaskApiError } from "@/task-caller";
import type { ConsoleUser } from "@/development-users";
import { previewAccount } from "./preview";

export const previewMode =
  import.meta.env.DEV &&
  import.meta.env.MODE === "llm-preview" &&
  import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock";
const source = new ApiUserDirectorySource();
const current = shallowRef<ConsoleUser>();
let accessKey: string | undefined;
function remember(key?: string) {
  accessKey = key;
  setSessionAccessKey(key ?? null);
  try {
    if (key) sessionStorage.setItem(accessKeyStorageKey, key);
    else sessionStorage.removeItem(accessKeyStorageKey);
  } catch {
    /* The login still works until navigation. */
  }
}

export const llmIdentity = {
  restoreError: undefined as unknown,
  current,
  requireCurrent() {
    if (!current.value) throw new Error("请先登录 XA LLM");
    return current.value;
  },
  requireCaller(): import("@/task-caller").TaskCaller {
    const { userId, role } = this.requireCurrent();
    return withAccessKey({ userId, role }, accessKey);
  },
  async login(raw: string) {
    const key = raw.trim();
    if (!isAccessKey(key)) throw new Error("请输入有效的 Access Key");
    if (import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock" && !previewMode)
      throw new Error("XA LLM 未启用");
    const { user, role } =
      import.meta.env.DEV && previewMode
        ? await previewAccount(key)
        : await source.authenticate(key);
    if (!canUseConsole({ ...user, access: role }, "chat.use"))
      throw new TaskApiError(403, "当前账号没有 XA LLM 使用权限");
    installRoles([role]);
    remember(key);
    current.value = user;
  },
  logout() {
    current.value = undefined;
    remember();
  }
};
export function captureTaskCaller() {
  return llmIdentity.requireCaller();
}
export function expireLogin(callerKey: string | undefined) {
  if (accessKey && callerKey === accessKey) {
    llmIdentity.logout();
    location.replace("/llm/login");
  }
}
export function storedKey() {
  try {
    return sessionStorage.getItem(accessKeyStorageKey);
  } catch {
    return null;
  }
}
export function loginError(e: unknown) {
  if (e instanceof TaskApiError)
    return e.status === 401
      ? "访问密钥无效或已撤销"
      : e.status === 403
        ? "当前账号没有 XA LLM 使用权限"
        : "暂时无法读取身份，请重试";
  return "暂时无法读取身份，请检查网络后重试";
}
