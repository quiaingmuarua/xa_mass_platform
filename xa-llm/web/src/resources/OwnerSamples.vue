<script setup lang="ts">
import { computed } from "vue";
import type { WorkerView } from "@/runtime-viewer/types";
import type { Observation } from "../shared/observations";
import { llmIdentity } from "../identity";

const props = defineProps<{ workers: WorkerView[]; data: Observation }>();
const registrationLabels = {
  "built-in": "平台内置",
  unassociated: "未关联用户",
  unknown: "归属未知"
};
const groups = computed(() => {
  const result = new Map<string, { label: string; rows: WorkerView[] }>();
  const current = llmIdentity.current.value;
  for (const worker of props.workers) {
    const status = worker.providerOwnerStatus;
    if (!status) continue;
    const user = worker.providerUserId;
    const key = user ?? ":" + status;
    let label =
      status === "registered" ? (user ?? "归属未知") : registrationLabels[status];
    if (
      user &&
      current?.userId === user &&
      current.access?.permissions.includes("users.manage") &&
      current.displayName &&
      current.displayName !== user
    ) {
      label = current.displayName + " · " + user;
    }
    const group = result.get(key) ?? { label, rows: [] as WorkerView[] };
    group.rows.push(worker);
    result.set(key, group);
  }
  return result;
});
const network = {
  connected: "已连接",
  disconnected: "未连接",
  unknown: "未知"
};
const scheduling = {
  "hot-score-overdue": "已到期，可尝试领取",
  "held-hot": "保留中（执行占用或等待恢复）",
  paused: "已暂停",
  recovery: "恢复中",
  cold: "尚未激活",
  missing: "无记录"
};
</script>
<template>
  <details v-for="[id, group] in groups" :key="id" class="owner-samples">
    <summary>
      供给用户 · {{ group.label }} · {{ group.rows.length }} 个 Worker 样本
    </summary>
    <div v-for="w in group.rows" :key="w.workerId">
      <code>{{ w.workerId }}</code>
      <small
        >副本 {{ w.workerProperties["llm.replica"] ?? "未知" }} · 网络
        {{ network[data.network?.get(w.workerId)?.state ?? "unknown"] }} · 调度
        {{
          data.scheduling?.get(w.workerId)?.state
            ? scheduling[data.scheduling.get(w.workerId)!.state]
            : "未知"
        }}</small
      >
    </div>
  </details>
</template>
<style scoped>
.owner-samples {
  margin: 10px 0;
  overflow-wrap: anywhere;
}
.owner-samples summary {
  cursor: pointer;
}
.owner-samples div {
  display: grid;
  gap: 3px;
  padding: 8px 0;
}
.owner-samples small {
  color: var(--el-text-color-secondary);
}
</style>
