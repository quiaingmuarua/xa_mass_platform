<script setup lang="ts">
import { can } from "@/access-policy";
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ElDropdown,
  ElDropdownMenu,
  ElDropdownItem,
  ElForm,
  ElFormItem,
  ElMessage,
  ElMessageBox
} from "element-plus";
import "element-plus/es/components/dropdown/style/css";
import "element-plus/es/components/dropdown-menu/style/css";
import "element-plus/es/components/dropdown-item/style/css";
import "element-plus/es/components/form/style/css";
import "element-plus/es/components/form-item/style/css";
import { useRuntimeViewerConfig, useTaskManagementStore } from "@/runtime-context";
import { consoleIdentity } from "@/console-identity";
import JsonBlock from "@/components/JsonBlock.vue";
import TaskSupplyEditor from "@/components/TaskSupplyEditor.vue";
import RpcTaskDebug from "./RpcTaskDebug.vue";
import WorkbenchTaskTable from "./components/WorkbenchTaskTable.vue";
import TaskStatusBadge from "./components/TaskStatusBadge.vue";
import TaskDescriptorPanel from "./components/TaskDescriptorPanel.vue";
import GroupCapabilitiesCard from "./components/GroupCapabilitiesCard.vue";
import RpcWindowStats from "./components/RpcWindowStats.vue";
import { copyText, useViewGuard } from "./helpers";
import {
  formatCompactTime,
  formatDateTime,
  formatRefillList,
  isRunningBand,
  presentRpcStatus,
  presentTaskSource,
  rpcCallEndpointPath
} from "./presentation";
import { readSupply } from "@/task-management/supply";
import type { Project, TaskRow } from "@/task-management/projects";
import {
  NO_POOL_KEY,
  rpcChannelPoolKey,
  rpcChannelSlotKey,
  type RpcTaskPrepareRequest
} from "./rpc-task";
import { useTaskSession } from "./session";

const props = defineProps<{ project: Project }>();
const projectId = props.project.projectId;
const session = useTaskSession();
const workspace = session.rpc;
const saved = session.project(projectId);
const draft = saved.rpcCreate;
const config = useRuntimeViewerConfig();
const operations = useTaskManagementStore();
const route = useRoute();
const router = useRouter();

const view = computed(() =>
  route.query.view === "create"
    ? "create"
    : route.query.view === "debug"
      ? "debug"
      : "list"
);
const routeTask = computed(() =>
  typeof route.query.taskId === "string" ? route.query.taskId : ""
);
const user = computed(() => consoleIdentity.requireCurrent());
const isAdmin = computed(() => can(user.value, "platform.manage"));
const ownerOptions = computed(() =>
  !consoleIdentity.directoryReady.value
    ? []
    : consoleIdentity.users
        .filter((entry) => entry.allProjects || entry.projectIds.includes(projectId))
        .map((entry) => ({
          userId: entry.userId,
          label: `${entry.displayName} (${entry.userId}${entry.allProjects ? " · 管理员" : ""})`
        }))
);
function setOwnerUserId(value: unknown) {
  draft.ownerUserId = typeof value === "string" ? value : "";
}
const slotOwner = computed(() => draft.ownerUserId.trim() || user.value.userId);
const draftPoolState = computed<{ poolKey: string; mixedError: string }>(() => {
  if (!draft.groupId) return { poolKey: "", mixedError: "" };
  try {
    const supply = readSupply(draft.supply, group.value?.matching.pools ?? []);
    return { poolKey: rpcChannelPoolKey(supply), mixedError: "" };
  } catch (cause) {
    if (draft.supply.refillMode === "rows") {
      const names = new Set(
        draft.supply.supplyRows.map((row) => row.poolName.trim()).filter(Boolean)
      );
      if (names.size > 1) {
        return {
          poolKey: "",
          mixedError: `同一 RPC 通道只能绑定单一 Pool，不能混用多个 Pool：${[...names].join("、")}`
        };
      }
      if (names.size === 1) {
        return { poolKey: `pool:${[...names][0]}`, mixedError: "" };
      }
      return { poolKey: NO_POOL_KEY, mixedError: "" };
    }
    const msg = cause instanceof Error ? cause.message : "";
    if (msg.includes("只能绑定单一 Pool")) {
      return { poolKey: "", mixedError: msg };
    }
    return { poolKey: NO_POOL_KEY, mixedError: "" };
  }
});
const slotKey = computed(() => {
  if (!draft.groupId || !draftPoolState.value.poolKey) return "";
  try {
    return rpcChannelSlotKey(
      projectId,
      slotOwner.value,
      draft.groupId,
      draftPoolState.value.poolKey
    );
  } catch {
    return "";
  }
});
const state = computed(() => workspace.detail.value);
const detail = computed(() => state.value.value);
const groups = computed(() => workspace.groups[projectId]);
const list = computed(() => workspace.windows[projectId]);
const rows = computed(() =>
  (list.value?.value?.tasks ?? [])
    .filter((row) => !row.task || row.task.idleDisposition === "PARK_WHEN_IDLE")
    .sort(
      (a, b) =>
        (b.createdAtMillis ?? -1) - (a.createdAtMillis ?? -1) ||
        a.taskId.localeCompare(b.taskId)
    )
);
function rowPoolKey(row: TaskRow): string {
  try {
    return rpcChannelPoolKey(row.task?.refill);
  } catch {
    return "";
  }
}
const activeSlotRow = computed(() => {
  if (
    view.value !== "create" ||
    !draft.groupId ||
    !slotKey.value ||
    !draftPoolState.value.poolKey
  )
    return undefined;
  const owner = slotOwner.value.toLowerCase();
  return rows.value.find(
    (row) =>
      row.task?.idleDisposition === "PARK_WHEN_IDLE" &&
      row.task.metadata["server.inputOwner"] === "raw" &&
      row.task.workerGroupId === draft.groupId &&
      (row.task.metadata.userId ?? "").toLowerCase() === owner &&
      rowPoolKey(row) === draftPoolState.value.poolKey &&
      row.scoreBand !== "terminal"
  );
});
const attemptKey = computed(() =>
  view.value === "create" ? slotKey.value : routeTask.value
);
const attempt = computed(() => {
  const entry = attemptKey.value
    ? session.rpcPreparations[attemptKey.value]
    : undefined;
  if (
    view.value === "create" &&
    entry?.outcome === "ready" &&
    entry.taskId &&
    rows.value.some(
      (row) => row.taskId === entry.taskId && row.scoreBand === "terminal"
    )
  )
    return undefined;
  return entry;
});
const taskId = computed(() =>
  view.value === "create"
    ? (activeSlotRow.value?.taskId ?? attempt.value?.taskId ?? "")
    : routeTask.value
);
const groupId = computed(() =>
  view.value === "create" ? draft.groupId : (detail.value?.task?.workerGroupId ?? "")
);
const group = computed(() =>
  groups.value?.value?.find((item) => item.workerGroupId === groupId.value)
);
const activeAttempt = computed(() =>
  attempt.value && attempt.value.outcome !== "ready" ? attempt.value : undefined
);
const allowsTargeted = computed(() =>
  (group.value?.matching.functions ?? []).some((fn) => fn.poolName === null)
);
const createName = computed({
  get: () =>
    activeAttempt.value
      ? (activeAttempt.value.request.name ?? "")
      : detail.value?.scoreBand === "pre_review"
        ? (detail.value.task?.name ?? "")
        : draft.name,
  set: (value: string) => {
    if (!activeAttempt.value && detail.value?.scoreBand !== "pre_review")
      draft.name = value;
  }
});
const slotPoolLabel = computed(() => {
  if (!draft.groupId) return "未选 Group";
  if (draftPoolState.value.mixedError) return "混用多个 Pool（非法）";
  if (!draftPoolState.value.poolKey || draftPoolState.value.poolKey === NO_POOL_KEY)
    return "空供给 []（仅 workerId）";
  return draftPoolState.value.poolKey.replace(/^pool:/, "");
});
const requestPreview = computed<RpcTaskPrepareRequest | null>(() => {
  if (!draft.groupId || draftPoolState.value.mixedError) return null;
  if (attempt.value) return attempt.value.request;
  let refill: RpcTaskPrepareRequest["refill"] = [];
  try {
    refill = readSupply(draft.supply, group.value?.matching.pools ?? []);
  } catch {
    return null;
  }
  const owner = draft.ownerUserId.trim();
  const name = draft.name.trim();
  return {
    projectId,
    workerGroupId: draft.groupId,
    ...(owner ? { ownerUserId: owner } : {}),
    ...(name ? { name } : {}),
    metadata: {},
    refill
  };
});
const fresh = computed(
  () =>
    !!detail.value &&
    detail.value.taskId === taskId.value &&
    detail.value.task?.projectId === projectId &&
    !state.value.stale &&
    !state.value.loading
);
const resourceFresh = computed(
  () =>
    !!group.value?.workerGroup &&
    !!groups.value?.value &&
    !groups.value.stale &&
    !groups.value.loading &&
    !session.directory.stale &&
    !session.directory.loading
);
const debuggable = computed(
  () =>
    detail.value?.taskId === taskId.value &&
    detail.value?.task?.projectId === projectId &&
    detail.value.task.idleDisposition === "PARK_WHEN_IDLE" &&
    detail.value.task.metadata["server.inputOwner"] === "raw"
);
const rawRpc = computed(() => fresh.value && debuggable.value);
const callable = computed(
  () =>
    rawRpc.value &&
    resourceFresh.value &&
    ["running-initial", "running_visible"].includes(detail.value?.scoreBand ?? "")
);
const api = computed(() => config.mode === "api");
const canCloseRpc = computed(
  () =>
    api.value &&
    isAdmin.value &&
    rawRpc.value &&
    detail.value?.scoreBand !== null &&
    detail.value?.scoreBand !== "terminal" &&
    !operations.busy
);
const canPurgeRpc = computed(
  () =>
    api.value &&
    isAdmin.value &&
    rawRpc.value &&
    detail.value?.scoreBand === "terminal" &&
    detail.value.retention?.phase !== "PURGED" &&
    !operations.busy
);
const canPrepare = computed(
  () =>
    api.value &&
    isAdmin.value &&
    resourceFresh.value &&
    !attempt.value?.busy &&
    !state.value.loading &&
    attempt.value?.outcome !== "rejected" &&
    ((view.value === "create" &&
      !!slotKey.value &&
      !activeSlotRow.value &&
      !(draftPoolState.value.poolKey === NO_POOL_KEY && !allowsTargeted.value) &&
      (!detail.value || detail.value.scoreBand !== "terminal")) ||
      (rawRpc.value && detail.value?.scoreBand === "pre_review"))
);

type InactiveSegment = "all" | "pre_review" | "terminal";
const inactiveSegment = ref<InactiveSegment>("all");
const drawerTab = ref<"config" | "raw">("config");

const baseFiltered = computed(() =>
  rows.value.filter((row) => {
    const search = saved.rpcFilter.search.trim().toLowerCase();
    return (
      (!search ||
        [row.taskId, row.task?.name ?? "", row.task?.metadata.userId ?? ""].some((v) =>
          v.toLowerCase().includes(search)
        )) &&
      (!saved.rpcFilter.group || row.task?.workerGroupId === saved.rpcFilter.group)
    );
  })
);

const activeRows = computed(() =>
  baseFiltered.value.filter((row) => isRunningBand(row.scoreBand))
);

const inactiveRows = computed(() =>
  baseFiltered.value.filter((row) => !isRunningBand(row.scoreBand))
);

const inactiveCounts = computed(() => {
  const counts = {
    all: inactiveRows.value.length,
    pre_review: 0,
    terminal: 0
  };
  for (const row of inactiveRows.value) {
    const category = presentRpcStatus(row).category;
    if (category === "pre_review") counts.pre_review++;
    else if (category === "terminal") counts.terminal++;
  }
  return counts;
});

const tableRows = computed(() =>
  inactiveSegment.value === "all"
    ? inactiveRows.value
    : inactiveRows.value.filter(
        (row) => presentRpcStatus(row).category === inactiveSegment.value
      )
);

const table = ref<InstanceType<typeof WorkbenchTaskTable>>();
const heading = ref<HTMLElement>();
const guard = useViewGuard();
let previousView = "";
let restoring = false;
const error = ref("");
const knownId = ref(routeTask.value);

watch(routeTask, (id) => {
  knownId.value = id;
  if (id) drawerTab.value = "config";
});

const createFrozen = computed(
  () => !!activeAttempt.value || detail.value?.scoreBand === "pre_review"
);

function go(value: "list" | "create" | "debug", id = "") {
  if (view.value === "list" && !routeTask.value) guard.rememberFocus();
  return router.push({
    path: "/runtime/tasks",
    query: {
      project: projectId,
      tab: "rpc",
      ...(value !== "list" ? { view: value } : {}),
      ...(id ? { taskId: id } : {})
    }
  });
}

function open(row: TaskRow) {
  return go("list", row.taskId);
}

function debug(id: string) {
  return go("debug", id);
}

function eligible(row: TaskRow) {
  return (
    row.task?.idleDisposition === "PARK_WHEN_IDLE" &&
    row.task.metadata["server.inputOwner"] === "raw"
  );
}

const copy = (text: string) =>
  copyText(text, "已复制", "复制失败，请手动复制 Task ID。");

async function sync() {
  const ticket = guard.next();
  const changedView = previousView !== view.value;
  previousView = view.value;
  error.value = "";
  saved.rpcQuery = {
    ...(view.value !== "list" ? { view: view.value } : {}),
    ...(routeTask.value ? { taskId: routeTask.value } : {})
  };
  if (!groups.value) void workspace.loadGroups(projectId);
  if ((view.value === "list" || view.value === "create") && !list.value)
    void workspace.loadTasks(projectId);
  if (taskId.value) {
    if (workspace.detailKey.value !== projectId + "/" + taskId.value)
      void workspace.loadDetail(projectId, taskId.value);
  } else workspace.clearDetail();
  const scroll = saved.rpcFilter.scroll;
  restoring = true;
  await nextTick();
  if (!guard.isCurrent(ticket)) return;
  if (view.value !== "list" && changedView) heading.value?.focus();
  else if (view.value === "list" && changedView && !routeTask.value)
    guard.restoreFocus();
  if (view.value === "list" && scroll) await table.value?.restoreScrollTop(scroll);
  if (guard.isCurrent(ticket)) restoring = false;
}

function isRpcRoute() {
  return (
    route.path === "/runtime/tasks" &&
    route.query.tab !== "finite" &&
    route.query.tab !== "global" &&
    (!route.query.project || route.query.project === projectId)
  );
}

watch(
  () => route.fullPath,
  () => {
    if (isRpcRoute()) void sync();
  }
);
watch(
  () => [view.value, slotKey.value, taskId.value] as const,
  ([currentView, , id]) => {
    if (!isRpcRoute() || currentView !== "create") return;
    if (id) {
      if (workspace.detailKey.value !== projectId + "/" + id)
        void workspace.loadDetail(projectId, id);
    } else workspace.clearDetail();
  }
);
onMounted(sync);

watch(
  () =>
    [
      draft.groupId,
      group.value?.workerGroupId,
      group.value?.matching.pools.length,
      allowsTargeted.value
    ] as const,
  () => {
    if (activeAttempt.value || !draft.groupId || !group.value) return;
    draft.supply.supplyRows = draft.supply.supplyRows.filter((row) =>
      group.value?.matching.pools.includes(row.poolName)
    );
    if (
      !allowsTargeted.value &&
      draft.supply.refillMode === "rows" &&
      draft.supply.supplyRows.length === 0 &&
      group.value.matching.pools.length > 0
    ) {
      draft.supply.supplyRows = [
        { poolName: group.value.matching.pools[0]!, targetText: "{}", count: 100 }
      ];
    }
    // Keep manually edited JSON unchanged and validate it against the new Group.
  }
);

async function refresh() {
  const id = taskId.value;
  await Promise.allSettled([
    workspace.loadGroups(projectId),
    ...(view.value === "list" || view.value === "create"
      ? [workspace.loadTasks(projectId)]
      : []),
    ...(id ? [workspace.loadDetail(projectId, id)] : []),
    ...(session.directory.stale ? [session.loadDirectory()] : [])
  ]);
}

async function prepare() {
  if (!canPrepare.value) return;
  const key = attemptKey.value;
  if (!key) return;
  const ticket = guard.current();
  error.value = "";
  try {
    if (session.rpcPreparations[key] && !attempt.value)
      delete session.rpcPreparations[key];
    const existing = detail.value?.task;
    const metadata = existing
      ? Object.fromEntries(
          Object.entries(existing.metadata).filter(
            ([k]) => k !== "userId" && !k.startsWith("server.")
          )
        )
      : {};
    const owner = existing?.metadata.userId ?? draft.ownerUserId.trim();
    const refill =
      existing?.refill ?? readSupply(draft.supply, group.value?.matching.pools ?? []);
    if (!existing) rpcChannelPoolKey(refill);
    const request: RpcTaskPrepareRequest = attempt.value?.request ?? {
      projectId,
      workerGroupId: groupId.value,
      ...(owner ? { ownerUserId: owner } : {}),
      ...(existing?.name
        ? { name: existing.name }
        : draft.name.trim()
          ? { name: draft.name.trim() }
          : {}),
      metadata,
      refill
    };
    const result = await session.prepareRpc(key, request);
    if (result?.outcome === "ready" && result.taskId) {
      saved.rpcCreatedId = result.taskId;
      await workspace.loadTasks(projectId);
      if (guard.isCurrent(ticket)) await go("list");
    } else if (guard.isCurrent(ticket) && taskId.value) {
      await workspace.loadDetail(projectId, taskId.value);
    }
  } catch (cause) {
    if (guard.isCurrent(ticket))
      error.value = cause instanceof Error ? cause.message : "准备失败";
  }
}

async function closeRpcChannel() {
  const id = routeTask.value;
  if (!id || !canCloseRpc.value) return;
  const ticket = guard.current();
  error.value = "";
  await workspace.loadDetail(projectId, id);
  const current = detail.value;
  if (
    !guard.isCurrent(ticket) ||
    !current ||
    current.taskId !== id ||
    !canCloseRpc.value
  )
    return;
  try {
    await ElMessageBox.confirm(
      `Project: ${projectId}\nTask: ${id}\nGroup: ${current.task?.workerGroupId}\n关闭后此 Task ID 将停止接收新的 items:call 请求，并立即释放当前通道槽位；Redis 数据将在保留宽限期后自动清理（不写入历史归档）。`,
      "关闭 RPC 通道",
      { confirmButtonText: "确认关闭", cancelButtonText: "取消", type: "warning" }
    );
    if (!guard.isCurrent(ticket) || !canCloseRpc.value || detail.value !== current)
      return;
    const closed = await operations.closeRpcTask(projectId, current, fresh.value);
    if (!closed) {
      const failure = operations.project(projectId).error?.message;
      if (failure && !guard.isDisposed()) error.value = failure;
      return;
    }
    session.clearRpcPreparation(id);
    if (saved.rpcCreatedId === id) saved.rpcCreatedId = "";
    await workspace.loadTasks(projectId);
    if (guard.isCurrent(ticket)) await workspace.loadDetail(projectId, id);
  } catch (cause) {
    if (cause instanceof Error && !guard.isDisposed()) ElMessage.error(cause.message);
  }
}

async function purgeRpcChannel() {
  const id = routeTask.value;
  if (!id || !canPurgeRpc.value) return;
  const ticket = guard.current();
  error.value = "";
  await workspace.loadDetail(projectId, id);
  const current = detail.value;
  if (
    !guard.isCurrent(ticket) ||
    !current ||
    current.taskId !== id ||
    !canPurgeRpc.value
  )
    return;
  try {
    await ElMessageBox.confirm(
      `Project: ${projectId}\nTask: ${id}\nGroup: ${current.task?.workerGroupId}\n立即清理将直接删除该已停用 RPC 通道在 Redis 中的运行数据与保留记录（不写入历史归档，不可恢复）。`,
      "立即清理 Redis",
      { confirmButtonText: "确认清理", cancelButtonText: "取消", type: "warning" }
    );
    if (!guard.isCurrent(ticket) || !canPurgeRpc.value || detail.value !== current)
      return;
    const purged = await operations.purgeRpcTask(projectId, current, fresh.value);
    if (!purged) {
      const failure = operations.project(projectId).error?.message;
      if (failure && !guard.isDisposed()) error.value = failure;
      return;
    }
    session.clearRpcPreparation(id);
    if (saved.rpcCreatedId === id) saved.rpcCreatedId = "";
    ElMessage.success("已立即清理该 RPC 通道的 Redis 数据");
    await workspace.loadTasks(projectId);
    workspace.clearDetail();
    if (guard.isCurrent(ticket)) await go("list");
  } catch (cause) {
    if (cause instanceof Error && !guard.isDisposed()) ElMessage.error(cause.message);
  }
}

async function close(done: () => void) {
  const id = routeTask.value;
  done();
  if (
    guard.isDisposed() ||
    view.value !== "list" ||
    !id ||
    taskId.value !== id ||
    (route.query.project && route.query.project !== projectId)
  )
    return;
  await router.push({ query: { project: projectId, tab: "rpc" } });
  const ticket = guard.current();
  await nextTick();
  if (guard.isCurrent(ticket) && !routeTask.value) guard.restoreFocus();
}

function forgetRejected() {
  if (attempt.value?.outcome === "rejected" && attemptKey.value)
    delete session.rpcPreparations[attemptKey.value];
}

function scroll(event: { scrollTop: number }) {
  if (!restoring && view.value === "list") saved.rpcFilter.scroll = event.scrollTop;
}
</script>
<template>
  <section class="rpc-page raw-tasks tw-page">
    <div v-show="view === 'list'" class="tw-finite-stack">
      <div class="tw-action-bar">
        <div class="tw-filters-inline">
          <el-input
            v-model="saved.rpcFilter.search"
            placeholder="搜索名称 / Task ID / 创建者"
            aria-label="RPC 任务搜索"
            clearable
          />
          <el-select
            v-model="saved.rpcFilter.group"
            placeholder="全部 Group"
            aria-label="RPC Group 筛选"
            clearable
          >
            <el-option
              v-for="g in groups?.value ?? []"
              :key="g.workerGroupId"
              :label="g.workerGroupId"
              :value="g.workerGroupId"
            />
          </el-select>
        </div>
        <div class="tw-button-row">
          <span class="tw-read-at">
            Redis 快照 {{ rows.length }} 条{{
              list?.value?.truncated ? "（已截断）" : ""
            }}
            · {{ formatCompactTime(list?.readAt, "尚未读取") }}
          </span>
          <el-button v-if="isAdmin" type="primary" @click="go('create')">
            创建 RPC Task
          </el-button>
          <el-button @click="go('debug')">按 Task ID 调试</el-button>
          <el-button :loading="list?.loading" @click="refresh">刷新</el-button>
        </div>
      </div>

      <div v-if="saved.rpcCreatedId || list?.error" class="tw-alerts">
        <el-alert
          v-if="saved.rpcCreatedId"
          type="success"
          title="RPC Task 已确认启用"
          closable
          @close="saved.rpcCreatedId = ''"
        >
          <el-button link @click="go('list', saved.rpcCreatedId)">
            打开 {{ saved.rpcCreatedId }}
          </el-button>
        </el-alert>
        <el-alert
          v-if="list?.error"
          :title="(list.stale ? '读取失败，保留已有快照：' : '') + list.error"
          type="error"
          :closable="false"
        />
      </div>

      <section
        class="tw-board"
        data-testid="rpc-active-board"
        aria-label="服务中 RPC 通道看板"
      >
        <header class="tw-board__header">
          <div class="tw-board__title">
            <h2>服务中</h2>
            <span class="tw-board__count">{{ activeRows.length }}</span>
          </div>
          <span class="raw-muted">保留窗口统计 · 手动刷新</span>
        </header>

        <div v-if="activeRows.length" class="tw-board__grid">
          <article v-for="row in activeRows" :key="row.taskId" class="tw-run-card">
            <div class="tw-run-card__head">
              <div class="tw-run-card__identity">
                <el-button link type="primary" @click="open(row)">
                  {{ row.task?.name || row.task?.workerGroupId || row.taskId }}
                </el-button>
                <span v-if="!presentTaskSource(row).raw" class="tw-cell-source">
                  {{ presentTaskSource(row).label }} · 只读
                </span>
              </div>
              <TaskStatusBadge :row="row" mode="rpc" />
            </div>

            <div class="tw-rpc-key-row">
              <code class="tw-rpc-key-row__id" :title="row.taskId">
                {{ row.taskId }}
              </code>
              <el-button size="small" link @click="copy(row.taskId)">复制 ID</el-button>
            </div>

            <RpcWindowStats :stats="row.stats" />

            <footer class="tw-run-card__foot">
              <div class="tw-run-card__meta">
                <code :title="row.task?.workerGroupId">
                  {{ row.task?.workerGroupId ?? "—" }}
                </code>
                <span
                  v-if="row.task"
                  :title="formatRefillList(row.task.refill).join('、') || '无供给'"
                >
                  {{ formatRefillList(row.task.refill).join("、") || "无供给" }}
                </span>
              </div>
              <div class="tw-rpc-row-actions">
                <el-button
                  link
                  type="primary"
                  :disabled="!eligible(row)"
                  @click="debug(row.taskId)"
                >
                  调试
                </el-button>
                <el-button link @click="open(row)">配置</el-button>
              </div>
            </footer>
          </article>
        </div>
        <p v-else class="tw-board__empty raw-muted">当前批次没有服务中的 RPC 通道。</p>
      </section>

      <section class="tw-panel" aria-label="待启用与已停用 RPC 任务">
        <header class="tw-list-bar">
          <div class="tw-segment" role="group" aria-label="RPC 状态筛选">
            <button
              type="button"
              :class="{ 'is-active': inactiveSegment === 'all' }"
              @click="inactiveSegment = 'all'"
            >
              全部 <span>{{ inactiveCounts.all }}</span>
            </button>
            <button
              type="button"
              :class="{ 'is-active': inactiveSegment === 'pre_review' }"
              @click="inactiveSegment = 'pre_review'"
            >
              待启用 <span>{{ inactiveCounts.pre_review }}</span>
            </button>
            <button
              type="button"
              :class="{ 'is-active': inactiveSegment === 'terminal' }"
              @click="inactiveSegment = 'terminal'"
            >
              已停用 <span>{{ inactiveCounts.terminal }}</span>
            </button>
          </div>
          <span class="raw-muted">待启用与已停用 · 共 {{ tableRows.length }} 条</span>
        </header>

        <WorkbenchTaskTable
          ref="table"
          mode="rpc"
          :rows="tableRows"
          :loading="list?.loading"
          :error="list?.error"
          @open="open"
          @scroll="scroll"
        >
          <template #actions="{ row }">
            <div class="tw-rpc-row-actions">
              <el-button
                link
                type="primary"
                :disabled="!eligible(row)"
                @click="debug(row.taskId)"
              >
                调试
              </el-button>
              <el-dropdown
                trigger="click"
                @command="
                  (command: string) =>
                    command === 'debug'
                      ? debug(row.taskId)
                      : command === 'copy'
                        ? copy(row.taskId)
                        : open(row)
                "
              >
                <el-button link>操作 ▾</el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="view">查看配置</el-dropdown-item>
                    <el-dropdown-item command="debug" :disabled="!eligible(row)">
                      网页调试
                    </el-dropdown-item>
                    <el-dropdown-item command="copy">复制 Task ID</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </WorkbenchTaskTable>
      </section>
    </div>

    <section v-if="view !== 'list'" class="tw-panel tw-panel--padded">
      <header class="tw-section-header">
        <div>
          <h2 ref="heading" tabindex="-1">
            {{ view === "create" ? "创建 RPC Task" : "RPC 网页调试" }}
          </h2>
          <p class="raw-muted">
            Project · {{ projectId }} · 当前用户 {{ user.displayName }}（{{
              user.userId
            }}）
          </p>
        </div>
        <el-button @click="go('list')">返回任务列表</el-button>
      </header>

      <template v-if="view === 'create'">
        <el-alert
          v-if="!isAdmin"
          title="仅管理员可创建或分配 RPC 通道；请联系管理员获取已有 Task ID。"
          type="info"
          :closable="false"
        />
        <div class="tw-create-layout">
          <div class="tw-create-main">
            <section class="tw-card">
              <header class="tw-card__header">
                <div class="tw-step-title">
                  <span class="tw-step-badge">1</span>
                  <h3>通道归属与目标</h3>
                </div>
                <span class="raw-muted">默认优先级 0 · 最大重试 3 · 创建即启用</span>
              </header>
              <el-form label-position="top" class="tw-create-form">
                <div class="tw-form-grid">
                  <el-form-item label="WorkerGroup">
                    <el-select
                      v-model="draft.groupId"
                      filterable
                      :disabled="attempt?.busy || !isAdmin"
                      aria-label="RPC WorkerGroup"
                      placeholder="选择已注册 Group"
                    >
                      <el-option
                        v-for="g in groups?.value ?? []"
                        :key="g.workerGroupId"
                        :value="g.workerGroupId"
                        :label="
                          g.workerGroup
                            ? `${g.workerGroupId}（${g.matching.pools.length} Pool · ${g.workerGroup.eventCodes.length} 事件）`
                            : `${g.workerGroupId}（未注册）`
                        "
                        :disabled="!g.workerGroup"
                      />
                    </el-select>
                  </el-form-item>
                  <el-form-item label="归属用户 ID（可选）">
                    <el-select
                      :model-value="draft.ownerUserId"
                      filterable
                      allow-create
                      clearable
                      default-first-option
                      :disabled="createFrozen || !isAdmin"
                      :placeholder="`默认当前管理员（${user.userId}）`"
                      aria-label="RPC 归属用户 ID"
                      :loading="consoleIdentity.directoryLoading.value"
                      :no-data-text="
                        consoleIdentity.directoryError.value || '没有获准的用户'
                      "
                      @visible-change="
                        (open: boolean) => open && consoleIdentity.loadDirectory()
                      "
                      @update:model-value="setOwnerUserId"
                    >
                      <el-option
                        v-for="item in ownerOptions"
                        :key="item.userId"
                        :value="item.userId"
                        :label="item.label"
                      />
                    </el-select>
                  </el-form-item>
                </div>
                <el-form-item label="任务名称（可选）">
                  <el-input
                    v-model="createName"
                    :disabled="createFrozen || !isAdmin"
                    :maxlength="128"
                    placeholder="例如 staging-smoke-rpc，便于列表辨识"
                    aria-label="RPC 任务名称"
                  />
                </el-form-item>
              </el-form>
            </section>

            <section class="tw-card">
              <header class="tw-card__header">
                <div class="tw-step-title">
                  <span class="tw-step-badge">2</span>
                  <h3>资源池绑定与补给</h3>
                </div>
                <span class="raw-muted"
                  >单通道绑定 0 或 1 个 Pool · 不限单一 eventCode</span
                >
              </header>
              <el-alert
                v-if="draftPoolState.mixedError"
                :title="draftPoolState.mixedError"
                type="error"
                :closable="false"
              />
              <JsonBlock
                v-if="activeAttempt"
                :value="(activeAttempt.request.refill ?? []).map((row) => ({ ...row }))"
              />
              <TaskSupplyEditor
                v-else
                v-model:mode="draft.supply.refillMode"
                v-model:text="draft.supply.refillText"
                v-model:rows="draft.supply.supplyRows"
                :pools="group?.matching.pools ?? []"
                :allow-empty="allowsTargeted"
                :disabled="createFrozen || !resourceFresh || !isAdmin"
                single-pool
                hint="同一通道只能绑定单一 Pool（或空供给 [] 用于 workerId 定向）。绑定受限 TargetPool 时，Item 查询须被此处供给覆盖且不可用 workerId 绕过；同一通道可自由调用目标 Group 支持的任意 eventCode。"
              />
            </section>

            <section v-if="detail?.task && fresh" class="tw-card">
              <header class="tw-card__header">
                <h3>当前槽位已有通道详情</h3>
                <div class="tw-button-row">
                  <el-button size="small" @click="go('list', detail.taskId)">
                    打开已有任务
                  </el-button>
                  <el-button
                    v-if="rawRpc"
                    size="small"
                    type="primary"
                    @click="debug(detail.taskId)"
                  >
                    前往网页调试
                  </el-button>
                </div>
              </header>
              <TaskDescriptorPanel :task="detail" mode="rpc" />
            </section>
          </div>

          <aside class="tw-create-rail">
            <section class="tw-card tw-rail-summary">
              <header class="tw-card__header">
                <h3>通道槽位与操作</h3>
                <el-tag v-if="activeSlotRow" type="warning" effect="light" size="small">
                  已有活跃通道
                </el-tag>
                <el-tag
                  v-else-if="draftPoolState.mixedError"
                  type="danger"
                  effect="light"
                  size="small"
                >
                  配置无效
                </el-tag>
                <el-tag
                  v-else-if="draft.groupId"
                  type="success"
                  effect="light"
                  size="small"
                >
                  新槽位 · 可创建
                </el-tag>
                <el-tag v-else type="info" effect="light" size="small">待选择</el-tag>
              </header>

              <dl class="tw-slot-grid">
                <div>
                  <dt>Project</dt>
                  <dd>
                    <code>{{ projectId }}</code>
                  </dd>
                </div>
                <div>
                  <dt>归属用户</dt>
                  <dd>
                    <code>{{ slotOwner }}</code>
                  </dd>
                </div>
                <div>
                  <dt>WorkerGroup</dt>
                  <dd>
                    <code>{{ draft.groupId || "未选择" }}</code>
                  </dd>
                </div>
                <div>
                  <dt>绑定 Pool</dt>
                  <dd>
                    <code>{{ slotPoolLabel }}</code>
                  </dd>
                </div>
              </dl>

              <p v-if="taskId" class="rpc-page__identity">
                Task ID：<code class="tw-code-inline">{{ taskId }}</code>
              </p>

              <el-alert
                v-if="activeSlotRow"
                :title="`此 4 元组槽位已有活跃通道 ${activeSlotRow.taskId}，切换 Pool/用户/Group 可创建其他独立通道。`"
                type="info"
                :closable="false"
              />

              <div class="tw-rail-actions">
                <el-button
                  type="primary"
                  :disabled="!canPrepare"
                  :loading="attempt?.busy"
                  @click="prepare"
                >
                  {{
                    attempt?.outcome === "unconfirmed" ||
                    detail?.scoreBand === "pre_review"
                      ? "继续准备原 Task"
                      : "创建并启用"
                  }}
                </el-button>
                <el-button :loading="state.loading || groups?.loading" @click="refresh">
                  刷新核对
                </el-button>
                <el-button v-if="activeSlotRow" @click="debug(activeSlotRow.taskId)">
                  前往网页调试
                </el-button>
              </div>

              <el-alert
                v-if="!api"
                title="Mock 仅展示创建配置，不执行准备。"
                type="info"
                :closable="false"
              />

              <details v-if="requestPreview" class="tw-fold tw-fold--boxed">
                <summary>请求预览 · POST /api/v1/tasks/rpc</summary>
                <div class="tw-preview-actions">
                  <el-button
                    size="small"
                    link
                    @click="copy(JSON.stringify(requestPreview, null, 2))"
                  >
                    复制请求 JSON
                  </el-button>
                </div>
                <JsonBlock
                  :value="{
                    ...requestPreview,
                    refill: (requestPreview.refill ?? []).map((row) => ({ ...row }))
                  }"
                />
              </details>
            </section>

            <GroupCapabilitiesCard :group="group" :group-id="draft.groupId" compact />
          </aside>
        </div>
      </template>

      <template v-if="view === 'debug'">
        <form class="rpc-task-target" @submit.prevent="debug(knownId.trim())">
          <el-input
            v-model="knownId"
            placeholder="输入已知 Task ID"
            aria-label="调试 Task ID"
          />
          <el-button native-type="submit" :disabled="!knownId.trim()">
            读取 Task
          </el-button>
          <el-button :disabled="!taskId" @click="refresh">刷新</el-button>
        </form>
        <div v-if="taskId" class="tw-debug-meta">
          <span class="rpc-page__identity">
            Task ID：<code class="tw-code-inline">{{ taskId }}</code>
          </span>
          <TaskStatusBadge v-if="detail" :row="detail" mode="rpc" show-raw-band />
          <span class="tw-read-at">
            最近读取 {{ formatDateTime(state.readAt, "尚未成功读取") }}
          </span>
        </div>
        <el-alert
          v-if="detail?.task && !debuggable && !state.loading"
          title="该任务的 Project、生命周期或输入 Owner 不支持当前通用 RPC 调试。"
          type="info"
          :closable="false"
        />
        <RpcTaskDebug
          v-if="taskId && debuggable"
          :key="taskId"
          :task-id="taskId"
          :task="detail"
          :group="group"
          :enabled="api && callable"
          :readable="api && rawRpc"
          :mode="config.mode"
        />
      </template>

      <div class="tw-alerts">
        <el-alert
          v-if="groups?.error"
          :title="'Group 能力读取失败：' + groups.error"
          type="error"
          :closable="false"
        />
        <el-alert
          v-if="state.error && !state.missing"
          :title="(state.stale ? '读取失败，保留已有快照：' : '') + state.error"
          type="error"
          :closable="false"
        />
        <el-alert
          v-if="state.missing && view === 'debug'"
          title="Task 不存在，请核对身份；调试不会创建任务。"
          type="info"
          :closable="false"
        />
        <el-alert
          v-if="group && !group.workerGroup"
          title="Group 尚未注册，请完成资源注册后刷新。"
          type="warning"
          :closable="false"
        />
        <el-alert
          v-if="attempt?.error"
          :title="attempt.error"
          type="error"
          :closable="false"
        >
          {{
            attempt.outcome === "unconfirmed"
              ? "准备未确认，保留原 Task ID 和请求，不自动重试。"
              : "请求被拒绝，请核对配置和任务状态。"
          }}
          <el-button v-if="attempt.outcome === 'rejected'" link @click="forgetRejected">
            结束本次准备
          </el-button>
        </el-alert>
        <el-alert v-if="error" :title="error" type="error" :closable="false" />
      </div>
    </section>

    <el-drawer
      :model-value="view === 'list' && !!routeTask"
      title="RPC Task 配置"
      size="760px"
      :before-close="close"
      destroy-on-close
    >
      <div class="tw-drawer-body">
        <header class="tw-drawer-summary">
          <div class="tw-drawer-summary__top">
            <TaskStatusBadge v-if="detail" :row="detail" mode="rpc" show-raw-band />
            <code v-else class="tw-code-inline">{{ routeTask }}</code>
            <div class="tw-button-row">
              <el-button size="small" @click="copy(routeTask)">复制 Task ID</el-button>
              <el-button size="small" @click="refresh">刷新</el-button>
              <el-button
                size="small"
                type="primary"
                :disabled="!rawRpc"
                @click="debug(routeTask)"
              >
                网页调试
              </el-button>
              <el-button
                v-if="isAdmin && rawRpc && detail?.scoreBand !== 'terminal'"
                size="small"
                type="danger"
                plain
                :disabled="!canCloseRpc"
                :loading="operations.busy"
                @click="closeRpcChannel"
              >
                关闭通道
              </el-button>
              <el-button
                v-if="
                  isAdmin &&
                  rawRpc &&
                  detail?.scoreBand === 'terminal' &&
                  detail?.retention?.phase !== 'PURGED'
                "
                size="small"
                type="danger"
                plain
                :disabled="!canPurgeRpc"
                :loading="operations.busy"
                @click="purgeRpcChannel"
              >
                立即清理 Redis
              </el-button>
            </div>
          </div>
          <RpcWindowStats :stats="detail?.stats" detailed />
          <div class="tw-rpc-endpoint">
            <span class="tw-rpc-endpoint__method">POST</span>
            <code class="tw-code-inline">{{ rpcCallEndpointPath(routeTask) }}</code>
            <el-button size="small" link @click="copy(rpcCallEndpointPath(routeTask))">
              复制路径
            </el-button>
          </div>
          <div class="tw-drawer-summary__times">
            <span>创建 {{ formatDateTime(detail?.createdAtMillis, "未提供") }}</span>
            <span class="tw-read-at">
              最近读取 {{ formatDateTime(state.readAt, "尚未成功读取")
              }}{{ state.stale ? " · 快照已过期" : "" }}
            </span>
          </div>
        </header>

        <el-alert
          v-if="state.error"
          :title="state.error"
          type="error"
          :closable="false"
        />

        <template v-if="detail?.task">
          <el-alert
            v-if="!rawRpc && fresh"
            title="该任务仅可查看；通用调试要求原始输入 Owner 和 PARK_WHEN_IDLE。"
            type="info"
            :closable="false"
          />
          <el-tabs v-model="drawerTab" class="tw-drawer-tabs">
            <el-tab-pane label="配置与能力" name="config">
              <div class="tw-drawer-pane">
                <TaskDescriptorPanel :task="detail" mode="rpc" />
                <GroupCapabilitiesCard
                  :group="group"
                  :group-id="detail.task.workerGroupId"
                  compact
                />
                <p class="raw-muted">
                  代码使用此 Task ID 调用 <code>items:call</code>，按
                  <code>messageId</code> 通过 <code>results:take</code>
                  核对结果。网页调试可生成完整请求与 cURL。
                </p>
                <el-button
                  v-if="rawRpc && detail.scoreBand === 'pre_review'"
                  type="primary"
                  :disabled="!canPrepare"
                  :loading="attempt?.busy"
                  @click="prepare"
                >
                  继续准备原 Task
                </el-button>
                <el-alert
                  v-if="attempt?.error || error"
                  :title="attempt?.error || error"
                  type="error"
                  :closable="false"
                />
              </div>
            </el-tab-pane>
            <el-tab-pane label="原始 JSON" name="raw">
              <div class="tw-drawer-pane">
                <JsonBlock :value="detail.task" />
              </div>
            </el-tab-pane>
          </el-tabs>
        </template>
      </div>
    </el-drawer>
  </section>
</template>
