<script setup lang="ts">
import { computed, inject, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteUpdate, onBeforeRouteLeave } from "vue-router";
import { policyError, type LivePolicy } from "./policy";
import { demoKey } from "../preview/key";
import {
  groupProblem,
  commonChannels,
  type GroupDraft,
  type MakerRoutes,
  type ModelGroup
} from "./groups";

const props = defineProps<{
  initial: GroupDraft;
  live?: LivePolicy;
  catalog: { id: string; listed: boolean; coding: boolean }[];
  routes: MakerRoutes;
  confirmOnly: boolean;
}>();
const joinSelf = ref(false);
const emit = defineEmits<{
  saved: [group: ModelGroup, joinSelf: boolean];
  close: [];
}>();
const demo = inject(demoKey)!;
const draft = ref({
  ...props.initial,
  routes: Object.fromEntries(
    Object.entries(props.initial.routes).map(([maker, r]) => [
      maker,
      { channel: r.channel, models: [...r.models] }
    ])
  )
});
const groups = props.live?.groups ?? demo.keyGroups;
const recommended = props.live?.recommended ?? demo.groups.recommended.value;
const prior = groups.find((g) => g.id === draft.value.id);
const directory = props.live?.directory ?? demo.data.value.directory;
const version = demo?.groups.version;
const defaultGroup = groups.find((g) => g.id === recommended);
const error = ref("");
const busy = ref(false);
type GroupReview = Omit<ReturnType<typeof demo.groups.reviewGroup>, "commit"> & {
  commit: () => ModelGroup | Promise<ModelGroup>;
};
const review = shallowRef<GroupReview>();
const makerTitle = (maker: string) =>
  directory.modelProviders[maker]?.displayName || maker;
const channelTitle = (id?: string) =>
  id ? directory.apiProviders[id]?.displayName || id : "未分配";
const query = ref("");
const selectedCount = computed(() =>
  Object.values(draft.value.routes).reduce((n, r) => n + r.models.length, 0)
);
const catalog = new Map(props.catalog.map((m) => [m.id, m]));
const titleOf = (id: string) => directory.actualModels[id]?.displayName || id;
const candidates = new Map<string, string[]>();
for (const [id, m] of Object.entries(directory.actualModels)) {
  if (!m.modelProvider) continue;
  if (!candidates.has(m.modelProvider)) candidates.set(m.modelProvider, []);
  candidates.get(m.modelProvider)!.push(id);
}
for (const [maker, route] of Object.entries(draft.value.routes))
  candidates.set(maker, [
    ...new Set([...(candidates.get(maker) ?? []), ...route.models])
  ]);
const sections = computed(() => {
  const term = query.value.trim().toLowerCase();
  return [...candidates].flatMap(([maker, models]) => {
    const selected = draft.value.routes[maker]?.models ?? [];
    const rows = models
      .filter((id) =>
        [titleOf(id), id, maker, makerTitle(maker)].some((v) =>
          v.toLowerCase().includes(term)
        )
      )
      .map((id) => ({
        id,
        offered: commonChannels(props.routes, maker, [id]).length > 0,
        checked: selected.includes(id)
      }));
    if (!rows.length) return [];
    const visible = rows.filter((r) => r.offered || r.checked).map((r) => r.id);
    const checked = rows.filter((r) => r.checked).length;
    return [
      {
        maker,
        rows,
        selected,
        visible,
        checked,
        channels: commonChannels(props.routes, maker, selected)
      }
    ];
  });
});
const problem = computed(() => groupProblem(draft.value, groups, props.routes));
const title = computed(() =>
  props.confirmOnly
    ? draft.value.enabled
      ? "恢复分组"
      : "停用分组"
    : prior
      ? "编辑分组"
      : "创建分组"
);
const dirty = computed(
  () => JSON.stringify(draft.value) !== JSON.stringify(props.initial)
);
const unchanged = computed(() => !!prior && !props.confirmOnly && !dirty.value);
function toggle(maker: string, ids: string[], add: boolean) {
  const prev = draft.value.routes[maker];
  const models = add
    ? [...new Set([...(prev?.models ?? []), ...ids])]
    : prev.models.filter((id) => !ids.includes(id));
  if (!models.length) {
    delete draft.value.routes[maker];
    return;
  }
  const options = commonChannels(props.routes, maker, models);
  // Keep an existing choice visible even if a newly selected model conflicts.
  const channel = prev?.channel || (options.length === 1 ? options[0] : "");
  draft.value.routes = { ...draft.value.routes, [maker]: { channel, models } };
  error.value = "";
}
async function check() {
  if (busy.value) return;
  error.value = "";
  if (problem.value) {
    error.value = problem.value;
    return;
  }
  if (props.live) {
    busy.value = true;
    try {
      const group = JSON.parse(JSON.stringify(draft.value)) as GroupDraft;
      const details = await props.live.inspect({ group });
      review.value = {
        changes: details.changes,
        defaultId: details.recommended,
        impact: details,
        async commit() {
          await details.commit();
          return { ...group, revision: group.revision + 1 };
        }
      };
    } catch (e) {
      error.value = policyError(e);
    } finally {
      busy.value = false;
    }
    return;
  }
  if (version !== demo.groups.version || directory !== demo.data.value.directory) {
    error.value = "分组或渠道已变化，请关闭后重新核对。";
    return;
  }
  try {
    const result = demo.groups.reviewGroup(draft.value);
    if (!prior && (!draft.value.recommended || !defaultGroup)) {
      emit("saved", result.commit(), joinSelf.value);
    } else review.value = result;
  } catch (e) {
    error.value = e instanceof Error ? e.message : "请核对后重试。";
  }
}
async function commit() {
  if (!review.value || busy.value) return;
  busy.value = true;
  try {
    emit("saved", await review.value.commit(), joinSelf.value);
  } catch (e) {
    review.value = undefined;
    error.value = policyError(e);
  } finally {
    busy.value = false;
  }
}
function leave() {
  return !busy.value && (!dirty.value || window.confirm("放弃尚未保存的分组修改？"));
}
function close() {
  if (leave()) emit("close");
}
onBeforeRouteUpdate(leave);
onBeforeRouteLeave(leave);
if (props.confirmOnly) check();
</script>
<template>
  <ElDialog
    :model-value="true"
    width="min(780px,95vw)"
    align-center
    :title="review ? '确认' + title : title"
    :close-on-click-modal="false"
    :before-close="close"
    class="access-group-editor"
  >
    <div class="editor-body">
      <template v-if="review">
        <h3>{{ draft.name }}</h3>
        <p v-if="review.defaultId !== recommended">
          默认推荐 · {{ defaultGroup?.name || "未设置" }} →
          {{ review.defaultId ? draft.name : "未设置" }}
        </p>
        <div v-for="c in review.changes" :key="c.model" class="change">
          <strong>{{ titleOf(c.model) }}</strong>
          <span
            >{{ c.from ? channelTitle(c.from) : "未开放" }} →
            {{ c.to ? channelTitle(c.to) : "移除" }}</span
          >
          <small>{{ c.model }} · {{ c.from || "—" }} → {{ c.to || "—" }}</small>
        </div>
        <p v-if="!review.impact.bound">当前没有成员使用此组。推荐不会自动授权。</p>
        <div v-else-if="review.changes.length" class="impact">
          <strong
            >{{ review.impact.bound }} 位组内成员 · 当前影响
            {{ review.impact.users.length }} 位成员、{{ review.impact.keys }} 把
            Key</strong
          >
          <p v-if="review.impact.users.length">{{ review.impact.users.join("、") }}</p>
          <p>保存后，新请求立即使用最新范围和渠道。已开始的请求保留原去向。</p>
          <p v-if="review.changes.some((c) => c.to && c.from)">
            外部客户端可能再次发送历史消息，请提醒成员在切换后新建会话。
          </p>
        </div>
        <p v-else>本次操作不改变当前成员的使用范围。</p>
      </template>
      <template v-else-if="!confirmOnly && !busy">
        <label
          >分组名称<input
            v-model="draft.name"
            maxlength="64"
            placeholder="例如 开发团队"
            autocomplete="off"
            autofocus
            @keydown.enter.prevent
        /></label>
        <label
          >说明（可选）<input
            v-model="draft.description"
            maxlength="180"
            placeholder="哪些场景适合使用这组模型？"
            @keydown.enter.prevent
        /></label>
        <div class="picker">
          <div class="model-head">
            <strong>选择模型</strong
            ><small
              >已选 {{ selectedCount }} 个模型 ·
              {{ Object.keys(draft.routes).length }} 个厂商</small
            >
          </div>
          <p>同一厂商的所选型号共用一个渠道。新增型号不会自动加入。</p>
          <input
            v-model="query"
            type="search"
            placeholder="搜索型号、模型 ID 或厂商"
            aria-label="搜索型号、模型 ID 或厂商"
          />
          <p v-if="!sections.length">没有匹配的型号。已勾选的模型仍然保留。</p>
          <section v-for="s in sections" :key="s.maker" class="maker">
            <div class="model-head">
              <label class="pick">
                <input
                  type="checkbox"
                  :aria-label="makerTitle(s.maker) + ' 全选当前结果'"
                  :checked="s.checked > 0 && s.checked === s.visible.length"
                  :indeterminate="s.checked > 0 && s.checked < s.visible.length"
                  :disabled="!s.visible.length"
                  @change="toggle(s.maker, s.visible, s.checked !== s.visible.length)"
                />
                {{ makerTitle(s.maker) }} <small>{{ s.selected.length }} 已选</small>
              </label>
              <select
                v-if="s.selected.length"
                v-model="draft.routes[s.maker].channel"
                :aria-label="s.maker + ' 的服务渠道'"
                @change="error = ''"
              >
                <option disabled value="">
                  {{ s.channels.length ? "请选择服务渠道" : "没有覆盖全部型号的渠道" }}
                </option>
                <option
                  v-if="
                    draft.routes[s.maker].channel &&
                    !s.channels.includes(draft.routes[s.maker].channel)
                  "
                  disabled
                  :value="draft.routes[s.maker].channel"
                >
                  {{ channelTitle(draft.routes[s.maker].channel) }} · 需调整
                </option>
                <option v-for="id in s.channels" :key="id" :value="id">
                  {{ channelTitle(id) }}{{ id === channelTitle(id) ? "" : " · " + id }}
                </option>
              </select>
              <small v-else>{{
                s.visible.length ? "勾选后选择渠道" : "暂无支持的渠道"
              }}</small>
            </div>
            <p v-if="s.selected.length && !s.channels.length" class="problem">
              没有同时支持这些型号的渠道，请减少勾选或调整渠道映射。
            </p>
            <p
              v-else-if="
                s.selected.length &&
                draft.routes[s.maker].channel &&
                !s.channels.includes(draft.routes[s.maker].channel)
              "
              class="problem"
            >
              原渠道无法覆盖所选型号，请重新选择。
            </p>
            <div class="model-grid">
              <label
                v-for="row in s.rows"
                :key="row.id"
                class="pick model"
                :class="{ chosen: row.checked }"
              >
                <input
                  type="checkbox"
                  :aria-label="row.id"
                  :disabled="!row.offered && !row.checked"
                  :checked="row.checked"
                  @change="toggle(s.maker, [row.id], !row.checked)"
                />
                <span
                  >{{ titleOf(row.id)
                  }}<small v-if="row.id !== titleOf(row.id)">{{ row.id }}</small>
                  <small v-if="!row.offered">无匹配渠道</small>
                  <small v-else-if="!catalog.get(row.id)?.listed"
                    >未启用 · 可预先配置</small
                  >
                  <small v-else-if="catalog.get(row.id)?.coding">仅编码</small>
                </span>
              </label>
            </div>
          </section>
        </div>
        <label v-if="!prior && draft.enabled" class="default"
          ><input v-model="joinSelf" type="checkbox" />保存后继续将本人加入该分组</label
        >
        <small v-if="joinSelf">下一步单独确认成员分组，确认前保留原权限。</small>
        <label v-if="draft.enabled" class="default"
          ><input v-model="draft.recommended" type="checkbox" />设为默认推荐分组</label
        >
        <p v-if="draft.recommended">为未分组成员推荐此组，确认分配后才生效。</p>
        <p v-if="!draft.enabled">
          分组已停用。修改后仍保持停用，恢复时再核对生效范围。
        </p>
        <details>
          <summary>技术身份</summary>
          <small
            >{{ draft.id }} ·
            {{ prior ? "修订 " + draft.revision : "保存后固定" }}</small
          >
        </details>
      </template>
    </div>
    <template #footer>
      <p
        v-if="error || (!review && draft.name.trim() && problem)"
        class="problem"
        :role="error ? 'alert' : 'status'"
      >
        {{ error || problem }}
      </p>
      <p v-if="busy" role="status">处理中…</p>
      <div v-else class="editor-actions">
        <button
          v-if="review && !confirmOnly"
          type="button"
          class="llm-button"
          @click="review = undefined"
        >
          返回修改
        </button>
        <button v-else type="button" class="llm-button" @click="close">取消</button>
        <button v-if="review" type="button" class="solid-action" @click="commit">
          确认{{ title }}
        </button>
        <button
          v-else-if="!confirmOnly"
          type="button"
          class="solid-action"
          :disabled="!!problem || unchanged"
          @click="check"
        >
          {{
            live || prior || (draft.recommended && defaultGroup)
              ? "核对变更"
              : "创建分组"
          }}
        </button>
      </div>
    </template>
  </ElDialog>
</template>
<style scoped>
.editor-body {
  display: grid;
  gap: 18px;
  max-height: min(68vh, calc(100dvh - 200px));
  overflow: auto;
  overscroll-behavior: contain;
  padding: 2px 6px 4px 2px;
  color: var(--rv-text);
  font-size: 14px;
  overflow-wrap: anywhere;
}
label {
  display: grid;
  gap: 8px;
  font-weight: 600;
}
input:not([type="checkbox"]),
select {
  padding: 9px 12px;
  background: var(--rv-surface);
  font: inherit;
  font-weight: 400;
  color: var(--rv-text);
  border-radius: 8px;
  border: 1px solid var(--rv-border);
  max-width: 100%;
  min-width: 0;
  box-sizing: border-box;
}
select:focus,
input:focus {
  outline: 2px solid var(--rv-primary);
}
.editor-actions,
.default {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.model-head,
.pick {
  display: flex;
  align-items: center;
  gap: 8px;
}
.model-head {
  justify-content: space-between;
  flex-wrap: wrap;
}
.model-head select {
  max-width: min(100%, 320px);
  font-size: 13px;
}
.picker {
  display: grid;
  min-width: 0;
  gap: 10px;
}
.maker {
  min-width: 0;
  border: 1px solid var(--rv-border);
  border-radius: 12px;
  overflow: hidden;
}
.maker .model-head {
  padding: 10px 14px;
  background: var(--rv-bg);
}
.maker .problem {
  margin: 8px 14px;
}
.model-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 245px), 1fr));
  gap: 6px;
  padding: 8px;
}
.pick,
summary {
  cursor: pointer;
}
.model {
  padding: 9px 10px;
  border-radius: 7px;
  font-weight: 500;
  line-height: 1.45;
}
.model small {
  font-size: 12px;
  font-weight: 400;
}
.model:hover,
.model.chosen {
  background: var(--rv-primary-soft);
}
.model.chosen {
  color: var(--rv-primary);
}
.pick:has(input:disabled) {
  cursor: default;
  color: var(--rv-text-secondary);
}
.pick input,
.default input {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  accent-color: var(--rv-primary);
}
h3,
p {
  margin: 0;
}
p,
small,
summary {
  font-size: 13px;
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
small {
  display: block;
}
.change {
  padding: 10px 0;
  border-bottom: 1px solid var(--rv-border);
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
  align-items: center;
  gap: 6px 12px;
}
.change small {
  grid-column: 2;
}
summary {
  color: var(--rv-primary);
}
.impact {
  background: var(--rv-bg);
  border-radius: 12px;
  padding: 14px;
  display: grid;
  gap: 8px;
}
.impact p {
  display: flex;
  justify-content: space-between;
  gap: 8px;
}
.impact strong {
  color: var(--rv-text);
}
.problem {
  text-align: left;
  margin: 0 0 10px;
  color: var(--rv-warning);
}
.editor-actions button:disabled {
  opacity: 0.52;
  cursor: not-allowed;
}
.editor-actions {
  justify-content: flex-end;
}
@media (max-width: 550px) {
  .change {
    grid-template-columns: minmax(0, 1fr);
  }
  .change small {
    grid-column: 1;
  }
}
</style>
