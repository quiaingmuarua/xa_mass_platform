<script setup lang="ts">
import {
  computed,
  inject,
  nextTick,
  onBeforeUnmount,
  ref,
  shallowRef,
  toRef,
  watch
} from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { canAccessTask, canUseConsole, taskScope } from "@/access-policy";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import { TaskApiError } from "@/task-caller";
import { historySourceKey } from "@/task-history/context";
import type { TaskHistorySource } from "@/task-history/source";
import BatchCheckActionDialog from "./BatchCheckActionDialog.vue";
import BatchCheckConfiguration from "./BatchCheckConfiguration.vue";
import BatchCheckCreate from "./BatchCheckCreate.vue";
import BatchCheckExportDialog from "./BatchCheckExportDialog.vue";
import BatchCheckHistoryList from "./BatchCheckHistoryList.vue";
import BatchCheckList from "./BatchCheckList.vue";
import BatchCheckPreviewDrawer from "./BatchCheckPreviewDrawer.vue";
import type { ConfigurationReadState } from "./configuration";
import { resolveCheckExportSource } from "./history";
import type { Catalog, CheckTask } from "./model";
import type { BatchCheckTaskSource } from "./task-source";
import {
  createWorkbenchSession,
  freshDraft,
  type PreviewState,
  type TaskAction,
  type WorkbenchSession
} from "./workbench";

const props = defineProps<{
  source: BatchCheckTaskSource;
  catalog: Catalog;
  session?: WorkbenchSession;
  configurationRead?: ConfigurationReadState;
  historySource?: TaskHistorySource;
}>();
const emit = defineEmits<{ refreshConfiguration: [] }>();

const session = props.session ?? createWorkbenchSession();
const historySource = props.historySource ?? inject(historySourceKey, undefined);
const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();
const canConfigure = canUseConsole(identity, "batch-checks.configuration");
const canReadRuntime = canUseConsole(identity, "runtime.view");
const allTasks = taskScope(identity) === "all";
const canDemonstrate = canUseConsole(identity, "demo.control");
const route = useRoute();
const router = useRouter();

const taskId = computed(() =>
  typeof route.params.taskId === "string" ? route.params.taskId : undefined
);
const historyId = computed(() =>
  typeof route.query.historyId === "string" && route.query.historyId
    ? route.query.historyId
    : undefined
);
const creating = computed(() => route.query.view === "create");
const viewingHistory = computed(() => route.query.view === "history");
const configuring = computed(
  () => canConfigure && route.query.view === "configuration"
);
const listing = computed(
  () => !creating.value && !configuring.value && !viewingHistory.value
);
const drawerOpen = computed(
  () => !!taskId.value || (viewingHistory.value && !!historyId.value)
);
const listVisited = ref(false);
const historyVisited = ref(false);
const configurationView = ref<InstanceType<typeof BatchCheckConfiguration>>();
const configurationFromCreate = ref(false);
const configurationRead = computed(
  () => props.configurationRead ?? { readAt: 0, busy: false, error: "" }
);

let listNeedsRefresh = true;
let revealCreatedTask = false;
const tasks = shallowRef<CheckTask[]>([]);
const previews = ref<Record<string, PreviewState>>({});
const listBusy = ref(false);
const listError = ref("");
const listReadAt = ref(0);
const truncated = ref(false);
const notice = ref("");
const createdTaskId = ref<string>();
const current = shallowRef<CheckTask>();
const detailStale = ref(true);

const listView = ref<InstanceType<typeof BatchCheckList>>();
const historyView = ref<InstanceType<typeof BatchCheckHistoryList>>();
const previewView = ref<InstanceType<typeof BatchCheckPreviewDrawer>>();
const importOpen = ref(false);
const importTask = toRef(session, "importTask");
const importForm = ref<InstanceType<typeof BatchCheckCreate>>();
const importSession = session.import;

const actionTask = shallowRef<CheckTask>();
const confirmation = ref<"approve" | "close">();
const actionBusy = ref(false);
const actionError = ref("");
const exportOpen = ref(false);

let disposed = false;
let listGeneration = 0;
let previewTrigger: HTMLElement | undefined;
let dialogTrigger: HTMLElement | undefined;
let previewCanGoBack = false;
let previewBackground = "";
let dialogOrigin = "";

const backgroundPath = computed(() => {
  if (creating.value) return "/batch-checks?view=create";
  if (configuring.value) {
    return router.resolve({
      path: "/batch-checks",
      query: { view: "configuration" }
    }).fullPath;
  }
  if (viewingHistory.value) {
    const query = { ...route.query };
    delete query.historyId;
    return router.resolve({ path: "/batch-checks", query }).fullPath;
  }
  return "/batch-checks";
});
previewBackground = backgroundPath.value;

const operationsBusy = computed(
  () => actionBusy.value || session.draft.busy || importSession.draft.busy
);

function newDraft() {
  session.draft = freshDraft(props.catalog);
}
function dismissNotice() {
  notice.value = "";
  createdTaskId.value = undefined;
}

async function loadList() {
  listNeedsRefresh = false;
  const token = ++listGeneration;
  listBusy.value = true;
  listError.value = "";
  try {
    const value = await props.source.listTasks(
      caller,
      allTasks ? session.ownerFilter || undefined : undefined
    );
    if (disposed || token !== listGeneration) return;
    tasks.value = value.tasks.slice(0, 100);
    listReadAt.value = Date.now();
    truncated.value = value.truncated || value.tasks.length > 100;
    previews.value = Object.fromEntries(
      tasks.value.map((task) => [
        task.taskId,
        props.source.previewState?.(caller, task.taskId) ?? {}
      ])
    );
  } catch (error) {
    if (!disposed && token === listGeneration) {
      if (error instanceof TaskApiError && error.status === 403) {
        tasks.value = [];
        previews.value = {};
      }
      listError.value = error instanceof Error ? error.message : "任务读取失败";
    }
  } finally {
    if (token === listGeneration) listBusy.value = false;
  }
}

function rememberList() {
  if (listing.value && !taskId.value) session.listScroll = window.scrollY;
}

function openTask(id: string, trigger?: HTMLElement) {
  rememberList();
  if (!drawerOpen.value) {
    previewTrigger = trigger;
    previewBackground = backgroundPath.value;
  }
  void router.push({
    path: "/batch-checks/tasks/" + encodeURIComponent(id),
    query: creating.value ? { view: "create" } : {}
  });
}

function openHistory(id: string, trigger?: HTMLElement) {
  if (!drawerOpen.value) {
    previewTrigger = trigger;
    previewBackground = backgroundPath.value;
  }
  void router.push({
    path: "/batch-checks",
    query: { ...route.query, view: "history", historyId: id }
  });
}

function closePreview() {
  if (!drawerOpen.value) return;
  if (previewCanGoBack) router.back();
  else void router.replace(backgroundPath.value);
}

function focusBackground(trigger?: HTMLElement) {
  if (trigger?.isConnected && !trigger.closest('[style*="display: none"]'))
    trigger.focus({ preventScroll: true });
  else if (configuring.value) configurationView.value?.focusHeading();
  else if (viewingHistory.value) historyView.value?.focusHeading();
  else if (creating.value)
    document
      .querySelector<HTMLElement>("#batch-check-create select")
      ?.focus({ preventScroll: true });
  else listView.value?.focusHeading();
}

function restorePreviewFocus() {
  if (disposed || drawerOpen.value || route.fullPath !== previewBackground) return;
  focusBackground(previewTrigger);
  previewTrigger = undefined;
}

function restoreDialogFocus() {
  if (disposed || route.fullPath !== dialogOrigin) return;
  if (dialogTrigger?.isConnected) dialogTrigger.focus({ preventScroll: true });
  else if (drawerOpen.value) previewView.value?.focusHeading();
  else focusBackground();
}

function openCreate() {
  rememberList();
  dismissNotice();
  void router.push("/batch-checks?view=create");
}

function openHistoryTab() {
  rememberList();
  dismissNotice();
  void router.push({ path: "/batch-checks", query: { view: "history" } });
}

function openConfiguration() {
  if (!canConfigure || disposed) return;
  rememberList();
  configurationFromCreate.value = creating.value;
  void router.push({
    path: "/batch-checks",
    query: { view: "configuration" }
  });
}

function created(id: string) {
  if (disposed) return;
  newDraft();
  createdTaskId.value = id;
  notice.value = "任务已创建并导入，等待核对并启动。";
  listNeedsRefresh = true;
  revealCreatedTask = true;
  void router.push("/batch-checks");
}

function endUnconfirmedDraft() {
  const draft = session.draft;
  if (!draft.uncertain || draft.busy) return;
  session.unconfirmedSubmissions.push({
    userId: session.userId,
    requestId: draft.requestId,
    knownTaskId: draft.knownTaskId,
    checkId: draft.checkId,
    country: draft.seedType === "phonenumber" ? draft.country : undefined,
    expectedCount: draft.report?.seeds.length ?? 0,
    sourceFile: draft.fileName || "粘贴种子",
    submittedAt: draft.createdAtMillis,
    endedAt: Date.now()
  });
  newDraft();
  notice.value = "已结束本地草稿并保留关联信息，原提交仍需单独核对。";
}

async function imported(id: string) {
  importOpen.value = false;
  notice.value = "种子已导入，请核对最新数量后启动。";
  await refreshVisible(id);
}

function endImportDraft() {
  const draft = importSession.draft;
  if (!draft.uncertain || draft.busy) return;
  session.unconfirmedSubmissions.push({
    userId: session.userId,
    requestId: draft.requestId,
    knownTaskId: draft.knownTaskId,
    checkId: draft.checkId,
    country: draft.seedType === "phonenumber" ? draft.country : undefined,
    expectedCount: draft.report?.seeds.length ?? 0,
    sourceFile: draft.fileName || "粘贴种子",
    submittedAt: draft.createdAtMillis,
    endedAt: Date.now()
  });
  importOpen.value = false;
  importSession.draft = freshDraft();
  notice.value = "导入草稿已结束，原任务及已写入执行项保留。";
}

function requestAction(task: CheckTask, action: TaskAction, trigger?: HTMLElement) {
  if (disposed || !canAccessTask(identity, task)) return;
  if (action === "preview") {
    if (viewingHistory.value && task.retention?.historyId)
      openHistory(task.retention.historyId, trigger);
    else openTask(task.taskId, trigger);
    return;
  }
  const listBlocked = !viewingHistory.value && (listBusy.value || !!listError.value);
  if (operationsBusy.value || (drawerOpen.value ? detailStale.value : listBlocked))
    return;
  actionTask.value = task;
  actionError.value = "";
  dialogOrigin = route.fullPath;
  dialogTrigger = trigger;
  if (action === "import") {
    if (!props.source.importSeeds || task.state !== "pre_review") return;
    if (
      importSession.draft.uncertain &&
      importSession.draft.knownTaskId !== task.taskId
    ) {
      importSession.draft.error =
        "请先核对此任务的未确认导入或结束当前草稿，再为其他任务导入。";
      importOpen.value = true;
      return;
    }
    if (importSession.draft.knownTaskId !== task.taskId)
      importSession.draft = freshDraft();
    importTask.value = task;
    importOpen.value = true;
    return;
  }
  if (action === "export") {
    if (resolveCheckExportSource(task, props.source, historySource))
      exportOpen.value = true;
  } else if (action === "approve" && props.source.approveTask) {
    confirmation.value = "approve";
  } else if (action === "close" && props.source.closeTask) {
    confirmation.value = "close";
  }
}

async function refreshVisible(targetId: string) {
  const reads: Promise<unknown>[] = [];
  if (listing.value) reads.push(loadList());
  else listNeedsRefresh = true;
  if (taskId.value === targetId)
    reads.push(previewView.value?.refresh() ?? Promise.resolve());
  await Promise.all(reads);
}

async function handleActionCompleted(targetId: string, message: string) {
  confirmation.value = undefined;
  if (message) notice.value = message;
  await refreshVisible(targetId);
}

async function handleExported(targetId: string) {
  if (taskId.value === targetId) await previewView.value?.refresh();
}

async function demo(action: "advance" | "complete" | "late") {
  const target = current.value;
  if (
    !canDemonstrate ||
    disposed ||
    !target ||
    operationsBusy.value ||
    detailStale.value
  )
    return;
  const origin = route.fullPath;
  actionBusy.value = true;
  actionError.value = "";
  dismissNotice();
  try {
    if (action === "complete") await props.source.completeTask?.(caller, target.taskId);
    else await props.source.advanceTask?.(caller, target.taskId, action === "late");
    if (!disposed) await refreshVisible(target.taskId);
  } catch (error) {
    if (!disposed && route.fullPath === origin)
      actionError.value = error instanceof Error ? error.message : "演示操作失败";
  } finally {
    actionBusy.value = false;
  }
}

watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      listGeneration++;
    }
  },
  { flush: "sync" }
);

watch(
  listing,
  async (value, previous) => {
    if (!value) return;
    listVisited.value = true;
    const origin = route.fullPath;
    if (listNeedsRefresh) await loadList();
    await nextTick();
    if (disposed || route.fullPath !== origin || !listing.value || taskId.value) return;
    if (revealCreatedTask && createdTaskId.value) {
      revealCreatedTask = false;
      if (listView.value?.revealTask(createdTaskId.value)) return;
    }
    if (previous === false || previous === undefined) {
      window.scrollTo({ top: session.listScroll, left: 0, behavior: "instant" });
      listView.value?.focusHeading();
    }
  },
  { immediate: true }
);

watch(
  viewingHistory,
  async (value, previous) => {
    if (!value || !historySource) return;
    historyVisited.value = true;
    if (previous === false || previous === undefined) {
      const origin = route.fullPath;
      await nextTick();
      if (!disposed && route.fullPath === origin && !historyId.value)
        historyView.value?.focusHeading();
    }
  },
  { immediate: true }
);

watch(
  () => configuring.value,
  async (_value, previous) => {
    if (!configuring.value || previous === true) return;
    const origin = route.fullPath;
    await nextTick();
    if (!disposed && route.fullPath === origin && !taskId.value)
      configurationView.value?.focusHeading();
  },
  { immediate: true }
);

watch(
  () => route.fullPath,
  (_path, previous) => {
    if (drawerOpen.value) {
      previewCanGoBack = previous === backgroundPath.value;
      previewBackground = backgroundPath.value;
      if (
        !previous.includes("view=configuration") &&
        !previewTrigger &&
        document.activeElement instanceof HTMLElement &&
        document.activeElement !== document.body
      )
        previewTrigger = document.activeElement;
    }
    current.value = undefined;
    detailStale.value = true;
    actionError.value = "";
    confirmation.value = undefined;
    exportOpen.value = false;
    importOpen.value = false;
  },
  { flush: "sync" }
);

onBeforeUnmount(() => {
  rememberList();
  disposed = true;
  listGeneration++;
});
</script>

<template>
  <div class="checks-workspace" data-testid="batch-check-workspace">
    <nav class="checks-workspace-nav" aria-label="批量检查工作区">
      <div class="checks-workspace-tabs">
        <router-link
          to="/batch-checks"
          :aria-current="!configuring && !viewingHistory ? 'page' : undefined"
          @click="rememberList"
        >
          当前任务
        </router-link>
        <a
          v-if="historySource"
          :href="
            router.resolve({ path: '/batch-checks', query: { view: 'history' } }).href
          "
          :aria-current="viewingHistory ? 'page' : undefined"
          @click.prevent="openHistoryTab()"
        >
          历史归档
        </a>
        <a
          v-if="canConfigure"
          :href="
            router.resolve({
              path: '/batch-checks',
              query: { view: 'configuration' }
            }).href
          "
          :aria-current="configuring ? 'page' : undefined"
          @click.prevent="openConfiguration()"
        >
          检查配置
        </a>
      </div>
      <router-link
        v-if="canReadRuntime"
        :to="{ path: '/storage/tasks', query: { project: 'batch-checks' } }"
        class="checks-platform-history-link"
      >
        平台任务历史 ↗
      </router-link>
    </nav>

    <p
      v-if="importSession.draft.uncertain && !importOpen"
      class="checks-notice"
      role="status"
    >
      本身份有一笔导入需要核对。
      <button class="checks-link" @click="importOpen = true">恢复导入草稿</button>
    </p>
    <div
      v-if="notice && !drawerOpen && !configuring"
      role="status"
      class="checks-notice"
    >
      <span>{{ notice }}</span>
      <button
        v-if="createdTaskId"
        class="checks-link"
        @click="openTask(createdTaskId, $event.currentTarget as HTMLElement)"
      >
        预览新任务
      </button>
      <button class="checks-link" aria-label="关闭操作提示" @click="dismissNotice">
        关闭
      </button>
    </div>
    <p
      v-if="actionError && !confirmation && !drawerOpen"
      role="alert"
      class="checks-error"
    >
      {{ actionError }}
    </p>

    <BatchCheckList
      v-if="listVisited"
      v-show="listing"
      ref="listView"
      :source="source"
      :history-source="historySource"
      :catalog="catalog"
      :tasks="tasks"
      :previews="previews"
      :session="session"
      :busy="listBusy"
      :action-busy="actionBusy"
      :submission-busy="session.draft.busy || importSession.draft.busy"
      :error="listError"
      :read-at="listReadAt"
      :truncated="truncated"
      :highlighted-task-id="createdTaskId"
      @create="openCreate"
      @refresh="loadList"
      @action="requestAction"
      @open-known="openTask"
    />

    <BatchCheckHistoryList
      v-if="historyVisited && historySource"
      v-show="viewingHistory"
      ref="historyView"
      :history-source="historySource"
      :catalog="catalog"
      :action-busy="actionBusy"
      :active="viewingHistory"
      @preview="(id, trigger) => openHistory(id, trigger)"
      @export="(task, trigger) => requestAction(task, 'export', trigger)"
    />
    <section
      v-else-if="viewingHistory && !historySource"
      class="checks-surface checks-empty"
      role="status"
    >
      <h1>历史归档</h1>
      <p>当前实例未提供历史归档数据源。</p>
      <el-button size="small" @click="router.push('/batch-checks')"
        >返回当前任务</el-button
      >
    </section>

    <BatchCheckCreate
      v-if="creating"
      :source="source"
      :catalog="catalog"
      :session="session"
      :active="creating"
      :configuration-read="configurationRead"
      @configuration="openConfiguration"
      @back="router.push('/batch-checks')"
      @created="created"
      @end-unconfirmed="endUnconfirmedDraft"
    />

    <BatchCheckConfiguration
      v-if="configuring"
      ref="configurationView"
      :catalog="catalog"
      :source="source"
      :session="session.configuration"
      :read="configurationRead"
      :return-to-create="configurationFromCreate"
      @refresh="emit('refreshConfiguration')"
      @return-to-draft="router.push('/batch-checks?view=create')"
    />

    <BatchCheckPreviewDrawer
      ref="previewView"
      :source="source"
      :history-source="historySource"
      :catalog="catalog"
      :task-id="taskId"
      :history-id="viewingHistory ? historyId : undefined"
      :action-busy="actionBusy"
      :submission-busy="session.draft.busy || importSession.draft.busy"
      :action-error="confirmation ? '' : actionError"
      :notice="notice"
      @close="closePreview"
      @closed="restorePreviewFocus"
      @action="requestAction"
      @demo="demo"
      @configuration="openConfiguration"
      @dismiss-notice="dismissNotice"
      @loaded="
        (task, stale) => {
          current = task;
          detailStale = stale;
        }
      "
    />

    <BatchCheckActionDialog
      :source="source"
      :catalog="catalog"
      :task="actionTask"
      :action="confirmation"
      @close="confirmation = undefined"
      @closed="restoreDialogFocus"
      @busy-change="(value) => (actionBusy = value)"
      @dismiss-notice="dismissNotice"
      @completed="handleActionCompleted"
      @reconciled="refreshVisible"
    />

    <ElDialog
      v-model="importOpen"
      title="补充导入"
      width="min(800px, calc(100vw - 32px))"
      destroy-on-close
      :close-on-click-modal="!importSession.draft.busy"
      :close-on-press-escape="!importSession.draft.busy"
      :show-close="!importSession.draft.busy"
      @closed="restoreDialogFocus"
      @opened="importOpen && importForm?.focusHeading()"
    >
      <BatchCheckCreate
        v-if="importTask"
        ref="importForm"
        :source="source"
        :catalog="catalog"
        :session="importSession"
        :target-task="importTask"
        :active="importOpen"
        @back="importOpen = false"
        @created="imported"
        @end-unconfirmed="endImportDraft"
        @inspect="importOpen = false"
      />
    </ElDialog>

    <BatchCheckExportDialog
      :open="exportOpen"
      :task="actionTask"
      :source="source"
      :history-source="historySource"
      @close="exportOpen = false"
      @closed="restoreDialogFocus"
      @exported="handleExported"
    />
  </div>
</template>
