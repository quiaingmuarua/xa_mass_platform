<script setup lang="ts">
import { ref, onBeforeUnmount } from "vue";
import { CopyDocument, Check } from "@element-plus/icons-vue";

const props = defineProps<{ value: string; label: string }>();
const status = ref("");
let timer: ReturnType<typeof setTimeout> | undefined;
async function copy() {
  try {
    await navigator.clipboard.writeText(props.value);
    status.value = "已复制";
  } catch {
    status.value = "请手动复制";
  }
  clearTimeout(timer);
  timer = setTimeout(() => (status.value = ""), 2000);
}
onBeforeUnmount(() => clearTimeout(timer));
</script>
<template>
  <button
    type="button"
    :aria-label="'复制' + label"
    :title="'复制' + label"
    class="copy-value"
    @click="copy"
  >
    <Check v-if="status === '已复制'" /><CopyDocument v-else />
    <span aria-live="polite">{{ status }}</span>
  </button>
</template>
<style scoped>
.copy-value {
  position: relative;
  display: inline-grid;
  place-items: center;
  flex: none;
  border: 0;
  border-radius: 5px;
  cursor: pointer;
  padding: 4px;
  background: none;
  color: inherit;
  opacity: 0.75;
}
.copy-value:hover,
.copy-value:focus-visible {
  opacity: 1;
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
}
.copy-value svg {
  width: 15px;
  height: 15px;
}
.copy-value span:not(:empty) {
  z-index: 3;
  position: absolute;
  bottom: 100%;
  right: 0;
  font-size: 12px;
  white-space: nowrap;
  padding: 4px 7px;
  border-radius: 5px;
  color: var(--rv-surface);
  background: var(--rv-text);
}
</style>
