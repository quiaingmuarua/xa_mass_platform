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
import DefinitionPanel from "../supply/DefinitionPanel.vue";
import ReferenceEditor from "../supply/ReferenceEditor.vue";
import { supplyRequest, SupplyFailure } from "../supply/managed";
import { directorySchema, type Directory, type Reference } from "../supply/definitions";
import {
  executionSection,
  isDefinitionTab,
  resourceTab,
  resourceLink,
  type Tab
} from "../pages";
import { demoKey } from "../preview/key";
import {
  inventory,
  sourceLabel,
  coordinate,
  hostDeployment,
  needsReview
} from "./inventory";
import ChannelInventory from "./ChannelInventory.vue";
import RemoteHosts from "./RemoteHosts.vue";
import type { Observation } from "../shared/observations";
import Instances from "./ModelResources.vue";
import ResourceDetail from "./ResourceDetail.vue";
import type { Edit } from "../preview/edit";
import "./resources.css";
import "../supply/connect.css";
const MagpieConnect = defineAsyncComponent(() => import("../supply/MagpieConnect.vue"));
const ConnectProvider = defineAsyncComponent(
  () => import("../supply/ConnectProvider.vue")
);
import type { Start } from "../supply/onboarding";
import type { KeySeed } from "../consumption/keys";
import SupplyEditor from "../supply/SupplyEditor.vue";
import { online, declared, type Management, type EditSupply } from "../supply/managed";
import { supplyKey, readSummary, capacity } from "../supply/summary";
import Configure from "../supply/Configure.vue";
import { onBeforeUnmount } from "vue";
const Editor = __LLM_DEMO__
  ? defineAsyncComponent(() => import("../preview/Editor.vue"))
  : undefined;
const props = defineProps<{
  data: Observation;
  manager: boolean;
  base: string;
  personal: boolean;
}>();
const demo = inject(demoKey, null);
const strict = inject("requireQualifiedChannels", ref(false));
const route = useRoute(),
  router = useRouter();
const edit = shallowRef<Edit>();
const tab = computed(() => resourceTab(route.query.tab));
const accounts = computed(() => executionSection(tab.value) === "instances");
const snapshots = inject(supplyKey, null);
const emit = defineEmits<{
  refresh: [];
  changed: [];
  issue: [KeySeed];
  empty: [];
  pane: ["hosts" | "instances"];
}>();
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
  magpie?: boolean;
  onDemandHost?: Management;
  catalog: NonNullable<Observation["config"]>["models"];
}>();
function connect(seed: Start = {}, magpie = false) {
  if (!props.data.config) return;
  if (directory.value)
    connecting.value = { start: seed, catalog: props.data.config.models, magpie };
  else if (!props.personal)
    manage.value = {
      action:
        seed.channel || Object.keys(managed.value?.apiProviders ?? {}).length
          ? "create"
          : "channel",
      channel: seed.channel
    };
}
// The definitions page never fetches a Host until the administrator opens the gateway or account dialog.
const openingGateway = ref(false);
const gatewayNotice = ref("");
async function openManaged(start?: Start) {
  if (openingGateway.value || !snapshots || !props.data.config || !directory.value)
    return;
  const configuration = props.data.config;
  const openingPath = route.fullPath;
  const current = (request = new AbortController());
  openingGateway.value = true;
  gatewayNotice.value = "";
  try {
    const value = demo?.managed() ?? (await online(props.base, current.signal)());
    if (
      current.signal.aborted ||
      configuration !== props.data.config ||
      openingPath !== route.fullPath ||
      !isDefinitionTab(tab.value)
    )
      return;
    if (!value || !("providers" in value) || !value.available) {
      gatewayNotice.value =
        "在线添加账号需要可用的受管内置 Host。也可以生成 Host 文件部署。";
      return;
    }
    connecting.value = {
      start: start ?? {},
      magpie: !start,
      catalog: configuration.models,
      onDemandHost: value
    };
  } catch {
    if (!current.signal.aborted)
      gatewayNotice.value = "未能读取受管 Host，请重新接入或使用文件部署。";
  } finally {
    openingGateway.value = false;
  }
}
const gatewayHost = computed(() => connecting.value?.onDemandHost ?? managed.value);
function finish() {
  connecting.value = undefined;
  manage.value = undefined;
  emit("refresh");
  emit("changed");
}
function updateHost(next: Management) {
  request?.abort();
  if (connecting.value?.onDemandHost)
    connecting.value = { ...connecting.value, onDemandHost: next };
  else actual.value = next;
}
const manage = shallowRef<EditSupply>();
const canConnect = computed(
  () =>
    !connecting.value &&
    !!props.data.config &&
    !readingDefinitions.value &&
    (!props.personal || !!directory.value)
);
const actual = shallowRef<Management>();
const readFailure = ref(false);
const readingManaged = ref(false);
const managed = computed(() =>
  isDefinitionTab(tab.value)
    ? undefined
    : snapshots && demo
      ? demo.managed()
      : actual.value
);
let request: AbortController | undefined;
watch(
  () => props.data.config,
  async (config) => {
    request?.abort();
    if (!snapshots || demo || !config || isDefinitionTab(tab.value)) {
      actual.value = undefined;
      readingManaged.value = false;
      return;
    }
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
    isDefinitionTab(tab.value)
      ? []
      : active?.available
        ? [...otherHosts.value, { ...declared(active), demo: !!demo }]
        : all,
    Object.keys(directory.value?.actualModels ?? {})
  );
});
const retiring = ref(false);
function saved(v: Management, id: string, kind: string) {
  retiring.value = manage.value?.action === "retire";
  const inlineEdit = manage.value?.action === "configure" && !focus.value;
  reference.value = undefined;
  request?.abort();
  actual.value = v;
  manage.value = undefined;
  if (retiring.value)
    void router.replace(resourceLink("instances")).finally(() => {
      retiring.value = false;
    });
  else if (!inlineEdit)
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
const context = shallowRef<{
  host?: string;
  channel?: string;
  definition?: string;
  deployment?: "built-in" | "remote";
}>({});
function start(
  host?: string,
  channel?: string,
  definition?: string,
  deployment?: "built-in" | "remote"
) {
  context.value = {
    host,
    channel,
    definition,
    deployment:
      deployment ??
      (definition
        ? undefined
        : host && deploymentOf(host) !== "built-in"
          ? "remote"
          : "built-in")
  };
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
// Only inventory detail pages own an observation lookup. A definition editor
// can also carry a model ID, including one that has never had supply.
const id = computed(() => {
  switch (tab.value) {
    case "channels":
      return String(route.query.channel ?? "");
    case "instances":
      return String(route.query.instance ?? "");
    case "hosts":
      return host.value;
    case "models":
      return String(route.query.model ?? "");
    default:
      return "";
  }
});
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
function deploymentOf(key: string) {
  return hostDeployment(inv.value, key, managed.value?.hostKey);
}
// Detail links can originate from models, usage or either management view.
// Select the owning list from the Host identity, independent of the detail type.
const pane = computed(() => {
  if (configuring.value)
    return context.value.deployment === "built-in" ? "instances" : "hosts";
  if (host.value) {
    const mode = deploymentOf(host.value);
    if (mode) return mode === "built-in" ? "instances" : "hosts";
  }
  if (tab.value === "hosts") return "hosts";
  if (route.query.tab === "instances") return "instances";
  const keys = [...inv.value.hosts.keys()];
  return !managed.value &&
    keys.length &&
    !keys.some((k) => deploymentOf(k) === "built-in")
    ? "hosts"
    : "instances";
});
watch(
  [accounts, pane],
  ([on, tab]) => {
    if (on) emit("pane", tab);
  },
  { immediate: true }
);
function exitDraft() {
  const target = resourceLink(pane.value);
  context.value = {};
  void router.replace(target);
}
const notice = ref("");
watch(
  () => route.fullPath,
  () => {
    notice.value = "";
    gatewayNotice.value = "";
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
      !retiring.value &&
      !props.data.loading &&
      !readingManaged.value &&
      !readFailure.value &&
      props.data.sample &&
      id.value &&
      !focus.value &&
      tab.value !== "overview"
    ) {
      const message = "本次样本没有找到该对象，请核对标识或刷新观测。";
      void router
        .replace(resourceLink(accounts.value ? pane.value : tab.value))
        .then(() => {
          notice.value = message;
        });
    }
  },
  { immediate: true }
);
const search = ref(""),
  filter = ref("全部");
function match(values: string[]) {
  return values.some((v) =>
    v.toLowerCase().includes(search.value.trim().toLowerCase())
  );
}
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
    {
      tab: "hosts",
      label: "样本 Host",
      value: props.data.sample && inv.value.sampleCounts.hosts,
      icon: Monitor
    },
    {
      tab: "channels",
      label: "样本 Host 渠道",
      value: props.data.sample && inv.value.sampleCounts.channels,
      icon: Connection
    },
    {
      tab: "instances",
      label: "样本实例",
      value: props.data.sample && inv.value.sampleCounts.instances,
      icon: Box
    }
  ]
);
const coverage = computed(() =>
  rows.value.filter((m) => m.catalog).sort((a, b) => b.samples - a.samples)
);
const issues = computed(() => {
  const missing = inv.value.observed ? coverage.value.filter((m) => !m.samples) : [];
  const conflict = inv.value.instances.filter((p) => needsReview(inv.value, p));
  return [
    ...(totals.value.disabled || totals.value.failed
      ? [
          {
            to: resourceLink("instances"),
            text:
              managed.value!.hostKey +
              " · " +
              totals.value.disabled +
              " 个停用，" +
              totals.value.failed +
              " 个排空中或安装失败"
          }
        ]
      : []),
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
  <MagpieConnect
    v-if="connecting?.magpie && directory && gatewayHost?.available"
    :view="gatewayHost"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="connecting.catalog"
    @close="finish"
    @updated="updateHost"
    @changed="changed"
  />
  <ConnectProvider
    v-else-if="connecting && directory && gatewayHost?.available"
    :start="connecting.start"
    :view="gatewayHost"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="connecting.catalog"
    @magpie="connecting = { ...connecting, magpie: true }"
    @issue="
      emit('changed');
      emit('issue', $event);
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
  <template v-if="isDefinitionTab(tab)">
    <p v-if="openingGateway || gatewayNotice" role="status">
      {{ openingGateway ? "正在读取受管 Host…" : gatewayNotice }}
    </p>
    <DefinitionPanel
      v-if="directory && !reference && !connecting"
      :key="tab === 'model-providers' ? 'actual-models' : tab"
      :tab="tab"
      :base="base"
      :directory="directory"
      :inventory="inv"
      :personal="personal"
      :host-notice="openingGateway ? '正在读取受管 Host…' : gatewayNotice"
      :published-models="data.config?.models.map((m) => m.modelId)"
      :catalog="data.config?.models ?? []"
      :legacy="legacy"
      :aliases="data.config?.models.flatMap((m) => m.aliases ?? []) ?? []"
      @changed="changed"
      @refresh="emit('refresh')"
      @magpie="openManaged()"
      @account="openManaged"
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
    <p
      v-if="accounts && (inv.unassigned || data.sample?.unreadableCount)"
      class="llm-muted"
      role="status"
    >
      <span v-if="data.sample?.unreadableCount"
        >{{ data.sample.unreadableCount }} 条记录不可读。
      </span>
      <span v-if="inv.unassigned"
        >{{ inv.unassigned }} 条记录缺少 Host 或实例身份，已从清单排除。</span
      >
    </p>
    <p v-if="readFailure" class="llm-warning">
      在线管理读取失败，请确认 HTTPS 入口及权限后刷新。下方保留现有观察。
    </p>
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
    <input
      v-if="snapshots"
      ref="file"
      hidden
      type="file"
      accept=".json,application/json"
      @change="accept"
    />
    <Configure
      v-if="configuring && !data.loading"
      :hosts="existing"
      :directory="directory"
      :catalog="data.config?.models.map((m) => m.modelId) ?? []"
      v-bind="context"
      @close="exitDraft"
    />
    <div v-if="notice" role="status" class="llm-warning">{{ notice }}</div>
    <div
      v-if="!data.sample && !inv.byHost.size && tab === 'overview'"
      class="llm-panel llm-empty"
    >
      {{ data.loading ? "正在读取资源…" : "Worker 样本暂时不可用" }}
    </div>
    <template v-else>
      <section v-if="tab === 'overview'" class="resource-overview">
        <router-link
          v-if="managed?.available && !totals.instances"
          class="first-supply"
          :to="resourceLink('instances')"
          >在内置 Host {{ managed.hostKey }} 接入第一个服务 →</router-link
        >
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
              <header class="llm-section"><h2>需要关注</h2></header>
              <router-link
                v-for="issue in issues"
                :key="issue.text"
                :to="issue.to"
                class="issue-row"
                >{{ issue.text }}<ArrowRight
              /></router-link>
              <div v-if="!issues.length" class="issue-row llm-muted">
                {{
                  inv.observed && data.config
                    ? "当前样本未发现缺口或冲突"
                    : "观测不完整，暂时无法判断覆盖情况"
                }}
              </div>
            </section>

            <section class="llm-panel">
              <header class="llm-section">
                <h2>Host 分布</h2>
                <router-link :to="resourceLink('hosts')">管理服务</router-link>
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
                    >{{ sourceLabel(g) }} · {{ g.instances.length }} 个实例<template
                      v-if="inv.byHost.has(g.id)"
                    >
                      · {{ capacity(inv.byHost.get(g.id)!) }} 配置并发</template
                    ></small
                  ></span
                ><strong>{{ g.samples }} <small>样本</small></strong>
              </router-link>
              <div v-if="!inv.hosts.size" class="llm-empty">未观测到 Host</div>
            </section>
          </div>
        </div>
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
      </section>
      <template v-else>
        <div v-if="manager && tab === 'models'" class="preview-actions">
          <span>演示修改仅保留在本页，刷新后重置。</span>
          <button class="solid-action" @click="edit = { type: 'models' }">
            <Plus />模拟上架模型
          </button>
        </div>
        <ChannelInventory
          v-if="accounts && strict && directory && snapshots"
          :inventory="inv"
          :directory="directory"
        />
        <small v-else-if="accounts && !strict && snapshots"
          >兼容模式 · 未启用严格渠道指纹核验。</small
        >
        <details v-if="accounts && managed?.retiredIds?.length">
          <summary>已退役账号 · {{ managed.retiredIds.length }}</summary>
          <p>原 ID 已保留，不能恢复或复用。</p>
          <code v-for="retiredId in managed.retiredIds" :key="retiredId"
            >{{ retiredId }}
          </code>
        </details>
        <RemoteHosts
          v-if="accounts && pane === 'hosts'"
          :data="data"
          :inventory="inv"
          :directory="directory"
          :managed-host="managed?.hostKey"
          :online-base="snapshots && !demo ? base : undefined"
          :configure="!!snapshots"
          @import="file?.click()"
          @configure="(host, channel) => start(host, channel, undefined, 'remote')"
        />
        <Instances
          v-else-if="accounts"
          :data="data"
          :inventory="inv"
          :directory="directory"
          :managed="managed"
          :configure="!!snapshots"
          :can-connect="canConnect"
          @add="connect({ channel: $event })"
          @configure="start"
          @manage="manage = $event"
        >
          <template #builtin>
            <template v-if="managed">
              <router-link :to="resourceLink('hosts', managed.hostKey)">{{
                managed.hostKey
              }}</router-link>
              <small v-if="managed.available && totals.instances">
                已启用预算 {{ totals.enabled }} · 在途请求 {{ totals.active }}
              </small>

              <div v-if="managed.available" class="detail-actions managed-panel">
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
                      新建本机服务
                    </button>
                    <small v-if="personal"
                      >仅本机渠道需要先关联全局定义才能用于个人 Key。</small
                    >
                    <button v-if="manager" class="llm-text" @click="emit('empty')">
                      演示空 Host
                    </button>
                  </div>
                </details>
                <button
                  v-if="directory"
                  class="llm-button"
                  :disabled="!canConnect"
                  @click="connect({}, true)"
                >
                  <Connection /> 接入 Magpie
                </button>
                <button class="solid-action" :disabled="!canConnect" @click="connect()">
                  <Plus />{{
                    directory || Object.keys(managed.apiProviders).length
                      ? "添加账号"
                      : "新建本机服务"
                  }}
                </button>
              </div>

              <p v-if="!managed.available" class="llm-warning">
                受管供给不可用。请检查目录权限与独占锁，停机后恢复匹配的主密钥和加密配置，再重新启动。不要覆盖原文件。
              </p>

              <div v-else-if="!totals.instances" class="first-supply">
                <b>添加第一个供给账号</b>
                <span
                  >{{
                    directory || Object.keys(managed.apiProviders).length
                      ? "选择或添加 API 渠道，按认证方式填写凭据，再选择模型和并发。"
                      : "先为本机创建服务，再为服务添加上游 API Key。"
                  }}保存后需单独启用。</span
                >
                <small
                  >每个账号对应一个 Provider 实例，多个模型共用该账号的并发预算。</small
                >
              </div>
            </template>
            <template v-else-if="snapshots">
              <small>{{
                readingManaged
                  ? "正在读取管理状态…"
                  : readFailure
                    ? "仅有观测数据"
                    : "文件部署"
              }}</small>
              <button class="llm-button file-action" @click="start()">
                生成供给配置
              </button>
            </template>
            <small v-else>运行观察</small>
          </template>
        </Instances>
        <section v-else class="llm-panel resource-list">
          <header class="llm-section">
            <div class="gateway-tabs">
              <button
                v-for="name in ['全部', '已上架', '未上架', '未观测到供给']"
                :key="name"
                :aria-pressed="filter === name"
                @click="filter = name"
              >
                {{ name }}
              </button>
            </div>
            <label class="gateway-search"
              ><Search /><input
                v-model="search"
                type="search"
                aria-label="搜索资源"
                placeholder="搜索名称或模型"
            /></label>
          </header>
          <table class="resource-table">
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
          <p v-if="!rows.length" class="llm-empty">当前范围没有匹配的资源</p>
        </section>
      </template>
      <footer v-if="data.sample && !accounts" class="sample-note">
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
        :return-tab="tab === 'models' ? 'models' : pane"
        :tab="tab"
        :data="data"
        :inventory="inv"
        :manager="manager"
        :base="base"
        @reference="reference = $event"
        @manage="
          $event.action === 'create'
            ? connect({ channel: $event.channel, predecessor: $event.predecessor })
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
  gap: 8px 14px;
  color: var(--rv-text-secondary);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.definition-totals {
  padding: 12px 15px;
}
.file-action,
.managed-panel {
  margin-left: auto;
}
.managed-panel .solid-action {
  padding: 8px 13px;
}

.first-supply {
  flex-basis: 100%;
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
