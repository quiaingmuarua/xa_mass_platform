<script setup lang="ts">
import { computed, inject, ref } from "vue";
import { demoKey } from "../preview/key";
import CopyValue from "../resources/CopyValue.vue";
import type { Lifecycle } from "../shared/observations";
import { stamp } from "../usage/usage";

const props = defineProps<{ snapshot?: Lifecycle }>();
const labels = {
  DISABLED: "自动轮换已关闭",
  NOT_CREATED: "尚未创建推理任务",
  SERVING: "正常接入",
  PREPARING: "准备下一轮",
  DRAINING: "上一轮排空中",
  WAITING_FOR_PURGE: "等待回收宽限期",
  PURGING: "正在回收",
  DEFERRED: "轮换已推迟",
  BLOCKED: "维护受阻",
  UNAVAILABLE: "接入身份待确认"
};
const demo = inject(demoKey, null);
const phase = ref<Lifecycle["state"]>("DRAINING");
const data = computed<Lifecycle | undefined>(() => {
  if (!import.meta.env.DEV || !demo) return props.snapshot;
  const now = Date.now();
  const state = phase.value;
  const serving = !["NOT_CREATED", "UNAVAILABLE"].includes(state);
  const old = [
    "DRAINING",
    "WAITING_FOR_PURGE",
    "PURGING",
    "DEFERRED",
    "BLOCKED"
  ].includes(state);
  const created = now - (state === "DEFERRED" ? 7 * 3600000 : 300000);
  const closed = ["WAITING_FOR_PURGE", "PURGING"].includes(state)
    ? now - (state === "PURGING" ? 3601000 : 100000)
    : null;
  return {
    state,
    enabled: state !== "DISABLED",
    channelId: "project-rpc-llm-inference",
    intervalMillis: 21600000,
    currentTaskId: serving ? "rpc-demo-current" : null,
    currentUses: serving ? 3 : 0,
    otherTaskId: old
      ? "rpc-demo-previous"
      : state === "PREPARING"
        ? "rpc-demo-next"
        : null,
    otherUses: state === "DRAINING" ? 2 : 0,
    createdAt: serving ? created : null,
    nextRotationAt: serving && state !== "DISABLED" ? created + 21600000 : null,
    closedAt: closed,
    purgeAt: closed ? closed + 3600000 : null,
    observedAt: now,
    switchedAt: old ? created : null,
    drainedAt: closed,
    purgedAt: state === "SERVING" ? now - 20000 : null
  };
});
const at = (value?: number | null) => (value == null ? "—" : stamp(value, true));
</script>
<template>
  <section class="llm-panel rotation">
    <header class="llm-section">
      <h2>推理任务生命周期</h2>
      <select v-if="demo" v-model="phase" aria-label="模拟任务状态">
        <option v-for="(label, value) in labels" :key="value" :value="value">
          模拟 · {{ label }}
        </option>
      </select>
    </header>
    <template v-if="data">
      <div class="summary">
        <span
          class="llm-badge"
          :class="
            ['BLOCKED', 'DEFERRED', 'UNAVAILABLE'].includes(data.state)
              ? 'warning'
              : data.state === 'SERVING'
                ? 'success'
                : 'info'
          "
          >{{ labels[data.state] }}</span
        >
        <code>{{ data.channelId }}</code>
        <span>{{
          data.enabled
            ? data.intervalMillis % 3600000 === 0
              ? "每 " + data.intervalMillis / 3600000 + " 小时轮换"
              : "每 " + data.intervalMillis / 60000 + " 分钟轮换"
            : "不再计划新轮换"
        }}</span>
      </div>
      <p v-if="data.state === 'DEFERRED'">
        上一轮尚未完成回收。当前任务继续接入，不会创建第三个任务。
      </p>
      <p v-if="data.state === 'BLOCKED'">
        请核对任务归属、审批名额、暂停状态和维护日志。维护受阻时，已确认的当前任务仍可接入。
      </p>
      <p v-if="data.state === 'UNAVAILABLE'">
        暂时无法确认当前任务。请核对运行环境和服务登记后刷新。
      </p>
      <p v-if="data.state === 'NOT_CREATED'">
        首次推理时创建任务。查看配置不会触发创建。
      </p>
      <div v-if="data.currentTaskId" class="task">
        <strong>当前接入</strong>
        <code
          >{{ data.currentTaskId }}
          <CopyValue label="当前 Task ID" :value="data.currentTaskId"
        /></code>
        <span>本地使用中 {{ data.currentUses }}</span>
        <small
          >创建于 {{ at(data.createdAt)
          }}<template v-if="data.nextRotationAt">
            · 计划轮换 {{ at(data.nextRotationAt) }}</template
          ></small
        >
      </div>
      <div v-if="data.otherTaskId" class="task">
        <strong>{{
          data.state === "PREPARING"
            ? "待接入"
            : data.state === "BLOCKED"
              ? "待核对"
              : "上一轮任务"
        }}</strong>
        <code
          >{{ data.otherTaskId }}
          <CopyValue label="另一 Task ID" :value="data.otherTaskId"
        /></code>
        <span>本地使用中 {{ data.otherUses }}</span>
        <small v-if="data.closedAt"
          >关闭于 {{ at(data.closedAt) }} · 可回收时间 {{ at(data.purgeAt) }}</small
        >
      </div>
      <footer class="llm-foot">
        维护观察 {{ at(data.observedAt)
        }}<template v-if="data.switchedAt">
          · 最近切换 {{ at(data.switchedAt) }}</template
        ><template v-if="data.drainedAt && data.switchedAt">
          · 排空耗时
          {{ Math.max(0, data.drainedAt - data.switchedAt) / 1000 }} 秒</template
        ><template v-if="data.purgedAt"> · 最近回收 {{ at(data.purgedAt) }}</template> ·
        本地使用数包含提交、执行和客户端输出。
      </footer>
    </template>
    <p v-else class="llm-muted">当前版本未提供任务生命周期观察。</p>
  </section>
</template>
<style scoped>
.rotation {
  overflow-wrap: anywhere;
}
.summary,
.task {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 20px;
  padding: 14px 20px;
}
.rotation p {
  margin: 0;
  padding: 4px 20px 14px;
  line-height: 1.6;
}
.task {
  border-top: 1px solid var(--rv-border);
}
.task code {
  flex: 1;
  min-width: 0;
}
.task small {
  width: 100%;
  color: var(--rv-text-secondary);
}
select {
  max-width: 100%;
  background: var(--rv-surface);
  color: inherit;
  border: 1px solid var(--rv-border);
  padding: 6px;
  border-radius: 6px;
}
@media (max-width: 650px) {
  .summary,
  .task,
  .rotation p {
    padding-inline: 14px;
  }
  .task code {
    flex-basis: 100%;
  }
  .llm-section {
    flex-wrap: wrap;
    gap: 10px;
  }
}
</style>
