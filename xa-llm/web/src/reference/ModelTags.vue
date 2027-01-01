<script setup lang="ts">
import {
  ChatDotRound,
  Film,
  Picture,
  MagicStick,
  SetUp,
  Headset
} from "@element-plus/icons-vue";
defineProps<{ tags: string[]; brief?: boolean }>();
const icons = {
  文本: ChatDotRound,
  视频生成: Film,
  推理: MagicStick,
  工具调用: SetUp,
  图片输入: Picture,
  图片参考: Picture,
  有声视频: Headset,
  音频输入: Headset,
  视频输入: Film,
  结构化输出: SetUp
};
</script>
<template>
  <div class="model-tags">
    <span v-for="t in brief ? tags.slice(0, 4) : tags" :key="t">
      <component :is="icons[t as keyof typeof icons]" aria-hidden="true" />{{ t }}
    </span>
  </div>
</template>
<style scoped>
.model-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  align-items: center;
}
.model-tags span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border-radius: 6px;
  font-size: 12px;
  line-height: 22px;
  padding: 0 7px;
  color: color-mix(in srgb, var(--rv-text-secondary) 76%, var(--rv-text));
  background: color-mix(in srgb, var(--rv-bg) 95%, var(--rv-surface));
}
.model-tags svg {
  width: 13px;
  height: 13px;
}
</style>
