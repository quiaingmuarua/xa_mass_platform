<script setup lang="ts">
import { computed, ref, toRefs } from "vue";
import {
  ArrowDown,
  ArrowRight,
  Plus,
  Search,
  Filter,
  Monitor
} from "@element-plus/icons-vue";
import { useJourney } from "../shared/journey";
import {
  coolingSamples,
  usageTypeLabel,
  type Observation,
  type ProviderView
} from "../shared/observations";
import {
  states,
  canRemoveAccount,
  SupplyFailure,
  type Management,
  type EditSupply
} from "../supply/managed";
import type { Directory } from "../supply/definitions";
import {
  channelName,
  coordinate,
  hostDeployment,
  needsReview,
  type Inventory
} from "./inventory";
import { shortIdentity } from "../supply/onboarding";
import { resourceLink } from "../pages";

const props = defineProps<{
  data: Observation;
  inventory: Inventory;
  managed?: Management;
  directory?: Directory;
  configure: boolean;
  canConnect: boolean;
}>();
defineEmits<{
  add: [channel: string];
  configure: [host: string, channel: string];
  manage: [EditSupply];
}>();
const { status, channel, search, usage, folded } = toRefs(
  useJourney().filters.providers
);
const activeFilters = computed(
  () => [status.value, channel.value, usage.value].filter(Boolean).length
);
const filtering = ref(!!activeFilters.value);
function reset() {
  for (const filter of [search, channel, status, usage]) filter.value = "";
}
const available = computed(() => !!props.data.sample || !!props.inventory.byHost.size);
function builtIn(host: string) {
  return hostDeployment(props.inventory, host, props.managed?.hostKey) === "built-in";
}
const channels = computed(() =>
  [
    ...new Set(
      [...props.inventory.channels.values()]
        .filter((c) => builtIn(c.host))
        .map((c) => c.id)
    )
  ].sort()
);
const servicesByChannel = computed(
  () =>
    new Map(
      [...props.inventory.channels.values()]
        .filter((c) => builtIn(c.host))
        .map((c) => {
          const name = channelName(props.inventory, c.host, c.id, props.directory);
          return [
            c.id,
            name === c.id ? shortIdentity(c.id) : name + " · " + shortIdentity(c.id)
          ];
        })
    )
);
const query = computed(() => search.value.trim().toLowerCase());
function matches(...values: string[]) {
  return !query.value || values.some((v) => v.toLowerCase().includes(query.value));
}
function account(p: ProviderView) {
  const m = props.managed;
  const live =
    m?.available && m.hostKey === p.host && Object.hasOwn(m.providers, p.id)
      ? m.providers[p.id]
      : undefined;
  const budget = props.inventory.declarations.get(p.key)?.maxParallel;
  const warning = needsReview(props.inventory, p);
  // Keep large model sets scannable and retain the search hit in the preview.
  const models = [...p.models];
  const visible = models.slice(0, 3);
  if (query.value && models.length > 3 && !matches(...visible)) {
    const hit = models.find((id) => matches(id));
    if (hit) visible[2] = hit;
  }
  return { p, live, budget, warning, visible };
}
// Group only by Host-local identity. A declaration may have no sampled Worker yet.
const services = computed(() => {
  const inv = props.inventory;
  const retired = new Set(props.managed?.retiredIds);
  const inUse = new Set(
    Object.values(props.managed?.providers ?? {}).map((p) => p.apiProvider)
  );
  const result = new Map<string, ReturnType<typeof service>>();
  const occupied = new Set<string>();
  const populated = new Set<string>();
  function service(h: string, id: string) {
    const key = coordinate(h, id);
    const declaration = inv.channels.get(key)?.declaration;
    const name = channelName(inv, h, id, props.directory);
    const local = props.managed?.hostKey === h;
    const endpoint = local ? props.managed?.apiProviders[id]?.endpoint : undefined;
    const definition =
      declaration?.definitionId &&
      props.directory?.apiProviders[declaration.definitionId];
    const canAdd = !!(
      local &&
      props.managed?.available &&
      id &&
      Object.hasOwn(props.managed.apiProviders, id)
    );
    return {
      key,
      h,
      id,
      name: name || id,
      local,
      domain: endpoint?.split("/")[2] ?? "",
      outdated:
        definition && definition.definitionRevision !== declaration?.definitionRevision,
      canAdd: canAdd && !declaration?.protocols,
      canRemove: canAdd && !inUse.has(id),
      declaration,
      rows: [] as ReturnType<typeof account>[],
      stopped: [] as ReturnType<typeof account>[]
    };
  }
  function include(h: string, id: string, row?: ReturnType<typeof account>) {
    if (channel.value && channel.value !== id) return;
    const key = coordinate(h, id);
    const group = result.get(key) ?? service(h, id);
    if (row) {
      const { p, live } = row;
      if (
        (status.value && live?.state !== status.value) ||
        (usage.value && p.usageType !== usage.value) ||
        (query.value &&
          !matches(h, id, group.name, group.domain, p.id, ...p.models) &&
          ![...p.models].some((m) => matches(group.declaration?.modelMapping[m] ?? "")))
      )
        return;
      if (live?.state === "disabled" && !live.verifying && !row.warning)
        group.stopped.push(row);
      else group.rows.push(row);
    } else if (
      status.value ||
      usage.value ||
      !matches(
        h,
        id,
        group.name,
        group.domain,
        ...Object.keys(group.declaration?.modelMapping ?? {}),
        ...Object.values(group.declaration?.modelMapping ?? {})
      )
    )
      return;
    result.set(key, group);
  }
  for (const p of inv.instances) {
    if (!builtIn(p.host)) continue;
    // Retained Worker samples are still observable, but cannot recreate a deleted account.
    if (p.host === props.managed?.hostKey && retired.has(p.id)) continue;
    const row = account(p);
    const id = row.live?.apiProvider ?? p.apiProvider ?? "";
    occupied.add(coordinate(p.host, id));
    populated.add(p.host);
    include(p.host, id, row);
  }
  for (const [key, c] of inv.channels) {
    if (!builtIn(c.host)) continue;
    if (
      props.managed?.available &&
      c.host === props.managed.hostKey &&
      !Object.hasOwn(props.managed.apiProviders, c.id) &&
      !occupied.has(key)
    )
      continue;
    populated.add(c.host);
    if (!occupied.has(key)) include(c.host, c.id);
  }
  for (const h of inv.hosts.keys())
    if (builtIn(h) && !populated.has(h) && h !== props.managed?.hostKey) include(h, "");
  return [...result.values()]
    .sort((a, b) => a.h.localeCompare(b.h))
    .map((g) => ({
      ...g,
      total: g.rows.length + g.stopped.length,
      accounts:
        folded.value.has("disabled:" + g.key) && !query.value && !activeFilters.value
          ? g.rows
          : g.rows.concat(g.stopped)
    }));
});
const count = computed(() => services.value.reduce((n, g) => n + g.total, 0));
function toggle(key: string) {
  if (!folded.value.delete(key)) folded.value.add(key);
}
</script>

<template>
  <section class="providers" aria-label="Provider 供给">
    <div class="controls">
      <label class="gateway-search"
        ><Search /><input
          v-model="search"
          type="search"
          placeholder="搜索渠道、域名、Host、账号或上游模型"
          aria-label="筛选 Provider"
          autocomplete="off"
      /></label>
      <button
        class="llm-button"
        :aria-expanded="filtering"
        @click="filtering = !filtering"
      >
        <Filter />筛选 {{ activeFilters || "" }}
      </button>
      <button v-if="search || activeFilters" class="llm-text" @click="reset">
        重置
      </button>
    </div>
    <div v-if="filtering" class="controls filters">
      <select v-if="managed" v-model="status" aria-label="筛选状态">
        <option value="">全部状态</option>
        <option v-for="(text, state) in states" :key="state" :value="state">
          {{ text }}
        </option>
      </select>
      <select v-model="channel" aria-label="筛选 API 渠道">
        <option value="">全部渠道</option>
        <option v-for="key in channels" :key="key" :value="key">
          {{ servicesByChannel.get(key) || shortIdentity(key) }}
        </option>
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
    </div>
    <section class="host-section" aria-label="内置供给">
      <div class="host-heading">
        <h3>内置 Host</h3>
        <slot name="builtin" />
      </div>
      <div v-if="services.length" class="llm-panel services">
        <div class="columns">
          <strong>{{ count }} 个账号</strong>
          <span>供给模型</span><span>共享并发</span><span>账号状态</span><span></span>
        </div>
        <section v-for="g in services" :key="g.key" :aria-label="g.h + ' / ' + g.id">
          <header>
            <button
              class="fold"
              :aria-expanded="!folded.has(g.key)"
              @click="toggle(g.key)"
            >
              <ArrowDown /><b>{{
                shortIdentity(g.name) ||
                (g.total ? "内联配置或渠道未知" : "尚未配置渠道")
              }}</b>
              <small v-if="g.name !== g.id" :title="g.id">{{
                shortIdentity(g.id)
              }}</small>
            </button>
            <router-link
              v-if="!g.local"
              class="host-key"
              :title="'查看 Host ' + g.h"
              :to="resourceLink('hosts', g.h)"
              ><Monitor />{{ g.h }}</router-link
            >
            <small v-if="g.outdated" class="difference"
              >已采用 v{{ g.declaration?.definitionRevision }} · 有新版</small
            >
            <small class="service-count">{{ g.total }} 个账号</small>
            <router-link v-if="g.id" :to="resourceLink('channels', g.h, g.id)">{{
              g.outdated ? "查看差异" : "渠道详情"
            }}</router-link>
            <button
              v-if="g.canRemove"
              type="button"
              class="llm-text remove"
              :aria-label="'删除空渠道 ' + g.id"
              @click="$emit('manage', { action: 'remove-channel', id: g.id })"
            >
              删除空渠道
            </button>
            <button
              v-if="g.canAdd"
              :disabled="!canConnect"
              class="llm-text add"
              :aria-label="'为 ' + g.h + ' / ' + g.id + ' 添加账号'"
              @click="$emit('add', g.id)"
            >
              <Plus />添加账号
            </button>
            <button
              v-else-if="
                configure && g.declaration && !g.declaration.protocols && !g.local
              "
              class="llm-text add"
              @click="$emit('configure', g.h, g.id)"
            >
              生成新增片段
            </button>
          </header>
          <template v-if="!folded.has(g.key)">
            <button
              v-if="g.stopped.length && !query && !activeFilters"
              type="button"
              class="llm-text stopped"
              :aria-expanded="!folded.has('disabled:' + g.key)"
              @click="toggle('disabled:' + g.key)"
            >
              {{ folded.has("disabled:" + g.key) ? "显示" : "收起" }}已停用账号（{{
                g.stopped.length
              }}）
            </button>
            <div v-if="!g.total" class="empty-service">
              暂无账号。{{
                g.declaration
                  ? "已配置映射，尚无实例提供这些模型。"
                  : "可从 Host 详情查看部署方式。"
              }}
            </div>
            <div
              v-for="{ p, live, budget, warning, visible } in g.accounts"
              :key="p.key"
              class="account"
            >
              <router-link
                class="account-link"
                :to="resourceLink('instances', p.host, p.id)"
              >
                <span class="route"
                  ><strong :title="p.id">{{
                    shortIdentity(p.id) === p.id
                      ? p.id
                      : "账号 · " + shortIdentity(p.id)
                  }}</strong>
                  <small> {{ usageTypeLabel(p.usageType) }}</small>
                  <small v-if="coolingSamples(p)" class="difference"
                    >冷却样本 {{ coolingSamples(p) }}/{{ p.channels }}</small
                  >
                  <small v-if="p.conflict" class="difference">通道编号冲突</small>
                  <small v-if="p.routeConflict" class="difference"
                    >渠道或使用类型不一致</small
                  >
                </span>
                <span class="models">
                  <span v-for="model in visible" :key="model"
                    >{{ model
                    }}<template
                      v-if="data.config && !inventory.models.get(model)?.catalog"
                    >
                      · 未登记</template
                    ></span
                  >
                  <small v-if="p.models.size > visible.length"
                    >另 {{ p.models.size - visible.length }} 个模型</small
                  >
                  <small v-if="!p.models.size" class="difference">模型声明无效</small>
                  <small v-if="p.inconsistent" class="difference">模型声明不一致</small>
                </span>
                <span
                  >{{ budget === undefined ? "未知" : budget + " 并发"
                  }}<small v-if="live?.activeExecutions"
                    >{{ live.activeExecutions }} 个请求执行中</small
                  ></span
                >
                <span
                  class="llm-badge"
                  :class="{
                    primary: live?.state === 'enabled' && !warning,
                    warning: warning || live?.state === 'failed'
                  }"
                >
                  {{
                    live?.restriction
                      ? "访问受限"
                      : warning
                        ? "核对差异"
                        : live?.verifying
                          ? "验证中"
                          : live
                            ? states[live.state]
                            : p.channels
                              ? "已观测"
                              : "仅有声明"
                  }}
                </span>
                <small v-if="live?.restriction" class="llm-warning">{{
                  new SupplyFailure(live.restriction).message
                }}</small>
              </router-link>
              <div class="account-actions">
                <button
                  v-if="
                    live &&
                    !live.restriction &&
                    !live.verifying &&
                    ['enabled', 'disabled'].includes(live.state)
                  "
                  class="llm-text"
                  :aria-label="
                    (live?.video
                      ? '接单与并发 '
                      : managed?.requireQualifiedChannels
                        ? '调整并发 '
                        : '编辑账号 ') + p.id
                  "
                  @click="$emit('manage', { action: 'configure', id: p.id })"
                >
                  {{
                    live?.video
                      ? "接单与并发"
                      : managed?.requireQualifiedChannels
                        ? "调整并发"
                        : "编辑"
                  }}
                </button>
                <router-link
                  v-else
                  :to="resourceLink('instances', p.host, p.id)"
                  :aria-label="'查看 ' + p.host + ' / ' + p.id"
                  ><ArrowRight
                /></router-link>
                <button
                  v-if="
                    managed?.requireQualifiedChannels && live && canRemoveAccount(live)
                  "
                  type="button"
                  class="llm-text remove"
                  :aria-label="'删除账号 ' + p.id"
                  @click="$emit('manage', { action: 'retire', id: p.id })"
                >
                  删除账号
                </button>
              </div>
            </div>
          </template>
        </section>
      </div>
    </section>
    <p
      v-if="
        !services.length &&
        (!managed || search || activeFilters || Object.keys(managed.providers).length)
      "
      class="llm-panel llm-empty"
    >
      {{
        data.loading
          ? "正在读取内置供给…"
          : search || activeFilters
            ? "没有匹配的服务或账号"
            : !available
              ? "当前无法读取内置供给"
              : "未观测到内置供给。"
      }}
      <router-link
        v-if="!data.loading && !activeFilters && !search"
        :to="resourceLink('hosts')"
        >查看远程 Host</router-link
      >
    </p>
  </section>
</template>
<style scoped>
.host-section {
  min-width: 0;
  display: grid;
  gap: 9px;
}
.host-heading {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
}
.host-heading h3 {
  font-size: 16px;
  margin: 0;
}
.providers {
  display: grid;
  gap: 12px;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.controls,
.services header,
.fold,
.add {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.controls .gateway-search {
  flex: 1 1 250px;
}
.controls select {
  max-width: min(100%, 220px);
  height: 36px;
  text-overflow: ellipsis;
}
.controls .llm-button {
  height: 36px;
}
.controls .llm-button[aria-expanded="true"] {
  color: var(--rv-primary);
  border-color: currentColor;
}
.providers svg {
  height: 15px;
  width: 15px;
  vertical-align: middle;
}
.services {
  --grid: minmax(0, 1.3fr) minmax(0, 2.3fr) minmax(96px, 0.85fr) 92px;
  --gutter: 16px;
}
.columns,
.account,
.account-link {
  display: grid;
  align-items: center;
  gap: 12px;
}
.columns,
.account {
  padding: 0 var(--gutter);
  border-top: 1px solid var(--rv-border);
}
.columns {
  border-top: none;
  grid-template-columns: var(--grid) 4.5em;
  min-height: 36px;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.columns strong {
  font-size: 13px;
  color: var(--rv-text);
}
.stopped {
  margin: 8px var(--gutter);
  font-size: 12px;
}
.services header {
  background: var(--rv-bg);
  padding: 7px var(--gutter);
  gap: 8px 16px;
  min-height: 43px;
  border-top: 1px solid var(--rv-border);
}
.fold {
  min-width: 0;
  cursor: pointer;
  font: inherit;
  text-align: left;
  border: none;
  padding: 3px 0;
  background: none;
  color: inherit;
  gap: 6px;
}
.fold b {
  font-size: 14px;
}
.fold svg {
  flex: none;
}
.fold[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
.providers .add {
  gap: 4px;
}
.services .host-key {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--rv-text);
  padding: 2px 7px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 5px;
}
.services .host-key svg {
  flex: none;
  color: var(--rv-text-secondary);
  width: 13px;
}
.service-count {
  margin-right: auto;
}
.account {
  grid-template-columns: minmax(0, 1fr) 4.5em;
}
.account-actions {
  display: grid;
  justify-items: end;
  gap: 6px;
  padding: 8px 0;
}
.services .remove {
  color: var(--el-color-danger);
  white-space: nowrap;
}
.services .account-link {
  grid-template-columns: var(--grid);
  min-height: 50px;
  line-height: 1.45;
  padding-block: 6px;
  color: inherit;
  font-weight: 400;
  text-decoration: none;
}
.services .account:hover {
  background: var(--rv-primary-soft);
}
.services .account-link:focus-visible {
  outline-offset: -1px;
}
.account strong {
  font-weight: 600;
}
.account small,
.models > span {
  display: block;
  font-size: 12px;
}
.account .difference {
  color: var(--rv-warning);
}
.models > span {
  font-family: ui-monospace, monospace;
}
.account .llm-badge {
  justify-self: start;
}
.empty-service {
  padding: 14px var(--gutter);
  color: var(--rv-text-secondary);
}
@media (max-width: 1080px) {
  .services {
    --gutter: 12px;
  }
  .columns,
  .account,
  .account-link {
    gap: 6px;
  }
}
@media (max-width: 780px) {
  .columns {
    display: none;
  }
  .services .account-link {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 6px 12px;
    padding-block: 10px;
  }
  .route {
    grid-column: 1;
  }
  .models {
    grid-column: 1/-1;
  }
  .account .llm-badge {
    grid-column: 2;
    grid-row: 1;
    justify-self: end;
  }
  .service-count {
    margin-right: 0;
  }
  .controls .gateway-search {
    flex-basis: 100%;
  }
  .controls select {
    max-width: 55%;
    flex: 1 1 130px;
  }
  .filters select {
    max-width: 100%;
  }
  .services header {
    gap: 7px 12px;
  }
}
</style>
