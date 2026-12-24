<script setup lang="ts">
import { captions, draft, official, type Draft } from "./pricing";
import type { PriceOffer } from "../reference/catalog";
const props = defineProps<{ offers: PriceOffer[]; date?: string }>();
const value = defineModel<Draft>({ required: true });
</script>
<template>
  <div class="model-rate-fields">
    <div class="rate-grid">
      <label v-for="(title, k) of captions" :key="k">
        <span>{{ title }} {{ k === "input" || k === "output" ? "*" : "" }}</span>
        <input
          v-model.trim="value[k]"
          :aria-label="title + '单价'"
          maxlength="19"
          inputmode="decimal"
          :placeholder="k === 'input' || k === 'output' ? '必填' : '可选'"
        />
        <button
          type="button"
          v-if="k === 'cacheRead' || k === 'cacheWrite'"
          class="llm-text"
          @click="value[k] = value.input"
        >
          与普通输入相同
        </button>
      </label>
    </div>
    <small>USD / 1M Tokens · 最多 6 位小数，空白价格与零价分别记录。</small>
    <div v-if="offers.length" class="sources">
      <small>models.dev · {{ date }} · 请核对官方基础文本报价</small>
      <div v-for="offer in props.offers" :key="offer.upstream">
        <button class="llm-text" type="button" @click="value = draft(offer.rates)">
          从参考字典预填 · {{ offer.provider }} / {{ offer.upstream }}
        </button>
        <a
          v-if="official[offer.provider]"
          :href="official[offer.provider]"
          target="_blank"
          rel="noopener noreferrer"
          >官方公开价格 ↗</a
        >
      </div>
      <small v-if="offers.some((o) => o.conditional)"
        >可能存在分时、阶梯或缓存时长差异。平台使用一组固定单价。</small
      >
    </div>
    <small v-else>没有明确匹配的官方参考价，可手工填写。</small>
  </div>
</template>
<style scoped>
.model-rate-fields,
.rate-grid,
.rate-grid label,
.sources {
  display: grid;
  gap: 10px;
}
.rate-grid {
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 12px 0;
}
.rate-grid label {
  gap: 5px;
  align-content: start;
}
.rate-grid input {
  width: 100%;
  min-width: 0;
  border: 1px solid var(--rv-border);
  border-radius: 7px;
  padding: 9px;
  background: transparent;
  color: inherit;
  font: inherit;
}
.model-rate-fields small {
  color: var(--rv-text-secondary);
  line-height: 1.55;
}
.model-rate-fields .llm-text {
  justify-self: start;
  font-size: 13px;
  white-space: normal;
  text-align: left;
}
.sources {
  border-top: 1px solid var(--rv-border);
  padding-top: 12px;
  overflow-wrap: anywhere;
}
.sources a {
  display: inline-block;
  margin-left: 10px;
  color: var(--rv-primary);
}
</style>
