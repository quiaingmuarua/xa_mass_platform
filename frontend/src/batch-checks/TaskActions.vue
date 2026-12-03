<script setup lang="ts">
import { computed, ref } from "vue";
import { ArrowDown } from "@element-plus/icons-vue";
import {
  ElDropdown,
  ElDropdownItem,
  ElDropdownMenu,
  type ButtonInstance
} from "element-plus";
import "element-plus/es/components/dropdown/style/css";
import "element-plus/es/components/dropdown-menu/style/css";
import "element-plus/es/components/dropdown-item/style/css";
import type { TaskHistorySource } from "@/task-history/source";
import { resolveCheckExportSource } from "./history";
import type { CheckTask } from "./model";
import type { BatchCheckTaskSource } from "./task-source";
import { taskStage, type TaskAction } from "./workbench";

const props = defineProps<{
  task: CheckTask;
  source: BatchCheckTaskSource;
  historySource?: TaskHistorySource;
  hidePreview?: boolean;
  blocked?: boolean;
}>();
const emit = defineEmits<{ action: [action: TaskAction, trigger?: HTMLElement] }>();

const trigger = ref<ButtonInstance>();
const stage = computed(() => taskStage(props.task));
const exportSource = computed(() =>
  resolveCheckExportSource(props.task, props.source, props.historySource)
);

const actions = computed<TaskAction[]>(() => {
  const items: TaskAction[] =
    props.task.managed || !props.task.checkId
      ? ["preview"]
      : stage.value === "pre_review"
        ? ["import", "approve", "close"]
        : stage.value === "running"
          ? ["preview", "close"]
          : stage.value === "terminal"
            ? ["preview", "export"]
            : ["preview"];
  return props.hidePreview ? items.filter((item) => item !== "preview") : items;
});

const primaryAction = computed<TaskAction | undefined>(() => {
  if (props.task.managed || !props.task.checkId) return undefined;
  if (stage.value === "pre_review") return "approve";
  if (stage.value === "terminal") return "export";
  if (stage.value === "running" && !props.hidePreview) return "preview";
  return undefined;
});

const labels: Record<TaskAction, string> = {
  preview: "预览结果",
  import: "导入种子",
  approve: "核对并启动",
  close: "中止任务",
  export: "导出结果"
};

const shortLabels: Record<TaskAction, string> = {
  preview: "预览",
  import: "导入",
  approve: "启动",
  close: "中止",
  export: "导出"
};

function unavailable(action: TaskAction) {
  if (action === "preview") return "";
  if (action === "export") {
    if (props.task.retention?.phase === "RELEASED") {
      if (!props.task.retention.historyId || !props.historySource)
        return "请从历史任务入口查看和导出";
      return props.blocked ? "请先等待操作完成或刷新有效状态" : "";
    }
    if (!exportSource.value) return "暂未接入";
    return props.blocked ? "请先等待操作完成或刷新有效状态" : "";
  }
  if (props.task.retention?.phase === "RELEASED") return "请从历史任务入口查看和导出";
  if (action === "approve" && !props.task.totalCount) return "请先导入种子";
  const supported =
    action === "import"
      ? !!props.source.importSeeds
      : action === "approve"
        ? !!props.source.approveTask
        : !!props.source.closeTask;
  if (!supported) return "暂未接入";
  return props.blocked ? "请先等待操作完成或刷新有效状态" : "";
}

function command(action: TaskAction) {
  if (!unavailable(action)) emit("action", action, trigger.value?.$el);
}

function runPrimary(event: MouseEvent) {
  const action = primaryAction.value;
  if (action && !unavailable(action)) {
    emit("action", action, event.currentTarget as HTMLElement);
  }
}
</script>

<template>
  <div v-if="actions.length" class="checks-row-actions">
    <el-button
      v-if="primaryAction"
      size="small"
      :type="
        primaryAction === 'approve' || (hidePreview && primaryAction === 'export')
          ? 'primary'
          : 'default'
      "
      :link="!hidePreview"
      :disabled="!!unavailable(primaryAction)"
      :title="unavailable(primaryAction) || undefined"
      @click="runPrimary"
    >
      {{ hidePreview ? labels[primaryAction] : shortLabels[primaryAction] }}
    </el-button>
    <div class="checks-action-group">
      <ElDropdown trigger="click" @command="command">
        <el-button
          ref="trigger"
          size="small"
          :aria-label="'任务操作：' + (task.name || task.taskId)"
        >
          操作 <ArrowDown class="checks-menu-arrow" aria-hidden="true" />
        </el-button>
        <template #dropdown>
          <ElDropdownMenu>
            <ElDropdownItem
              v-for="action in actions"
              :key="action"
              :command="action"
              :disabled="!!unavailable(action)"
            >
              {{
                action === "close" && stage === "pre_review"
                  ? "取消任务"
                  : labels[action]
              }}{{ unavailable(action) ? " · " + unavailable(action) : "" }}
            </ElDropdownItem>
          </ElDropdownMenu>
        </template>
      </ElDropdown>
    </div>
  </div>
</template>
