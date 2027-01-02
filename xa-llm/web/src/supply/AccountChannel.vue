<script setup lang="ts">
import { computed, ref } from "vue";
import { modelIds, routeEntries, nativeName } from "../shared/protocols";
import { Plus } from "@element-plus/icons-vue";
import type { Directory } from "./definitions";

const props = defineProps<{
  directory: Directory;
  selected?: string;
  model?: string;
}>();
const emit = defineEmits<{ select: [id: string]; create: [] }>();

// The account list always comes from saved definitions. A template or a
// Host-local name cannot establish the identity of a global channel.
const channels = computed(() => {
  const options = Object.entries(props.directory.apiProviders);
  const names = new Set<string>(),
    duplicates = new Set<string>();
  for (const [, c] of options) {
    if (names.has(c.displayName)) duplicates.add(c.displayName);
    names.add(c.displayName);
  }
  return options.map(([id, c]) => ({
    id,
    name: duplicates.has(c.displayName) ? c.displayName + " · " + id : c.displayName,
    domain: [
      ...new Set(
        routeEntries(c).map(([, r]) => r.endpoint?.split("/")[2] ?? "由 Host 指定地址")
      )
    ].join(" · "),
    protocols: routeEntries(c)
      .map(([name]) => nativeName(name))
      .join(" · "),
    models: modelIds(c),
    supported: !props.model || modelIds(c).includes(props.model)
  }));
});
const search = ref("");
const expanded = ref(false);
const active = computed(() => channels.value.find((c) => c.id === props.selected));
const choosing = computed(() => !active.value || expanded.value);
const visible = computed(() => {
  const term = search.value.trim().toLowerCase();
  return term
    ? channels.value.filter((c) =>
        [c.name, c.domain, c.id, ...c.models].some((s) =>
          s?.toLowerCase().includes(term)
        )
      )
    : channels.value;
});
function choose(id: string) {
  search.value = "";
  expanded.value = false;
  if (id !== props.selected) emit("select", id);
}
</script>
<template>
  <section class="account-channel" aria-label="API 渠道">
    <div class="channel-label">
      <strong>API 渠道{{ active ? " · " + active.name : "" }}</strong>
      <button
        v-if="active"
        type="button"
        class="llm-text"
        :aria-expanded="choosing"
        @click="
          expanded = !expanded;
          search = '';
        "
      >
        {{ choosing ? "收起" : "切换" }}
      </button>
      <small v-if="model">为 {{ model }} 添加供给</small>
      <button type="button" class="llm-text" @click="emit('create')">
        <Plus />添加 API 渠道
      </button>
    </div>
    <div v-show="choosing" class="channel-options">
      <input
        v-if="channels.length > 6"
        v-model="search"
        aria-label="搜索 API 渠道或模型"
        type="search"
        placeholder="搜索渠道、域名或模型"
      />
      <div
        v-if="visible.length"
        id="account-api-channel"
        class="channel-grid"
        role="group"
        aria-label="选择 API 渠道"
      >
        <button
          v-for="c in visible"
          :key="c.id"
          type="button"
          :value="c.id"
          :title="[c.name, c.domain, ...c.models].join(' · ')"
          :aria-pressed="selected === c.id"
          :disabled="!c.supported && selected !== c.id"
          @click="choose(c.id)"
        >
          <b>{{ c.name }}</b>
          <small>{{ c.protocols }}</small
          ><small>{{ c.domain }}</small>
          <span>{{
            c.supported ? c.models.length + " 个模型" : "不支持 " + model
          }}</span>
        </button>
      </div>
      <small v-else-if="channels.length"
        >没有匹配的渠道。<button type="button" class="llm-text" @click="search = ''">
          清空搜索
        </button></small
      >
      <small v-else>请先添加 API 渠道，或接入 Magpie 发现可用模型。</small>
    </div>
  </section>
</template>
<style scoped>
.channel-options,
.account-channel {
  display: grid;
  gap: 10px;
  min-width: 0;
}
.channel-label {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.channel-label button {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  font-size: 13px;
}
.channel-label svg {
  width: 15px;
}
.channel-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 165px), 1fr));
  gap: 8px;
  padding: 2px;
  margin: -2px;
  max-height: 210px;
  overflow: auto;
}
.channel-grid button {
  position: relative;
  display: grid;
  align-content: start;
  gap: 4px;
  min-width: 0;
  padding: 12px 14px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  background: var(--rv-surface);
  color: var(--rv-text);
  cursor: pointer;
  text-align: left;
  font: inherit;
  transition:
    border-color 0.12s,
    background-color 0.12s;
}
.channel-grid button:is(:hover, :focus-visible):enabled {
  border-color: var(--rv-primary);
}
.channel-grid button:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.channel-grid button[aria-pressed="true"] {
  border-color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.channel-grid b {
  font-size: 14px;
  line-height: 1.4;
  font-weight: 600;
  padding-right: 16px;
  overflow-wrap: anywhere;
}
.channel-grid button[aria-pressed="true"] b,
.channel-grid button[aria-pressed="true"] span {
  color: var(--rv-primary);
}
.channel-grid button[aria-pressed="true"]::after {
  content: "✓";
  font-weight: 600;
  position: absolute;
  right: 11px;
  top: 12px;
  color: var(--rv-primary);
}
small,
.channel-grid button span {
  color: var(--rv-text-secondary);
  font-size: 12px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.channel-grid small {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
@media (max-width: 560px) {
  .channel-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .channel-grid button {
    padding: 10px;
  }
  .channel-grid button[aria-pressed="true"]::after {
    right: 8px;
    top: 9px;
  }
}
</style>
