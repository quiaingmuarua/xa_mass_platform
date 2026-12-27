<script setup lang="ts">
import { computed, ref, shallowRef, watch, defineAsyncComponent } from "vue";
import { ArrowDown, ArrowRight, Search } from "@element-plus/icons-vue";
import { resourceLink } from "../pages";
import { useJourney } from "../shared/journey";
import { usageTypeLabel, type Observation } from "../shared/observations";
import type { Inventory } from "./inventory";
import type { Directory } from "../supply/definitions";
import { useWorkspaceApi } from "../shared/api";
import { approvals, type ApprovalsSnapshot } from "../supply/approvals";
import { filterHosts, remoteDirectory } from "./hostDirectory";

const RemoteManagement = defineAsyncComponent(() => import("./RemoteManagement.vue"));
const live = ref(false);
const props = defineProps<{
  onlineBase?: string;
  approvalBase?: string;
  data: Observation;
  inventory: Inventory;
  directory?: Directory;
  managedHost?: string;
  configure: boolean;
}>();
defineEmits<{
  importSummary: [];
  configure: [host?: string, channel?: string];
  expandSample: [];
}>();
const api = useWorkspaceApi();
const bindings = shallowRef<ApprovalsSnapshot>();
const approvalError = ref(false);
watch(
  [() => props.approvalBase, () => props.data.loading],
  async ([base, loading], previous, onCleanup) => {
    if (!base || base !== previous?.[0]) bindings.value = undefined;
    approvalError.value = false;
    if (!base || loading) return;
    const request = new AbortController();
    onCleanup(() => request.abort());
    try {
      const data = await api.supply(base, request.signal, "/approvals");
      if (!request.signal.aborted) bindings.value = approvals.parse(data);
    } catch {
      if (request.signal.aborted) return;
      bindings.value = undefined;
      approvalError.value = true;
    }
  },
  { immediate: true }
);
const filter = useJourney().filters.remote;
const hosts = computed(() =>
  remoteDirectory(
    props.inventory,
    props.directory,
    props.managedHost,
    bindings.value?.approvals
  )
);
const channels = computed(() =>
  [...new Set(hosts.value.flatMap((h) => [...h.channels.keys()]))].sort()
);
const filtered = computed(() => filterHosts(hosts.value, filter));
const reviewCount = computed(
  () =>
    filterHosts(hosts.value, {
      search: filter.search,
      channel: filter.channel,
      usage: filter.usage,
      attention: true
    }).length
);
const limited = computed(
  () => !!(filter.search.trim() || filter.channel || filter.usage || filter.attention)
);
const compact = computed(() => limited.value && filtered.value.length > 1);
const matchCount = computed(() =>
  filtered.value.reduce((n, row) => n + row.matching.length, 0)
);
const size = 20;
const pages = computed(() => Math.max(1, Math.ceil(filtered.value.length / size)));
const current = computed(() => Math.min(filter.page, pages.value));
const pageRows = computed(() =>
  filtered.value.slice((current.value - 1) * size, current.value * size)
);
const panel = ref<HTMLElement>();
watch(
  () => [filter.search, filter.channel, filter.usage, filter.attention],
  () => {
    filter.page = 1;
    filter.collapsedMatches.clear();
  }
);
function reset() {
  filter.search = filter.channel = filter.usage = "";
  filter.attention = false;
}
function expanded(id: string) {
  return limited.value ? !filter.collapsedMatches.has(id) : filter.expanded.has(id);
}
function toggle(id: string) {
  const set = limited.value ? filter.collapsedMatches : filter.expanded;
  if (!set.delete(id)) set.add(id);
}
function turn(page: number) {
  filter.page = page;
  panel.value?.scrollIntoView?.({ block: "start" });
}
</script>
<template>
  <section
    ref="panel"
    class="remote-hosts"
    :class="{ readonly: !configure }"
    aria-label="远程 Host"
  >
    <RemoteManagement v-if="onlineBase" :base="onlineBase" @available="live = $event" />
    <details v-if="live" class="evidence" open>
      <summary>Host 目录与 Worker 样本 · {{ hosts.length }} 台 Host</summary>
      <small>审批和部署声明用于定位资源，实时状态见远程管理回执。</small>
    </details>
    <header class="remote-top">
      <div>
        <strong
          >{{ limited ? "匹配 " : "" }}{{ filtered.length }} 台 Host ·
          {{ matchCount }} 个实例</strong
        >
        <small v-if="configure"
          >实例来自部署声明和本次登记样本。审批记录不计入容量。</small
        >
      </div>
      <div v-if="configure" class="detail-actions">
        <button
          class="llm-button"
          :disabled="data.loading"
          @click="$emit('importSummary')"
        >
          导入校验摘要
        </button>
        <button class="llm-button primary-action" @click="$emit('configure')">
          生成远程配置
        </button>
      </div>
    </header>
    <small v-if="approvalError" role="status"
      >审批目录读取失败，当前仅显示声明和样本。请刷新重试。</small
    >
    <div class="filters">
      <label class="gateway-search"
        ><Search /><input
          v-model="filter.search"
          type="search"
          aria-label="搜索远程资源"
          placeholder="搜索 Host、实例、渠道或模型，空格组合"
          autocomplete="off"
      /></label>
      <select v-model="filter.channel" aria-label="筛选 API 渠道">
        <option value="">全部渠道</option>
        <option v-for="id in channels" :key="id" :value="id">{{ id }}</option>
      </select>
      <select v-model="filter.usage" aria-label="筛选使用类型">
        <option value="">全部使用类型</option>
        <option
          v-for="id in ['subscription', 'pay-as-you-go', 'self-hosted']"
          :key="id"
          :value="id"
        >
          {{ usageTypeLabel(id) }}
        </option>
      </select>
      <button
        class="llm-button"
        :aria-pressed="filter.attention"
        @click="filter.attention = !filter.attention"
      >
        需要关注 · {{ reviewCount }}
      </button>
      <button v-if="limited" class="llm-text" @click="reset">清除筛选</button>
    </div>
    <small
      v-if="data.sample && data.sample.sampledCount >= data.sample.sampleLimit"
      role="status"
    >
      已达采样上限（{{ data.sample.sampleLimit }} 条登记）。未采到的 Host 仍可能在线。
      <button
        v-if="data.sample.sampleLimit < 1000"
        class="llm-text"
        :disabled="data.loading"
        @click="$emit('expandSample')"
      >
        扩大到 1,000 条
      </button>
    </small>
    <small v-if="filter.attention"
      >仅展示存在差异或来源待核对的实例，点击名称查看详情。</small
    >
    <div v-if="pageRows.length" class="llm-panel host-list" :class="{ compact }">
      <div v-if="compact" class="match-columns headings">
        <span>Host · 匹配 / 全部</span><span>实例 / 使用类型</span><span>API 渠道</span
        ><span>供给模型</span><span v-if="configure">共享并发</span>
      </div>
      <div v-else class="host-columns headings">
        <span>Host</span><span>渠道</span><span>实例</span><span>模型</span>
        <span v-if="configure">声明并发</span><span>核对结果</span>
      </div>
      <section
        v-for="{ host, matching, matchChannels } in pageRows"
        :key="host.rowKey"
        class="host"
        :aria-label="host.id"
      >
        <div class="host-line">
          <button
            class="host-columns expand-host"
            :aria-expanded="expanded(host.rowKey)"
            @click="toggle(host.rowKey)"
          >
            <span class="host-key"
              ><ArrowDown /><span
                ><b>{{ host.id }}</b
                ><small v-if="host.owner">供给用户 {{ host.owner }}</small></span
              ></span
            >
            <span v-if="!compact" data-label="渠道">{{
              host.channels.size || "—"
            }}</span>
            <span data-label="实例"
              ><template v-if="matching.length !== host.accounts.length"
                ><b>{{ matching.length }}</b> / </template
              >{{ host.approvalOnly ? "—" : host.accounts.length }}</span
            >
            <span v-if="!compact" data-label="模型">{{ host.modelCount || "—" }}</span>
            <span v-if="!compact && configure" data-label="声明并发">{{
              host.budget ?? "—"
            }}</span>
            <span
              v-if="!compact"
              class="host-state"
              :class="{ attention: host.mismatch }"
              >{{ host.status }}</span
            >
          </button>
          <router-link v-if="host.approvalOnly" :to="resourceLink('remote-approvals')"
            >审批</router-link
          >
          <router-link
            v-else
            :to="resourceLink('hosts', host.id)"
            :aria-label="'查看 Host ' + host.id"
            >详情</router-link
          >
        </div>
        <div v-if="expanded(host.rowKey) && host.approvalOnly" class="host-content">
          <p>本次没有可关联的 Worker 样本，连接状态未知。</p>
          <small>审批渠道 · {{ [...host.channels.keys()].join("、") }}</small>
        </div>
        <div v-else-if="expanded(host.rowKey)" class="host-content">
          <div v-if="!compact" class="host-actions">
            <small
              >{{ host.source }} · {{ matching.length }} 个{{
                limited ? "匹配" : ""
              }}实例</small
            >
            <button
              v-if="configure && !host.uncertain"
              class="llm-text"
              @click="$emit('configure', host.id)"
            >
              生成新增片段
            </button>
          </div>
          <div v-if="matching.length && !compact" class="instance-columns headings">
            <span>实例 / 使用类型</span><span>API 渠道</span><span>供给模型</span
            ><span v-if="configure">共享并发</span>
          </div>
          <div
            v-for="account in matching"
            :key="account.id"
            class="instance-columns instance"
            @click="$router.push(resourceLink('instances', host.id, account.id))"
          >
            <router-link
              class="account-link"
              :to="resourceLink('instances', host.id, account.id)"
              @click.stop
            >
              {{ account.id }}
              <small
                >{{ usageTypeLabel(account.usage) }}
                <span v-if="account.cooling" class="attention">
                  · 冷却样本 {{ account.cooling }}</span
                >
                <span v-if="account.mismatch" class="attention"> · 需核对</span></small
              >
            </router-link>
            <router-link
              v-if="account.channel"
              class="channel"
              :to="resourceLink('channels', host.id, account.channel.id)"
              @click.stop
            >
              {{ account.channel.name }}
              <small v-if="account.channel.name !== account.channel.id">{{
                account.channel.id
              }}</small>
            </router-link>
            <small v-else>内联或渠道未知</small>
            <span class="models"
              ><template v-if="account.models.length"
                ><template v-for="(id, i) in account.models" :key="id"
                  >{{ i ? " · " : "" }}{{ id
                  }}{{
                    data.config && !inventory.models.get(id)?.catalog ? " · 未登记" : ""
                  }}</template
                ></template
              ><template v-else>未取得模型信息</template></span
            >
            <span v-if="configure" data-label="共享并发">{{
              account.budget ?? "—"
            }}</span>
            <ArrowRight />
          </div>
          <div v-if="!matching.length" class="host-actions">
            <small>暂无匹配的实例。</small>
            <router-link
              v-for="c in matchChannels"
              :key="c.id"
              :to="resourceLink('channels', host.id, c.id)"
              >{{ c.name }}</router-link
            >
          </div>
        </div>
      </section>
    </div>
    <div v-else class="llm-panel llm-empty" role="status">
      {{
        data.loading
          ? "正在读取远程资源…"
          : limited
            ? "没有匹配的 Host 或实例"
            : !data.sample
              ? "当前无法取得资源观察。"
              : "当前可见范围内没有远程 Host。"
      }}
    </div>
    <footer class="remote-foot">
      <small
        >数量按当前可读范围统计。<template v-if="configure"
          >并发取自主机声明，每个实例只计一次。</template
        ></small
      >
      <div v-if="pages > 1" class="detail-actions">
        <button class="llm-button" :disabled="current === 1" @click="turn(current - 1)">
          上一页
        </button>
        <span>{{ current }} / {{ pages }}</span>
        <button
          class="llm-button"
          :disabled="current === pages"
          @click="turn(current + 1)"
        >
          下一页
        </button>
      </div>
    </footer>
  </section>
</template>
<style scoped>
.remote-hosts > .evidence:not([open]) ~ * {
  display: none;
}
.evidence summary {
  cursor: pointer;
  font-weight: 600;
  padding: 12px 0;
}

.remote-hosts {
  scroll-margin-top: 80px;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 14px;
  font-size: 13px;
  overflow-wrap: anywhere;
  --host-grid: minmax(155px, 2.6fr) repeat(3, minmax(52px, 0.65fr)) minmax(85px, 0.9fr)
    minmax(108px, 1fr);
  --account-grid: minmax(0, 1.2fr) minmax(0, 1fr) minmax(0, 2fr) clamp(56px, 7vw, 86px)
    16px;
}
.remote-hosts.readonly {
  --host-grid: minmax(154px, 2.6fr) repeat(3, minmax(52px, 0.7fr)) minmax(114px, 1fr);
  --account-grid: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 2fr) 16px;
}
.remote-top,
.filters,
.remote-foot,
.host-actions,
.host-line,
.host-key {
  display: flex;
  align-items: center;
  gap: 10px;
}
.remote-top,
.remote-foot,
.host-actions {
  justify-content: space-between;
  flex-wrap: wrap;
}
.remote-top strong {
  font-size: 17px;
}
.remote-top small,
.host-key small,
.account-link small,
.channel small {
  display: block;
  margin-top: 4px;
}
.remote-top .detail-actions {
  gap: 8px;
}
.remote-top button[disabled] {
  color: var(--rv-text-secondary);
}
.remote-hosts button:disabled {
  cursor: not-allowed;
}
.filters {
  flex-wrap: wrap;
}
.filters .gateway-search {
  flex: 1 1 240px;
}
.filters select {
  padding-inline: 9px;
  max-width: min(200px, 100%);
  height: 36px;
}
.filters button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
.host-columns,
.instance-columns {
  display: grid;
  align-items: center;
  column-gap: 12px;
  text-align: left;
}
.host-columns {
  grid-template-columns: var(--host-grid);
}
.headings {
  font-size: 12px;
  font-weight: 500;
  color: var(--rv-text-secondary);
}
.host-columns.headings {
  background: var(--rv-bg);
  padding: 11px 76px 11px 16px;
}
.host-columns.headings :first-child {
  padding-left: 24px;
}
.host-line {
  border-top: 1px solid var(--rv-border);
  gap: 0;
}
.expand-host {
  font: inherit;
  color: inherit;
  border: 0;
  background: transparent;
  cursor: pointer;
  min-width: 0;
  flex: 1;
  padding: 12px 0 12px 16px;
  min-height: 48px;
}
.host-line > a {
  padding: 12px 16px;
  min-width: 76px;
  text-align: right;
}
.host-key {
  min-width: 0;
  flex-wrap: nowrap;
}
.remote-hosts svg {
  width: 14px;
  height: 14px;
  flex: none;
  color: var(--rv-text-secondary);
}
.expand-host[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
.expand-host[aria-expanded="true"] .host-key,
.expand-host[aria-expanded="true"] svg {
  color: var(--rv-primary);
}
.host-state {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.host-state::before {
  content: "";
  display: inline-block;
  width: 6px;
  height: 6px;
  border-radius: 100%;
  background: currentColor;
  margin: 0 7px 2px 0;
}
.attention {
  color: var(--rv-warning);
}
.host-content {
  background: var(--rv-bg);
  border-top: 1px solid var(--rv-border);
  padding: 0 16px 8px 40px;
}
.host-actions {
  padding: 10px 0;
}
.instance-columns {
  grid-template-columns: var(--account-grid);
  padding-block: 8px;
  min-height: 36px;
}
.instance {
  border-top: 1px solid var(--rv-border);
  cursor: pointer;
  line-height: 1.5;
}
.instance small,
.host-actions small,
.remote-foot small {
  font-size: 12px;
}
.instance .account-link {
  font-weight: 600;
  color: inherit;
}
.instance .models {
  font-size: 12px;
}
.instance:hover,
.host-line:hover {
  background: var(--rv-primary-soft);
}
.host-line :focus-visible {
  outline-offset: -3px;
}
.compact {
  --host-width: clamp(210px, 22vw, 305px);
}
.compact .host {
  border-top: 1px solid var(--rv-border);
}
.compact .host-line {
  border: 0;
}
.compact .expand-host {
  grid-template-columns: minmax(0, 1fr) auto;
}
.compact .host-content {
  padding: 0 12px;
}
.compact .host-key b {
  min-width: 0;
}
.compact .instance:first-child {
  border-top: 0;
}
@media (min-width: 781px) {
  .compact .host-line {
    position: sticky;
    top: 0;
  }
  .compact .host {
    display: grid;
    grid-template-columns: var(--host-width) minmax(0, 1fr);
    align-items: start;
  }
  .compact .host-line > a {
    min-width: 0;
    padding-inline: 10px;
  }
  .compact .host-line {
    min-height: 56px;
  }
  .compact .host-content {
    border-top: 0;
    border-left: 1px solid var(--rv-border);
    background: transparent;
  }
  .compact .instance {
    min-height: 56px;
  }
  .match-columns {
    display: grid;
    grid-template-columns: var(--host-width) var(--account-grid);
    gap: 12px;
    padding: 11px 12px 11px 0;
    background: var(--rv-bg);
  }
  .match-columns span:first-child {
    padding-left: 16px;
  }
}
@media (max-width: 780px) {
  .headings {
    display: none;
  }
  .filters {
    gap: 8px;
  }
  .filters .gateway-search {
    flex-basis: 100%;
  }
  .filters select {
    flex: 1 1 36%;
    min-width: 0;
    max-width: 100%;
  }
  .host-line {
    align-items: flex-start;
  }
  .host-line > a {
    min-width: 0;
    padding: 14px 12px 12px 4px;
  }
  .expand-host {
    display: flex;
    flex-wrap: wrap;
    gap: 8px 12px;
    padding: 14px 0 14px 12px;
  }
  .host-key {
    flex: 1 1 100%;
  }
  .expand-host [data-label],
  .instance [data-label] {
    font-size: 12px;
  }
  [data-label]::before {
    content: attr(data-label) " ";
    color: var(--rv-text-secondary);
  }
  .host-content {
    padding: 0 12px 7px;
  }
  .instance {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) 16px;
    gap: 8px;
  }
  .instance svg {
    grid-row: 1;
    grid-column: 3;
  }
  .instance .models {
    grid-column: 1/-1;
  }
  .instance [data-label] {
    grid-column: 1/-1;
  }
}
</style>
