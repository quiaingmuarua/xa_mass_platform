<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from "vue";
import {
  Box,
  Connection,
  Cpu,
  Link,
  Monitor,
  Search,
  Warning
} from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import {
  bindingsRoute,
  observedCount,
  resourceGroups,
  workerRoute,
  type Observation,
  type ProviderView
} from "../shared/observations";
import ProviderGroups from "./ProviderGroups.vue";
import ModelCatalog from "./ModelCatalog.vue";

const props = defineProps<{ catalog: ChatCatalog; data?: Observation }>();
defineEmits<{ use: [model: string] }>();
const sample = computed(() => props.data?.sample);
const group = computed(() => props.data?.config?.workerGroupId);
const declared = computed(
  () => props.data?.config?.models.map((m) => m.modelId) ?? props.catalog.models
);
const cohort = computed(
  () => sample.value && resourceGroups(declared.value, sample.value.workers)
);
const connected = computed(
  () =>
    props.data &&
    cohort.value &&
    observedCount(props.data, cohort.value.unique, "network")
);
const resources = ref(!!props.data);
const open = ref<string | null>(props.catalog.defaultModel);
const selected = shallowRef<ProviderView>();
watch(sample, () => (selected.value = undefined));
const panel = ref<HTMLElement>();
const search = ref("");
const filter = computed(() => search.value.trim().toLowerCase());
function showProvider(provider: ProviderView) {
  selected.value = provider;
  search.value = "";
  resources.value = true;
}
async function showModel(id: string) {
  open.value = id;
  search.value = "";
  resources.value = false;
  await nextTick();
  panel.value
    ?.querySelector<HTMLButtonElement>('.llm-toggle[aria-expanded="true"]')
    ?.focus();
}
</script>

<template>
  <section
    v-if="data"
    class="llm-metrics llm-panel resource-metrics"
    aria-label="模型资源概览"
  >
    <div>
      <i><Monitor /></i
      ><span
        >观测 Host<strong>{{ cohort?.hosts.length ?? "—" }}</strong></span
      >
    </div>
    <div>
      <i><Box /></i
      ><span
        >观测 Provider<strong>{{ cohort?.providerCount ?? "—" }}</strong></span
      >
    </div>
    <div>
      <i><Cpu /></i
      ><span
        >Worker 样本<strong>{{ cohort?.unique.length ?? "—" }}</strong></span
      >
    </div>
    <div>
      <i class="mint"><Connection /></i
      ><span
        >样本已连接<strong>{{ connected ?? "—" }}</strong></span
      >
    </div>
  </section>
  <div
    v-if="data && sample && (!sample.returnedCount || connected === 0)"
    class="llm-warning"
    role="status"
  >
    <Warning />
    <span
      >{{
        sample.returnedCount
          ? "本次样本中未观测到已连接的 Worker。"
          : "本次采样未返回可读的 Worker 记录。"
      }}模型目录仍可访问。</span
    >
    <router-link :to="{ path: '/llm', query: { view: 'scheduling' } }"
      >查看调度观测 →</router-link
    >
  </div>
  <section
    ref="panel"
    class="llm-panel llm-models"
    :class="{ consumer: !data }"
    aria-label="模型资源"
  >
    <div v-if="data" class="resource-tools">
      <div class="resource-toggle" role="group" aria-label="资源视角">
        <button
          type="button"
          :aria-pressed="resources"
          @click="
            resources = true;
            selected = undefined;
          "
        >
          按资源
        </button>
        <button type="button" :aria-pressed="!resources" @click="resources = false">
          按模型
        </button>
      </div>
      <label class="filter"
        ><Search /><input
          v-model="search"
          type="search"
          aria-label="筛选资源"
          placeholder="搜索 Host、Provider 或模型"
          autocomplete="off"
      /></label>
    </div>
    <div
      v-if="
        sample && (sample.sampledCount >= sample.sampleLimit || sample.unreadableCount)
      "
      class="sample-warning"
      role="status"
    >
      <span v-if="sample.sampledCount >= sample.sampleLimit"
        >已达采样上限，仅显示部分观测。</span
      >
      <span v-if="sample.unreadableCount"
        >{{ sample.unreadableCount }} 条记录不可读。</span
      >
    </div>
    <template v-if="data && resources">
      <ProviderGroups
        v-if="cohort"
        :key="sample?.generatedAt"
        :groups="cohort"
        :filter="filter"
        :data="data"
        :selected="selected"
        @model="showModel"
      />
      <div v-else class="llm-empty">
        {{
          data.loading
            ? "正在读取资源…"
            : "Worker 样本暂时不可用，请切换到按模型查看目录。"
        }}
      </div>
    </template>
    <ModelCatalog
      v-else
      v-model:open="open"
      :data="data"
      :catalog="catalog"
      :declared="declared"
      :filter="filter"
      :cohort="cohort"
      @provider="showProvider"
      @use="$emit('use', $event)"
    />
    <footer v-if="data" class="llm-foot">
      <span v-if="sample"
        >本次采样 {{ sample.sampledCount }} 条，返回
        {{ sample.returnedCount }} 条，不可读 {{ sample.unreadableCount }} 条。上限
        {{ sample.sampleLimit }}，按 Worker ID 去重。Host 与 Provider
        来自副本声明，模型共享容量，连接数不代表空闲槽位。</span
      >
      <div v-if="group" class="llm-tools">
        <router-link :to="workerRoute(group)"><Link />Worker Runtime</router-link>
        <router-link :to="bindingsRoute(group)">资源绑定 ↗</router-link>
      </div>
    </footer>
  </section>
</template>

<style scoped>
.resource-tools,
.filter {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.resource-tools {
  justify-content: space-between;
  padding: 14px 18px;
}
.filter {
  flex-wrap: nowrap;
  gap: 8px;
  padding: 0 10px;
  max-width: 100%;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border-strong);
  border-radius: 8px;
  color: var(--rv-text-secondary);
}
.filter:focus-within {
  border-color: var(--rv-primary);
}
.filter svg {
  width: 16px;
  height: 16px;
}
.filter input {
  min-width: 0;
  flex: 1;
  width: 225px;
  height: 34px;
  color: var(--rv-text);
  background: transparent;
  outline: none;
  border: none;
  font: inherit;
  font-size: 13px;
}
.sample-warning {
  padding: 12px 16px;
  font-size: 13px;
  margin: 0;
  background: var(--rv-warning-soft);
}
.llm .resource-metrics {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
@media (max-width: 1050px) {
  .resource-metrics > div {
    gap: 8px;
    padding-inline: 14px;
  }
}
@media (max-width: 600px) {
  .llm .resource-metrics {
    grid-template-columns: 1fr 1fr;
    row-gap: 16px;
  }
  .resource-metrics > div:nth-child(3) {
    border-left: 0;
  }
  .filter {
    width: 100%;
  }
}
.resource-toggle {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  background: var(--rv-bg);
  border-radius: 8px;
  border: 1px solid var(--rv-border);
}
.resource-toggle button {
  border: 0;
  color: var(--rv-text-secondary);
  background: transparent;
  border-radius: 5px;
  padding: 6px 12px;
  font: inherit;
  cursor: pointer;
}
.resource-toggle button[aria-pressed="true"] {
  background: var(--rv-surface);
  color: var(--rv-primary);
  font-weight: 600;
  box-shadow: 0 1px 3px #0001;
}
</style>
