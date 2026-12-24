<script setup lang="ts">
import { computed } from "vue";
import { ownerKey, ownerLabel } from "@/runtime-viewer/filter";
import type { WorkerView } from "@/runtime-viewer/types";
import type { Observation } from "../shared/observations";
import { llmIdentity } from "../identity";

const props = defineProps<{ workers: WorkerView[]; data: Observation }>();
const groups = computed(() => {
  const result = new Map<string, { label: string; rows: WorkerView[] }>();
  const current = llmIdentity.current.value;
  const names = new Map<string, string>();
  if (current?.access?.permissions.includes("users.manage"))
    names.set(current.userId, current.displayName);
  for (const worker of props.workers) {
    if (!worker.providerOwnerStatus) continue;
    const key = ownerKey(worker);
    const group = result.get(key) ?? {
      label: ownerLabel(worker, names),
      rows: [] as WorkerView[]
    };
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
  "hot-score-overdue": "HOT 到期",
  "held-hot": "HOT 保留",
  paused: "已暂停",
  recovery: "恢复中",
  cold: "Cold",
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
