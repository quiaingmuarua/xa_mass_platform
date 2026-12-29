<script setup lang="ts">
import {
  computed,
  nextTick,
  onBeforeUnmount,
  reactive,
  ref,
  shallowRef,
  watch
} from "vue";
import { useRouter } from "vue-router";
import { z } from "zod";
import { CopyDocument, Download, Refresh, Search } from "@element-plus/icons-vue";
import { ElDrawer, ElTabPane, ElTabs } from "element-plus";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/tabs/style/css";
import "element-plus/es/components/tab-pane/style/css";
import { canAccessTask, canUseConsole } from "@/access-policy";
import TaskRetentionNotice from "@/components/TaskRetentionNotice.vue";
import {
  captureTaskCaller,
  consoleIdentity,
  identityLabel,
  useDirectoryNames
} from "@/console-identity";
import { TaskApiError } from "@/task-caller";
import { matchesRuntime } from "@/task-history/navigation";
import type { HistoryEntry, TaskHistorySource } from "@/task-history/source";
import { ProjectRequestError } from "@/task-management/projects";
import { copyText } from "@/task-workbench/helpers";
import BatchCheckDiagnostics from "./BatchCheckDiagnostics.vue";
import { savedTaskConfiguration } from "./configuration";
import ConfigurationRows from "./ConfigurationRows.vue";
import { archiveHistoryId, historyEntryToCheckTask } from "./history";
import type { ImportSnapshot } from "./import-model";
import ImportSummary from "./ImportSummary.vue";
import {
  checkLabel,
  countryLabel,
  resultSchema,
  seedTypeLabel,
  type Catalog,
  type CheckDetail,
  type CheckResult,
  type CheckTask
} from "./model";
import type { BatchCheckTaskSource } from "./task-source";
import TaskActions from "./TaskActions.vue";
import TaskProgress from "./TaskProgress.vue";
import TaskStatus from "./TaskStatus.vue";
import {
  checkCondition,
  downloadBlob,
  filterResults,
  quantity,
  resultDescription,
  resultKind,
  resultLabels,
  taskStage,
  timestamp,
  type ResultFilter,
  type TaskAction,
  type TaskActivity
} from "./workbench";

const router = useRouter();
const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();
const canConfigure = canUseConsole(identity, "batch-checks.configuration");
const canDiagnose = canUseConsole(identity, "batch-checks.diagnostics");
const canDemonstrate = canUseConsole(identity, "demo.control");
const canReadRuntime = canUseConsole(identity, "runtime.view");

const props = defineProps<{
  source: BatchCheckTaskSource;
  historySource?: TaskHistorySource;
  catalog?: Catalog;
  taskId?: string;
  historyId?: string;
  actionBusy: boolean;
  submissionBusy: boolean;
  actionError: string;
  notice: string;
}>();
const emit = defineEmits<{
  close: [];
  closed: [];
  dismissNotice: [];
  action: [task: CheckTask, action: TaskAction, trigger?: HTMLElement];
  demo: [action: "advance" | "complete" | "late"];
  loaded: [task: CheckTask | undefined, stale: boolean];
  configuration: [];
}>();

const isOpen = computed(() => !!props.taskId || !!props.historyId);
const archiveOnlyMode = computed(() => !props.taskId && !!props.historyId);

const detail = shallowRef<CheckDetail>();
useDirectoryNames(
  () => !!detail.value?.task.userId && detail.value.task.userId !== identity.userId
);
const historyEntry = shallowRef<HistoryEntry>();
const configuration = computed(() =>
  detail.value
    ? savedTaskConfiguration(detail.value.task, props.source.mode)
    : undefined
);

const busy = ref(false);
const error = ref("");
const readAt = ref(0);
const heading = ref<HTMLElement>();
const activeTab = ref<"results" | "config" | "diagnostics">("results");
const query = ref("");
const filter = ref<ResultFilter>("all");
const importOpen = ref(false);
const activityOpen = ref(false);
const imported = shallowRef<ImportSnapshot>();
const activities = shallowRef<TaskActivity[]>([]);
const auxiliary = reactive({
  import: { busy: false, error: "", loaded: false },
  activity: { busy: false, error: "", loaded: false }
});
const archivePreview = reactive({
  rows: [] as CheckResult[],
  truncated: false,
  busy: false,
  error: "",
  loaded: false,
  readAt: 0
});
const rawDownload = reactive({ busy: false, error: "" });
const runtimeJump = reactive({ busy: false, message: "" });

type Auxiliary = keyof typeof auxiliary;
let generation = 0;
let navigation = 0;
let archiveGeneration = 0;
let disposed = false;
const auxiliaryGeneration = { import: 0, activity: 0 };

const activeArchiveId = computed(
  () => props.historyId || archiveHistoryId(detail.value?.task)
);
const showingArchivedResults = computed(
  () => !!activeArchiveId.value && !!props.historySource
);
const archiveUnavailable = computed(
  () => !!activeArchiveId.value && !props.historySource
);

const preview = computed(() =>
  detail.value && !archiveOnlyMode.value
    ? (props.source.previewState?.(caller, detail.value.task.taskId) ?? {})
    : {}
);
const stage = computed(() => (detail.value ? taskStage(detail.value.task) : "unknown"));

const resultPreview = computed<CheckResult[]>(() =>
  showingArchivedResults.value
    ? archivePreview.rows.slice(0, 100)
    : (detail.value?.results.slice(0, 100) ?? [])
);

const resultCounts = computed(() => {
  const counts: Record<ResultFilter, number> = {
    all: resultPreview.value.length,
    matched: 0,
    unmatched: 0,
    error: 0
  };
  for (const row of resultPreview.value) {
    counts[resultKind(row)]++;
  }
  return counts;
});

const rows = computed(() =>
  filterResults(resultPreview.value, query.value, filter.value)
);

const truncated = computed(() =>
  showingArchivedResults.value
    ? archivePreview.truncated || archivePreview.rows.length > 100
    : !!detail.value &&
      (detail.value.resultsTruncated || detail.value.results.length > 100)
);

const diagnosticsDetail = computed<CheckDetail | undefined>(() =>
  detail.value
    ? showingArchivedResults.value
      ? {
          ...detail.value,
          results: archivePreview.rows,
          resultsTruncated: archivePreview.truncated
        }
      : detail.value
    : undefined
);

function resetArchivePreview() {
  archiveGeneration++;
  archivePreview.rows = [];
  archivePreview.truncated = false;
  archivePreview.busy = false;
  archivePreview.error = "";
  archivePreview.loaded = false;
  archivePreview.readAt = 0;
}

function invalidateAuxiliary() {
  for (const kind of ["import", "activity"] as const) {
    auxiliaryGeneration[kind]++;
    auxiliary[kind].busy = false;
    auxiliary[kind].loaded = false;
  }
}

async function loadArchivePreview(id: string) {
  if (!props.historySource || !id || disposed) return;
  const token = ++archiveGeneration;
  archivePreview.busy = true;
  archivePreview.error = "";
  try {
    const value = await props.historySource.preview(caller, id, "batch-checks");
    if (disposed || token !== archiveGeneration) return;
    archivePreview.rows = z.array(resultSchema).max(100).parse(value.results);
    archivePreview.truncated = value.truncated;
    archivePreview.loaded = true;
    archivePreview.readAt = Date.now();
  } catch (failure) {
    if (!disposed && token === archiveGeneration) {
      archivePreview.error =
        failure instanceof Error ? failure.message : "归档结果读取失败";
    }
  } finally {
    if (token === archiveGeneration) archivePreview.busy = false;
  }
}

async function readAuxiliary(kind: Auxiliary) {
  const id = props.taskId;
  if (!id || !detail.value) return;
  const token = ++auxiliaryGeneration[kind];
  const state = auxiliary[kind];
  state.busy = true;
  state.error = "";
  try {
    const value =
      kind === "import"
        ? await props.source.loadImport?.(caller, id)
        : await props.source.loadActivity?.(caller, id);
    if (disposed || token !== auxiliaryGeneration[kind] || id !== props.taskId) return;
    if (kind === "import") imported.value = value as ImportSnapshot | undefined;
    else activities.value = (value as TaskActivity[] | undefined) ?? [];
    state.loaded = true;
  } catch (failure) {
    if (!disposed && token === auxiliaryGeneration[kind] && id === props.taskId)
      state.error = failure instanceof Error ? failure.message : "信息读取失败";
  } finally {
    if (token === auxiliaryGeneration[kind]) state.busy = false;
  }
}

function toggleAuxiliary(kind: Auxiliary, event: Event) {
  const open = (event.target as HTMLDetailsElement).open;
  if (kind === "import") importOpen.value = open;
  else activityOpen.value = open;
  if (open && !auxiliary[kind].loaded && !auxiliary[kind].busy && !busy.value)
    void readAuxiliary(kind);
}

async function refresh() {
  const runtimeId = props.taskId;
  const histId = props.historyId;
  if (!runtimeId && !histId) return;
  const token = ++generation;
  invalidateAuxiliary();
  rawDownload.error = "";
  runtimeJump.message = "";
  busy.value = true;
  error.value = "";
  emit("loaded", detail.value?.task, true);

  try {
    if (runtimeId) {
      const value = await props.source.loadTask(caller, runtimeId);
      if (disposed || token !== generation || runtimeId !== props.taskId) return;
      if (!canAccessTask(identity, value.task)) {
        detail.value = undefined;
        resetArchivePreview();
        throw new Error("当前身份无法查看此任务，请返回自己的任务列表。");
      }
      const previous = detail.value?.task.state;
      if (
        !detail.value ||
        (previous === "pre_review" && value.task.state !== "pre_review")
      ) {
        importOpen.value = value.task.state === "pre_review";
        if (value.task.state === "pre_review" && !value.results.length) {
          activeTab.value = "config";
        }
      }
      detail.value = value;
      historyEntry.value = undefined;
      readAt.value = Date.now();
      emit("loaded", value.task, false);
      const releasedHistoryId = archiveHistoryId(value.task);
      if (releasedHistoryId && props.historySource) {
        void loadArchivePreview(releasedHistoryId);
      } else {
        resetArchivePreview();
      }
      if (importOpen.value) void readAuxiliary("import");
      if (activityOpen.value) void readAuxiliary("activity");
    } else if (histId) {
      if (!props.historySource) {
        throw new Error("当前实例未提供历史归档数据源，无法读取该归档快照。");
      }
      const entry = await props.historySource.get(caller, histId);
      if (disposed || token !== generation || histId !== props.historyId) return;
      if (
        entry.task.projectId !== "batch-checks" ||
        entry.task.metadata["server.inputOwner"] !== "batch-checks"
      ) {
        detail.value = undefined;
        resetArchivePreview();
        throw new Error("该归档不属于批量检查场景。");
      }
      const mapped = historyEntryToCheckTask(entry);
      if (!canAccessTask(identity, mapped)) {
        detail.value = undefined;
        resetArchivePreview();
        throw new Error("当前身份无法查看此归档任务。");
      }
      historyEntry.value = entry;
      detail.value = { task: mapped, results: [], resultsTruncated: false };
      readAt.value = Date.now();
      emit("loaded", mapped, false);
      void loadArchivePreview(histId);
    }
  } catch (failure) {
    if (
      !disposed &&
      token === generation &&
      runtimeId === props.taskId &&
      histId === props.historyId
    ) {
      if (failure instanceof TaskApiError && failure.status === 403) {
        detail.value = undefined;
        historyEntry.value = undefined;
        imported.value = undefined;
        activities.value = [];
        resetArchivePreview();
      }
      error.value = failure instanceof Error ? failure.message : "任务读取失败";
      emit("loaded", detail.value?.task, true);
    }
  } finally {
    if (token === generation) busy.value = false;
  }
}

async function downloadRawJsonl() {
  const id = activeArchiveId.value;
  if (!id || !props.historySource || rawDownload.busy) return;
  rawDownload.busy = true;
  rawDownload.error = "";
  try {
    const file = await props.historySource.export(caller, id, "raw", "all");
    if (!disposed && activeArchiveId.value === id)
      downloadBlob(file.blob, file.fileName);
  } catch (failure) {
    if (!disposed)
      rawDownload.error = failure instanceof Error ? failure.message : "原始导出失败";
  } finally {
    rawDownload.busy = false;
  }
}

async function openRuntimeRecord() {
  const entry = historyEntry.value;
  if (!canReadRuntime || !entry || !props.historySource || runtimeJump.busy) return;
  if (!entry.task.projectId || entry.createdAtMillis === null) {
    runtimeJump.message = "快照缺少创建身份，无法自动关联 Runtime。";
    return;
  }
  runtimeJump.busy = true;
  runtimeJump.message = "";
  try {
    const current = await props.historySource.runtimeTask(
      caller,
      entry.task.projectId,
      entry.taskId
    );
    if (disposed || historyEntry.value !== entry) return;
    if (!current.task) runtimeJump.message = "Runtime 记录已清理；归档快照仍可读取。";
    else if (!matchesRuntime(entry, current))
      runtimeJump.message = "当前 Runtime 创建身份与归档不同，未跳转。";
    else
      await router.push({
        path: "/batch-checks/tasks/" + encodeURIComponent(entry.taskId)
      });
  } catch (failure) {
    if (!disposed)
      runtimeJump.message =
        failure instanceof ProjectRequestError && failure.code === 12002
          ? "Runtime 记录已清理；归档快照仍可读取。"
          : "Runtime 读取失败：" +
            (failure instanceof Error ? failure.message : "未知错误");
  } finally {
    runtimeJump.busy = false;
  }
}

function focusHeading() {
  heading.value?.focus({ preventScroll: true });
}

watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      generation++;
      navigation++;
      archiveGeneration++;
      invalidateAuxiliary();
    }
  },
  { flush: "sync" }
);

watch(
  () => [props.taskId, props.historyId] as const,
  async ([runtimeId, histId]) => {
    const visit = ++navigation;
    generation++;
    invalidateAuxiliary();
    resetArchivePreview();
    emit("loaded", undefined, true);
    if (!runtimeId && !histId) {
      busy.value = false;
      return;
    }
    detail.value = undefined;
    historyEntry.value = undefined;
    imported.value = undefined;
    activities.value = [];
    importOpen.value = false;
    activityOpen.value = false;
    auxiliary.import.error = "";
    auxiliary.activity.error = "";
    query.value = "";
    filter.value = "all";
    activeTab.value = "results";
    readAt.value = 0;
    await refresh();
    await nextTick();
    if (
      !disposed &&
      visit === navigation &&
      props.taskId === runtimeId &&
      props.historyId === histId
    )
      focusHeading();
  },
  { immediate: true }
);

function closed() {
  if (isOpen.value) return;
  detail.value = undefined;
  historyEntry.value = undefined;
  emit("closed");
}

onBeforeUnmount(() => {
  disposed = true;
  generation++;
  navigation++;
  archiveGeneration++;
  invalidateAuxiliary();
});

defineExpose({ refresh, focusHeading });
</script>

<template>
  <ElDrawer
    :model-value="isOpen"
    :title="detail?.task.name || taskId || historyId || '结果预览'"
    class="checks-preview-drawer"
    size="min(780px, 100vw)"
    append-to-body
    destroy-on-close
    :close-on-click-modal="!actionBusy"
    :close-on-press-escape="!actionBusy"
    :show-close="!actionBusy"
    :before-close="() => emit('close')"
    @closed="closed"
  >
    <template #header="{ titleId }">
      <div class="checks-drawer-header">
        <h2 :id="titleId" ref="heading" tabindex="-1" class="checks-preview-title">
          {{ detail?.task.name || taskId || historyId || "结果预览" }}
        </h2>
        <div v-if="detail" class="checks-drawer-id-row">
          <code class="checks-task-id">{{ detail.task.taskId }}</code>
          <button
            type="button"
            class="checks-copy-btn"
            aria-label="复制任务编号"
            title="复制 Task ID"
            @click="copyText(detail.task.taskId, '已复制 Task ID')"
          >
            <CopyDocument />
          </button>
          <span
            class="checks-source-pill"
            :class="
              showingArchivedResults || archiveUnavailable ? 'is-archive' : 'is-runtime'
            "
          >
            {{
              showingArchivedResults
                ? "已归档历史快照"
                : archiveUnavailable
                  ? "结果已归档"
                  : "实时运行快照"
            }}
          </span>
        </div>
      </div>
    </template>

    <div class="checks-preview-content">
      <div v-if="!detail" class="checks-empty">
        <h3>{{ busy ? "正在读取任务…" : "暂时无法读取任务" }}</h3>
        <p v-if="error" role="alert" class="checks-error">{{ error }}</p>
        <el-button v-if="!busy" @click="refresh">重新读取</el-button>
      </div>

      <template v-else>
        <section class="checks-drawer-summary checks-preview-meta">
          <div class="checks-drawer-summary__top">
            <div class="checks-title-line">
              <TaskStatus :task="detail.task" :preview="preview" />
              <span class="checks-summary-cap">
                {{ seedTypeLabel(detail.task.seedType) }} ·
                {{ detail.task.checkLabel ?? checkLabel(detail.task.checkId, catalog)
                }}{{
                  detail.task.country ? " · " + countryLabel(detail.task.country) : ""
                }}
              </span>
            </div>
            <div class="checks-actions">
              <el-button
                size="small"
                :icon="Refresh"
                :loading="busy"
                :disabled="actionBusy"
                @click="refresh"
              >
                刷新
              </el-button>
              <el-button
                v-if="archiveOnlyMode"
                size="small"
                type="primary"
                :icon="Download"
                :disabled="actionBusy || busy || !!error"
                @click="
                  emit(
                    'action',
                    detail.task,
                    'export',
                    $event.currentTarget as HTMLElement
                  )
                "
              >
                导出结果
              </el-button>
              <TaskActions
                v-else
                :task="detail.task"
                :source="source"
                :history-source="historySource"
                hide-preview
                :blocked="actionBusy || submissionBusy || busy || !!error"
                @action="
                  (action, trigger) => emit('action', detail!.task, action, trigger)
                "
              />
            </div>
          </div>

          <TaskProgress v-if="stage !== 'pre_review'" :task="detail.task" detailed />
          <p v-else class="checks-hint">
            共 <strong>{{ quantity(detail.task.totalCount) }}</strong> 个执行项 ·
            等待核对并启动。请确认检查能力和执行项数量后点击“核对并启动”。
          </p>

          <div class="checks-summary-meta">
            <span>创建者 {{ identityLabel(detail.task.userId) }}</span>
            <span>创建 {{ timestamp(detail.task.createdAtMillis) }}</span>
            <span v-if="detail.task.retention?.terminatedAtMillis">
              终止 {{ timestamp(detail.task.retention.terminatedAtMillis) }}
            </span>
            <span v-if="detail.task.retention?.historyExpiresAtMillis">
              归档保留至 {{ timestamp(detail.task.retention.historyExpiresAtMillis) }}
            </span>
            <span>读取 {{ timestamp(readAt) }}</span>
          </div>
        </section>

        <p v-if="error" class="checks-error" role="alert">
          当前显示上次快照，状态变更已禁用。{{ error }}
        </p>
        <p v-if="actionError" class="checks-error" role="alert">{{ actionError }}</p>
        <div v-if="notice" class="checks-notice" role="status">
          <span>{{ notice }}</span>
          <button
            class="checks-link"
            aria-label="关闭操作提示"
            @click="emit('dismissNotice')"
          >
            关闭
          </button>
        </div>

        <ElTabs v-model="activeTab" class="checks-drawer-tabs">
          <ElTabPane label="结果预览" name="results">
            <div class="checks-drawer-pane">
              <div
                v-if="showingArchivedResults"
                class="checks-archive-banner"
                role="status"
              >
                <span class="checks-source-pill is-archive">已归档历史快照</span>
                <span>
                  结果来自 <code>{{ activeArchiveId }}</code> 只读归档，完整 CSV
                  导出不受 100 条预览上限影响。
                </span>
                <button
                  v-if="archivePreview.error && activeArchiveId"
                  type="button"
                  class="checks-link"
                  @click="loadArchivePreview(activeArchiveId)"
                >
                  重试读取
                </button>
              </div>
              <div
                v-else-if="archiveUnavailable"
                class="checks-archive-banner"
                role="status"
              >
                <span class="checks-source-pill is-archive">结果已归档</span>
                <span>
                  该任务结果已释放至只读归档 <code>{{ activeArchiveId }}</code
                  >，当前视图未接入归档数据源，请从独立历史入口查看或导出。
                </span>
              </div>

              <p v-if="archivePreview.error" class="checks-error" role="alert">
                归档结果预览读取失败：{{ archivePreview.error }}
              </p>

              <p
                v-if="
                  stage === 'pre_review' &&
                  !resultPreview.length &&
                  !showingArchivedResults
                "
                class="checks-hint"
              >
                任务尚未启动，启动后将在此预览最多 100 条业务检查结果。
              </p>

              <section v-else aria-label="结果预览">
                <p class="checks-hint">{{ checkCondition(detail.task.checkType) }}</p>
                <div class="checks-result-toolbar">
                  <div
                    class="checks-segment-bar"
                    role="group"
                    aria-label="筛选查询结果"
                  >
                    <button
                      v-for="(label, key) in resultLabels"
                      :key="key"
                      type="button"
                      :class="{ 'is-active': filter === key }"
                      @click="filter = key as ResultFilter"
                    >
                      {{ label }}
                      <span>{{ quantity(resultCounts[key as ResultFilter]) }}</span>
                    </button>
                  </div>
                  <label class="checks-search">
                    <Search />
                    <input
                      v-model="query"
                      aria-label="搜索种子"
                      placeholder="筛选当前预览种子"
                    />
                  </label>
                  <span class="checks-preview-count" role="status">
                    当前预览 {{ quantity(resultPreview.length) }} 条 · 预览内匹配
                    {{ quantity(rows.length) }} 条{{
                      truncated ? " · 本次未完整展示（完整导出不受影响）" : ""
                    }}
                  </span>
                </div>

                <p v-if="archivePreview.busy" role="status" class="checks-hint">
                  正在从历史归档读取结果预览…
                </p>

                <div
                  class="checks-table-scroll checks-preview-scroll"
                  tabindex="0"
                  aria-label="结果预览，可滚动"
                >
                  <table class="checks-table checks-results-table">
                    <thead>
                      <tr>
                        <th>种子</th>
                        <th>查询结果</th>
                        <th>说明</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr
                        v-for="row in rows"
                        :key="JSON.stringify([row.messageId, row.seed])"
                      >
                        <td class="checks-phone">{{ row.seed || "种子不可用" }}</td>
                        <td>
                          <span
                            class="checks-answer"
                            :class="'answer-' + resultKind(row)"
                          >
                            {{ resultLabels[resultKind(row)] }}
                          </span>
                        </td>
                        <td>
                          {{ resultDescription(row) }}
                          <details v-if="row.details" class="checks-result-details">
                            <summary>结果详情</summary>
                            <pre>{{ JSON.stringify(row.details, null, 2) }}</pre>
                          </details>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>

                <div v-if="!rows.length && !archivePreview.busy" class="checks-empty">
                  <h3>
                    {{
                      query || filter !== "all"
                        ? "当前预览中没有匹配结果"
                        : "当前暂无可预览结果"
                    }}
                  </h3>
                  <p>预览仅覆盖本次读取的数据，不能据此判断整个任务的检查情况。</p>
                </div>
              </section>
            </div>
          </ElTabPane>

          <ElTabPane label="配置与导入" name="config">
            <div class="checks-drawer-pane">
              <TaskRetentionNotice
                v-if="!archiveOnlyMode"
                :retention="detail.task.retention"
                project-id="batch-checks"
              />

              <details
                v-if="configuration"
                :key="detail.task.taskId"
                class="checks-auxiliary checks-task-configuration"
              >
                <summary>本次任务配置</summary>
                <p class="checks-hint">
                  {{ source.mode === "mock" ? "Mock 任务保存值" : "任务保存值" }} ·
                  读取于 {{ timestamp(readAt)
                  }}{{ error ? " · 快照已过期" : "" }}。当前检查配置不会覆盖这些值。
                </p>
                <ConfigurationRows :section="configuration.binding" />
                <router-link
                  v-if="
                    canUseConsole(identity, 'runtime.view') && detail.task.workerGroupId
                  "
                  :to="{
                    path: '/runtime/workers',
                    query: { view: 'bindings', group: detail.task.workerGroupId }
                  }"
                >
                  查看当前启动的 Group 资源绑定（与任务保存值分开）
                </router-link>
                <h3>执行策略</h3>
                <ConfigurationRows :section="configuration.policy" />
                <h3>已保存契约参数</h3>
                <pre class="checks-json">{{
                  JSON.stringify(detail.task.contractParameters, null, 2) ?? "未提供"
                }}</pre>
                <p v-if="detail.task.configurationError" class="checks-error">
                  {{ detail.task.configurationError }}
                </p>
                <button
                  v-if="canConfigure && detail.task.checkId"
                  class="checks-link"
                  @click="emit('configuration')"
                >
                  查看当前检查配置
                </button>
              </details>

              <details
                v-if="!archiveOnlyMode"
                class="checks-auxiliary"
                :open="importOpen"
                @toggle="toggleAuxiliary('import', $event)"
              >
                <summary>导入摘要</summary>
                <p v-if="auxiliary.import.busy" role="status">正在读取导入摘要…</p>
                <p v-if="auxiliary.import.error" class="checks-error" role="alert">
                  {{ auxiliary.import.error }}
                  <button class="checks-link" @click="readAuxiliary('import')">
                    重试
                  </button>
                </p>
                <template v-if="imported">
                  <h3>{{ imported.sourceFile }}</h3>
                  <ImportSummary
                    :summary="imported.summary"
                    :final-count="imported.summary.validCount"
                  />
                  <p v-if="imported.receipt" class="checks-hint">
                    本次导入
                    {{ quantity(imported.receipt.uniqueCount) }} 个去重种子，组装
                    {{ quantity(imported.receipt.itemCount) }} 个执行项；已确认新增
                    {{ quantity(imported.receipt.addedCount) }} 个执行项，已存在
                    {{ quantity(imported.receipt.existingCount) }}
                    个执行项。来源与摘要仅保留于本次控制台会话。
                  </p>
                </template>
                <p v-else-if="auxiliary.import.loaded" class="checks-hint">
                  当前数据源未提供导入摘要。不会从任务数量或查询结果重建输入历史。
                </p>
              </details>

              <details
                v-if="!archiveOnlyMode"
                class="checks-auxiliary"
                :open="activityOpen"
                @toggle="toggleAuxiliary('activity', $event)"
              >
                <summary>任务记录</summary>
                <p v-if="auxiliary.activity.busy" role="status">正在读取任务记录…</p>
                <p v-if="auxiliary.activity.error" class="checks-error" role="alert">
                  {{ auxiliary.activity.error }}
                  <button class="checks-link" @click="readAuxiliary('activity')">
                    重试
                  </button>
                </p>
                <template v-if="auxiliary.activity.loaded">
                  <p class="checks-hint">
                    {{
                      source.loadActivity
                        ? "当前 Mock 会话内最近 100 条实际演示操作。"
                        : "当前 API 未提供完整操作历史，仅显示已知创建时间。"
                    }}
                  </p>
                  <ol class="checks-timeline">
                    <li v-if="!activities.some((row) => row.label === '创建任务')">
                      <time>{{ timestamp(detail.task.createdAtMillis) }}</time>
                      <strong>创建任务</strong>
                    </li>
                    <li v-for="(row, index) in activities" :key="index">
                      <time>{{ timestamp(row.at) }}</time>
                      <strong>{{ row.label }}</strong>
                      <p v-if="row.detail">{{ row.detail }}</p>
                    </li>
                  </ol>
                </template>
              </details>

              <div v-if="historyEntry" class="checks-archive-meta">
                <div class="checks-actions">
                  <el-button
                    v-if="canReadRuntime"
                    size="small"
                    :loading="runtimeJump.busy"
                    @click="openRuntimeRecord"
                  >
                    查看 Runtime 记录
                  </el-button>
                </div>
                <p v-if="runtimeJump.message" role="status" class="checks-hint">
                  {{ runtimeJump.message }}
                </p>
                <p class="checks-hint">
                  归档编号 {{ historyEntry.historyId }} · 保存输入
                  {{ quantity(historyEntry.itemRows) }} · 观测结果
                  {{ quantity(historyEntry.resultRows) }}
                </p>
              </div>
            </div>
          </ElTabPane>

          <ElTabPane v-if="canDiagnose" label="技术诊断" name="diagnostics">
            <div class="checks-drawer-pane">
              <div v-if="activeArchiveId && historySource" class="checks-actions">
                <el-button
                  size="small"
                  :loading="rawDownload.busy"
                  :disabled="historySource.mode === 'mock'"
                  @click="downloadRawJsonl"
                >
                  下载归档原始成功 JSONL
                </el-button>
                <span v-if="rawDownload.error" role="alert" class="checks-error">
                  {{ rawDownload.error }}
                </span>
              </div>
              <BatchCheckDiagnostics
                v-if="diagnosticsDetail"
                :detail="diagnosticsDetail"
                :busy="busy || archivePreview.busy"
              >
                <div
                  v-if="canDemonstrate && source.mode === 'mock' && !archiveOnlyMode"
                  class="checks-demo-tools"
                >
                  <strong>演示控制</strong>
                  <div class="checks-actions">
                    <el-button
                      size="small"
                      :disabled="
                        actionBusy ||
                        submissionBusy ||
                        busy ||
                        !!error ||
                        stage !== 'running'
                      "
                      @click="emit('demo', 'advance')"
                    >
                      推进一批结果
                    </el-button>
                    <el-button
                      size="small"
                      :disabled="
                        actionBusy ||
                        submissionBusy ||
                        busy ||
                        !!error ||
                        stage !== 'running'
                      "
                      @click="emit('demo', 'complete')"
                    >
                      完成剩余查询
                    </el-button>
                    <el-button
                      size="small"
                      :disabled="
                        actionBusy ||
                        submissionBusy ||
                        busy ||
                        !!error ||
                        preview.endReason !== 'stopped' ||
                        !detail.task.activeCount
                      "
                      @click="emit('demo', 'late')"
                    >
                      已有执行返回结果
                    </el-button>
                  </div>
                  <p class="checks-hint">仅本地 Mock 演示，明确操作时推进。</p>
                </div>
              </BatchCheckDiagnostics>
            </div>
          </ElTabPane>
        </ElTabs>
      </template>
    </div>
  </ElDrawer>
</template>
