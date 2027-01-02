<script setup lang="ts">
import { consumptionGroupsKey } from "./context";
import { computed, inject } from "vue";
import {
  captions,
  componentAmount,
  consumptionRate,
  multiplierLabel,
  trim,
  points,
  type Category,
  type Rates
} from "./pricing";

const props = defineProps<{
  rates?: Rates | null;
  multiplier?: string | null;
  tokens?: Record<Category, number | null>;
  revision?: number;
  historical?: boolean;
}>();
const fixed = inject(consumptionGroupsKey, false);
const rows = computed(() =>
  (Object.keys(captions) as Category[]).map((id) => {
    const standard = props.rates?.[id];
    const rate = consumptionRate(standard, props.multiplier);
    const tokens = props.tokens?.[id];
    return {
      id,
      standard,
      rate,
      tokens,
      amount: props.multiplier == null ? undefined : componentAmount(rate, tokens)
    };
  })
);
const date = computed(() =>
  String(props.revision ?? "").replace(/^(\d{4})(\d\d)(\d\d)$/, "$1-$2-$3")
);
</script>

<template>
  <div class="price-table">
    <div class="price-caption">
      <strong v-if="multiplier != null">{{ multiplierLabel(multiplier) }}</strong>
      <span>积分 / 百万 Token</span>
      <span v-if="revision && revision >= 20000101">参考快照 {{ date }}</span>
      <span v-else-if="revision">价格修订 {{ revision }}</span>
    </div>
    <div class="price-scroll">
      <table>
        <thead>
          <tr>
            <th scope="col">类型</th>
            <th v-if="tokens" scope="col">Token</th>
            <th scope="col">{{ fixed ? "渠道基价" : "标准单价（按价卡原值）" }}</th>
            <th scope="col">{{ historical ? "消费单价" : "适用单价" }}</th>
            <th v-if="tokens" scope="col">消费金额</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.id">
            <th scope="row">{{ captions[row.id] }}</th>
            <td v-if="tokens">{{ row.tokens?.toLocaleString() ?? "—" }}</td>
            <td>
              {{ points(row.standard == null ? null : trim(row.standard), true) }}
            </td>
            <td>{{ points(row.rate, true) }}</td>
            <td v-if="tokens">{{ points(row.amount, true) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <small v-if="!historical"
      >新请求按准入时的价格计算。{{ !rates ? "此模型暂无标准参考价。" : "" }}</small
    >
  </div>
</template>
<style scoped>
.price-table {
  min-width: 0;
  color: var(--rv-text);
  font-size: 13px;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
}
.price-caption {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-bottom: 6px;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.price-caption strong,
tbody td:last-child {
  color: var(--rv-primary);
  font-weight: 600;
}
.price-scroll {
  overflow-x: auto;
}
.price-table table {
  width: 100%;
  border-collapse: collapse;
  white-space: nowrap;
  font-size: inherit;
}
.price-table th,
.price-table td {
  padding: 6px 8px;
  text-align: right;
  border-bottom: 1px solid var(--rv-border);
}
.price-table th {
  color: var(--rv-text-secondary);
  font-weight: 500;
}
.price-table th:first-child {
  text-align: left;
  padding-left: 0;
}
.price-table small {
  display: block;
  color: var(--rv-text-secondary);
  margin-top: 8px;
  font-size: 12px;
}
</style>
