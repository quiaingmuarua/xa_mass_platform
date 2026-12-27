<script setup lang="ts">
import { onMounted, inject, onBeforeUnmount, ref, shallowRef } from "vue";
import { useRoute } from "vue-router";
import { agentDirectory, agentName, type Agent } from "../shared/agents";
import {
  Check,
  View,
  Hide,
  User,
  UserFilled,
  Key,
  CopyDocument
} from "@element-plus/icons-vue";
import { TaskApiError } from "@/task-caller";
import { isAccessKey } from "@/access-session";
import { captureTaskCaller } from "../identity";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { previewModeKey } from "../shared/context";
import CopyValue from "../shared/CopyValue.vue";
import type { ChatCatalog } from "../chat/source";
const props = defineProps<{
  base: string;
  catalog?: ChatCatalog;
  canGrant?: boolean;
  manageAgents?: boolean;
  initialGroup?: string;
}>();
const emit = defineEmits<{ grant: [user: string] }>();
const { request } = useWorkspaceApi();
const preview = inject(previewModeKey, false);
function deliver() {
  const user = issued.value?.userId;
  if (!user || !props.canGrant) return;
  clear();
  emit("grant", user);
}
const address = location.origin + "/llm/";
const id = ref(""),
  name = ref(""),
  busy = ref(false),
  visible = ref(false),
  error = ref(""),
  copied = ref("");
type Enrollment = {
  id: string;
  name: string;
  recommended: boolean;
  authorization: string;
  models: number;
  channels: number;
};
const groupId = ref("");
const route = props.manageAgents ? useRoute() : undefined;
const agentPreset = typeof route?.query.agentId === "string" ? route.query.agentId : "";
const agentId = ref(agentPreset);
const agents = shallowRef<Agent[]>([]);
const agentError = ref("");
const loadingAgents = ref(false);
async function loadAgents() {
  if (!props.manageAgents) return;
  loadingAgents.value = true;
  agentError.value = "";
  try {
    const all = agentDirectory.parse(
      await request(props.base, lifetime.signal, "/agents")
    );
    if (lifetime.signal.aborted) return;
    agents.value = all.filter((a) => a.enabled);
    if (agentId.value && !agents.value.some((a) => a.userId === agentId.value))
      agentError.value = "指定代理商不可用。请重新选择归属。";
  } catch {
    agentError.value = "代理商名单读取失败。可重试，或明确选择直营。";
  } finally {
    loadingAgents.value = false;
  }
}
const options = ref<Enrollment[]>([]);
const pendingGroups = ref(false);
async function loadGroups() {
  if (!props.catalog?.consumptionEnabled && !preview) return;
  pendingGroups.value = true;
  try {
    const caller = captureTaskCaller();
    options.value = (await request(
      props.base,
      lifetime.signal,
      "/members/groups",
      undefined,
      caller
    )) as Enrollment[];
    if (props.initialGroup) {
      groupId.value = options.value.find((g) => g.id === props.initialGroup)?.id ?? "";
      if (!groupId.value) error.value = "所选分组已不可用，请重新核对分组。";
      return;
    }
    groupId.value =
      options.value.find((g) => g.recommended)?.id ??
      (!props.canGrant && options.value.length === 1 ? options.value[0].id : "");
  } catch {
    error.value = "用户组读取失败，可重试或稍后分配。";
  } finally {
    pendingGroups.value = false;
  }
}
onMounted(loadGroups);
onMounted(loadAgents);
const issued = shallowRef<{
  groupId?: string;
  userId: string;
  displayName: string;
  accessKey: string;
}>();
const lifetime = new AbortController();
const unknown = "创建结果未确认。请联系平台管理员核对账号，避免重复开通。";
const uncertain = ref(false);
async function create() {
  if (
    busy.value ||
    issued.value ||
    uncertain.value ||
    loadingAgents.value ||
    agentError.value
  )
    return;
  const userId = id.value,
    displayName = name.value.trim();
  if (
    !/^[1-9a-z][a-z0-9]{3,8}$/.test(userId) ||
    !displayName ||
    displayName.length > 80
  ) {
    error.value = "请检查用户 ID 和显示名称";
    return;
  }
  busy.value = true;
  error.value = "";
  try {
    const caller = captureTaskCaller();
    const result = (await request(
      props.base,
      lifetime.signal,
      "/members",
      {
        userId,
        displayName,
        ...(agentId.value ? { agentId: agentId.value } : {}),
        ...(groupId.value
          ? {
              groupId: groupId.value,
              authorization: options.value.find((g) => g.id === groupId.value)
                ?.authorization
            }
          : {})
      },
      caller
    )) as {
      userId?: string;
      displayName?: string;
      accessKey?: string;
      groupId?: string;
    };
    if (
      !lifetime.signal.aborted &&
      result.userId === userId &&
      result.displayName === displayName &&
      typeof result.accessKey === "string" &&
      isAccessKey(result.accessKey)
    )
      issued.value = {
        ...result,
        userId: result.userId,
        displayName: result.displayName,
        accessKey: result.accessKey
      };
    else throw new Error(unknown);
  } catch (e) {
    const status =
      e instanceof TaskApiError
        ? e.status
        : e instanceof WorkspaceApiError
          ? (e.status ?? 0)
          : 0;
    const failures: Record<number, string> = {
      400: "请检查用户 ID 和显示名称。",
      401: "登录已失效。",
      403:
        e instanceof WorkspaceApiError && !e.permissionDenied
          ? e.message
          : "当前身份没有成员开通权限。",
      404: "当前实例未启用成员开通。",
      409: "该 ID 不可用于开通，或用户目录无法写入。请核对后再试。"
    };
    if (e instanceof WorkspaceApiError && e.code === "agent_unavailable") {
      error.value = e.message;
      void loadAgents();
    } else error.value = failures[status] ?? unknown;
    uncertain.value = !failures[status];
  } finally {
    busy.value = false;
  }
}
async function copy() {
  if (!issued.value) return;
  try {
    await navigator.clipboard.writeText(issued.value.accessKey);
    copied.value = "已复制";
  } catch {
    copied.value = "请显示后手动复制";
  }
}
function clear() {
  issued.value = undefined;
  agentId.value = agentPreset;
  visible.value = false;
  id.value = name.value = error.value = copied.value = "";
}
function leave() {
  lifetime.abort();
  clear();
}
window.addEventListener("pagehide", leave);
onBeforeUnmount(() => {
  window.removeEventListener("pagehide", leave);
  leave();
});
</script>
<template>
  <section class="members">
    <header class="llm-heading">
      <div>
        <h2>{{ issued ? "成员已创建" : "创建个人访问账号" }}</h2>
        <p class="llm-muted">
          {{
            issued
              ? "请通过可信渠道将以下信息交付给本人。"
              : "为团队开发者开通 XA LLM，仅授予模型使用权限。"
          }}
        </p>
      </div>
    </header>
    <div class="llm-panel">
      <template v-if="issued">
        <p>
          用户组 · {{ options.find((g) => g.id === issued?.groupId)?.name ?? "未分配" }}
          <template v-if="manageAgents"> · 客户归属 {{ agentId || "直营" }}</template>
        </p>
        <div class="member-title">
          <span><Check /></span>
          <div>
            <b>{{ issued.displayName }}</b
            ><small>{{ issued.userId }}</small>
          </div>
        </div>
        <div
          v-for="[label, value] in [
            ['登录地址', address],
            ['API Base URL', base]
          ]"
          :key="label"
          class="delivery"
        >
          <strong>{{ label }}</strong>
          <div class="line">
            <code>{{ value }}</code
            ><CopyValue :label="label" :value="value" />
          </div>
        </div>
        <div class="delivery">
          <strong>Access Key</strong>
          <div class="line">
            <code>{{
              visible ? issued.accessKey : "xak_•••••••••••••••••••••••"
            }}</code>
            <button
              type="button"
              :aria-label="visible ? '隐藏密钥' : '显示密钥'"
              @click="visible = !visible"
            >
              <Hide v-if="visible" /><View v-else />
            </button>
            <button type="button" aria-label="复制密钥" @click="copy">
              <CopyDocument />
            </button>
          </div>
          <small aria-live="polite">{{ copied }}</small>
        </div>
        <div class="warn">
          <Key />初始密钥仅展示一次。离开或刷新后无法再次查看，遗失请联系平台管理员。
        </div>
        <footer>
          <button class="llm-button" :class="{ primary: !canGrant }" @click="clear">
            已完成交付
          </button>
          <button
            v-if="canGrant && !issued.groupId"
            type="button"
            class="llm-button primary"
            @click="deliver"
          >
            已保存凭据，前往分组授权
          </button>
        </footer>
      </template>
      <form v-else @submit.prevent="create">
        <div class="form-content">
          <div class="inputs">
            <label
              >用户 ID<input
                v-model="id"
                placeholder="alice01"
                required
                pattern="[1-9a-z][0-9a-z]{3,8}"
                autocomplete="off"
                :disabled="busy || uncertain || pendingGroups"
            /></label>
            <small>4～9 位小写字母或数字，首位不能为 0。创建后不可修改。</small>
            <label
              >显示名称<input
                v-model="name"
                placeholder="Alice"
                required
                maxlength="80"
                autocomplete="off"
                :disabled="busy || uncertain"
            /></label>
            <small>用于标识成员，最长 80 个字符。</small>
            <template v-if="manageAgents">
              <label
                >客户归属
                <select
                  v-model="agentId"
                  aria-label="客户归属"
                  :disabled="busy || uncertain || loadingAgents"
                  @change="agentError = ''"
                >
                  <option value="">直营</option>
                  <option v-for="a in agents" :key="a.userId" :value="a.userId">
                    {{ agentName(a) }}
                  </option>
                </select>
              </label>
              <small
                >创建后不能变更归属。代理商可以查看该客户的消费，用户组决定消费权限和价格。</small
              >
              <p v-if="agentError" role="alert">
                {{ agentError }}
                <button type="button" class="llm-text" @click="loadAgents">重试</button>
                <button
                  type="button"
                  class="llm-text"
                  @click="
                    agentId = '';
                    agentError = '';
                  "
                >
                  确认为直营
                </button>
              </p>
            </template>
          </div>
          <aside>
            <strong><UserFilled />普通成员</strong>
            <section v-if="catalog?.consumptionEnabled || preview">
              <label
                >用户组<select
                  v-model="groupId"
                  aria-label="用户组"
                  :disabled="busy || pendingGroups"
                >
                  <option value="">暂不分组</option>
                  <option v-for="g in options" :key="g.id" :value="g.id">
                    {{ g.name }} · {{ g.channels }} 个渠道 · {{ g.models }} 个型号
                  </option>
                </select></label
              >
              <p v-if="!groupId">未分组的成员可登录，分配后才能创建个人 Key。</p>
              <button v-if="error" type="button" class="llm-text" @click="loadGroups">
                重新读取用户组
              </button>
            </section>
            <ul>
              <li
                v-for="permission in [
                  '使用已授权的模型',
                  '访问 Playground',
                  '查看本人调用及用量'
                ]"
                :key="permission"
              >
                <Check />{{ permission }}
              </li>
            </ul>
            <p>用户组决定可用的渠道和型号。成员无法管理账号或查看其他人的用量。</p>
          </aside>
        </div>
        <p v-if="error" role="alert">{{ error }}</p>
        <footer>
          <small><Key />成功后仅展示一次密钥</small
          ><button
            class="llm-button primary"
            :disabled="
              busy || uncertain || loadingAgents || !!agentError || !id || !name.trim()
            "
          >
            <User />{{ busy ? "正在创建…" : "创建成员" }}
          </button>
        </footer>
      </form>
    </div>
  </section>
</template>
<style scoped>
select {
  width: 100%;
  padding: 10px;
  margin: 6px 0;
  color: inherit;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color);
  border-radius: 7px;
}

.member-models {
  font-size: 13px;
  overflow-wrap: anywhere;
  line-height: 1.55;
  margin: 16px 0;
}
.member-models p {
  margin: 6px 0;
}
.members {
  max-width: 910px;
  width: 100%;
  --pad: clamp(18px, 2.3vw, 30px);
}
.members .llm-heading {
  padding: 2px 0 16px;
}
.members .llm-heading h2 {
  font-size: 19px;
}
.members p {
  margin: 7px 0 0;
  line-height: 1.7;
}
.form-content {
  display: grid;
  grid-template-columns: minmax(0, 1.45fr) minmax(236px, 1fr);
  gap: var(--pad);
  padding: var(--pad);
}
input {
  display: block;
  width: 100%;
  font: inherit;
  font-weight: 400;
  margin-top: 10px;
  background: var(--rv-surface-raised);
  color: var(--rv-text);
  border: 1px solid var(--rv-border-strong);
  border-radius: 8px;
  height: 41px;
  padding: 0 12px;
}
input:focus {
  outline: 3px solid var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
label,
strong {
  font-weight: 600;
}
.inputs label {
  display: block;
}
.inputs small,
.member-title small {
  display: block;
  margin-top: 6px;
  line-height: 1.6;
}
.inputs label + small + label {
  margin-top: 23px;
}
aside {
  background: var(--rv-bg);
  border-radius: 10px;
  padding: 20px;
  display: flex;
  flex-direction: column;
  justify-content: center;
}
aside strong,
li,
.warn,
footer small,
.line,
.line button,
.member-title,
footer {
  display: flex;
  gap: 9px;
  align-items: center;
}
svg {
  width: 16px;
  height: 16px;
  flex: none;
}
aside strong svg {
  color: var(--rv-primary);
}
ul {
  display: grid;
  padding: 0;
  gap: 12px;
  margin: 20px 0;
}
li svg {
  color: var(--rv-success);
}
aside p {
  border-top: 1px solid var(--rv-border);
  padding-top: 12px;
  font-size: 13px;
  color: var(--rv-text-secondary);
}
footer {
  justify-content: flex-end;
  padding: 18px var(--pad);
  border-top: 1px solid var(--rv-border);
  flex-wrap: wrap;
}
footer small {
  margin-right: auto;
}
.members footer .primary {
  background: var(--rv-primary);
  border-color: var(--rv-primary);
  color: white;
  min-height: 38px;
  padding: 0 18px;
}
.members footer .primary:hover {
  color: white;
  filter: brightness(0.93);
}
.members footer .primary:disabled {
  cursor: default;
  opacity: 0.55;
}
[role="alert"] {
  color: var(--el-color-danger);
  padding: 0 var(--pad) 15px;
}
.member-title {
  margin: var(--pad);
  font-size: 18px;
  gap: 15px;
  overflow-wrap: anywhere;
}
.member-title span {
  display: grid;
  place-items: center;
  background: var(--rv-success-soft);
  color: var(--rv-success);
  border-radius: 50%;
  width: 42px;
  height: 42px;
  flex: none;
}
.member-title svg {
  width: 24px;
  height: 24px;
}
.delivery,
.warn {
  margin: 20px var(--pad);
}
.line {
  margin-top: 8px;
  padding: 11px 14px;
  border-radius: 7px;
  background: var(--rv-bg);
}
.line code {
  overflow-wrap: anywhere;
  font-size: 13px;
  flex: 1;
}
.line button {
  flex: none;
  border: none;
  color: var(--rv-text-secondary);
  background: transparent;
  cursor: pointer;
}
.warn {
  background: var(--rv-warning-soft);
  font-size: 13px;
  line-height: 1.6;
  color: var(--rv-text);
  padding: 12px;
  border-radius: 8px;
}
.warn svg {
  color: var(--rv-warning);
}
@media (max-width: 735px) {
  .form-content {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
