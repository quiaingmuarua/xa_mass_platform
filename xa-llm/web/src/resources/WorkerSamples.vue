<script setup lang="ts">
import type { WorkerView } from "@/runtime-viewer/types";
import {
  replica,
  workerRoute,
  type Observation,
  type ProviderView,
  type ResourceGroups
} from "../shared/observations";
import WorkerState from "../shared/WorkerState.vue";

defineProps<{
  workers: WorkerView[];
  data: Observation;
  groups: ResourceGroups;
  provider?: ProviderView;
}>();
</script>

<template>
  <div class="llm-scroll">
    <table class="llm-table worker-samples">
      <thead>
        <tr>
          <th>副本</th>
          <th>Worker ID / 声明模型</th>
          <th>Adapter 网络</th>
          <th>Kernel 调度</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in workers" :key="row.workerId">
          <td>
            {{ replica(row) ?? "未声明" }}
            <span
              v-if="(provider?.replicas.get(replica(row) ?? '') ?? 0) > 1"
              class="llm-badge warning"
              >冲突</span
            >
          </td>
          <td>
            <router-link
              class="llm-id"
              :to="workerRoute(row.workerGroupId, row.workerId)"
              >{{ row.workerId }}</router-link
            >
            <small>{{
              groups.workerDeclarations.get(row.workerId)?.join(" · ") ||
              "模型声明缺失或格式无效"
            }}</small>
          </td>
          <td><WorkerState :worker-id="row.workerId" :data="data" axis="network" /></td>
          <td>
            <WorkerState :worker-id="row.workerId" :data="data" axis="scheduling" />
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.worker-samples {
  background: var(--rv-bg);
}
.worker-samples td:first-child {
  min-width: 64px;
  width: 10%;
  text-align: center;
}
.worker-samples td:nth-child(2) {
  overflow-wrap: anywhere;
  min-width: 180px;
}
.worker-samples th:first-child {
  text-align: center;
}
@media (max-width: 650px) {
  .worker-samples thead {
    position: absolute;
    clip-path: inset(50%);
  }
  .worker-samples tbody,
  .worker-samples tr {
    display: grid;
  }
  .worker-samples tr {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    padding: 10px 14px;
    border-top: 1px solid var(--rv-border);
    gap: 8px;
  }
  .worker-samples tr td {
    min-width: 0;
    width: auto;
    padding: 0;
    border: none;
    text-align: left;
  }
  .worker-samples tr td:nth-child(-n + 2) {
    grid-column: 1/-1;
  }
  .worker-samples td:first-child::before {
    content: "副本 ";
  }
  .worker-samples td:nth-child(3)::before {
    content: "Adapter 网络";
  }
  .worker-samples td:nth-child(4)::before {
    content: "Kernel 调度";
  }
  .worker-samples td::before {
    color: var(--rv-text-secondary);
    font-size: 12px;
  }
}
</style>
