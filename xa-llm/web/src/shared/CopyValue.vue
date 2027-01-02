<script setup lang="ts">
import { ref, onBeforeUnmount } from "vue";
import { CopyDocument, Check } from "@element-plus/icons-vue";

const props = defineProps<{
  value: string | (() => string);
  label: string;
  caption?: boolean;
}>();
const status = ref("");
let timer: ReturnType<typeof setTimeout> | undefined;
async function copy() {
  try {
    await navigator.clipboard.writeText(
      typeof props.value === "function" ? props.value() : props.value
    );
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
    :class="{ caption }"
    @click="copy"
  >
    <Check v-if="status === '已复制'" /><CopyDocument v-else />
    <span v-if="caption" aria-live="polite">{{ status || "复制" + label }}</span
    ><span v-else aria-live="polite">{{ status }}</span>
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
.copy-value.caption {
  display: inline-flex;
  gap: 5px;
  justify-content: center;
  padding: 5px 9px;
  opacity: 1;
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  font-size: 12px;
  font-weight: 500;
}
.copy-value.caption:hover {
  background: var(--rv-primary);
  color: var(--rv-surface);
}
.copy-value:not(.caption) span:not(:empty) {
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
