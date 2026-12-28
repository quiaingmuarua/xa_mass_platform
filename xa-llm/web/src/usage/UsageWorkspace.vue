<script setup lang="ts">
import { computed } from "vue";
import { useRoute, useRouter } from "vue-router";
import UsageView from "./UsageView.vue";
import UsageHistory from "./UsageHistory.vue";

defineProps<{
  base: string;
  admin: boolean;
  observe: boolean;
  runtimeView?: boolean;
  tracing: boolean;
  preview: boolean;
  models: string[];
  consumption?: boolean;
}>();
const route = useRoute(),
  router = useRouter();
const recent = computed(() => route.query.window === "runtime");
function toggle() {
  const query = { ...route.query };
  if (recent.value) delete query.window;
  else query.window = "runtime";
  void router.push({ query });
}
</script>
<template>
  <div>
    <div class="usage-mode">
      <span>{{
        recent ? "本次运行 · 近期样本随重启清空" : "历史明细 · 按完成时间统计"
      }}</span>
      <button type="button" class="llm-text" @click="toggle">
        {{ recent ? "返回历史统计" : "本次运行与近期样本" }}
      </button>
    </div>
    <UsageView v-if="recent" v-bind="$props" />
    <UsageHistory v-else :key="route.fullPath" v-bind="$props" />
  </div>
</template>
<style scoped>
.usage-mode {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  color: var(--rv-text-secondary);
  font-size: 13px;
  margin-bottom: 14px;
}
</style>
