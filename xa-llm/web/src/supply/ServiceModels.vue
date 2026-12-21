<script setup lang="ts">
import { computed, ref } from "vue";
import { Search } from "@element-plus/icons-vue";
import type { Model } from "../shared/observations";
import type { Directory } from "./definitions";
import {
  keywords,
  resolveReference,
  type Preset,
  type ReferenceModel,
  type SuggestedPair
} from "./references";
const props = defineProps<{ preset: Preset; catalog: Model[]; directory: Directory }>();
const rows = defineModel<SuggestedPair[]>({ required: true });
const emit = defineEmits<{ changed: []; resolve: [] }>();
const search = ref("");
const selected = computed(() => new Map(rows.value.map((row) => [row.reference, row])));
const groups = computed(() => {
  const result = new Map<string, ReferenceModel[]>();
  const q = search.value.trim().toLowerCase();
  for (const item of props.preset.models) {
    if (
      ![
        ...keywords(item),
        suggestions.value.get(item.id)!.actual,
        selected.value.get(item.id)?.actual ?? ""
      ].some((v) => v.toLowerCase().includes(q))
    )
      continue;
    if (!result.has(item.maker)) result.set(item.maker, []);
    result.get(item.maker)!.push(item);
  }
  return [...result];
});
const published = new Map(props.catalog.map((m) => [m.modelId, m]));
function status(id: string) {
  if (!id) return "待确认";
  const local = published.get(id);
  return [
    Object.hasOwn(props.directory.actualModels, id) ? "已登记" : "待登记",
    local ? (local.codingOnly ? "已上架 · 仅编码" : "已上架") : "未上架"
  ].join(" · ");
}
const suggestions = computed(
  () =>
    new Map(
      props.preset.models.map((item) => [
        item.id,
        resolveReference(
          item,
          props.directory.actualModels,
          props.catalog,
          props.preset.coding
        )
      ])
    )
);
function toggle(ids: string[]) {
  const remove = ids.every((id) => selected.value.has(id));
  if (remove)
    rows.value = rows.value.filter((r) => !r.reference || !ids.includes(r.reference));
  else {
    const next = ids
      .filter((id) => !selected.value.has(id))
      .map((id) => suggestions.value.get(id)!);
    rows.value = [
      ...rows.value,
      ...next.map((m) => ({ ...m, actual: m.conflict ? "" : m.actual }))
    ];
    if (next.some((m) => m.conflict)) emit("resolve");
  }
  emit("changed");
}
const matches = computed(() =>
  groups.value.flatMap(([, items]) => items.map((m) => m.id))
);
</script>
<template>
  <section class="pick-models" aria-label="渠道支持的模型">
    <div class="connect-row">
      <h3>渠道支持的模型</h3>
      <span aria-live="polite">已选 {{ rows.length }} 个模型</span>
    </div>
    <label class="finder"
      ><Search /><input
        v-model="search"
        type="search"
        placeholder="搜索厂商或模型"
        aria-label="搜索厂商或模型"
        @keydown.enter.prevent
    /></label>
    <button
      v-if="search && matches.length"
      type="button"
      class="llm-text"
      @click="toggle(matches)"
    >
      {{ matches.every((k) => selected.has(k)) ? "取消选择" : "选择" }}搜索结果（{{
        matches.length
      }}）
    </button>
    <p v-if="!matches.length">未找到候选。可清空搜索或手动添加模型。</p>
    <div v-for="[maker, items] in groups" :key="maker" class="family">
      <div class="connect-row">
        <strong>{{ maker }}</strong>
        <button type="button" class="llm-text" @click="toggle(items.map((m) => m.id))">
          {{ items.every((m) => selected.has(m.id)) ? "取消全选" : "全选" }} ·
          {{ items.filter((m) => selected.has(m.id)).length }} / {{ items.length }}
        </button>
      </div>
      <label
        v-for="item in items"
        :key="item.id"
        class="choice option"
        :class="{ chosen: selected.has(item.id) }"
      >
        <input
          type="checkbox"
          :aria-label="item.name"
          :checked="selected.has(item.id)"
          @change="toggle([item.id])"
        />
        <span
          ><b
            >{{ item.name
            }}{{
              selected.has(item.id) && !selected.get(item.id)?.actual ? " · 待核对" : ""
            }}</b
          >
          <code
            >{{ selected.get(item.id)?.actual ?? suggestions.get(item.id)?.actual
            }}<template
              v-if="
                (selected.get(item.id)?.actual ?? suggestions.get(item.id)?.actual) !==
                (selected.get(item.id)?.upstream ?? item.upstream)
              "
            >
              → {{ selected.get(item.id)?.upstream ?? item.upstream }}</template
            ></code
          >
          <small
            v-if="suggestions.get(item.id)?.conflict && !selected.get(item.id)?.actual"
            >{{ suggestions.get(item.id)?.conflict }}</small
          >
        </span>
        <small>{{
          status(
            selected.get(item.id)?.actual ?? suggestions.get(item.id)?.actual ?? ""
          )
        }}</small>
      </label>
    </div>
    <small
      >资料核对日期
      {{ preset.reviewedAt }}，请确认账号实际支持范围。未上架模型可提前接入。</small
    >
  </section>
</template>
<style scoped>
.pick-models,
.family {
  display: grid;
  gap: 10px;
  min-width: 0;
}
.family {
  gap: 8px;
}
.option {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 13px 15px;
  cursor: pointer;
  border-radius: 11px;
  border: 1px solid var(--rv-border);
}
.option.chosen,
.option:hover {
  border-color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.option input {
  accent-color: var(--rv-primary);
  width: 16px;
  height: 16px;
}
.option span {
  flex: 1;
  min-width: 0;
}
.option code,
.option span small {
  display: block;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.finder {
  position: relative;
}
.finder svg {
  position: absolute;
  left: 12px;
  width: 16px;
  top: 11px;
  color: var(--rv-text-secondary);
}
.finder input[type="search"] {
  padding-left: 36px;
}
@media (max-width: 520px) {
  .option {
    flex-wrap: wrap;
  }
  .option > small {
    width: 100%;
    margin-left: 28px;
  }
}
</style>
