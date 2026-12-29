<script setup lang="ts">
import { can } from "@/access-policy";
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { ElDialog, ElOption, ElSelect } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import "element-plus/es/components/select/style/css";
import "element-plus/es/components/option/style/css";
import {
  Collection,
  Connection,
  DataAnalysis,
  InfoFilled,
  RefreshRight,
  Search,
  Tickets,
  TrendCharts,
  Warning
} from "@element-plus/icons-vue";

import JsonBlock from "@/components/JsonBlock.vue";
import MetricCard from "@/components/MetricCard.vue";
import WorkerDirectDebug from "@/components/WorkerDirectDebug.vue";
import WorkerConnectionControl from "@/components/WorkerConnectionControl.vue";
import { consoleIdentity, directoryNames, useDirectoryNames } from "@/console-identity";
import { consoleMockKey } from "@/console-mock";
import { createWorkerGroupBindingsLoader } from "@/runtime-viewer/worker-group-bindings";
import { createWorkerGroupManagementSource } from "@/runtime-viewer/worker-group-management";
import {
  useRuntimeViewerConfig,
  useRuntimeViewerStore,
  useWorkerStatusStore
} from "@/runtime-context";
import { filterCurrentSample, ownerLabel, ownerOptions } from "@/runtime-viewer/filter";
import type { JsonValue, WorkerView } from "@/runtime-viewer/types";
import {
  presentNetworkState,
  presentSchedulingState,
  presentStatusAxis,
  type WorkerStatusPresentation,
  type WorkerStatusTagTone
} from "@/worker-status/presentation";
import type {
  WorkerNetworkObservation,
  WorkerSchedulingObservation,
  WorkerStatusAxis,
  WorkerStatusEntry
} from "@/worker-status/types";

const props = defineProps<{
  requestedGroup?: string;
  requestedWorker?: string;
  requestedProvider?: string;
}>();
const emit = defineEmits<{
  selectGroup: [group: string];
  selectProvider: [id?: string];
}>();
const requestedError = ref("");
let selectionVersion = 0;
const store = useRuntimeViewerStore();
const workerStatus = useWorkerStatusStore();
const runtimeConfig = useRuntimeViewerConfig();
const consoleMock = inject(consoleMockKey, undefined);
const groupManagementSource = computed(() =>
  createWorkerGroupManagementSource(runtimeConfig, consoleMock?.workerGroupManagement)
);
const platform = computed(() => can(consoleIdentity.current.value, "platform.use"));
const isAdmin = computed(() => can(consoleIdentity.current.value, "platform.manage"));
const networkIsMock = runtimeConfig.mode === "mock";
const schedulingIsMock = runtimeConfig.mode === "mock";
const searchText = ref("");
const selectedWorker = ref<WorkerView>();
const detailsOpen = ref(false);
const removeWorkerConfirmOpen = ref(false);
const removeWorkerSubmitting = ref(false);
const removeWorkerError = ref("");
type WorkerDetailTab = "overview" | "debug" | "connection-control";
const detailTab = ref<WorkerDetailTab>("overview");

const activeWorkers = computed(() => store.activeSample?.workers ?? []);
const showProvider = computed(
  () => platform.value && can(consoleIdentity.current.value, "runtime.view")
);
const providerNames = computed(() =>
  showProvider.value && can(consoleIdentity.current.value, "users.manage")
    ? directoryNames.value
    : new Map<string, string>()
);
const selectedOwner = ref("");
const copyStatus = ref("");
watch(
  [() => props.requestedProvider, showProvider],
  ([requested, allowed]) => {
    if (!allowed) selectedOwner.value = "";
    else if (requested || !selectedOwner.value.startsWith(":"))
      selectedOwner.value = requested ?? "";
  },
  { immediate: true }
);
function selectOwner(value?: string) {
  selectedOwner.value = value ?? "";
  closeDetails();
  emit("selectProvider", value?.startsWith(":") ? undefined : value);
}
const options = computed(() =>
  showProvider.value
    ? ownerOptions(activeWorkers.value, providerNames.value, selectedOwner.value)
    : []
);
const confirmedCount = computed(
  () => options.value.filter((o) => o.count && !o.value.startsWith(":")).length
);
useDirectoryNames(() => confirmedCount.value > 0);
const unknownCount = computed(
  () => options.value.find((o) => o.value === ":unknown")?.count ?? 0
);
const filteredWorkers = computed(() =>
  filterCurrentSample(
    activeWorkers.value,
    searchText.value,
    showProvider.value ? selectedOwner.value : "",
    showProvider.value ? providerNames.value : undefined
  )
);
const emptyHint = computed(() => {
  if (!selectedOwner.value) return "当前样本中没有匹配项";
  const label = options.value.find((o) => o.value === selectedOwner.value)?.label;
  if (searchText.value.trim())
    return "当前样本中没有同时符合供给用户和搜索条件的 Worker。";
  return (
    "当前样本未发现" +
    (selectedOwner.value.startsWith(":") ? label : "属于 " + label) +
    " 的 Worker。可以切换 WorkerGroup、调整样本数量或重新读取。"
  );
});
async function copyProvider() {
  const id = selectedWorker.value?.providerUserId;
  if (!id || !showProvider.value) return;
  try {
    await navigator.clipboard.writeText(id);
    copyStatus.value = "已复制";
  } catch {
    copyStatus.value = "请手动复制";
  }
}
const isRefreshing = computed(() => store.activeSampleState?.status === "refreshing");
const isGroupRefreshing = computed(
  () => store.workerGroupPreviewState.status === "refreshing"
);
const isInitialSampleLoading = computed(
  () =>
    store.activeSampleState?.status === "loading" && store.activeSample === undefined
);
const canRefreshSample = computed(
  () =>
    store.activeGroup !== undefined &&
    store.activeSampleState?.status !== "loading" &&
    store.activeSampleState?.status !== "refreshing"
);
const canRefreshGroups = computed(
  () =>
    store.workerGroupPreviewState.status !== "loading" &&
    store.workerGroupPreviewState.status !== "refreshing"
);
const isStatusRefreshing = computed(() => workerStatus.isLoading(activeWorkers.value));
const networkSummary = computed(() => {
  const observations = activeWorkers.value.flatMap((worker) => {
    const axis = statusEntry(worker).network;
    return axis.observation !== undefined && !axis.stale ? [axis.observation] : [];
  });
  return {
    connected: observations.filter((value) => value.state === "connected").length,
    observed: observations.length
  };
});
const schedulingSummary = computed(() => {
  const observations = activeWorkers.value.flatMap((worker) => {
    const axis = statusEntry(worker).scheduling;
    return axis.observation !== undefined && !axis.stale ? [axis.observation] : [];
  });
  return {
    hotScoreOverdue: observations.filter((value) => value.state === "hot-score-overdue")
      .length,
    observed: observations.length
  };
});

watch(
  () => store.activeWorkerGroupId,
  () => {
    searchText.value = props.requestedWorker ?? "";
    closeDetails();
  }
);

watch(
  () => props.requestedWorker,
  (workerId) => {
    if (workerId) searchText.value = workerId;
  },
  { immediate: true }
);

onMounted(() => {
  void initializePage();
});

onBeforeUnmount(() => {
  selectionVersion++;
  workerStatus.dispose();
});

async function initializePage(): Promise<void> {
  const version = ++selectionVersion;
  requestedError.value = "";
  if (props.requestedGroup) {
    try {
      const binding = await createWorkerGroupBindingsLoader(runtimeConfig)(
        props.requestedGroup
      );
      if (version !== selectionVersion) return;
      if (!binding.workerGroup) {
        requestedError.value = "指定 Group 的注册描述不可用。";
        return;
      }
      await store.selectKnownGroup(binding.workerGroup);
    } catch {
      if (version === selectionVersion)
        requestedError.value = "指定 Group 读取失败，请重试；没有切换到其他 Group。";
      return;
    }
  } else await store.initializeWorkerView();
  if (version === selectionVersion) observeCurrentSampleIfPresent();
}

watch(
  () => props.requestedGroup,
  () => {
    closeDetails();
    void initializePage();
  }
);
async function selectGroup(workerGroupId: string): Promise<void> {
  emit("selectGroup", workerGroupId);
}

async function refreshGroups(): Promise<void> {
  const previousGroupId = store.activeWorkerGroupId;
  await store.refreshWorkerGroups();
  if (store.activeWorkerGroupId !== previousGroupId) {
    closeDetails();
    searchText.value = "";
  }
  observeCurrentSampleIfPresent();
}

async function refreshSample(): Promise<void> {
  const workerGroupId = store.activeWorkerGroupId;
  closeDetails();
  await store.refreshActiveGroup();
  if (
    workerGroupId !== undefined &&
    store.activeWorkerGroupId === workerGroupId &&
    store.activeSampleState?.status === "ready" &&
    !store.activeSampleState.stale
  ) {
    void workerStatus.replaceSample(workerGroupId, activeWorkers.value);
  }
}

async function refreshCurrentStatus(): Promise<void> {
  const workerGroupId = store.activeWorkerGroupId;
  if (workerGroupId !== undefined) {
    await workerStatus.refreshWorkers(workerGroupId, activeWorkers.value);
  }
}

async function refreshSelectedWorkerStatus(): Promise<void> {
  if (selectedWorker.value !== undefined) {
    await workerStatus.refreshWorker(selectedWorker.value);
  }
}

function observeCurrentSampleIfPresent(): void {
  const workerGroupId = store.activeWorkerGroupId;
  if (workerGroupId !== undefined && store.activeSample !== undefined) {
    void workerStatus.ensureSample(workerGroupId, activeWorkers.value);
  }
}

function openDetails(worker: WorkerView, tab: WorkerDetailTab = "overview"): void {
  copyStatus.value = "";
  selectedWorker.value = worker;
  detailTab.value = tab;
  removeWorkerConfirmOpen.value = false;
  removeWorkerError.value = "";
  detailsOpen.value = true;
}

function closeDetails(): void {
  detailsOpen.value = false;
  removeWorkerConfirmOpen.value = false;
  removeWorkerError.value = "";
  selectedWorker.value = undefined;
}

const selectedWorkerSchedulingState = computed(() =>
  selectedWorker.value
    ? statusEntry(selectedWorker.value).scheduling.observation?.state
    : undefined
);

const canRemoveSelectedWorker = computed(() => {
  if (!isAdmin.value || !selectedWorker.value) return false;
  const state = selectedWorkerSchedulingState.value;
  return state === "cold" || state === "paused";
});

const removeWorkerDisabledHint = computed(() => {
  if (!isAdmin.value) return "仅管理员可执行离线节点移除操作。";
  const state = selectedWorkerSchedulingState.value;
  if (!state) return "尚未观测到该 Worker 的 Kernel 调度状态，请先刷新状态。";
  if (state === "hot-score-overdue" || state === "held-hot" || state === "recovery") {
    return "当前节点仍处于活跃或恢复状态，请先由 Worker 控制方断开连接或迁移后再移除。";
  }
  if (state === "missing") return "该 Worker 已不存在于 Kernel Score 中。";
  return "";
});

async function confirmRemoveOfflineWorker(): Promise<void> {
  const target = selectedWorker.value;
  if (!target || !canRemoveSelectedWorker.value || removeWorkerSubmitting.value) return;
  removeWorkerError.value = "";
  removeWorkerSubmitting.value = true;
  try {
    const caller = consoleIdentity.requireCaller();
    await groupManagementSource.value.deleteOfflineWorker(
      caller,
      target.workerGroupId,
      target.workerId
    );
    removeWorkerConfirmOpen.value = false;
    await refreshSample();
  } catch (cause) {
    removeWorkerError.value =
      cause instanceof Error ? cause.message : "移除离线 Worker 失败";
  } finally {
    removeWorkerSubmitting.value = false;
  }
}

function groupDisplayName(workerGroupId: string): string {
  if (workerGroupId === "scenario-phone-number-workers") {
    return "Phone Number";
  }
  if (workerGroupId === "scenario-string-utils-workers") {
    return "String Utils";
  }
  return workerGroupId
    .replace(/^scenario-/, "")
    .replace(/-workers$/, "")
    .split("-")
    .map((part) => part.charAt(0).toLocaleUpperCase() + part.slice(1))
    .join(" ");
}

function sampleCount(workerGroupId: string): number | undefined {
  return store.samples[workerGroupId]?.sample?.sampledCount;
}

function compactJson(value: Record<string, JsonValue>): string {
  return Object.keys(value).length === 0 ? "—" : JSON.stringify(value);
}

function formattedTime(value?: string, emptyValue = "尚未采样"): string {
  if (value === undefined) {
    return emptyValue;
  }
  return new Intl.DateTimeFormat("zh-CN", {
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false
  }).format(new Date(value));
}

function statusEntry(worker: WorkerView): WorkerStatusEntry {
  return workerStatus.status(worker);
}

function networkPresentation(worker: WorkerView): WorkerStatusPresentation | undefined {
  const observation = statusEntry(worker).network.observation;
  return observation === undefined ? undefined : presentNetworkState(observation.state);
}

function schedulingPresentation(
  worker: WorkerView
): WorkerStatusPresentation | undefined {
  const observation = statusEntry(worker).scheduling.observation;
  return observation === undefined
    ? undefined
    : presentSchedulingState(observation.state);
}

type StatusAxis =
  | WorkerStatusAxis<WorkerNetworkObservation>
  | WorkerStatusAxis<WorkerSchedulingObservation>;

function axisLabel(axis: StatusAxis, presentation?: WorkerStatusPresentation): string {
  return presentStatusAxis(axis, presentation).label;
}

function axisTone(
  axis: StatusAxis,
  presentation?: WorkerStatusPresentation
): WorkerStatusTagTone {
  return presentStatusAxis(axis, presentation).tone;
}

function axisAuxiliary(axis: StatusAxis): string | undefined {
  return presentStatusAxis(axis).auxiliary;
}

function metricValue(value: number, observed: number): string {
  return observed === 0 && activeWorkers.value.length > 0
    ? "—"
    : `${value} / ${observed}`;
}
</script>

<template>
  <section class="worker-page" data-testid="worker-runtime-page">
    <p v-if="requestedError" role="alert">
      {{ requestedError }} <el-button @click="initializePage">重试</el-button>
    </p>
    <p v-if="requestedGroup">
      按已知 Group ID 观察：{{ requestedGroup }}；该入口不依赖随机 Group 样本。
    </p>
    <template v-if="!requestedError">
      <header class="worker-page__heading">
        <div>
          <p class="worker-page__eyebrow">RUNTIME / WORKERS</p>
          <h1>Worker Runtime</h1>
          <p>Worker 声明样本、Adapter Network 与 Kernel Worker Score 观测</p>
        </div>
        <div class="worker-page__heading-actions">
          <span class="generated-at" data-testid="generated-at">
            Group
            {{ formattedTime(store.workerGroupPreviewState.preview?.generatedAt) }} ·
            Worker {{ formattedTime(store.activeSample?.generatedAt) }}
          </span>
          <el-button
            :icon="Collection"
            :loading="isGroupRefreshing"
            :disabled="!canRefreshGroups"
            data-testid="refresh-groups-button"
            @click="refreshGroups"
          >
            刷新 Group 样本
          </el-button>
          <label>
            采样上限
            <el-input
              v-model.number="store.workerSampleLimit"
              :min="1"
              :max="1000"
              type="number"
              :step="1"
              style="width: 140px"
              aria-label="Worker 采样上限"
              @change="
                store.workerSampleLimit = Math.min(
                  1000,
                  Math.max(1, Math.round(Number(store.workerSampleLimit) || 100))
                )
              "
            />
          </label>
          <el-button
            type="primary"
            :icon="RefreshRight"
            :loading="isRefreshing"
            :disabled="!canRefreshSample"
            data-testid="refresh-button"
            @click="refreshSample"
          >
            刷新 Worker 样本
          </el-button>
        </div>
      </header>

      <div class="metric-grid" aria-label="Worker 样本与状态指标">
        <MetricCard
          label="Group 样本"
          :value="store.workerGroupPreviewState.preview?.sampledCount ?? '—'"
          :hint="`${store.workerGroupPreviewState.preview?.returnedCount ?? 0} valid · ${store.workerGroupPreviewState.preview?.unreadableCount ?? 0} unreadable`"
          :icon="Collection"
          tone="primary"
          test-id="metric-group-sample"
        />
        <MetricCard
          label="当前样本"
          :value="store.activeSample?.sampledCount ?? '—'"
          hint="one random read"
          :icon="DataAnalysis"
          tone="info"
          test-id="metric-current-sample"
        />
        <MetricCard
          label="Network Connected"
          :value="metricValue(networkSummary.connected, networkSummary.observed)"
          :hint="networkIsMock ? 'MOCK observed' : 'Adapter observed'"
          :icon="Connection"
          tone="success"
          test-id="metric-network-connected"
        />
        <MetricCard
          label="HOT Score Overdue"
          :value="
            metricValue(schedulingSummary.hotScoreOverdue, schedulingSummary.observed)
          "
          :hint="schedulingIsMock ? 'MOCK observed' : 'Kernel observed'"
          :icon="TrendCharts"
          tone="warning"
          test-id="metric-hot-score-overdue"
        />
      </div>

      <el-alert class="runtime-semantics" type="info" :closable="false" show-icon>
        <template #title>
          <strong>双轴语义：</strong>
          Adapter Network 与 Kernel Worker Score 是独立观测，connected ≠ bound ≠
          schedulable ≠ executing。Adapter Network
          {{ networkIsMock ? "为显式 MOCK" : "来自 Adapter Route 语义投影" }}；Kernel
          Scheduling
          {{ schedulingIsMock ? "为显式 MOCK" : "来自 Kernel 语义投影" }}，前端不解析
          raw Score。
        </template>
      </el-alert>

      <section class="worker-panel" aria-label="Worker 样本">
        <div
          v-if="
            store.workerGroupPreviewState.status === 'loading' &&
            store.workerGroupPreviewState.preview === undefined
          "
          class="panel-state"
          data-testid="group-loading"
        >
          <el-icon class="is-loading"><RefreshRight /></el-icon>
          正在随机采样 WorkerGroup…
        </div>

        <div
          v-else-if="
            store.workerGroupPreviewState.status === 'error' &&
            store.workerGroupPreviewState.preview === undefined
          "
          class="panel-state panel-state--error"
          data-testid="group-error"
        >
          <el-icon><Warning /></el-icon>
          <div>
            <strong>{{ store.workerGroupPreviewState.error?.title }}</strong>
            <p>{{ store.workerGroupPreviewState.error?.message }}</p>
            <small v-if="store.workerGroupPreviewState.error?.requestId">
              Request ID: {{ store.workerGroupPreviewState.error.requestId }}
            </small>
          </div>
          <el-button @click="initializePage">重新采样 Group</el-button>
        </div>

        <template v-else>
          <el-alert
            v-if="store.workerGroupPreviewState.stale"
            class="stale-sample-alert"
            type="warning"
            :closable="false"
            show-icon
            data-testid="stale-group-sample"
          >
            <template #title>
              Group 刷新失败，仍显示上一次内存样本；该 Group 样本已标记为陈旧。
              <span v-if="store.workerGroupPreviewState.error?.requestId">
                Request ID: {{ store.workerGroupPreviewState.error.requestId }}
              </span>
            </template>
          </el-alert>

          <div class="worker-group-tabs" role="tablist" aria-label="WorkerGroup">
            <button
              v-for="workerGroupId in store.workerGroupIds"
              :key="workerGroupId"
              type="button"
              class="worker-group-tab"
              :class="{
                'worker-group-tab--active': store.activeWorkerGroupId === workerGroupId
              }"
              role="tab"
              :aria-selected="store.activeWorkerGroupId === workerGroupId"
              :data-testid="`group-tab-${workerGroupId}`"
              @click="selectGroup(workerGroupId)"
            >
              <span>
                <strong>{{ groupDisplayName(workerGroupId) }}</strong>
                <small>{{ workerGroupId }}</small>
              </span>
              <em v-if="sampleCount(workerGroupId) !== undefined">
                {{ sampleCount(workerGroupId) }}
              </em>
            </button>
          </div>

          <div
            v-if="store.workerGroupIds.length === 0"
            class="panel-state"
            data-testid="empty-group-sample"
          >
            <el-icon><InfoFilled /></el-icon>
            <div>
              <strong>当前 WorkerGroup 样本为空</strong>
              <p>Owner 成功返回空样本；这不是完整目录或 WorkerGroup 不存在的证明。</p>
            </div>
          </div>

          <template v-else-if="store.activeGroup">
            <router-link
              :to="{
                path: '/runtime/workers',
                query: { view: 'bindings', group: store.activeGroup.workerGroupId }
              }"
              >查看此 Group 的资源绑定</router-link
            >
            <div v-if="showProvider" class="provider-filter">
              <strong>供给用户</strong>
              <el-select
                :model-value="selectedOwner || undefined"
                placeholder="全部供给用户"
                clearable
                filterable
                aria-label="供给用户"
                data-testid="provider-user-filter"
                @visible-change="
                  (open: boolean) => open && consoleIdentity.loadDirectory()
                "
                @change="selectOwner"
              >
                <el-option
                  v-for="option in options"
                  :key="option.value"
                  :label="option.label"
                  :value="option.value"
                >
                  {{ option.label }} · {{ option.count }}
                </el-option>
              </el-select>
              <span>当前样本 · {{ confirmedCount }} 个已确认供给用户</span>
              <span v-if="unknownCount" role="status" class="owner-warning"
                >{{ unknownCount }} 个 Worker 的归属暂时无法确认</span
              >
            </div>
            <div class="worker-toolbar">
              <el-input
                v-model="searchText"
                clearable
                :prefix-icon="Search"
                :placeholder="
                  showProvider
                    ? '搜索 Worker ID、供给用户或属性'
                    : '筛选当前样本 Worker ID / 属性'
                "
                aria-label="筛选当前样本"
              />
              <div class="worker-toolbar__actions">
                <span>
                  当前筛选 <strong>{{ filteredWorkers.length }}</strong> /
                  {{ store.activeSample?.returnedCount ?? 0 }}
                </span>
                <el-button
                  :icon="Connection"
                  :loading="isStatusRefreshing"
                  :disabled="activeWorkers.length === 0"
                  data-testid="refresh-status-button"
                  @click="refreshCurrentStatus"
                >
                  刷新状态
                </el-button>
                <el-tag
                  effect="plain"
                  :type="networkIsMock ? 'warning' : 'success'"
                  size="small"
                >
                  NETWORK {{ networkIsMock ? "MOCK" : "LIVE" }}
                </el-tag>
                <el-tag
                  v-if="!schedulingIsMock"
                  effect="plain"
                  type="success"
                  size="small"
                >
                  SCHEDULING LIVE
                </el-tag>
              </div>
            </div>

            <div class="active-group-context">
              <span>
                <Tickets aria-hidden="true" />
                {{ groupDisplayName(store.activeGroup.workerGroupId) }}
              </span>
              <el-tag
                v-for="eventCode in store.activeGroup.eventCodes"
                :key="eventCode"
                size="small"
                effect="plain"
              >
                {{ eventCode }}
              </el-tag>
            </div>

            <el-alert
              v-if="store.activeSampleState?.stale"
              class="stale-sample-alert"
              type="warning"
              :closable="false"
              show-icon
              data-testid="stale-sample"
            >
              <template #title>
                刷新失败，仍显示上一次内存样本；该样本已标记为陈旧。
                <span v-if="store.activeSampleState.error?.requestId">
                  Request ID: {{ store.activeSampleState.error.requestId }}
                </span>
              </template>
            </el-alert>

            <div
              v-if="store.activeSampleState?.status === 'error' && !store.activeSample"
              class="panel-state panel-state--error panel-state--sample"
              data-testid="sample-error"
            >
              <el-icon><Warning /></el-icon>
              <div>
                <strong>{{ store.activeSampleState.error?.title }}</strong>
                <p>{{ store.activeSampleState.error?.message }}</p>
                <small v-if="store.activeSampleState.error?.requestId">
                  Request ID: {{ store.activeSampleState.error.requestId }}
                </small>
              </div>
            </div>

            <div
              v-else-if="isInitialSampleLoading"
              class="panel-state panel-state--sample"
              data-testid="sample-loading"
            >
              <el-icon class="is-loading"><RefreshRight /></el-icon>
              正在随机采样当前 WorkerGroup…
            </div>

            <div
              v-else-if="store.activeSample?.sampledCount === 0"
              class="panel-state panel-state--sample"
              data-testid="empty-sample"
            >
              <el-icon><InfoFilled /></el-icon>
              <div>
                <strong>{{ selectedOwner ? emptyHint : "当前随机样本为空" }}</strong>
                <p>当前 Group 本次读取没有返回 Worker。</p>
              </div>
            </div>

            <div
              v-else-if="store.activeSample && filteredWorkers.length === 0"
              class="panel-state panel-state--sample"
              data-testid="filtered-empty"
            >
              <el-icon><Search /></el-icon>
              {{ emptyHint }}
            </div>

            <template v-else-if="store.activeSample">
              <div class="worker-table-wrap">
                <el-table
                  :data="filteredWorkers"
                  row-key="workerId"
                  class="worker-table"
                  data-testid="worker-table"
                >
                  <el-table-column prop="workerId" label="WORKER ID" min-width="238">
                    <template #default="{ row }"
                      ><code>{{ row.workerId }}</code></template
                    >
                  </el-table-column>
                  <el-table-column v-if="showProvider" label="供给用户" min-width="168">
                    <template #default="{ row }">
                      <span class="provider-cell">{{
                        ownerLabel(row, providerNames)
                      }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column
                    prop="endpointManagerId"
                    label="接入点 / ENDPOINT MANAGER"
                    min-width="180"
                  />
                  <el-table-column
                    :label="
                      networkIsMock ? 'ADAPTER NETWORK · MOCK' : 'ADAPTER NETWORK'
                    "
                    min-width="185"
                  >
                    <template #default="{ row }">
                      <div class="worker-status-cell">
                        <el-tag
                          :type="
                            axisTone(statusEntry(row).network, networkPresentation(row))
                          "
                          effect="light"
                          size="small"
                        >
                          {{
                            axisLabel(
                              statusEntry(row).network,
                              networkPresentation(row)
                            )
                          }}
                        </el-tag>
                        <small v-if="axisAuxiliary(statusEntry(row).network)">
                          {{ axisAuxiliary(statusEntry(row).network) }}
                        </small>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column
                    :label="
                      schedulingIsMock
                        ? 'KERNEL WORKER SCORE · MOCK'
                        : 'KERNEL WORKER SCORE'
                    "
                    min-width="195"
                  >
                    <template #default="{ row }">
                      <div class="worker-status-cell">
                        <el-tag
                          :type="
                            axisTone(
                              statusEntry(row).scheduling,
                              schedulingPresentation(row)
                            )
                          "
                          effect="light"
                          size="small"
                        >
                          {{
                            axisLabel(
                              statusEntry(row).scheduling,
                              schedulingPresentation(row)
                            )
                          }}
                        </el-tag>
                        <small v-if="axisAuxiliary(statusEntry(row).scheduling)">
                          {{ axisAuxiliary(statusEntry(row).scheduling) }}
                        </small>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column label="WORKER PROPERTIES" min-width="220">
                    <template #default="{ row }">
                      <span class="attribute-preview">{{
                        compactJson(row.workerProperties)
                      }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column width="138" align="right">
                    <template #default="{ row }">
                      <div class="worker-row-actions">
                        <el-button
                          link
                          type="primary"
                          :aria-label="`查看 ${row.workerId} 详情`"
                          @click="openDetails(row)"
                        >
                          详情
                        </el-button>
                        <el-button
                          v-if="platform"
                          link
                          type="warning"
                          :aria-label="`调试 ${row.workerId}`"
                          @click="openDetails(row, 'debug')"
                        >
                          调试
                        </el-button>
                      </div>
                    </template>
                  </el-table-column>
                </el-table>
              </div>

              <div class="worker-mobile-list" data-testid="worker-mobile-list">
                <article
                  v-for="worker in filteredWorkers"
                  :key="worker.workerId"
                  class="worker-mobile-card"
                >
                  <div class="worker-mobile-card__heading">
                    <code>{{ worker.workerId }}</code>
                    <div class="worker-row-actions">
                      <el-button link type="primary" @click="openDetails(worker)">
                        详情
                      </el-button>
                      <el-button
                        v-if="platform"
                        link
                        type="warning"
                        @click="openDetails(worker, 'debug')"
                      >
                        调试
                      </el-button>
                    </div>
                  </div>
                  <dl>
                    <div>
                      <dt>Endpoint</dt>
                      <dd>{{ worker.endpointManagerId }}</dd>
                    </div>
                    <div v-if="showProvider">
                      <dt>供给用户</dt>
                      <dd>{{ ownerLabel(worker, providerNames) }}</dd>
                    </div>
                    <div>
                      <dt>Network</dt>
                      <dd>
                        {{
                          axisLabel(
                            statusEntry(worker).network,
                            networkPresentation(worker)
                          )
                        }}
                      </dd>
                    </div>
                    <div>
                      <dt>Scheduling</dt>
                      <dd>
                        {{
                          axisLabel(
                            statusEntry(worker).scheduling,
                            schedulingPresentation(worker)
                          )
                        }}
                      </dd>
                    </div>
                    <div>
                      <dt>Properties</dt>
                      <dd>{{ compactJson(worker.workerProperties) }}</dd>
                    </div>
                  </dl>
                </article>
              </div>

              <footer class="sample-footnote">
                当前筛选 {{ filteredWorkers.length }} / 有效描述符
                {{ store.activeSample.returnedCount }}；不可读描述符
                {{ store.activeSample.unreadableCount }}。Group 与 Worker
                都是非稳定随机预览； 本页没有 cursor、总数或下一页。
              </footer>
            </template>
          </template>
        </template>
      </section>

      <el-drawer
        v-model="detailsOpen"
        class="worker-detail-drawer"
        size="min(680px, 100%)"
        destroy-on-close
        @closed="selectedWorker = undefined"
      >
        <template #header>
          <div v-if="selectedWorker" class="worker-drawer-heading">
            <span>WORKER OBSERVATION</span>
            <strong>{{ selectedWorker.workerId }}</strong>
          </div>
        </template>
        <el-tabs
          v-if="selectedWorker"
          v-model="detailTab"
          class="worker-detail-tabs"
          data-testid="worker-detail"
        >
          <el-tab-pane label="Overview" name="overview">
            <div class="worker-detail">
              <section>
                <h2>Identity</h2>
                <dl class="worker-detail__identity">
                  <div>
                    <dt>Worker ID</dt>
                    <dd>{{ selectedWorker.workerId }}</dd>
                  </div>
                  <div>
                    <dt>WorkerGroup</dt>
                    <dd>{{ selectedWorker.workerGroupId }}</dd>
                  </div>
                  <div>
                    <dt>Endpoint Manager</dt>
                    <dd>{{ selectedWorker.endpointManagerId }}</dd>
                  </div>
                  <div v-if="showProvider">
                    <dt>供给用户</dt>
                    <dd>
                      {{ ownerLabel(selectedWorker, providerNames) }}
                      <el-button
                        v-if="selectedWorker.providerUserId"
                        link
                        type="primary"
                        @click="copyProvider"
                        >{{ copyStatus || "复制 ID" }}</el-button
                      >
                      <small
                        >供给归属来自平台注册记录。连接、调度及业务资格独立核验。</small
                      >
                    </dd>
                  </div>
                </dl>
              </section>

              <section class="worker-status-detail">
                <div class="worker-status-detail__heading">
                  <div>
                    <h2>Adapter Network</h2>
                    <p>Adapter Route 的独立观测投影</p>
                  </div>
                  <el-tag
                    effect="plain"
                    :type="networkIsMock ? 'warning' : 'success'"
                    size="small"
                  >
                    {{ networkIsMock ? "MOCK" : "LIVE" }}
                  </el-tag>
                </div>
                <div class="worker-status-card">
                  <div class="worker-status-card__state">
                    <el-tag
                      :type="
                        axisTone(
                          statusEntry(selectedWorker).network,
                          networkPresentation(selectedWorker)
                        )
                      "
                      effect="light"
                    >
                      {{
                        axisLabel(
                          statusEntry(selectedWorker).network,
                          networkPresentation(selectedWorker)
                        )
                      }}
                    </el-tag>
                    <div>
                      <strong>Network State</strong>
                      <small>{{
                        networkPresentation(selectedWorker)?.description ??
                        "尚无可展示的 Adapter Network 观测。"
                      }}</small>
                    </div>
                  </div>
                  <dl>
                    <div>
                      <dt>Endpoint Manager</dt>
                      <dd>{{ selectedWorker.endpointManagerId }}</dd>
                    </div>
                    <div>
                      <dt>Read At</dt>
                      <dd>
                        {{
                          formattedTime(
                            statusEntry(selectedWorker).network.observation?.readAt,
                            "尚未观测"
                          )
                        }}
                      </dd>
                    </div>
                    <div v-if="axisAuxiliary(statusEntry(selectedWorker).network)">
                      <dt>Observation</dt>
                      <dd>{{ axisAuxiliary(statusEntry(selectedWorker).network) }}</dd>
                    </div>
                  </dl>
                </div>
              </section>

              <section class="worker-status-detail">
                <div class="worker-status-detail__heading">
                  <div>
                    <h2>Kernel Worker Score</h2>
                    <p>Worker Score 的语义化投影，不暴露 raw Score</p>
                  </div>
                  <el-tag
                    effect="plain"
                    :type="schedulingIsMock ? 'warning' : 'success'"
                    size="small"
                  >
                    {{ schedulingIsMock ? "MOCK" : "LIVE" }}
                  </el-tag>
                </div>
                <div class="worker-status-card">
                  <div class="worker-status-card__state">
                    <el-tag
                      :type="
                        axisTone(
                          statusEntry(selectedWorker).scheduling,
                          schedulingPresentation(selectedWorker)
                        )
                      "
                      effect="light"
                    >
                      {{
                        axisLabel(
                          statusEntry(selectedWorker).scheduling,
                          schedulingPresentation(selectedWorker)
                        )
                      }}
                    </el-tag>
                    <div>
                      <strong>Scheduling State</strong>
                      <small>{{
                        schedulingPresentation(selectedWorker)?.description ??
                        "尚无可展示的 Kernel Worker Score 观测。"
                      }}</small>
                    </div>
                  </div>
                  <dl>
                    <div>
                      <dt>Read At</dt>
                      <dd>
                        {{
                          formattedTime(
                            statusEntry(selectedWorker).scheduling.observation?.readAt,
                            "尚未观测"
                          )
                        }}
                      </dd>
                    </div>
                    <div v-if="axisAuxiliary(statusEntry(selectedWorker).scheduling)">
                      <dt>Observation</dt>
                      <dd>
                        {{ axisAuxiliary(statusEntry(selectedWorker).scheduling) }}
                      </dd>
                    </div>
                  </dl>
                </div>
              </section>

              <el-button
                class="worker-status-refresh"
                :icon="RefreshRight"
                :loading="workerStatus.isLoading([selectedWorker])"
                @click="refreshSelectedWorkerStatus"
              >
                刷新该 Worker 状态
              </el-button>

              <section>
                <h2>Worker properties</h2>
                <JsonBlock :value="selectedWorker.workerProperties" />
              </section>
              <section>
                <h2>Platform properties</h2>
                <JsonBlock :value="selectedWorker.platformProperties" />
              </section>
              <section
                v-if="platform"
                class="worker-offline-removal"
                data-testid="worker-offline-removal"
              >
                <h2>离线节点清理</h2>
                <p class="worker-offline-removal__desc">
                  仅当节点处于离线（COLD / 离线暂停）状态时可移除其 Runtime
                  记录（Score、Binding、接入控制与 Matching 索引）；保留 Identity
                  映射以支持设备未来以原 ID 重连。
                </p>
                <el-button
                  type="danger"
                  plain
                  :disabled="!canRemoveSelectedWorker"
                  data-testid="open-remove-offline-worker"
                  @click="
                    removeWorkerError = '';
                    removeWorkerConfirmOpen = true;
                  "
                >
                  移除离线节点
                </el-button>
                <p
                  v-if="!canRemoveSelectedWorker && removeWorkerDisabledHint"
                  class="worker-offline-removal__hint"
                >
                  {{ removeWorkerDisabledHint }}
                </p>
              </section>

              <el-alert type="info" :closable="false" show-icon>
                <template #title>
                  Connected 不证明 Binding、Schedulable 或 Executing；HOT Held
                  不证明Worker 正在执行；HOT Score Overdue也不包含当前Kernel
                  epoch或匹配策略结论。
                </template>
              </el-alert>
            </div>
          </el-tab-pane>
          <el-tab-pane v-if="platform" label="Direct Debug" name="debug">
            <WorkerDirectDebug
              :worker="selectedWorker"
              :event-codes="store.activeGroup?.eventCodes ?? []"
            />
          </el-tab-pane>
          <el-tab-pane v-if="isAdmin" label="接入控制" name="connection-control">
            <WorkerConnectionControl
              v-if="detailTab === 'connection-control'"
              :key="
                JSON.stringify([selectedWorker.workerGroupId, selectedWorker.workerId])
              "
              :worker-group-id="selectedWorker.workerGroupId"
              :worker-id="selectedWorker.workerId"
            />
          </el-tab-pane>
        </el-tabs>
      </el-drawer>

      <el-dialog
        v-model="removeWorkerConfirmOpen"
        title="确认移除离线 Worker"
        width="480px"
        destroy-on-close
      >
        <div v-if="selectedWorker" class="worker-remove-dialog">
          <p>
            即将从 <code>{{ selectedWorker.workerGroupId }}</code> 移除离线节点
            <code>{{ selectedWorker.workerId }}</code> 的 Runtime 状态。
          </p>
          <p>
            提交时服务端将原子校验该节点非活跃状态；若节点期间重新上线将被安全拦截。
          </p>
          <p v-if="removeWorkerError" class="worker-remove-dialog__error" role="alert">
            {{ removeWorkerError }}
          </p>
        </div>
        <template #footer>
          <el-button
            :disabled="removeWorkerSubmitting"
            @click="removeWorkerConfirmOpen = false"
          >
            取消
          </el-button>
          <el-button
            type="danger"
            :loading="removeWorkerSubmitting"
            data-testid="confirm-remove-offline-worker"
            @click="confirmRemoveOfflineWorker"
          >
            确认移除节点
          </el-button>
        </template>
      </el-dialog>
    </template>
  </section>
</template>

<style scoped>
.provider-filter {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 12px 14px 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
.provider-filter strong,
.provider-cell {
  color: var(--el-text-color-primary);
  overflow-wrap: anywhere;
}
.provider-filter .el-select {
  width: min(260px, 100%);
}
.owner-warning {
  color: var(--el-color-warning-dark-2);
}
.worker-detail__identity small {
  display: block;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
}

.worker-offline-removal {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-extra-light);
}
.worker-offline-removal h2 {
  margin: 0;
}
.worker-offline-removal__desc,
.worker-offline-removal__hint {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
.worker-remove-dialog p {
  margin: 0 0 10px;
  line-height: 1.5;
}
.worker-remove-dialog__error {
  color: var(--el-color-danger);
}
</style>
