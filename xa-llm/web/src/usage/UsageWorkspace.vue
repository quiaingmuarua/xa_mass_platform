<script setup lang="ts">
import { consumptionGroupsKey } from "../shared/context";
import { inject, computed, defineAsyncComponent, ref, watch } from "vue";
import { keyId, usageSelection } from "./selection";
import { useRoute, useRouter } from "vue-router";
import UsageView from "./UsageView.vue";
import VideoHistory from "./VideoHistory.vue";
import UsageHistory from "./UsageHistory.vue";

const fixed = inject(consumptionGroupsKey, false);
const BusinessReport = defineAsyncComponent(() => import("./BusinessReport.vue"));
const emit = defineEmits<{ wallet: [id: string, from: string, to: string] }>();
const { keys, ...context } = defineProps<{
  keys: readonly { keyId: string; name: string }[];
  base: string;
  admin: boolean;
  observe: boolean;
  runtimeView?: boolean;
  wallet?: boolean;
  tracing: boolean;
  preview: boolean;
  models: string[];
  videoEnabled?: boolean;
  videoModels?: string[];
  consumption?: boolean;
}>();
const route = useRoute(),
  router = useRouter();
const selected = computed<Record<string, string>>(() =>
  context.tracing ? {} : usageSelection(route.query)
);
const overview = computed(
  () =>
    fixed &&
    !context.tracing &&
    (route.query.view === "overview" || !Object.keys(route.query).length)
);
const offerVideo = computed(
  () =>
    !context.tracing &&
    (context.videoEnabled || (context.admin && context.videoModels?.length))
);
function switchKind(video: boolean) {
  void router.push({
    query: {
      kind: video ? "video" : undefined,
      view: fixed && !video ? "history" : undefined,
      key: selected.value.key
    }
  });
}
const recent = computed(
  () => route.query.window === "runtime" && !selected.value.callId
);
const historyOnly = computed(() =>
  ["maker", "channel", "streaming", "pricing", "consumptionPricing"].some(
    (name) => selected.value[name]
  )
);
const currentKey = computed(() => keys.find((k) => k.keyId === selected.value.key));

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
  if (context.tracing) return;
  // A recent read only replaces the fields that the runtime accepts.
  const query = usageSelection({ ...(dates ?? selected.value), ...filters });
  if (recent.value) query.window = "runtime";
  if (fixed) {
    query.view = "history";
    if (filters.group && keyId.test(filters.group))
      query.consumptionGroup = filters.group;
  }
  const path = router.resolve({ query }).fullPath;
  if (path === route.fullPath) return;
  applying = path;
  void router.push({ query });
}
function choose(id: string) {
  void router.push({
    query: {
      ...selected.value,
      window: recent.value ? "runtime" : undefined,
      period: !id && selected.value.period === "15m" ? "today" : selected.value.period,
      key: id || undefined,
      messageId: undefined,
      callId: undefined
    }
  });
}
function toggle() {
  const query = { ...(context.tracing ? route.query : selected.value) };
  if (recent.value) delete query.window;
  else query.window = "runtime";
  void router.push({ query });
}
</script>
<template>
  <div>
    <component :is="fixed.overview" v-if="fixed && overview" :base="context.base" />
    <template v-else>
      <div v-if="offerVideo || (!tracing && admin)" class="llm-inline media-tabs">
        <button
          class="llm-text"
          :aria-pressed="
            route.query.kind !== 'video' && route.query.kind !== 'business'
          "
          @click="switchKind(false)"
        >
          对话调用
        </button>
        <button
          v-if="admin && !tracing"
          class="llm-text"
          :aria-pressed="route.query.kind === 'business'"
          @click="router.push({ query: { kind: 'business' } })"
        >
          业务对账
        </button>
        <button
          v-if="offerVideo"
          class="llm-text"
          :aria-pressed="route.query.kind === 'video'"
          @click="switchKind(true)"
        >
          视频任务
        </button>
      </div>
      <template v-if="!tracing && route.query.kind === 'business'">
        <p v-if="!admin" role="alert">需要模型项目管理权限才能核对业务。</p>
        <p v-else-if="preview" role="status">
          业务对账需要已提交的调用，请连接实际服务。
        </p>
        <BusinessReport
          v-else
          :base="context.base"
          :can-open-wallet="context.wallet"
          @wallet="(id, from, to) => emit('wallet', id, from, to)"
        />
      </template>
      <template v-else-if="!tracing && route.query.kind === 'video'">
        <VideoHistory
          v-if="offerVideo"
          :base="base"
          :admin="admin"
          :personal="!!context.videoEnabled"
          :keys="keys"
          :models="context.videoModels ?? []"
        />
        <p v-else role="alert">当前环境未提供视频任务查询。</p>
      </template>
      <template v-else>
        <div class="usage-mode">
          <span>{{
            recent ? "本次运行 · 近期样本随重启清空" : "历史明细 · 按完成时间统计"
          }}</span>
          <span v-if="selected.callId"
            >Call ID 精确定位仅适用于历史明细，清除后可查看近期样本。</span
          >
          <button v-else type="button" class="llm-text" @click="toggle">
            {{ recent ? "返回历史统计" : "本次运行与近期样本" }}
          </button>
        </div>
        <p v-if="recent && historyOnly">
          近期样本不按厂商、实际渠道、输出方式或计价状态筛选。返回历史明细后恢复这些条件。
        </p>
        <div v-if="!tracing && route.query.key" class="usage-key">
          <span>个人 Key</span>
          <template v-if="selected.key">
            <select
              v-if="keys.length"
              aria-label="选择个人 Key"
              :value="selected.key"
              @change="choose(($event.target as HTMLSelectElement).value)"
            >
              <option v-if="!currentKey" :value="selected.key">
                {{ selected.key }}
              </option>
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
            v-bind="context"
            :selection="selected"
            @apply="apply"
          />
          <UsageHistory
            v-else
            :key="visit"
            v-bind="context"
            :selection="
              fixed && typeof route.query.consumptionGroup === 'string'
                ? { ...selected, group: route.query.consumptionGroup }
                : selected
            "
            @apply="apply"
          />
        </template>
      </template>
    </template>
  </div>
</template>
<style scoped>
.media-tabs {
  margin-bottom: 16px;
  border-bottom: 1px solid var(--rv-border);
}
.media-tabs button {
  padding: 8px 10px;
}
.media-tabs button[aria-pressed="true"] {
  border-bottom: 2px solid currentColor;
  font-weight: 600;
}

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
