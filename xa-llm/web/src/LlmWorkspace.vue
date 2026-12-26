<script setup lang="ts">
import {
  computed,
  defineAsyncComponent,
  inject,
  onBeforeUnmount,
  provide,
  ref,
  shallowRef,
  watch,
  watchEffect
} from "vue";
import { useRoute, useRouter } from "vue-router";
import "element-plus/es/components/dialog/style/css";
import { ElDialog } from "element-plus";
import {
  Box,
  ChatLineRound,
  Cpu,
  DataLine,
  Histogram,
  Key,
  Reading,
  RefreshRight,
  OfficeBuilding,
  SetUp,
  User,
  Warning
} from "@element-plus/icons-vue";
import { canUseConsole } from "@/access-policy";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { useThemeStore } from "@/stores/theme";
import ChatPage from "./chat/ChatPage.vue";
import { chatSessionKey } from "./chat/session";
import Configuration from "./configuration/ConfigurationView.vue";
import { provideKeys } from "./consumption/keys";
import KeyPanel from "./consumption/KeyPanel.vue";
import { captureTaskCaller, llmIdentity } from "./identity";
import Members from "./members/Members.vue";
import {
  customerTab,
  customerTabs,
  executionSection,
  executionSections,
  isDefinitionTab,
  pagePaths,
  resourceLink,
  resourceTab,
  resourceTabs
} from "./pages";
import { previewObservations } from "./preview";
import { demoKey } from "./preview/key";
import Guide from "./resources/Guide.vue";
import ModelCatalog from "./resources/ModelCatalog.vue";
import Providers from "./resources/Resources.vue";
import Scheduling from "./scheduling/SchedulingView.vue";
import { provideReference } from "./reference/catalog";
import { qualifiedChannelsKey } from "./shared/context";
import "./shared/layout.css";
import { clock, createObservations, observationSource } from "./shared/observations";
import { useWorkspaceJourney } from "./shared/useWorkspaceJourney";
import "./shared/workspace.css";
import RemoteApprovalsView from "./supply/RemoteApprovalsView.vue";
import { supplyKey, type Declaration } from "./supply/summary";
import UsageView from "./usage/UsageWorkspace.vue";
import WorkspaceSidebar, { type WorkspaceNavItem } from "./WorkspaceSidebar.vue";
import WorkspaceTopbar from "./WorkspaceTopbar.vue";

const GroupManagement = defineAsyncComponent(
  () => import("./consumption/GroupManagement.vue")
);
const AgentManagement = defineAsyncComponent(() => import("./members/Agents.vue"));
const CustomerUsage = defineAsyncComponent(() => import("./usage/Customers.vue"));

const demo = inject(demoKey, null);
const route = useRoute();
const router = useRouter();
const session = inject(chatSessionKey)!;
const { availability, catalog } = session;
const runtime = inject(runtimeViewerConfigKey, undefined);
const identity = llmIdentity.requireCurrent();
const theme = useThemeStore();

const canObserve = canUseConsole(identity, "runtime.view");
const agent = canUseConsole(identity, "chat.customers.view");
const manageCustomers = computed(
  () =>
    identity.role === "admin" &&
    canUseConsole(identity, "users.manage") &&
    !!catalog.value?.consumptionEnabled
);
const canConfigure =
  canObserve && canUseConsole(identity, "chat.use") && identity.role === "admin";
const consoleTarget = !canUseConsole(identity, "console.view")
  ? undefined
  : canUseConsole(identity, "platform.use")
    ? "/"
    : "/runtime/workers";
const preview = __LLM_DEMO__ && runtime?.mode === "mock";
const manager = !!demo && preview && identity.role === "admin";
const canResetDemo =
  manager || (preview && ["first", "guide"].includes(identity.userId));

const inspection = computed(() =>
  !canObserve
    ? undefined
    : runtime?.mode === "api"
      ? createObservations(observationSource(runtime, captureTaskCaller()))
      : preview && demo
        ? createObservations(previewObservations(demo.data.value))
        : undefined
);

provide(
  qualifiedChannelsKey,
  computed(() => !!catalog.value?.requireQualifiedChannels)
);

const groupsEnabled = computed(
  () =>
    canConfigure &&
    (manager || canUseConsole(identity, "users.manage")) &&
    !!catalog.value?.consumptionEnabled
);
const tab = computed(() => resourceTab(route.query.tab));
const channelPolicy = computed(
  () =>
    tab.value === "consumer-grants" ||
    tab.value === "remote-approvals" ||
    tab.value === "model-groups"
);
const activeTab = computed(() =>
  groupsEnabled.value && tab.value === "consumer-grants"
    ? "model-groups"
    : channelPolicy.value && tab.value !== "model-groups"
      ? "api-providers"
      : tab.value === "model-providers"
        ? "actual-models"
        : tab.value
);
const section = computed(() =>
  canObserve && route.name === "providers" ? executionSection(tab.value) : undefined
);

const declarations = shallowRef<Declaration[]>([]);
const discarded = ref("");
if (canConfigure) provide(supplyKey, declarations);

const pages = [
  { id: "models", title: "模型", icon: Box, group: "工作台" },
  { id: "chat", title: "Playground", icon: ChatLineRound },
  { id: "usage", title: "使用情况", icon: Histogram, group: "使用与接入" },
  { id: "customers", title: "客户消费", icon: Histogram },
  { id: "keys", title: "个人 API Key", icon: Key },
  { id: "guide", title: "接入指南", icon: Reading },
  { id: "providers", title: "资源管理", icon: Cpu, restricted: true },
  {
    id: "scheduling",
    title: "调度观测",
    icon: DataLine,
    group: "运行观测",
    restricted: true
  },
  { id: "configuration", title: "配置观测", icon: SetUp, restricted: true },
  { id: "members", title: "成员管理", icon: User, group: "管理" },
  { id: "agents", title: "代理商管理", icon: OfficeBuilding }
] as const satisfies readonly WorkspaceNavItem[];
const visible = computed(() =>
  pages.filter((p) =>
    agent
      ? p.id === "customers"
      : (!("restricted" in p) || canObserve) &&
        (!(p.id === "agents" || p.id === "customers") || manageCustomers.value) &&
        (p.id !== "keys" || catalog.value?.consumptionEnabled) &&
        (p.id !== "members" || catalog.value?.canCreateMembers)
  )
);
const page = computed(
  () => visible.value.find((p) => p.id === route.name) ?? visible.value[0]
);
const view = computed(() => page.value.id);
const tracing = computed(
  () => view.value === "scheduling" && route.query.tab === "traces"
);
const title = computed(() =>
  view.value === "customers" && agent
    ? customerTabs[customerTab(route.query.tab)]
    : tracing.value
      ? "调用追踪"
      : section.value
        ? executionSections[section.value]
        : view.value === "providers"
          ? resourceTabs[activeTab.value]
          : page.value.title
);

const consumption = provideKeys();
const {
  intent,
  guideSelection,
  pending,
  seed,
  groupStart,
  resumeIssue,
  openGroups,
  groupsSaved,
  play,
  chooseDraft,
  issue,
  consumeKeySeed,
  resetJourney
} = useWorkspaceJourney({
  userId: identity.userId,
  session,
  consumption,
  groupsEnabled,
  tab,
  view
});

const drawer = ref(false);
const data = computed(() => inspection.value?.state.value);
const main = ref<HTMLElement>();
const providerPane = ref<"instances" | "hosts">("instances");
const positions = new Map<string, number>();
const listPage = computed(() =>
  view.value === "models"
    ? "models"
    : view.value === "providers"
      ? section.value === "instances"
        ? providerPane.value
        : activeTab.value
      : ""
);
watch(listPage, (next, prev) => {
  if (prev && main.value) positions.set(prev, main.value.scrollTop);
  if (next)
    requestAnimationFrame(() => {
      if (listPage.value === next && main.value)
        main.value.scrollTop = positions.get(next) ?? 0;
    });
});

function resetFilters() {
  resetJourney();
  providerPane.value = "instances";
  positions.clear();
}

function resetDemo(empty = false) {
  if (
    !demo ||
    !manager ||
    !window.confirm("重置演示数据会清空本页的会话、配置改动及模拟调用。继续吗？")
  )
    return;
  declarations.value = [];
  resetFilters();
  demo.reset(empty);
  session.reset();
  void router.replace(resourceLink("overview"));
}

function resetConsumer() {
  if (!demo || !confirm("重置当前体验账号的模拟 Key、会话和调用记录？")) return;
  demo.resetConsumer(identity.userId);
  session.reset();
  resetFilters();
  void router.replace(pagePaths.models);
}

const readAt = computed(
  () =>
    data.value?.pool?.observedAt ??
    data.value?.sample?.generatedAt ??
    data.value?.bindings?.readAt
);
const base = new URL(
  (runtime?.apiBaseUrl ?? "/api").replace(/\/$/, "") + "/v1/llm",
  window.location.origin
).href;
provideReference(base);
function changeModel(model: string, keyId?: string, channel?: string) {
  if (!catalog.value?.playgroundModels.includes(model)) return;
  play({ model, keyId, channel });
}
const browsingDefinitions = computed(
  () => view.value === "providers" && isDefinitionTab(tab.value)
);
function observe() {
  const id = view.value;
  if (
    availability.value !== "enabled" ||
    id === "chat" ||
    id === "keys" ||
    (id === "providers" && channelPolicy.value) ||
    id === "usage" ||
    tracing.value ||
    id === "members" ||
    id === "agents" ||
    id === "customers" ||
    id === "guide"
  )
    inspection.value?.clear();
  else if (inspection.value)
    void inspection.value.refresh(
      browsingDefinitions.value ? "definitions" : id,
      !browsingDefinitions.value && canConfigure && id === "providers"
    );
}
watch(
  () => [view.value, data.value?.config, demo?.data.value] as const,
  ([currentView, config]) => {
    if (!canConfigure || currentView !== "providers" || browsingDefinitions.value)
      return;
    const local =
      demo?.supplies() ?? (config?.builtInSupply ? [config.builtInSupply] : []);
    const conflict = declarations.value.find(
      (s) => s.importedAt && local.some((h) => h.hostKey === s.hostKey)
    );
    if (conflict) discarded.value = conflict.hostKey;
    const offline = declarations.value.filter(
      (s) => s.importedAt && !local.some((h) => h.hostKey === s.hostKey)
    );
    declarations.value = [...local, ...offline];
  },
  { immediate: true }
);
function logout() {
  llmIdentity.logout();
  void router.replace({ name: "login" });
}
watch(
  () => route.fullPath,
  () => {
    drawer.value = false;
  }
);
watchEffect(() => {
  document.title = title.value + " · XA LLM";
  if (
    availability.value === "enabled" &&
    route.name !== view.value &&
    route.name !== "login"
  )
    void router.replace(pagePaths.models);
});
function warnExit(event: BeforeUnloadEvent) {
  if (session.conversations.value.some((c) => c.draft || c.turns.length)) {
    event.preventDefault();
    event.returnValue = true;
  }
}
window.addEventListener("beforeunload", warnExit);
onBeforeUnmount(() => window.removeEventListener("beforeunload", warnExit));
function switchApp() {
  if (!consoleTarget) return;
  const conversations = session.conversations.value;
  const streaming = conversations.some((c) =>
    c.turns.some((t) => t.status === "streaming")
  );
  if (
    conversations.some((c) => c.draft || c.turns.length) &&
    !window.confirm(
      streaming
        ? "切换会停止正在生成的回复并清空本页对话和草稿。继续切换？"
        : "切换会清空本页对话和草稿。继续切换？"
    )
  )
    return;
  window.removeEventListener("beforeunload", warnExit);
  session.dispose();
  window.location.assign(consoleTarget);
}
watch(inspection, (_, previous) => {
  previous?.clear();
  if (view.value === "providers") observe();
  if (!agent) void session.load(true, view.value === "providers");
});
watch([view, availability, channelPolicy, browsingDefinitions, tracing], observe, {
  immediate: true
});
onBeforeUnmount(() => inspection.value?.clear());
if (!agent) void session.load();
</script>

<template>
  <ElDialog
    v-if="pending"
    title="保留原会话，切换到新会话"
    width="min(460px,94vw)"
    :model-value="true"
    @close="pending = undefined"
  >
    <p>
      当前会话有未发送的草稿。切换到
      {{ pending.model }}
      后，原消息和草稿会留在原会话。复制只带入草稿，不会自动发送。
    </p>
    <template #footer
      ><div class="detail-actions">
        <button class="llm-text" @click="pending = undefined">取消</button
        ><button class="llm-button" @click="chooseDraft(true)">复制草稿到新会话</button
        ><button class="solid-action" @click="chooseDraft(false)">开始空白会话</button>
      </div></template
    >
  </ElDialog>
  <div class="gateway">
    <WorkspaceSidebar
      :drawer="drawer"
      :console-target="consoleTarget"
      :visible="visible"
      :tracing="tracing"
      :groups-enabled="groupsEnabled"
      :can-create-members="!!catalog?.canCreateMembers"
      :can-configure="canConfigure"
      :agent="agent"
      :view="view"
      :active-tab="activeTab"
      :section="section"
      :provider-pane="providerPane"
      @close="drawer = false"
      @switch-app="switchApp"
    />
    <div class="gateway-stage">
      <WorkspaceTopbar
        :drawer="drawer"
        :view="view"
        :section="section"
        :active-tab="activeTab"
        :title="title"
        :preview="preview"
        :can-reset-demo="canResetDemo"
        :dark="theme.dark"
        :has-catalog="!!catalog"
        :consumption-enabled="!!catalog?.consumptionEnabled"
        :display-name="identity.displayName"
        @open-drawer="drawer = true"
        @reset-demo="manager ? resetDemo() : resetConsumer()"
        @toggle-theme="theme.toggle"
        @logout="logout"
      />
      <main
        ref="main"
        class="llm"
        :class="{
          'llm-chat': view === 'chat' && availability === 'enabled',
          'execution-page': section
        }"
      >
        <nav
          v-if="
            view === 'providers' &&
            canConfigure &&
            activeTab === 'api-providers' &&
            availability === 'enabled' &&
            catalog
          "
          class="resource-views channel-views"
          aria-label="API 渠道视图"
        >
          <router-link
            :to="resourceLink('api-providers')"
            :aria-current="tab === 'api-providers' ? 'page' : undefined"
            >渠道定义</router-link
          >
          <router-link
            :to="resourceLink('remote-approvals')"
            :aria-current="tab === 'remote-approvals' ? 'page' : undefined"
            >远程渠道审批</router-link
          >
        </nav>
        <nav
          v-if="groupsEnabled && view === 'providers' && activeTab === 'model-groups'"
          class="resource-views channel-views"
          aria-label="用户组视图"
        >
          <router-link
            :to="resourceLink('model-groups')"
            :aria-current="tab === 'model-groups' ? 'page' : undefined"
            >分组管理</router-link
          >
          <router-link
            :to="resourceLink('consumer-grants')"
            :aria-current="tab === 'consumer-grants' ? 'page' : undefined"
            >成员分组</router-link
          >
        </nav>
        <CustomerUsage v-if="view === 'customers'" :base="base" :admin="!agent" />
        <section
          v-else-if="availability !== 'enabled' || !catalog"
          class="llm-panel llm-notice"
          role="status"
        >
          <template v-if="availability === 'loading'">正在读取模型目录…</template>
          <template v-else-if="availability === 'disabled'"
            >此实例未启用 XA LLM。</template
          >
          <template v-else
            >暂时无法读取模型目录。<button
              class="llm-button"
              @click="session.load(true)"
            >
              重试
            </button></template
          >
        </section>
        <KeyPanel
          v-else-if="view === 'keys'"
          :seed="seed"
          :intent="intent"
          :base="base"
          :resume-issue="resumeIssue"
          @consumed="consumeKeySeed"
        />
        <template v-else-if="view === 'providers' && activeTab === 'model-groups'">
          <GroupManagement
            v-if="groupsEnabled"
            :key="tab"
            :members="tab === 'consumer-grants'"
            :base="base"
            :catalog="catalog"
            :start="groupStart"
            @consumed="groupStart = undefined"
            @saved="groupsSaved"
            @issue="issue"
          />
          <p v-else class="llm-panel llm-empty">当前账号未开放分组管理。</p>
        </template>
        <template v-else-if="view === 'providers' && tab === 'consumer-grants'"
          ><p class="llm-panel llm-empty" role="status">
            {{
              catalog.consumptionEnabled
                ? "当前账号未开放分组管理。"
                : "启用个人 API Key 模式后，才可管理成员分组。"
            }}
          </p></template
        >
        <template v-else-if="view === 'providers' && tab === 'remote-approvals'">
          <RemoteApprovalsView
            v-if="
              canConfigure &&
              (catalog.consumptionEnabled || catalog.requireQualifiedChannels)
            "
            :base="base"
          />
          <p v-else-if="canConfigure" class="llm-panel llm-empty" role="status">
            当前部署尚未配置推理。启用个人 API Key 模式后可管理分组与审批。
          </p>
          <p v-else>当前账号未开放消费管理。</p>
        </template>
        <AgentManagement
          v-else-if="view === 'agents'"
          :base="base"
          :can-enroll="!!catalog.canCreateMembers"
        />
        <Members
          v-else-if="view === 'members'"
          :key="String(route.query.agentId ?? '')"
          :base="base"
          :manage-agents="manageCustomers"
          :catalog="catalog"
          :can-grant="groupsEnabled"
          @grant="openGroups({ user: $event })"
        />
        <ChatPage v-else-if="view === 'chat'" :base="base" :mock="demo?.controls" />
        <UsageView
          v-else-if="view === 'usage' || tracing"
          :key="tracing ? 'traces' : 'usage'"
          :tracing="tracing"
          :admin="identity.role === 'admin'"
          :preview="preview"
          :consumption="catalog.consumptionEnabled"
          :observe="canObserve"
          :base="base"
          :models="catalog.models"
        />
        <Guide
          v-else-if="view === 'guide'"
          :initial-selection="guideSelection"
          :base="base"
          :catalog="catalog"
        />
        <template v-else>
          <header class="llm-heading">
            <div v-if="section === 'overview'" class="llm-inline">
              <h2>{{ tab === "models" ? "模型供给" : "运行概况" }}</h2>
              <router-link v-if="tab === 'models'" :to="resourceLink('overview')"
                >返回总览</router-link
              >
              <router-link v-else :to="resourceLink('models')"
                >全部模型供给</router-link
              >
            </div>
            <nav
              v-else-if="section === 'instances'"
              class="resource-views"
              aria-label="Provider 管理视图"
            >
              <router-link
                :to="resourceLink('instances')"
                :aria-current="providerPane === 'instances' ? 'page' : undefined"
              >
                内置供给
              </router-link>
              <router-link
                :to="resourceLink('hosts')"
                :aria-current="providerPane === 'hosts' ? 'page' : undefined"
              >
                远程 Host
              </router-link>
            </nav>
            <h2 v-else>
              {{
                view === "models"
                  ? "模型目录"
                  : view === "providers"
                    ? title
                    : view === "scheduling"
                      ? "调度详情"
                      : "应用配置"
              }}
            </h2>
            <div class="llm-tools">
              <span v-if="readAt" :title="readAt">观测于 {{ clock(readAt) }}</span>
              <button
                class="llm-button"
                :disabled="data?.loading"
                @click="view === 'models' ? session.load(true) : observe()"
              >
                <RefreshRight />{{ data?.loading ? "读取中" : "刷新" }}
              </button>
            </div>
          </header>
          <div v-if="data?.errors.length" role="alert" class="llm-warning">
            <Warning />{{ data.errors.join("、") }}暂时不可用。可刷新重试。
          </div>
          <ModelCatalog
            v-if="view === 'models'"
            :catalog="catalog"
            :observe="canObserve"
            :config="data?.config"
            :sample="data?.sample"
            :base="base"
            @use="changeModel"
          />
          <p v-if="discarded && view === 'providers'" class="llm-warning" role="alert">
            已移除与当前内置声明重名的远程对照 {{ discarded }}，请核对 Host
            身份。<button class="llm-text" @click="discarded = ''">知道了</button>
          </p>
          <Providers
            v-if="view === 'providers' && data"
            :personal="!!catalog.consumptionEnabled"
            :data="data"
            :manager="manager"
            :base="base"
            @pane="providerPane = $event"
            @issue="issue"
            @empty="resetDemo(true)"
            @refresh="observe"
            @expand-sample="inspection?.refresh('providers', canConfigure, 1000)"
            @changed="session.load(true, true)"
          />
          <Scheduling
            v-else-if="view === 'scheduling' && data?.config"
            :key="data.config.poolName"
            :can-view-dimensions="canUseConsole(identity, 'platform.use')"
            :data="data"
            :config="data.config"
          />
          <Configuration
            v-else-if="view === 'configuration' && data?.config"
            :data="data"
            :config="data.config"
            :catalog="catalog"
          />
          <div v-else-if="view !== 'models'" class="llm-panel llm-empty">
            {{ data?.loading ? "正在读取应用声明…" : "应用声明不可用" }}
          </div>
        </template>
      </main>
    </div>
  </div>
</template>
