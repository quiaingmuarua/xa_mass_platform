<script setup lang="ts">
import { useJourney } from "../shared/journey";
import { computed, toRefs, watch } from "vue";
import { Box, ArrowRight, Monitor, Search } from "@element-plus/icons-vue";
import { usageTypeLabel, type Observation } from "../shared/observations";
import { states, type Management } from "../supply/managed";
import type { Directory } from "../supply/definitions";
import { label } from "../supply/onboarding";
import { coordinate } from "./inventory";
import type { Inventory } from "./inventory";
import { resourceLink } from "../pages";

const props = defineProps<{
  data: Observation;
  inventory: Inventory;
  managed?: Management;
  directory?: Directory;
}>();
function online(host: string, id: string) {
  const m = props.managed;
  return m && m.hostKey === host && Object.hasOwn(m.providers, id)
    ? m.providers[id]
    : undefined;
}
function managementLabel(host: string, id: string) {
  const v = online(host, id);
  return v
    ? states[v.state] +
        " · " +
        v.maxParallel +
        " / " +
        v.installedWorkers +
        " / " +
        v.activeExecutions
    : "—";
}
defineEmits<{ add: [channel: string] }>();
const { table, status, host, channel, search, usage, source, folded } = toRefs(
  useJourney().filters.providers
);
function service(host: string, id: string) {
  const key = props.inventory.channels.get(coordinate(host, id))?.declaration
    ?.definitionId;
  return key ? label(props.directory?.apiProviders[key]?.displayName, id) : id;
}
const supply = computed(() =>
  props.data.sample || props.inventory.declarations.size > 0
    ? {
        providers: props.inventory.instances,
        hosts: [...props.inventory.hosts.keys()].sort(),
        unassigned: props.inventory.unassigned
      }
    : undefined
);
const declared = computed(
  () => new Set(props.data.config?.models.map((m) => m.modelId))
);
const channels = computed(() =>
  [
    ...new Set(
      supply.value?.providers.flatMap((p) => (p.apiProvider ? [p.apiProvider] : []))
    )
  ].sort()
);
const sources = computed(() =>
  [...new Set(supply.value?.providers.map((p) => p.source))].sort()
);
const rows = computed(() => {
  const query = search.value.trim().toLowerCase();
  return (
    supply.value?.providers.filter(
      (p) =>
        (!status.value || online(p.host, p.id)?.state === status.value) &&
        (!host.value || host.value === p.host) &&
        (!channel.value || channel.value === p.apiProvider) &&
        (!usage.value || p.usageType === usage.value) &&
        (!source.value || source.value === p.source) &&
        (!query ||
          [p.host, p.id, service(p.host, p.apiProvider ?? ""), ...p.models].some(
            (value) => value.toLowerCase().includes(query)
          ))
    ) ?? []
  );
});
const sections = computed(() => {
  const map = new Map<
    string,
    {
      host: string;
      id: string;
      name: string;
      rows: typeof rows.value;
      disabled: boolean;
      canAdd: boolean;
    }
  >();
  function group(h: string, id: string, disabled = false, unique = "") {
    const key = JSON.stringify([h, id, disabled, unique]);
    let g = map.get(key);
    if (!g) {
      g = {
        host: h,
        id,
        name: id ? service(h, id) : "内联配置或渠道未知",
        disabled,
        rows: [],
        canAdd:
          !disabled &&
          !!props.managed?.available &&
          props.managed.hostKey === h &&
          Object.hasOwn(props.managed.apiProviders, id)
      };
      map.set(key, g);
    }
    return g;
  }
  for (const p of rows.value) {
    const id = online(p.host, p.id)?.apiProvider ?? p.apiProvider ?? "";
    group(
      p.host,
      id,
      online(p.host, p.id)?.state === "disabled",
      id ? "" : p.id
    ).rows.push(p);
  }
  if (!status.value && !source.value && !usage.value && props.managed?.available) {
    const h = props.managed.hostKey;
    const occupied = new Set(
      Object.values(props.managed.providers).map((p) => p.apiProvider)
    );
    for (const id of Object.keys(props.managed.apiProviders)) {
      if (
        !occupied.has(id) &&
        (!host.value || host.value === h) &&
        (!channel.value || channel.value === id) &&
        [h, service(h, id)].some((s) =>
          s.toLowerCase().includes(search.value.trim().toLowerCase())
        )
      )
        group(h, id);
    }
  }
  return [...map.entries()].sort(
    ([, a], [, b]) =>
      Number(a.disabled) - Number(b.disabled) || Number(b.canAdd) - Number(a.canAdd)
  );
});
const total = computed(() => rows.value.reduce((sum, p) => sum + p.channels, 0));
const remote = computed(() => rows.value.filter((p) => p.source === "远程"));
const connected = computed(() =>
  remote.value.length && remote.value.every((p) => p.connected !== undefined)
    ? remote.value.reduce((sum, p) => sum + (p.connected ?? 0), 0)
    : undefined
);
watch(supply, (next) => {
  if (!next || props.data.loading) return;
  if (next && !next.hosts.includes(host.value)) host.value = "";
  if (!channels.value.includes(channel.value)) channel.value = "";
  if (!sources.value.some((s) => s === source.value)) source.value = "";
});
</script>
<template>
  <section class="llm-panel providers" aria-label="Provider 供给">
    <header class="llm-section">
      <div class="summary">
        <div class="gateway-tabs">
          <button :aria-pressed="!table" @click="table = false">按服务</button
          ><button :aria-pressed="table" @click="table = true">表格</button>
        </div>
        <span class="llm-badge">{{ supply ? rows.length : "—" }}</span>
        <span v-if="supply && rows.length" class="llm-muted">
          <b>{{ total }}</b> 个通道样本
          <span v-if="connected !== undefined"> · 远程已连接 {{ connected }}</span>
        </span>
      </div>
      <div class="filters">
        <select v-if="managed" v-model="status" aria-label="筛选状态">
          <option value="">全部状态</option>
          <option v-for="(text, state) in states" :key="state" :value="state">
            {{ text }}
          </option>
        </select>
        <select v-model="channel" aria-label="筛选 API 渠道">
          <option value="">全部渠道</option>
          <option v-for="key in channels" :key="key" :value="key">{{ key }}</option>
        </select>
        <select v-model="usage" aria-label="筛选使用类型">
          <option value="">全部类型</option>
          <option
            v-for="v in ['subscription', 'pay-as-you-go', 'self-hosted']"
            :key="v"
            :value="v"
          >
            {{ usageTypeLabel(v) }}
          </option>
        </select>
        <select v-model="source" aria-label="筛选执行来源">
          <option value="">全部来源</option>
          <option v-for="key in sources" :key="key" :value="key">{{ key }}</option>
        </select>
        <label class="gateway-search"
          ><Search /><input
            v-model="search"
            type="search"
            aria-label="筛选 Provider"
            placeholder="搜索实例、渠道或模型"
            autocomplete="off"
        /></label>
      </div>
    </header>
    <div
      v-if="supply?.hosts.length"
      role="group"
      aria-label="筛选 Host"
      class="host-tabs gateway-tabs"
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
    <div v-if="!table && sections.length" class="services">
      <button
        v-if="sections.some(([, g]) => g.disabled)"
        type="button"
        class="llm-text"
        :aria-expanded="!folded"
        @click="folded = !folded"
      >
        {{ folded ? "展开" : "收起" }}已停用账号 ·
        {{
          sections
            .filter(([, g]) => g.disabled)
            .reduce((n, [, g]) => n + g.rows.length, 0)
        }}
      </button>
      <article
        v-for="[key, g] in sections"
        v-show="!folded || !g.disabled || status === 'disabled'"
        :key="key"
        :class="{ inactive: g.disabled }"
      >
        <header>
          <span class="service-icon" :data-tone="g.name.charCodeAt(0) % 3">{{
            g.name.slice(0, 1).toUpperCase()
          }}</span>
          <div>
            <strong>{{ g.name }}</strong
            ><small
              >{{ g.host }} · {{ g.rows.length }} 份账号
              {{ g.disabled ? " · 已停用" : "" }}</small
            >
          </div>
          <router-link
            v-if="g.id"
            class="llm-text"
            :to="resourceLink('channels', g.host, g.id)"
            >查看渠道</router-link
          >
          <button v-if="g.canAdd" class="llm-button" @click="$emit('add', g.id)">
            ＋ 添加账号
          </button>
        </header>
        <router-link
          v-for="p in g.rows"
          :key="p.key"
          class="account"
          :to="resourceLink('instances', p.host, p.id)"
        >
          <div>
            <strong>{{ p.id }}</strong
            ><small
              >{{ online(p.host, p.id) ? "内置" : p.source }} ·
              {{ usageTypeLabel(p.usageType) }}</small
            >
          </div>
          <div>
            <span>{{
              inventory.declarations.has(p.key)
                ? inventory.declarations.get(p.key)?.maxParallel + " 共享并发"
                : "预算未知"
            }}</span
            ><small
              >{{ p.channels }} 个样本{{
                p.source === "远程" && p.connected !== undefined
                  ? " · 已连接 " + p.connected
                  : p.source === "内置"
                    ? " · 网络不适用"
                    : ""
              }}</small
            >
          </div>
          <div>
            <span>{{ p.models.size }} 个模型</span
            ><small
              >{{ [...p.models].slice(0, 2).join(" · ")
              }}{{ p.models.size > 2 ? " …" : "" }}</small
            >
            <small v-if="p.inconsistent" class="llm-warning">模型声明不一致</small>
            <small v-if="p.conflict" class="llm-warning">通道编号冲突</small>
            <small v-if="p.routeConflict" class="llm-warning"
              >渠道或使用类型不一致</small
            >
          </div>
          <span
            class="llm-badge"
            :class="{
              primary: online(p.host, p.id)?.state === 'enabled',
              warning:
                p.conflict ||
                p.inconsistent ||
                p.routeConflict ||
                online(p.host, p.id)?.state === 'failed'
            }"
            >{{
              p.conflict ||
              p.inconsistent ||
              p.routeConflict ||
              p.workers.some((w) => inventory.differences.has(w.workerId))
                ? "核对差异"
                : online(p.host, p.id)
                  ? states[online(p.host, p.id)!.state]
                  : p.channels
                    ? "已观测"
                    : "仅有声明"
            }}</span
          ><ArrowRight />
        </router-link>
      </article>
    </div>
    <div v-else-if="!rows.length" class="llm-empty">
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
          <th>Provider 实例 / Host</th>
          <th>API 渠道</th>
          <th>支持模型</th>
          <th v-if="managed">状态 · 预算 / 路由 / 在途</th>
          <th>采样通道</th>
          <th>已连接</th>
          <th>恢复中</th>
          <th>已暂停</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr
          v-for="p in rows"
          :key="p.key"
          class="clickable"
          @click="$router.push(resourceLink('instances', p.host, p.id))"
        >
          <td>
            <strong class="provider-name"><Box />{{ p.id }}</strong>
            <span
              class="llm-badge delivery"
              :class="{
                primary: p.source === '内置',
                warning: p.source === '来源冲突'
              }"
              >{{ p.source }}</span
            >
            <span class="host-key">{{ p.host }}</span>
            <small v-if="!p.channels">仅有声明 · 未观测</small>
            <small v-if="managed && !online(p.host, p.id)">外部管理或历史身份</small>
            <small
              v-else-if="p.workers.some((w) => inventory.differences.has(w.workerId))"
              class="llm-badge warning"
              >与声明不同</small
            >
            <small v-if="p.conflict" class="llm-badge warning">通道编号冲突</small>
          </td>
          <td class="route">
            <small v-if="p.routeConflict" class="llm-badge warning"
              >渠道或使用类型不一致</small
            >
            <template v-else>
              <span class="channel-name">{{ p.apiProvider ?? "—" }}</span>
              <span class="usage-type">{{ usageTypeLabel(p.usageType) }}</span>
            </template>
          </td>
          <td class="models">
            <span
              v-for="model in p.models"
              :key="model"
              class="llm-badge"
              :class="{ primary: declared.has(model) }"
              >{{ model
              }}<template v-if="data.config && !declared.has(model)">
                · 未上架</template
              ></span
            >
            <small v-if="!p.models.size" class="llm-badge warning">模型声明无效</small>
            <small v-if="p.inconsistent" class="llm-badge warning"
              >模型声明不一致</small
            >
          </td>
          <td v-if="managed" data-label="状态 · 预算 / 路由 / 在途">
            {{ managementLabel(p.host, p.id) }}
          </td>
          <td class="stat" data-label="登记">{{ p.channels }}</td>
          <td class="capacity" data-label="连接">
            <div class="ratio">
              <span v-if="p.source === '内置'">不适用</span>
              <strong v-else>{{ p.connected ?? "未知" }}</strong>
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
            <router-link
              :to="resourceLink('instances', p.host, p.id)"
              :aria-label="'查看 ' + p.host + ' / ' + p.id"
              @click.stop
              >详情 <ArrowRight
            /></router-link>
          </td>
        </tr>
      </tbody>
    </table>
    <footer v-if="data.sample && supply" class="llm-foot">
      <span
        >样本 {{ data.sample.returnedCount }} / {{ data.sample.sampleLimit }} ·
        登记数含历史身份，实际容量取决于当前部署和调度状态</span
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
      <span v-if="connected === 0 && rows.length">本次未观测到已连接的远程通道</span>
    </footer>
  </section>
</template>
<style scoped>
.summary,
.host-tabs,
.host-tabs button,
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
.filters {
  min-width: 0;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.filters select {
  color: var(--rv-text);
  background: var(--rv-surface);
  font: inherit;
  font-size: 13px;
  border: 1px solid var(--rv-border-strong);
  border-radius: 7px;
  height: 34px;
  padding-inline: 9px;
  max-width: min(155px, 42vw);
  text-overflow: ellipsis;
}
.filters .gateway-search {
  min-width: 0;
  flex: 1 1 185px;
}
.providers .llm-section {
  flex-wrap: wrap;
  gap: 10px;
  border: 0;
  padding: 14px 18px 6px;
  min-height: auto;
}
.providers svg {
  width: 15px;
  height: 15px;
  flex: none;
}
.providers .host-tabs {
  padding-inline: 18px;
  gap: 22px;
}
.provider-table th:nth-child(1) {
  width: 22%;
}
.provider-table th:nth-child(2) {
  width: 14%;
}
.provider-table th:nth-child(3) {
  width: 20%;
}
.delivery {
  margin-top: 5px;
}
.provider-name svg {
  color: var(--rv-primary);
  width: 18px;
  height: 18px;
}
.usage-type {
  display: block;
  margin-top: 5px;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.host-key {
  margin-left: 6px;
  font-size: 12px;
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
.provider-table th:nth-child(4),
.provider-table th:nth-child(6),
.provider-table th:nth-child(7) {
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
    grid-template-columns: 0.9fr 1.4fr 1fr 1fr;
  }
  .provider-table .route {
    grid-column: 1/-1;
    grid-row: 2;
    display: flex;
    gap: 8px;
    align-items: baseline;
  }
  .provider-table .route::before {
    content: "API 渠道";
    color: var(--rv-text-secondary);
    font-size: 12px;
    flex: none;
  }
  .provider-table .usage-type {
    flex: none;
    margin: 0;
  }
  .provider-table td:first-child {
    grid-column: 1/3;
  }
  .provider-table .models {
    grid-column: 1/-1;
  }
  .provider-table .actions {
    grid-column: 3/-1;
    grid-row: 1;
    align-self: start;
  }
  .provider-table td[data-label] {
    display: flex;
    align-items: center;
    gap: 4px;
    white-space: nowrap;
  }
  .provider-table td[data-label]::before {
    content: attr(data-label);
    color: var(--rv-text-secondary);
    font-size: 12px;
  }
}
@media (max-width: 580px) {
  .filters {
    width: 100%;
  }
  .filters select {
    flex: 1;
    max-width: calc(50% - 4px);
  }
  .filters .gateway-search {
    flex-basis: 100%;
  }
  .host-tabs {
    gap: 14px;
  }
  .summary {
    flex-wrap: wrap;
  }
  .summary .llm-muted {
    flex-basis: 100%;
    margin: 0;
    padding: 0;
    border: 0;
  }
}
</style>
<style scoped>
.services {
  display: grid;
  gap: 16px;
  margin-top: 14px;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.services article {
  border: 1px solid var(--rv-border);
  border-radius: 14px;
  overflow: hidden;
}
.services header,
.account {
  padding: 14px 18px;
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  background: var(--rv-bg);
}
.services header > div {
  flex: 1;
  min-width: 120px;
}
.services strong {
  font-weight: 600;
}
.services small {
  display: block;
  color: var(--rv-text-secondary);
  font-size: 12px;
  line-height: 1.55;
  margin-top: 4px;
}
.services .account {
  display: grid;
  grid-template-columns: 1.2fr 1fr 1.6fr auto 16px;
  background: var(--rv-surface);
  color: inherit;
  border-top: 1px solid var(--rv-border);
  text-decoration: none;
}
.services .account:hover {
  background: var(--rv-primary-soft);
}
.account svg {
  width: 14px;
}
.inactive header {
  color: var(--rv-text-secondary);
}
@media (max-width: 840px) {
  .services .account {
    grid-template-columns: 1fr 1fr;
    padding: 14px;
  }
  .account svg {
    display: none;
  }
  .account .llm-badge {
    justify-self: start;
  }
  .services header {
    padding: 12px;
  }
}
</style>
