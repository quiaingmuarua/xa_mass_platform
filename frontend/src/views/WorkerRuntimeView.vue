<script setup lang="ts">
import { can } from "@/access-policy";
import { consoleIdentity } from "@/console-identity";
import { computed } from "vue";
import { useRoute, useRouter } from "vue-router";
import WorkerObservationView from "./WorkerObservationView.vue";
import WorkerGroupManagementView from "./WorkerGroupManagementView.vue";
import WorkerPoolView from "./WorkerPoolView.vue";
import WorkerGroupPolicyDrawer from "./WorkerGroupPolicyDrawer.vue";

type WorkerWorkspaceView = "workers" | "groups" | "pools";

const platform = computed(() => can(consoleIdentity.current.value, "platform.use"));
const route = useRoute();
const router = useRouter();
const legacyBindings = computed(() => route.query.view === "bindings");
const view = computed<WorkerWorkspaceView>(() => {
  if (platform.value && (route.query.view === "groups" || legacyBindings.value))
    return "groups";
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
const providerUserId = computed(() => {
  const value = route.query.providerUserId;
  return platform.value &&
    can(consoleIdentity.current.value, "runtime.view") &&
    typeof value === "string" &&
    /^[1-9a-z][0-9a-z]{3,8}$/.test(value)
    ? value
    : undefined;
});
function setProviderUser(userId?: string) {
  const query = { ...route.query };
  if (userId) query.providerUserId = userId;
  else delete query.providerUserId;
  return router.replace({ query });
}
const policyDrawerGroup = computed(() => {
  if (typeof route.query.bindings === "string" && route.query.bindings.trim()) {
    return route.query.bindings.trim();
  }
  if (legacyBindings.value && typeof route.query.group === "string") {
    return route.query.group.trim();
  }
  return "";
});
const policyDrawerOpen = computed(
  () => legacyBindings.value || Boolean(policyDrawerGroup.value)
);

function selectView(value: string | number) {
  return router.push({
    query: { view: String(value), ...(group.value ? { group: group.value } : {}) }
  });
}
function selectGroup(value: string) {
  return router.push({
    query: {
      view: view.value,
      group: value,
      ...(view.value === "workers" && providerUserId.value
        ? { providerUserId: providerUserId.value }
        : {})
    }
  });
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
function openBindings(workerGroupId: string) {
  return router.push({
    query: {
      ...route.query,
      view: view.value,
      bindings: workerGroupId
    }
  });
}
function selectBindingsGroup(workerGroupId: string) {
  const baseQuery = legacyBindings.value ? { view: "groups" } : { ...route.query };
  return router.push({
    query: {
      ...baseQuery,
      bindings: workerGroupId
    }
  });
}
function setBindingsOpen(open: boolean) {
  if (open) return;
  const nextQuery = { ...route.query };
  delete nextQuery.bindings;
  if (nextQuery.view === "bindings") {
    nextQuery.view = "groups";
  }
  return router.push({ query: nextQuery });
}
</script>
<template>
  <el-tabs :model-value="view" aria-label="Workers 工作区" @tab-change="selectView">
    <el-tab-pane label="Worker 观察" name="workers" />
    <el-tab-pane v-if="platform" label="Group 管理" name="groups" />
    <el-tab-pane :label="platform ? 'Pool 观测与管理' : 'Pool 观测'" name="pools" />
  </el-tabs>
  <KeepAlive>
    <WorkerPoolView
      v-if="view === 'pools'"
      :requested-group="group"
      :requested-pool="pool"
      @select-pool="selectPool"
      @open-worker="openWorkerInObservation"
      @open-bindings="openBindings"
    />
    <WorkerGroupManagementView
      v-else-if="view === 'groups'"
      @open-workers="openGroupInView('workers', $event)"
      @open-bindings="openBindings"
    />
    <WorkerObservationView
      v-else
      :requested-group="group"
      :requested-worker="worker"
      :requested-provider="providerUserId"
      @select-provider="setProviderUser"
      @select-group="selectGroup"
    />
  </KeepAlive>
  <WorkerGroupPolicyDrawer
    :model-value="policyDrawerOpen"
    :group-id="policyDrawerGroup"
    @update:model-value="setBindingsOpen"
    @select-group="selectBindingsGroup"
    @open-workers="openGroupInView('workers', $event)"
    @open-pools="openGroupInView('pools', $event)"
  />
</template>
