<script setup lang="ts">
import { computed } from "vue";
import { useRoute, useRouter } from "vue-router";
import WorkerObservationView from "./WorkerObservationView.vue";
import WorkerGroupManagementView from "./WorkerGroupManagementView.vue";
import WorkerPoolView from "./WorkerPoolView.vue";
import WorkerBindingsView from "./WorkerBindingsView.vue";

type WorkerWorkspaceView = "workers" | "groups" | "pools" | "bindings";

const route = useRoute();
const router = useRouter();
const view = computed<WorkerWorkspaceView>(() => {
  if (route.query.view === "bindings") return "bindings";
  if (route.query.view === "groups") return "groups";
  if (route.query.view === "pools") return "pools";
  return "workers";
});
const group = computed(() =>
  typeof route.query.group === "string" ? route.query.group : undefined
);
const pool = computed(() =>
  typeof route.query.pool === "string" ? route.query.pool : undefined
);
const worker = computed(() =>
  typeof route.query.worker === "string" ? route.query.worker : undefined
);
function selectView(value: string | number) {
  return router.push({
    query: { view: String(value), ...(group.value ? { group: group.value } : {}) }
  });
}
function selectGroup(value: string) {
  return router.push({ query: { view: view.value, group: value } });
}
function selectPool(workerGroupId: string, poolName: string) {
  return router.push({
    query: { view: "pools", group: workerGroupId, pool: poolName }
  });
}
function openGroupInView(targetView: WorkerWorkspaceView, workerGroupId: string) {
  return router.push({ query: { view: targetView, group: workerGroupId } });
}
function openWorkerInObservation(workerGroupId: string, workerId: string) {
  return router.push({
    query: { view: "workers", group: workerGroupId, worker: workerId }
  });
}
</script>
<template>
  <el-tabs :model-value="view" aria-label="Workers 工作区" @tab-change="selectView">
    <el-tab-pane label="Worker 观察" name="workers" />
    <el-tab-pane label="Group 管理" name="groups" />
    <el-tab-pane label="Pool 观测" name="pools" />
    <el-tab-pane label="资源绑定" name="bindings" />
  </el-tabs>
  <KeepAlive>
    <WorkerBindingsView
      v-if="view === 'bindings'"
      :requested-group="group"
      @select-group="selectGroup"
    />
    <WorkerPoolView
      v-else-if="view === 'pools'"
      :requested-group="group"
      :requested-pool="pool"
      @select-pool="selectPool"
      @open-worker="openWorkerInObservation"
      @open-bindings="openGroupInView('bindings', $event)"
    />
    <WorkerGroupManagementView
      v-else-if="view === 'groups'"
      @open-workers="openGroupInView('workers', $event)"
      @open-bindings="openGroupInView('bindings', $event)"
    />
    <WorkerObservationView
      v-else
      :requested-group="group"
      :requested-worker="worker"
      @select-group="selectGroup"
    />
  </KeepAlive>
</template>
