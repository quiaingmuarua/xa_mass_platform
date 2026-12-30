<script setup lang="ts">
import { activeProviders, refreshProviders } from "@/access-session";
import { runtimeViewerStoreKey } from "@/runtime-context";
import { consoleMockKey } from "@/console-mock";
import { computed, onBeforeUnmount, onMounted, reactive, ref, inject } from "vue";
import { ElDialog, ElDrawer, ElMessageBox } from "element-plus";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/message-box/style/css";
import UsdAccount from "@/credits/UsdAccount.vue";
import WorkerGrants from "./WorkerGrants.vue";
import RoleManagement from "./RoleManagement.vue";
import {
  can,
  canUseConsole,
  commonRoleLabels,
  customerManagementPreset,
  type Permission,
  permissionLabels
} from "@/access-policy";
import { normalizeTaskUserId } from "@/task-user-id";
import "element-plus/es/components/dialog/style/css";
import { consoleIdentity } from "@/console-identity";
import { projectEntrypoints, projectScope, roles, type RoleId } from "@/access-policy";
import type { ConsoleUser } from "@/development-users";
import { captureTaskCaller } from "@/console-identity";
import {
  createProjectSource,
  projectAccessDenied,
  type Project
} from "@/task-management/projects";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";

const workerStore = inject(runtimeViewerStoreKey, undefined);
const canViewWorkers = computed(
  () =>
    can(consoleIdentity.current.value, "users.manage") &&
    can(consoleIdentity.current.value, "runtime.view") &&
    can(consoleIdentity.current.value, "platform.use")
);
const config = parseRuntimeViewerConfig(import.meta.env);
const source = config.ok
  ? createProjectSource(
      config.value.apiBaseUrl,
      config.value.mode,
      captureTaskCaller(),
      inject(consoleMockKey, undefined)?.directory
    )
  : undefined;
const projects = ref<Project[]>([]);
const loading = ref(false);
const directoryError = ref("");
const notice = ref("");
const creditTarget = ref("");
const creditLookup = ref("");
const creditOpen = ref(false);
const creditUnsettled = ref(false);
function openCredits(userId: string) {
  try {
    creditTarget.value = normalizeTaskUserId(userId);
    creditOpen.value = true;
  } catch {
    notice.value = "请输入 4～9 位小写字母或数字的 userId";
  }
}
const saving = ref(false);
const keyBusy = ref("");
// The only copy of a newly issued key; cleared when its dialog closes and never stored.
const issued = ref<{ userId: string; accessKey: string } | null>(null);
const copied = ref(false);
const mock = import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock";
const opened = ref(false);
const editing = ref<string>();
const error = ref("");
const form = reactive({
  userId: "",
  displayName: "",
  role: "member" as RoleId,
  allProjects: false,
  projectIds: [] as string[]
});
const allProjects = computed(
  () => form.allProjects && definition.value?.projectScope === "all"
);
const tab = ref<"users" | "roles" | "workers">("users");
const target = ref<string>();
function showGrants(userId?: string) {
  target.value = userId;
  tab.value = "workers";
}
const definition = computed(() => roles[form.role]);
const saved = computed(() =>
  consoleIdentity.users.find((u) => u.userId === editing.value)
);
const savedPermissions = computed(() => {
  const user = saved.value;
  return user?.effectivePermissions?.filter((permission) =>
    canUseConsole(user, permission)
  );
});
const preset = (permission: Permission) =>
  !!definition.value?.permissions.includes(permission);
const customerManagement = computed(() => customerManagementPreset(definition.value));
const restricted = computed(
  () => !["admin", "member"].includes(form.role) && !customerManagement.value
);
const platform = computed(() => can(consoleIdentity.current.value, "platform.manage"));
const editingAgent = computed(
  () =>
    !!editing.value &&
    consoleIdentity.users.some(
      (u) => u.userId === editing.value && customerManagementPreset(roles[u.role])
    )
);
function roleChanged() {
  form.allProjects = false;
  form.projectIds = restricted.value && preset("chat.use") ? ["chat"] : [];
}
const roleOptions = computed(() =>
  Object.entries(roles)
    .filter(
      ([, role]) =>
        !editing.value || customerManagementPreset(role) === editingAgent.value
    )
    .map(([value, role]) => ({
      value,
      label: commonRoleLabels.get(value) ?? role.label
    }))
);
const projectOptions = computed(() => [
  ...new Set([
    ...projects.value
      .filter((p) => !customerManagement.value || p.agentEnrollment)
      .map((p) => p.projectId),
    ...(editing.value
      ? (consoleIdentity.users.find(
          (u) => u.userId === editing.value && u.role === form.role
        )?.projectIds ?? [])
      : [])
  ])
]);
let active = true;
let controller: AbortController | undefined;
async function loadProjects() {
  controller?.abort();
  const request = new AbortController();
  controller = request;
  loading.value = true;
  directoryError.value = "";
  try {
    if (!source) throw new Error("Project 目录配置不可用");
    const value = await source.list(request.signal);
    if (active && controller === request) projects.value = value;
  } catch (cause) {
    if (active && controller === request) {
      if (projectAccessDenied(cause)) projects.value = [];
      directoryError.value =
        cause instanceof Error ? cause.message : "无法读取 Project 目录";
    }
  } finally {
    if (active && controller === request) loading.value = false;
  }
}
onMounted(() => {
  void loadProjects();
  void consoleIdentity.loadDirectory();
});
onBeforeUnmount(() => {
  active = false;
  controller?.abort();
});
function open(user?: ConsoleUser) {
  editing.value = user?.userId;
  Object.assign(form, {
    userId: user?.userId ?? "",
    displayName: user?.displayName ?? "",
    role: user?.role ?? "member",
    allProjects: user?.allProjects ?? false,
    projectIds: [...(user?.projectIds ?? [])]
  });
  error.value = "";
  notice.value = "";
  opened.value = true;
}
async function save() {
  if (saving.value) return;
  saving.value = true;
  try {
    const prior = consoleIdentity.users.find((u) => u.userId === editing.value);
    if (
      prior?.enabled &&
      (prior.role !== form.role || !!prior.allProjects !== form.allProjects)
    )
      await ElMessageBox.confirm(
        "更改角色或管理范围会撤销原平台密钥和浏览器登录。没有其他可用登录方式时账号将停用。",
        "确认更改权限"
      );
    await consoleIdentity.saveUser(
      { ...form, projectIds: allProjects.value ? [] : [...form.projectIds] },
      editing.value
    );
    if (!active) return;
    notice.value = editing.value
      ? "用户已更新，新权限用于后续请求；页面入口请刷新或重新登录。"
      : "用户已新增；签发访问密钥后该用户即可登录。";
    opened.value = false;
  } catch (cause) {
    if (active) error.value = cause instanceof Error ? cause.message : "无法保存用户";
  } finally {
    if (active) saving.value = false;
  }
}
async function issueKey(user: ConsoleUser) {
  if (keyBusy.value) return;
  notice.value = "";
  error.value = "";
  try {
    if (!user.enabled)
      await ElMessageBox.confirm(
        "启用后保留的个人 API Key 也会按当前授权恢复使用。",
        "启用并签发平台密钥",
        { confirmButtonText: "启用并签发", cancelButtonText: "取消" }
      );
    if (user.hasAccessKey)
      await ElMessageBox.confirm(
        `为 ${user.displayName}（${user.userId}）重新签发访问密钥后，旧密钥立即失效。`,
        "重新签发访问密钥",
        { confirmButtonText: "重新签发", cancelButtonText: "取消", type: "warning" }
      );
    keyBusy.value = user.userId;
    const accessKey = await consoleIdentity.issueAccessKey(user.userId);
    if (active) {
      copied.value = false;
      issued.value = { userId: user.userId, accessKey };
    }
  } catch (cause) {
    if (active && cause instanceof Error) notice.value = cause.message;
  } finally {
    if (active) keyBusy.value = "";
  }
}
const refreshing = ref(false);
async function refreshUsers() {
  if (refreshing.value) return;
  refreshing.value = true;
  try {
    await Promise.all([
      consoleIdentity.loadDirectory(true),
      mock ? undefined : refreshProviders()
    ]);
  } finally {
    refreshing.value = false;
  }
}
function alternative(user: ConsoleUser) {
  return activeProviders.value?.some((name) => user.loginProviders?.includes(name));
}
async function changeState(user: ConsoleUser) {
  if (keyBusy.value) return;
  const enabled = !user.enabled;
  try {
    await ElMessageBox.confirm(
      enabled
        ? "恢复后可用已绑定身份登录，保留的个人 API Key 按当前授权恢复。"
        : "将撤销平台密钥及所有浏览器登录，停止个人 API Key 新调用。保留外部绑定、授权、钱包和历史记录。",
      (enabled ? "恢复账号 " : "停用账号 ") + user.userId
    );
    keyBusy.value = user.userId;
    await consoleIdentity.setEnabled(user.userId, enabled);
    if (active) notice.value = enabled ? "已恢复账号" : "已停用账号";
  } catch (e) {
    if (active && e instanceof Error) notice.value = e.message;
  } finally {
    if (active) keyBusy.value = "";
  }
}
async function clearKey(user: ConsoleUser) {
  if (keyBusy.value) return;
  notice.value = "";
  try {
    await ElMessageBox.confirm(
      `清除后 ${user.displayName}（${user.userId}）当前的访问密钥立即失效，可继续使用已绑定的外部登录方式和个人 API Key。`,
      "清除访问密钥",
      { confirmButtonText: "清除", cancelButtonText: "取消", type: "warning" }
    );
    keyBusy.value = user.userId;
    await consoleIdentity.clearAccessKey(user.userId);
    if (active) notice.value = `已清除 ${user.userId} 的访问密钥。`;
  } catch (cause) {
    if (active && cause instanceof Error) notice.value = cause.message;
  } finally {
    if (active) keyBusy.value = "";
  }
}
async function copyIssued() {
  if (!issued.value) return;
  try {
    await navigator.clipboard.writeText(issued.value.accessKey);
    copied.value = true;
  } catch {
    copied.value = false;
  }
}
function projectLabel(projectId: string) {
  const entry = projectEntrypoints.find((item) => item.projectId === projectId);
  return entry ? projectId : `${projectId}（暂无普通用户入口）`;
}
</script>
<template>
  <section class="user-management">
    <div v-if="platform" class="directory-tabs" role="group" aria-label="目录管理">
      <button :aria-pressed="tab === 'users'" @click="tab = 'users'">用户管理</button>
      <button :aria-pressed="tab === 'roles'" @click="tab = 'roles'">角色管理</button>
      <button :aria-pressed="tab === 'workers'" @click="showGrants()">
        Worker 授权
      </button>
    </div>
    <div v-if="!consoleIdentity.directoryReady.value" class="user-management__heading">
      <p v-if="consoleIdentity.directoryLoading.value" role="status">
        正在读取用户和角色…
      </p>
      <template v-else>
        <p role="alert">
          {{ consoleIdentity.directoryError.value || "没有可用的管理目录" }}
        </p>
        <el-button @click="refreshUsers">刷新用户</el-button>
      </template>
    </div>
    <RoleManagement v-else-if="tab === 'roles'" />
    <WorkerGrants v-else-if="tab === 'workers' && platform" :initial-user="target" />
    <template v-else>
      <header class="user-management__heading">
        <div>
          <h1>用户管理</h1>
          <p>配置用户角色、Project 授权和访问密钥。</p>
        </div>
        <div>
          <el-button
            :loading="refreshing || consoleIdentity.directoryLoading.value"
            @click="refreshUsers"
            >刷新用户</el-button
          ><el-button type="primary" @click="open()">新增用户</el-button>
        </div>
      </header>
      <el-alert
        :title="
          mock
            ? '模拟账号和授权在本标签页共享，重置演示后恢复初始数据。'
            : '用户和角色由 Server 统一保存。修改对后续请求生效，密钥只在签发时显示一次。'
        "
        type="info"
        :closable="false"
      />
      <el-alert
        v-if="notice"
        :title="notice"
        type="success"
        :closable="false"
        role="status"
      />
      <el-alert
        v-if="!mock && activeProviders === null"
        type="warning"
        :closable="false"
        role="alert"
        title="暂时无法核对外部登录方式。请刷新用户后再清除密钥或恢复账号。"
      />
      <div v-if="directoryError" role="alert" class="user-management__error">
        {{ directoryError }}
        <el-button @click="loadProjects">重试 Project 目录</el-button>
      </div>
      <el-table :data="consoleIdentity.users" row-key="userId" aria-label="用户列表">
        <el-table-column prop="userId" label="userId" min-width="100" />
        <el-table-column prop="displayName" label="名称" min-width="130" />
        <el-table-column label="角色" min-width="140"
          ><template #default="{ row }"
            >{{ roles[(row as ConsoleUser).role].label }} · {{ row.role }}</template
          ></el-table-column
        >
        <el-table-column label="支持的 Project" min-width="260"
          ><template #default="{ row }">
            <span v-if="projectScope(row) === 'all'">全部 Project</span>
            <template v-else-if="row.projectIds.length"
              ><el-tag
                v-for="id in row.projectIds"
                :key="id"
                class="user-management__project"
                >{{ id }}</el-tag
              ></template
            >
            <span v-else>未分配</span>
          </template></el-table-column
        >
        <el-table-column label="账号状态" min-width="100"
          ><template #default="{ row }">{{
            row.enabled ? "已启用" : "已停用"
          }}</template></el-table-column
        >
        <el-table-column label="外部登录" min-width="120"
          ><template #default="{ row }">{{
            row.loginProviders
              ?.map((name: string) => (name === "github" ? "GitHub" : "Google"))
              .join(" / ") || "—"
          }}</template></el-table-column
        >
        <el-table-column label="访问密钥" min-width="110"
          ><template #default="{ row }">{{
            (row as ConsoleUser).hasAccessKey ? "已签发" : "未签发"
          }}</template></el-table-column
        >
        <el-table-column label="Worker 授权" min-width="160">
          <template #default="{ row }">
            <el-button
              v-if="
                platform &&
                can(row, 'workers.provide') &&
                row.userId !== consoleIdentity.current.value?.userId
              "
              link
              type="primary"
              :aria-label="'Worker 授权 ' + row.userId"
              @click="showGrants(row.userId)"
              >{{
                row.workerGroupIds?.length
                  ? "已授权 " + row.workerGroupIds.length + " 组"
                  : "未授权"
              }}</el-button
            >
            <span v-else>{{
              row.workerGroupIds?.length
                ? "已授权 " + row.workerGroupIds.length + " 组"
                : "未授权"
            }}</span>
            <router-link
              v-if="canViewWorkers"
              style="margin-left: 8px"
              :aria-label="'查看 Worker ' + row.userId"
              :to="{
                path: '/runtime/workers',
                query: {
                  view: 'workers',
                  providerUserId: row.userId,
                  ...(workerStore?.activeWorkerGroupId
                    ? { group: workerStore.activeWorkerGroupId }
                    : {})
                }
              }"
              >查看 Worker</router-link
            >
          </template>
        </el-table-column>
        <el-table-column label="操作" width="360"
          ><template #default="{ row }">
            <span v-if="row.userId === consoleIdentity.current.value?.userId"
              >当前登录用户</span
            >
            <template v-else>
              <el-button :aria-label="`编辑用户 ${row.userId}`" @click="open(row)"
                >编辑</el-button
              >
              <el-button
                :aria-label="`签发访问密钥 ${row.userId}`"
                :loading="keyBusy === row.userId"
                @click="issueKey(row)"
                >{{
                  row.hasAccessKey
                    ? "重新签发"
                    : row.enabled
                      ? "签发密钥"
                      : "启用并签发密钥"
                }}</el-button
              >
              <el-button
                v-if="row.hasAccessKey && alternative(row)"
                :aria-label="`清除访问密钥 ${row.userId}`"
                :disabled="keyBusy === row.userId"
                @click="clearKey(row)"
                >清除密钥</el-button
              >
              <el-button
                v-if="row.enabled || alternative(row)"
                :disabled="!!keyBusy"
                @click="changeState(row)"
                >{{ row.enabled ? "停用账号" : "恢复账号" }}</el-button
              >
            </template>
            <el-button
              v-if="can(consoleIdentity.current.value, 'credits.manage')"
              :aria-label="`平台钱包 ${row.userId}`"
              @click="openCredits(row.userId)"
              >钱包</el-button
            >
          </template></el-table-column
        >
      </el-table>
      <form
        v-if="can(consoleIdentity.current.value, 'credits.manage')"
        class="credit-lookup"
        @submit.prevent="openCredits(creditLookup)"
      >
        <el-input
          v-model="creditLookup"
          aria-label="查询余额 userId"
          placeholder="按 userId 查询钱包"
        />
        <el-button native-type="submit">查询钱包</el-button>
      </form>
      <el-drawer
        v-model="creditOpen"
        title="平台钱包 · USD"
        size="min(100vw, 1000px)"
        destroy-on-close
        :close-on-click-modal="!creditUnsettled"
        :close-on-press-escape="!creditUnsettled"
        :show-close="!creditUnsettled"
      >
        <UsdAccount
          v-if="creditOpen"
          :key="creditTarget"
          :user-id="creditTarget"
          @unsettled="creditUnsettled = $event"
        />
      </el-drawer>
      <p class="user-management__note">
        管理员默认只管理获授权的 Project，启用全平台管理后才能管理全部 Project。
        普通成员只能在获授权的 Project 中管理本人任务。
      </p>
      <el-dialog
        :model-value="issued !== null"
        title="访问密钥已签发"
        width="min(560px, 94vw)"
        destroy-on-close
        :close-on-click-modal="false"
        @close="issued = null"
      >
        <div v-if="issued" class="user-management__issued">
          <p>
            请把下面的密钥私下交给 <strong>{{ issued.userId }}</strong
            >。关闭后无法再次查看；旧密钥（如有）已失效。
          </p>
          <el-input :model-value="issued.accessKey" readonly aria-label="新访问密钥" />
          <el-button @click="copyIssued">{{
            copied ? "已复制" : "复制密钥"
          }}</el-button>
        </div>
        <template #footer
          ><el-button type="primary" @click="issued = null"
            >我已保存，关闭</el-button
          ></template
        >
      </el-dialog>
      <el-dialog
        v-model="opened"
        :title="editing ? '编辑用户' : '新增用户'"
        width="min(520px, 94vw)"
        destroy-on-close
        :close-on-click-modal="!saving"
        :close-on-press-escape="!saving"
        :show-close="!saving"
      >
        <form
          id="console-user-form"
          class="user-management__form"
          @submit.prevent="save"
        >
          <label
            >userId<el-input
              v-model="form.userId"
              aria-label="userId"
              :disabled="!!editing"
              placeholder="4～9 位小写字母或数字"
          /></label>
          <label
            >名称<el-input
              v-model="form.displayName"
              aria-label="用户名称"
              :maxlength="80"
          /></label>
          <label
            >账号用途<el-select
              v-model="form.role"
              aria-label="用户角色"
              @change="roleChanged"
            >
              <el-option
                v-for="role in roleOptions.filter((r) => commonRoleLabels.has(r.value))"
                :key="role.value"
                :value="role.value"
                :label="`${role.label} · ${role.value}`"
              />
              <el-option-group
                v-if="roleOptions.some((r) => !commonRoleLabels.has(r.value))"
                label="高级 · 自定义及既有受限角色"
              >
                <el-option
                  v-for="role in roleOptions.filter(
                    (r) => !commonRoleLabels.has(r.value)
                  )"
                  :key="role.value"
                  :value="role.value"
                  :label="`${role.label} · ${role.value}`"
                />
              </el-option-group> </el-select
          ></label>
          <label v-if="definition?.projectScope === 'all'" class="platform-scope">
            <input
              v-model="form.allProjects"
              type="checkbox"
              @change="form.projectIds = []"
            />
            全平台管理（含账号、角色和共享资源）
          </label>
          <details v-if="saved && savedPermissions" class="permission-details">
            <summary>
              {{ saved.enabled ? "当前有效权限" : "启用后的权限" }} ·
              {{ savedPermissions.length }} 项
            </summary>
            <p>
              {{
                savedPermissions.map((p) => permissionLabels[p]).join(" · ") ||
                "当前没有业务权限"
              }}
            </p>
          </details>
          <p v-if="restricted">
            <template v-if="preset('workers.provide')"
              >此账号只用于执行资源接入。保存后到「Worker 授权」指定可注册的
              WorkerGroup。</template
            >
            <template v-else>
              {{
                preset("chat.use")
                  ? "限 chat 项目，模型仍需单独授权。"
                  : "无需授予 Project。"
              }}
              {{ preset("chat.members.create") ? "允许按授权开通普通成员。" : "" }}
              {{ preset("runtime.view") ? "可跨 Project 查看资源与调度信息。" : "" }}
            </template>
          </p>
          <template v-else>
            <label
              >{{
                customerManagement
                  ? "可代理的 Project"
                  : preset("projects.manage")
                    ? "管理的 Project"
                    : "支持的 Project"
              }}
              <span v-if="allProjects">全部 Project</span>
              <el-select
                v-else
                v-model="form.projectIds"
                multiple
                aria-label="支持的 Project"
                :loading="loading"
                :disabled="loading || !!directoryError"
                placeholder="选择 Project，可暂不分配"
              >
                <el-option
                  v-for="id in projectOptions"
                  :key="id"
                  :value="id"
                  :label="projectLabel(id)"
                />
              </el-select>
            </label>
            <p v-if="form.role === 'member' && form.projectIds.length">
              已选项目决定业务入口，任务仅限本人。模型使用还需在 XA LLM 中授权。
            </p>
            <p
              v-if="
                form.role === 'member' &&
                saved?.projectIds.includes('chat') &&
                !form.projectIds.includes('chat')
              "
              role="alert"
            >
              移除 chat 将停止模型消费，保留账号、分组、个人 Key 和消费历史。
            </p>
            <p v-if="!allProjects && !form.projectIds.length">
              未选择 Project，该账号不会获得项目权限。
            </p>
            <p v-if="preset('chat.customers.view')">
              仅列出支持代理业务的项目和已有授权。已有授权可移除。<span
                v-if="preset('customers.create')"
                >可发放的用户组在 XA LLM 配置。</span
              ><span v-else>当前角色只可查看所属客户消费。</span>
            </p>
          </template>
          <el-alert
            v-if="error"
            :title="error"
            type="error"
            :closable="false"
            role="alert"
          />
        </form>
        <template #footer
          ><el-button :disabled="saving" @click="opened = false">取消</el-button
          ><el-button
            type="primary"
            native-type="submit"
            form="console-user-form"
            :loading="saving"
            :disabled="!allProjects && (loading || !!directoryError)"
            >保存用户</el-button
          ></template
        >
      </el-dialog>
    </template>
  </section>
</template>
<style scoped>
.directory-tabs {
  display: flex;
  gap: 26px;
  border-bottom: 1px solid var(--el-border-color);
}
.directory-tabs button {
  border: 0;
  background: none;
  color: var(--el-text-color-secondary);
  cursor: pointer;
  font-size: 15px;
  padding: 4px 0 12px;
}
.directory-tabs button[aria-pressed="true"] {
  color: var(--el-color-primary);
  box-shadow: 0 2px 0 0 currentColor;
  font-weight: 600;
}

.user-management {
  display: grid;
  gap: 20px;
}
.credit-lookup {
  display: flex;
  gap: 12px;
  max-width: 600px;
}
.user-management__heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.user-management__heading h1 {
  margin: 0 0 8px;
  font-size: 24px;
}
.user-management__heading p,
.user-management__note {
  margin: 0;
  color: var(--rv-muted);
}
.user-management__project {
  margin: 3px 6px 3px 0;
}
.user-management__form {
  display: grid;
  gap: 20px;
}
.user-management__form label {
  display: grid;
  gap: 8px;
}
.user-management__form .platform-scope {
  display: flex;
  align-items: center;
  cursor: pointer;
}
.user-management__form p {
  margin: 0;
  color: var(--rv-muted);
  line-height: 1.6;
}
.user-management__issued {
  display: grid;
  gap: 12px;
}
.user-management__issued p {
  margin: 0;
  line-height: 1.6;
}
.user-management__error {
  color: var(--el-color-danger);
}
</style>
