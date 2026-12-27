<script setup lang="ts">
import OwnerSamples from "./OwnerSamples.vue";
import { computed, defineAsyncComponent, inject, ref, shallowRef, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { Connection, Plus } from "@element-plus/icons-vue";
import ServiceAccess from "../consumption/ServiceAccess.vue";
import type { KeySeed } from "../consumption/keys";
import { executionSection, isDefinitionTab, resourceLink, resourceTab } from "../pages";
import type { Edit } from "../preview/edit";
import { qualifiedChannelsKey } from "../shared/context";
import type { Observation } from "../shared/observations";
import Configure from "../supply/Configure.vue";
import "../supply/connect.css";
import ChannelEditor from "../supply/ChannelEditor.vue";
import type { Reference } from "../supply/definitions";
import DefinitionPanel from "../supply/DefinitionPanel.vue";
import type { EditSupply, Management } from "../supply/managed";
import type { Start } from "../supply/onboarding";
import ReferenceEditor from "../supply/ReferenceEditor.vue";
import SupplyEditor from "../supply/SupplyEditor.vue";
import ChannelInventory from "./ChannelInventory.vue";
import { coordinate, hostDeployment } from "./inventory";
import Instances from "./ModelResources.vue";
import RemoteHosts from "./RemoteHosts.vue";
import ResourceDetail from "./ResourceDetail.vue";
import ResourceOverview from "./ResourceOverview.vue";
import "./resources.css";
import { useResourceData } from "./useResourceData";

const MagpieConnect = defineAsyncComponent(() => import("../supply/MagpieConnect.vue"));
const ConnectProvider = defineAsyncComponent(
  () => import("../supply/ConnectProvider.vue")
);
const Editor = __LLM_DEMO__
  ? defineAsyncComponent(() => import("../preview/Editor.vue"))
  : undefined;

const props = defineProps<{
  data: Observation;
  manager: boolean;
  base: string;
  personal: boolean;
}>();
const emit = defineEmits<{
  refresh: [];
  expandSample: [];
  changed: [];
  issue: [KeySeed];
  empty: [];
  pane: ["hosts" | "instances"];
}>();

const strict = inject(
  qualifiedChannelsKey,
  computed(() => false)
);
const route = useRoute();
const router = useRouter();
const edit = shallowRef<Edit>();
const reference = ref<Reference>();
const manage = shallowRef<EditSupply>();
const retiring = ref(false);
const notice = ref("");
const file = ref<HTMLInputElement>();
const filePreset = ref<Start["preset"]>();
function deploy(definition?: string) {
  filePreset.value = undefined;
  start(undefined, undefined, definition, "remote");
}

const tab = computed(() => resourceTab(route.query.tab));
const accounts = computed(() => executionSection(tab.value) === "instances");

const {
  isPreview,
  snapshots,
  directory,
  definitionFailure,
  readingDefinitions,
  legacy,
  connecting,
  openingGateway,
  gatewayNotice,
  managed,
  readFailure,
  readingManaged,
  gatewayHost,
  canConnect,
  inv,
  totals,
  existing,
  applyDirectory,
  openManaged,
  updateHost,
  acceptSummary,
  forgetHost,
  clearTransient
} = useResourceData({
  data: computed(() => props.data),
  base: computed(() => props.base),
  tab,
  personal: computed(() => props.personal),
  onChanged: () => emit("changed"),
  onNotice: (message) => {
    notice.value = message;
  }
});

function connect(seed: Start = {}, magpie = false) {
  if (!props.data.config) return;
  if (directory.value)
    connecting.value = {
      start: seed,
      catalog: props.data.config.models,
      magpie
    };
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

function saved(v: Management, targetId: string, kind: string) {
  retiring.value =
    manage.value?.action === "retire" || manage.value?.action === "remove-channel";
  const inlineEdit = manage.value?.action === "configure" && !focus.value;
  reference.value = undefined;
  updateHost(v);
  manage.value = undefined;
  if (retiring.value)
    void router.replace(resourceLink("instances")).finally(() => {
      retiring.value = false;
    });
  else if (!inlineEdit)
    void router.push(
      resourceLink(kind === "channels" ? "channels" : "instances", v.hostKey, targetId)
    );
  emit("refresh");
}

const configuring = computed(
  () =>
    !!snapshots &&
    route.query.action === "configure" &&
    (tab.value === "hosts" || tab.value === "services")
);
const context = shallowRef<{
  host?: string;
  channel?: string;
  definition?: string;
  deployment?: "built-in" | "remote";
}>({});

function deploymentOf(key: string) {
  return hostDeployment(inv.value, key, managed.value?.hostKey);
}

function start(
  targetHost?: string,
  channel?: string,
  definition?: string,
  deployment?: "built-in" | "remote"
) {
  context.value = {
    host: targetHost,
    channel,
    definition,
    deployment:
      deployment ??
      (definition
        ? undefined
        : targetHost && deploymentOf(targetHost) !== "built-in"
          ? "remote"
          : "built-in")
  };
  void router.push({
    path: "/llm/providers",
    query: { tab: tab.value === "services" ? "services" : "hosts", action: "configure" }
  });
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
const selectedReview = computed(() =>
  tab.value === "instances" && id.value
    ? inv.value.ownerReviews.get(coordinate(host.value, id.value))
    : undefined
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

const reviews = computed(() =>
  [...inv.value.ownerReviews].filter(([, review]) => {
    if (review === selectedReview.value || tab.value === "overview") return true;
    if (!accounts.value) return false;
    const builtin = pane.value === "instances";
    return (
      deploymentOf(review.host) === (builtin ? "built-in" : "remote") ||
      review.workers.some(
        (worker) => (worker.providerOwnerStatus === "built-in") === builtin
      )
    );
  })
);

watch(
  [accounts, pane],
  ([on, currentPane]) => {
    if (on) emit("pane", currentPane);
  },
  { immediate: true }
);

function exitDraft() {
  const target = resourceLink(tab.value === "services" ? "services" : pane.value);
  context.value = {};
  void router.replace(target);
}

watch(
  () => route.fullPath,
  () => {
    notice.value = "";
    filePreset.value = undefined;
    if (!configuring.value) context.value = {};
    clearTransient();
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
      !selectedReview.value &&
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
</script>
<template>
  <ChannelEditor
    v-if="filePreset && directory"
    :base="base"
    :directory="directory"
    :initial-preset="filePreset"
    file-only
    :catalog="data.config?.models ?? []"
    :personal="personal"
    @close="filePreset = undefined"
    @changed="applyDirectory"
    @saved="deploy"
  />
  <MagpieConnect
    v-if="connecting?.magpie && directory && gatewayHost?.available"
    :view="gatewayHost"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="connecting.catalog"
    @close="finish"
    @updated="updateHost"
    @changed="applyDirectory"
  />
  <ConnectProvider
    v-else-if="connecting && directory && gatewayHost?.available"
    :start="connecting.start"
    :view="gatewayHost"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="data.config?.models ?? connecting.catalog"
    @registered="emit('refresh')"
    @magpie="connecting = { ...connecting, magpie: true }"
    @close="finish"
    @updated="updateHost"
    @changed="applyDirectory"
    @refresh="finish"
  >
    <template #access="{ service }">
      <ServiceAccess
        :base="base"
        :directory="directory"
        :service="service"
        @close="finish"
        @issue="
          emit('changed');
          emit('issue', $event);
        "
      />
    </template>
  </ConnectProvider>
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
      :online="!readingManaged && !!gatewayHost?.available"
      :checking="readingManaged"
      :host-notice="
        readFailure || (openingGateway ? '正在读取受管 Host…' : gatewayNotice)
      "
      :published-models="data.config?.models.map((m) => m.modelId)"
      :catalog="data.config?.models ?? []"
      :legacy="legacy"
      :aliases="data.config?.models.flatMap((m) => m.aliases ?? []) ?? []"
      @changed="applyDirectory"
      @refresh="emit('refresh')"
      @magpie="openManaged()"
      @account="openManaged"
      @configure="deploy"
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
    <details v-if="reviews.length" class="owner-review" :open="!!selectedReview">
      <summary>{{ reviews.length }} 个实例的供给归属待确认</summary>
      <p>这些 Worker 单独展示，未计入实例供给。</p>
      <article v-for="[key, review] in reviews" :key="key">
        <strong>{{ review.host }} / {{ review.id }}</strong>
        <span>{{ review.conflict ? "供给归属冲突" : "归属读取失败" }}</span>
        <OwnerSamples :workers="review.workers" :data="data" />
      </article>
    </details>
    <p
      v-if="accounts && (inv.unassigned || data.sample?.unreadableCount)"
      class="llm-muted"
      role="status"
    >
      <span v-if="data.sample?.unreadableCount"
        >{{ data.sample.unreadableCount }} 条记录不可读。
      </span>
      <span v-if="inv.unassigned">
        {{ inv.unassigned }} 条记录缺少 Host 或实例身份，暂未计入账号。
      </span>
      <template v-if="tab === 'services' && inv.unassigned">
        若刚启动 Host，请等连接完成后再核对，无需重复添加。
        <button class="llm-text" :disabled="data.loading" @click="emit('refresh')">
          重新核对账号
        </button>
        <router-link to="/llm/scheduling">查看调度观测</router-link>
      </template>
    </p>
    <p v-if="readFailure" class="llm-warning">{{ readFailure }}下方保留现有观察。</p>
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
      @change="acceptSummary(file)"
    />
    <Configure
      v-if="configuring && !data.loading"
      :hosts="existing"
      :directory="directory"
      :catalog="data.config?.models.map((m) => m.modelId) ?? []"
      v-bind="context"
      :deployment="tab === 'services' ? 'remote' : context.deployment"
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
      <ResourceOverview
        v-if="tab === 'overview' || tab === 'models'"
        :tab="tab"
        :data="data"
        :inventory="inv"
        :directory="directory"
        :managed="managed"
        :totals="totals"
        :can-configure="!!snapshots"
        :manager="manager"
        @edit-models="edit = { type: 'models' }"
      />
      <template v-else>
        <ChannelInventory
          v-if="tab === 'services' && directory && snapshots"
          :managed="managed"
          :busy="readingManaged || !canConnect || data.loading"
          :failed="!!readFailure || (!!managed && !managed.available)"
          :strict="strict"
          :inventory="inv"
          :directory="directory"
          @connect="connect"
          @magpie="connect({}, true)"
          @create-file-service="filePreset = $event"
          @deploy="deploy"
          @adjust="manage = { action: 'configure', id: $event }"
        >
          <template v-if="personal" #access="{ service }">
            <ServiceAccess
              :base="base"
              :directory="directory"
              :service="service"
              @issue="emit('issue', $event)"
            />
          </template>
        </ChannelInventory>
        <p
          v-else-if="tab === 'services' && !directory && readingDefinitions"
          role="status"
        >
          正在读取服务…
        </p>
        <p
          v-else-if="tab === 'services' && !directory && !definitionFailure"
          class="llm-muted"
        >
          此部署未启用全局渠道定义。请在内置供给或远程 Host 查看已安装的服务。
        </p>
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
          v-if="accounts && (tab !== 'services' || !directory) && pane === 'hosts'"
          :data="data"
          :inventory="inv"
          :directory="directory"
          :managed-host="managed?.hostKey"
          :online-base="snapshots && !isPreview ? base : undefined"
          :approval-base="snapshots && (personal || strict) ? base : undefined"
          :configure="!!snapshots"
          @expand-sample="emit('expandSample')"
          @import-summary="file?.click()"
          @configure="(h, c) => start(h, c, undefined, 'remote')"
        />
        <Instances
          v-else-if="accounts && (tab !== 'services' || !directory)"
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
      </template>
      <details
        v-if="tab === 'overview' && inv.unassociated.length"
        class="registration-note"
      >
        <summary>
          未关联供给用户的登记 · {{ inv.unassociated.length }} 个 Worker
        </summary>
        <p>保留原登记供排查，不计入当前实例和模型供给。可在调度观测中核对连接状态。</p>
        <div v-for="worker in inv.unassociated" :key="worker.workerId">
          <span
            >{{ worker.workerProperties["llm.hostKey"] ?? "—" }} /
            {{ worker.workerProperties["llm.providerId"] ?? "—" }}</span
          >
          <code>{{ worker.workerId }}</code>
        </div>
      </details>
      <footer v-if="data.sample && !accounts" class="sample-note">
        {{ isPreview ? "演示数据" : "观察仅覆盖当前样本" }} · Worker 样本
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
            ? connect({
                channel: $event.channel,
                predecessor: $event.predecessor
              })
            : (manage = $event)
        "
        @supply="connect({ model: $event })"
        @configure="start"
        @forget="forgetHost"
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
.owner-review,
.registration-note {
  font-size: 13px;
  color: var(--rv-text-secondary);
  overflow-wrap: anywhere;
}
.owner-review {
  padding: 12px 16px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 10px;
}
.owner-review summary,
.registration-note summary {
  cursor: pointer;
}
.owner-review summary,
.owner-review strong {
  color: var(--rv-text);
  font-weight: 600;
}
.owner-review article,
.registration-note > div {
  padding: 8px 0;
  border-top: 1px solid var(--rv-border);
}
.owner-review span,
.registration-note code {
  margin-inline-start: 12px;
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
