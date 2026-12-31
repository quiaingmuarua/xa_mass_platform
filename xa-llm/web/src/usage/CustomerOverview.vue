<script setup lang="ts">
import ServiceBreakdown from "../shared/ServiceBreakdown.vue";
import { computed, ref } from "vue";
import { ArrowRight } from "@element-plus/icons-vue";
import { points } from "../shared/pricing";
import { number, percent } from "./usage";
import { series, type Overview, type CustomerPoint } from "./customers";

const props = defineProps<{ report: Overview; user?: string }>();
const emit = defineEmits<{
  drill: [key: "model" | "user", id: string];
  open: [tab: "list" | "history"];
}>();
const metric = ref<keyof typeof series>("consumptionPoints");
const totals = computed(() => props.report.totals);
const coverage = computed(() =>
  totals.value.completed ? totals.value.valued / totals.value.completed : undefined
);
const bins = computed(() => {
  const hourly =
    props.report.freshness.status === "exact" &&
    props.report.to - props.report.from <= 25 * 3600000;
  const fmt = new Intl.DateTimeFormat("zh-CN", {
    timeZone: props.report.zone,
    ...(hourly
      ? { hour: "2-digit", minute: "2-digit", hourCycle: "h23" as const }
      : { month: "numeric", day: "numeric" })
  });
  const trend = props.report.trend;
  const peak = Math.max(0, ...trend.map((p) => Number(p[metric.value] ?? 0)));
  return trend.map((p) => {
    const value = p[metric.value];
    const label = fmt.format(Number(p.id));
    const info =
      metric.value === "consumptionPoints" || metric.value === "debitedPoints"
        ? points(p[metric.value], true)
        : number(Number(value));
    return {
      label,
      value:
        value == null
          ? p.requests || p.services?.videoTasks
            ? "未知"
            : "无调用"
          : info,
      height: peak > 0 ? (Number(value ?? 0) / peak) * 100 : 0
    };
  });
});
const selected = ref<number>();
const current = computed(() => bins.value[selected.value ?? -1]);
const groups = computed(() => [
  ...(!props.user
    ? [{ field: "user" as const, title: "客户排行", items: props.report.users }]
    : []),
  ...(props.report.freshness.status === "exact"
    ? [{ field: "model" as const, title: "模型排行", items: props.report.models }]
    : [])
]);
function label(point: CustomerPoint) {
  return point.name || point.id || "未确认模型";
}
const parts = {
  input: "普通输入",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入",
  output: "模型输出"
};
</script>
<template>
  <section class="llm-panel overview-figures">
    <div>
      <span>消费计价合计 · 积分</span
      ><strong :title="points(totals.consumptionPoints, true)">{{
        points(totals.consumptionPoints)
      }}</strong>
      <small>实扣合计 {{ points(totals.debitedPoints, true) }} 积分</small>
      <ServiceBreakdown :value="totals.services" />
      <small
        >对话计价覆盖率 {{ percent(coverage)
        }}<template v-if="totals.free">
          · 免费 {{ number(totals.free) }} 次</template
        ></small
      >
    </div>
    <div>
      <span>对话 Token</span><strong>{{ number(totals.tokens) }}</strong
      ><small>成功对话已报告用量</small
      ><small v-if="totals.services?.videoTasks"
        >视频生成 {{ number(totals.services.videoTokens) }} Token</small
      >
    </div>
    <div>
      <span>成功对话</span><strong>{{ number(totals.completed) }}</strong
      ><small>共 {{ number(totals.requests) }} 次请求</small>
    </div>
    <div v-if="!user">
      <span>活跃客户</span
      ><strong
        >{{ number(report.activeCustomers) }}
        <em>/ {{ number(report.customers) }}</em></strong
      >
      <button class="llm-text" @click="emit('open', 'list')">
        查看客户列表 <ArrowRight />
      </button>
    </div>
    <div v-else>
      <span>成功率</span
      ><strong>{{
        percent(totals.requests ? totals.completed / totals.requests : undefined)
      }}</strong>
      <button class="llm-text" @click="emit('open', 'history')">
        查看消费明细 <ArrowRight />
      </button>
    </div>
  </section>
  <p v-if="totals.valued < totals.completed" role="status" class="llm-warning">
    {{ number(totals.completed - totals.valued) }} 次成功调用未计入金额。
    <span v-if="totals.unpriced">未计价 {{ totals.unpriced }} 次</span>
    <span v-if="totals.incomplete">计价不完整 {{ totals.incomplete }} 次</span>
    <span v-if="totals.legacy">历史未计价 {{ totals.legacy }} 次</span>
  </p>
  <div class="customer-timeline">
    <section class="llm-panel trend-card">
      <header>
        <h2>消费趋势</h2>
        <div class="metric-switch">
          <button
            v-for="(title, id) in series"
            :key="id"
            :aria-pressed="id === metric"
            @click="metric = id"
          >
            {{ title }}
          </button>
        </div>
      </header>
      <div
        v-if="(totals.requests || totals.services?.videoTasks) && bins.length"
        class="chart"
      >
        <div class="chart-value" aria-live="polite">
          <template v-if="current">{{ current.label }} · {{ current.value }}</template>
          <template v-else>{{ series[metric] }} · {{ report.zone }}</template>
        </div>
        <div
          class="bars"
          @mouseleave="selected = undefined"
          @focusout="selected = undefined"
        >
          <button
            v-for="(b, i) in bins"
            :key="i"
            type="button"
            :aria-label="b.label + ' ' + b.value"
            :title="b.label + ' · ' + b.value"
            @mouseenter="selected = i"
            @focus="selected = i"
            @click="selected = i"
          >
            <span :style="{ height: b.height + '%' }"></span>
          </button>
        </div>
        <div class="axis">
          <span>{{ bins[0].label }}</span
          ><span>{{ bins[Math.floor(bins.length / 2)].label }}</span
          ><span>{{ bins[bins.length - 1].label }}</span>
        </div>
      </div>
      <p v-else class="llm-empty">
        {{ report.customers ? "当前范围内没有调用记录" : "当前没有匹配的客户" }}
      </p>
    </section>
    <section class="llm-panel composition">
      <header><h2>成功调用 Token 构成</h2></header>
      <div v-for="(title, key) in parts" :key="key">
        <span>{{ title }}</span
        ><b>{{ number(totals[key]) }}</b>
        <div class="segment">
          <i
            :style="{
              width: totals.tokens
                ? ((totals[key] ?? 0) * 100) / totals.tokens + '%'
                : '0'
            }"
          ></i>
        </div>
      </div>
    </section>
  </div>
  <div v-if="groups.length" class="rankings">
    <section v-for="g in groups" :key="g.field" class="llm-panel">
      <header>
        <h2>{{ g.title }}</h2>
        <button
          v-if="g.field === 'user'"
          class="llm-text"
          @click="emit('open', 'list')"
        >
          全部客户 <ArrowRight />
        </button>
        <small v-else>按消费计价合计降序</small>
      </header>
      <div v-if="g.items.length" class="scroll">
        <table>
          <thead>
            <tr>
              <th>{{ g.field === "user" ? "客户" : "实际模型" }}</th>
              <th>成功对话</th>
              <th>对话 Token</th>
              <th>消费计价合计 · 积分</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in g.items" :key="p.id ?? ''">
              <td>
                <button
                  v-if="p.id"
                  class="llm-text"
                  @click="emit('drill', g.field, p.id)"
                >
                  {{ label(p) }}</button
                ><span v-else>{{ label(p) }}</span>
                <small v-if="p.name && p.name !== p.id">{{ p.id }}</small>
              </td>
              <td>{{ number(p.completed) }}</td>
              <td>{{ number(p.tokens) }}</td>
              <td :title="points(p.consumptionPoints, true)">
                {{ points(p.consumptionPoints) }}
                <small>实扣 {{ points(p.debitedPoints, true) }}</small>
                <ServiceBreakdown :value="p.services" />
              </td>
            </tr>
          </tbody>
        </table>
        <p v-if="g.items.length === 100" class="llm-empty">排行榜最多展示 100 项</p>
      </div>
      <p v-else class="llm-empty">该范围内暂无排行</p>
    </section>
  </div>
  <div class="llm-panel breakdown">
    <span
      >简化估值 {{ totals.estimated }} 次 ·
      {{ points(totals.estimatedPoints, true) }}</span
    >
    <span
      >失败及中断 {{ number(totals.requests - totals.completed) }} 次
      <template v-if="totals.requests > totals.completed">
        · 已报告 {{ number(totals.failedTokens) }} Token（{{
          number(totals.failedSamples)
        }}
        次） · 已观察消费 {{ points(totals.failedPoints, true) }}
      </template></span
    >
    <button v-if="!user" class="llm-text" @click="emit('open', 'history')">
      查看消费明细 <ArrowRight />
    </button>
  </div>
</template>
<style scoped>
.overview-figures {
  display: grid;
  grid-template-columns: 1.25fr 1fr 1fr 1fr;
  gap: 12px;
  padding: 20px;
}
.overview-figures > div {
  min-width: 0;
  display: grid;
  gap: 8px;
  align-content: start;
}
.overview-figures > div + div {
  border-left: 1px solid var(--rv-border);
  padding-left: 20px;
}
.overview-figures span,
small,
.composition span,
.breakdown span {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.overview-figures strong {
  font-size: clamp(20px, 2.2vw, 31px);
  line-height: 1.3;
  overflow-wrap: anywhere;
  letter-spacing: -0.035em;
}
.overview-figures em {
  font-style: normal;
  font-size: 16px;
  color: var(--rv-text-secondary);
  font-weight: 500;
}
.overview-figures > div:first-child strong {
  color: var(--rv-primary);
}
.overview-figures .llm-text,
.breakdown .llm-text,
header .llm-text {
  display: flex;
  align-items: center;
  gap: 4px;
  width: max-content;
  font-size: 13px;
}
.llm-text svg {
  width: 13px;
}
.customer-timeline,
.rankings {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(245px, 1fr);
  gap: 16px;
}
.rankings {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 400px), 1fr));
}
.rankings section {
  min-width: 0;
}
.rankings small {
  display: block;
}
header,
.breakdown,
.axis,
.metric-switch {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
header {
  padding: 17px 20px;
  justify-content: space-between;
}
.metric-switch {
  background: var(--rv-bg);
  padding: 3px;
  border-radius: 7px;
  gap: 2px;
}
.metric-switch button {
  background: none;
  border: 0;
  border-radius: 6px;
  cursor: pointer;
  color: var(--rv-text-secondary);
  padding: 5px 9px;
  font-size: 12px;
}
.metric-switch button[aria-pressed="true"] {
  background: var(--rv-surface);
  color: var(--rv-primary);
  font-weight: 600;
}
.chart {
  padding: 0 20px 18px;
}
.chart-value,
.axis {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.bars {
  height: 138px;
  display: flex;
  align-items: stretch;
  gap: 2px;
  margin: 10px 0 8px;
  border-bottom: 1px solid var(--rv-border);
  background: repeating-linear-gradient(
    0deg,
    transparent 0 33px,
    var(--rv-border) 33.5px 34px
  );
}
.bars button {
  display: flex;
  align-items: flex-end;
  justify-content: center;
  min-width: 0;
  border: 0;
  background: none;
  flex: 1;
  cursor: pointer;
  padding: 0;
}
.bars button:hover,
.bars button:focus {
  background: var(--rv-primary-soft);
}
.bars span {
  background: var(--rv-primary);
  max-width: 36px;
  width: 80%;
  border-radius: 4px 4px 0 0;
  opacity: 0.82;
}
.bars button:hover span {
  opacity: 1;
}
.axis {
  justify-content: space-between;
}
.composition > div {
  display: grid;
  grid-template-columns: 1fr auto;
  margin: 0 20px 17px;
  gap: 6px;
}
.composition b {
  font-size: 14px;
}
.segment {
  grid-column: 1/-1;
  background: var(--rv-bg);
  border-radius: 5px;
  height: 5px;
  overflow: hidden;
}
.segment i {
  display: block;
  height: 100%;
  background: var(--rv-primary);
  border-radius: 5px;
}
.composition > div:nth-child(3) i {
  background: #12aa94;
}
.composition > div:nth-child(4) i {
  background: #bc8b34;
}
.composition > div:nth-child(5) i {
  background: #9874db;
}
.scroll {
  overflow: auto;
  max-height: 370px;
}
.breakdown {
  justify-content: space-between;
  padding: 14px 20px;
}
@media (max-width: 1060px) {
  .overview-figures {
    grid-template-columns: 1fr 1fr;
    row-gap: 18px;
  }
  .overview-figures > div:nth-child(3) {
    padding-left: 0;
    border: none;
  }
  .customer-timeline {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 530px) {
  .overview-figures {
    padding: 14px;
  }
  .overview-figures > div + div {
    padding-left: 0;
    border: none;
  }
  .overview-figures small {
    font-size: 11px;
  }
  .bars {
    gap: 0;
  }
}
</style>
