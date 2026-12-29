<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { CopyDocument, Refresh, Search } from "@element-plus/icons-vue";
import { ElTable, ElTableColumn } from "element-plus";
import "element-plus/es/components/table/style/css";
import "element-plus/es/components/table-column/style/css";
import { taskScope } from "@/access-policy";
import {
  captureTaskCaller,
  consoleIdentity,
  identityLabel,
  useDirectoryNames
} from "@/console-identity";
import { TaskApiError } from "@/task-caller";
import type { HistoryEntry, TaskHistorySource } from "@/task-history/source";
import { normalizeTaskUserId } from "@/task-user-id";
import { copyText } from "@/task-workbench/helpers";
import {
  compactTimestamp,
  historyEntryToCheckTask,
  isBatchCheckHistoryEntry
} from "./history";
import {
  checkLabel,
  countryLabel,
  seedTypeLabel,
  type Catalog,
  type CheckTask
} from "./model";
import { quantity, timestamp } from "./workbench";

const props = defineProps<{
  historySource: TaskHistorySource;
  catalog: Catalog;
  actionBusy: boolean;
  active: boolean;
}>();
const emit = defineEmits<{
  preview: [historyId: string, trigger?: HTMLElement];
  export: [task: CheckTask, trigger?: HTMLElement];
}>();

const route = useRoute();
const router = useRouter();
const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();
const allTasks = taskScope(identity) === "all";
const heading = ref<HTMLElement>();

const queryText = (name: string) =>
  typeof route.query[name] === "string" ? (route.query[name] as string) : "";

const cursor = computed(() => queryText("historyCursor"));
const taskFilter = computed(() => queryText("historyTask"));
const userFilter = computed(() => (allTasks ? queryText("historyUser") : ""));

const draft = reactive({
  taskId: "",
  userId: "",
  search: "",
  check: "all"
});

const entries = shallowRef<HistoryEntry[]>([]);
const nextCursor = ref<string | null>(null);
const busy = ref(false);
const error = ref("");
const userError = ref("");
const readAt = ref(0);

let generation = 0;
let disposed = false;
let lastLoadedKey: string | undefined;

const rows = computed(() =>
  entries.value
    .filter(isBatchCheckHistoryEntry)
    .map((entry) => ({
      entry,
      task: historyEntryToCheckTask(entry)
    }))
    .filter(({ task }) => !task.managed && !!task.checkId)
);

const filteredRows = computed(() => {
  const search = draft.search.trim().toLowerCase();
  return rows.value.filter(({ entry, task }) => {
    const matchSearch =
      !search ||
      [task.name ?? "", task.taskId, entry.historyId].some((v) =>
        v.toLowerCase().includes(search)
      );
    const matchCheck = draft.check === "all" || task.checkId === draft.check;
    return matchSearch && matchCheck;
  });
});

useDirectoryNames(
  () =>
    allTasks &&
    filteredRows.value.some(
      (row) => (row.task.userId ?? row.entry.task.metadata.userId) !== identity.userId
    )
);
async function load() {
  const token = ++generation;
  busy.value = true;
  error.value = "";
  try {
    const page = await props.historySource.list(
      caller,
      {
        projectId: "batch-checks",
        ...(allTasks && userFilter.value ? { userId: userFilter.value } : {}),
        ...(taskFilter.value ? { taskId: taskFilter.value } : {})
      },
      cursor.value || undefined,
      50
    );
    if (disposed || token !== generation) return;
    entries.value = page.entries;
    nextCursor.value = page.nextCursor;
    readAt.value = Date.now();
  } catch (cause) {
    if (!disposed && token === generation) {
      if (cause instanceof TaskApiError && cause.status === 403) {
        entries.value = [];
        nextCursor.value = null;
      }
      error.value = cause instanceof Error ? cause.message : "历史归档读取失败";
    }
  } finally {
    if (token === generation) busy.value = false;
  }
}

function navigate(patch: Record<string, string | undefined>) {
  return router.push({
    path: "/batch-checks",
    query: { ...route.query, view: "history", ...patch }
  });
}

async function applyQuery() {
  const nextTask = draft.taskId.trim() || undefined;
  let nextUser: string | undefined;
  if (allTasks && draft.userId.trim()) {
    try {
      nextUser = normalizeTaskUserId(draft.userId);
      userError.value = "";
    } catch (cause) {
      userError.value = cause instanceof Error ? cause.message : "创建者 ID 无效";
      return;
    }
  } else {
    userError.value = "";
  }
  const same =
    (nextTask ?? "") === taskFilter.value &&
    (nextUser ?? "") === userFilter.value &&
    !cursor.value;
  await navigate({
    historyTask: nextTask,
    historyUser: nextUser,
    historyCursor: undefined,
    historyId: undefined
  });
  if (same) {
    lastLoadedKey = JSON.stringify([nextTask ?? "", nextUser ?? "", ""]);
    void load();
  }
}

function goPage(next?: string) {
  return navigate({ historyCursor: next, historyId: undefined });
}

watch(
  () => [props.active, taskFilter.value, userFilter.value, cursor.value] as const,
  ([isActive, t, u, c]) => {
    if (!isActive) return;
    const key = JSON.stringify([t, u, c]);
    if (key === lastLoadedKey) return;
    lastLoadedKey = key;
    draft.taskId = t;
    draft.userId = u;
    userError.value = "";
    void load();
  },
  { immediate: true }
);

watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      generation++;
    }
  },
  { flush: "sync" }
);

onBeforeUnmount(() => {
  disposed = true;
  generation++;
});

defineExpose({ focusHeading: () => heading.value?.focus({ preventScroll: true }) });
</script>

<template>
  <section class="checks-list-page" data-testid="batch-checks-history">
    <header class="checks-heading checks-heading--compact">
      <div class="checks-heading__left">
        <h1 ref="heading" tabindex="-1">历史归档</h1>
        <small class="checks-read-badge" role="status">
          {{
            historySource.mode === "mock"
              ? "Mock 历史样例"
              : "Storage 只读归档（30 天保留）"
          }}
          <template v-if="readAt"> · {{ compactTimestamp(readAt) }}</template>
        </small>
      </div>
      <div class="checks-actions">
        <el-button size="small" :icon="Refresh" :loading="busy" @click="load">
          刷新归档
        </el-button>
      </div>
    </header>

    <p v-if="userError" class="checks-error" role="alert">{{ userError }}</p>
    <p v-if="error" class="checks-error" role="alert">
      {{ entries.length ? "历史列表读取失败，保留已有快照：" : "" }}{{ error }}
    </p>

    <section class="checks-surface">
      <div class="checks-panel-bar">
        <form class="checks-utility-forms" @submit.prevent="applyQuery">
          <input
            v-model="draft.taskId"
            aria-label="归档 Task ID"
            placeholder="精确 Task ID"
          />
          <input
            v-if="allTasks"
            v-model="draft.userId"
            aria-label="归档创建者 ID"
            placeholder="归属 userId"
          />
          <el-button size="small" type="primary" native-type="submit" :loading="busy">
            查询归档
          </el-button>
        </form>

        <div class="checks-filters checks-filters--inline">
          <label class="checks-search">
            <Search />
            <input
              v-model="draft.search"
              aria-label="筛选本页归档"
              placeholder="筛选本页名称 / ID"
            />
          </label>
          <select v-model="draft.check" aria-label="筛选本页检查能力">
            <option value="all">全部检查能力</option>
            <option
              v-for="app in catalog.checks"
              :key="app.checkId"
              :value="app.checkId"
            >
              {{ app.label }}
            </option>
          </select>
          <span class="checks-table-count" role="status">
            本页 {{ quantity(filteredRows.length) }} / {{ quantity(rows.length) }} 条
          </span>
        </div>
      </div>

      <ElTable
        :data="filteredRows"
        row-key="entry.historyId"
        class="checks-task-table"
        aria-label="批量检查历史归档"
        max-height="calc(100vh - 300px)"
      >
        <ElTableColumn label="任务" min-width="230">
          <template #default="{ row }">
            <div class="checks-cell-task">
              <button
                class="checks-task-link"
                :title="row.task.name || row.task.taskId"
                @click="
                  emit(
                    'preview',
                    row.entry.historyId,
                    $event.currentTarget as HTMLElement
                  )
                "
              >
                {{ row.task.name || row.task.taskId }}
              </button>
              <div class="checks-cell-id-row">
                <small class="checks-task-id" :title="row.task.taskId">
                  {{ row.task.taskId }}
                </small>
                <button
                  type="button"
                  class="checks-copy-btn"
                  :aria-label="'复制任务编号：' + row.task.taskId"
                  title="复制 Task ID"
                  @click.stop="copyText(row.task.taskId, '已复制 Task ID')"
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
              {{ row.task.checkLabel ?? checkLabel(row.task.checkId, catalog) }}
            </span>
            <small>
              {{ seedTypeLabel(row.task.seedType)
              }}{{ row.task.country ? " · " + countryLabel(row.task.country) : "" }}
            </small>
          </template>
        </ElTableColumn>

        <ElTableColumn v-if="allTasks" label="创建者" width="90">
          <template #default="{ row }">
            <span :title="row.task.userId">
              {{ identityLabel(row.task.userId ?? row.entry.task.metadata.userId) }}
            </span>
          </template>
        </ElTableColumn>

        <ElTableColumn label="执行结果" min-width="175">
          <template #default="{ row }">
            <div class="checks-outcome-line">
              <template v-if="row.task.succeededCount !== undefined">
                <span
                  >成功 <strong>{{ quantity(row.task.succeededCount) }}</strong></span
                >
                <span
                  v-if="(row.task.failedCount ?? 0) > 0"
                  class="checks-metric-danger"
                >
                  失败 <strong>{{ quantity(row.task.failedCount) }}</strong>
                </span>
                <span class="checks-metric-muted">
                  / 共 {{ quantity(row.task.totalCount) }}
                </span>
              </template>
              <template v-else>
                <span
                  >共 <strong>{{ quantity(row.entry.counts.total) }}</strong> 项</span
                >
                <span class="checks-metric-muted">
                  · 结果 {{ quantity(row.entry.resultRows) }}
                </span>
              </template>
            </div>
          </template>
        </ElTableColumn>

        <ElTableColumn label="终止 / 到期" width="145">
          <template #default="{ row }">
            <span
              class="checks-date-cell"
              :title="'首次终止：' + timestamp(row.entry.terminatedAtMillis)"
            >
              {{ compactTimestamp(row.entry.terminatedAtMillis) }}
            </span>
            <small :title="'历史到期：' + timestamp(row.entry.expiresAtMillis)">
              到期 {{ compactTimestamp(row.entry.expiresAtMillis) }}
            </small>
          </template>
        </ElTableColumn>

        <ElTableColumn label="操作" width="128" fixed="right" align="right">
          <template #default="{ row }">
            <div class="checks-row-actions">
              <el-button
                size="small"
                link
                type="primary"
                :disabled="actionBusy"
                @click="emit('export', row.task, $event.currentTarget as HTMLElement)"
              >
                导出
              </el-button>
              <el-button
                size="small"
                link
                @click="
                  emit(
                    'preview',
                    row.entry.historyId,
                    $event.currentTarget as HTMLElement
                  )
                "
              >
                预览
              </el-button>
            </div>
          </template>
        </ElTableColumn>

        <template #empty>
          <div class="checks-empty">
            <h3>{{ busy ? "正在读取历史归档…" : "暂无已发布的归档任务" }}</h3>
            <p>
              有限任务终止 1 小时后自动冻结归档并保留 30
              天；尚未归档的任务在「当前任务」中查看。
            </p>
          </div>
        </template>
      </ElTable>

      <footer class="checks-history-footer">
        <span class="checks-hint-inline">每页最多 50 条 · 按首次终止时间倒序</span>
        <div class="checks-actions">
          <el-button size="small" :disabled="!cursor || busy" @click="goPage()">
            首页
          </el-button>
          <el-button
            size="small"
            :disabled="!nextCursor || busy || !!error"
            @click="goPage(nextCursor ?? undefined)"
          >
            下一页
          </el-button>
        </div>
      </footer>
    </section>
  </section>
</template>
