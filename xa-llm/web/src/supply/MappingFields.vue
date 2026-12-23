<script setup lang="ts">
import { Close, Plus } from "@element-plus/icons-vue";
import { computed, ref, onMounted } from "vue";
import type { Directory } from "./definitions";
import type { Model } from "../shared/observations";
const props = defineProps<{
  catalog?: string[];
  definitions?: boolean;
  creatingChannel?: boolean;
  fixed?: Record<string, string>;
  directory?: Directory;
  published?: ReadonlyMap<string, Model>;
  desktopNames?: Map<string, string[]>;
  desktopEdits?: Map<string, string>;
  activating?: Set<string>;
  focusModel?: string;
}>();
const clientInputs = ref<HTMLInputElement[]>([]);
const showClientNames = ref(false);
const clientNamesVisible = computed(
  () =>
    props.definitions &&
    (!props.creatingChannel || showClientNames.value || !!props.desktopEdits?.size)
);
onMounted(() => {
  if (!props.focusModel) return;
  const input = clientInputs.value.find((el) => el.dataset.model === props.focusModel);
  input?.focus();
  input?.select();
});
function owner(id: string) {
  return props.directory?.actualModels[id]?.modelProvider;
}
function clientNames(id: string) {
  return props.desktopEdits?.get(id) ?? props.desktopNames?.get(id)?.join(", ") ?? "";
}
const maker = ref("");
const options = computed(() =>
  props.catalog?.filter(
    (id) =>
      !maker.value || props.directory?.actualModels[id]?.modelProvider === maker.value
  )
);
function describe(id: string) {
  const model = props.directory?.actualModels[id];
  const entry = props.published?.get(id);
  const owner = model?.modelProvider;
  return [
    model?.displayName,
    owner
      ? (props.directory?.modelProviders[owner]?.displayName ?? owner)
      : "厂商未指定",
    entry ? (entry.codingOnly ? "仅编码" : "通用") : "未上架"
  ]
    .filter(Boolean)
    .join(" · ");
}
const rows = defineModel<string[][]>({ required: true });
const choices = computed(() => {
  const selected = new Set(rows.value.map(([id]) => id));
  return options.value?.filter((id) => !selected.has(id)) ?? [];
});
function addModel(event: Event) {
  const select = event.target as HTMLSelectElement;
  if (!select.value) return;
  const empty = rows.value.find(([id, up]) => !id && !up);
  if (empty) empty[0] = empty[1] = select.value;
  else if (rows.value.length < 100) rows.value.push([select.value, select.value]);
  select.value = "";
}
function changeModel(row: string[], id: string) {
  if (props.definitions && (!row[1] || row[1] === row[0])) row[1] = id;
  row[0] = id;
}
function entryStatus(id: string) {
  const key = owner(id);
  if (key && props.directory?.desktopMappings?.[key]?.enabled) return "共享入口已启用";
  return key && props.activating?.has(key) ? "保存后启用" : "共享入口未启用";
}
const emit = defineEmits<{ changed: []; desktop: [id: string, names: string] }>();
</script>
<template>
  <template v-if="directory">
    <div class="mapping-picker">
      <h3>{{ creatingChannel ? "支持模型" : "模型映射" }}</h3>
      <select v-model="maker" aria-label="按厂商筛选候选模型">
        <option value="">全部厂商</option>
        <option v-for="(m, k) in directory.modelProviders" :key="k" :value="k">
          {{ m.displayName === k ? k : `${m.displayName} · ${k}` }}
        </option>
      </select>
      <select
        aria-label="从已登记模型中添加"
        :disabled="
          !choices.length || (rows.length >= 100 && rows.every(([id, up]) => id || up))
        "
        @change="addModel"
      >
        <option value="">
          {{ choices.length ? "从已登记模型中添加…" : "无其他候选模型" }}
        </option>
        <option v-for="id in choices" :key="id" :value="id">
          {{
            directory.actualModels[id].displayName &&
            directory.actualModels[id].displayName !== id
              ? directory.actualModels[id].displayName + " · "
              : ""
          }}{{ id }}
        </option>
      </select>
    </div>
    <div class="mapping-note">
      <small>选择或填写实际模型，上游名称默认同名，可按渠道修改。</small>
      <button
        v-if="creatingChannel && !clientNamesVisible"
        type="button"
        class="llm-text"
        @click="showClientNames = true"
      >
        配置客户端请求名
      </button>
      <small v-if="clientNamesVisible"
        >客户端请求名可选，多个名称用逗号分隔，仅影响兼容入口。</small
      >
    </div>
  </template>
  <h3 v-else>模型映射</h3>
  <div class="map-pair" :class="{ 'with-desktop': clientNamesVisible }">
    <b v-if="clientNamesVisible">客户端请求名</b>
    <b>实际模型 ID</b><b>上游请求模型</b>
  </div>
  <datalist v-if="catalog" id="actual-models">
    <option v-for="id in options" :key="id" :value="id">
      {{ directory ? describe(id) : id }}
    </option>
  </datalist>
  <div
    v-for="(pair, i) in rows"
    :key="i"
    class="map-pair"
    :class="{ 'with-desktop': clientNamesVisible }"
  >
    <input
      v-if="clientNamesVisible"
      ref="clientInputs"
      :data-model="pair[0]"
      :value="clientNames(pair[0])"
      aria-label="客户端请求名"
      :title="clientNames(pair[0])"
      :disabled="!owner(pair[0])"
      :placeholder="
        !pair[0]
          ? '选择实际模型后填写'
          : !owner(pair[0])
            ? '需先登记模型厂商'
            : '可选 · 客户端名称'
      "
      autocomplete="off"
      @input="emit('desktop', pair[0], ($event.target as HTMLInputElement).value)"
    />
    <input
      :readonly="!!fixed && Object.hasOwn(fixed, pair[0])"
      :value="pair[0]"
      aria-label="实际模型"
      required
      maxlength="128"
      :list="catalog ? 'actual-models' : undefined"
      :placeholder="catalog ? '目录或新 ID' : ''"
      @input="changeModel(pair, ($event.target as HTMLInputElement).value.trim())"
    />
    <input
      v-model.trim="pair[1]"
      :readonly="!!fixed && Object.hasOwn(fixed, pair[0])"
      aria-label="上游请求模型"
      :placeholder="definitions ? '渠道识别的名称' : ''"
      required
      maxlength="128"
    />
    <button
      v-if="!fixed || !Object.hasOwn(fixed, pair[0])"
      type="button"
      class="llm-text"
      aria-label="移除映射"
      @click="
        rows.splice(i, 1);
        emit('changed');
      "
    >
      <Close />
    </button>
    <div v-if="clientNamesVisible && pair[0]" class="client-suggestion">
      <template v-if="owner(pair[0])">
        <button
          v-if="!clientNames(pair[0])"
          type="button"
          class="llm-text"
          aria-label="客户端填入同名"
          @click="emit('desktop', pair[0], pair[0])"
        >
          使用实际模型名
        </button>
        <small v-else>/desktop/{{ owner(pair[0]) }} · {{ entryStatus(pair[0]) }}</small>
      </template>
    </div>
    <small v-if="catalog && pair[0]">{{
      catalog.includes(pair[0])
        ? definitions
          ? "已登记 · " + describe(pair[0])
          : "已上架"
        : definitions
          ? "尚未登记"
          : "未上架 · 可提前供给"
    }}</small>
    <button
      v-if="catalog && pair[0] && (!fixed || !Object.hasOwn(fixed, pair[0]))"
      type="button"
      class="llm-text"
      @click="
        pair[1] = pair[0];
        emit('changed');
      "
    >
      填入同名
    </button>
  </div>
  <button
    class="llm-button"
    type="button"
    :disabled="rows.length >= 100"
    @click="
      rows.push(['', '']);
      emit('changed');
    "
  >
    <Plus />添加模型映射
  </button>
</template>
<style scoped>
.mapping-note {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px 12px;
}
.mapping-note button {
  font-size: 13px;
}
.mapping-picker {
  display: grid;
  grid-template-columns: auto minmax(105px, 0.55fr) minmax(140px, 1fr);
  gap: 12px;
  align-items: center;
}
.mapping-picker h3 {
  margin: 0 10px 0 0;
}
.map-pair.with-desktop {
  grid-template-columns: repeat(3, minmax(0, 1fr)) 26px;
  gap: 7px 12px;
}
.with-desktop small,
.client-suggestion {
  font-size: 12px;
  overflow-wrap: anywhere;
}
.with-desktop button {
  justify-self: start;
}
.with-desktop input:disabled {
  opacity: 0.7;
  cursor: not-allowed;
}
.with-desktop:focus-within {
  color: var(--rv-primary);
}
@media (max-width: 600px) {
  .mapping-picker {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1.6fr);
  }
  .mapping-picker h3 {
    grid-column: 1 / -1;
  }
  .with-desktop:has(b) {
    display: none;
  }
  .map-pair.with-desktop:has(input) {
    grid-template-columns: minmax(0, 1fr) auto;
    border-top: 1px solid var(--rv-border);
    padding-top: 12px;
  }
  .with-desktop input[aria-label="实际模型"] {
    grid-row: 1;
    grid-column: 1;
  }
  .with-desktop button[aria-label="移除映射"] {
    grid-row: 1;
    grid-column: 2;
  }
  .with-desktop > small {
    grid-column: 1/-1;
    grid-row: 2;
  }
  .with-desktop input[aria-label="客户端请求名"] {
    grid-row: 3;
    grid-column: 1;
  }
  .client-suggestion {
    grid-row: 3;
    grid-column: 2;
    max-width: 80px;
  }
  .with-desktop input[aria-label="上游请求模型"] {
    grid-row: 4;
    grid-column: 1;
  }
}
</style>
