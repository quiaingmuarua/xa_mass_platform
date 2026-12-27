<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { CopyDocument, Plus, Refresh, Search } from "@element-plus/icons-vue";
import {
  agentDirectory,
  agentStatus,
  agentName,
  issuedLogin,
  type Agent
} from "../shared/agents";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { usd } from "../shared/pricing";
import { pagePaths } from "../pages";

const props = defineProps<{ base: string; canEnroll: boolean }>();
const { request } = useWorkspaceApi();
const list = shallowRef<Agent[]>([]);
const search = ref(""),
  state = ref("all"),
  loading = ref(false),
  failure = ref(""),
  monthly = ref("");
const error = ref(""),
  saving = ref(false),
  unconfirmed = ref(false),
  copied = ref(false),
  show = ref(false);
const id = ref(""),
  name = ref(""),
  issued = ref("");
const actions = {
  create: "创建代理商",
  name: "修改名称",
  "access-key": "重新签发登录密钥",
  disable: "停用代理商"
};
const action = ref<keyof typeof actions>();
const target = shallowRef<Agent>();
const title = computed(() =>
  issued.value
    ? "保存代理商登录密钥"
    : action.value === "access-key" && !target.value?.enabled
      ? "重新启用代理商"
      : action.value
        ? actions[action.value]
        : ""
);
const visible = computed(() =>
  list.value.filter(
    (a) =>
      (state.value === "all" || a.enabled === (state.value === "enabled")) &&
      agentName(a).toLowerCase().includes(search.value.trim().toLowerCase())
  )
);
const life = new AbortController();
let read: AbortController | undefined;
async function load() {
  read?.abort();
  read = new AbortController();
  const signal = read.signal;
  loading.value = true;
  failure.value = monthly.value = "";
  try {
    const data = agentDirectory.parse(await request(props.base, signal, "/agents"));
    if (signal.aborted) return;
    list.value = data;
  } catch (e) {
    if (signal.aborted) return;
    list.value = [];
    failure.value =
      e instanceof WorkspaceApiError ? e.message : "无法读取代理商，请重试。";
    return;
  } finally {
    if (!signal.aborted) loading.value = false;
  }
  if (!list.value.length) return;
  monthly.value = "本月累计加载中";
  try {
    const rows = agentDirectory.parse(
      await request(props.base, signal, "/agents?period=month")
    );
    if (signal.aborted) return;
    const totals = new Map(rows.map((row) => [row.userId, row.month]));
    list.value = list.value.map((row) => ({ ...row, month: totals.get(row.userId) }));
    const latest = rows.find((a) => a.month)?.month?.freshness;
    monthly.value = latest
      ? "本月累计更新于 " +
        new Date(latest.updatedAt).toLocaleString("zh-CN") +
        (latest.status === "delayed" ? " · 新调用尚未全部计入" : "")
      : "";
  } catch {
    if (!signal.aborted) monthly.value = "本月累计暂不可用，账号管理仍可使用。";
  }
}
function close() {
  action.value = undefined;
  issued.value = error.value = id.value = name.value = "";
  target.value = undefined;
  show.value = copied.value = unconfirmed.value = false;
}
function open(op: keyof typeof actions, agent?: Agent) {
  close();
  action.value = op;
  target.value = agent;
  id.value = agent?.userId ?? "";
  name.value = agent?.displayName ?? "";
}
async function save() {
  const op = action.value;
  if (!op || issued.value || saving.value || unconfirmed.value) return;
  const create = op === "create";
  const userId = id.value,
    displayName = name.value.trim();
  if (!displayName || !/^[1-9a-z][a-z0-9]{3,8}$/.test(userId)) {
    error.value = "请输入有效的用户 ID 和显示名称。";
    return;
  }
  saving.value = true;
  error.value = "";
  try {
    const result = await request(
      props.base,
      life.signal,
      create ? "/agents" : "/agents/" + userId + "/" + op,
      create ? { userId, displayName } : op === "name" ? { displayName } : {}
    );
    if (life.signal.aborted) return;
    if (create || op === "access-key") {
      const data = issuedLogin.parse(result);
      if (data.userId !== userId) throw new Error();
      issued.value = data.accessKey;
    } else {
      const data = agentStatus.parse(result);
      if (
        data.userId !== userId ||
        (op === "disable" && data.enabled) ||
        (op === "name" && data.displayName !== displayName)
      )
        throw new Error();
      close();
    }
    void load();
  } catch (e) {
    if (life.signal.aborted) return;
    const status = e instanceof WorkspaceApiError ? e.status : 0;
    if (status === 409) error.value = "用户 ID 已存在或目录已变化，请核对后再试。";
    else if (status === 400) error.value = "请核对用户 ID 和显示名称。";
    else if (e instanceof WorkspaceApiError && e.status === 403)
      error.value = e.permissionDenied ? "当前账号没有管理权限。" : e.message;
    else if (status === 404) error.value = "当前代理商不可用，请刷新名单。";
    else {
      unconfirmed.value = true;
      error.value =
        "保存结果未确认。请关闭后刷新核对账号。已创建但未收到密钥时，可重新签发。";
    }
  } finally {
    saving.value = false;
  }
}
async function copy() {
  try {
    await navigator.clipboard.writeText(issued.value);
    copied.value = true;
  } catch {
    show.value = true;
    error.value = "请选中密钥手动复制。";
  }
}
function leave() {
  read?.abort();
  life.abort();
  close();
  list.value = [];
}
onMounted(load);
window.addEventListener("pagehide", leave);
onBeforeUnmount(() => {
  window.removeEventListener("pagehide", leave);
  leave();
});
</script>
<template>
  <div class="agency">
    <header class="llm-heading">
      <div>
        <h2>
          代理商账号 <small>{{ list.length }}</small>
        </h2>
        <p>代理商只读名下客户的消费。客户在开通时确定归属，消费价格由用户组决定。</p>
      </div>
      <button
        v-if="canEnroll"
        class="llm-button primary-action"
        @click="open('create')"
      >
        <Plus />创建代理商
      </button>
    </header>
    <div class="agency-tools">
      <label
        ><Search /><input
          v-model="search"
          type="search"
          aria-label="搜索代理商"
          placeholder="代理商名称或 ID"
      /></label>
      <select v-model="state" aria-label="账号状态">
        <option value="all">全部状态</option>
        <option value="enabled">已启用</option>
        <option value="disabled">已停用</option>
      </select>
      <button class="llm-button" :disabled="loading" @click="load">
        <Refresh />刷新
      </button>
    </div>
    <p v-if="failure" class="llm-warning" role="alert">{{ failure }}</p>
    <p v-else-if="monthly" class="llm-help" role="status">{{ monthly }}</p>
    <p v-if="list.some((a) => a.month?.gap)" class="llm-warning" role="status">
      本月统计可能不完整，金额仅含已记录的成功消费。
    </p>
    <section class="llm-panel">
      <p v-if="loading && !list.length" class="llm-empty">正在读取代理商…</p>
      <div v-else-if="!visible.length" class="llm-empty">
        {{ list.length ? "没有匹配的代理商" : "暂无代理商。创建后可为其开通客户。" }}
      </div>
      <div v-else class="agency-table">
        <table>
          <thead>
            <tr>
              <th>代理商</th>
              <th>状态</th>
              <th>名下客户</th>
              <th>本月活跃</th>
              <th>本月实际消费 · USD</th>
              <th>管理</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="a in visible" :key="a.userId">
              <td>
                <strong>{{ a.displayName }}</strong
                ><small>{{ a.userId }}</small>
              </td>
              <td>
                <span class="account-state" :class="{ enabled: a.enabled }">{{
                  a.enabled ? "已启用" : "已停用"
                }}</span>
              </td>
              <td>
                <router-link
                  :to="{
                    path: pagePaths.customers,
                    query: { tab: 'list', agentId: a.userId, period: 'month' }
                  }"
                  >{{ a.customers }} 位客户</router-link
                >
              </td>
              <td>{{ a.month?.activeCustomers ?? "—" }}</td>
              <td>
                <router-link
                  :to="{
                    path: pagePaths.customers,
                    query: { agentId: a.userId, period: 'month' }
                  }"
                  :title="usd(a.month?.consumptionUsd, true)"
                  >{{ usd(a.month?.consumptionUsd) }}</router-link
                >
                <small v-if="a.month && a.month.valued < a.month.completed"
                  >{{ a.month.completed - a.month.valued }} 次未计入</small
                >
                <small v-else-if="!a.month && !monthly">未启用统计</small>
              </td>
              <td>
                <div class="agent-actions">
                  <router-link
                    v-if="a.enabled && canEnroll"
                    :to="{ path: pagePaths.members, query: { agentId: a.userId } }"
                    >开通客户</router-link
                  >
                  <button class="llm-text" @click="open('name', a)">改名</button>
                  <button class="llm-text" @click="open('access-key', a)">
                    {{ a.enabled ? "重签密钥" : "重新启用" }}
                  </button>
                  <button v-if="a.enabled" class="llm-text" @click="open('disable', a)">
                    停用
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <p class="llm-muted">
      活跃客户指本月至少有一次成功调用的客户。账期按平台报告时区划分。
    </p>
    <ElDialog
      :model-value="!!action"
      :title="title"
      width="min(450px,94vw)"
      :close-on-click-modal="false"
      :close-on-press-escape="!saving && !issued"
      :show-close="!saving && !issued"
      @close="close"
    >
      <div v-if="issued" class="editor">
        <strong>{{ name }} · {{ id }}</strong>
        <p>
          密钥只展示一次。请通过可信渠道交付，代理商使用 XA LLM 登录页访问客户消费。
        </p>
        <code>{{ show ? issued : "xak_••••••••••••••••••••••" }}</code>
        <div class="agent-actions">
          <button class="llm-text" @click="show = !show">
            {{ show ? "隐藏" : "显示密钥" }}
          </button>
          <button class="llm-button" @click="copy">
            <CopyDocument />{{ copied ? "已复制" : "复制密钥" }}
          </button>
        </div>
        <p v-if="error" role="alert">{{ error }}</p>
        <button class="llm-button primary-action" @click="close">已保存密钥</button>
      </div>
      <form v-else-if="action" class="editor" @submit.prevent="save">
        <label v-if="action === 'create'"
          >用户 ID<input
            v-model="id"
            required
            aria-label="代理商 ID"
            maxlength="9"
            autocomplete="off"
            placeholder="4～9 位小写字母或数字，首位不能为 0"
            :disabled="saving"
        /></label>
        <strong v-else-if="target">{{ agentName(target) }}</strong>
        <label v-if="action === 'create' || action === 'name'"
          >显示名称<input
            v-model="name"
            required
            maxlength="80"
            aria-label="代理商名称"
            placeholder="代理商名称"
            autocomplete="off"
            :disabled="saving"
        /></label>
        <p v-if="action === 'create'">
          该账号只能查看名下客户消费，不能调用模型或创建客户。角色固定。
        </p>
        <p v-if="action === 'access-key'">
          {{
            target?.enabled
              ? "原登录密钥会立即失效。"
              : "签发后恢复登录，可查看原有客户的全部历史消费。"
          }}
        </p>
        <p v-if="action === 'disable'">
          停用后登录密钥立即失效，不能再接收新客户。已有客户归属、模型权限与消费保持不变。
        </p>
        <p v-if="error" role="alert">{{ error }}</p>
        <div class="agent-actions end">
          <button type="button" class="llm-button" :disabled="saving" @click="close">
            取消
          </button>
          <button class="llm-button primary-action" :disabled="saving || unconfirmed">
            {{
              saving
                ? "正在保存…"
                : action === "create"
                  ? "创建并签发密钥"
                  : action === "disable"
                    ? "确认停用"
                    : "确认保存"
            }}
          </button>
        </div>
      </form>
    </ElDialog>
  </div>
</template>
<style scoped>
.agency,
.editor {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}
.agency p,
.editor p {
  margin: 0;
  color: var(--rv-text-secondary);
  line-height: 1.6;
  font-size: 13px;
}
.agency h2 {
  margin-bottom: 6px;
}
.agency small {
  color: var(--rv-text-secondary);
  font-weight: 400;
  font-size: 12px;
}
.agency td small {
  display: block;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.agency-tools,
.agent-actions,
.agency-tools label {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.agent-actions.end {
  justify-content: flex-end;
}
.agency-tools label {
  flex-wrap: nowrap;
  gap: 8px;
  flex: 1;
  max-width: 390px;
}
.agency-tools svg {
  width: 16px;
  color: var(--rv-text-secondary);
}
.agency-tools label,
.editor input,
.agency-tools select {
  border: 1px solid var(--rv-border);
  padding: 9px 12px;
  border-radius: 8px;
  color: var(--rv-text);
  background: var(--rv-surface);
}
.agency-tools input {
  border: 0;
  outline: none;
  min-width: 0;
  flex: 1;
  background: transparent;
  color: inherit;
}
.agency-tools label:focus-within {
  border-color: var(--rv-primary);
}
.agency-tools button {
  margin-left: auto;
}
.agency-table {
  overflow: auto;
}
.agency table {
  border-collapse: collapse;
  width: 100%;
  white-space: nowrap;
  text-align: left;
  font-size: 13px;
}
.agency :is(td, th) {
  padding: 16px;
  border-bottom: 1px solid var(--rv-border);
}
.agency td:first-child {
  white-space: normal;
  max-width: 230px;
  overflow-wrap: anywhere;
  min-width: 114px;
}
.agency th {
  font-weight: 500;
  color: var(--rv-text-secondary);
  background: var(--rv-bg);
}
.agency tr:last-child td {
  border-bottom: 0;
}
.account-state {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--rv-text-secondary);
}
.account-state::before {
  content: "";
  background: currentColor;
  width: 6px;
  height: 6px;
  border-radius: 50%;
}
.enabled {
  color: var(--el-color-success);
}
.editor label {
  display: grid;
  gap: 6px;
}
.editor code {
  background: var(--rv-bg);
  padding: 12px;
  overflow-wrap: anywhere;
  border-radius: 6px;
}
.agency [role="alert"],
.editor [role="alert"] {
  color: var(--el-color-danger);
}
</style>
