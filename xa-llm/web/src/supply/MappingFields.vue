<script setup lang="ts">
import { Close, Plus } from "@element-plus/icons-vue";
import { computed, ref } from "vue";
import type { Directory } from "./definitions";
import type { Supply } from "../resources/inventory";
const props = defineProps<{
  catalog?: string[];
  definitions?: boolean;
  directory?: Directory;
  supply?: Map<string, Supply>;
}>();
const maker = ref("");
const options = computed(() =>
  props.catalog?.filter(
    (id) =>
      !maker.value || props.directory?.actualModels[id]?.modelProvider === maker.value
  )
);
function describe(id: string) {
  const model = props.directory?.actualModels[id];
  const entry = props.supply?.get(id)?.catalog;
  const owner = model?.modelProvider;
  return [
    model?.displayName,
    owner
      ? (props.directory?.modelProviders[owner]?.displayName ?? owner)
      : "厂商未指定",
    entry ? (entry.codingOnly ? "仅编码" : "通用 Messages") : "未上架"
  ]
    .filter(Boolean)
    .join(" · ");
}
const rows = defineModel<string[][]>({ required: true });
const emit = defineEmits<{ changed: [] }>();
</script>
<template>
  <h3>模型映射</h3>
  <template v-if="directory">
    <label
      >按厂商筛选候选模型<select v-model="maker">
        <option value="">全部厂商</option>
        <option v-for="(m, k) in directory.modelProviders" :key="k" :value="k">
          {{ m.displayName === k ? k : `${m.displayName} · ${k}` }}
        </option>
      </select></label
    >
    <small
      >输入实际模型 ID 搜索已登记模型。切换厂商只筛选建议，保留已填写的映射。</small
    >
  </template>
  <div class="map-pair"><b>实际模型 ID</b><b>上游请求模型</b></div>
  <datalist v-if="catalog" id="actual-models">
    <option v-for="id in options" :key="id" :value="id">
      {{ directory ? describe(id) : id }}
    </option>
  </datalist>
  <div v-for="(pair, i) in rows" :key="i" class="map-pair">
    <input
      v-model.trim="pair[0]"
      aria-label="实际模型"
      required
      maxlength="128"
      :list="catalog ? 'actual-models' : undefined"
      :placeholder="catalog ? '目录或新 ID' : ''"
    />
    <input v-model.trim="pair[1]" aria-label="上游请求模型" required maxlength="128" />
    <button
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
      v-if="catalog && pair[0]"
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
