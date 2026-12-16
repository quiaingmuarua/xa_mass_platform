<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { ArrowDown, ArrowRight, Monitor } from "@element-plus/icons-vue";
import {
  observedCount,
  type Observation,
  type ProviderView,
  type ResourceGroups
} from "../shared/observations";
import WorkerSamples from "./WorkerSamples.vue";

const props = defineProps<{
  data: Observation;
  groups: ResourceGroups;
  filter: string;
  selected?: ProviderView;
}>();
defineEmits<{ model: [id: string] }>();
const collapsed = ref(new Set<string>());
const expanded = ref(new Set<ProviderView>(props.selected ? [props.selected] : []));
const selectedButton = ref<HTMLButtonElement>();
onMounted(() => selectedButton.value?.focus());

function toggle<T>(items: Set<T>, key: T) {
  if (items.has(key)) items.delete(key);
  else items.add(key);
}
const visible = computed(() =>
  props.groups.hosts
    .map((host) => ({
      ...host,
      providers: host.providers.filter((p) =>
        [host.hostKey, p.providerId, ...p.models].some((value) =>
          value.toLowerCase().includes(props.filter)
        )
      )
    }))
    .filter((host) => host.providers.length)
);
const unassigned = computed(() =>
  props.groups.unassigned.filter(
    (row) =>
      !props.filter ||
      props.groups.workerDeclarations
        .get(row.workerId)
        ?.some((id) => id.toLowerCase().includes(props.filter))
  )
);
const showUnassigned = ref(false);
</script>
<template>
  <div v-if="!visible.length && !unassigned.length" class="llm-empty">
    {{ filter ? "没有匹配的资源" : "本次未观测到 Worker" }}
  </div>
  <section v-for="host in visible" :key="host.hostKey" class="host-section">
    <h2>
      <button
        type="button"
        class="host-title"
        :aria-expanded="!collapsed.has(host.hostKey)"
        @click="toggle(collapsed, host.hostKey)"
      >
        <component :is="collapsed.has(host.hostKey) ? ArrowRight : ArrowDown" />
        <Monitor class="machine" />
        <span>{{ host.hostKey }}</span>
        <small
          >{{ host.providers.length }} Provider ·
          {{ host.providers.reduce((n, p) => n + p.workers.length, 0) }} Worker</small
        >
      </button>
    </h2>
    <template v-if="!collapsed.has(host.hostKey)">
      <div class="provider-grid headings">
        <span>Provider</span><span>声明模型</span><span>Worker 样本</span
        ><span>已连接</span><span>恢复中</span>
      </div>
      <div
        v-for="provider in host.providers"
        :key="provider.providerId"
        class="provider"
      >
        <div class="provider-grid">
          <div class="name">
            <button
              :ref="
                (el) => {
                  if (selected === provider) selectedButton = el as HTMLButtonElement;
                }
              "
              type="button"
              class="expand"
              :aria-expanded="expanded.has(provider)"
              @click="toggle(expanded, provider)"
            >
              <component :is="expanded.has(provider) ? ArrowDown : ArrowRight" />
              {{ provider.providerId }}
            </button>
            <span v-if="provider.replicaConflict" class="llm-badge warning"
              >副本坐标冲突</span
            >
            <span v-if="provider.inconsistentModels" class="llm-badge warning"
              >模型声明不一致</span
            >
          </div>
          <div class="models">
            <button
              v-for="id in provider.models"
              :key="id"
              type="button"
              class="llm-badge"
              :class="groups.unknownModels.has(id) ? 'warning' : 'primary'"
              @click="$emit('model', id)"
            >
              {{ id }}<template v-if="groups.unknownModels.has(id)"> · 未准入</template>
            </button>
            <span v-if="!provider.models.size" class="llm-badge warning"
              >模型声明缺失或无效</span
            >
          </div>
          <span data-label="样本">{{ provider.workers.length }}</span>
          <span data-label="已连接"
            ><i
              v-if="observedCount(data, provider.workers, 'network')"
              class="llm-dot"
            />{{ observedCount(data, provider.workers, "network") ?? "—" }}</span
          >
          <span data-label="恢复中">{{
            observedCount(data, provider.workers, "scheduling") ?? "—"
          }}</span>
        </div>
        <WorkerSamples
          v-if="expanded.has(provider)"
          :workers="provider.workers"
          :data="data"
          :groups="groups"
          :provider="provider"
        />
      </div>
    </template>
  </section>
  <section v-if="unassigned.length" class="host-section">
    <button
      class="host-title"
      :aria-expanded="showUnassigned"
      @click="showUnassigned = !showUnassigned"
    >
      <component :is="showUnassigned ? ArrowDown : ArrowRight" />
      无法归属的样本
      <small>缺少 Host 或 Provider · {{ unassigned.length }} Worker</small>
    </button>
    <WorkerSamples
      v-if="showUnassigned"
      :workers="unassigned"
      :data="data"
      :groups="groups"
    />
  </section>
</template>

<style scoped>
.host-title,
.expand,
.models button {
  border: 0;
  cursor: pointer;
  text-align: left;
  overflow-wrap: anywhere;
}
.host-title,
.expand {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--rv-text);
  font: inherit;
  font-weight: 600;
}
.host-title {
  width: 100%;
  padding: 15px 20px;
  background: var(--rv-bg);
  border-top: 1px solid var(--rv-border);
}
.host-title small {
  margin-left: auto;
  font-weight: 500;
  text-align: right;
  flex-shrink: 0;
}
.expand {
  padding: 6px 0;
  background: transparent;
}
.host-title:hover,
.expand:hover {
  color: var(--rv-primary);
}
.host-title:focus-visible {
  outline-offset: -3px;
}
svg {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
  color: var(--rv-text-secondary);
}
.machine {
  color: var(--rv-primary);
  width: 18px;
  height: 18px;
}
.provider-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 2fr) repeat(3, minmax(88px, 0.55fr));
  align-items: center;
  gap: 12px;
  padding: 12px 22px;
}
.provider-grid > span {
  text-align: right;
}
.headings {
  font-size: 13px;
  color: var(--rv-text-secondary);
  padding-block: 10px;
}
.headings span:nth-child(-n + 2) {
  text-align: left;
}
.headings span:first-child {
  padding-left: 24px;
}
.provider {
  border-top: 1px solid var(--rv-border);
}
.provider:hover {
  background: color-mix(in srgb, var(--rv-primary-soft) 28%, var(--rv-surface));
}
.models,
.name {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}
.models button {
  white-space: normal;
  min-width: 0;
  user-select: text;
  font-family: inherit;
}
.models button:hover {
  text-decoration: underline;
}
@media (max-width: 820px) {
  .host-title {
    font-size: 14px;
    gap: 6px;
    flex-wrap: wrap;
    padding: 12px;
  }
  .provider-grid {
    grid-template-columns: repeat(3, 1fr);
    padding: 10px 14px;
    gap: 8px;
    font-size: 13px;
  }
  .headings {
    display: none;
  }
  .provider-grid > div {
    grid-column: 1/-1;
  }
  .provider-grid > span {
    text-align: left;
  }
  .provider-grid > span::before {
    content: attr(data-label);
    color: var(--rv-text-secondary);
    margin-right: 6px;
    font-size: 12px;
  }
}
</style>
