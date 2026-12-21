<script setup lang="ts">
import { computed, inject, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteUpdate, onBeforeRouteLeave } from "vue-router";
import { demoKey } from "../preview/key";
import {
  groupProblem,
  type GroupDraft,
  type MakerRoutes,
  type ModelGroup
} from "./groups";

const props = defineProps<{
  initial: GroupDraft;
  routes: MakerRoutes;
  confirmOnly: boolean;
}>();
const emit = defineEmits<{ saved: [group: ModelGroup]; close: [] }>();
const demo = inject(demoKey)!;
const draft = ref({ ...props.initial, assignments: { ...props.initial.assignments } });
const prior = demo.keyGroups.find((g) => g.id === draft.value.id);
const directory = demo.data.value.directory;
const version = demo.groups.version;
const defaultGroup = demo.keyGroups.find((g) => g.id === demo.groups.recommended.value);
const error = ref("");
const review = shallowRef<ReturnType<typeof demo.groups.reviewGroup>>();
const makerTitle = (maker: string) =>
  directory.modelProviders[maker]?.displayName || maker;
const channelTitle = (id?: string) =>
  id ? directory.apiProviders[id]?.displayName || id : "未分配";
const ids = computed(() => Object.keys(draft.value.assignments));
const makerList = computed(() => [
  ...new Set([...Object.keys(directory.modelProviders), ...ids.value])
]);
const problem = computed(() => groupProblem(draft.value, demo.keyGroups, props.routes));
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
function toggle(maker: string) {
  const pairs = draft.value.assignments;
  if (Object.hasOwn(pairs, maker)) delete pairs[maker];
  else {
    const available = [...(props.routes.get(maker)?.keys() ?? [])];
    draft.value.assignments = {
      ...pairs,
      [maker]: available.length === 1 ? available[0] : ""
    };
  }
}
function check() {
  error.value = "";
  if (problem.value) {
    error.value = problem.value;
    return;
  }
  if (version !== demo.groups.version || directory !== demo.data.value.directory) {
    error.value = "分组或渠道已变化，请关闭后重新核对。";
    return;
  }
  try {
    const result = demo.groups.reviewGroup(draft.value);
    if (!prior && (!draft.value.recommended || !defaultGroup)) {
      emit("saved", result.commit());
    } else review.value = result;
  } catch (e) {
    error.value = e instanceof Error ? e.message : "请核对后重试。";
  }
}
function commit() {
  if (!review.value) return;
  try {
    emit("saved", review.value.commit());
  } catch {
    review.value = undefined;
    error.value = "配置或授权已变化，请关闭并重新核对。";
  }
}
function leave() {
  return !dirty.value || window.confirm("放弃尚未保存的分组修改？");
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
    width="min(650px,95vw)"
    align-center
    :title="review ? '确认' + title : title"
    :close-on-click-modal="false"
    :before-close="close"
    class="access-group-editor"
  >
    <div class="editor-body">
      <template v-if="review">
        <h3>{{ draft.name }}</h3>
        <p v-if="review.defaultId !== demo.groups.recommended.value">
          默认推荐 · {{ defaultGroup?.name || "未设置" }} →
          {{ review.defaultId ? draft.name : "未设置" }}
        </p>
        <div v-for="c in review.changes" :key="c.maker" class="change">
          <strong>{{ makerTitle(c.maker) }}</strong>
          <span>{{ channelTitle(c.from) }} → {{ channelTitle(c.to) }}</span>
          <small v-if="c.from && c.to">{{ c.from }} → {{ c.to }}</small>
        </div>
        <p v-if="!review.impact.bound">
          当前没有用户绑定此组。设置默认推荐不会自动授权。
        </p>
        <div v-else-if="review.changes.length" class="impact">
          <p>
            绑定本组的用户 <strong>{{ review.impact.bound }}</strong>
          </p>
          <p>
            失去部分渠道资格 <strong>{{ review.impact.lost }}</strong>
          </p>
          <p>
            其他授权完整保留原资格 <strong>{{ review.impact.kept }}</strong>
          </p>
          <p>
            新增渠道资格 <strong>{{ review.impact.gained }}</strong>
          </p>
          <p>
            有分配失效的 Key <strong>{{ review.impact.blockedKeys }}</strong>
          </p>
          <p>
            有分配恢复的 Key <strong>{{ review.impact.restoredKeys }}</strong>
          </p>
        </div>
        <p v-else>此次修改不改变任何已授权的厂商与渠道组合。</p>
        <p v-if="review.changes.length && review.impact.bound">
          按厂商与渠道计算资格。已有 Key
          保留原去向，撤权后对应项停止使用。恢复相同资格后原分配可再次生效。
        </p>
      </template>
      <template v-else-if="!confirmOnly">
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
        <div>
          <strong>模型厂商</strong>
          <div class="makers">
            <button
              v-for="m in makerList"
              :key="m"
              type="button"
              :disabled="!routes.has(m) && !ids.includes(m)"
              :title="routes.has(m) ? m : '暂无支持该厂商的渠道'"
              :aria-pressed="ids.includes(m)"
              @click="toggle(m)"
            >
              {{ ids.includes(m) ? "✓ " : "" }}{{ makerTitle(m)
              }}{{ !routes.has(m) ? " · 无渠道" : "" }}
            </button>
          </div>
        </div>
        <section v-if="ids.length">
          <strong>服务渠道 · {{ ids.length }} 个厂商</strong>
          <p>每个厂商选择一个渠道。后续符合资格的新型号也会纳入范围。</p>
          <div v-for="m in ids" :key="m" class="pair">
            <span>{{ makerTitle(m) }}</span>
            <select v-model="draft.assignments[m]" :aria-label="m + ' 的服务渠道'">
              <option value="" disabled>请选择渠道</option>
              <option
                v-if="draft.assignments[m] && !routes.get(m)?.has(draft.assignments[m])"
                :value="draft.assignments[m]"
                disabled
              >
                {{ draft.assignments[m] }} · 需核对
              </option>
              <option v-for="[id, models] in routes.get(m) ?? []" :key="id" :value="id">
                {{ channelTitle(id) }}{{ id === channelTitle(id) ? "" : " · " + id }} ·
                {{ models.length }} 个型号
              </option>
            </select>
            <details v-if="routes.get(m)?.has(draft.assignments[m])">
              <summary>查看模型</summary>
              <small v-for="id in routes.get(m)?.get(draft.assignments[m])" :key="id"
                >{{ id }} →
                {{
                  directory.apiProviders[draft.assignments[m]].modelMapping[id]
                }}</small
              >
            </details>
          </div>
        </section>
        <label v-if="draft.enabled" class="default"
          ><input v-model="draft.recommended" type="checkbox" />设为默认推荐分组</label
        >
        <p v-if="draft.recommended">只为已获授权的用户预选，不会自动向新用户授权。</p>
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
        v-if="error || (!review && problem)"
        class="problem"
        :role="error ? 'alert' : 'status'"
      >
        {{ error || problem }}
      </p>
      <div class="editor-actions">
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
          {{ prior || (draft.recommended && defaultGroup) ? "核对变更" : "创建分组" }}
        </button>
      </div>
    </template>
  </ElDialog>
</template>
<style scoped>
.editor-body {
  display: grid;
  gap: 18px;
  max-height: 60vh;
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
select,
.makers button {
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
.makers,
.editor-actions,
.default {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.makers {
  margin-top: 10px;
}
.makers button,
summary {
  cursor: pointer;
}
button:disabled {
  opacity: 0.5;
  cursor: default;
}
.makers button[aria-pressed="true"] {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.default input {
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
.pair,
.change {
  padding: 10px 0;
  border-bottom: 1px solid var(--rv-border);
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
  align-items: center;
  gap: 6px 12px;
}
.pair details,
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
.editor-actions {
  justify-content: flex-end;
}
@media (max-width: 550px) {
  .pair,
  .change {
    grid-template-columns: minmax(0, 1fr);
  }
  .pair details,
  .change small {
    grid-column: 1;
  }
}
</style>
