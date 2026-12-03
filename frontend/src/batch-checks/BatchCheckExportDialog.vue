<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { canAccessTask } from "@/access-policy";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import type { TaskHistorySource } from "@/task-history/source";
import { archiveHistoryId, resolveCheckExportSource } from "./history";
import type { CheckTask } from "./model";
import { isCarrierContract, isMd5Contract } from "./settings";
import type { BatchCheckTaskSource } from "./task-source";
import { quantity, timestamp, type ExportFilter } from "./workbench";

const props = defineProps<{
  open: boolean;
  task?: CheckTask;
  source: BatchCheckTaskSource;
  historySource?: TaskHistorySource;
}>();
const emit = defineEmits<{
  close: [];
  closed: [];
  exported: [taskId: string];
}>();

const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();

const filter = ref<ExportFilter>("all");
const counts = ref<Record<ExportFilter, number>>();
const loading = ref(false);
const error = ref("");
const file = ref<{ url: string; fileName: string; count?: number }>();
const focusTarget = ref<HTMLElement>();

let generation = 0;
let disposed = false;

const mode = computed(() =>
  props.task
    ? resolveCheckExportSource(props.task, props.source, props.historySource)
    : null
);
const historyId = computed(() => archiveHistoryId(props.task));

function clearFile() {
  if (file.value) URL.revokeObjectURL(file.value.url);
  file.value = undefined;
}

async function loadPreviewCounts() {
  const target = props.task;
  if (!target || mode.value !== "runtime" || !props.source.exportCounts) return;
  const token = ++generation;
  loading.value = true;
  try {
    const value = await props.source.exportCounts(caller, target.taskId);
    if (token === generation && !disposed && props.open) counts.value = value;
  } catch (cause) {
    if (token === generation && !disposed)
      error.value = cause instanceof Error ? cause.message : "导出数量读取失败";
  } finally {
    if (token === generation) loading.value = false;
  }
}

async function generate() {
  const target = props.task;
  if (
    !target ||
    disposed ||
    !canAccessTask(identity, target) ||
    !mode.value ||
    loading.value
  )
    return;
  const token = ++generation;
  const selected = filter.value;
  loading.value = true;
  error.value = "";
  clearFile();
  try {
    const result =
      mode.value === "archive"
        ? await props.historySource!.export(
            caller,
            historyId.value!,
            "batch-checks",
            selected
          )
        : await props.source.exportTask!(caller, target.taskId, selected);
    if (disposed || token !== generation || !props.open) return;
    file.value = {
      url: URL.createObjectURL(result.blob),
      fileName: result.fileName,
      count: result.count
    };
    emit("exported", target.taskId);
  } catch (cause) {
    if (!disposed && token === generation)
      error.value = cause instanceof Error ? cause.message : "导出失败";
  } finally {
    if (token === generation) loading.value = false;
  }
}

watch(filter, clearFile);

watch(
  () => [props.open, props.task?.taskId, historyId.value] as const,
  ([isOpen]) => {
    generation++;
    loading.value = false;
    error.value = "";
    counts.value = undefined;
    clearFile();
    if (isOpen) {
      filter.value = "all";
      void loadPreviewCounts();
    }
  }
);

watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      generation++;
      clearFile();
    }
  },
  { flush: "sync" }
);

onBeforeUnmount(() => {
  disposed = true;
  generation++;
  clearFile();
});
</script>

<template>
  <ElDialog
    :model-value="open"
    title="导出查询结果"
    width="min(520px, calc(100vw - 32px))"
    :close-on-click-modal="!loading"
    :close-on-press-escape="!loading"
    :show-close="!loading"
    @update:model-value="(value) => !value && emit('close')"
    @closed="emit('closed')"
    @opened="open && focusTarget?.focus()"
  >
    <p ref="focusTarget" class="checks-dialog-task" tabindex="-1">
      {{ task?.name || task?.taskId }}
    </p>
    <div v-if="task && mode" class="checks-export-source" role="status">
      <span
        class="checks-source-pill"
        :class="mode === 'archive' ? 'is-archive' : 'is-runtime'"
      >
        {{ mode === "archive" ? "已归档历史快照" : "实时运行快照" }}
      </span>
      <span v-if="mode === 'archive' && task.retention?.historyExpiresAtMillis">
        保留至 {{ timestamp(task.retention.historyExpiresAtMillis) }}
      </span>
      <span v-else-if="mode === 'runtime'">来自当前 Runtime 结果</span>
    </div>
    <p class="checks-hint">
      包含满足和不满足的有效判定；执行失败、内容异常和未完成种子不会导出。
    </p>
    <label class="checks-field">
      导出范围
      <select v-model="filter" aria-label="导出范围" :disabled="loading">
        <option value="all">全部有效成功结果</option>
        <option value="matched">满足</option>
        <option value="unmatched">不满足</option>
      </select>
    </label>
    <div class="checks-export-count">
      <span>本次导出</span>
      <strong>{{
        file
          ? file.count !== undefined
            ? quantity(file.count) + " 条"
            : "已生成"
          : counts
            ? quantity(counts[filter]) + " 条"
            : "生成文件后确认数量"
      }}</strong>
      <small>
        CSV · 种子 / 判定 / 检查类型 / 执行配置{{
          task?.seedType === "phonenumber" ? " / 地区" : ""
        }}{{
          isCarrierContract(task?.checkType)
            ? " / 原始运营商 / 识别说明"
            : isMd5Contract(task?.checkType)
              ? " / MD5 摘要"
              : task?.checkType === "uint32-prime-v1"
                ? " / 是否素数"
                : " / 注册状态"
        }}
      </small>
    </div>
    <p v-if="error" role="alert" class="checks-error">{{ error }}</p>
    <div v-if="file" role="status" class="checks-download-ready">
      <strong>文件已生成</strong>
      <span>
        {{ file.fileName
        }}{{ file.count !== undefined ? " · " + quantity(file.count) + " 条" : "" }}
      </span>
      <a :href="file.url" :download="file.fileName" class="checks-download-link">
        下载 CSV
      </a>
    </div>
    <template #footer>
      <el-button :disabled="loading" @click="emit('close')">关闭</el-button>
      <el-button type="primary" :loading="loading" :disabled="!mode" @click="generate">
        {{ file ? "重新生成 CSV" : "生成 CSV 文件" }}
      </el-button>
    </template>
  </ElDialog>
</template>
