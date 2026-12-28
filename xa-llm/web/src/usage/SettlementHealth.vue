<script setup lang="ts">
import { computed } from "vue";
import { useJourney } from "../shared/journey";
import type { Health } from "./history";
import { stamp } from "./usage";
import { meteringAdvice, meteringReasons, settlementReasons } from "./diagnostics";

const props = defineProps<{ health: Health; traceable: boolean }>();
const journey = useJourney();
const limits = computed(() => props.health.settlement);
const meter = computed(() => props.health.metering);
const asOf = stamp(Date.now(), true);
const storage = { ready: "正常", delayed: "延迟", error: "异常" };
function revision(id: number) {
  const d = String(id);
  return /^\d{8}$/.test(d)
    ? d.slice(0, 4) + "-" + d.slice(4, 6) + "-" + d.slice(6)
    : "未标注";
}
</script>
<template>
  <details
    class="llm-panel health"
    :open="!!meter?.paused || limits?.status === 'paused'"
  >
    <summary>
      存储与消费结算
      <span
        >写入{{ storage[health.status] }} · 待写 {{ health.pending }} · 已知丢失
        {{ health.dropped }}</span
      >
      <strong v-if="limits?.status === 'paused'">全局付费准入暂停</strong>
      <strong v-if="meter?.paused">{{ meter.paused }} 项计量暂停</strong>
      <span v-else-if="meter?.total">{{ meter.total }} 项近期计量异常</span>
    </summary>
    <p class="llm-muted">核对于 {{ asOf }}，刷新页面数据可查看当前状态。</p>
    <template v-if="limits">
      <dl>
        <div>
          <dt>全局付费准入</dt>
          <dd>{{ limits.status === "ready" ? "正常" : "暂停" }}</dd>
        </div>
        <div>
          <dt>收费在途</dt>
          <dd>{{ limits.inFlight }}</dd>
        </div>
        <div>
          <dt>待确认结算</dt>
          <dd>{{ limits.waiting }}</dd>
        </div>
        <div>
          <dt>未确认总量 / 上限</dt>
          <dd>{{ limits.inFlight + limits.waiting }} / {{ limits.maxOutstanding }}</dd>
        </div>
        <div>
          <dt>最老待确认 / 上限</dt>
          <dd>{{ limits.oldestMs ?? 0 }} / {{ limits.maxWaitMs }} ms</dd>
        </div>
      </dl>
      <p v-if="limits.reason" class="llm-warning">
        {{ settlementReasons[limits.reason] ?? "请核对消费结算状态。" }}
      </p>
    </template>
    <section v-if="meter?.total" class="routes">
      <h3>计量保护 · 近 10 分钟</h3>
      <p class="llm-muted">
        暂停仅影响相同模型、渠道及输出方式的新付费调用。恢复准入后仍需核对计量结果。
      </p>
      <article
        v-for="row in meter.routes"
        :key="JSON.stringify([row.model, row.channel, row.streaming])"
      >
        <div>
          <b
            >{{ row.model }} · {{ row.channel }} ·
            {{ row.streaming ? "流式 SSE" : "非流式 JSON" }}</b
          >
          <p>
            <strong v-if="row.status === 'paused'"
              >暂停 · 核对时剩余 {{ Math.ceil(row.remainingMs / 1000) }} 秒</strong
            >
            <span v-else>{{
              row.status === "resumed" ? "已恢复准入" : "当前允许准入"
            }}</span>
            · 连续 {{ row.consecutive }} 次 · 最近异常距核对时间
            {{ Math.floor(row.ageMs / 1000) }} 秒
          </p>
          <p v-for="(n, code) in row.reasons" :key="code">
            {{ meteringReasons[code] ?? "未确认的计量异常" }} × {{ n }} ·
            {{ meteringAdvice(code) }}
          </p>
          <small
            >最近涉及实例
            {{ row.host && row.instance ? row.host + " / " + row.instance : "未取得" }}
            · 计价版本 {{ revision(row.priceRevision) }}</small
          >
        </div>
        <button
          v-if="traceable"
          type="button"
          class="llm-text"
          @click="
            journey.traceFor({
              model: row.model,
              requestedChannel: row.channel,
              streaming: String(row.streaming)
            })
          "
        >
          查看相关调用
        </button>
      </article>
      <p v-if="meter.truncated">
        当前保留 {{ meter.total }} 项，展示最近
        {{ meter.routes.length }} 项。更早记录可通过调用追踪查询。
      </p>
    </section>
    <p>
      最早记录 {{ stamp(health.oldestAt ?? undefined, true) }} · 最近写入
      {{ stamp(health.lastWrite ?? undefined, true) }} · 调用明细及索引
      {{ health.bytes == null ? "—" : (health.bytes / 1048576).toFixed(2) + " MiB" }}
    </p>
    <p>
      用户日累计 ·
      {{
        { ready: "正常", delayed: "更新中", building: "准备中", error: "暂不可用" }[
          health.rollup.status
        ]
      }}
      · 最近更新 {{ stamp(health.rollup.updatedAt ?? undefined, true) }}
      <span v-if="health.rollup.pendingSince">
        · 自 {{ stamp(health.rollup.pendingSince, true) }} 起有待处理记录</span
      >
      <span v-if="health.rollup.error">
        · {{ health.rollup.error === "busy" ? "数据库繁忙" : "存储异常" }}</span
      >
    </p>
    <p>
      本次运行最长读取等候 {{ health.maxReadWaitMs }} ms · 最长读取连接等候
      {{ health.maxConnectionWaitMs }} ms
    </p>
    <p v-if="health.gapFrom">
      可能缺失的时间范围 {{ stamp(health.gapFrom, true) }} 至
      {{ stamp(health.gapTo ?? undefined, true) }}
    </p>
  </details>
</template>
<style scoped>
.health {
  font-variant-numeric: tabular-nums;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
summary span,
summary strong {
  margin-left: 14px;
}
summary span,
dt,
small,
p {
  color: var(--rv-text-secondary);
  font-weight: 400;
}
strong {
  color: var(--rv-warning, #bf6400);
}
dl {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 12px;
}
dd {
  font-size: 16px;
  font-weight: 600;
  margin: 0;
}
h3 {
  font-size: 15px;
  margin: 0;
}
p {
  margin: 6px 0;
}
.routes {
  border-block: 1px solid var(--rv-border);
  padding: 14px 0;
  margin: 16px 0;
}
article {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 12px;
}
article + article {
  margin-top: 12px;
  border-top: 1px solid var(--rv-border);
}
article > div {
  min-width: 0;
  flex: 1 1 320px;
}
</style>
