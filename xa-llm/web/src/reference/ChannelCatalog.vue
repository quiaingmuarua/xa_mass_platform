<script setup lang="ts">
import { computed, ref } from "vue";
import type { Directory } from "../supply/definitions";
import type { Model } from "../shared/observations";
import type { Preset, SuggestedPair } from "../supply/references";
import { validModel } from "../supply/summary";
import ServiceModels from "../supply/ServiceModels.vue";
import { localIndex, providerFor, useReference } from "./catalog";
const props = defineProps<{
  preset: Preset;
  directory: Directory;
  catalog: Model[];
  editing?: boolean;
}>();
const rows = defineModel<SuggestedPair[]>({ required: true });
const emit = defineEmits<{ changed: []; manual: [] }>();
const { snapshot, failed } = useReference();
const mode = ref<"featured" | "all" | "selected">(
  props.editing ? "selected" : "featured"
);
const query = ref("");
const local = computed(() => localIndex(props.directory, props.catalog));
const source = computed(() => snapshot.value?.providers.get(providerFor(props.preset)));
const unconfirmed = computed(() =>
  !source.value
    ? []
    : rows.value.filter(
        (r) =>
          r.upstream &&
          !source.value?.has(r.upstream) &&
          !props.preset.models.some((item) => item.upstream === r.upstream)
      )
);
const options = computed(() => {
  const all = [];
  const fallback = new Map(props.preset.models.map((item) => [item.upstream, item]));
  for (const item of source.value?.values() ?? []) {
    const featured = fallback.get(item.upstream);
    const m = item.model;
    // A different exit for the same canonical version competes for the same
    // suggested ID, even if the deployment uses a shorter, reviewed name.
    const primary =
      m &&
      props.preset.models.find(
        (candidate) => source.value?.get(candidate.upstream)?.model === m
      );
    const id = featured?.id ?? primary?.id ?? m?.id ?? item.upstream;
    const guess = id + (props.preset.coding ? "-coding" : "");
    const prepared = m
      ? local.value.prepare(
          m,
          item.upstream,
          props.preset.coding,
          featured || primary ? guess : undefined
        )
      : undefined;
    const name = featured?.name ?? item.name;
    const owner = featured?.maker ?? m?.maker ?? "";
    const rule =
      prepared?.issue ??
      (!validModel(guess) || !validModel(item.upstream)
        ? "名称格式不兼容"
        : !owner
          ? "缺少标准关联，请手动核对"
          : "");
    const row: SuggestedPair = {
      actual: guess,
      maker: owner,
      makerName: m?.makerName ?? owner,
      displayName: name,
      upstream: item.upstream,
      reference: featured?.id,
      standard: m?.canonical
    };
    all.push({
      row,
      issue: rule,
      standard: m?.canonical,
      featured: !!featured,
      name,
      maker: m?.makerName ?? (owner || "待核对")
    });
  }
  return all;
});
const groups = computed(() => {
  const picked = new Set(rows.value.map((r) => r.upstream));
  const existing = new Map(rows.value.map((r) => [r.actual, r]));
  const result = new Map<string, typeof options.value>();
  const q = query.value.trim().toLowerCase();
  for (const item of options.value) {
    const value = item.row.upstream;
    if (
      !q &&
      ((mode.value === "featured" && !item.featured) ||
        (mode.value === "selected" && !picked.has(value)))
    )
      continue;
    if (
      q &&
      ![item.name, item.maker, item.standard, item.row.actual, value]
        .join(" ")
        .toLowerCase()
        .includes(q)
    )
      continue;
    const list = result.get(item.maker) ?? [];
    const other = existing.get(item.row.actual);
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
function actual(row: SuggestedPair) {
  return selection.value.get(row.upstream) ?? row.actual;
}
function state(item: (typeof options.value)[number]) {
  const id = actual(item.row);
  if (!id) return "需核对实际 ID";
  if (!selected(item.row.upstream) && item.issue) return item.issue;
  const published = local.value.published.get(id);
  if (published) return published.codingOnly ? "已上架 · 仅编码" : "已上架";
  return local.value.local.has(id) ? "已登记 · 未上架" : "待登记";
}
function toggle(items: typeof options.value, remove: boolean) {
  const next = rows.value.filter((r) => r.actual || r.upstream || r.reference);
  if (remove) {
    const names = new Set(items.map((x) => x.row.upstream));
    rows.value = next.filter((r) => !names.has(r.upstream));
  } else {
    const ids = new Set(next.map((r) => r.actual));
    const counts = new Map<string, number>();
    for (const { row } of items)
      counts.set(row.actual, (counts.get(row.actual) ?? 0) + 1);
    for (const { row, issue, featured } of items) {
      if (issue || ids.has(row.actual) || selected(row.upstream) || next.length >= 100)
        continue;
      if (counts.get(row.actual)! > 1 && !featured) continue;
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
    <p v-if="failed">参考资料加载失败，可继续手动配置。</p>
    <template v-else-if="source">
      <header>
        <strong>{{ preset.name }} · 型号建议</strong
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
          :aria-pressed="!query && mode === 'featured'"
          @click="
            query = '';
            mode = 'featured';
          "
        >
          精选
        </button>
        <button
          type="button"
          :aria-pressed="!query && mode === 'all'"
          @click="
            query = '';
            mode = 'all';
          "
        >
          全部候选 {{ source.size }}
        </button>
        <button
          type="button"
          :aria-pressed="!query && mode === 'selected'"
          @click="
            query = '';
            mode = 'selected';
          "
        >
          已选择 {{ rows.filter((r) => r.actual || r.upstream).length
          }}{{ editing ? "" : " · 模型库" }}
        </button>
        <input
          v-if="mode !== 'selected' || editing"
          v-model="query"
          type="search"
          aria-label="搜索渠道候选"
          placeholder="搜索厂商、型号或出口"
          @keydown.enter.prevent
        />
      </div>
      <ServiceModels
        v-if="mode === 'selected' && !editing"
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
              v-if="items.length > 1"
              type="button"
              class="llm-text"
              @click="toggle(items, false)"
            >
              补充无冲突型号
            </button>
          </header>
          <label
            v-for="item in items"
            :key="item.row.upstream"
            class="outlet"
            :class="{ picked: selected(item.row.upstream) }"
          >
            <input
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
            <small>{{ state(item) }}</small>
          </label>
        </section>
        <p v-if="!groups.size">没有其他匹配候选。手工映射可在下方核对。</p>
      </div>
      <small v-if="preset.coding"
        >仅限编码客户端，需保留会话标识。请使用独立的仅编码模型 ID。</small
      >
      <small
        >按订阅实际范围选择。相同标准型号的多个出口请单独选定。当前
        {{ rows.filter((r) => r.actual || r.upstream).length }} / 100 条。</small
      >
    </template>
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
.outlets .options label.outlet {
  display: flex;
  flex-direction: row;
  align-items: center;
  font-weight: 500;
  gap: 10px;
  padding: 10px 12px;
  cursor: pointer;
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
