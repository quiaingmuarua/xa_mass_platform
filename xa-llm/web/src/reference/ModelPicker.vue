<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { modelChoices, useReference } from "./catalog";
import license from "./LICENSE.models.dev?raw";
import type { Directory } from "../supply/definitions";
import type { Model } from "../shared/observations";
import { makers, type SuggestedPair } from "../supply/references";
const props = defineProps<{
  directory: Directory;
  catalog: Model[];
  maker: string;
  selected: ReadonlySet<string>;
  channel?: boolean;
  compact?: boolean;
}>();
const emit = defineEmits<{
  choose: [id: string];
  pick: [rows: SuggestedPair[], add: boolean];
}>();
const { snapshot, failed } = useReference();
const query = ref(""),
  more = ref(false),
  detail = ref("");
const options = computed(() => {
  const list = new Map(
    Object.entries(props.directory.modelProviders).map(([id, m]) => [id, m.displayName])
  );
  for (const id of snapshot.value?.order ?? Object.keys(makers))
    if (!list.has(id)) list.set(id, makers[id as keyof typeof makers].name);
  for (const id of [
    props.maker,
    ...props.catalog.map((m) => m.modelProvider),
    ...(snapshot.value?.byMaker.keys() ?? [])
  ])
    if (id && id !== "@new" && !list.has(id)) list.set(id, id);
  return list;
});
function choose(select: HTMLSelectElement) {
  emit("choose", select.value);
  select.value = props.maker;
}
watch(
  () => props.maker,
  () => {
    query.value = detail.value = "";
    more.value = false;
  }
);
const items = computed(() =>
  modelChoices(snapshot.value, props.directory, props.catalog, props.maker)
);
type Option = (typeof items.value)[number];
const shown = computed(() => {
  const s = query.value.toLowerCase().trim();
  if (s)
    return items.value.filter((m) =>
      [m.name, m.id, m.standard?.search].join(" ").toLowerCase().includes(s)
    );
  if (more.value) return items.value;
  const quick = items.value.filter((m) => m.featured || published.value.has(m.id));
  return quick.length ? quick : items.value.slice(0, 5);
});
function blocked(m: Option) {
  return !!m.reason && !(props.channel && m.reason === "已登记");
}
const available = computed(() => shown.value.filter((m) => !blocked(m)));
const all = computed(() => available.value.every((m) => props.selected.has(m.id)));
function toggle(items: Option[], add: boolean) {
  const change = items.filter((m) => props.selected.has(m.id) !== add);
  emit(
    "pick",
    change.map((m) => ({
      actual: m.id,
      displayName: m.name,
      upstream: m.id,
      maker: props.maker,
      makerName: options.value.get(props.maker) ?? props.maker,
      standard: m.standard?.canonical
    })),
    add
  );
}
const published = computed(() => new Set(props.catalog.map((m) => m.modelId)));
const cap = (v?: boolean) => (v == null ? "未知" : v ? "支持" : "不支持");
</script>
<template>
  <section class="picker">
    <div class="maker">
      <select
        :value="maker"
        aria-label="模型厂商"
        @change="choose($event.target as HTMLSelectElement)"
      >
        <option value="" disabled>选择模型厂商</option>
        <option v-for="[id, title] in options" :key="id" :value="id">
          {{ title }}{{ title === id ? "" : " · " + id }}
        </option>
        <option v-if="!channel" value="@new">其他厂商</option>
      </select>
      <button
        v-if="!channel && maker !== '@new'"
        type="button"
        class="llm-text"
        @click="emit('choose', '@new')"
      >
        ＋ 其他厂商
      </button>
    </div>
    <p v-if="failed">标准目录暂时不可用，仍可手动填入型号。</p>
    <template v-if="!compact && maker && maker !== '@new' && items.length">
      <div class="toolbar">
        <input
          v-model.trim="query"
          aria-label="搜索标准模型"
          type="search"
          :placeholder="'搜索 ' + items.length + ' 个候选型号或 ID'"
          @keydown.enter.prevent
        />
        <button
          v-if="available.length"
          class="llm-text"
          type="button"
          @click="toggle(available, !all)"
        >
          {{ all ? "取消当前选择" : "全选当前 " + available.length + " 款" }}
        </button>
      </div>
      <div class="results">
        <div v-for="m in shown" :key="m.id" class="option">
          <label>
            <input
              type="checkbox"
              :aria-label="'选择 ' + m.id"
              :checked="selected.has(m.id)"
              :disabled="blocked(m)"
              @change="toggle([m], !selected.has(m.id))"
            />
            <span
              >{{ m.name }}<small v-if="m.name !== m.id">{{ m.id }}</small></span
            >
            <small
              >{{ m.reason || (published.has(m.id) ? "已上架" : "")
              }}{{ m.coding ? " · 仅编码" : "" }}</small
            >
          </label>
          <button
            v-if="m.standard"
            class="llm-text"
            type="button"
            :aria-expanded="detail === m.id"
            @click="detail = detail === m.id ? '' : m.id"
          >
            {{ detail === m.id ? "收起" : "详情" }}
          </button>
          <div v-if="m.standard && detail === m.id" class="facts">
            <b>{{ m.standard.canonical }}</b>
            <span
              >上下文 {{ m.standard.context?.toLocaleString() ?? "未知" }} · 最大输出
              {{ m.standard.output?.toLocaleString() ?? "未知" }}</span
            >
            <span
              >工具 {{ cap(m.standard.tools) }} · 推理 {{ cap(m.standard.reasoning) }} ·
              图片 {{ cap(m.standard.images) }}</span
            >
            <span
              >发布 {{ m.standard.released ?? "未知" }} · 资料更新
              {{ m.standard.updated ?? "未知" }}</span
            >
          </div>
        </div>
        <p v-if="!shown.length">未找到型号，可手动填入 ID。</p>
      </div>
      <div class="toolbar">
        <button
          v-if="!query && (more || shown.length < items.length)"
          class="llm-text"
          type="button"
          @click="more = !more"
        >
          {{ more ? "只看常用" : "查看全部 " + items.length + " 款" }}
        </button>
        <details v-if="snapshot">
          <summary>models.dev · {{ snapshot.date }}</summary>
          <pre>{{ license }}</pre>
        </details>
      </div>
    </template>
  </section>
</template>
<style scoped>
.picker,
.facts {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.maker,
.toolbar,
.option,
.picker .option label {
  display: flex;
  gap: 10px;
  align-items: center;
  justify-content: space-between;
  flex-direction: row;
}
.maker select,
.toolbar input,
.option label,
.option span {
  flex: 1;
  min-width: 0;
}
.toolbar {
  flex-wrap: wrap;
}
.toolbar input {
  min-width: min(100%, 145px);
}
.picker .option label {
  cursor: pointer;
  font-weight: 500;
  padding: 8px 0;
}
.picker .option input[type="checkbox"] {
  width: 16px;
  height: 16px;
  flex: none;
  margin: 0;
  accent-color: var(--rv-primary);
}
small,
.facts,
details,
p {
  font-size: 12px;
  color: var(--rv-text-secondary);
  font-weight: 400;
}
small {
  display: block;
  max-width: 100%;
}
.option label > small {
  max-width: 36%;
}
.results {
  max-height: min(38vh, 280px);
  overflow: auto;
  border-block: 1px solid var(--rv-border);
}
.option {
  flex-wrap: wrap;
  padding: 0 6px;
}
.option:hover,
.option:has(input:checked) {
  background: var(--rv-primary-soft);
}
.facts {
  flex-basis: 100%;
  padding: 8px;
}
summary {
  cursor: pointer;
}
pre {
  white-space: pre-wrap;
  max-height: 135px;
  overflow: auto;
}
.picker button {
  font-size: 13px;
}
</style>
