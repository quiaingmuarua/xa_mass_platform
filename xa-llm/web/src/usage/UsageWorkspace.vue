<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useKeys } from "../consumption/keys";
import { usageSelection } from "./selection";
import { useRoute, useRouter } from "vue-router";
import UsageView from "./UsageView.vue";
import UsageHistory from "./UsageHistory.vue";

const props = defineProps<{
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
const { keys } = useKeys(props.base);
const selected = computed<Record<string, string>>(() =>
  props.tracing ? {} : usageSelection(route.query)
);
const currentKey = computed(() =>
  keys.value.find((k) => k.keyId === selected.value.key)
);

// Applying a filter already starts the read in the active view. Only external
// navigation (including Back/Forward) needs to initialize that view again.
const visit = ref(0);
let applying = "";
watch(
  () => route.fullPath,
  (path) => {
    if (path !== applying) visit.value++;
    applying = "";
  }
);
function apply(filters: Record<string, string>, dates?: Record<string, string>) {
  if (props.tracing) return;
  const query = { ...route.query };
  for (const name of Object.keys(selected.value)) delete query[name];
  const { period, from, to } = selected.value;
  Object.assign(
    query,
    usageSelection({ ...filters, ...(dates ?? { period, from, to }) })
  );
  const path = router.resolve({ query }).fullPath;
  if (path === route.fullPath) return;
  applying = path;
  void router.push({ query });
}
function choose(id: string) {
  void router.push({
    query: {
      ...route.query,
      period: !id && selected.value.period === "15m" ? "today" : selected.value.period,
      key: id || undefined,
      messageId: undefined,
      callId: undefined
    }
  });
}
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
    <div v-if="!tracing && route.query.key" class="usage-key">
      <span>个人 Key</span>
      <template v-if="selected.key">
        <select
          v-if="keys.length"
          aria-label="选择个人 Key"
          :value="selected.key"
          @change="choose(($event.target as HTMLSelectElement).value)"
        >
          <option v-if="!currentKey" :value="selected.key">{{ selected.key }}</option>
          <option v-for="key in keys" :key="key.keyId" :value="key.keyId">
            {{ key.name }} · {{ key.keyId.slice(0, 8) }}
          </option>
        </select>
        <code v-else>{{ selected.key }}</code>
      </template>
      <span v-else role="alert">Key ID 无效，请清除后重新选择。</span>
      <button class="llm-text" type="button" @click="choose('')">清除 Key</button>
    </div>
    <template v-if="tracing || !route.query.key || selected.key">
      <UsageView
        v-if="recent"
        :key="visit"
        v-bind="$props"
        :selection="selected"
        @apply="apply"
      />
      <UsageHistory
        v-else
        :key="visit"
        v-bind="$props"
        :selection="selected"
        @apply="apply"
      />
    </template>
  </div>
</template>
<style scoped>
.usage-key {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 13px;
  margin-bottom: 14px;
}
.usage-key select,
.usage-key code {
  max-width: 100%;
  overflow-wrap: anywhere;
}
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
