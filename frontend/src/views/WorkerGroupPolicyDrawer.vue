<script setup lang="ts">
import { can } from "@/access-policy";
import { consoleIdentity } from "@/console-identity";
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElAlert, ElButton, ElDrawer, ElInput, ElOption, ElSelect } from "element-plus";
import "element-plus/es/components/alert/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/option/style/css";
import "element-plus/es/components/select/style/css";
import { useRuntimeViewerConfig } from "@/runtime-context";
import {
  createWorkerGroupBindingsDirectoryLoader,
  type WorkerGroupBindingsDirectory
} from "@/runtime-viewer/worker-group-bindings";
import WorkerGroupBindings from "@/components/WorkerGroupBindings.vue";

const props = defineProps<{
  modelValue: boolean;
  groupId: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [open: boolean];
  selectGroup: [groupId: string];
  openWorkers: [groupId: string];
  openPools: [groupId: string];
}>();

const config = useRuntimeViewerConfig();
const loadDirectory = createWorkerGroupBindingsDirectoryLoader(config);

const directory = ref<WorkerGroupBindingsDirectory>();
const loading = ref(false);
const error = ref("");
const knownId = ref("");
const fallbackGroup = ref("");

const activeGroup = computed(() => props.groupId || fallbackGroup.value);

let activeRequest: AbortController | undefined;

async function refreshDirectory() {
  activeRequest?.abort();
  const current = new AbortController();
  activeRequest = current;
  loading.value = true;
  try {
    const value = await loadDirectory(current.signal);
    if (activeRequest === current) {
      directory.value = value;
      if (!activeGroup.value && value.workerGroupIds[0]) {
        fallbackGroup.value = value.workerGroupIds[0];
      }
      error.value = "";
    }
  } catch {
    if (activeRequest === current) {
      error.value = "目录读取失败；保留上次快照，已过期。";
    }
  } finally {
    if (activeRequest === current) {
      loading.value = false;
      activeRequest = undefined;
    }
  }
}

watch(
  () => props.modelValue,
  (open) => {
    if (open && !directory.value && !loading.value) {
      void refreshDirectory();
    }
  },
  { immediate: true }
);

watch(
  () => props.groupId,
  (value) => {
    if (value) fallbackGroup.value = value;
  },
  { immediate: true }
);

onBeforeUnmount(() => {
  activeRequest?.abort();
  activeRequest = undefined;
});

function inspectKnown() {
  const id = knownId.value.trim();
  if (id) emit("selectGroup", id);
}

function handleClose() {
  emit("update:modelValue", false);
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="Group 策略与资源绑定"
    size="760px"
    :append-to-body="false"
    @update:model-value="emit('update:modelValue', Boolean($event))"
    @close="handleClose"
  >
    <div
      class="wgpd-body"
      aria-label="Group 策略与绑定抽屉"
      data-testid="worker-group-policy-drawer"
    >
      <div class="wgpd-nav">
        <el-select
          :model-value="activeGroup"
          filterable
          class="wgpd-select"
          aria-label="策略抽屉 Group"
          placeholder="选择启动关联 Group"
          @change="emit('selectGroup', String($event))"
        >
          <el-option
            v-if="activeGroup && !directory?.workerGroupIds.includes(activeGroup)"
            :label="`${activeGroup} · 已知 ID`"
            :value="activeGroup"
          />
          <el-option
            v-for="id in directory?.workerGroupIds ?? []"
            :key="id"
            :label="id"
            :value="id"
          />
        </el-select>
        <el-button size="small" :loading="loading" @click="refreshDirectory">
          刷新绑定目录
        </el-button>
      </div>

      <div class="wgpd-lookup">
        <el-input
          v-model="knownId"
          size="small"
          aria-label="已知 Group ID"
          placeholder="输入任意已知 Group ID 核对"
          @keyup.enter="inspectKnown"
        />
        <el-button size="small" :disabled="!knownId.trim()" @click="inspectKnown">
          核对 Group
        </el-button>
      </div>

      <p v-if="directory" class="wgpd-meta">
        目录读取：{{ new Date(directory.readAt).toLocaleString() }} ·
        {{ config.mode === "mock" ? "Mock 演示" : "当前进程启动配置" }}
      </p>

      <el-alert
        v-if="error"
        type="error"
        :closable="false"
        :title="error"
        role="alert"
      />

      <p
        v-if="!loading && !activeGroup && directory?.workerGroupIds.length === 0"
        class="wgpd-meta"
      >
        当前启动配置没有关联 Group；仍可在上方输入已知 Group ID 核对。
      </p>

      <template v-if="activeGroup">
        <div class="wgpd-quick-links">
          <el-button size="small" @click="emit('openWorkers', activeGroup)">
            观察该 Group 的 Worker
          </el-button>
          <el-button size="small" @click="emit('openPools', activeGroup)">
            查看 Pool 观测
          </el-button>
          <router-link
            v-if="can(consoleIdentity.current.value, 'platform.use')"
            class="wgpd-link"
            to="/runtime/projects"
          >
            查看 Project 拓扑
          </router-link>
        </div>

        <WorkerGroupBindings :worker-group-id="activeGroup" :config="config" />
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.wgpd-body {
  display: grid;
  gap: 12px;
  min-width: 0;
  align-content: start;
}
.wgpd-nav,
.wgpd-lookup,
.wgpd-quick-links {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.wgpd-select {
  flex: 1 1 260px;
  min-width: 0;
}
.wgpd-lookup :deep(.el-input) {
  flex: 1 1 220px;
  min-width: 0;
}
.wgpd-meta {
  margin: 0;
  font-size: 12px;
  color: var(--rv-text-secondary, var(--el-text-color-secondary));
}
.wgpd-link {
  margin-left: auto;
  font-size: 12px;
  font-weight: 500;
  color: var(--rv-primary, var(--el-color-primary));
  text-decoration: none;
}
.wgpd-link:hover {
  text-decoration: underline;
}
</style>
