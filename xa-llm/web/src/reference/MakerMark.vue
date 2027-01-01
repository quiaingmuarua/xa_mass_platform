<script lang="ts">
import { computed } from "vue";
import openai from "./marks/openai.svg";
import deepseek from "./marks/deepseek-color.svg";
import qwen from "./marks/qwen-color.svg";
import anthropic from "./marks/claude-color.svg";
import google from "./marks/gemini-color.svg";
import mistral from "./marks/mistral-color.svg";
import bytedance from "./marks/bytedance-color.svg";
import moonshot from "./marks/kimi-color.svg";
import zhipu from "./marks/zhipu-color.svg";

const icons = new Map(
  Object.entries({
    openai,
    deepseek,
    qwen,
    anthropic,
    google,
    mistral,
    bytedance,
    moonshot,
    zhipu
  })
);
</script>
<script setup lang="ts">
const props = defineProps<{ maker?: string | null }>();
const icon = computed(() => icons.get(props.maker?.toLowerCase() ?? ""));
</script>
<template>
  <span class="maker-mark" aria-hidden="true">
    <img v-if="icon" :src="icon" alt="" />
    <span v-else>{{ maker?.slice(0, 1).toUpperCase() || "?" }}</span>
  </span>
</template>
<style scoped>
.maker-mark {
  display: grid;
  place-items: center;
  width: var(--mark-size, 42px);
  height: var(--mark-size, 42px);
  flex: none;
  border-radius: 27%;
  background: var(--rv-surface-raised);
  border: 1px solid var(--rv-border);
  color: var(--rv-text-secondary);
  font-weight: 650;
}
.maker-mark:has(img) {
  background: #fff;
}
.maker-mark img {
  width: 72%;
  height: 72%;
  object-fit: contain;
}
</style>
