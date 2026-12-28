<script setup lang="ts">
import { consoleMockKey } from "@/console-mock";
import { usdSource, apiUsd } from "@/credits/usd";
import { creditSourceKey, ApiCreditSource } from "@/credits/source";
import ConsoleLayout from "./ConsoleLayout.vue";
import { historySourceKey, historySessionsKey } from "@/task-history/context";
import { ApiTaskHistorySource } from "@/task-history/source";
import { computed, provide, onBeforeUnmount, inject } from "vue";
import { getActivePinia } from "pinia";
import { captureTaskCaller } from "@/console-identity";
import { useRoute } from "vue-router";
import {
  runtimeViewerConfigKey,
  runtimeViewerStoreKey,
  taskCallDebugStoreKey,
  taskManagementStoreKey,
  workerDirectDebugStoreKey,
  workerStatusStoreKey
} from "../runtime-context";
import { parseRuntimeViewerConfig } from "../runtime-viewer/config";
import { createRuntimeViewerDataSource } from "../runtime-viewer/data-source";
import { HttpTaskCallDebugClient } from "../task-call-debug/http-client";
import { HttpFiniteTaskClient } from "../task-management/http-client";
import { createRuntimeViewerStore } from "../stores/runtime-viewer";
import { createTaskCallDebugStore } from "../stores/task-call-debug";
import { createTaskManagementStore } from "../stores/task-management";
import { createWorkerDirectDebugStore } from "../stores/worker-direct-debug";
import { createWorkerStatusStore } from "../stores/worker-status";
import { createWorkerStatusDataSource } from "../worker-status/data-source";
import { HttpWorkerDirectCallClient } from "../worker-direct-call/http-client";
import { createTaskSession, taskSessionKey } from "@/task-workbench/session";
import { createProjectSource } from "@/task-management/projects";
import { ApiWorkerConnectionControlSource } from "@/runtime-viewer/connection-control";
import {
  createWorkerConnectionControlSession,
  workerConnectionControlKey
} from "@/runtime-viewer/connection-control-state";

const configResult = parseRuntimeViewerConfig(import.meta.env);
const route = useRoute();
const caller = captureTaskCaller();
const mock = inject(consoleMockKey, undefined);
const pinia = getActivePinia()!;
const needsDataSource = computed(() =>
  ["Runtime", "Storage"].includes(String(route.meta.section))
);
if (configResult.ok) {
  provide(
    historySourceKey,
    configResult.value.mode === "mock"
      ? mock!.history
      : new ApiTaskHistorySource(configResult.value.apiBaseUrl)
  );
  provide(historySessionsKey, new Map());
  const credits =
    configResult.value.mode === "mock"
      ? mock?.credits
      : new ApiCreditSource(configResult.value.apiBaseUrl);
  if (credits) provide(creditSourceKey, credits);
  provide(
    usdSource,
    configResult.value.mode === "mock"
      ? mock!.usd
      : apiUsd(configResult.value.apiBaseUrl)
  );
  const connectionSource =
    configResult.value.mode === "mock"
      ? mock!.workerConnectionControl
      : new ApiWorkerConnectionControlSource(configResult.value.apiBaseUrl);
  const connectionControl = createWorkerConnectionControlSession(
    connectionSource,
    caller
  );
  provide(workerConnectionControlKey, connectionControl);
  const dataSource = createRuntimeViewerDataSource(
    configResult.value,
    caller,
    mock?.directory
  );
  const runtimeViewerStore = createRuntimeViewerStore(configResult.value, dataSource);
  const taskManagementStore = createTaskManagementStore(
    configResult.value.mode,
    new HttpFiniteTaskClient(configResult.value.apiBaseUrl)
  );
  const taskCallClient = new HttpTaskCallDebugClient(configResult.value.apiBaseUrl);
  const taskCallDebugStore = createTaskCallDebugStore(
    taskCallClient,
    configResult.value.mode
  );
  const workerStatusStore = createWorkerStatusStore(
    createWorkerStatusDataSource(configResult.value)
  );
  const workerDirectDebugStore = createWorkerDirectDebugStore(
    new HttpWorkerDirectCallClient(configResult.value.apiBaseUrl),
    configResult.value.mode
  );
  provide(runtimeViewerConfigKey, configResult.value);
  provide(runtimeViewerStoreKey, runtimeViewerStore);
  provide(taskManagementStoreKey, taskManagementStore);
  provide(taskCallDebugStoreKey, taskCallDebugStore);
  provide(workerDirectDebugStoreKey, workerDirectDebugStore);
  provide(workerStatusStoreKey, workerStatusStore);
  const taskSession = createTaskSession(
    createProjectSource(
      configResult.value.apiBaseUrl,
      configResult.value.mode,
      caller,
      mock?.directory
    ),
    taskCallClient,
    configResult.value.mode
  );
  provide(taskSessionKey, taskSession);
  onBeforeUnmount(() => {
    connectionControl.dispose();
    taskSession.dispose();
    runtimeViewerStore.dispose();
    workerStatusStore.dispose();
    taskManagementStore.dispose();
    for (const store of [
      runtimeViewerStore,
      taskManagementStore,
      taskCallDebugStore,
      workerDirectDebugStore,
      workerStatusStore
    ]) {
      store.$dispose();
      delete pinia.state.value[store.$id];
    }
  });
}
</script>
<template>
  <ConsoleLayout
    :runtime-error="
      !configResult.ok && needsDataSource ? configResult.error : undefined
    "
    ><slot><router-view /></slot
  ></ConsoleLayout>
</template>
