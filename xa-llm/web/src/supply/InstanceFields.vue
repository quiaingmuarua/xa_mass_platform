<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { usageTypeLabel } from "../shared/observations";
const props = defineProps<{
  candidates: string[];
  channel?: string;
  advanced?: boolean;
  scopeSelected?: boolean;
  awaitingTarget?: boolean;
  modelLabel?: (id: string) => string;
}>();
const models = defineModel<string[]>("models", { required: true });
const count = defineModel<number>("count", { required: true });
const usage = defineModel<string>("usage", { required: true });
const search = ref("");
watch(
  () => props.channel,
  () => {
    search.value = "";
  }
);
const filtered = computed(() => {
  const term = search.value.trim().toLowerCase();
  return term && props.candidates.length > 6
    ? props.candidates.filter((m) =>
        [m, props.modelLabel?.(m)].some((s) => s?.toLowerCase().includes(term))
      )
    : props.candidates;
});
const allSelected = computed(
  () => filtered.value.length && filtered.value.every((m) => models.value.includes(m))
);
function toggleAll() {
  const ids = new Set(filtered.value);
  models.value = allSelected.value
    ? models.value.filter((m) => !ids.has(m))
    : [...new Set([...models.value, ...ids])];
}
</script>
<template>
  <slot />
  <section
    v-if="advanced && !awaitingTarget && !scopeSelected"
    class="available-models"
    aria-label="供给模型"
  >
    <div class="model-head">
      <strong>供给模型</strong>
      <small aria-live="polite"
        >当前渠道可选 {{ candidates.length }} 个 · 本账号已选
        {{ models.length }} 个</small
      >
      <button
        v-if="filtered.length && candidates.length > 1"
        type="button"
        class="llm-text"
        @click="toggleAll"
      >
        {{ allSelected ? "取消全选" : "全选" }}{{ search ? "搜索结果" : "" }}
      </button>
    </div>
    <input
      v-if="candidates.length > 6"
      v-model="search"
      type="search"
      placeholder="按模型或厂商搜索"
      aria-label="搜索供给模型"
    />
    <div v-if="filtered.length" class="model-grid">
      <label
        v-for="m in filtered"
        :key="m"
        class="choice"
        :class="{ chosen: models.includes(m) }"
      >
        <input v-model="models" type="checkbox" :value="m" />
        <span
          ><slot name="model" :model="m">{{ m }}</slot></span
        >
      </label>
    </div>
    <small v-else>{{
      candidates.length ? "未找到匹配的模型，可修改搜索条件。" : "当前配置没有可选模型"
    }}</small>
  </section>
  <div class="budget" :class="{ inline: advanced }">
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
    <div v-if="advanced" class="quick-count" role="group" aria-label="快速设置并发">
      <button
        v-for="n in [1, 2, 4, 8, 16]"
        :key="n"
        type="button"
        :aria-pressed="n === count"
        @click="count = n"
      >
        {{ n }}
      </button>
    </div>
  </div>
  <fieldset v-if="!advanced && !scopeSelected">
    <legend>供给模型 · 共享并发预算</legend>
    <label v-for="m in candidates" :key="m" class="choice"
      ><input v-model="models" type="checkbox" :value="m" />{{ m }}</label
    >
    <small v-if="models.length"
      >已选 {{ models.length }} 个模型，共享 {{ count }} 份并发预算</small
    ><small v-if="!candidates.length">请先为该 Host 创建渠道和模型映射。</small>
  </fieldset>
  <details v-if="!awaitingTarget" :open="!advanced" :class="{ advanced }">
    <summary v-if="advanced">高级设置 · 使用类型、模型映射与技术信息</summary>
    <summary v-else>使用类型</summary>
    <label
      >使用类型<select v-model="usage" aria-label="账号使用类型">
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
    <slot name="identity" />
  </details>
</template>
<style scoped>
.available-models {
  display: grid;
  min-width: 0;
  gap: 10px;
}
.model-head {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}
.model-head button {
  margin-left: auto;
  font-size: 13px;
}
.model-grid {
  display: grid;
  gap: 8px;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 205px), 1fr));
  max-height: 216px;
  overflow: auto;
}
.available-models .choice {
  padding: 9px 12px;
  min-width: 0;
  transition:
    background-color 0.12s,
    border-color 0.12s;
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  cursor: pointer;
}
.available-models .choice:hover,
.available-models .choice:focus-within {
  border-color: var(--rv-primary);
}
.available-models .chosen {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
.available-models span {
  min-width: 0;
  display: grid;
  gap: 2px;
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
.budget.inline {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px 18px;
}
.budget.inline span {
  font-weight: 600;
}
.quick-count {
  display: flex;
  gap: 4px;
}
.quick-count button {
  font: inherit;
  border-radius: 6px;
  min-height: 32px;
  min-width: 36px;
  border: 1px solid transparent;
  background: var(--rv-bg);
  color: var(--rv-text-secondary);
  cursor: pointer;
}
.quick-count button:hover,
.quick-count button[aria-pressed="true"] {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  border-color: var(--rv-primary);
}
@media (max-width: 540px) {
  .budget.inline {
    justify-content: space-between;
  }
  .quick-count {
    flex-basis: 100%;
  }
  .quick-count button {
    flex: 1;
  }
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
