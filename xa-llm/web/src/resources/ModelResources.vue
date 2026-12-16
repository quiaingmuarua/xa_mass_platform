<script setup lang="ts">
import { computed, ref, shallowRef, watch } from "vue";
import { Box, Delete, EditPen, Monitor, Search } from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import {
  providerSupply,
  type Observation,
  type ProviderView
} from "../shared/observations";
import ModelCatalog from "./ModelCatalog.vue";
import ProviderPreview from "./ProviderPreview.vue";

const props = defineProps<{ catalog: ChatCatalog; data?: Observation }>();
defineEmits<{ use: [model: string] }>();
const supply = computed(() => props.data?.sample && providerSupply(props.data));
const declared = computed(
  () => new Set(props.data?.config?.models.map((m) => m.modelId))
);
const host = ref("");
const search = ref("");
const rows = computed(() => {
  const query = search.value.trim().toLowerCase();
  return (
    supply.value?.providers.filter(
      (p) =>
        (!host.value || host.value === p.host) &&
        (!query ||
          [p.host, p.id, ...p.models].some((value) =>
            value.toLowerCase().includes(query)
          ))
    ) ?? []
  );
});
const total = computed(() => rows.value.reduce((sum, p) => sum + p.channels, 0));
const connected = computed(() =>
  rows.value.every((p) => p.connected !== undefined)
    ? rows.value.reduce((sum, p) => sum + (p.connected ?? 0), 0)
    : undefined
);
const preview = shallowRef<{ provider: ProviderView; action: "edit" | "delete" }>();
watch(supply, (next) => {
  if (next && !next.hosts.includes(host.value)) host.value = "";
  preview.value = undefined;
});
</script>
<template>
  <section v-if="data" class="llm-panel providers" aria-label="Provider 供给">
    <header class="llm-section">
      <div class="summary">
        <h2>Provider</h2>
        <span class="llm-badge">{{ supply ? rows.length : "—" }}</span>
        <span v-if="supply && rows.length" class="llm-muted">
          <b>{{ total }}</b> 个通道
          <span v-if="connected !== undefined"> · {{ connected }} 已连接</span>
        </span>
      </div>
      <label class="search"
        ><Search /><input
          v-model="search"
          type="search"
          aria-label="筛选 Provider"
          placeholder="搜索 Host、Provider 或模型"
          autocomplete="off"
      /></label>
    </header>
    <div
      v-if="supply?.hosts.length"
      role="group"
      aria-label="筛选 Host"
      class="host-tabs"
    >
      <button :aria-pressed="!host" @click="host = ''">全部 Host</button>
      <button
        v-for="key in supply.hosts"
        :key="key"
        :aria-pressed="host === key"
        @click="host = key"
      >
        <Monitor />{{ key }}
      </button>
    </div>
    <div v-if="!rows.length" class="llm-empty">
      {{
        !supply
          ? data.loading
            ? "正在读取资源…"
            : "通道样本暂时不可用"
          : !supply.providers.length
            ? "本次未观测到可归属的 Provider"
            : "没有匹配的 Provider"
      }}
      <button v-if="search" class="llm-text" @click="search = ''">清除搜索</button>
    </div>
    <table v-else class="resource-table provider-table">
      <thead>
        <tr>
          <th>Provider</th>
          <th>Host</th>
          <th>支持模型</th>
          <th>已连接 / 通道</th>
          <th>恢复中</th>
          <th>已暂停</th>
          <th>操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="p in rows" :key="p.key">
          <td>
            <strong class="provider-name"><Box />{{ p.id }}</strong>
            <small v-if="p.conflict" class="llm-badge warning">通道编号冲突</small>
          </td>
          <td class="host-key">{{ p.host }}</td>
          <td class="models">
            <span
              v-for="model in p.models"
              :key="model"
              class="llm-badge"
              :class="declared.has(model) ? 'primary' : 'warning'"
              >{{ model
              }}<template v-if="!declared.has(model)"> · 未准入</template></span
            >
            <small v-if="!p.models.size" class="llm-badge warning">模型声明无效</small>
            <small v-if="p.inconsistent" class="llm-badge warning"
              >模型声明不一致</small
            >
          </td>
          <td class="capacity" data-label="已连接">
            <div class="ratio">
              <strong>{{ p.connected ?? "—" }}</strong> / {{ p.channels }}
              <span
                v-if="p.connected !== undefined"
                class="bar"
                :class="{ partial: p.connected < p.channels }"
                ><i :style="{ width: (p.connected / p.channels) * 100 + '%' }"
              /></span>
            </div>
          </td>
          <td class="stat" data-label="恢复中">{{ p.recovering ?? "—" }}</td>
          <td class="stat" data-label="已暂停">{{ p.paused ?? "—" }}</td>
          <td class="actions">
            <button
              :aria-label="'编辑 ' + p.host + ' / ' + p.id"
              @click="preview = { provider: p, action: 'edit' }"
            >
              <EditPen />编辑
            </button>
            <button
              class="danger"
              :aria-label="'删除 ' + p.host + ' / ' + p.id"
              @click="preview = { provider: p, action: 'delete' }"
            >
              <Delete />删除
            </button>
          </td>
        </tr>
      </tbody>
    </table>
    <footer v-if="data.sample && supply" class="llm-foot">
      <span
        >样本 {{ data.sample.returnedCount }} / {{ data.sample.sampleLimit }} ·
        已连接数不代表空闲并发</span
      >
      <span
        v-if="data.sample.sampledCount >= data.sample.sampleLimit"
        class="llm-badge warning"
        >已达采样上限，仅显示部分通道</span
      >
      <span v-if="data.sample.unreadableCount"
        >{{ data.sample.unreadableCount }} 条记录不可读</span
      >
      <span v-if="supply.unassigned"
        >{{ supply.unassigned }} 个通道缺少 Host 或 Provider 声明</span
      >
      <span v-if="connected === 0 && rows.length">本次未观测到已连接的通道</span>
    </footer>
    <ProviderPreview
      v-if="preview"
      :provider="preview.provider"
      :action="preview.action"
      @close="preview = undefined"
    />
  </section>
  <ModelCatalog :catalog="catalog" :config="data?.config" @use="$emit('use', $event)" />
</template>
<style scoped>
.summary,
.host-tabs,
.host-tabs button,
.search,
.provider-name,
.ratio {
  display: flex;
  align-items: center;
  gap: 8px;
}
.summary .llm-muted {
  margin-left: 10px;
  padding-left: 16px;
  border-left: 1px solid var(--rv-border-strong);
}
.summary b {
  color: var(--rv-text);
}
.providers .llm-section {
  border: 0;
  padding: 14px 18px 6px;
  min-height: auto;
}
.providers svg {
  width: 15px;
  height: 15px;
  flex: none;
}
.search {
  color: var(--rv-text-secondary);
  border: 1px solid var(--rv-border-strong);
  border-radius: 7px;
  padding: 0 10px;
  height: 32px;
  width: 254px;
}
.search:focus-within {
  border-color: var(--rv-primary);
}
.search input {
  min-width: 0;
  width: 100%;
  background: none;
  outline: 0;
  border: 0;
  font: inherit;
  font-size: 13px;
  color: var(--rv-text);
}
.host-tabs {
  gap: 20px;
  overflow-x: auto;
  margin: 0 18px;
}
.host-tabs button {
  background: none;
  color: var(--rv-text-secondary);
  font: inherit;
  font-size: 13px;
  white-space: nowrap;
  border: 0;
  border-bottom: 2px solid transparent;
  cursor: pointer;
  padding: 10px 2px;
  outline-offset: -2px;
}
.host-tabs button[aria-pressed="true"] {
  border-color: var(--rv-primary);
  font-weight: 600;
  color: var(--rv-primary);
}
.host-tabs button:hover {
  color: var(--rv-primary);
}
.provider-table th:nth-child(1) {
  width: 18%;
}
.provider-table th:nth-child(2) {
  width: 14%;
}
.provider-table th:nth-child(3) {
  width: 30%;
}
.provider-name svg {
  color: var(--rv-primary);
  width: 18px;
  height: 18px;
}
.host-key {
  color: var(--rv-text-secondary);
}
.models .llm-badge {
  white-space: normal;
  overflow-wrap: anywhere;
  margin: 2px 4px 2px 0;
  user-select: all;
}
.ratio {
  gap: 5px;
  white-space: nowrap;
  color: var(--rv-text-secondary);
}
.ratio strong {
  color: var(--rv-text);
}
.bar {
  margin-left: 5px;
  background: var(--rv-border);
  height: 6px;
  border-radius: 6px;
  width: 54px;
  overflow: hidden;
}
.bar i {
  display: block;
  background: var(--rv-success);
  height: 100%;
}
.bar.partial i {
  background: var(--rv-warning);
}
.stat,
.provider-table th:nth-child(5),
.provider-table th:nth-child(6) {
  text-align: center;
}
.providers .llm-foot {
  padding: 10px 18px;
  font-size: 12px;
}
@media (max-width: 1050px) {
  .bar {
    display: none;
  }
}
@media (max-width: 920px) {
  .provider-table tr {
    grid-template-columns: 1.5fr 1fr 1fr;
  }
  .provider-table .host-key {
    grid-column: 1/3;
    grid-row: 2;
  }
  .provider-table td:first-child {
    grid-column: 1/3;
  }
  .provider-table .models {
    grid-column: 1/-1;
  }
  .provider-table .actions {
    grid-column: 3;
    grid-row: 1/3;
    align-self: start;
  }
  .provider-table td[data-label] {
    display: flex;
    align-items: center;
    gap: 5px;
  }
  .provider-table td[data-label]::before {
    content: attr(data-label);
    color: var(--rv-text-secondary);
    font-size: 12px;
  }
}
@media (max-width: 580px) {
  .search {
    width: 100%;
  }
  .host-tabs {
    gap: 14px;
  }
  .summary .llm-muted {
    margin-left: 2px;
    padding-left: 8px;
  }
}
</style>
