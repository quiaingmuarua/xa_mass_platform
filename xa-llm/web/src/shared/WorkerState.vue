<script setup lang="ts">
import { computed } from "vue";
import {
  presentNetworkState,
  presentSchedulingState
} from "@/worker-status/presentation";
import { clock, type Observation } from "./observations";

const props = defineProps<{
  workerId: string;
  data: Observation;
  axis: "network" | "scheduling";
}>();
const entry = computed(() => {
  if (props.axis === "network") {
    const item = props.data.network?.get(props.workerId);
    return item && { ...presentNetworkState(item.state), at: item.readAt };
  }
  const item = props.data.scheduling?.get(props.workerId);
  return item && { ...presentSchedulingState(item.state), at: item.readAt };
});
</script>
<template>
  <div v-if="entry" class="llm-state" :title="entry.description + ' · ' + entry.at">
    <span class="llm-badge" :class="entry.tone">{{ entry.label }}</span>
    <small>{{ clock(entry.at) }}</small>
  </div>
  <span v-else class="llm-muted">{{ data.loading ? "读取中" : "未观测" }}</span>
</template>
