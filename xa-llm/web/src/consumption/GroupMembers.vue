<script setup lang="ts">
import { multiplierLabel } from "../shared/pricing";
import { computed, inject, onMounted, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import {
  serviceGoal,
  coversService,
  type GroupStart,
  type ModelGroup
} from "../consumption/groups";
import { routeChanges, grants, groupModels, targetRoutes } from "./groups";
import { policyError, type LivePolicy } from "./policy";
import { journeyKey } from "../shared/journey";
import type { ChatCatalog } from "../chat/source";
import { llmIdentity } from "../identity";

const props = defineProps<{
  start?: GroupStart;
  live: LivePolicy;
  catalog?: ChatCatalog;
}>();
const journey = inject(journeyKey, null);
const groupUsers = computed(() => props.live.members);
const ownership = ref("");
const affiliation = (u: LivePolicy["members"][number]) =>
  u.agentId ? "agent:" + u.agentId : u.customer ? "direct" : "other";
const agentIds = computed(() =>
  [...new Set(groupUsers.value.flatMap((u) => (u.agentId ? [u.agentId] : [])))].sort()
);
const filteredMembers = computed(() =>
  groupUsers.value.filter((u) => !ownership.value || affiliation(u) === ownership.value)
);
const byUser = computed(
  () => new Map(props.live.members.map((member) => [member.id, member]))
);
const keyGroups = computed(() => props.live.groups);
const recommended = computed(() => props.live.recommended);
const directory = computed(() => props.live.directory);
function groupFor(id: string) {
  const assigned = byUser.value.get(id)?.groupId;
  return keyGroups.value.find((g) => g.id === assigned);
}
function keyCount(id: string) {
  return byUser.value.get(id)?.keys ?? 0;
}
const busy = ref(false);
const reviewed = shallowRef<Awaited<ReturnType<LivePolicy["inspect"]>>>();

const emit = defineEmits<{
  saved: [id: string, usable?: boolean];
  consumed: [];
}>();
const start = props.start,
  service = start?.service;
const forMe = !!start?.returnKey;
const targets = service ? [service] : targetRoutes(directory.value, start?.goal);
function suitable(g: ModelGroup) {
  if (!g.enabled) return false;
  if (service || start?.goal?.model)
    return targets.some((t) => coversService(g, t, directory.value));
  return groupModels(g, directory.value).length > 0;
}
const availableGroups = computed(() =>
  forMe ? keyGroups.value.filter(suitable) : keyGroups.value
);
const user = ref(
  groupUsers.value.find((u) => u.id === start?.user) ??
    groupUsers.value.find((u) => u.id === llmIdentity.current.value?.userId) ??
    groupUsers.value[0]
);
function eligibility(u: LivePolicy["members"][number]) {
  if (u.eligibility === "disabled") return "登录已停用";
  if (u.eligibility === "no_project") return "Project 已撤销";
  return !u.groupId ? "等待授权" : groupFor(u.id)?.enabled ? "正常" : "分组已停用";
}
const original = shallowRef(groupFor(user.value.id));
const draft = ref("");
const selected = computed(() => keyGroups.value.find((g) => g.id === draft.value));
function billing(group?: ModelGroup) {
  if (!group) return { mode: "未分组", limit: null };
  if (!group.enabled) return { mode: "已停用", limit: null };
  return group.chargeCredits
    ? { mode: "从平台钱包扣款", limit: group.userConcurrency ?? 4 }
    : { mode: "仅统计", limit: null };
}
const before = computed(() => billing(original.value));
const after = computed(() => billing(selected.value));
const search = ref(""),
  review = ref(false),
  message = ref("");
const self = computed(() => user.value.id === llmIdentity.current.value?.userId);
const selectedChannels = computed(() =>
  grants(selected.value, directory.value).filter((r) => r.active.length)
);
const effective = computed(() => new Set(groupModels(selected.value, directory.value)));
const dirty = computed(() => draft.value !== (original.value?.id ?? ""));
function restore(suggest = false) {
  original.value = groupFor(user.value.id);
  const target = start?.group ?? (!original.value ? recommended.value : undefined);
  draft.value =
    (suggest && user.value.eligibility === "eligible"
      ? availableGroups.value.find((g) => g.enabled && g.id === target)?.id
      : undefined) ??
    original.value?.id ??
    "";
  message.value = "";
}
restore(!!start?.user);
onMounted(() => emit("consumed"));
function choose(next: typeof user.value) {
  if (user.value.id === next.id) return;
  if (dirty.value && !window.confirm("放弃当前成员尚未保存的分组选择？")) return;
  user.value = next;
  restore(!start?.user);
  search.value = "";
}
function narrow() {
  if (
    filteredMembers.value.length &&
    !filteredMembers.value.some((p) => p.id === user.value.id)
  )
    choose(filteredMembers.value[0]);
}
const channel = (id?: string) =>
  id ? directory.value.apiProviders[id]?.displayName || id : "未开放";
const title = (id: string) => directory.value.actualModels[id]?.displayName || id;
const groups = computed(() =>
  availableGroups.value
    .map((g) => ({
      ...g,
      suggested:
        g.id === start?.group ||
        !!(service && coversService(g, service, directory.value)),
      models: groupModels(g, directory.value)
    }))
    .filter((g) =>
      [
        g.name,
        ...Object.keys(g.channels).map(channel),
        ...g.models,
        ...g.models.map(title)
      ]
        .join(" ")
        .toLowerCase()
        .includes(search.value.trim().toLowerCase())
    )
    .sort((a, b) => Number(b.suggested) - Number(a.suggested))
);
const changes = computed(
  () =>
    reviewed.value?.changes ??
    routeChanges(original.value, selected.value, directory.value)
);
const count = computed(() => effective.value.size);
const canIssue = computed(
  () =>
    service &&
    user.value.id === llmIdentity.current.value?.userId &&
    !dirty.value &&
    selected.value &&
    coversService(selected.value, service, directory.value)
);
async function check() {
  if (
    busy.value ||
    !dirty.value ||
    (forMe && (!self.value || !selected.value || !suitable(selected.value)))
  )
    return;
  busy.value = true;
  const userId = user.value.id,
    groupId = draft.value;
  try {
    reviewed.value = await props.live.inspect({ userId, groupId });
    if (userId === user.value.id && groupId === draft.value) review.value = true;
  } catch (e) {
    message.value = policyError(e);
  } finally {
    busy.value = false;
  }
}
async function save() {
  if (busy.value || !reviewed.value) return;
  busy.value = true;
  try {
    await reviewed.value.commit();
    emit("saved", user.value.id, reviewed.value.available > 0);
  } catch (e) {
    message.value = policyError(e);
  } finally {
    busy.value = false;
    review.value = false;
  }
}
</script>
<template>
  <section class="grants">
    <header>
      <h2>{{ forMe ? "核对本人授权" : "成员分组" }}</h2>
      <p v-if="forMe">
        当前账号 · {{ user.name }} · {{ user.id
        }}<template v-if="start?.goal?.model">
          · 目标型号 {{ start.goal.model }}</template
        >
      </p>
      <p>每位成员只属于一个用户组。个人 Key 可在组内选择渠道。</p>
    </header>
    <label v-if="!forMe && agentIds.length" class="ownership"
      >客户归属
      <select
        v-model="ownership"
        aria-label="筛选客户归属"
        :disabled="busy || dirty"
        @change="narrow"
      >
        <option value="">全部账号</option>
        <option value="direct">直营</option>
        <option v-for="id in agentIds" :key="id" :value="'agent:' + id">
          代理商 · {{ id }}
        </option>
        <option value="other">其他账号</option>
      </select>
      <small v-if="!filteredMembers.length">没有匹配的成员</small>
    </label>
    <div v-if="!forMe" class="people" role="group" aria-label="选择成员">
      <button
        v-for="p in filteredMembers"
        :key="p.id"
        :aria-pressed="user.id === p.id"
        @click="choose(p)"
      >
        {{ p.name }}{{ live ? " · " + p.id : ""
        }}<small
          >{{ groupFor(p.id)?.name ?? "未分配" }} · {{ eligibility(p) }}
          <template v-if="p.customer">
            · {{ p.agentId ? "代理商 " + p.agentId : "直营" }}</template
          >
        </small>
      </button>
    </div>
    <p v-if="start?.group || service" class="hint">
      目标{{
        service
          ? "渠道 · " + channel(service.channel)
          : "分组 · " + keyGroups.find((g) => g.id === start?.group)?.name
      }}。换组将替换所选成员的整个模型范围。
    </p>
    <div v-if="filteredMembers.length" class="grant-layout">
      <section class="llm-panel options">
        <header>
          <h3>
            {{ user.eligibility === "eligible" ? "选择一个分组" : eligibility(user) }}
          </h3>
          <small
            >当前 · {{ original?.name ?? "未分配"
            }}{{ original && !original.enabled ? "（已停用）" : "" }}</small
          >
        </header>
        <input
          v-if="availableGroups.length > 6"
          v-model="search"
          type="search"
          class="search"
          placeholder="搜索分组、厂商或型号"
          aria-label="查找分组"
        />
        <button
          v-if="self && journey?.openGroups && user.eligibility === 'eligible'"
          type="button"
          class="llm-text"
          @click="
            journey.openGroups({
              ...start,
              create: true,
              user: user.id,
              group: undefined
            })
          "
        >
          {{ forMe ? "＋ 创建自用分组" : "＋ 创建新的用户组" }}
        </button>
        <p v-if="forMe && !availableGroups.length">
          暂无符合目标的可用分组。创建后需单独确认本人授权。
        </p>
        <p v-else-if="!groups.length">没有匹配的分组</p>
        <label v-for="g in groups" :key="g.id" :class="{ selected: draft === g.id }">
          <input
            v-model="draft"
            type="radio"
            name="membership"
            :value="g.id"
            :disabled="!g.enabled || user.eligibility !== 'eligible'"
            :aria-label="g.name"
            @change="message = ''"
          />
          <span
            ><strong>{{ g.name }}</strong>
            {{ g.suggested ? " · 目标分组" : g.id === recommended ? " · 推荐" : "" }}
            <small>{{
              grants(g, directory)
                .filter((r) => r.active.length)
                .map((r) => channel(r.channel))
                .join(" · ")
            }}</small></span
          >
          <small>{{ g.enabled ? g.models.length + " 个模型" : "已停用" }}</small>
        </label>
        <label v-if="!forMe" :class="{ selected: !draft }"
          ><input
            v-model="draft"
            type="radio"
            name="membership"
            value=""
            @change="message = ''"
          /><span
            >{{ original ? "移出分组" : "未分配"
            }}<small>暂停个人模型调用，保留历史消费</small></span
          ></label
        >
      </section>
      <section class="llm-panel impact">
        <header>
          <h3>{{ user.name }} · {{ selected?.name ?? "未分配" }}</h3>
          <small>{{ live ? "已选" : "当前可用" }} {{ count }} 个模型</small>
        </header>
        <p v-if="!count" class="empty">当前没有可消费的型号。已有 Key 将保留。</p>
        <details v-for="r in selectedChannels" :key="r.channel" open>
          <summary>
            {{ channel(r.channel) }}
            <span class="arrow">{{ r.scope === "all" ? "整个渠道" : "限定型号" }}</span>
          </summary>
          <div class="evidence">
            <span v-for="id in r.active" :key="id">{{ title(id) }}</span>
          </div>
        </details>
        <p v-if="dirty">
          已有 {{ keyCount(user.id) }} 把 Key，失效渠道需本人重新选择。
        </p>
      </section>
    </div>
    <footer class="llm-panel">
      <span role="status">{{
        message ||
        (dirty
          ? (original?.name ?? "未分配") + " → " + (selected?.name ?? "未分配")
          : live
            ? "按用户组授权的渠道和型号计算"
            : "仅在当前预览中生效")
      }}</span>
      <button
        v-if="!forMe && canIssue && service"
        class="solid-action"
        @click="journey?.createFor(serviceGoal(directory, service))"
      >
        创建个人 Key
      </button>
      <button class="llm-button" :disabled="!dirty" @click="restore()">还原</button>
      <button class="solid-action" :disabled="busy || !dirty" @click="check">
        核对变更
      </button>
    </footer>
    <ElDialog
      v-model="review"
      :title="forMe ? '确认本人授权' : '确认成员分组'"
      width="min(540px,94vw)"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <div v-if="review" class="review">
        <strong
          >{{ user.name }} · {{ user.id }} · {{ original?.name ?? "未分配" }} →
          {{ selected?.name ?? "未分配" }}</strong
        >
        <p>
          {{ keyCount(user.id) }} 把个人 Key 将保留仍获授权的渠道，失效后需重新选择。{{
            !(reviewed?.available ?? count)
              ? "保存后没有可调用的模型。"
              : "已经开始的请求保留原去向。"
          }}
        </p>
        <div v-if="before.limit !== after.limit" class="hint billing-change">
          <strong v-if="before.mode !== after.mode"
            >结算方式 · {{ before.mode }} → {{ after.mode }}</strong
          >
          <p>
            每用户并发上限 · {{ before.limit ?? "未启用" }} →
            {{ after.limit ?? "未启用" }}
          </p>
          <small v-if="after.limit && !before.limit">
            保存后，仍有效的个人 Key
            发起的付费调用将从该成员的平台钱包扣款。免费调用不扣款。
          </small>
          <small v-else-if="!after.limit">保存后的新调用不再从该组扣款。</small>
          <small v-else>同一成员的所有个人 Key 共享并发上限。</small>
        </div>
        <p v-if="reviewed">
          目标分组可用 {{ reviewed.available }} 个模型 · 需重选渠道
          {{ reviewed.reconfigureKeys }} 把 Key
        </p>
        <div v-if="reviewed?.multipliers.length" class="changes">
          <strong>消费价格变化 · 影响 {{ reviewed.priceKeys }} 把 Key</strong>
          <p v-for="item in reviewed.multipliers" :key="item.channel">
            {{ channel(item.channel) }} ·
            {{ item.from ? multiplierLabel(item.from) : "新增" }} →
            {{ multiplierLabel(item.to) }}
          </p>
          <small>后续请求按新组的渠道倍率计算。历史金额保持原价。</small>
        </div>
        <div class="changes">
          <p
            v-for="c in changes.filter(
              (c) => !live || !self || effective.has(c.model) || !c.to
            )"
            :key="c.model + c.from + c.to"
          >
            {{ title(c.model) }} · {{ channel(c.from) }} →
            {{ c.to ? channel(c.to) : "移除" }}
          </p>
          <p v-if="live && self && selected?.enabled && count > effective.size">
            另有 {{ count - effective.size }} 个配置型号未匹配本人目录或当前渠道。
          </p>
          <details v-if="changes.length">
            <summary>查看全部配置变化及技术 ID</summary>
            <p v-for="c in changes" :key="c.model + c.from + c.to">
              {{ title(c.model) }} · {{ c.model }} · {{ c.from || "—" }} →
              {{ c.to || "—" }}
            </p>
          </details>
          <small v-if="start?.returnKey && self && reviewed?.available"
            >确认后核对已有 Key，扩展或签发需要另行提交。</small
          >
        </div>
        <p v-if="changes.some((c) => c.from && c.to)">
          外部客户端可能再次发送历史消息，请提醒成员切换后新建会话。
        </p>
      </div>
      <template #footer>
        <div class="review-actions">
          <button class="llm-button" @click="review = false">取消</button
          ><button class="solid-action" :disabled="busy" @click="save">
            {{ forMe ? "确认授权并继续" : "确认保存" }}
          </button>
        </div></template
      >
    </ElDialog>
  </section>
</template>
<style scoped>
.ownership {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.ownership select {
  padding: 7px;
  background: var(--rv-surface);
  color: inherit;
  border: 1px solid var(--rv-border);
  border-radius: 7px;
}
.review-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}
.changes {
  max-height: 34vh;
  overflow: auto;
  overflow-wrap: anywhere;
}
.billing-change {
  margin: 12px 0;
  line-height: 1.6;
}
.billing-change p {
  margin: 0;
}
.hint {
  padding: 10px;
  background: var(--rv-bg);
  border-radius: 8px;
}
.search {
  width: 100%;
  min-width: 0;
  box-sizing: border-box;
  background: var(--rv-bg);
  padding: 8px 10px;
  color: inherit;
  border-radius: 8px;
  border: 1px solid var(--rv-border);
  margin-top: 10px;
}
.options label:has(input:disabled) {
  opacity: 0.55;
  cursor: not-allowed;
}
.grants {
  max-width: 1120px;
  display: grid;
  gap: 16px;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.grants h2,
.grants h3,
.grants p {
  margin: 0;
}
.grants h2 {
  font-size: 20px;
}
.grants h3 {
  font-size: 16px;
}
.grants p,
.grants small,
.arrow,
.evidence,
footer span {
  color: var(--rv-text-secondary);
  font-weight: 400;
  font-size: 13px;
  line-height: 1.6;
}
.grants p {
  margin-top: 6px;
}
.people,
footer,
.grant-layout header,
.options label {
  display: flex;
  align-items: center;
  gap: 10px;
}
.people {
  flex-wrap: wrap;
}
.people button {
  border: 1px solid var(--rv-border);
  border-radius: 9px;
  color: var(--rv-text);
  background: var(--rv-surface);
  padding: 10px 14px;
  cursor: pointer;
  font: inherit;
}
.people button[aria-pressed="true"],
.options label.selected {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.people small,
.options h3 small {
  margin-left: 6px;
}
.grant-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.grant-layout section {
  padding: 18px;
}
.grant-layout header {
  justify-content: space-between;
}
.options label {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--rv-border);
  cursor: pointer;
}
.options label:hover,
.people button:hover {
  border-color: var(--rv-primary);
}
.options input[type="radio"] {
  width: 16px;
  height: 16px;
  margin: 0;
  flex: none;
  accent-color: var(--rv-primary);
}
.options label span,
footer span {
  flex: 1;
  min-width: 0;
}
.options label span small {
  display: block;
}
.impact details {
  border-top: 1px solid var(--rv-border);
}
.impact details:first-of-type {
  margin-top: 14px;
}
.impact summary {
  cursor: pointer;
  padding: 13px 0;
}
.impact summary small {
  float: right;
  margin-left: 6px;
}
.evidence {
  display: grid;
  gap: 4px;
  padding: 0 10px 12px 16px;
}
.empty,
.review p {
  padding: 10px;
  border-radius: 8px;
  background: var(--rv-bg);
}
footer {
  position: sticky;
  bottom: 0;
  padding: 12px 16px;
  z-index: 1;
}
.grants button:disabled {
  cursor: default;
  opacity: 0.5;
}
@media (max-width: 970px) {
  .grant-layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .grant-layout section {
    padding: 14px;
  }
  .people button {
    padding: 8px 10px;
  }
  footer {
    flex-wrap: wrap;
  }
}
</style>
