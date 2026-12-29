<script setup lang="ts">
import { computed, nextTick, ref, watch } from "vue";
import { CopyDocument, Plus, Refresh, Search } from "@element-plus/icons-vue";
import { ElTable, ElTableColumn, type TableInstance } from "element-plus";
import "element-plus/es/components/table/style/css";
import "element-plus/es/components/table-column/style/css";
import { taskScope } from "@/access-policy";
import { consoleIdentity, identityLabel, useDirectoryNames } from "@/console-identity";
import type { TaskHistorySource } from "@/task-history/source";
import { normalizeTaskUserId } from "@/task-user-id";
import { copyText } from "@/task-workbench/helpers";
import { compactTimestamp } from "./history";
import {
  checkLabel,
  countryLabel,
  seedTypeLabel,
  type Catalog,
  type CheckTask
} from "./model";
import TaskActions from "./TaskActions.vue";
import TaskProgress from "./TaskProgress.vue";
import TaskStatus from "./TaskStatus.vue";
import type { BatchCheckTaskSource } from "./task-source";
import {
  quantity,
  taskStage,
  timestamp,
  type PreviewState,
  type TaskAction,
  type WorkbenchSession
} from "./workbench";

const allTasks = taskScope(consoleIdentity.requireCurrent()) === "all";

const props = defineProps<{
  source: BatchCheckTaskSource;
  historySource?: TaskHistorySource;
  catalog: Catalog;
  tasks: CheckTask[];
  previews: Record<string, PreviewState>;
  session: WorkbenchSession;
  busy: boolean;
  actionBusy: boolean;
  submissionBusy: boolean;
  error: string;
  truncated: boolean;
  readAt: number;
  highlightedTaskId?: string;
}>();
const emit = defineEmits<{
  create: [];
  refresh: [];
  action: [task: CheckTask, action: TaskAction, trigger?: HTMLElement];
  openKnown: [taskId: string, trigger?: HTMLElement];
}>();

const session = props.session;
const filters = session.filters;
const table = ref<TableInstance>();
const heading = ref<HTMLElement>();
const ownerError = ref("");

function applyOwner() {
  try {
    session.ownerFilter = session.ownerQuery.trim()
      ? normalizeTaskUserId(session.ownerQuery)
      : "";
    ownerError.value = "";
    resetScroll();
    emit("refresh");
  } catch (error) {
    ownerError.value = (error as Error).message;
  }
}

function openKnown(event: Event) {
  const id = session.knownTaskQuery.trim();
  const trigger = (event as SubmitEvent).submitter;
  if (id) emit("openKnown", id, trigger instanceof HTMLElement ? trigger : undefined);
}

const business = computed(() =>
  props.tasks.filter((task) => !task.managed && !!task.checkId)
);

const stages = [
  { key: "all", label: "全部" },
  { key: "pre_review", label: "待审核" },
  { key: "running", label: "处理中" },
  { key: "terminal", label: "已结束" }
] as const;

const stageCounts = computed(() => {
  const counts = { all: business.value.length, pre_review: 0, running: 0, terminal: 0 };
  for (const task of business.value) {
    const stage = taskStage(task);
    if (stage === "pre_review") counts.pre_review++;
    else if (stage === "running") counts.running++;
    else if (stage === "terminal") counts.terminal++;
  }
  return counts;
});

const rangeError = computed(
  () => filters.from && filters.to && filters.from > filters.to
);

function matchesNonStageFilters(task: CheckTask) {
  return (
    !rangeError.value &&
    (!filters.query.trim() ||
      ((task.name ?? "") + " " + task.taskId)
        .toLowerCase()
        .includes(filters.query.trim().toLowerCase())) &&
    (filters.seedType === "all" || task.seedType === filters.seedType) &&
    (filters.check === "all" || task.checkId === filters.check) &&
    (filters.country === "all" || task.country === filters.country) &&
    (!filters.from ||
      (task.createdAtMillis ?? Number.NEGATIVE_INFINITY) >=
        new Date(filters.from + "T00:00:00").getTime()) &&
    (!filters.to ||
      (task.createdAtMillis ?? Number.POSITIVE_INFINITY) <=
        new Date(filters.to + "T23:59:59.999").getTime())
  );
}

const baseFiltered = computed(() =>
  business.value
    .filter(matchesNonStageFilters)
    .sort(
      (a, b) =>
        (b.createdAtMillis ?? -1) - (a.createdAtMillis ?? -1) ||
        a.taskId.localeCompare(b.taskId)
    )
);

const runningRows = computed(() =>
  baseFiltered.value.filter((task) => taskStage(task) === "running")
);

const showRunningBoard = computed(
  () =>
    runningRows.value.length > 0 &&
    (filters.state === "all" || filters.state === "running")
);

const filtered = computed(() =>
  filters.state === "all"
    ? baseFiltered.value
    : baseFiltered.value.filter((task) => taskStage(task) === filters.state)
);

useDirectoryNames(
  () =>
    allTasks &&
    filtered.value.some(
      (row) => row.userId && row.userId !== consoleIdentity.current.value?.userId
    )
);
function rememberScroll({
  scrollTop,
  scrollLeft
}: {
  scrollTop: number;
  scrollLeft: number;
}) {
  session.listTableScrollTop = scrollTop;
  session.listTableScrollLeft = scrollLeft;
}

function resetScroll() {
  session.listTableScrollTop = 0;
  session.listTableScrollLeft = 0;
  table.value?.setScrollTop(0);
  table.value?.setScrollLeft(0);
}

watch(
  () => [
    filters.query,
    filters.seedType,
    filters.check,
    filters.country,
    filters.state,
    filters.from,
    filters.to
  ],
  resetScroll
);

watch(
  () => props.busy,
  async (busy) => {
    if (busy) return;
    await nextTick();
    table.value?.setScrollTop(session.listTableScrollTop);
    table.value?.setScrollLeft(session.listTableScrollLeft);
  },
  { immediate: true }
);

function reset() {
  Object.assign(filters, {
    query: "",
    check: "all",
    seedType: "all",
    country: "all",
    state: "all",
    from: "",
    to: ""
  });
}

function open(task: CheckTask, event: MouseEvent) {
  emit("action", task, "preview", event.currentTarget as HTMLElement);
}

function revealTask(id: string) {
  if (!filtered.value.some((task) => task.taskId === id)) return false;
  const target = document.getElementById("check-task-" + id);
  if (!target) return false;
  table.value?.setScrollTop(target.closest("tr")?.offsetTop ?? 0);
  target.focus({ preventScroll: true });
  return true;
}

function focusHeading() {
  heading.value?.focus({ preventScroll: true });
}

defineExpose({ revealTask, focusHeading });
</script>

<template>
  <section class="checks-list-page">
    <header class="checks-heading checks-heading--compact">
      <div class="checks-heading__left">
        <h1 ref="heading" tabindex="-1">
          {{ allTasks ? "批量检查" : "我的任务 · 当前批次" }}
        </h1>
        <small class="checks-read-badge checks-list-read-at" role="status">
          <template v-if="readAt">
            {{ error ? "快照已过期" : "快照" }} · 当前载入
            {{ quantity(business.length) }} 个{{ truncated ? " · 列表未完整加载" : "" }}
            ·
            <time :datetime="new Date(readAt).toISOString()">{{
              compactTimestamp(readAt)
            }}</time>
          </template>
          <template v-else>{{ busy ? "读取中…" : "尚未读取" }}</template>
        </small>
      </div>
      <div class="checks-actions">
        <el-button
          size="small"
          :icon="Refresh"
          :loading="busy"
          @click="emit('refresh')"
        >
          刷新
        </el-button>
        <el-button
          size="small"
          type="primary"
          :icon="Plus"
          :disabled="actionBusy"
          @click="emit('create')"
        >
          创建任务
        </el-button>
      </div>
    </header>

    <p v-if="ownerError" role="alert" class="checks-error">{{ ownerError }}</p>
    <p v-if="error" class="checks-error" role="alert">
      {{ tasks.length ? "当前显示上次快照；状态变更已禁用。" : "" }}{{ error }}
      <button class="checks-link" @click="emit('refresh')">重新读取</button>
    </p>

    <section
      v-if="showRunningBoard"
      class="checks-board"
      data-testid="batch-checks-running-board"
      aria-label="处理中任务看板"
    >
      <header class="checks-board__header">
        <div class="checks-board__title">
          <h2>处理中</h2>
          <span class="checks-board__count">{{ quantity(runningRows.length) }}</span>
        </div>
        <span class="checks-hint-inline">手动刷新更新进度</span>
      </header>
      <div class="checks-board__grid">
        <article v-for="row in runningRows" :key="row.taskId" class="checks-run-card">
          <div class="checks-run-card__head">
            <div class="checks-run-card__identity">
              <button
                class="checks-task-link"
                :title="row.name || row.taskId"
                @click="open(row, $event)"
              >
                {{ row.name || row.taskId }}
              </button>
              <code class="checks-task-id">{{ row.taskId }}</code>
            </div>
            <TaskStatus :task="row" :preview="previews[row.taskId]" />
          </div>
          <TaskProgress :task="row" />
          <footer class="checks-run-card__foot">
            <span class="checks-run-card__meta">
              {{ row.checkLabel ?? checkLabel(row.checkId, catalog) }}
              <template v-if="row.country">· {{ countryLabel(row.country) }}</template>
              · {{ compactTimestamp(row.createdAtMillis) }}
            </span>
            <TaskActions
              :task="row"
              :source="source"
              :history-source="historySource"
              :blocked="actionBusy || submissionBusy || busy || !!error"
              @action="(action, trigger) => emit('action', row, action, trigger)"
            />
          </footer>
        </article>
      </div>
    </section>

    <section class="checks-surface">
      <div class="checks-panel-bar">
        <div class="checks-segment-bar" role="tablist" aria-label="当前载入任务状态">
          <button
            v-for="stage in stages"
            :id="'tab-' + stage.key"
            :key="stage.key"
            type="button"
            role="tab"
            :aria-selected="filters.state === stage.key"
            :class="{ 'is-active': filters.state === stage.key }"
            @click="filters.state = stage.key"
          >
            {{ stage.label }}
            <span>{{ quantity(stageCounts[stage.key]) }}</span>
          </button>
        </div>
        <div class="checks-utility-forms">
          <form v-if="allTasks" class="checks-inline-form" @submit.prevent="applyOwner">
            <input
              v-model="session.ownerQuery"
              aria-label="归属 userId"
              placeholder="归属 userId"
            />
            <el-button size="small" native-type="submit" :disabled="busy">
              按归属读取
            </el-button>
          </form>
          <form class="checks-inline-form" @submit.prevent="openKnown">
            <input
              v-model="session.knownTaskQuery"
              aria-label="已知 Task ID"
              placeholder="已知 Task ID"
            />
            <el-button
              size="small"
              native-type="submit"
              :disabled="!session.knownTaskQuery.trim()"
            >
              打开任务
            </el-button>
          </form>
        </div>
      </div>

      <div class="checks-filters checks-filters--dense">
        <label class="checks-search">
          <Search />
          <input
            v-model="filters.query"
            aria-label="搜索查询任务"
            placeholder="搜索任务名称或编号"
          />
        </label>
        <select
          v-model="filters.seedType"
          aria-label="筛选种子格式"
          @change="filters.check = 'all'"
        >
          <option value="all">全部格式</option>
          <option value="phonenumber">电话号码</option>
          <option value="text">文本</option>
        </select>
        <select v-model="filters.check" aria-label="筛选检查能力">
          <option value="all">全部检查能力</option>
          <option
            v-for="app in catalog.checks.filter(
              (check) =>
                filters.seedType === 'all' ||
                catalog.checkTypes.some(
                  (type) =>
                    type.id === check.checkType && type.seedType === filters.seedType
                )
            )"
            :key="app.checkId"
            :value="app.checkId"
          >
            {{ app.label }}
          </option>
        </select>
        <select v-model="filters.country" aria-label="筛选地区">
          <option value="all">全部地区</option>
          <option v-for="country in catalog.countries" :key="country" :value="country">
            {{ countryLabel(country) }}
          </option>
        </select>
        <button
          type="button"
          class="checks-link"
          :aria-expanded="session.filtersExpanded"
          aria-controls="checks-date-filters"
          @click="session.filtersExpanded = !session.filtersExpanded"
        >
          高级筛选{{ filters.from || filters.to ? " · 已启用" : "" }}
        </button>
        <button type="button" class="checks-link" @click="reset">重置</button>
        <span class="checks-table-count" role="status">
          <template v-if="!allTasks">个人当前批次 · 不代表全部历史任务 · </template>
          匹配 {{ quantity(filtered.length) }} / {{ quantity(business.length) }}
        </span>
      </div>

      <div
        v-if="session.filtersExpanded"
        id="checks-date-filters"
        class="checks-advanced-filters"
      >
        <label class="checks-date">
          创建时间
          <input v-model="filters.from" type="date" aria-label="创建开始日期" />
        </label>
        <label class="checks-date">
          至
          <input v-model="filters.to" type="date" aria-label="创建结束日期" />
        </label>
      </div>
      <p v-if="rangeError" class="checks-error checks-inset-sm" role="alert">
        开始日期不能晚于结束日期。
      </p>

      <ElTable
        ref="table"
        :data="filtered"
        row-key="taskId"
        class="checks-task-table"
        aria-label="当前载入任务"
        :max-height="
          session.filtersExpanded ? 'calc(100vh - 330px)' : 'calc(100vh - 285px)'
        "
        :scrollbar-tabindex="0"
        :row-class-name="
          ({ row }: { row: CheckTask }) =>
            row.taskId === highlightedTaskId ? 'checks-created-row' : ''
        "
        @scroll="rememberScroll"
      >
        <ElTableColumn label="任务" min-width="230">
          <template #default="{ row }">
            <div class="checks-cell-task">
              <button
                :id="'check-task-' + row.taskId"
                class="checks-task-link"
                :title="row.name || row.taskId"
                @click="open(row, $event)"
              >
                {{ row.name || row.taskId }}
              </button>
              <div class="checks-cell-id-row">
                <small class="checks-task-id" :title="row.taskId">{{
                  row.taskId
                }}</small>
                <button
                  type="button"
                  class="checks-copy-btn"
                  :aria-label="'复制任务编号：' + row.taskId"
                  title="复制 Task ID"
                  @click.stop="copyText(row.taskId, '已复制 Task ID')"
                >
                  <CopyDocument />
                </button>
              </div>
            </div>
          </template>
        </ElTableColumn>

        <ElTableColumn label="检查能力" width="175">
          <template #default="{ row }">
            <span class="checks-cell-cap">
              {{ row.checkLabel ?? checkLabel(row.checkId, catalog) }}
            </span>
            <small>
              {{ seedTypeLabel(row.seedType)
              }}{{ row.country ? " · " + countryLabel(row.country) : "" }}
            </small>
          </template>
        </ElTableColumn>

        <ElTableColumn v-if="allTasks" label="创建者" width="90">
          <template #default="{ row }">
            <span :title="row.userId">{{ identityLabel(row.userId) }}</span>
          </template>
        </ElTableColumn>

        <ElTableColumn label="执行与结果" min-width="180">
          <template #default="{ row }">
            <span v-if="row.state === 'pre_review'" class="checks-outcome-muted">
              {{ quantity(row.totalCount) }} 项 · 待启动
            </span>
            <TaskProgress v-else-if="taskStage(row) === 'running'" :task="row" />
            <div v-else class="checks-outcome-line">
              <span
                >成功 <strong>{{ quantity(row.succeededCount) }}</strong></span
              >
              <span v-if="(row.failedCount ?? 0) > 0" class="checks-metric-danger">
                失败 <strong>{{ quantity(row.failedCount) }}</strong>
              </span>
              <span class="checks-metric-muted">
                / 共 {{ quantity(row.totalCount) }}
              </span>
            </div>
          </template>
        </ElTableColumn>

        <ElTableColumn label="状态" width="150">
          <template #default="{ row }">
            <TaskStatus :task="row" :preview="previews[row.taskId]" />
          </template>
        </ElTableColumn>

        <ElTableColumn label="创建时间" width="115">
          <template #default="{ row }">
            <span class="checks-date-cell" :title="timestamp(row.createdAtMillis)">
              {{ compactTimestamp(row.createdAtMillis) }}
            </span>
          </template>
        </ElTableColumn>

        <ElTableColumn label="操作" width="136" fixed="right" align="right">
          <template #default="{ row }">
            <TaskActions
              :task="row"
              :source="source"
              :history-source="historySource"
              :blocked="actionBusy || submissionBusy || busy || !!error"
              @action="(action, trigger) => emit('action', row, action, trigger)"
            />
          </template>
        </ElTableColumn>

        <template #empty>
          <div class="checks-empty">
            <h3>
              {{
                busy
                  ? "正在读取任务"
                  : error
                    ? "暂时无法读取任务"
                    : business.length
                      ? "当前载入范围内没有匹配任务"
                      : allTasks
                        ? "暂无查询任务"
                        : "当前载入范围内没有我的任务"
              }}
            </h3>
            <p>
              {{
                !allTasks
                  ? "这里只展示本次载入窗口中的个人任务，不代表全部历史任务。"
                  : business.length
                    ? "调整筛选条件查看已载入任务。"
                    : "选择种子格式和检查能力，导入种子创建第一批检查。"
              }}
            </p>
          </div>
        </template>
      </ElTable>
    </section>
  </section>
</template>
