<script setup lang="ts">
import { usageTypeLabel } from "../shared/observations";
defineProps<{ candidates: string[] }>();
const models = defineModel<string[]>("models", { required: true });
const count = defineModel<number>("count", { required: true });
const usage = defineModel<string>("usage", { required: true });
</script>
<template>
  <label
    >使用类型<select v-model="usage">
      <option value="">未声明</option>
      <option
        v-for="u in ['subscription', 'pay-as-you-go', 'self-hosted']"
        :key="u"
        :value="u"
      >
        {{ usageTypeLabel(u) }}
      </option>
    </select></label
  >
  <slot />
  <label
    >并发预算<input v-model.number="count" type="number" min="1" max="15000" required
  /></label>
  <fieldset>
    <legend>供给模型 · 共享并发预算</legend>
    <label v-for="m in candidates" :key="m" class="choice"
      ><input v-model="models" type="checkbox" :value="m" />{{ m }}</label
    >
    <small v-if="!candidates.length">请先为该 Host 创建渠道和模型映射。</small>
  </fieldset>
</template>
