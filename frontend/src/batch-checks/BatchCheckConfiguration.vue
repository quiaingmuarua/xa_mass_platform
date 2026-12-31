<script setup lang="ts">
import { computed, inject, markRaw, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Refresh } from "@element-plus/icons-vue";
import { canUseConsole } from "@/access-policy";
import { TaskApiError } from "@/task-caller";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import { runtimeViewerConfigKey } from "@/runtime-context";
import {
  createWorkerGroupBindingsDirectoryLoader,
  createWorkerGroupBindingsLoader,
  createWorkerGroupBindingsState,
  type WorkerGroupBindingsDirectory,
  type WorkerGroupBindingsLoader
} from "@/runtime-viewer/worker-group-bindings";
import BatchCheckEditorDrawer from "./BatchCheckEditorDrawer.vue";
import BatchCheckMappingPanel from "./BatchCheckMappingPanel.vue";
import {
  checkToEditorDraft,
  createBlankCheckDraft,
  removeCheckFromConfiguration,
  upsertCheckInConfiguration,
  type CheckEditorDraft,
  type CheckEntry
} from "./editor";
import { buildCheckMappings } from "./mapping";
import { seedTypeLabel, type Catalog } from "./model";
import { scenarioConfiguration, type ConfigurationReadState } from "./configuration";
import {
  parseConfigurationDocument,
  formatConfigurationDocument,
  settingsIdentity,
  type BatchCheckSettings,
  type ConfigurationSession
} from "./settings";
import {
  BatchCheckConfigurationUnconfirmed,
  type BatchCheckTaskSource
} from "./task-source";
import { quantity, timestamp } from "./workbench";
import ConfigurationRows from "./ConfigurationRows.vue";

const props = defineProps<{
  catalog: Catalog;
  source: BatchCheckTaskSource;
  session: ConfigurationSession;
  read: ConfigurationReadState;
  returnToCreate: boolean;
  bindingsLoader?: WorkerGroupBindingsLoader;
  directoryLoader?: (signal?: AbortSignal) => Promise<WorkerGroupBindingsDirectory>;
}>();
const emit = defineEmits<{ refresh: []; returnToDraft: [] }>();
const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();
const canReadRuntime = canUseConsole(identity, "runtime.view");
const runtimeConfig = inject(runtimeViewerConfigKey, undefined);
const effectiveBindingsLoader = computed<WorkerGroupBindingsLoader | undefined>(() => {
  if (props.bindingsLoader) return props.bindingsLoader;
  if (!canReadRuntime || !runtimeConfig) return undefined;
  return createWorkerGroupBindingsLoader(runtimeConfig);
});
const effectiveDirectoryLoader = computed(() => {
  if (props.directoryLoader) return props.directoryLoader;
  if (!canReadRuntime || !runtimeConfig) return undefined;
  return createWorkerGroupBindingsDirectoryLoader(runtimeConfig);
});
const bindingsState = effectiveBindingsLoader.value
  ? createWorkerGroupBindingsState(effectiveBindingsLoader.value)
  : undefined;

const state = props.session;
const busy = ref(false),
  activating = ref(false),
  heading = ref<HTMLElement>(),
  editor = ref<HTMLTextAreaElement>(),
  selectedCheckId = ref<string>(""),
  hostDirectoryGroupIds = ref<string[]>([]),
  drawerOpen = ref(false),
  drawerDraft = ref<CheckEditorDraft | undefined>(),
  drawerError = ref(""),
  pendingDeleteCheckId = ref<string | null>(null);
const editing = computed(() => state.draft !== undefined);
const display = computed(
  () =>
    state.draft ??
    formatConfigurationDocument(state.snapshot?.saved.configuration ?? {})
);
const common = computed(() => scenarioConfiguration(props.catalog, props.source.mode));
const mappingModel = computed(() =>
  state.snapshot
    ? buildCheckMappings(
        state.snapshot,
        bindingsState ? (groupId) => bindingsState.entry(groupId) : undefined
      )
    : { checks: [], removedChecks: [], totalDiagnostics: 0 }
);
const selectedMapping = computed(
  () =>
    mappingModel.value.checks.find((item) => item.checkId === selectedCheckId.value) ??
    mappingModel.value.checks[0]
);
const referencedGroups = computed(() => [
  ...new Set(mappingModel.value.checks.map((item) => item.workerGroupId))
]);
const availableGroupIds = computed(() =>
  [...new Set([...hostDirectoryGroupIds.value, ...referencedGroups.value])].sort()
);
const anyBindingsLoading = computed(() =>
  bindingsState
    ? referencedGroups.value.some((groupId) => bindingsState.entry(groupId).loading)
    : false
);
const editHostReferences = computed(() =>
  bindingsState
    ? referencedGroups.value.map((groupId) => ({
        groupId,
        entry: bindingsState.entry(groupId)
      }))
    : []
);
let generation = 0,
  disposed = false,
  directoryAbort: AbortController | undefined;
function lookupBindingsEntry(groupId: string) {
  return bindingsState ? bindingsState.entry(groupId) : undefined;
}
function ensureGroupBindingsLoaded(groupId: string) {
  if (!bindingsState || disposed || !groupId) return;
  const entry = bindingsState.entry(groupId);
  if (!entry.snapshot && !entry.loading && !entry.error) {
    void bindingsState.refresh(groupId);
  }
}
async function loadHostDirectory() {
  const loader = effectiveDirectoryLoader.value;
  if (!loader || disposed) return;
  directoryAbort?.abort();
  const controller = new AbortController();
  directoryAbort = controller;
  try {
    const dir = await loader(controller.signal);
    if (!disposed && directoryAbort === controller) {
      hostDirectoryGroupIds.value = [...dir.workerGroupIds];
    }
  } catch {
    // Graceful degradation: form falls back to referencedGroups + custom group input
  }
}
function refreshGroupBindings(groupId?: string) {
  if (!bindingsState || disposed) return;
  const targets = groupId ? [groupId] : referencedGroups.value;
  for (const id of targets) void bindingsState.refresh(id);
}
function openCreateDrawer() {
  if (!state.snapshot || busy.value || state.saving || state.stale) return;
  const firstGroup = availableGroupIds.value[0];
  const firstBindings = firstGroup
    ? bindingsState?.entry(firstGroup).snapshot
    : undefined;
  drawerDraft.value = createBlankCheckDraft(
    state.snapshot.checkTypes,
    state.snapshot.saved.configuration.common.typeDefaults,
    availableGroupIds.value,
    firstBindings
  );
  drawerError.value = "";
  pendingDeleteCheckId.value = null;
  drawerOpen.value = true;
}
function openRowEditor(checkId: string, mode: "edit" | "duplicate") {
  if (!state.snapshot || busy.value || state.saving || state.stale) return;
  const check = state.snapshot.saved.configuration.checks[checkId];
  if (!check) return;
  const bindings = bindingsState?.entry(check.workerGroupId).snapshot;
  drawerDraft.value = checkToEditorDraft(
    checkId,
    check,
    state.snapshot.checkTypes,
    state.snapshot.saved.configuration.common.typeDefaults,
    Object.keys(state.snapshot.saved.configuration.checks),
    bindings,
    mode
  );
  drawerError.value = "";
  pendingDeleteCheckId.value = null;
  drawerOpen.value = true;
}
function closeDrawer() {
  if (state.saving) return;
  drawerOpen.value = false;
  drawerDraft.value = undefined;
  drawerError.value = "";
}
async function commitConfigurationUpdate(
  updatedConfig: BatchCheckSettings,
  focusCheckId?: string,
  fromDrawer = false,
  activateNow = false
) {
  if (!state.snapshot || busy.value || state.saving || state.stale) return;
  const baseFingerprint = state.snapshot.saved.fingerprint;
  const token = ++generation;
  state.submittedText = formatConfigurationDocument(updatedConfig);
  busy.value = true;
  state.saving = true;
  state.error = "";
  state.notice = "";
  drawerError.value = "";
  try {
    let value = await props.source.saveConfiguration(
      caller,
      baseFingerprint,
      updatedConfig
    );
    if (disposed || token !== generation) return;
    state.snapshot = markRaw(value);
    state.readAt = Date.now();
    state.stale = false;
    state.uncertain = false;
    state.draft = undefined;
    state.baseFingerprint = undefined;
    state.submittedText = undefined;
    pendingDeleteCheckId.value = null;
    if (focusCheckId && value.saved.configuration.checks[focusCheckId]) {
      selectedCheckId.value = focusCheckId;
      ensureGroupBindingsLoaded(
        value.saved.configuration.checks[focusCheckId].workerGroupId
      );
    }
    if (activateNow && value.restartRequired) {
      activating.value = true;
      try {
        value = await props.source.activateConfiguration(
          caller,
          value.saved.fingerprint
        );
        if (disposed || token !== generation) return;
        state.snapshot = markRaw(value);
        state.readAt = Date.now();
        if (fromDrawer) {
          drawerOpen.value = false;
          drawerDraft.value = undefined;
        }
        emit("refresh");
        state.notice =
          "配置已保存并热生效，新建任务目录已同步刷新；已有任务保持原冻结配置。";
      } catch (activationFailure) {
        if (disposed || token !== generation) return;
        if (fromDrawer) {
          drawerOpen.value = false;
          drawerDraft.value = undefined;
        }
        state.error =
          activationFailure instanceof Error
            ? activationFailure.message
            : "热生效失败，配置已保存到磁盘";
        state.uncertain =
          activationFailure instanceof BatchCheckConfigurationUnconfirmed;
        if (
          activationFailure instanceof TaskApiError &&
          activationFailure.status === 409
        )
          state.stale = true;
        state.notice =
          "配置已保存到磁盘，但热生效未通过校验；修复后可点击「立即热生效」，或在补齐宿主配置后重启生效。";
      } finally {
        activating.value = false;
      }
      return;
    }
    if (fromDrawer) {
      drawerOpen.value = false;
      drawerDraft.value = undefined;
    }
    state.notice = value.restartRequired
      ? "配置已保存，可点击「立即热生效」或等待手动重启生效。"
      : "配置已保存，与当前生效值一致。";
  } catch (failure) {
    if (!disposed && token === generation) {
      const msg =
        failure instanceof Error ? failure.message : "保存失败，编辑内容已保留";
      if (fromDrawer) {
        drawerError.value = msg;
      } else {
        state.error = msg;
      }
      state.uncertain = failure instanceof BatchCheckConfigurationUnconfirmed;
      if (failure instanceof TaskApiError && failure.status === 409) state.stale = true;
    }
  } finally {
    state.saving = false;
    if (token === generation) busy.value = false;
  }
}
async function activateSaved() {
  if (
    !state.snapshot ||
    !state.snapshot.restartRequired ||
    busy.value ||
    editing.value ||
    state.saving ||
    state.stale
  )
    return;
  const expectedFingerprint = state.snapshot.saved.fingerprint;
  const token = ++generation;
  busy.value = true;
  activating.value = true;
  state.error = "";
  state.notice = "";
  try {
    const value = await props.source.activateConfiguration(caller, expectedFingerprint);
    if (disposed || token !== generation) return;
    state.snapshot = markRaw(value);
    state.readAt = Date.now();
    state.stale = false;
    state.uncertain = false;
    emit("refresh");
    state.notice = "配置已热生效，新建任务目录已同步刷新；已有任务保持原冻结配置。";
  } catch (failure) {
    if (!disposed && token === generation) {
      state.error = failure instanceof Error ? failure.message : "配置热生效失败";
      state.uncertain = failure instanceof BatchCheckConfigurationUnconfirmed;
      if (failure instanceof TaskApiError && failure.status === 409) state.stale = true;
    }
  } finally {
    activating.value = false;
    if (token === generation) busy.value = false;
  }
}
function handleDrawerSave(checkId: string, entry: CheckEntry, activateNow: boolean) {
  if (!state.snapshot) return;
  const updated = upsertCheckInConfiguration(
    state.snapshot.saved.configuration,
    checkId,
    entry
  );
  void commitConfigurationUpdate(updated, checkId, true, activateNow);
}
function handleDrawerApplyToJson(checkId: string, entry: CheckEntry) {
  if (!state.snapshot || state.saving) return;
  const updated = upsertCheckInConfiguration(
    state.snapshot.saved.configuration,
    checkId,
    entry
  );
  state.draft = formatConfigurationDocument(updated);
  state.baseFingerprint = state.snapshot.saved.fingerprint;
  state.submittedText = undefined;
  state.error = "";
  state.notice = `已将「${checkId}」写入 JSON 草稿，核对后请点击「保存配置」。`;
  drawerOpen.value = false;
  drawerDraft.value = undefined;
  drawerError.value = "";
}
function confirmDeleteCheck(checkId: string) {
  if (!state.snapshot || busy.value || state.saving || state.stale) return;
  try {
    const updated = removeCheckFromConfiguration(
      state.snapshot.saved.configuration,
      checkId
    );
    void commitConfigurationUpdate(updated, undefined, false);
  } catch (failure) {
    state.error = failure instanceof Error ? failure.message : "删除检查项失败";
    pendingDeleteCheckId.value = null;
  }
}
watch(
  referencedGroups,
  (groups) => {
    if (!bindingsState || disposed) return;
    for (const groupId of groups) {
      const entry = bindingsState.entry(groupId);
      if (!entry.snapshot && !entry.loading && !entry.error) {
        void bindingsState.refresh(groupId);
      }
    }
  },
  { immediate: true }
);
watch(
  () => mappingModel.value.checks.map((item) => item.checkId),
  (ids) => {
    if (!ids.length) {
      selectedCheckId.value = "";
    } else if (!ids.includes(selectedCheckId.value)) {
      selectedCheckId.value = ids[0];
    }
  },
  { immediate: true }
);
watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      generation++;
      bindingsState?.dispose();
    }
  },
  { flush: "sync" }
);
const canSave = computed(
  () =>
    editing.value &&
    !busy.value &&
    !state.saving &&
    !state.uncertain &&
    !state.stale &&
    state.baseFingerprint === state.snapshot?.saved.fingerprint
);
async function load(refreshCatalog = false) {
  if (busy.value || state.saving) return;
  const token = ++generation;
  busy.value = true;
  if (refreshCatalog) emit("refresh");
  try {
    const value = await props.source.loadConfiguration(caller);
    if (disposed || token !== generation) return;
    state.snapshot = markRaw(value);
    state.readAt = Date.now();
    state.stale = false;
    state.error = "";
    if (refreshCatalog) refreshGroupBindings();
    if (!state.uncertain) state.notice = "";
    if (state.uncertain) {
      const submitted = state.submittedText;
      if (
        submitted !== undefined &&
        settingsIdentity(parseConfigurationDocument(submitted)) ===
          settingsIdentity(value.saved.configuration)
      ) {
        state.draft = undefined;
        state.baseFingerprint = undefined;
        state.notice = "已核对：当前保存配置与本次提交一致。";
      } else
        state.notice = "已读取当前保存配置，原提交文本与指纹已保留；请核对后处理。";
      state.uncertain = false;
    }
  } catch (failure) {
    if (!disposed && token === generation) {
      state.error = failure instanceof Error ? failure.message : "配置读取失败";
      state.stale = true;
    }
  } finally {
    if (token === generation) busy.value = false;
  }
}
function edit() {
  if (!state.snapshot || busy.value || state.saving || state.stale) return;
  state.draft = formatConfigurationDocument(state.snapshot.saved.configuration);
  state.baseFingerprint = state.snapshot.saved.fingerprint;
  state.submittedText = undefined;
  state.error = "";
  state.notice = "";
}
function cancel() {
  if (busy.value || state.saving) return;
  state.draft = undefined;
  state.baseFingerprint = undefined;
  state.submittedText = undefined;
  state.uncertain = false;
  state.error = "";
  state.notice = "";
}
function format() {
  if (!editing.value || busy.value || state.saving || state.uncertain) return;
  try {
    state.draft = formatConfigurationDocument(parseConfigurationDocument(state.draft!));
    state.error = "";
  } catch (failure) {
    state.error = failure instanceof Error ? failure.message : "JSON 无法解析";
    editor.value?.focus();
  }
}
async function save() {
  if (!canSave.value || state.draft === undefined || !state.baseFingerprint) return;
  let document: Record<string, unknown>;
  try {
    document = parseConfigurationDocument(state.draft);
  } catch (failure) {
    state.error = failure instanceof Error ? failure.message : "JSON 无法解析";
    editor.value?.focus();
    return;
  }
  const token = ++generation;
  state.submittedText = state.draft;
  busy.value = true;
  state.saving = true;
  state.error = "";
  state.notice = "";
  try {
    const value = await props.source.saveConfiguration(
      caller,
      state.baseFingerprint,
      document
    );
    if (disposed || token !== generation) return;
    state.snapshot = markRaw(value);
    state.readAt = Date.now();
    state.stale = false;
    state.uncertain = false;
    state.draft = undefined;
    state.baseFingerprint = undefined;
    state.submittedText = undefined;
    state.notice = value.restartRequired
      ? "配置已保存，可点击「立即热生效」或等待手动重启生效。"
      : "配置已保存，与当前生效值一致。";
  } catch (failure) {
    if (!disposed && token === generation) {
      state.error =
        failure instanceof Error ? failure.message : "保存失败，编辑内容已保留";
      state.uncertain = failure instanceof BatchCheckConfigurationUnconfirmed;
      if (failure instanceof TaskApiError && failure.status === 409) state.stale = true;
    }
  } finally {
    state.saving = false;
    if (token === generation) busy.value = false;
  }
}
async function simulateRestart() {
  if (
    !props.source.simulateConfigurationRestart ||
    busy.value ||
    editing.value ||
    state.saving
  )
    return;
  busy.value = true;
  try {
    await props.source.simulateConfigurationRestart(caller);
  } catch (failure) {
    state.error = failure instanceof Error ? failure.message : "模拟重启失败";
    return;
  } finally {
    busy.value = false;
  }
  if (!disposed) {
    await load(true);
    if (!state.error) state.notice = "已模拟重启，配置已生效；原有任务保存值保持不变。";
  }
}
onMounted(() => {
  if (!state.snapshot) void load();
  void loadHostDirectory();
});
onBeforeUnmount(() => {
  disposed = true;
  generation++;
  directoryAbort?.abort();
  bindingsState?.dispose();
  if (state.saving) {
    state.uncertain = true;
    state.error = "离开页面时配置保存尚未确认，请重新读取核对。";
  }
});
defineExpose({ focusHeading: () => heading.value?.focus({ preventScroll: true }) });
</script>
<template>
  <section class="checks-configuration-page" aria-label="检查配置">
    <header class="checks-heading">
      <div>
        <h1 ref="heading" tabindex="-1">检查配置</h1>
        <small class="checks-hint"
          >{{
            source.mode === "mock" ? "Mock 演示数据 · 仅当前会话" : "批量检查配置"
          }}
          · 支持宿主依赖校验后热生效</small
        >
      </div>
      <div class="checks-list-controls">
        <div class="checks-actions">
          <el-button v-if="returnToCreate" @click="emit('returnToDraft')"
            >返回创建草稿</el-button
          >
          <el-button
            :icon="Refresh"
            :loading="busy && !state.saving"
            :disabled="state.saving"
            @click="load(true)"
            >重新读取</el-button
          >
          <template v-if="!editing">
            <el-button
              type="primary"
              :disabled="!state.snapshot || busy || state.saving || state.stale"
              @click="openCreateDrawer"
              >新增检查能力</el-button
            >
            <el-button
              :disabled="!state.snapshot || busy || state.saving || state.stale"
              @click="edit"
              >编辑配置</el-button
            >
          </template>
          <template v-else>
            <el-button
              :disabled="busy || state.saving || state.uncertain"
              @click="format"
              >格式化</el-button
            >
            <el-button :disabled="busy || state.saving" @click="cancel"
              >取消编辑</el-button
            >
            <el-button
              type="primary"
              :disabled="!canSave"
              :loading="state.saving"
              @click="save"
              >保存配置</el-button
            >
          </template>
        </div>
        <small class="checks-hint">{{
          state.readAt ? "最近成功读取 " + timestamp(state.readAt) : "配置尚未读取"
        }}</small>
      </div>
    </header>
    <p v-if="state.error" class="checks-error" role="alert">
      {{ state.error
      }}{{ state.stale && state.snapshot ? " 已保留上次快照，配置可能已过期。" : "" }}
    </p>
    <p v-if="state.notice" class="checks-notice" role="status">{{ state.notice }}</p>
    <div v-if="state.snapshot" class="checks-configuration-toolbar">
      <span
        >已保存指纹 {{ state.snapshot.saved.fingerprint.slice(0, 12) }} · 当前生效指纹
        {{ state.snapshot.effective.fingerprint.slice(0, 12) }}</span
      >
      <div class="checks-configuration-toolbar__right">
        <span
          v-if="mappingModel.totalDiagnostics > 0"
          class="checks-diag-pill is-warning"
        >
          {{ mappingModel.totalDiagnostics }} 项宿主绑定告警
        </span>
        <template v-if="state.snapshot.restartRequired">
          <strong>待生效</strong>
          <el-button
            type="primary"
            size="small"
            :loading="activating"
            :disabled="busy || editing || state.saving || state.stale"
            @click="activateSaved"
            >立即热生效</el-button
          >
        </template>
        <span v-else class="checks-hint">已生效</span>
      </div>
    </div>
    <section
      v-if="mappingModel.checks.length && !editing"
      class="checks-surface checks-config-overview"
      aria-label="已保存检查能力概览"
    >
      <div class="checks-config-overview__bar">
        <span class="checks-hint-inline">
          点击任意能力行查看 4 段映射与宿主窗口/属性约束（共
          {{ quantity(mappingModel.checks.length) }} 项）
        </span>
        <el-button
          v-if="bindingsState"
          size="small"
          :icon="Refresh"
          :loading="anyBindingsLoading"
          @click="refreshGroupBindings()"
        >
          刷新全部绑定
        </el-button>
      </div>
      <table class="checks-table checks-mini-overview">
        <thead>
          <tr>
            <th>checkId / 名称</th>
            <th>契约类型 / 种子</th>
            <th>目标 Group & Event</th>
            <th>调度 Pool / 频控摘要</th>
            <th>单价 / 分组</th>
            <th>状态 / 体检</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in mappingModel.checks"
            :key="row.checkId"
            class="checks-overview-row"
            :class="{ 'is-selected': selectedMapping?.checkId === row.checkId }"
            @click="selectedCheckId = row.checkId"
          >
            <td>
              <button
                type="button"
                class="checks-task-link"
                :aria-pressed="selectedMapping?.checkId === row.checkId"
                @click.stop="selectedCheckId = row.checkId"
              >
                {{ row.label }}
              </button>
              <code class="checks-task-id">{{ row.checkId }}</code>
            </td>
            <td>
              <code>{{ row.checkType }}</code>
              <small class="checks-overview-sub">{{
                seedTypeLabel(row.seedType)
              }}</small>
            </td>
            <td>
              <code>{{ row.workerGroupId }}</code>
              <small class="checks-overview-sub" :title="row.eventCode">{{
                row.eventCode
              }}</small>
            </td>
            <td>
              <code class="checks-pool-brief">{{ row.poolBrief }}</code>
              <small class="checks-overview-sub">{{ row.selector.executorName }}</small>
            </td>
            <td class="checks-number">
              {{ row.unitPricePoints || "待设置" }} 积分
              <small class="checks-overview-sub"
                >每项 {{ row.seedsPerItem }} 种子</small
              >
            </td>
            <td>
              <div class="checks-overview-badges">
                <span class="checks-diff-pill" :class="'is-' + row.diffStatus">
                  {{
                    row.diffStatus === "effective"
                      ? "已生效"
                      : row.diffStatus === "added"
                        ? "新增"
                        : "已修改"
                  }}
                </span>
                <span v-if="row.diagnostics.length" class="checks-diag-pill is-warning">
                  {{ row.diagnostics.length }} 告警
                </span>
                <span
                  v-else-if="row.bindingsStatus === 'ready'"
                  class="checks-diag-pill is-ok"
                >
                  已对齐
                </span>
              </div>
            </td>
            <td class="checks-overview-actions" @click.stop>
              <template v-if="pendingDeleteCheckId === row.checkId">
                <button
                  type="button"
                  class="checks-row-action is-danger"
                  :disabled="busy || state.saving"
                  @click="confirmDeleteCheck(row.checkId)"
                >
                  确认删除
                </button>
                <button
                  type="button"
                  class="checks-row-action"
                  :disabled="busy || state.saving"
                  @click="pendingDeleteCheckId = null"
                >
                  取消
                </button>
              </template>
              <template v-else>
                <button
                  type="button"
                  class="checks-row-action"
                  :aria-label="`编辑 ${row.checkId}`"
                  :disabled="busy || state.saving || state.stale"
                  @click="openRowEditor(row.checkId, 'edit')"
                >
                  编辑
                </button>
                <button
                  type="button"
                  class="checks-row-action"
                  :aria-label="`复制 ${row.checkId}`"
                  :disabled="busy || state.saving || state.stale"
                  @click="openRowEditor(row.checkId, 'duplicate')"
                >
                  复制
                </button>
                <button
                  type="button"
                  class="checks-row-action is-danger"
                  :aria-label="`删除 ${row.checkId}`"
                  :disabled="
                    busy ||
                    state.saving ||
                    state.stale ||
                    mappingModel.checks.length <= 1
                  "
                  :title="
                    mappingModel.checks.length <= 1
                      ? '至少保留一项检查能力'
                      : '删除此检查项'
                  "
                  @click="pendingDeleteCheckId = row.checkId"
                >
                  删除
                </button>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
      <p
        v-if="mappingModel.removedChecks.length"
        class="checks-hint checks-removed-note"
        role="status"
      >
        待重启移除的生效检查项：
        <code
          v-for="item in mappingModel.removedChecks"
          :key="item.checkId"
          class="checks-removed-chip"
          >{{ item.checkId }} ({{ item.label }})</code
        >
      </p>
    </section>

    <BatchCheckMappingPanel
      v-if="selectedMapping && !editing"
      :mapping="selectedMapping"
      :can-read-runtime="canReadRuntime"
      :bindings-loading="
        bindingsState
          ? bindingsState.entry(selectedMapping.workerGroupId).loading
          : false
      "
      @refresh-bindings="refreshGroupBindings"
    />

    <details
      v-if="editing && editHostReferences.length"
      class="checks-auxiliary checks-edit-bindings-ref"
    >
      <summary>当前宿主 Group / Event / Pool 只读参考</summary>
      <div
        v-for="{ groupId, entry } in editHostReferences"
        :key="groupId"
        class="checks-edit-bindings-ref__group"
      >
        <strong>{{ groupId }}</strong>
        <template v-if="entry.snapshot">
          <p class="checks-hint">
            已声明事件：{{
              entry.snapshot.workerGroup?.eventCodes.join("、") || "未注册"
            }}
          </p>
          <p class="checks-hint">
            可用 Pool：{{ entry.snapshot.matching.pools.join("、") || "无" }} ·
            查询函数：{{
              entry.snapshot.matching.functions.map((fn) => fn.name).join("、") || "无"
            }}
          </p>
          <p
            v-for="tp in entry.snapshot.targetPools"
            :key="tp.poolName"
            class="checks-hint"
          >
            TargetPool {{ tp.poolName }}（函数 {{ tp.functionName }} · 维度
            {{ tp.dimensions.map((d) => d.name).join(" × ") || "无"
            }}<template v-if="tp.fixedWindow">
              · 窗口 {{ tp.fixedWindow.windowMillis }} ms /
              {{ tp.fixedWindow.maxCount }} 次</template
            ><template v-if="tp.cooldownUntilProperty">
              · 冷却属性 {{ tp.cooldownUntilProperty }}</template
            >）
          </p>
          <p
            v-for="win in entry.snapshot.fixedWindowPools"
            :key="win.poolName"
            class="checks-hint"
          >
            窗口 {{ win.poolName }}（{{ win.windowMillis }} ms /
            {{ win.maxCount }} 次）· 属性 {{ win.timestampProperty }}/{{
              win.countProperty
            }}
            · Feedback 事件：{{ win.feedback.messageEvents.join("、") }}
          </p>
        </template>
        <p v-else-if="entry.loading" class="checks-hint">正在读取宿主绑定…</p>
        <p v-else-if="entry.error" class="checks-error">{{ entry.error }}</p>
      </div>
    </details>
    <p v-if="editing" class="checks-hint" role="status">
      编辑基于指纹
      {{ state.baseFingerprint?.slice(0, 12) }}。重新读取和离开返回保留原文本。checks 以
      checkId 为键，可增删检查项或修改类型、Group 及执行绑定，至少保留一项。
    </p>
    <p class="checks-hint">
      保存后可通过「立即热生效」校验宿主资源并切换生效态（涉及新增宿主 YAML
      资源时仍需重启），不自动注册或启用资源。删除、重命名、换类型或换 Group
      属于破坏性调整，建议使用新的 Redis scope；不提供旧环境迁移。
    </p>
    <p
      v-if="
        editing &&
        state.snapshot &&
        state.baseFingerprint !== state.snapshot.saved.fingerprint
      "
      class="checks-error"
    >
      已保存配置内容已变化，当前编辑未覆盖。请核对后取消编辑，再基于最新配置修改。
    </p>
    <textarea
      v-if="state.snapshot || editing"
      ref="editor"
      class="checks-config-json"
      aria-label="配置 JSON"
      spellcheck="false"
      :value="display"
      :readonly="!editing || busy || state.saving || state.uncertain"
      @input="state.draft = ($event.target as HTMLTextAreaElement).value"
    />
    <p class="checks-hint">
      参数按检查项整份覆盖或采用类型默认值；不递归合并。unitPricePoints 是每个种子的积分
      单价，须大于零，最多六位小数；新任务保存当时单价，已有任务不随配置改价。保存校验配置结构，热生效或启动时校验宿主资源。
    </p>

    <details v-if="state.snapshot" class="checks-auxiliary">
      <summary>
        查看当前生效配置 · 指纹 {{ state.snapshot.effective.fingerprint.slice(0, 12) }}
      </summary>
      <pre class="checks-json">{{
        formatConfigurationDocument(state.snapshot.effective.configuration)
      }}</pre>
    </details>
    <details class="checks-auxiliary">
      <summary>检查类型与配置参考</summary>
      <p class="checks-hint">
        同协议可绑定不同事件和 Group。事件声明不代表 Handler
        已安装；业务结果关联校验也不替代独立真实性证明。
      </p>
      <ConfigurationRows :section="common" />
      <p v-if="read.error" class="checks-error">
        Catalog 读取失败，容量限制保留原快照。
      </p>
      <section v-for="contract in state.snapshot?.checkTypes" :key="contract.id">
        <h3>{{ contract.id }}</h3>
        <p>{{ contract.description }}</p>
        <pre class="checks-json">{{
          JSON.stringify(
            {
              parameters: contract.parameterExample,
              input: contract.inputExample,
              result: contract.resultExample
            },
            null,
            2
          )
        }}</pre>
      </section>
      <p class="checks-hint">
        TargetPool 窗口与冷却属于 Group 内单个 Worker
        的观察筛选，不是严格配额。修改既有窗口长度须使用新 scope。
      </p>
    </details>
    <details v-if="source.mode === 'mock'" class="checks-auxiliary">
      <summary>Mock 演示控制</summary>
      <p class="checks-hint">
        只重新加载当前会话配置；已有任务继续使用保存的执行快照。
      </p>
      <el-button
        :disabled="busy || editing || state.saving || !state.snapshot?.restartRequired"
        @click="simulateRestart"
        >模拟重启生效</el-button
      >
    </details>

    <BatchCheckEditorDrawer
      v-if="state.snapshot"
      :open="drawerOpen"
      :initial-draft="drawerDraft"
      :snapshot="state.snapshot"
      :available-group-ids="availableGroupIds"
      :group-bindings-entry="lookupBindingsEntry"
      :saving="state.saving"
      :submit-error="drawerError"
      @close="closeDrawer"
      @save="handleDrawerSave"
      @apply-to-json="handleDrawerApplyToJson"
      @select-group="ensureGroupBindingsLoaded"
      @refresh-group="refreshGroupBindings"
    />
  </section>
</template>
<style scoped>
.checks-config-json {
  display: block;
  width: 100%;
  min-height: 530px;
  resize: vertical;
  box-sizing: border-box;
  font:
    13px/1.55 ui-monospace,
    SFMono-Regular,
    Consolas,
    monospace;
  tab-size: 2;
  padding: 16px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  color: var(--el-text-color-primary);
  background: var(--el-bg-color);
}
.checks-config-json:focus {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 1px;
}
</style>
