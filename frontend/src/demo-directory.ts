import {
  developmentAccessKey,
  developmentUsers,
  developmentRoles,
  type ConsoleUser
} from "./development-users";
import type { RoleDefinition } from "./access-policy";
import { demoStoragePrefix } from "./access-session";
import { MockUserDirectorySource } from "./user-directory-source";

export const demoLogins = [
  { id: "admin", label: "管理员", key: developmentAccessKey("1000") },
  { id: "member", label: "普通用户", key: developmentAccessKey("alice") },
  { id: "supplier", label: "供应商", key: developmentAccessKey("host1") },
  { id: "agent", label: "代理商", key: developmentAccessKey("east") }
] as const;
const credentials = [
  ["owner", "委托开户", "member-issuer"],
  ["first", "新消费者", "member"],
  ["guide", "多渠道接入", "member"],
  ["viewer", "资源观察员", "viewer"],
  ["alice", "普通用户", "member"],
  ["east", "华东团队", "agent"]
] as const;
const users: ConsoleUser[] = [
  ...developmentUsers.map((u) => ({
    ...u,
    projectIds: u.allProjects ? [] : [...u.projectIds, "chat"]
  })),
  ...credentials.map(([userId, displayName, role]) => ({
    userId,
    displayName,
    role,
    projectIds: ["chat"]
  })),
  {
    userId: "host1",
    displayName: "推理供应商",
    role: "supplier",
    projectIds: [],
    workerGroupIds: ["chat-workers"]
  }
];
const roles: RoleDefinition[] = developmentRoles.map((r) => {
  if (!r.permissions.includes("platform.manage")) return r;
  return {
    ...r,
    permissions: [
      ...r.permissions,
      "chat.use",
      ...(r.permissions.includes("projects.manage")
        ? ["chat.members.create" as const]
        : [])
    ]
  };
});
for (const [id, label, permissions] of [
  ["member-issuer", "委托开户", ["chat.use", "chat.members.create"]],
  ["viewer", "资源观察员", ["chat.use", "runtime.view", "console.view"]]
] as const)
  roles.push({
    id,
    label,
    permissions,
    home: "/llm/",
    taskScope: "own",
    projectScope: "assigned"
  });

function storage() {
  try {
    return __LLM_DEMO__ && import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock"
      ? window.sessionStorage
      : undefined;
  } catch {
    return undefined;
  }
}
let active: MockUserDirectorySource | undefined;
export function demoDirectory() {
  return (active ??= new MockUserDirectorySource(users, roles, storage()));
}
let resetting = false;
export function resetInProgress() {
  return resetting;
}
export function resetDemo() {
  if (
    !__LLM_DEMO__ ||
    resetting ||
    !window.confirm(
      "将退出当前登录并清空本标签页的模拟账号、授权、资源和调用记录。继续吗？"
    )
  )
    return;
  resetting = true;
  const store = storage();
  if (store) {
    for (const key of Object.keys(store))
      if (key.startsWith(demoStoragePrefix)) store.removeItem(key);
  }
  location.replace(location.pathname.startsWith("/llm") ? "/llm/login" : "/");
}

const slot = demoStoragePrefix + "supplier";
export function activeSupplier() {
  return storage()?.getItem(slot);
}
export function offerCapacity(userId: string, enabled: boolean) {
  const account = demoDirectory()
    .snapshot()
    .users.find((u) => u.userId === userId);
  if (!account?.workerGroupIds?.includes("chat-workers") || !account.hasAccessKey)
    throw new Error("请先获得推理 WorkerGroup 授权");
  demoDirectory().resolveCaller(account, undefined, "workers.provide");
  if (enabled) storage()?.setItem(slot, userId);
  else storage()?.removeItem(slot);
}
