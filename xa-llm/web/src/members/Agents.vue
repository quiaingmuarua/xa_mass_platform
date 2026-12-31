<script setup lang="ts">
import ServiceBreakdown from "../shared/ServiceBreakdown.vue";
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { z } from "zod";
import { ElDialog } from "element-plus";
import { Refresh, Search } from "@element-plus/icons-vue";
import { agentDirectory, agentMonths, agentName, type Agent } from "../shared/agents";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { points } from "../shared/pricing";
import { pagePaths } from "../pages";

const props = defineProps<{ base: string; canEnroll: boolean; platform: boolean }>();
const { request } = useWorkspaceApi();
const list = shallowRef<Agent[]>([]);
const search = ref(""),
  state = ref("all"),
  loading = ref(false),
  failure = ref(""),
  monthly = ref("");
const offers = z.strictObject({
  invitation: z
    .strictObject({
      enabled: z.boolean(),
      enrolled: z.number().int(),
      giftPoints: z.string(),
      grantedPoints: z.string()
    })
    .nullish(),
  revision: z.string(),
  groups: z.array(
    z.strictObject({ id: z.string(), name: z.string(), selected: z.boolean() })
  )
});
const target = shallowRef<Agent>(),
  policy = shallowRef<z.infer<typeof offers>>();
const chosen = ref<string[]>([]),
  saving = ref(false),
  error = ref(""),
  notice = ref("");
let edit: AbortController | undefined;
async function editGrants(agent: Agent, save = false) {
  if (saving.value) return;
  edit?.abort();
  const { signal } = (edit = new AbortController());
  if (!save) {
    target.value = agent;
    policy.value = undefined;
    chosen.value = [];
  }
  error.value = notice.value = "";
  saving.value = true;
  try {
    const data = offers.parse(
      await request(
        props.base,
        signal,
        "/agents/" + agent.userId + "/offers",
        save ? { revision: policy.value!.revision, groups: chosen.value } : undefined
      )
    );
    if (signal.aborted) return;
    policy.value = data;
    chosen.value = data.groups.filter((g) => g.selected).map((g) => g.id);
    if (save) {
      target.value = undefined;
      notice.value =
        "已更新 " + agent.displayName + " 的可发放方案。已开通客户不受影响。";
    }
  } catch (e) {
    if (signal.aborted) return;
    policy.value = undefined;
    error.value =
      (e instanceof WorkspaceApiError ? e.message : "无法确认结果。") +
      "请关闭后重新核对。";
  } finally {
    if (!signal.aborted) saving.value = false;
  }
}
const visible = computed(() =>
  list.value.filter(
    (a) =>
      (state.value === "all" || a.enabled === (state.value === "enabled")) &&
      agentName(a).toLowerCase().includes(search.value.trim().toLowerCase())
  )
);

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
    const totals = agentMonths.parse(
      await request(props.base, signal, "/agents/statistics?period=month")
    );
    if (signal.aborted) return;
    list.value = list.value.map((row) => ({ ...row, month: totals[row.userId] }));
    const latest = Object.values(totals)[0]?.freshness;
    monthly.value = latest
      ? "本月累计更新于 " +
        new Date(latest.updatedAt).toLocaleString("zh-CN") +
        (latest.status === "delayed" ? " · 新调用尚未全部计入" : "")
      : "";
  } catch {
    if (!signal.aborted) monthly.value = "本月累计暂不可用，账号管理仍可使用。";
  }
}
function leave() {
  read?.abort();
  edit?.abort();
  list.value = [];
  target.value = undefined;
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
        <p>
          选择代理商可以发放的用户组。客户本人领取登录
          Key，代理商仅可查看名下客户的消费。
        </p>
      </div>
      <a v-if="platform" href="/?view=users" class="llm-button">管理平台账号</a>
    </header>
    <p v-if="notice" role="status">{{ notice }}</p>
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
        {{
          list.length
            ? "没有匹配的代理商"
            : "暂无代理商。请由平台管理员在控制台为代理商授权当前项目。"
        }}
      </div>
      <div v-else class="agency-table">
        <table>
          <thead>
            <tr>
              <th>代理商</th>
              <th>状态</th>
              <th>名下客户</th>
              <th>本月活跃</th>
              <th>本月消费计价合计 · 积分</th>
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
                  :title="points(a.month?.consumptionPoints, true)"
                  >{{ points(a.month?.consumptionPoints) }}</router-link
                >
                <small v-if="a.month"
                  >实扣合计 {{ points(a.month.debitedPoints, true) }}</small
                >
                <ServiceBreakdown :value="a.month?.services" />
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
                  <button
                    v-if="a.enabled && a.canEnroll && canEnroll"
                    class="llm-text"
                    @click="editGrants(a)"
                  >
                    可发放方案
                  </button>
                  <span v-else-if="!a.canEnroll">只读</span>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <p class="llm-muted">
      活跃客户指本月至少有一次成功对话或已结算成功视频的客户。账期按平台报告时区划分。
    </p>
    <ElDialog
      :model-value="!!target"
      title="可发放方案"
      width="min(470px,94vw)"
      :close-on-click-modal="false"
      @close="
        target = undefined;
        edit?.abort();
        saving = false;
      "
    >
      <div v-if="target" class="editor">
        <strong>{{ agentName(target) }} · XA LLM</strong>
        <p v-if="policy?.invitation">
          邀请开关{{ policy.invitation.enabled ? "已开启" : "已暂停" }} · 已开户
          {{ policy.invitation.enrolled }} 人 · 每人赠送 ${{
            policy.invitation.giftPoints
          }}
          · 累计赠送 {{ policy.invitation.grantedPoints }} 积分
        </p>
        <p>
          邀请链接仅能选择已获准的有效组。撤销后重新授权需要代理商重新确认邀请方案。人工开户仍可暂不分组。
        </p>
        <label v-for="group in policy?.groups" :key="group.id">
          <input v-model="chosen" type="checkbox" :value="group.id" />{{ group.name }}
        </label>
        <p v-if="policy && !policy.groups.length">请先创建并启用用户组。</p>
        <p v-if="error" role="alert">{{ error }}</p>
        <button
          class="llm-button primary-action"
          :disabled="saving || !policy"
          @click="editGrants(target, true)"
        >
          保存可发放方案
        </button>
      </div>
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
