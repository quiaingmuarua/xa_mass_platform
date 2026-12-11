<script setup lang="ts">
import { computed } from "vue";
import { turnStatusText, type Turn } from "./session";

const props = defineProps<{ turn?: Turn; ordinal: number; previous?: Turn }>();
const trace = computed(() => props.turn?.trace);
const stages = computed(() => {
  const frames = trace.value?.server ?? [];
  return {
    admitted: frames.find((event) => event.stage === "admitted"),
    bound: frames.find((event) => event.stage === "worker_bound"),
    started: frames.find((event) => event.stage === "upstream_started"),
    response: frames.find((event) => event.stage === "upstream_response"),
    failure: frames.find((event) => event.stage === "worker_failure")
  };
});
const worker = computed(
  () => stages.value.bound?.workerId ?? trace.value?.receipt?.workerId
);
const provider = computed(
  () =>
    stages.value.started?.provider ??
    stages.value.response?.provider ??
    stages.value.failure?.provider
);
const unobserved = "未观测";
const ms = (value?: number) => (value === undefined ? unobserved : value + " ms");
const serverMs = (value?: number) =>
  value === undefined ? unobserved : `${value} ms · 服务端`;
const localTime = new Intl.DateTimeFormat("zh-CN", {
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
  fractionalSecondDigits: 3
});
const stopText = {
  waiting: "等待回合受理",
  pending: "等待 Stop 响应",
  acknowledged: "Stop 请求已响应",
  unconfirmed: "Stop 未确认"
};
</script>

<template>
  <aside class="chat-inspector" aria-label="执行详情">
    <header class="inspector-heading">
      <h2>执行详情</h2>
      <code v-if="turn">#{{ ordinal }}</code>
    </header>
    <div v-if="turn && trace" class="inspector-body" data-testid="chat-turn-inspector">
      <dl class="inspector-fields">
        <div>
          <dt>发送时间</dt>
          <dd>
            <code>{{ localTime.format(trace.startedAt) }}</code>
          </dd>
        </div>
        <div>
          <dt>Turn ID</dt>
          <dd>
            <code>{{ turn.id }}</code>
          </dd>
        </div>
        <div>
          <dt>Message ID</dt>
          <dd>
            <code>{{ trace.http?.messageId ?? unobserved }}</code>
          </dd>
        </div>
        <div>
          <dt>模型</dt>
          <dd>
            <code>{{ turn.model }}</code>
          </dd>
        </div>
        <div>
          <dt>Worker</dt>
          <dd>
            <code>{{ worker ?? unobserved }}</code>
          </dd>
        </div>
        <div>
          <dt>Provider</dt>
          <dd>
            <code>{{ provider ?? unobserved }}</code>
          </dd>
        </div>
      </dl>

      <h3>执行经过</h3>
      <ol class="inspector-events">
        <li>
          <span>提交请求</span>
          <strong>0 ms</strong>
          <small>{{ trace.messageCount }} 条消息 · {{ trace.inputBytes }} B</small>
        </li>
        <li>
          <span>收到 HTTP 响应</span>
          <strong>{{ ms(trace.http?.atMs) }}</strong>
          <small v-if="trace.http">HTTP {{ trace.http.status }}</small>
        </li>
        <li>
          <span>回合受理</span>
          <strong>{{ serverMs(stages.admitted?.atMs) }}</strong>
        </li>
        <li>
          <span>绑定 Worker</span>
          <strong>{{ serverMs(stages.bound?.atMs) }}</strong>
          <small v-if="stages.bound">{{ stages.bound.workerId }}</small>
          <small v-else-if="trace.receipt">回执已确认 Worker</small>
        </li>
        <li>
          <span>发起上游请求</span>
          <strong>{{ serverMs(stages.started?.atMs) }}</strong>
        </li>
        <li>
          <span>上游响应</span>
          <strong>{{ serverMs(stages.response?.atMs) }}</strong>
          <small v-if="stages.response">HTTP {{ stages.response.status }}</small>
        </li>
        <li>
          <span>收到首段</span>
          <strong>{{ ms(trace.firstDataMs) }}</strong>
          <small>{{ trace.lastSeq }} 个增量 · {{ trace.receivedBytes }} B</small>
        </li>
        <li v-if="stages.failure">
          <span class="inspector-warning">Worker 失败</span>
          <strong>{{ serverMs(stages.failure.atMs) }}</strong>
          <small
            ><code>{{ stages.failure.cause }}</code></small
          >
        </li>
        <li v-if="trace.stop">
          <span>停止生成</span>
          <strong>{{ ms(trace.stop.atMs) }}</strong>
          <small>{{ stopText[trace.stop.confirmation] }}</small>
        </li>
        <li>
          <span :class="{ 'inspector-warning': turn.status === 'incomplete' }">{{
            turnStatusText[turn.status]
          }}</span>
          <strong>{{
            trace.elapsedMs === undefined ? "进行中" : ms(trace.elapsedMs)
          }}</strong>
          <small v-if="turn.reason"
            ><code>{{ turn.reason }}</code></small
          >
        </li>
      </ol>

      <details v-if="trace.receipt" class="inspector-disclosure">
        <summary>完成回执</summary>
        <dl class="inspector-fields">
          <div>
            <dt>最后序号</dt>
            <dd>
              <code>{{ trace.receipt.lastSeq }}</code>
            </dd>
          </div>
          <div>
            <dt>字节数</dt>
            <dd>
              <code>{{ trace.receipt.bytes }}</code>
            </dd>
          </div>
          <div>
            <dt>SHA-256</dt>
            <dd>
              <code>{{ trace.receipt.sha256 }}</code>
            </dd>
          </div>
        </dl>
      </details>

      <details
        v-if="previous"
        :key="turn.id"
        class="inspector-disclosure"
        :open="turn.status === 'incomplete'"
      >
        <summary>同模型上一轮成功</summary>
        <dl class="inspector-fields">
          <div>
            <dt>Worker</dt>
            <dd>
              <code>{{ previous.trace.receipt?.workerId ?? unobserved }}</code>
            </dd>
          </div>
          <div>
            <dt>首段</dt>
            <dd>{{ ms(previous.trace.firstDataMs) }}</dd>
          </div>
          <div>
            <dt>总耗时</dt>
            <dd>{{ ms(previous.trace.elapsedMs) }}</dd>
          </div>
        </dl>
      </details>
    </div>
    <p v-else class="inspector-empty">选中一个回合查看执行经过。</p>
  </aside>
</template>

<style scoped>
.chat-inspector {
  display: flex;
  min-height: 0;
  min-width: 0;
  flex-direction: column;
  border-left: 1px solid var(--rv-border);
  background: var(--rv-surface-raised);
}
.inspector-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 58px;
  padding: 0 14px;
  border-bottom: 1px solid var(--rv-border);
}
.inspector-heading h2,
.inspector-body h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
}
.inspector-heading code,
.inspector-empty {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.inspector-body {
  overflow: auto;
  overscroll-behavior: contain;
  padding: 12px 14px;
  font-size: 12px;
}
.inspector-empty {
  margin: 16px 14px;
}
.inspector-fields {
  display: grid;
  gap: 7px;
  margin: 0 0 16px;
}
.inspector-fields div {
  display: grid;
  grid-template-columns: 70px minmax(0, 1fr);
  gap: 6px;
  align-items: baseline;
}
.inspector-fields dt,
.inspector-events small {
  color: var(--rv-text-secondary);
}
.inspector-fields dd {
  margin: 0;
  overflow-wrap: anywhere;
}
.inspector-events {
  display: grid;
  gap: 9px;
  margin: 10px 0 14px;
  padding: 0 0 0 10px;
  list-style: none;
  border-left: 1px solid var(--rv-border-strong);
}
.inspector-events li {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  column-gap: 8px;
  row-gap: 2px;
}
.inspector-events strong {
  color: var(--rv-text-secondary);
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}
.inspector-events small {
  grid-column: 1 / -1;
  overflow-wrap: anywhere;
  font-size: 11px;
}
.inspector-warning {
  color: var(--rv-warning);
}
.inspector-disclosure {
  padding: 9px 0;
  border-top: 1px solid var(--rv-border);
}
.inspector-disclosure summary {
  cursor: pointer;
  font-weight: 600;
}
.inspector-disclosure .inspector-fields {
  margin: 10px 0 0;
}
</style>
