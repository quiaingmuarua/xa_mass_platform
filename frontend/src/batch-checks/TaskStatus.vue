<script setup lang="ts">
import { computed } from "vue";
import { retentionLabel } from "@/task-management/retention";
import type { CheckTask } from "./model";
import { taskLabel, taskStage, type PreviewState } from "./workbench";

const props = defineProps<{ task: CheckTask; preview?: PreviewState }>();
const retention = computed(() =>
  props.task.state === "terminal" ? retentionLabel(props.task.retention) : ""
);
</script>

<template>
  <span class="checks-status-wrap">
    <span
      class="checks-status"
      :class="[
        'state-' + taskStage(task),
        preview?.endReason ? 'reason-' + preview.endReason : ''
      ]"
    >
      {{ taskLabel(task, preview) }}
    </span>
    <span
      v-if="retention"
      class="checks-retention-chip"
      :class="{ 'is-archived': task.retention?.phase === 'RELEASED' }"
    >
      {{ retention }}
    </span>
  </span>
</template>
