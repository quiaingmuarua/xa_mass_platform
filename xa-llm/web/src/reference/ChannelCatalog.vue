<script setup lang="ts">
import { computed, ref } from "vue";
import type { Directory } from "../supply/definitions";
import type { Model } from "../shared/observations";
import type { Preset } from "../supply/references";
import type { Pair } from "../supply/onboarding";
import ServiceModels from "../supply/ServiceModels.vue";
import { localIndex, useReference } from "./catalog";
const props = defineProps<{
  preset: Preset;
  directory: Directory;
  catalog: Model[];
  editing?: boolean;
}>();
const rows = defineModel<Pair[]>({ required: true });
const emit = defineEmits<{ changed: []; manual: [upstream?: string] }>();
const { snapshot, failed } = useReference();
const mode = ref<"all" | "selected" | "library">(props.editing ? "selected" : "all");
const query = ref("");
const local = computed(() => localIndex(props.directory, props.catalog));
const source = computed(() => snapshot.value?.providers.get(props.preset.catalog));
const unconfirmed = computed(() =>
  source.value
    ? rows.value.filter((r) => r.upstream && !source.value?.has(r.upstream))
    : []
);
const options = computed(() => {
  const all = [];
  for (const item of source.value?.values() ?? []) {
    const model = item.model;
    const { row, issue } = model
      ? local.value.prepare(model, item.upstream, props.preset.coding)
      : {
          row: { actual: "", maker: "", makerName: "", upstream: item.upstream },
          issue: "缺少标准关联"
        };
    all.push({
      row,
      issue,
      search: model?.search,
      name: item.name,
      maker: model?.makerName ?? "待核对"
    });
  }
  return all;
});
const counts = computed(() => {
  const values = new Map<string, number>();
  for (const { row } of options.value)
    if (row.actual) values.set(row.actual, (values.get(row.actual) ?? 0) + 1);
  return values;
});
function batchable(item: (typeof options.value)[number]) {
  return (
    !item.issue &&
    !selected(item.row.upstream) &&
    counts.value.get(item.row.actual) === 1
  );
}
const groups = computed(() => {
  const existing = new Map(rows.value.map((r) => [r.actual, r]));
  const result = new Map<string, typeof options.value>();
  const q = query.value.trim().toLowerCase();
  for (const item of options.value) {
    const value = item.row.upstream;
    if (mode.value === "selected" && !selected(value)) continue;
    if (
      q &&
      ![item.name, item.maker, item.search, actual(item.row), value]
        .join(" ")
        .toLowerCase()
        .includes(q)
    )
      continue;
    const list = result.get(item.maker) ?? [];
    const other = item.row.actual && existing.get(item.row.actual);
    list.push({
      ...item,
      issue:
        item.issue ||
        (other && other.upstream !== value
          ? "已选出口 " + other.upstream + "，请先移除再切换"
          : "")
    });
    result.set(item.maker, list);
  }
  return result;
});
const selection = computed(
  () => new Map(rows.value.map((r) => [r.upstream, r.actual]))
);
function selected(upstream: string) {
  return selection.value.has(upstream);
}
function actual(row: Pair) {
  return selection.value.get(row.upstream) ?? row.actual;
}
function state(item: (typeof options.value)[number]) {
  const id = actual(item.row);
  if (!selected(item.row.upstream) && item.issue) return item.issue;
  if (!id) return "需核对实际 ID";
  const published = local.value.published.get(id);
  if (published) return published.codingOnly ? "已上架 · 仅编码" : "已上架";
  return local.value.local.has(id) ? "已登记 · 未上架" : "待登记";
}
function toggle(items: typeof options.value, remove: boolean) {
  const next = rows.value.filter((r) => r.actual || r.upstream);
  if (remove) {
    const names = new Set(items.map((x) => x.row.upstream));
    rows.value = next.filter((r) => !names.has(r.upstream));
  } else {
    const ids = new Set(next.map((r) => r.actual));
    for (const { row, issue } of items) {
      if (issue || ids.has(row.actual) || selected(row.upstream) || next.length >= 100)
        continue;
      ids.add(row.actual);
      next.push({ ...row });
    }
    rows.value = next;
  }
  emit("changed");
}
</script>
<template>
  <section class="outlets" aria-label="渠道参考型号">
    <p v-if="failed || (snapshot && !source)">参考资料不可用，可继续手动配置。</p>
    <template v-else-if="source">
      <header>
        <strong>{{ preset.name }} · 渠道型号</strong
        ><small>models.dev · {{ snapshot?.date }}</small>
      </header>
      <div v-if="unconfirmed.length" class="llm-warning">
        当前资料未确认以下出口。已保留原映射，请核对订阅。
        <header v-for="r in unconfirmed" :key="r.actual">
          <span>{{ r.actual }} → {{ r.upstream }}</span>
          <button
            type="button"
            class="llm-text"
            @click="
              rows = rows.filter((item) => item !== r);
              emit('changed');
            "
          >
            移除
          </button>
        </header>
      </div>
      <div class="tabs">
        <button
          type="button"
          :aria-pressed="mode === 'all'"
          @click="
            query = '';
            mode = 'all';
          "
        >
          全部候选 {{ source.size }}
        </button>
        <button
          type="button"
          :aria-pressed="mode === 'selected'"
          @click="
            query = '';
            mode = 'selected';
          "
        >
          已选择 {{ rows.filter((r) => r.actual || r.upstream).length }}
        </button>
        <button
          v-if="!editing"
          type="button"
          :aria-pressed="mode === 'library'"
          @click="mode = 'library'"
        >
          从模型库添加
        </button>
        <input
          v-if="mode !== 'library'"
          v-model="query"
          type="search"
          aria-label="搜索渠道候选"
          placeholder="搜索厂商、型号或出口"
          @keydown.enter.prevent
        />
      </div>
      <ServiceModels
        v-if="mode === 'library'"
        v-model="rows"
        :preset="preset"
        :directory="directory"
        :catalog="catalog"
        @changed="emit('changed')"
        @manual="emit('manual')"
      />
      <div v-else class="options">
        <section v-for="[maker, items] in groups" :key="maker">
          <header>
            <b>{{ maker }}</b>
            <button
              v-if="mode === 'all' && items.length > 1 && items.some(batchable)"
              type="button"
              class="llm-text"
              :disabled="rows.length >= 100"
              @click="toggle(items.filter(batchable), false)"
            >
              选择 {{ items.filter(batchable).length }} 个唯一出口
            </button>
          </header>
          <div
            v-for="item in items"
            :key="item.row.upstream"
            class="outlet"
            :class="{ picked: selected(item.row.upstream) }"
          >
            <label
              ><input
                type="checkbox"
                :aria-label="'出口 ' + item.row.upstream"
                :checked="selected(item.row.upstream)"
                :disabled="
                  !selected(item.row.upstream) && (!!item.issue || rows.length >= 100)
                "
                @change="toggle([item], selected(item.row.upstream))"
              />
              <span
                >{{ item.name
                }}<small
                  ><template
                    v-if="actual(item.row) && actual(item.row) !== item.row.upstream"
                    >{{ actual(item.row) }} → </template
                  >{{ item.row.upstream }}</small
                ></span
              >
              <small>{{ state(item) }}</small></label
            >
            <button
              v-if="
                !selected(item.row.upstream) && !item.row.actual && rows.length < 100
              "
              type="button"
              class="llm-text"
              :aria-label="'手动映射 ' + item.row.upstream"
              @click="emit('manual', item.row.upstream)"
            >
              手动映射
            </button>
          </div>
        </section>
        <p v-if="!groups.size">
          {{
            !query && mode === "selected"
              ? "当前没有已选候选，请从全部候选中选择或手动填写。"
              : "没有匹配的型号。"
          }}
        </p>
      </div>
      <small v-if="preset.coding"
        >仅限编码客户端，需保留会话标识。请使用独立的仅编码模型 ID。</small
      >
      <small
        >按订阅实际范围选择。相同标准型号的多个出口请单独选定。当前
        {{ rows.filter((r) => r.actual || r.upstream).length }} / 100 条。</small
      >
    </template>
    <p v-else role="status">正在读取渠道型号…</p>
  </section>
</template>
<style scoped>
.outlets {
  display: grid;
  gap: 10px;
  min-width: 0;
  overflow-wrap: anywhere;
}
header,
.tabs,
label {
  display: flex;
  gap: 10px;
  align-items: center;
}
header {
  justify-content: space-between;
  flex-wrap: wrap;
}
.tabs {
  gap: 4px;
  flex-wrap: wrap;
}
.tabs button {
  background: none;
  border: 0;
  font: inherit;
  color: var(--rv-text-secondary);
  padding: 7px 10px;
  border-radius: 7px;
  cursor: pointer;
}
.tabs button[aria-pressed="true"] {
  background: color-mix(in srgb, var(--rv-primary) 10%, transparent);
  color: var(--rv-primary);
}
.tabs input {
  margin-left: auto;
  max-width: 100%;
  width: 190px;
}
.options {
  max-height: 320px;
  overflow: auto;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
}
.options header {
  padding: 8px 12px;
  background: var(--rv-bg);
  font-size: 13px;
}
.outlets .options .outlet label {
  flex: 1;
  min-width: 0;
  gap: 10px;
  cursor: pointer;
}
.outlets .options .outlet {
  display: flex;
  flex-direction: row;
  align-items: center;
  font-weight: 500;
  gap: 10px;
  padding: 10px 12px;
}
.outlet.picked {
  background: var(--rv-primary-soft);
}
.outlet:hover {
  background: color-mix(in srgb, var(--rv-primary) 9%, transparent);
}
label span {
  flex: 1;
}
.options .outlet input[type="checkbox"] {
  width: 16px;
  height: 16px;
  margin: 0;
  flex: none;
  accent-color: var(--rv-primary);
}
small {
  font-size: 12px;
  color: var(--rv-text-secondary);
  display: block;
}
label > small {
  max-width: 42%;
}
p {
  padding: 8px;
  margin: 0;
}
@media (max-width: 620px) {
  .tabs input {
    width: 100%;
  }
}
</style>
