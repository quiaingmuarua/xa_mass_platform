<script setup lang="ts">
import { points } from "./history";
import { number } from "./usage";
import { coverage, tokenLabels, tokens, type BusinessTotals } from "./business";
defineProps<{ totals: BusinessTotals; precise: boolean }>();
</script>
<template>
  <div class="summary">
    <div class="metrics">
      <div>
        <span>官方标准参考价值</span
        ><strong>{{ points(totals.valuePoints, precise) }}</strong>
        <small
          >精确 {{ points(totals.exactPoints, precise) }} · 估算
          {{ points(totals.estimatedPoints, precise) }}</small
        >
      </div>
      <div>
        <span>消费计价</span
        ><strong>{{ points(totals.consumptionPoints, precise) }}</strong>
        <small
          >零倍率免费 {{ number(totals.free) }} · 仅统计
          {{ number(totals.observationOnly) }}</small
        >
      </div>
      <div>
        <span>实际扣款 · 按完成日</span
        ><strong>{{ points(totals.debitedPoints, precise) }}</strong>
        <small
          >扣款 {{ number(totals.debitCount) }} · 无法计费
          {{ number(totals.unbillable) }}</small
        >
      </div>
      <div>
        <span>标准计价覆盖率</span><strong>{{ coverage(totals) }}</strong>
        <small
          >完整 {{ number(totals.priced) }} · 估算 {{ number(totals.estimated) }} / 成功
          {{ number(totals.completed) }}</small
        >
      </div>
    </div>
    <p
      v-if="totals.priorValueUsd != null || totals.priorFailedUsd != null"
      class="caution"
    >
      切换前标准价值 {{ totals.priorValueUsd ?? "—" }} USD（精确
      {{ totals.priorExactUsd ?? "—" }}，估算
      {{ totals.priorEstimatedUsd ?? "—" }}），未成功
      {{ totals.priorFailedUsd ?? "—" }}
      USD。与新标准积分分列，历史消费和实扣按原数值计入积分。
    </p>
    <div class="tokens">
      <div v-for="(label, key) in tokenLabels" :key="key">
        <span>{{ label }}</span> <b>{{ tokens(totals[key].tokens) }}</b
        ><small>{{ number(totals[key].samples) }} 次有效报告</small>
      </div>
    </div>
    <div class="evidence">
      <span>请求 {{ number(totals.requests) }}</span
      ><span>成功 {{ number(totals.completed) }}</span>
      <span
        >失败 {{ number(totals.failures) }}（含提交前拒绝
        {{ number(totals.refused) }}）</span
      >
      <span>中断 {{ number(totals.interruptions) }}</span>
      <span>缺价 {{ number(totals.unpriced) }}</span
      ><span
        >计价不完整 {{ number(totals.incomplete) }}（缺最终用量
        {{ number(totals.missingFinal) }}）</span
      >
      <span>成功但实例未知 {{ number(totals.unattributed) }}</span>
    </div>
    <p v-if="totals.legacyMeter || totals.legacy || totals.legacyDebit" class="caution">
      历史未验证流式计量 {{ number(totals.legacyMeter) }} 次，原记录标准价值
      {{ totals.legacyValueUsd ?? "—" }} USD。 历史未启用消费计价
      {{ number(totals.legacy) }} 次，未记录扣款 {{ number(totals.legacyDebit) }} 次。
    </p>
    <small v-if="totals.failures || totals.interruptions"
      >失败与中断单列 · 观察到 {{ tokens(totals.failedTokens.tokens) }} Token（{{
        number(totals.failedTokens.samples)
      }}
      次报告） · 标准价值 {{ points(totals.failedPoints, precise) }} · 消费计价
      {{ points(totals.failedConsumptionPoints, precise) }}</small
    >
    <small
      >成功服务按当时厂商直供基础费率计算，含
      {{ number(totals.conditionalCount) }}
      次条件价调用。估算只计已报告项，阶梯和特殊费率可能不同。缺证金额显示为“—”。</small
    >
  </div>
</template>
<style scoped>
.summary {
  display: grid;
  gap: 14px;
  min-width: 0;
  line-height: 1.6;
}
.metrics,
.tokens {
  display: grid;
  gap: 14px;
  grid-template-columns: repeat(auto-fit, minmax(min(200px, 100%), 1fr));
}
.metrics > div,
.tokens > div {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow-wrap: anywhere;
}
.metrics strong {
  font-size: clamp(20px, 2vw, 28px);
  font-weight: 600;
  letter-spacing: -0.5px;
}
.metrics > div:first-child strong {
  color: var(--rv-primary);
}
.metrics span,
.tokens span {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.tokens {
  padding-block: 12px;
  border-block: 1px solid var(--rv-border);
}
.tokens b {
  font-size: 17px;
}
.evidence {
  display: flex;
  gap: 4px 22px;
  flex-wrap: wrap;
  font-size: 13px;
}
.caution {
  margin: 0;
  color: var(--rv-warning, var(--rv-text));
}
@media (max-width: 560px) {
  .metrics,
  .tokens {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
