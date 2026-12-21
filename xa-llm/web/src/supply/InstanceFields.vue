<script setup lang="ts">
import { usageTypeLabel } from "../shared/observations";
defineProps<{ candidates: string[]; advanced?: boolean; awaitingTarget?: boolean }>();
const models = defineModel<string[]>("models", { required: true });
const count = defineModel<number>("count", { required: true });
const usage = defineModel<string>("usage", { required: true });
</script>
<template>
  <slot />
  <fieldset v-if="advanced" class="available-models">
    <legend>
      供给模型
      <small v-if="!awaitingTarget"
        >可选 {{ candidates.length }} 个 · 本账号已选 {{ models.length }} 个</small
      >
    </legend>
    <label
      v-for="m in candidates"
      :key="m"
      class="choice"
      :class="{ chosen: models.includes(m) }"
    >
      <input v-model="models" type="checkbox" :value="m" />
      <span
        ><slot name="model" :model="m">{{ m }}</slot></span
      >
    </label>
    <div v-if="!candidates.length" class="empty-models">
      {{ awaitingTarget ? "选择 API 渠道后显示可供给的模型" : "当前配置没有可选模型" }}
    </div>
    <small v-else-if="!models.length">请至少选择一个模型</small>
  </fieldset>
  <div class="budget">
    <span>并发容量</span>
    <div class="count">
      <button
        class="llm-button"
        type="button"
        aria-label="减少并发"
        :disabled="count <= 1"
        @click="count--"
      >
        −
      </button>
      <input
        v-model.number="count"
        type="number"
        aria-label="并发容量"
        min="1"
        max="15000"
        required
      />
      <button
        class="llm-button"
        type="button"
        aria-label="增加并发"
        :disabled="count >= 15000"
        @click="count++"
      >
        +
      </button>
    </div>
    <small v-if="advanced">所选模型共享这份并发容量。</small>
  </div>
  <fieldset v-if="!advanced">
    <legend>供给模型 · 共享并发预算</legend>
    <label v-for="m in candidates" :key="m" class="choice"
      ><input v-model="models" type="checkbox" :value="m" />{{ m }}</label
    >
    <small v-if="models.length"
      >已选 {{ models.length }} 个模型，共享 {{ count }} 份并发预算</small
    ><small v-if="!candidates.length">请先为该 Host 创建渠道和模型映射。</small>
  </fieldset>
  <details v-if="!awaitingTarget" :open="!advanced" :class="{ advanced }">
    <summary v-if="advanced">高级设置 · 使用类型、模型映射与技术身份</summary>
    <summary v-else>使用类型</summary>
    <slot name="identity" />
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
  </details>
</template>
<style scoped>
.empty-models {
  border: 1px dashed var(--rv-border);
  border-radius: 8px;
  background: var(--rv-bg);
  color: var(--rv-text-secondary);
  padding: 22px 12px;
  text-align: center;
  font-size: 13px;
  line-height: 1.6;
}
.available-models {
  min-width: 0;
  display: grid;
  gap: 6px;
  padding: 0;
  border: none;
}
.available-models legend {
  width: 100%;
  padding: 0 0 9px;
  font-weight: 550;
}
.available-models legend small {
  float: right;
  font-weight: 400;
}
.available-models .choice {
  padding: 10px 12px;
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  cursor: pointer;
}
.available-models .chosen {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
.available-models span {
  min-width: 0;
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 5px 12px;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}
small {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.budget {
  display: grid;
  gap: 8px;
  font-weight: 500;
}
.budget small {
  font-weight: 400;
}
.advanced :deep(code) {
  display: block;
  font-size: 12px;
  margin: 6px 0;
}
.count {
  max-width: 200px;
  display: flex;
  gap: 8px;
  align-items: flex-end;
}
.xa-detail .editor .budget .count input {
  width: 86px;
  text-align: center;
  appearance: textfield;
}
.count input::-webkit-inner-spin-button {
  appearance: none;
}
.count button {
  height: 40px;
  font-size: 18px;
}
details:not(.advanced) {
  display: contents;
}
details:not(.advanced) summary {
  display: none;
}
.advanced {
  margin-block: 4px;
}
.advanced summary {
  cursor: pointer;
  color: var(--rv-primary);
  font-weight: 500;
}
.advanced label {
  margin-top: 12px;
}
</style>
