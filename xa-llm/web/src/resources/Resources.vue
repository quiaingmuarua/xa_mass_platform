<script setup lang="ts">
import { computed, ref, inject, watch, defineAsyncComponent, shallowRef } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  Box,
  Collection,
  Connection,
  Monitor,
  ArrowRight,
  Plus,
  Search
} from "@element-plus/icons-vue";
import DesktopPanel from "../supply/DesktopPanel.vue";
import DefinitionPanel from "../supply/DefinitionPanel.vue";
import ReferenceEditor from "../supply/ReferenceEditor.vue";
import { supplyRequest, SupplyFailure } from "../supply/managed";
import { directorySchema, type Directory, type Reference } from "../supply/definitions";
import { isDefinitionTab, resourceTab, resourceLink, type Tab } from "../pages";
import { demoKey } from "../preview/key";
import { inventory, sourceLabel, coordinate } from "./inventory";
import type { Observation } from "../shared/observations";
import Instances from "./ModelResources.vue";
import ResourceDetail from "./ResourceDetail.vue";
import type { Edit } from "../preview/edit";
import "./resources.css";
const ConnectProvider = defineAsyncComponent(
  () => import("../supply/ConnectProvider.vue")
);
import type { Start } from "../supply/onboarding";
import type { KeySeed } from "../consumption/keys";
import SupplyEditor from "../supply/SupplyEditor.vue";
import { online, declared, type Management, type EditSupply } from "../supply/managed";
import { supplyKey, readSummary, capacity, origin } from "../supply/summary";
import Configure from "../supply/Configure.vue";
import { onBeforeUnmount } from "vue";
const Editor =
  import.meta.env.DEV && import.meta.env.MODE === "llm-preview"
    ? defineAsyncComponent(() => import("../preview/Editor.vue"))
    : undefined;
import { useJourney } from "../shared/journey";
const { providers: filters } = useJourney().filters;
const props = defineProps<{
  data: Observation;
  manager: boolean;
  base: string;
  personal: boolean;
}>();
const demo = inject(demoKey, null);
const route = useRoute(),
  router = useRouter();
const edit = shallowRef<Edit>();
const tab = computed(() => resourceTab(route.query.tab));
const snapshots = inject(supplyKey, null);
const emit = defineEmits<{ refresh: []; changed: []; issue: [KeySeed]; empty: [] }>();
const directoryData = shallowRef<Directory>();
const directory = computed(() =>
  snapshots ? (demo?.data.value.directory ?? directoryData.value) : undefined
);
const definitionFailure = ref("");
const readingDefinitions = ref(false);
const reference = ref<Reference>();
const legacy = computed(() =>
  Object.fromEntries(
    (props.data.config?.models ?? [])
      .filter((m) => m.configuredModelProvider)
      .map((m) => [m.modelId, m.configuredModelProvider!])
  )
);
let reading: AbortController | undefined;
watch(
  () => props.data.config,
  async (config) => {
    if (!snapshots || demo) return;
    if (!config && reading) return;
    reading?.abort();
    const current = (reading = new AbortController());
    readingDefinitions.value = true;
    definitionFailure.value = "";
    try {
      const raw = await supplyRequest(props.base, current.signal, "/definitions");
      if (!current.signal.aborted)
        directoryData.value =
          raw === undefined ? undefined : directorySchema.parse(raw);
    } catch (e) {
      if (!current.signal.aborted) {
        directoryData.value = undefined;
        definitionFailure.value =
          e instanceof SupplyFailure ? e.message : "无法读取全局定义，请刷新重试。";
      }
    } finally {
      if (reading === current) readingDefinitions.value = false;
    }
  },
  { immediate: true }
);
onBeforeUnmount(() => reading?.abort());
function changed(value: Directory) {
  reading?.abort();
  readingDefinitions.value = false;
  directoryData.value = value;
  if (!connecting.value) emit("changed");
}
const connecting = shallowRef<{
  start: Start;
  catalog: NonNullable<Observation["config"]>["models"];
}>();
function connect(seed: Start = {}) {
  if (!props.data.config) return;
  if (directory.value)
    connecting.value = { start: seed, catalog: props.data.config.models };
  else if (!props.personal)
    manage.value = {
      action:
        seed.channel || Object.keys(managed.value?.apiProviders ?? {}).length
          ? "create"
          : "channel",
      channel: seed.channel
    };
}
function finish() {
  connecting.value = undefined;
  manage.value = undefined;
  emit("refresh");
  emit("changed");
}
function updateHost(next: Management) {
  request?.abort();
  actual.value = next;
}
const manage = shallowRef<EditSupply>();
const actual = shallowRef<Management>();
const readFailure = ref(false);
const readingManaged = ref(false);
const managed = computed(() => (snapshots && demo ? demo.managed() : actual.value));
let request: AbortController | undefined;
watch(
  () => props.data.config,
  async (config) => {
    if (!snapshots || demo || !config) return;
    request?.abort();
    const current = (request = new AbortController());
    readingManaged.value = true;
    readFailure.value = false;
    try {
      const result = await online(props.base, current.signal)();
      if (!current.signal.aborted)
        actual.value = result && "providers" in result ? result : undefined;
    } catch {
      if (!current.signal.aborted) {
        readFailure.value = true;
        actual.value = undefined;
      }
    } finally {
      if (current === request) readingManaged.value = false;
    }
  },
  { immediate: true }
);
onBeforeUnmount(() => request?.abort());
const otherHosts = computed(() =>
  (snapshots?.value ?? []).filter((s) => s.hostKey !== managed.value?.hostKey)
);
const inv = computed(() => {
  const active = managed.value;
  const all = snapshots?.value ?? [];
  return inventory(
    props.data,
    active?.available
      ? [...otherHosts.value, { ...declared(active), demo: !!demo }]
      : all,
    Object.keys(directory.value?.actualModels ?? {})
  );
});
function saved(v: Management, id: string, kind: string) {
  reference.value = undefined;
  request?.abort();
  actual.value = v;
  manage.value = undefined;
  void router.push(
    resourceLink(kind === "channels" ? "channels" : "instances", v.hostKey, id)
  );
  emit("refresh");
}
const totals = computed(() => {
  const ps = Object.values(managed.value?.providers ?? {});
  return {
    instances: ps.length,
    enabled: ps.reduce((n, p) => n + (p.enabled ? p.maxParallel : 0), 0),
    routes: ps.reduce((n, p) => n + p.installedWorkers, 0),
    active: ps.reduce((n, p) => n + p.activeExecutions, 0),
    disabled: ps.filter((p) => !p.enabled).length,
    failed: ps.filter((p) => p.state === "failed" || p.state === "draining").length
  };
});
const existing = computed(() =>
  [...inv.value.hosts.values()].map((h) => ({
    ...h,
    declaration: inv.value.byHost.get(h.id)
  }))
);
const configuring = computed(
  () => !!snapshots && route.query.action === "configure" && tab.value === "hosts"
);
const context = shallowRef<{ host?: string; channel?: string; definition?: string }>(
  {}
);
function start(host?: string, channel?: string, definition?: string) {
  context.value = { host, channel, definition };
  void router.push({
    path: "/llm/providers",
    query: { tab: "hosts", action: "configure" }
  });
}
const file = ref<HTMLInputElement>();
let active = true;
onBeforeUnmount(() => {
  active = false;
});
async function accept() {
  const input = file.value;
  const selected = input?.files?.[0];
  if (!snapshots || !selected) return;
  if (input) input.value = "";
  try {
    const next = await readSummary(selected);
    if (!active) return;
    const prior = inv.value.byHost.get(next.hostKey);
    if (next.hostKey === managed.value?.hostKey)
      throw new Error("与受管 Host 重名，请核对身份。");
    if (
      (prior && !prior.importedAt) ||
      inv.value.hosts.get(next.hostKey)?.sources.has("内置")
    )
      throw new Error("与内置或演示 Host 重名，请核对身份。");
    if (
      !window.confirm(
        [
          prior ? "替换现有对照？" : "导入离线校验摘要？",
          next.hostKey + " · " + next.capturedAt,
          Object.keys(next.apiProviders).length +
            " 个渠道 · " +
            Object.keys(next.providers).length +
            " 个实例 · 声明并发 " +
            capacity(next),
          "仅在本页核对，无法证明当前在线。"
        ].join("\n")
      )
    )
      return;
    snapshots.value = [...snapshots.value.filter((s) => s !== prior), next];
    void router.push(resourceLink("hosts", next.hostKey));
  } catch (error) {
    notice.value = (error as Error).message;
  }
}
function forget(host: string) {
  if (snapshots)
    snapshots.value = snapshots.value.filter(
      (s) => !s.importedAt || s.hostKey !== host
    );
  void router.replace(resourceLink("hosts"));
}
const host = computed(() => String(route.query.host ?? ""));
const id = computed(() =>
  String(
    route.query[
      tab.value === "channels"
        ? "channel"
        : tab.value === "instances"
          ? "instance"
          : tab.value === "hosts"
            ? "host"
            : "model"
    ] ?? ""
  )
);
const focus = computed(() => {
  const { hosts, models, channels, instances } = inv.value;
  if (!id.value) return undefined;
  switch (tab.value) {
    default:
      return undefined;
    case "hosts":
      return hosts.get(host.value);
    case "channels":
      return channels.get(coordinate(host.value, id.value));
    case "models":
      return models.get(id.value);
    case "instances":
      return instances.find((p) => p.id === id.value && p.host === host.value);
  }
});
const title = computed(() =>
  tab.value === "models"
    ? "上架模型"
    : tab.value === "channels"
      ? "新增渠道"
      : "新增实例"
);
function create() {
  if (tab.value === "models" || tab.value === "instances" || tab.value === "channels")
    edit.value = { type: tab.value };
}
const notice = ref("");
watch(
  () => route.fullPath,
  () => {
    notice.value = "";
    connecting.value = undefined;
    reference.value = undefined;
    manage.value = undefined;
    edit.value = undefined;
  }
);
watch(
  [focus, readingManaged, () => props.data.loading, () => props.data.sample, id],
  () => {
    if (
      !props.data.loading &&
      !readingManaged.value &&
      !readFailure.value &&
      props.data.sample &&
      id.value &&
      !focus.value &&
      tab.value !== "overview"
    ) {
      const message = "本次样本没有找到该对象，请核对标识或刷新观测。";
      void router.replace(resourceLink(tab.value)).then(() => {
        notice.value = message;
      });
    }
  },
  { immediate: true }
);
const search = ref(""),
  filter = ref("全部"),
  hostFilter = ref("");
watch(tab, () => {
  search.value = "";
  filter.value = "全部";
  hostFilter.value = "";
});
function match(values: string[]) {
  return values.some((v) =>
    v.toLowerCase().includes(search.value.trim().toLowerCase())
  );
}
const groups = computed(() =>
  [...(tab.value === "hosts" ? inv.value.hosts : inv.value.channels).values()].filter(
    (g) =>
      (!hostFilter.value || hostFilter.value === g.host) &&
      match([g.id, g.host, ...g.models])
  )
);
const rows = computed(() =>
  [...inv.value.models.values()].filter(
    (m) =>
      match([m.id, m.catalog?.modelProvider ?? "", ...(m.catalog?.aliases ?? [])]) &&
      (filter.value === "全部" ||
        (filter.value === "已上架" && m.catalog) ||
        (filter.value === "未上架" && !m.catalog) ||
        (filter.value === "未观测到供给" && inv.value.observed && !m.samples))
  )
);
const stats = computed<{ tab: Tab; label: string; value?: number; icon: typeof Box }[]>(
  () => [
    {
      tab: "models",
      label: "已上架模型",
      value: props.data.config?.models.length,
      icon: Collection
    },
    { tab: "hosts", label: "Host", value: inv.value.sampleCounts.hosts, icon: Monitor },
    {
      tab: "channels",
      label: "API 渠道",
      value: inv.value.sampleCounts.channels,
      icon: Connection
    },
    {
      tab: "instances",
      label: "Provider 实例",
      value: inv.value.sampleCounts.instances,
      icon: Box
    }
  ]
);
const coverage = computed(() =>
  rows.value.filter((m) => m.catalog).sort((a, b) => b.samples - a.samples)
);
const issues = computed(() => {
  const missing = coverage.value.filter((m) => !m.samples);
  const conflict = inv.value.instances.filter(
    (p) =>
      p.conflict ||
      p.inconsistent ||
      p.routeConflict ||
      p.source === "来源冲突" ||
      p.workers.some((w) => inv.value.differences.has(w.workerId))
  );
  return [
    ...missing.slice(0, 4).map((m) => ({
      to: resourceLink("models", undefined, m.id),
      text: m.id + " · 未观测到供给"
    })),
    ...conflict.slice(0, 4).map((p) => ({
      to: resourceLink("instances", p.host, p.id),
      text: p.host + " / " + p.id + " · 请核对副本和声明"
    }))
  ];
});
</script>
<template>
  <ConnectProvider
    v-if="connecting && directory && managed?.available"
    :start="connecting.start"
    :view="managed"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="connecting.catalog"
    @issue="
      emit('changed');
      emit('issue', $event);
    "
    @file="
      connecting = undefined;
      start(undefined, undefined, $event);
    "
    @close="finish"
    @updated="updateHost"
    @changed="changed"
    @refresh="finish"
  />
  <ReferenceEditor
    v-if="reference && directory && inv.byHost.has(reference.host)"
    :target="reference"
    :source="inv.byHost.get(reference.host)!"
    :managed="managed"
    :base="base"
    :directory="directory"
    @saved="saved"
    @close="reference = undefined"
  />
  <p v-if="definitionFailure" class="llm-warning">{{ definitionFailure }}</p>
  <template v-if="isDefinitionTab(tab) || tab === 'desktop'">
    <DesktopPanel
      v-if="tab === 'desktop' && directory"
      :directory="directory"
      :base="base"
      :published="data.config?.models.map((m) => m.modelId)"
      @changed="changed"
    />
    <DefinitionPanel
      v-else-if="tab !== 'desktop' && directory && !reference && !connecting"
      :key="tab === 'model-providers' ? 'actual-models' : tab"
      :tab="tab"
      :base="base"
      :directory="directory"
      :inventory="inv"
      :managed="managed"
      :legacy="legacy"
      :aliases="data.config?.models.flatMap((m) => m.aliases ?? []) ?? []"
      @changed="changed"
      @connect="connect({ definition: $event })"
      @configure="start(undefined, undefined, $event)"
    />
    <div
      v-else-if="!reference && !connecting && !definitionFailure"
      class="llm-panel llm-empty"
    >
      {{
        !snapshots
          ? "无全局定义管理权限"
          : readingDefinitions
            ? "正在读取全局定义…"
            : "当前部署未启用全局定义。请配置 definitions.enabled 和独立私有目录。"
      }}
    </div>
  </template>
  <template v-else>
    <div v-if="directory && tab === 'overview'" class="llm-panel definition-totals">
      <b>全局定义</b
      ><router-link :to="resourceLink('actual-models')"
        >厂商 {{ Object.keys(directory.modelProviders).length }} · 实际模型
        {{ Object.keys(directory.actualModels).length }}</router-link
      >
      <router-link :to="resourceLink('api-providers')"
        >API 渠道 {{ Object.keys(directory.apiProviders).length }}</router-link
      >
    </div>
    <p v-if="readFailure" class="llm-warning">
      在线管理读取失败，请确认 HTTPS 入口及权限后刷新。下方保留现有观察。
    </p>
    <section v-if="managed && tab !== 'models'" class="llm-panel managed-panel">
      <header>
        <div>
          <small>{{ demo ? "本地模拟" : "在线管理" }} · 内置 Host</small>
          <h2>{{ managed.hostKey }}</h2>
          <small
            v-if="
              tab === 'instances' && filters.host && filters.host !== managed.hostKey
            "
            >列表正在筛选 {{ filters.host }}。在线接入仅操作 {{ managed.hostKey }}，远程
            Host 请生成部署配置。</small
          >
        </div>
        <div v-if="managed.available" class="detail-actions">
          <details
            class="connect-actions"
            @click="
              ($event.target as HTMLElement).closest('button') &&
              (($event.currentTarget as HTMLDetailsElement).open = false)
            "
          >
            <summary>高级操作</summary>
            <div>
              <button
                v-if="directory"
                class="llm-text"
                @click="reference = { host: managed.hostKey }"
              >
                引用全局渠道
              </button>
              <button class="llm-text" @click="manage = { action: 'channel' }">
                新建 Host 本地渠道
              </button>
              <small v-if="personal"
                >仅本机渠道需要先关联全局定义才能用于个人 Key。</small
              >
              <template v-if="tab === 'instances'">
                <button
                  class="llm-text"
                  :disabled="data.loading"
                  @click="file?.click()"
                >
                  导入校验摘要
                </button>
                <button class="llm-text" @click="start()">生成供给配置</button>
                <button v-if="manager" class="llm-text" @click="create">
                  模拟新增实例
                </button>
              </template>
              <button v-if="manager" class="llm-text" @click="emit('empty')">
                演示空 Host
              </button>
            </div>
          </details>
          <button
            class="solid-action"
            :disabled="
              !!connecting ||
              !data.config ||
              readingDefinitions ||
              (personal && !directory)
            "
            @click="connect()"
          >
            <Plus />接入 Provider
          </button>
        </div>
      </header>
      <p v-if="!managed.available" class="llm-warning">
        受管供给不可用。请检查目录权限与独占锁，停机后恢复匹配的主密钥和加密配置，再重新启动。不要覆盖原文件。
      </p>
      <template v-else-if="tab === 'overview' || tab === 'hosts' || !totals.instances">
        <div v-if="!totals.instances" class="first-supply">
          <b>接入你的第一个模型服务</b
          ><span
            >使用 API Key 添加模型资源 · OpenCode Go、DeepSeek、Anthropic 或自定义
            Messages</span
          >
          <small
            >✓ 受管 Host · {{ directory ? "✓ 全局渠道定义" : "未启用全局定义" }} ·
            {{ personal ? "✓ 个人 API Key" : "平台登录模式" }}</small
          >
        </div>
        <div v-else class="local-counts">
          <div
            v-for="[metric, value] in [
              ['API 渠道', Object.keys(managed.apiProviders).length],
              ['实例', totals.instances],
              ['已启用预算', totals.enabled],
              ['执行路由', totals.routes],
              ['在途执行', totals.active]
            ]"
            :key="metric"
          >
            <small>{{ metric }}</small
            ><strong>{{ value }}</strong>
          </div>
        </div>
        <router-link
          v-if="totals.disabled || totals.failed"
          :to="resourceLink('instances')"
          >查看实例 · {{ totals.disabled }} 个目标停用 ·
          {{ totals.failed }} 个排空中或安装失败</router-link
        >
      </template>
    </section>
    <SupplyEditor
      v-if="managed?.available && manage"
      :view="managed"
      :base="base"
      :edit="manage"
      :directory="directory"
      :catalog="data.config?.models ?? []"
      @refresh="finish"
      @close="manage = undefined"
      @saved="saved"
    />
    <div
      v-if="snapshots && ['overview', 'hosts', 'instances', 'channels'].includes(tab)"
      v-show="tab !== 'instances' || !managed?.available"
      class="detail-actions supply-tools"
    >
      <small v-if="!demo && !managed && data.config">{{
        data.config.builtInSupply === undefined
          ? "当前版本未提供启动声明"
          : data.config.builtInSupply === null
            ? "未配置内置 Host"
            : "已取得当前启动声明"
      }}</small>
      <button class="llm-button" :disabled="data.loading" @click="file?.click()">
        导入校验摘要
      </button>
      <input
        ref="file"
        hidden
        type="file"
        accept=".json,application/json"
        @change="accept"
      />
      <button class="solid-action" @click="start()">生成供给配置</button>
    </div>
    <Configure
      v-if="configuring && !data.loading"
      :hosts="existing"
      :directory="directory"
      :catalog="data.config?.models.map((m) => m.modelId) ?? []"
      v-bind="context"
      @close="
        context = {};
        router.replace(resourceLink('hosts'));
      "
    />
    <div v-if="notice" role="status" class="llm-warning">{{ notice }}</div>
    <div
      v-if="!data.sample && !inv.byHost.size && tab !== 'models' && tab !== 'instances'"
      class="llm-panel llm-empty"
    >
      {{ data.loading ? "正在读取资源…" : "Worker 样本暂时不可用" }}
    </div>
    <template v-else>
      <section v-if="tab === 'overview'" class="resource-overview">
        <section v-if="otherHosts.length" class="llm-panel supply-totals">
          <header class="llm-section">
            <h2>{{ managed ? "其他 Host 的配置声明" : "已取得的配置声明" }}</h2>
            <span
              >共
              {{ otherHosts.reduce((n, s) => n + Object.keys(s.providers).length, 0) }}
              个实例 · 声明并发
              {{ otherHosts.reduce((n, s) => n + capacity(s), 0) }}</span
            >
          </header>
          <router-link
            v-for="s in otherHosts"
            :key="s.hostKey"
            class="host-row"
            :to="resourceLink('hosts', s.hostKey)"
            ><Monitor /><span
              >{{ s.hostKey
              }}<small
                >{{ origin(s) }} · {{ Object.keys(s.apiProviders).length }} 个渠道 ·
                {{ Object.keys(s.providers).length }} 个实例</small
              ></span
            ><strong>{{ capacity(s) }} <small>配置并发</small></strong></router-link
          >
        </section>
        <h3 v-if="snapshots">目录与运行观察 · 当前样本</h3>
        <p v-if="snapshots && data.sample" class="llm-muted">
          Worker {{ data.sample.returnedCount }} / {{ data.sample.sampleLimit }} ·
          观测到远程连接
          {{
            data.network
              ? [...data.network.values()].filter((s) => s.state === "connected").length
              : "—"
          }}
          · 观测到暂停
          {{
            data.scheduling
              ? [...data.scheduling.values()].filter((s) => s.state === "paused").length
              : "—"
          }}
        </p>
        <div class="resource-counts">
          <router-link
            v-for="metric in stats"
            :key="metric.tab"
            class="llm-panel"
            :to="resourceLink(metric.tab)"
          >
            <i><component :is="metric.icon" /></i><span>{{ metric.label }}</span
            ><strong>{{ metric.value ?? "—" }}</strong
            ><ArrowRight />
          </router-link>
        </div>
        <div class="overview-columns">
          <div class="llm-panel">
            <header class="llm-section">
              <h2>模型供给覆盖</h2>
              <router-link :to="resourceLink('models')">查看全部</router-link>
            </header>
            <div class="cover-row labels">
              <span>已上架模型</span><span>渠道</span><span>实例</span
              ><span>Worker 样本</span>
            </div>
            <router-link
              v-for="m in coverage.slice(0, 12)"
              :key="m.id"
              class="cover-row"
              :to="resourceLink('models', undefined, m.id)"
            >
              <span>{{ m.id }}</span
              ><span>{{ m.channels.size || "—" }}</span
              ><span>{{ m.instances.length || "—" }}</span>
              <span
                ><i class="coverage-bar"
                  ><i
                    :style="{
                      width:
                        (100 * m.samples) /
                          Math.max(1, data.sample?.returnedCount ?? 0) +
                        '%'
                    }" /></i
                >{{ m.samples || "—" }}</span
              >
            </router-link>
          </div>
          <div class="overview-side">
            <section class="llm-panel">
              <header class="llm-section">
                <h2>Host 分布</h2>
                <router-link :to="resourceLink('hosts')">全部 Host</router-link>
              </header>
              <router-link
                v-for="g in [...inv.hosts.values()].slice(0, 6)"
                :key="g.id"
                class="host-row"
                :to="resourceLink('hosts', g.id)"
              >
                <Monitor /><span
                  ><b>{{ g.id }}</b
                  ><small
                    >{{ sourceLabel(g) }} · {{ g.instances.length }} 个实例</small
                  ></span
                ><strong>{{ g.samples }} <small>样本</small></strong>
              </router-link>
              <div v-if="!inv.hosts.size" class="llm-empty">未观测到 Host</div>
            </section>
            <section class="llm-panel">
              <header class="llm-section"><h2>需要关注</h2></header>
              <router-link
                v-for="issue in issues"
                :key="issue.text"
                :to="issue.to"
                class="issue-row"
                >{{ issue.text }}<ArrowRight
              /></router-link>
              <div v-if="!issues.length" class="llm-empty">
                当前样本未发现缺口或冲突
              </div>
            </section>
          </div>
        </div>
      </section>
      <template v-else>
        <div
          v-if="manager && tab !== 'hosts' && tab !== 'instances'"
          class="preview-actions"
        >
          <span>演示修改仅保留在本页，刷新后重置。</span>
          <button class="solid-action" @click="create"><Plus />模拟{{ title }}</button>
        </div>
        <Instances
          v-if="tab === 'instances'"
          :data="data"
          :inventory="inv"
          :directory="directory"
          :managed="managed"
          @add="connect({ channel: $event })"
        />
        <section v-else class="llm-panel resource-list">
          <header class="llm-section">
            <div v-if="tab === 'models'" class="gateway-tabs">
              <button
                v-for="name in ['全部', '已上架', '未上架', '未观测到供给']"
                :key="name"
                :aria-pressed="filter === name"
                @click="filter = name"
              >
                {{ name }}
              </button>
            </div>
            <select
              v-else-if="tab === 'channels'"
              v-model="hostFilter"
              aria-label="筛选 Host"
            >
              <option value="">全部 Host</option>
              <option v-for="h in inv.hosts.keys()" :key="h">{{ h }}</option>
            </select>
            <span v-else>当前范围 {{ inv.hosts.size }} 台 Host</span>
            <label class="gateway-search"
              ><Search /><input
                v-model="search"
                type="search"
                aria-label="搜索资源"
                placeholder="搜索名称或模型"
            /></label>
          </header>
          <table v-if="tab === 'models'" class="resource-table">
            <thead>
              <tr>
                <th>实际模型</th>
                <th>厂商</th>
                <th>目录状态</th>
                <th v-if="snapshots">声明实例 / 共享容量</th>
                <th>渠道</th>
                <th>实例</th>
                <th>Worker 样本</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="m in rows"
                :key="m.id"
                class="clickable"
                @click="router.push(resourceLink('models', undefined, m.id))"
              >
                <td>
                  <router-link
                    :to="resourceLink('models', undefined, m.id)"
                    @click.stop
                    >{{ m.id }}</router-link
                  >
                </td>
                <td data-label="厂商">{{ m.catalog?.modelProvider ?? "—" }}</td>
                <td data-label="目录状态">
                  <span class="llm-badge" :class="{ primary: m.catalog }">{{
                    m.catalog ? "已上架" : "未上架"
                  }}</span>
                </td>
                <td v-if="snapshots" data-label="声明实例 / 共享容量">
                  {{ m.declared.size ? m.declared.size + " / " + m.budget : "—" }}
                </td>
                <td data-label="渠道">{{ m.channels.size || "—" }}</td>
                <td data-label="实例">{{ m.instances.length || "—" }}</td>
                <td data-label="样本">{{ m.samples || "—" }}</td>
              </tr>
            </tbody>
          </table>
          <table v-else class="resource-table">
            <thead>
              <tr>
                <th>{{ tab === "hosts" ? "Host" : "API 渠道" }}</th>
                <th v-if="tab === 'channels'">Host</th>
                <th>执行来源</th>
                <th v-if="tab === 'hosts'">API 渠道</th>
                <th>关联模型</th>
                <th>实例</th>
                <th>Worker 样本</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="g in groups"
                :key="coordinate(g.host, g.id)"
                class="clickable"
                @click="router.push(resourceLink(tab, g.host, g.id))"
              >
                <td>
                  <router-link :to="resourceLink(tab, g.host, g.id)" @click.stop>{{
                    g.id
                  }}</router-link>
                </td>
                <td v-if="tab === 'channels'" data-label="Host">{{ g.host }}</td>
                <td data-label="来源">{{ sourceLabel(g) }}</td>
                <td v-if="tab === 'hosts'" data-label="渠道">{{ g.channels.size }}</td>
                <td data-label="关联模型">{{ g.models.size }}</td>
                <td data-label="实例">{{ g.instances.length }}</td>
                <td data-label="样本">{{ g.samples }}</td>
              </tr>
            </tbody>
          </table>
          <p v-if="!(tab === 'models' ? rows : groups).length" class="llm-empty">
            当前范围没有匹配的资源
          </p>
        </section>
      </template>
      <footer v-if="data.sample && tab !== 'instances'" class="sample-note">
        {{ demo ? "演示数据" : "观察仅覆盖当前样本" }} · Worker 样本
        {{ data.sample.returnedCount }} / {{ data.sample.sampleLimit }}
        <span v-if="data.sample.sampledCount >= data.sample.sampleLimit">
          · 已达采样上限</span
        >
        <span v-if="data.sample.unreadableCount">
          · {{ data.sample.unreadableCount }} 条不可读</span
        >
        <span v-if="inv.unassigned"> · {{ inv.unassigned }} 条缺少实例身份</span>
        · 各模型可能共享实例容量，请勿跨模型相加。样本不代表配置容量或上游健康
      </footer>
      <ResourceDetail
        v-if="focus && !connecting && !edit && !configuring && !manage && !reference"
        :key="route.fullPath"
        :directory="directory"
        :managed="managed"
        :configure="!!snapshots"
        :selected="focus"
        :tab="tab"
        :data="data"
        :inventory="inv"
        :manager="manager"
        @reference="reference = $event"
        @manage="
          $event.action === 'create'
            ? connect({ channel: $event.channel })
            : (manage = $event)
        "
        @supply="connect({ model: $event })"
        @configure="start"
        @forget="forget"
        @edit="edit = $event"
      />
      <component
        :is="Editor"
        v-if="manager && edit && Editor"
        :edit="edit"
        @close="edit = undefined"
      />
    </template>
  </template>
</template>
<style scoped>
.definition-totals {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 18px;
  margin-bottom: 16px;
  padding: 18px;
}
.definition-totals a {
  color: var(--rv-primary);
}
.managed-panel {
  margin-bottom: 16px;
  padding: 20px 22px;
  display: grid;
  gap: 18px;
  overflow-wrap: anywhere;
}
.managed-panel header {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
  justify-content: space-between;
}
.managed-panel h2 {
  margin: 5px 0 0;
  font-size: 19px;
}
.managed-panel small {
  color: var(--rv-text-secondary);
  font-weight: 500;
}
.local-counts {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(110px, 1fr));
  gap: 16px;
  border-top: 1px solid var(--rv-border);
  padding-top: 16px;
}
.local-counts strong {
  display: block;
  font-size: 23px;
  margin-top: 6px;
  font-variant-numeric: tabular-nums;
}
.first-supply {
  display: grid;
  gap: 10px;
  background: var(--rv-bg);
  padding: 18px;
  border-radius: 10px;
}
.managed-panel svg {
  width: 15px;
}
</style>
