<script setup lang="ts">
import { computed } from "vue";
import { taskProgress, type CheckTask } from "./model";
import { quantity } from "./workbench";

const props = defineProps<{ task: CheckTask; detailed?: boolean }>();

const total = computed(() => props.task.totalCount ?? 0);
const succeeded = computed(() => props.task.succeededCount);
const failed = computed(() => props.task.failedCount);
const processed = computed(() =>
  succeeded.value === undefined || failed.value === undefined
    ? undefined
    : succeeded.value + failed.value
);
const pct = computed(() =>
  processed.value === undefined ? 0 : taskProgress(props.task)
);
const successWidth = computed(() =>
  total.value > 0 && succeeded.value !== undefined
    ? Math.min(100, (succeeded.value / total.value) * 100)
    : 0
);
const failWidth = computed(() =>
  total.value > 0 && failed.value !== undefined
    ? Math.min(100 - successWidth.value, (failed.value / total.value) * 100)
    : 0
);
</script>

<template>
  <div class="checks-progress-mini" :class="{ 'checks-progress--detailed': detailed }">
    <div class="checks-progress-caption">
      <span>
        {{ quantity(processed) }} / {{ quantity(task.totalCount) }}
        <span v-if="!detailed && (failed ?? 0) > 0" class="checks-metric-danger">
          · 失败 {{ quantity(failed) }}
        </span>
      </span>
      <strong>{{ processed === undefined ? "—" : pct + "%" }}</strong>
    </div>
    <div
      class="checks-progress-track"
      role="progressbar"
      aria-label="任务处理进度"
      :aria-valuenow="processed === undefined ? undefined : pct"
      :aria-valuemin="0"
      :aria-valuemax="100"
    >
      <span
        class="checks-progress-seg checks-progress-seg--success"
        :style="{ width: successWidth + '%' }"
      ></span>
      <span
        class="checks-progress-seg checks-progress-seg--danger"
        :style="{ width: failWidth + '%' }"
      ></span>
    </div>
    <div v-if="detailed" class="checks-progress-breakdown">
      <span
        >成功 <strong>{{ quantity(succeeded) }}</strong></span
      >
      <span :class="{ 'checks-metric-danger': (failed ?? 0) > 0 }">
        失败 <strong>{{ quantity(failed) }}</strong>
      </span>
      <span class="checks-metric-muted">
        {{ task.state === "terminal" ? "未完成" : "待处理" }}
        <strong>{{ quantity(task.activeCount) }}</strong>
      </span>
      <span class="checks-metric-muted">
        总量 <strong>{{ quantity(task.totalCount) }}</strong>
      </span>
    </div>
  </div>
</template>
