<script setup lang="ts">
import { ref, computed, shallowRef, onBeforeUnmount, watch } from "vue";
import { Refresh, ArrowRight } from "@element-plus/icons-vue";
import { useWorkspaceApi } from "../shared/api";
import {
  points,
  historySchema,
  reportSchema,
  totalTokens,
  type Line,
  type Report
} from "./history";
import CallTable from "./CallTable.vue";
import { number } from "./usage";

const props = defineProps<{ base: string }>();
const { request } = useWorkspaceApi();
const dimensions = { group: "消费组", model: "模型", key: "API Key" };
const group = ref<keyof typeof dimensions>("group"),
  period = ref("7d");
const recent = shallowRef<Line[]>([]),
  report = shallowRef<Report>(),
  balance = ref(""),
  video = ref<{ count: number; debitedPoints: string }>(),
  busy = ref(false),
  failed = ref(false);
const stats = computed(() => report.value?.totals);
const peak = computed(() =>
  Math.max(...(report.value?.trend ?? []).map((v) => Number(v.debitedPoints)), 1e-16)
);
let controller: AbortController | undefined;
async function refresh() {
  controller?.abort();
  const { signal } = (controller = new AbortController());
  const suffix = "?scope=me&period=" + period.value;
  const get = (path: string) => request(props.base, signal, path);
  busy.value = true;
  failed.value = false;
  report.value = undefined;
  try {
    const [stats, rows, credits, videos] = await Promise.all([
      get("/usage/statistics" + suffix + "&view=analysis&groupBy=" + group.value),
      get("/usage/history" + suffix + "&limit=5"),
      get("/credits"),
      get("/usage/videos/summary" + suffix)
    ]);
    if (signal.aborted) return;
    video.value = videos as typeof video.value;
    recent.value = historySchema.parse(rows).rows;
    balance.value = (
      credits as { balance: { availablePoints: string } }
    ).balance.availablePoints;
    report.value = reportSchema.parse(stats);
  } catch {
    if (!signal.aborted) failed.value = true;
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
watch([group, period], refresh, { immediate: true });
onBeforeUnmount(() => controller?.abort());
function detail(id?: string | null) {
  const field = group.value === "group" ? "consumptionGroup" : group.value;
  return {
    path: "/llm/usage",
    query: { view: "history", period: period.value, ...(id ? { [field]: id } : {}) }
  };
}
function label(id?: string | null) {
  const time = new Date(Number(id)).toISOString();
  return period.value === "today" ? time.slice(11, 16) : time.slice(5, 10);
}
</script>
<template>
  <div class="account usage">
    <header>
      <h2>消费总览</h2>
      <select v-model="period" aria-label="消费周期">
        <option value="today">今天</option>
        <option value="7d">近 7 天</option>
        <option value="month">本月</option>
        <option value="30d">近 30 天</option>
      </select>
      <button class="llm-button" aria-label="刷新" @click="refresh"><Refresh /></button>
    </header>
    <p v-if="failed" role="alert">未能核对余额与账单，请刷新。</p>
    <p v-else-if="busy">正在核对模拟账单…</p>
    <template v-else-if="stats && report">
      <section class="summary llm-panel">
        <div>
          <small>可用余额 · 全部消费组</small><b>{{ points(balance, true) }}</b>
        </div>
        <div>
          <small>文本扣款 · {{ stats.debitCount }} 笔</small
          ><b>{{ points(stats.debitedPoints, true) }}</b>
        </div>
        <div>
          <small>成功调用 / 总调用</small
          ><b>{{ number(stats.completed) }} / {{ number(stats.requests) }}</b>
        </div>
        <div>
          <small>文本 Token · 已报告</small><b>{{ number(totalTokens(stats)) }}</b>
        </div>
      </section>
      <router-link
        v-if="video?.count"
        :to="{ path: '/llm/usage', query: { kind: 'video' } }"
        >视频任务 {{ video.count }} 笔 · 已扣款 {{ video.debitedPoints }} 积分
        →</router-link
      >
      <div class="panels">
        <section class="llm-panel trend">
          <header>
            <h3>扣款趋势</h3>
            <small>积分 · {{ report.zone }}</small>
          </header>
          <div class="bars" aria-label="模拟扣款趋势">
            <div
              v-for="v in report.trend"
              :key="String(v.id)"
              :title="label(v.id) + ' · ' + points(v.debitedPoints, true)"
              :aria-label="label(v.id) + ' · ' + points(v.debitedPoints, true)"
              tabindex="0"
            >
              <em
                v-if="Number(v.debitedPoints) > 0"
                :style="{
                  height: Math.max(2, (Number(v.debitedPoints) / peak) * 100) + '%'
                }"
              />
              <span>{{ label(v.id) }} · {{ points(v.debitedPoints, true) }}</span>
            </div>
          </div>
          <div class="ticks">
            <small
              v-for="t in [report.trend[0], report.trend.at(-1)]"
              :key="String(t?.id)"
              >{{ t ? label(t.id) : "" }}</small
            >
          </div>
          <p>
            免费 {{ stats.free }} 次 · 失败 {{ stats.failures }} 次 · 中断
            {{ stats.interruptions }} 次
          </p>
        </section>
        <section class="llm-panel">
          <header>
            <h3>费用分布</h3>
            <select v-model="group" aria-label="按维度分析">
              <option v-for="(name, id) in dimensions" :key="id" :value="id">
                按{{ name }}
              </option>
            </select>
          </header>
          <p v-if="!report.ranking.length">暂无记录。可以从模型广场发起第一次对话。</p>
          <router-link
            v-for="v in report.ranking"
            :key="String(v.id)"
            :to="detail(v.id)"
            class="rank"
          >
            <div>
              <b>{{ v.name || v.id || "未记录" }}</b
              ><small
                >{{ v.requests }} 次调用
                {{ group !== "model" ? "· " + v.id?.slice(0, 8) : "" }}</small
              >
            </div>
            <span>{{ points(v.debitedPoints, true) }}</span
            ><ArrowRight />
          </router-link>
        </section>
      </div>
      <section class="llm-panel">
        <header>
          <h3>最近调用</h3>
          <router-link :to="detail()">查看全部 →</router-link>
        </header>
        <CallTable
          v-if="recent.length"
          :rows="recent"
          :global="false"
          :trace="false"
          :expanded="false"
          :calendar="report"
          @select="
            $router.push({ path: '/llm/usage', query: { callId: $event.callId } })
          "
        />
        <p v-else>当前周期暂无调用。</p>
      </section>
      <small>模拟积分仅用于体验。本页按完成时间统计，免费和仅统计的消费不扣款。</small>
    </template>
  </div>
</template>
<style scoped src="./usage.css"></style>
<style scoped>
.account {
  font-size: 14px;
  font-variant-numeric: tabular-nums;
}
h2,
h3,
p {
  margin: 0;
}
h3 {
  font-size: 16px;
}
header,
.ticks,
.rank {
  display: flex;
  align-items: center;
  gap: 12px;
}
header > h2,
header > h3,
.rank div {
  flex: 1;
}
header select {
  padding: 8px 12px;
  border-radius: 8px;
  color: inherit;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
}
.llm-panel {
  padding: 20px;
  min-width: 0;
}
.llm-panel header {
  margin-bottom: 18px;
}
.summary,
.panels {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 20px;
}
.summary b {
  font-size: clamp(16px, 1.5vw, 24px);
  overflow-wrap: anywhere;
}
.summary > div:first-child b {
  color: var(--rv-primary);
}
small,
p {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
small {
  display: block;
  margin-bottom: 6px;
}
.panels {
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
}
.bars {
  display: flex;
  gap: 6px;
  height: 130px;
  border-bottom: 1px solid var(--rv-border);
  background: repeating-linear-gradient(
    to top,
    transparent,
    transparent 42px,
    var(--rv-border) 43px
  );
}
.bars > div {
  min-width: 0;
  position: relative;
  flex: 1;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}
.bars em {
  width: 100%;
  max-width: 36px;
  border-radius: 6px 6px 0 0;
  background: var(--rv-primary);
}
.bars span {
  display: none;
  white-space: nowrap;
  position: absolute;
  top: 0;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  padding: 8px;
  font-size: 12px;
  z-index: 2;
}
.bars div:is(:hover, :focus) span {
  display: block;
}
.bars > div:nth-child(-n + 5) span {
  left: 0;
}
.bars > div:nth-last-child(-n + 5) span {
  right: 0;
  left: auto;
}
.ticks {
  justify-content: space-between;
  margin: 6px 0 12px;
}
.rank {
  padding: 10px 0;
  border-top: 1px solid var(--rv-border);
  color: inherit;
  overflow-wrap: anywhere;
}
.rank:hover {
  color: var(--rv-primary);
}
.rank small {
  margin: 4px 0 0;
}
.rank svg,
header svg {
  width: 15px;
}
a {
  text-decoration: none;
  color: var(--rv-primary);
}
@media (max-width: 950px) {
  .panels {
    grid-template-columns: minmax(0, 1fr);
  }
  .summary {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
