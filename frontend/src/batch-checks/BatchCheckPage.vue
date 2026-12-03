<script setup lang="ts">
import { useBatchChecks } from "./context";
import BatchCheckWorkspace from "./BatchCheckWorkspace.vue";
import "./style.css";
import { consoleIdentity } from "@/console-identity";
import { useRoute } from "vue-router";
import TaskHistoryWorkspace from "@/task-history/TaskHistoryWorkspace.vue";

const route = useRoute();
const identity = consoleIdentity.requireCurrent();
const context = useBatchChecks();
const state = context.state;
</script>
<template>
  <BatchCheckWorkspace
    v-if="state.status === 'enabled'"
    :key="identity.userId"
    :source="context.source"
    :catalog="state.catalog"
    :session="context.sessionFor(identity.userId)"
    :configuration-read="context.configurationRead.value"
    @refresh-configuration="context.load(true)"
  />
  <TaskHistoryWorkspace
    v-else-if="route.query.view === 'history'"
    project-id="batch-checks"
    runtime-path="/batch-checks"
  />
  <section v-else class="checks-surface checks-unavailable" aria-live="polite">
    <h1>批量检查</h1>
    <p v-if="state.status === 'loading'">正在确认场景可用性…</p>
    <p v-else-if="state.status === 'disabled'">当前实例未启用批量检查。</p>
    <template v-else-if="state.status === 'unavailable'">
      <p>{{ state.message }}</p>
      <el-button @click="context.load(true)">重新确认可用性</el-button>
    </template>
  </section>
</template>
