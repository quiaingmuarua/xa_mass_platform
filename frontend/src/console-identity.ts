import { sameAccess } from "./current-user";
import { computed, shallowRef } from "vue";
import {
  requireCaller,
  TaskApiError,
  withAccessKey,
  type TaskCaller
} from "./task-caller";
import { demoDirectory } from "./demo-directory";
import { canUseConsole, installRoles, roles, type NewRole } from "./access-policy";
import {
  isAccessKey,
  setSessionAccessKey,
  restoreBrowser,
  logoutBrowser,
  type Login
} from "./access-session";
import { developmentUsers, type ConsoleUser } from "./development-users";
import {
  ApiUserDirectorySource,
  MockUserDirectorySource,
  type UserDirectory,
  type UserDirectorySource
} from "./user-directory-source";

/** Session-scoped access key of this tab; userIds and roles are never trusted from storage. */
import { accessKeyStorageKey } from "./access-session";
export { accessKeyStorageKey };
type IdentityStorage = Pick<Storage, "getItem" | "setItem" | "removeItem">;

export function createConsoleIdentity(
  storage?: IdentityStorage,
  initialUsers = developmentUsers,
  source: UserDirectorySource = new MockUserDirectorySource(initialUsers)
) {
  function freezeUser(user: ConsoleUser, access?: ConsoleUser["access"]): ConsoleUser {
    const copy = {
      ...user,
      projectIds: Object.freeze([...user.projectIds]),
      ...(user.workerGroupIds
        ? { workerGroupIds: Object.freeze([...user.workerGroupIds]) }
        : {})
    };
    if (access)
      Object.defineProperty(copy, "access", { value: access, enumerable: false });
    return Object.freeze(copy);
  }
  const users = shallowRef<readonly ConsoleUser[]>([]);
  const selected = shallowRef<ConsoleUser | null>(null);
  const generation = shallowRef(0);
  const ready = shallowRef(false);
  const loading = shallowRef(false);
  const error = shallowRef("");
  let accessKey: Login | null = null;
  let pending: Promise<boolean> | undefined;
  // Advanced by login, logout and local writes; a late directory read from an older state is discarded.
  let epoch = 0;
  try {
    const restored = storage?.getItem(accessKeyStorageKey) ?? null;
    if (isAccessKey(restored)) accessKey = restored;
    else if (restored !== null) storage?.removeItem(accessKeyStorageKey);
  } catch {
    /* Storage is optional. */
  }
  const remember = (key: Login | null, id?: string) => {
    accessKey = key;
    setSessionAccessKey(key);
    try {
      const saved =
        source instanceof MockUserDirectorySource
          ? source.sessionReference(typeof key === "string" ? key : null, id)
          : typeof key === "string"
            ? key
            : null;
      if (saved) storage?.setItem(accessKeyStorageKey, saved);
      else storage?.removeItem(accessKeyStorageKey);
    } catch {
      /* In-memory login still works. */
    }
  };
  function applyDirectory(snapshot: UserDirectory) {
    installRoles(snapshot.roles);
    users.value = Object.freeze(snapshot.users.map((user) => freezeUser(user)));
  }
  // A changed authority invalidates callers captured by the previous view.
  async function admit(key: Login, observed: number, replaceLogin: boolean) {
    const admitted = await source.authenticate(key);
    const current = selected.value;
    if (observed !== epoch) return false;
    if (!replaceLogin && current && !sameAccess(current, admitted)) {
      forget("角色或权限已变更，请重新登录。");
      return false;
    }
    const snapshot = !admitted.role.permissions.includes("users.manage")
      ? { roles: [admitted.role], users: [admitted.user] }
      : await source.load(key);
    if (observed !== epoch) return false;
    applyDirectory(snapshot);
    remember(key, admitted.user.userId);
    if (replaceLogin || !current)
      selected.value = freezeUser(admitted.user, admitted.role);
    return true;
  }
  function forget(reason = "") {
    epoch++;
    error.value = reason;
    remember(null);
    const wasLoggedIn = selected.value !== null;
    selected.value = null;
    users.value = Object.freeze([]);
    // A revoked or logged-out login tears down every view that captured it.
    installRoles([]);
    if (wasLoggedIn) generation.value++;
  }
  function forgetExpired() {
    forget(
      typeof accessKey === "string"
        ? "访问密钥已失效，请重新登录。"
        : "登录已失效，请重新登录。"
    );
  }
  async function load(force = false): Promise<boolean> {
    if (pending) return pending;
    if (ready.value && !force) return true;
    loading.value = true;
    error.value = "";
    const observed = epoch;
    pending = (async () => {
      try {
        if (!accessKey && !ready.value && source instanceof ApiUserDirectorySource)
          accessKey = restoreBrowser() ?? null;
        if (accessKey) await admit(accessKey, observed, false);
        ready.value = true;
        return true;
      } catch (cause) {
        if (cause instanceof TaskApiError && cause.status === 401) {
          if (observed === epoch) forgetExpired();
          ready.value = true;
          return true;
        }
        if (observed === epoch)
          error.value = cause instanceof Error ? cause.message : "无法读取用户目录";
        return false;
      }
    })().finally(() => {
      // Even a first visit with no credentials must release the shared read.
      loading.value = false;
      pending = undefined;
    });
    return pending;
  }
  async function write<T>(
    send: (caller: TaskCaller) => Promise<T>,
    publish: (result: T) => void
  ) {
    const current = selected.value;
    if (!current || !accessKey || !canUseConsole(current, "users.manage"))
      throw new Error("当前用户没有用户管理权限");
    const caller = requireCaller(
      withAccessKey({ userId: current.userId, role: current.role }, accessKey)
    );
    try {
      const result = await send(caller);
      if (selected.value === current) publish(result);
      return result;
    } catch (cause) {
      if (
        selected.value === current &&
        cause instanceof TaskApiError &&
        cause.status === 401
      )
        forgetExpired();
      throw cause;
    }
  }
  function replaceLocal(saved: ConsoleUser) {
    epoch++;
    users.value = Object.freeze([
      ...users.value.filter((entry) => entry.userId !== saved.userId),
      freezeUser(saved)
    ]);
  }
  return {
    get users() {
      return users.value;
    },
    ready: computed(() => ready.value),
    loading: computed(() => loading.value),
    error: computed(() => error.value),
    load,
    get canRestore() {
      return accessKey !== null;
    },
    createRole(input: NewRole) {
      return write(
        (caller) => source.createRole(caller, input),
        (saved) => {
          epoch++;
          installRoles([
            ...Object.values(roles).filter((r) => r.id !== saved.id),
            saved
          ]);
        }
      );
    },
    providerGroups() {
      return write(
        (caller) => source.providerGroups(caller),
        () => {}
      );
    },
    replaceWorkerGroups(userId: string, groups: string[], expected?: string[]) {
      return write(
        (caller) => source.replaceWorkerGroups(caller, userId, groups, expected),
        replaceLocal
      );
    },
    saveUser(input: ConsoleUser, existingUserId?: string) {
      return write(
        (caller) => source.save(caller, input, existingUserId),
        replaceLocal
      );
    },
    /** Returns the new key once; it is not retained by the store. */
    issueAccessKey(userId: string) {
      return write(
        (caller) => source.issueKey(caller, userId),
        () => {
          const target = users.value.find((entry) => entry.userId === userId);
          if (target) replaceLocal({ ...target, hasAccessKey: true, enabled: true });
        }
      );
    },
    setEnabled(userId: string, enabled: boolean) {
      return write(
        (caller) => source.setEnabled(caller, userId, enabled),
        replaceLocal
      );
    },
    clearAccessKey(userId: string) {
      return write((caller) => source.clearKey(caller, userId), replaceLocal);
    },
    current: computed(() => selected.value),
    generation: computed(() => generation.value),
    requireCurrent(): ConsoleUser {
      if (!selected.value) throw new Error("请先登录控制台");
      return selected.value;
    },
    /** The captured caller authenticates with this login's key, even after a later login. */
    requireCaller(): TaskCaller {
      if (!selected.value || !accessKey) throw new Error("请先登录控制台");
      return requireCaller(
        withAccessKey(
          {
            userId: selected.value.userId,
            role: selected.value.role,
            access: selected.value.access
          },
          accessKey
        )
      );
    },
    async login(key: string) {
      const candidate = key.trim();
      if (!isAccessKey(candidate)) throw new Error("请输入以 xak_ 开头的有效访问密钥");
      const observed = ++epoch;
      loading.value = true;
      error.value = "";
      try {
        if (!(await admit(candidate, observed, true)))
          throw new Error("登录已被新的操作替代");
        ready.value = true;
        generation.value++;
      } catch (cause) {
        if (cause instanceof TaskApiError && cause.status === 401)
          throw new Error("访问密钥无效或已被清除", { cause });
        throw cause;
      } finally {
        loading.value = false;
      }
    },
    logout() {
      if (accessKey && typeof accessKey !== "string") {
        void logoutBrowser()
          .then((ok) => {
            if (ok) forget();
          })
          .catch(() => window.alert("退出未确认，请重试"));
        return;
      }
      forget();
    }
  };
}
function browserStorage() {
  try {
    return typeof window === "undefined" ? undefined : window.sessionStorage;
  } catch {
    return undefined;
  }
}
function directorySource() {
  if (import.meta.env.VITE_RUNTIME_DATA_SOURCE !== "mock")
    return new ApiUserDirectorySource();
  if (__LLM_DEMO__) return demoDirectory();
  return new MockUserDirectorySource();
}
export const consoleUserSource = directorySource();
export const consoleIdentity = createConsoleIdentity(
  browserStorage(),
  [],
  consoleUserSource
);
export function identityLabel(userId?: string) {
  return (
    consoleIdentity.users.find((entry) => entry.userId === userId)?.displayName ??
    userId ??
    "未提供"
  );
}
export function captureTaskCaller(): TaskCaller {
  return consoleIdentity.requireCaller();
}
