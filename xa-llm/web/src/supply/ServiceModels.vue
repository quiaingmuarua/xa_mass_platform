<script setup lang="ts">
import { computed, defineAsyncComponent, ref } from "vue";
const ModelPicker = defineAsyncComponent(() => import("../reference/ModelPicker.vue"));
import type { Model } from "../shared/observations";
import type { Directory } from "./definitions";
import { templatePairs, type Preset, type SuggestedPair } from "./references";

const props = defineProps<{
  directory: Directory;
  catalog: Model[];
  preset?: Preset;
}>();
const rows = defineModel<SuggestedPair[]>({ required: true });
const emit = defineEmits<{ changed: []; manual: [] }>();
const search = ref("");
const maker = ref("");
const hasLocal = computed(() =>
  Object.values(props.directory.actualModels).some((m) => m.modelProvider)
);
const choosing = ref(!props.preset && !hasLocal.value);
const ids = computed(() => new Set(rows.value.map((r) => r.actual)));
function pick(items: SuggestedPair[], add: boolean) {
  const chosen = new Set(items.map((m) => m.actual));
  const current = rows.value.filter((r) => r.actual || r.reference || r.upstream);
  if (add)
    rows.value = [
      ...current,
      ...items
        .filter((m) => !ids.value.has(m.actual))
        .map((m) => removed.get(key(m)) ?? m)
    ];
  else {
    for (const r of current) if (chosen.has(r.actual)) removed.set(key(r), r);
    rows.value = current.filter((r) => !chosen.has(r.actual));
  }
  emit("changed");
}
// A selection expands once into this draft. No maker wildcard is saved.
const removed = new Map<string, SuggestedPair>();
const published = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const references = computed(() =>
  props.preset ? templatePairs(props.preset, props.directory, props.catalog) : []
);
const key = (row: SuggestedPair) =>
  row.reference ? "ref:" + row.reference : "model:" + row.actual;
const active = computed(
  () =>
    new Map(rows.value.filter((r) => r.actual || r.reference).map((r) => [key(r), r]))
);
type Choice = {
  key: string;
  row: SuggestedPair;
  name: string;
  selected: boolean;
  detail: string;
};
type Group = {
  id: string;
  name: string;
  models: Choice[];
  selected: number;
  excluded: number;
};
const groups = computed(() => {
  const map = new Map<string, Group>(),
    seen = new Set<string>();
  function add(source: SuggestedPair) {
    const id = key(source);
    const row = active.value.get(id) ?? removed.get(id) ?? source;
    const model = row.actual;
    if (model && seen.has(model)) return;
    const known = props.directory.actualModels[model];
    const maker = known?.modelProvider ?? row.maker;
    const selected = active.value.has(id);
    if (!selected && !maker) return;
    if (model) seen.add(model);
    const group = map.get(maker) ?? {
      id: maker,
      name:
        props.directory.modelProviders[maker]?.displayName ||
        row.makerName ||
        maker ||
        "未指定厂商",
      models: [] as Choice[],
      selected: 0,
      excluded: 0
    };
    map.set(maker, group);
    const local = published.value.get(model);
    if (!selected && props.preset?.coding && local && !local.codingOnly) {
      group.excluded++;
      return;
    }
    const name =
      known?.displayName || row.displayName || model || row.reference || "待核对";
    const detail = [
      model || "待核对",
      row.upstream !== model ? "→ " + row.upstream : "",
      !known ? "待登记" : "",
      !local ? "未上架" : local.codingOnly ? "仅编码" : "通用"
    ]
      .filter(Boolean)
      .join(" · ");
    group.models.push({ key: id, row, name, selected, detail });
    if (selected) group.selected++;
  }
  // Exact upstream names from the preset and manual overrides win over identity mappings.
  const options = new Map(active.value);
  for (const row of references.value)
    if (!options.has(key(row))) options.set(key(row), row);
  for (const [id, row] of removed) if (!options.has(id)) options.set(id, row);
  for (const row of options.values()) add(row);
  for (const [id, model] of Object.entries(props.directory.actualModels)) {
    if (!model.modelProvider || seen.has(id)) continue;
    add({ actual: id, upstream: id, maker: model.modelProvider, makerName: "" });
  }
  const order = new Set([
    ...references.value.map((r) => r.maker),
    ...Object.keys(props.directory.modelProviders),
    ...map.keys()
  ]);
  return [...order].flatMap((id) => (map.has(id) ? [map.get(id)!] : []));
});
const selectedGroups = computed(() => groups.value.filter((g) => g.selected));
const matches = computed(() => {
  const q = search.value.trim().toLowerCase();
  return q
    ? groups.value.filter((g) =>
        [
          g.name,
          g.id,
          ...g.models.flatMap((m) => [m.name, m.row.actual, m.row.upstream])
        ].some((v) => v.toLowerCase().includes(q))
      )
    : groups.value;
});
function update(items: Choice[], include: boolean) {
  const ids = new Set(items.map((m) => m.key));
  const next = rows.value.filter(
    (r) => r.actual || r.reference || r.upstream || r.maker
  );
  if (include) {
    const additions = items.filter((m) => !m.selected);
    for (const item of additions) removed.delete(item.key);
    rows.value = [...next, ...additions.map((m) => ({ ...m.row }))];
  } else {
    for (const item of items) if (item.selected) removed.set(item.key, { ...item.row });
    rows.value = next.filter((row) => !ids.has(key(row)));
  }
  emit("changed");
}
</script>
<template>
  <section class="pick-models" aria-label="渠道支持的模型">
    <div class="headline">
      <strong>{{ choosing ? "按厂商选型号" : "按厂商添加模型" }}</strong>
      <button
        v-if="!preset && hasLocal"
        class="llm-text"
        type="button"
        @click="choosing = !choosing"
      >
        {{ choosing ? "使用已登记模型" : "从标准目录选" }}
      </button>
      <button type="button" class="llm-text" @click="emit('manual')">
        ＋ 手动添加
      </button>
    </div>
    <ModelPicker
      v-if="choosing"
      :maker="maker"
      :directory="directory"
      :catalog="catalog"
      channel
      :selected="ids"
      @choose="maker = $event"
      @pick="pick"
    />
    <template v-else>
      <input
        v-if="groups.length > 8"
        v-model="search"
        type="search"
        aria-label="搜索厂商或型号"
        placeholder="搜索厂商或型号"
        @keydown.enter.prevent
      />
      <div
        v-if="matches.length"
        class="makers"
        role="group"
        aria-label="按厂商选择模型"
      >
        <button
          v-for="g in matches"
          :key="g.id"
          type="button"
          :value="g.id"
          :disabled="!g.models.length"
          :title="
            g.models.length
              ? g.selected
                ? '移除该厂商的模型'
                : '加入该厂商全部可选模型'
              : '没有符合编码用途的模型'
          "
          :aria-pressed="!!g.selected"
          @click="update(g.models, !g.selected)"
        >
          <span class="tick" aria-hidden="true">{{ g.selected ? "✓" : "" }}</span>
          <b>{{ g.name }}</b>
          <small>{{
            g.models.length
              ? g.selected
                ? g.selected + " / " + g.models.length
                : g.models.length + " 款"
              : "仅通用"
          }}</small>
        </button>
      </div>
      <small v-else>{{
        search ? "没有匹配的厂商。" : "模型库暂无已归属厂商的型号，可手动添加。"
      }}</small>
    </template>
    <div v-if="!choosing || active.size" class="range-heading">
      <strong>渠道模型</strong>
      <span aria-live="polite" :class="{ over: active.size > 100 }"
        >{{ selectedGroups.length }} 个厂商 · {{ active.size }} / 100 个模型</span
      >
    </div>
    <div v-if="selectedGroups.length" class="picked">
      <section v-for="g in selectedGroups" :key="g.id">
        <div class="family">
          <b>{{ g.name }}</b>
          <small v-if="g.excluded">已排除 {{ g.excluded }} 个通用型号</small>
          <button
            v-if="g.selected < g.models.length"
            type="button"
            class="llm-text"
            @click="update(g.models, true)"
          >
            补全 {{ g.models.length - g.selected }} 款
          </button>
        </div>
        <div class="tokens">
          <button
            v-for="m in g.models"
            :key="m.key"
            type="button"
            :class="{ omitted: !m.selected, unresolved: !m.row.actual }"
            :aria-label="(m.selected ? '移除 ' : '恢复 ') + m.name"
            :title="m.detail"
            @click="update([m], !m.selected)"
          >
            <span>{{ m.name }}<small v-if="!m.row.actual"> · 待核对</small></span>
            <span aria-hidden="true">{{ m.selected ? "×" : "＋" }}</span>
          </button>
        </div>
      </section>
    </div>
    <div v-else-if="!choosing" class="empty">
      点击厂商可加入该厂商的型号，再移除不需要的型号。
    </div>
    <small v-if="active.size > 100" class="over" role="alert"
      >超过渠道上限，请至少移除 {{ active.size - 100 }} 个模型。</small
    >
    <small v-else-if="preset?.coding" class="condition"
      >仅限编码代理，请核对订阅范围和用途。</small
    >
    <small v-else-if="active.size"
      >仅保存选中的模型。厂商后续新增型号不会自动加入。</small
    >
  </section>
</template>
<style scoped>
.pick-models {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 11px;
  line-height: 1.5;
  color: var(--rv-text);
}
.headline,
.range-heading,
.family,
.tokens {
  display: flex;
  align-items: center;
  gap: 6px 10px;
  flex-wrap: wrap;
}
.headline span,
.range-heading span,
.pick-models small,
.family b {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.headline button,
.range-heading span,
.family button {
  margin-left: auto;
}
.pick-models .llm-text {
  font-size: 13px;
}
.makers {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 7px;
  max-height: 199px;
  overflow: auto;
  padding: 2px;
  margin: -2px;
}
.makers button {
  display: flex;
  align-items: center;
  gap: 9px;
  text-align: left;
  border-radius: 9px;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  padding: 9px 11px;
  cursor: pointer;
  color: var(--rv-text);
  font: inherit;
  min-width: 0;
}
.makers b {
  font-size: 13px;
  font-weight: 550;
  overflow-wrap: anywhere;
}
.makers small {
  margin-left: auto;
  white-space: nowrap;
}
.tick {
  display: grid;
  place-items: center;
  flex: none;
  width: 16px;
  height: 16px;
  border-radius: 5px;
  border: 1px solid var(--rv-border-strong);
  font-size: 12px;
}
.makers [aria-pressed="true"] .tick {
  background: var(--rv-primary);
  border-color: transparent;
  color: white;
}
.makers button[aria-pressed="true"] {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.makers button:enabled:hover,
.tokens button:hover {
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.makers button:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}
.range-heading {
  margin-top: 4px;
  padding-top: 12px;
  border-top: 1px solid var(--rv-border);
}
.picked {
  display: grid;
  gap: 13px;
  max-height: 240px;
  overflow: auto;
  padding: 1px;
}
.family {
  margin-bottom: 6px;
}
.tokens {
  gap: 6px;
}
.tokens button {
  display: inline-flex;
  align-items: center;
  text-align: left;
  gap: 9px;
  overflow-wrap: anywhere;
  cursor: pointer;
  color: var(--rv-text);
  background: var(--rv-bg);
  border-radius: 7px;
  border: 1px solid var(--rv-border);
  padding: 5px 9px;
  font: inherit;
  font-size: 13px;
}
.tokens button span:last-child {
  font-size: 16px;
  color: var(--rv-text-secondary);
  line-height: 1;
}
.tokens button.omitted {
  border-style: dashed;
  background: transparent;
  color: var(--rv-text-secondary);
}
.tokens button.unresolved,
.pick-models .over,
.tokens button.unresolved small {
  color: var(--rv-warning);
}
.empty {
  background: var(--rv-bg);
  padding: 14px;
  border-radius: 9px;
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.condition {
  line-height: 1.65;
}
@media (min-width: 940px) {
  .makers {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .makers button {
    padding: 9px 7px;
    gap: 6px;
  }
  .makers small {
    font-size: 11px;
  }
  .picked > section {
    display: grid;
    grid-template-columns: minmax(80px, 22%) 1fr;
    gap: 10px;
  }
  .family {
    margin: 0;
    align-content: center;
  }
  .family button {
    margin-left: 0;
  }
}
@media (max-width: 550px) {
  .makers button {
    padding: 8px;
    gap: 5px;
    flex-wrap: wrap;
  }
  .makers small {
    font-size: 11px;
  }
  .makers {
    max-height: 230px;
  }
}
</style>
