<script setup lang="ts">
import { siteTime } from "@/report-calendar";
import type { Line } from "./history";
import { points, debitLabels, consumptionLabels, pricingLabels } from "./history";
import { number, duration, stamp, deliveredChannel, results, percent } from "./usage";
import { outputSpeed, speedLabel } from "./metrics";
import { cacheInput } from "../shared/tokens";
defineProps<{
  calendar?: { zone: string; fixedSeconds?: number | null };
  rows: Line[];
  global: boolean;
  trace: boolean;
  expanded: boolean;
}>();
defineEmits<{ select: [row: Line] }>();
</script>
<template>
  <div class="call-list">
    <table
      class="calls"
      :aria-label="trace ? '调用追踪明细' : '使用明细'"
      :class="{ 'route-table': trace }"
    >
      <thead>
        <tr>
          <th>完成时间</th>
          <th>模型 / 渠道</th>
          <th>结果</th>
          <th>{{ trace ? "Host / 实例" : "个人 Key" }}{{ global ? " · 用户" : "" }}</th>
          <th>总耗时</th>
          <th>实际消费</th>
        </tr>
      </thead>
      <tbody>
        <tr
          v-for="s in rows"
          :key="s.callId"
          tabindex="0"
          @click="$emit('select', s)"
          @keydown.enter="$emit('select', s)"
          @keydown.space.prevent="$emit('select', s)"
        >
          <td data-label="完成时间">
            {{
              calendar
                ? siteTime(s.call.finishedAt, calendar.zone, calendar.fixedSeconds)
                : stamp(s.call.finishedAt, true)
            }}<small v-if="trace">{{ s.call.messageId || s.callId }}</small>
          </td>
          <td data-label="模型 / 渠道">
            <b>{{ s.call.model ?? "—" }}</b>
            <small>{{ deliveredChannel(s.call) || "—" }}</small>
          </td>
          <td data-label="结果">
            <span :class="['result', s.call.outcome]">{{
              results[s.call.outcome]
            }}</span>
          </td>
          <td :data-label="trace ? 'Host / 实例' : '个人 Key'">
            {{ trace ? (s.call.provider ?? "—") : (s.call.consumptionKeyName ?? "—") }}
            <small v-if="s.groupName && !trace">{{ s.groupName }}</small>
            <small v-if="global">{{ s.call.userId }}</small>
          </td>
          <td data-label="总耗时">
            {{ duration(s.call.durationMs) }}
            <small v-if="expanded"
              >首字
              {{ duration(s.call.outcome === "completed" ? s.call.firstTextMs : null) }}
              · {{ speedLabel(outputSpeed(s.call)) }}</small
            >
          </td>
          <td data-label="实际消费">
            <b>{{ points(s.consumptionPoints, true) }}</b>
            <small>{{ consumptionLabels[s.consumptionPricing] }}</small>
            <small
              v-if="
                s.debitStatus &&
                s.debitStatus !== 'legacy' &&
                !(s.debitStatus === 'free' && s.consumptionPricing === 'free')
              "
              >{{ debitLabels[s.debitStatus] }}
              {{
                s.debitStatus === "charged" ? points(s.debitedPoints, true) : ""
              }}</small
            >
            <small v-if="expanded"
              >标准
              {{
                s.valuePoints == null && s.originalValue != null
                  ? s.originalValue + " USD（历史）"
                  : points(s.valuePoints, true)
              }}
              · {{ pricingLabels[s.pricing] }}</small
            >
          </td>
          <td v-if="expanded" class="tokens" data-label="Token">
            输入 / 输出 {{ number(s.call.tokens.input) }} /
            {{ number(s.call.tokens.output) }} · 缓存读 / 写
            {{ number(s.call.tokens.cacheRead) }} /
            {{ number(s.call.tokens.cacheCreation) }} · 命中率
            {{ percent(cacheInput(s.call)?.ratio) }}
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
<style scoped>
.call-list {
  container-type: inline-size;
}
.calls,
.calls tbody {
  display: block;
}
.calls {
  font-size: 13px;
  line-height: 1.55;
  margin-top: 12px;
}
.calls thead {
  display: block;
}
.calls tr {
  display: grid;
  grid-template-columns: 1.05fr 1.45fr 0.72fr 1.12fr 0.78fr 1.24fr;
  align-items: center;
  gap: 6px 12px;
  padding: 12px 4px;
  border-bottom: 1px solid var(--rv-border);
}
.calls tbody tr {
  cursor: pointer;
}
.calls tbody tr:hover,
.calls tbody tr:focus-visible {
  background: var(--rv-primary-soft);
}
.calls :is(th, td) {
  min-width: 0;
  overflow-wrap: anywhere;
  text-align: left;
}
.calls th {
  font-weight: 500;
  color: var(--rv-text-secondary);
}
.calls small {
  display: block;
  font-size: 12px;
}
.calls .result {
  font-size: 12px;
  display: inline-block;
  background: var(--rv-warning-soft);
  color: color-mix(in srgb, var(--rv-warning) 60%, var(--rv-text));
  border-radius: 6px;
  padding: 3px 8px;
}
.calls .completed {
  color: color-mix(in srgb, var(--rv-success) 66%, var(--rv-text));
  background: var(--rv-success-soft);
}
.tokens {
  grid-column: 1/-1;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
@container (max-width:630px) {
  .calls thead {
    position: absolute;
    clip-path: inset(50%);
    height: 1px;
    width: 1px;
    overflow: hidden;
  }
  .calls tr {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    align-items: start;
    row-gap: 12px;
  }
  td::before {
    display: block;
    content: attr(data-label);
    font-size: 12px;
    color: var(--rv-text-secondary);
    margin-bottom: 3px;
  }
  td:nth-child(2) {
    grid-area: 1/1;
  }
  td:nth-child(3) {
    grid-area: 1/2;
  }
}
</style>
