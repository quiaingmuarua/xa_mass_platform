<script setup lang="ts">
import { Close, Plus } from "@element-plus/icons-vue";
defineProps<{ catalog?: string[]; definitions?: boolean }>();
const rows = defineModel<string[][]>({ required: true });
const emit = defineEmits<{ changed: [] }>();
</script>
<template>
  <h3>模型映射</h3>
  <div class="map-pair"><b>实际模型</b><b>上游请求模型</b></div>
  <datalist v-if="catalog" id="actual-models">
    <option v-for="id in catalog" :key="id" :value="id" />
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
          ? "已登记"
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
