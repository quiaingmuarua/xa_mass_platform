<script setup lang="ts">
import { inject } from "vue";
import { demoKey } from "../preview/key";
const demo = inject(demoKey, null);
</script>
<template>
  <div class="protocol" role="group" aria-label="API 协议">
    <strong>API 协议</strong>
    <div class="options">
      <span>Anthropic Messages</span>
      <button
        v-for="label in demo?.protocolPlaceholders"
        :key="label"
        type="button"
        disabled
      >
        {{ label }} <small>暂未支持</small>
      </button>
    </div>
  </div>
</template>
<style scoped>
.protocol {
  display: grid;
  gap: 8px;
  min-width: 0;
}
.options {
  display: flex;
  align-items: stretch;
  gap: 7px;
  flex-wrap: wrap;
}
.options > * {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 2px 8px;
  flex: 1 0 auto;
  font-size: 13px;
  line-height: 1.45;
  padding: 8px 10px;
  border-radius: 8px;
}
.options span {
  font-weight: 550;
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  border: 1px solid var(--rv-primary);
}
.options span::before {
  content: "✓";
}
.options button {
  font-family: inherit;
  color: var(--rv-text-secondary);
  background: var(--rv-bg);
  border: 1px dashed var(--rv-border);
  cursor: not-allowed;
}
.options small {
  font-size: 11px;
}
@media (max-width: 610px) {
  .options span {
    flex-basis: 100%;
  }
  .options button {
    flex: 1;
    padding-inline: 4px;
  }
}
</style>
