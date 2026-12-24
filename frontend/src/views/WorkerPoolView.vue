<script setup lang="ts">
import { can } from "@/access-policy";
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { routerKey } from "vue-router";
import { ElMessageBox } from "element-plus";
import "element-plus/es/components/message-box/style/css";
import {
  Collection,
  DataAnalysis,
  Delete,
  InfoFilled,
  Plus,
  RefreshRight,
  Tickets,
  TrendCharts
} from "@element-plus/icons-vue";
import MetricCard from "@/components/MetricCard.vue";
import RefillDrawer from "@/components/RefillDrawer.vue";
import PoolEditorDrawer from "@/components/PoolEditorDrawer.vue";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import { useRuntimeViewerConfig } from "@/runtime-context";
import {
  createPoolDirectorySource,
  PoolDirectoryError,
  type CreatePoolPayload,
  type PoolDirectoryResponse,
  type PoolInstanceView
} from "@/runtime-viewer/pool-directory";
import { createWorkerGroupManagementSource } from "@/runtime-viewer/worker-group-management";
import {
  createWorkerPoolObservationSource,
  type QualityThresholdView,
  type TargetPoolMetaView,
  type WorkerPoolObserveResponse,
  type WorkerPoolSummaryEntry,
  type WorkerPoolSummaryResponse
} from "@/runtime-viewer/worker-pool-observation";

const props = defineProps<{
  requestedGroup?: string;
  requestedPool?: string;
}>();

const emit = defineEmits<{
  selectPool: [group: string, pool: string];
  openWorker: [group: string, workerId: string];
  openBindings: [group: string];
}>();

const config = useRuntimeViewerConfig();
const router = inject(routerKey, null);
const source = createWorkerPoolObservationSource(config);
const poolDirectorySource = createPoolDirectorySource(config);
const groupManagementSource = createWorkerGroupManagementSource(config);

const summary = ref<WorkerPoolSummaryResponse>();
const summaryLoading = ref(false);
const summaryError = ref("");

const poolDirectory = ref<PoolDirectoryResponse>();
const directoryLoading = ref(false);
const directoryError = ref("");
const directoryNotice = ref("");
const showProjectsHint = ref(false);
const registeredGroupIds = ref<string[]>([]);
const removingPool = ref("");

const selectedRefill = ref<WorkerPoolSummaryEntry>();
const editorOpen = ref(false);
const editorSaving = ref(false);
const editorError = ref("");

const platform = computed(() => can(consoleIdentity.current.value, "platform.use"));
const isAdmin = computed(() => consoleIdentity.current.value?.role === "admin");
const directoryWritable = computed(() => poolDirectory.value?.writable ?? false);
const dynamicPoolCount = computed(
  () =>
    (poolDirectory.value?.pools ?? []).filter((p) => p.source === "control_plane")
      .length
);
const existingPoolNames = computed(() =>
  (poolDirectory.value?.pools ?? []).map((p) => p.poolName)
);
const existingFunctionNames = computed(() =>
  (poolDirectory.value?.pools ?? []).map((p) => p.functionName).filter(Boolean)
);
const knownGroupIds = computed(() =>
  [
    ...new Set([
      ...(summary.value?.pools.map((p) => p.workerGroupId) ?? []),
      ...(poolDirectory.value?.pools.flatMap((p) => p.workerGroupIds) ?? []),
      ...registeredGroupIds.value
    ])
  ].sort()
);

const filterGroup = ref("");
const filterPool = ref("");

const selectedGroup = ref(props.requestedGroup ?? "");
const selectedPool = ref(props.requestedPool ?? "");
const bucketKeyFilter = ref("");
const sampleLimit = ref<number>(20);

const observation = ref<WorkerPoolObserveResponse>();
const observationLoading = ref(false);
const observationError = ref("");

let summaryAbort: AbortController | undefined;
let directoryAbort: AbortController | undefined;
let groupsAbort: AbortController | undefined;
let observeAbort: AbortController | undefined;

const filteredDirectoryPools = computed<PoolInstanceView[]>(() => {
  const entries = poolDirectory.value?.pools ?? [];
  const g = filterGroup.value.trim().toLowerCase();
  const p = filterPool.value.trim().toLowerCase();
  return entries.filter((item) => {
    if (p && !item.poolName.toLowerCase().includes(p)) return false;
    if (g && !item.workerGroupIds.some((gid) => gid.toLowerCase().includes(g))) {
      return false;
    }
    return true;
  });
});

const filteredPools = computed<WorkerPoolSummaryEntry[]>(() => {
  const entries = summary.value?.pools ?? [];
  const g = filterGroup.value.trim().toLowerCase();
  const p = filterPool.value.trim().toLowerCase();
  return entries.filter((item) => {
    if (g && !item.workerGroupId.toLowerCase().includes(g)) return false;
    if (p && !item.poolName.toLowerCase().includes(p)) return false;
    return true;
  });
});

function formatPoolKind(kind: WorkerPoolSummaryEntry["poolKind"]): string {
  switch (kind) {
    case "target_pool":
      return "目标维度池";
    case "fixed_window":
      return "固定窗口";
    case "quality":
      return "质量阈值";
    case "qualified_country":
      return "国家资质";
    default:
      return "内置 Pool";
  }
}

function poolKindTagType(
  kind: WorkerPoolSummaryEntry["poolKind"]
): "primary" | "success" | "warning" | "info" {
  switch (kind) {
    case "target_pool":
      return "primary";
    case "fixed_window":
      return "warning";
    case "quality":
      return "success";
    case "qualified_country":
      return "success";
    default:
      return "info";
  }
}

function formatDimensionsMap(dimensions: Record<string, string>): string {
  const entries = Object.entries(dimensions);
  if (entries.length === 0) return "";
  return entries.map(([k, v]) => `${k}=${v}`).join(" · ");
}

function formatTargetDimensions(dimensions: TargetPoolMetaView["dimensions"]): string {
  return dimensions
    .map(
      (d) =>
        `${d.name}(${d.source}.${d.propertyKey}${d.multiValue ? ",集合" : ""}${d.required ? "" : ",可选"})`
    )
    .join(" × ");
}

function formatQualityThreshold(q: QualityThresholdView): string {
  return q.maxScore !== null && q.maxScore !== undefined
    ? `${q.scoreProperty} ∈ [${q.minScore}, ${q.maxScore}]`
    : `${q.scoreProperty} >= ${q.minScore}`;
}

function formatDuration(ms: number): string {
  if (ms >= 3_600_000 && ms % 3_600_000 === 0) return `${ms / 3_600_000}h`;
  if (ms >= 60_000 && ms % 60_000 === 0) return `${ms / 60_000}m`;
  if (ms >= 1_000 && ms % 1_000 === 0) return `${ms / 1_000}s`;
  return `${ms}ms`;
}

function formatTime(iso: string | null | undefined): string {
  if (!iso) return "-";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return iso;
  return date.toLocaleString();
}

function isSelectedRow(row: WorkerPoolSummaryEntry): boolean {
  return (
    row.workerGroupId === selectedGroup.value && row.poolName === selectedPool.value
  );
}

function formatDirectoryType(type: string): string {
  switch (type.toUpperCase()) {
    case "ANY":
      return "通用兜底 (ANY)";
    case "WINDOW":
      return "固定窗口 (WINDOW)";
    case "QUALITY":
      return "质量阈值 (QUALITY)";
    case "TARGET":
      return "多维组合 (TARGET)";
    case "QUALIFIED_COUNTRY":
      return "国家资质";
    default:
      return "内置 Pool";
  }
}

function directoryTypeTag(type: string): "primary" | "success" | "warning" | "info" {
  switch (type.toUpperCase()) {
    case "TARGET":
      return "primary";
    case "WINDOW":
      return "warning";
    case "QUALITY":
    case "QUALIFIED_COUNTRY":
      return "success";
    default:
      return "info";
  }
}

function formatPoolSpecSummary(pool: PoolInstanceView): string {
  const spec = pool.spec;
  if (!spec || Object.keys(spec).length === 0) {
    return pool.type === "ANY"
      ? "无额外资格参数"
      : pool.source === "startup"
        ? "启动配置"
        : "-";
  }
  const parts: string[] = [];
  if (pool.type === "QUALITY") {
    const prop = String(spec.scoreProperty ?? "");
    const min = spec.minScore !== undefined ? String(spec.minScore) : "";
    const max = spec.maxScore !== undefined ? String(spec.maxScore) : "";
    parts.push(max ? `评分 ${prop} ∈ [${min}, ${max}]` : `评分 ${prop} ≥ ${min}`);
  } else if (pool.type === "WINDOW") {
    const ms =
      typeof spec.windowMillis === "number" ? formatDuration(spec.windowMillis) : "";
    parts.push(
      `${spec.maxCount ?? "?"} 次 / ${ms} (${spec.timestampProperty ?? ""}, ${spec.countProperty ?? ""})`
    );
  } else if (pool.type === "TARGET") {
    if (Array.isArray(spec.dimensions) && spec.dimensions.length > 0) {
      const dims = spec.dimensions
        .map((d) => {
          const obj = d as Record<string, unknown>;
          return `${obj.name}(${obj.source}.${obj.propertyKey})`;
        })
        .join(" × ");
      parts.push(`维度：${dims}`);
    }
    if (spec.quality && typeof spec.quality === "object") {
      const q = spec.quality as Record<string, unknown>;
      parts.push(
        q.maxScore !== undefined
          ? `质量 ${q.scoreProperty} ∈ [${q.minScore}, ${q.maxScore}]`
          : `质量 ${q.scoreProperty} ≥ ${q.minScore}`
      );
    }
    if (spec.fixedWindow && typeof spec.fixedWindow === "object") {
      const fw = spec.fixedWindow as Record<string, unknown>;
      const ms =
        typeof fw.windowMillis === "number" ? formatDuration(fw.windowMillis) : "";
      parts.push(`窗口 ${fw.maxCount} 次/${ms}`);
    }
    if (typeof spec.cooldownUntilProperty === "string" && spec.cooldownUntilProperty) {
      parts.push(`冷却 ${spec.cooldownUntilProperty}`);
    }
  }
  return parts.length > 0 ? parts.join(" · ") : JSON.stringify(spec);
}

async function refreshDirectory(): Promise<void> {
  if (!platform.value) return;
  directoryAbort?.abort();
  const current = new AbortController();
  directoryAbort = current;
  directoryLoading.value = true;
  try {
    const result = await poolDirectorySource.list(current.signal);
    if (directoryAbort !== current) return;
    poolDirectory.value = result;
    directoryError.value = "";
  } catch (error) {
    if (directoryAbort === current) {
      directoryError.value =
        error instanceof Error && error.message
          ? error.message
          : "Pool 目录读取失败，请确认管理员权限后重试。";
    }
  } finally {
    if (directoryAbort === current) directoryLoading.value = false;
  }
}

async function refreshRegisteredGroups(): Promise<void> {
  if (!isAdmin.value) return;
  const caller = captureTaskCaller();
  if (!caller) return;
  groupsAbort?.abort();
  const current = new AbortController();
  groupsAbort = current;
  try {
    const page = await groupManagementSource.list(caller, "0", 100, current.signal);
    if (groupsAbort === current) {
      registeredGroupIds.value = page.groups.map((g) => g.workerGroupId);
    }
  } catch {
    // Best-effort: fallback to observed groups + allow-create input.
  } finally {
    if (groupsAbort === current) groupsAbort = undefined;
  }
}

async function refreshAll(): Promise<void> {
  await Promise.all([refreshSummary(), refreshDirectory()]);
}

function openCreateDrawer(): void {
  editorError.value = "";
  directoryNotice.value = "";
  showProjectsHint.value = false;
  editorOpen.value = true;
  void refreshRegisteredGroups();
}

async function handleCreatePool(payload: CreatePoolPayload): Promise<void> {
  editorSaving.value = true;
  editorError.value = "";
  directoryNotice.value = "";
  showProjectsHint.value = false;
  try {
    const created = await poolDirectorySource.create(payload);
    editorOpen.value = false;
    directoryNotice.value = `已注册 Pool 实例 ${created.poolName}（${created.type}），并热切换至 Matching 快照；下一步可在 Project 管理中授权绑定。`;
    await refreshAll();
  } catch (error) {
    editorError.value =
      error instanceof Error && error.message ? error.message : "Pool 注册失败。";
  } finally {
    editorSaving.value = false;
  }
}

async function handleDeletePool(pool: PoolInstanceView): Promise<void> {
  if (!pool.deletable) return;
  try {
    await ElMessageBox.confirm(
      `确认删除控制面 Pool 实例「${pool.poolName}」（绑定 Group：${pool.workerGroupIds.join(", ")}）？\n删除后将从 Matching 快照移除并立即清空其在池候选、归还 CandidateBudget；若仍被 Project 或活跃 Task 引用将被拒绝。`,
      "删除 Pool 实例",
      {
        type: "warning",
        confirmButtonText: "确认删除",
        cancelButtonText: "取消"
      }
    );
  } catch {
    return;
  }

  removingPool.value = pool.poolName;
  directoryError.value = "";
  directoryNotice.value = "";
  showProjectsHint.value = false;
  try {
    await poolDirectorySource.remove(pool.poolName);
    directoryNotice.value = `已删除 Pool 实例 ${pool.poolName} 并回收其候选预算。`;
    if (selectedPool.value === pool.poolName) {
      selectedPool.value = "";
      observation.value = undefined;
    }
    await refreshAll();
  } catch (error) {
    if (error instanceof PoolDirectoryError && error.inUse) {
      directoryError.value = error.message;
      showProjectsHint.value = true;
    } else {
      directoryError.value =
        error instanceof Error && error.message ? error.message : "Pool 删除失败。";
    }
  } finally {
    removingPool.value = "";
  }
}

function goToProjects(): void {
  if (router) {
    void router.push("/runtime/projects");
  }
}

async function refreshSummary(): Promise<void> {
  summaryAbort?.abort();
  const current = new AbortController();
  summaryAbort = current;
  summaryLoading.value = true;
  try {
    const result = await source.loadSummary(current.signal);
    if (summaryAbort !== current) return;
    summary.value = result;
    summaryError.value = "";
  } catch {
    if (summaryAbort === current) {
      summaryError.value = summary.value
        ? "Pool 摘要刷新失败；已保留上次快照（可能已过期），请手动重试。"
        : "Pool 摘要读取失败，请确认管理员权限（runtime.view）并重试。";
    }
  } finally {
    if (summaryAbort === current) summaryLoading.value = false;
  }
}

async function runObserve(group: string, pool: string): Promise<void> {
  if (!group || !pool) return;
  observeAbort?.abort();
  const current = new AbortController();
  observeAbort = current;
  observationLoading.value = true;
  try {
    const result = await source.observePool(
      {
        workerGroupId: group,
        poolName: pool,
        bucketLimit: 20,
        sampleLimit: sampleLimit.value,
        bucketKey: bucketKeyFilter.value.trim() || undefined
      },
      current.signal
    );
    if (observeAbort !== current) return;
    observation.value = result;
    observationError.value = "";
  } catch {
    if (observeAbort === current) {
      observationError.value = observation.value
        ? "单 Pool 抽样失败；已保留上次样本（可能已过期），请手动重试。"
        : "单 Pool 抽样失败，请确认该 WorkerGroup 已启用此 Pool 后重试。";
    }
  } finally {
    if (observeAbort === current) observationLoading.value = false;
  }
}

function selectPoolEntry(entry: WorkerPoolSummaryEntry): void {
  const changed =
    selectedGroup.value !== entry.workerGroupId ||
    selectedPool.value !== entry.poolName;
  selectedGroup.value = entry.workerGroupId;
  selectedPool.value = entry.poolName;
  if (changed) {
    bucketKeyFilter.value = "";
  }
  emit("selectPool", entry.workerGroupId, entry.poolName);
  void runObserve(entry.workerGroupId, entry.poolName);
}

function applyBucketFilter(bucketKey: string): void {
  bucketKeyFilter.value = bucketKey;
  if (selectedGroup.value && selectedPool.value) {
    void runObserve(selectedGroup.value, selectedPool.value);
  }
}

function clearBucketFilter(): void {
  bucketKeyFilter.value = "";
  if (selectedGroup.value && selectedPool.value) {
    void runObserve(selectedGroup.value, selectedPool.value);
  }
}

watch(
  () => [props.requestedGroup, props.requestedPool] as const,
  ([group, pool]) => {
    if (
      group &&
      pool &&
      (group !== selectedGroup.value || pool !== selectedPool.value)
    ) {
      selectedGroup.value = group;
      selectedPool.value = pool;
      bucketKeyFilter.value = "";
      void runObserve(group, pool);
    }
  }
);

onMounted(() => {
  void refreshAll();
  if (props.requestedGroup && props.requestedPool) {
    selectedGroup.value = props.requestedGroup;
    selectedPool.value = props.requestedPool;
    void runObserve(props.requestedGroup, props.requestedPool);
  }
});

onBeforeUnmount(() => {
  summaryAbort?.abort();
  directoryAbort?.abort();
  groupsAbort?.abort();
  observeAbort?.abort();
});
</script>

<template>
  <section class="worker-pool-page" data-testid="worker-pool-view">
    <div class="worker-pool-page__toolbar">
      <div class="worker-pool-page__meta">
        <el-tag type="info" effect="plain">单进程内存快照</el-tag>
        <el-tag type="success" effect="plain">零 Redis I/O · 纯只读</el-tag>
        <el-tag type="warning" effect="plain">手动刷新 · 无自动轮询</el-tag>
        <span v-if="summary" class="worker-pool-page__timestamp">
          快照时间：{{ formatTime(summary.observedAt) }} · 候选 TTL
          {{ formatDuration(summary.candidateTtlMillis) }}
        </span>
      </div>
      <div class="worker-pool-page__actions">
        <el-input
          v-model="filterGroup"
          clearable
          size="small"
          placeholder="筛选 WorkerGroup"
          style="width: 180px"
        />
        <el-input
          v-model="filterPool"
          clearable
          size="small"
          placeholder="筛选 Pool 名称"
          style="width: 160px"
        />
        <el-button
          v-if="isAdmin && directoryWritable"
          type="success"
          size="small"
          :icon="Plus"
          data-testid="pool-create-open"
          @click="openCreateDrawer"
        >
          注册 Pool 实例
        </el-button>
        <el-button
          type="primary"
          size="small"
          :icon="RefreshRight"
          :loading="summaryLoading || directoryLoading"
          data-testid="worker-pool-refresh"
          @click="refreshAll"
        >
          刷新 Pool 快照
        </el-button>
      </div>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      class="worker-pool-page__notice"
      title="在池 0 台 ≠ 无在线 Worker：Pacer 仅在存在声明了 refill 的活跃 RUNNING Task 时向对应 Pool 补给候选，且候选在池 TTL 为 60s，空闲时归零属正常现象。"
    />

    <el-alert
      v-if="summaryError"
      type="warning"
      :closable="false"
      show-icon
      :title="summaryError"
      class="worker-pool-page__notice"
      data-testid="worker-pool-summary-error"
    />

    <div
      v-if="summary"
      class="worker-pool-page__metrics"
      data-testid="worker-pool-budget"
    >
      <MetricCard
        label="进程在池总量"
        :value="`${summary.budget.resident} / ${summary.budget.processCapacity}`"
        :hint="`单 Pool×Group 上限 ${summary.budget.perEligibilityCapacity}`"
        :icon="Collection"
        tone="primary"
        test-id="metric-budget-resident"
      />
      <MetricCard
        label="活跃 Pool×Group"
        :value="`${summary.budget.activeEligibilities} / ${summary.budget.maxEligibilities}`"
        :hint="`共配置 ${summary.pools.length} 组启用关系`"
        :icon="DataAnalysis"
        tone="info"
        test-id="metric-budget-eligibilities"
      />
      <MetricCard
        label="历史驻留峰值"
        :value="summary.budget.peakResident"
        :hint="`替换延迟 ${summary.budget.replacedDeferred} · 容量受限 ${summary.budget.capacityLimited}`"
        :icon="TrendCharts"
        :tone="summary.budget.capacityLimited > 0 ? 'warning' : 'success'"
        test-id="metric-budget-peak"
      />
      <MetricCard
        label="累计入池 / 消费"
        :value="`${summary.budget.admitted} / ${summary.budget.consumed}`"
        :hint="`过期未使用 ${summary.budget.expiredUnused}`"
        :icon="Tickets"
        tone="info"
        test-id="metric-budget-totals"
      />
    </div>

    <el-card
      v-if="poolDirectory"
      shadow="never"
      class="worker-pool-page__card"
      data-testid="pool-directory-card"
    >
      <template #header>
        <div class="worker-pool-page__card-header">
          <div class="worker-pool-page__pool-cell">
            <span>Pool 实例目录（{{ filteredDirectoryPools.length }}）</span>
            <el-tag
              size="small"
              type="info"
              effect="plain"
              data-testid="pool-directory-quota"
            >
              动态实例 {{ dynamicPoolCount }} / {{ poolDirectory.maxDynamicPools }}
            </el-tag>
            <el-tag
              v-if="!poolDirectory.writable"
              size="small"
              type="warning"
              effect="plain"
              data-testid="pool-directory-readonly"
            >
              控制面 SQLite 未启用（只读）
            </el-tag>
          </div>
          <span class="worker-pool-page__hint" data-testid="pool-directory-types">
            支持动态注册类型：{{ poolDirectory.supportedTypes.join(" · ") }}
          </span>
        </div>
      </template>

      <el-alert
        v-if="directoryNotice"
        type="success"
        :closable="true"
        show-icon
        :title="directoryNotice"
        class="worker-pool-page__dir-alert"
        data-testid="pool-directory-notice"
        @close="directoryNotice = ''"
      />
      <el-alert
        v-if="directoryError"
        type="warning"
        :closable="true"
        show-icon
        :title="directoryError"
        class="worker-pool-page__dir-alert"
        data-testid="pool-directory-error"
        @close="
          directoryError = '';
          showProjectsHint = false;
        "
      >
        <template v-if="showProjectsHint && router" #default>
          <el-button
            size="small"
            link
            type="primary"
            data-testid="pool-goto-projects"
            @click="goToProjects"
          >
            前往 Project 管理解除绑定 →
          </el-button>
        </template>
      </el-alert>

      <el-table
        v-loading="directoryLoading"
        :data="filteredDirectoryPools"
        size="small"
        border
        empty-text="暂无匹配的 Pool 实例"
        data-testid="pool-directory-table"
      >
        <el-table-column prop="poolName" label="Pool 名称" min-width="150">
          <template #default="{ row }">
            <strong>{{ row.poolName }}</strong>
          </template>
        </el-table-column>
        <el-table-column label="Pool Type" width="160">
          <template #default="{ row }">
            <el-tag size="small" :type="directoryTypeTag(row.type)" effect="plain">
              {{ formatDirectoryType(row.type) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="查询函数" min-width="160">
          <template #default="{ row }">
            <span v-if="row.functionName">{{ row.functionName }}</span>
            <span v-else class="worker-pool-page__muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="绑定 WorkerGroup" min-width="180">
          <template #default="{ row }">
            <div class="worker-pool-page__pool-cell">
              <el-tag
                v-for="gid in row.workerGroupIds"
                :key="gid"
                size="small"
                type="info"
                effect="plain"
              >
                {{ gid }}
              </el-tag>
              <span v-if="!row.workerGroupIds.length" class="worker-pool-page__muted"
                >-</span
              >
            </div>
          </template>
        </el-table-column>
        <el-table-column label="策略参数摘要" min-width="220">
          <template #default="{ row }">
            <span class="worker-pool-page__muted">{{
              formatPoolSpecSummary(row)
            }}</span>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="130">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.source === 'control_plane' ? 'success' : 'info'"
              effect="plain"
            >
              {{ row.source === "control_plane" ? "控制面动态" : "启动配置（只读）" }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="isAdmin && directoryWritable && row.deletable"
              size="small"
              type="danger"
              link
              :icon="Delete"
              :loading="removingPool === row.poolName"
              :data-testid="`delete-pool-${row.poolName}`"
              @click="handleDeletePool(row)"
            >
              删除
            </el-button>
            <span v-else class="worker-pool-page__muted">只读</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" class="worker-pool-page__card">
      <template #header>
        <div class="worker-pool-page__card-header">
          <span
            >全局 (WorkerGroup, Pool) 策略与实时库存（{{ filteredPools.length }}）</span
          >
          <span class="worker-pool-page__hint"
            >点击任意行「抽样观察」读取该 Pool 有界 Bucket 与 Worker 样本</span
          >
        </div>
      </template>

      <el-table
        v-loading="summaryLoading"
        :data="filteredPools"
        size="small"
        border
        empty-text="当前进程未启用任何 Matching Pool"
        data-testid="worker-pool-table"
      >
        <el-table-column prop="workerGroupId" label="WorkerGroup" min-width="180" />
        <el-table-column label="Pool 名称" min-width="160">
          <template #default="{ row }">
            <div class="worker-pool-page__pool-cell">
              <strong>{{ row.poolName }}</strong>
              <el-tag size="small" :type="poolKindTagType(row.poolKind)" effect="plain">
                {{ formatPoolKind(row.poolKind) }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="查询函数" min-width="170">
          <template #default="{ row }">
            <span v-if="row.queryFunctions.length">{{
              row.queryFunctions.join(", ")
            }}</span>
            <span v-else class="worker-pool-page__muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="约束 / 反馈摘要" min-width="260">
          <template #default="{ row }">
            <div v-if="row.targetPool" class="worker-pool-page__constraint">
              <span>
                维度：{{ formatTargetDimensions(row.targetPool.dimensions) }}
              </span>
              <span v-if="row.targetPool.fixedWindow" class="worker-pool-page__muted">
                窗口：{{ row.targetPool.fixedWindow.maxCount }} 次 /
                {{ formatDuration(row.targetPool.fixedWindow.windowMillis) }} ({{
                  row.targetPool.fixedWindow.countProperty
                }})
              </span>
              <span v-if="row.targetPool.quality" class="worker-pool-page__muted">
                质量阈值：{{ formatQualityThreshold(row.targetPool.quality) }}
              </span>
              <span
                v-if="row.targetPool.cooldownUntilProperty"
                class="worker-pool-page__muted"
              >
                冷却属性：{{ row.targetPool.cooldownUntilProperty }}
              </span>
              <span
                v-if="row.qualification.evaluated > 0"
                class="worker-pool-page__muted"
              >
                准入评估 {{ row.qualification.evaluated }}：就绪
                {{ row.qualification.admittedReady }} · 延迟
                {{ row.qualification.admittedDeferred }} · 窗口拒
                {{ row.qualification.skippedWindowLimit }} · 质量拒
                {{ row.qualification.skippedQualityThreshold }} · 长冷却
                {{ row.qualification.skippedLongCooldown }} · 缺维
                {{ row.qualification.skippedMissingDimension }}
              </span>
            </div>
            <div v-else-if="row.quality" class="worker-pool-page__constraint">
              <span>质量阈值：{{ formatQualityThreshold(row.quality) }}</span>
              <span
                v-if="row.qualification.evaluated > 0"
                class="worker-pool-page__muted"
              >
                准入评估 {{ row.qualification.evaluated }}：就绪
                {{ row.qualification.admittedReady }} · 质量拒
                {{ row.qualification.skippedQualityThreshold }} · 异常值
                {{ row.qualification.skippedMalformed }}
              </span>
            </div>
            <div v-else-if="row.fixedWindow" class="worker-pool-page__constraint">
              <span>
                固定窗口：{{ row.fixedWindow.maxCount }} 次 /
                {{ formatDuration(row.fixedWindow.windowMillis) }}
              </span>
              <span class="worker-pool-page__muted">
                属性：{{ row.fixedWindow.timestampProperty }},
                {{ row.fixedWindow.countProperty }}
              </span>
              <span class="worker-pool-page__muted">
                反馈({{ row.fixedWindow.feedback.observationEventName }})：{{
                  row.fixedWindow.feedback.messageEvents.join(", ")
                }}
              </span>
            </div>
            <span v-else class="worker-pool-page__muted">无固定窗口或目标维度约束</span>
          </template>
        </el-table-column>
        <el-table-column label="在池库存（就绪 / 延迟 / 待过期）" min-width="210">
          <template #default="{ row }">
            <div class="worker-pool-page__stock">
              <el-tag
                size="small"
                :type="row.stock.readyEntries > 0 ? 'success' : 'info'"
              >
                就绪 {{ row.stock.readyEntries }}
              </el-tag>
              <el-tag v-if="row.stock.deferredEntries > 0" size="small" type="warning">
                延迟 {{ row.stock.deferredEntries }}
              </el-tag>
              <el-tag
                v-if="row.stock.expiredPendingEntries > 0"
                size="small"
                type="info"
                effect="plain"
              >
                待过期 {{ row.stock.expiredPendingEntries }}
              </el-tag>
              <span class="worker-pool-page__muted">
                总 {{ row.stock.totalEntries }} · {{ row.stock.bucketCount }} 桶 · 余量
                {{ row.stock.remainingCapacity }}
              </span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="补给策略" width="112" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="row.refillSource && platform"
              type="primary"
              plain
              size="small"
              @click="selectedRefill = row"
              >{{
                row.refillSource === "incompatible"
                  ? "检查策略"
                  : row.refillSource === "managed"
                    ? "运营管理"
                    : "应用默认"
              }}</el-button
            >
            <span v-else class="worker-pool-page__muted">Task 声明</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              size="small"
              :data-testid="`observe-pool-${row.workerGroupId}-${row.poolName}`"
              @click="selectPoolEntry(row)"
            >
              {{ isSelectedRow(row) ? "重新抽样" : "抽样观察" }}
            </el-button>
            <el-button
              link
              size="small"
              @click="emit('openBindings', row.workerGroupId)"
            >
              策略与绑定
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card
      v-if="selectedGroup && selectedPool"
      shadow="never"
      class="worker-pool-page__card"
      data-testid="worker-pool-sample-panel"
    >
      <template #header>
        <div class="worker-pool-page__card-header">
          <div>
            <strong>有界抽样详情：{{ selectedGroup }} / {{ selectedPool }}</strong>
            <span v-if="observation" class="worker-pool-page__timestamp">
              · 采样时间 {{ formatTime(observation.observedAt) }}
            </span>
          </div>
          <div class="worker-pool-page__sample-controls">
            <el-input
              v-if="platform"
              v-model="bucketKeyFilter"
              clearable
              size="small"
              placeholder="精确过滤 bucketKey（可选）"
              style="width: 200px"
              data-testid="worker-pool-bucket-filter"
              @keyup.enter="runObserve(selectedGroup, selectedPool)"
            />
            <el-select
              v-model="sampleLimit"
              size="small"
              style="width: 110px"
              data-testid="worker-pool-sample-limit"
            >
              <el-option :value="10" label="最多 10 条" />
              <el-option :value="20" label="最多 20 条" />
              <el-option :value="50" label="最多 50 条" />
            </el-select>
            <el-button
              type="primary"
              size="small"
              :icon="RefreshRight"
              :loading="observationLoading"
              data-testid="worker-pool-resample"
              @click="runObserve(selectedGroup, selectedPool)"
            >
              手动抽样
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="observationError"
        type="warning"
        :closable="false"
        show-icon
        :title="observationError"
        class="worker-pool-page__notice"
      />

      <div
        v-if="observation"
        v-loading="observationLoading"
        class="worker-pool-page__sample-body"
      >
        <div
          v-if="
            observation.targetPool ||
            observation.quality ||
            observation.qualification.evaluated > 0
          "
          class="worker-pool-page__qual-bar"
          data-testid="worker-pool-qualification"
        >
          <span class="worker-pool-page__qual-title">准入分流诊断（进程累计）：</span>
          <el-tag
            v-if="observation.quality || observation.targetPool?.quality"
            size="small"
            type="success"
            effect="light"
          >
            质量阈值
            {{
              formatQualityThreshold(
                (observation.quality ?? observation.targetPool?.quality)!
              )
            }}
          </el-tag>
          <el-tag size="small" type="info" effect="plain">
            评估 {{ observation.qualification.evaluated }}
          </el-tag>
          <el-tag size="small" type="success" effect="plain">
            就绪入池 {{ observation.qualification.admittedReady }}
          </el-tag>
          <el-tag size="small" type="warning" effect="plain">
            短冷却延迟 {{ observation.qualification.admittedDeferred }}
          </el-tag>
          <el-tag size="small" type="danger" effect="plain">
            窗口拒入 {{ observation.qualification.skippedWindowLimit }}
          </el-tag>
          <el-tag
            v-if="observation.qualification.skippedQualityThreshold > 0"
            size="small"
            type="danger"
            effect="plain"
          >
            质量阈值拒入 {{ observation.qualification.skippedQualityThreshold }}
          </el-tag>
          <el-tag size="small" type="danger" effect="plain">
            长冷却跳过 {{ observation.qualification.skippedLongCooldown }}
          </el-tag>
          <el-tag size="small" type="info" effect="plain">
            缺维度 {{ observation.qualification.skippedMissingDimension }}
          </el-tag>
          <el-tag
            v-if="observation.qualification.skippedMalformed > 0"
            size="small"
            type="danger"
            effect="plain"
          >
            异常值 {{ observation.qualification.skippedMalformed }}
          </el-tag>
          <el-tag
            v-if="observation.qualification.capacityRefused > 0"
            size="small"
            type="warning"
            effect="plain"
          >
            容量拒入 {{ observation.qualification.capacityRefused }}
          </el-tag>
        </div>

        <div
          v-if="observation.summary.totalEntries === 0"
          class="worker-pool-page__empty"
          data-testid="worker-pool-idle-empty"
        >
          <el-icon><InfoFilled /></el-icon>
          <span>
            当前 (<strong>{{ observation.workerGroupId }}</strong
            >, <strong>{{ observation.poolName }}</strong
            >) 在池候选为 0 台。 这是空闲态的正常表现：只有存在声明了该 Pool
            补给（refill）的活跃 RUNNING Task 时，Pacer 才会拉取候选入池。
          </span>
        </div>

        <template v-else>
          <div class="worker-pool-page__sub-section">
            <div class="worker-pool-page__sub-header">
              <span
                >Bucket 分布摘要（展示 {{ observation.buckets.length }} / 共
                {{ observation.summary.bucketCount }} 个）</span
              >
              <el-tag v-if="observation.bucketsTruncated" size="small" type="warning"
                >已按上限截断</el-tag
              >
              <el-button
                v-if="bucketKeyFilter"
                link
                type="primary"
                size="small"
                @click="clearBucketFilter"
              >
                清除 bucketKey 过滤 ({{ bucketKeyFilter }})
              </el-button>
            </div>
            <el-table
              :data="observation.buckets"
              size="small"
              border
              data-testid="worker-pool-buckets-table"
            >
              <el-table-column prop="bucketKey" label="Bucket / 维度" min-width="220">
                <template #default="{ row }">
                  <div class="worker-pool-page__bucket-cell">
                    <el-button
                      link
                      type="primary"
                      size="small"
                      :disabled="!platform"
                      @click="applyBucketFilter(row.bucketKey)"
                    >
                      {{ formatDimensionsMap(row.dimensions) || row.bucketKey }}
                    </el-button>
                    <code
                      v-if="formatDimensionsMap(row.dimensions)"
                      class="worker-pool-page__muted"
                    >
                      {{ row.bucketKey }}
                    </code>
                  </div>
                </template>
              </el-table-column>
              <el-table-column prop="readyEntries" label="就绪 (ready)" width="120" />
              <el-table-column
                prop="deferredEntries"
                label="延迟 (deferred)"
                width="130"
              />
              <el-table-column
                prop="expiredPendingEntries"
                label="待过期"
                width="100"
              />
              <el-table-column prop="totalEntries" label="小计" width="90" />
            </el-table>
          </div>

          <div class="worker-pool-page__sub-section">
            <div class="worker-pool-page__sub-header">
              <span>
                抽样 Worker 列表（展示
                {{ observation.samples.length }} 条，优先展示就绪样本；不包含内部
                Score）
              </span>
              <el-tag
                v-if="observation.samplesTruncated"
                size="small"
                type="warning"
                data-testid="worker-pool-samples-truncated"
              >
                有界抽样已截断（非全量）
              </el-tag>
            </div>
            <el-table
              :data="observation.samples"
              size="small"
              border
              data-testid="worker-pool-samples-table"
            >
              <el-table-column label="Worker ID" min-width="200">
                <template #default="{ row }">
                  <el-button
                    link
                    type="primary"
                    size="small"
                    :data-testid="`sample-worker-${row.workerId}`"
                    @click="emit('openWorker', observation.workerGroupId, row.workerId)"
                  >
                    {{ row.workerId }}
                  </el-button>
                </template>
              </el-table-column>
              <el-table-column prop="bucketKey" label="Bucket" min-width="130" />
              <el-table-column label="状态" width="120">
                <template #default="{ row }">
                  <el-tag v-if="row.ready" size="small" type="success">就绪</el-tag>
                  <el-tag
                    v-else-if="row.expiredPending"
                    size="small"
                    type="info"
                    effect="plain"
                    >待惰性过期</el-tag
                  >
                  <el-tag v-else size="small" type="warning">冷却延迟</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="剩余 TTL" width="110">
                <template #default="{ row }">
                  {{ formatDuration(row.ttlRemainingMillis) }}
                </template>
              </el-table-column>
              <el-table-column label="入池时间" min-width="170">
                <template #default="{ row }">
                  {{ formatTime(row.admittedAt) }}
                </template>
              </el-table-column>
              <el-table-column label="预计就绪时间" min-width="170">
                <template #default="{ row }">
                  {{ row.availableAt ? formatTime(row.availableAt) : "-" }}
                </template>
              </el-table-column>
            </el-table>
          </div>
        </template>
      </div>
    </el-card>

    <RefillDrawer
      v-if="selectedRefill"
      :entry="selectedRefill"
      @close="selectedRefill = undefined"
      @saved="refreshSummary"
    />
    <PoolEditorDrawer
      v-model="editorOpen"
      :supported-types="poolDirectory?.supportedTypes ?? []"
      :existing-pool-names="existingPoolNames"
      :existing-function-names="existingFunctionNames"
      :known-group-ids="knownGroupIds"
      :saving="editorSaving"
      :server-error="editorError"
      @submit="handleCreatePool"
    />
  </section>
</template>

<style scoped>
.worker-pool-page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.worker-pool-page__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.worker-pool-page__meta,
.worker-pool-page__actions,
.worker-pool-page__sample-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.worker-pool-page__timestamp,
.worker-pool-page__hint,
.worker-pool-page__muted {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.worker-pool-page__metrics {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}

.worker-pool-page__card-header,
.worker-pool-page__sub-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.worker-pool-page__pool-cell,
.worker-pool-page__stock {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.worker-pool-page__constraint {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
}

.worker-pool-page__sample-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.worker-pool-page__sub-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.worker-pool-page__empty {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  font-size: 13px;
}

.worker-pool-page__qual-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  font-size: 12px;
}

.worker-pool-page__qual-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.worker-pool-page__bucket-cell {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.worker-pool-page__dir-alert {
  margin-bottom: 10px;
}
</style>
