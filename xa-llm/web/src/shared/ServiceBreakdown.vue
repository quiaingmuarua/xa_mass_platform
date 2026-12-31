<script setup lang="ts">
import type { Services } from "./agents";
import { points } from "./pricing";

defineProps<{ value?: Services | null }>();
</script>
<template>
  <template v-if="value?.videoTasks">
    <small
      >对话 · 计价 {{ points(value.messageConsumptionPoints, true) }} · 实扣
      {{ points(value.messageDebitedPoints, true) }}</small
    >
    <small
      >视频 {{ value.videoTasks.toLocaleString() }} 条 · 计价
      {{ points(value.videoConsumptionPoints, true) }} · 实扣
      {{ points(value.videoDebitedPoints, true) }}</small
    >
    <small v-if="value.videoUnpriced" class="llm-warning"
      >视频未计价 {{ value.videoUnpriced }} 条</small
    >
  </template>
</template>
<style scoped>
small {
  display: block;
  overflow-wrap: anywhere;
  line-height: 1.65;
}
</style>
