<script setup lang="ts">
import { logoutBrowser } from "@/access-session";
import LoginMethods from "@/LoginMethods.vue";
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
import { RefreshRight, Warning } from "@element-plus/icons-vue";
import { workspaceNavigation } from "./navigation";
import { resetDemo } from "@/demo-directory";
import { canReconcileWallets, canUseConsole } from "@/access-policy";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { useThemeStore } from "@/stores/theme";
import ChatPage from "./chat/ChatPage.vue";
import { chatSessionKey } from "./chat/session";

import { provideKeys } from "./consumption/keys";
import KeyPanel from "./consumption/KeyPanel.vue";
import { captureTaskCaller, llmIdentity } from "./identity";
import Members from "./members/Members.vue";
import {
  executionSection,
  isDefinitionTab,
  pagePaths,
  resourceLink,
  resourceTab,
  resourceTabs
} from "./pages";
import { previewObservations } from "./preview";
import { demoKey } from "./preview/key";
import Guide from "./resources/Guide.vue";
import VideoGuide from "./resources/VideoGuide.vue";
import ModelCatalog from "./resources/ModelCatalog.vue";

import { provideReference } from "./reference/catalog";
import { qualifiedChannelsKey } from "./shared/context";
import "./shared/layout.css";
import { clock, createObservations, observationSource } from "./shared/observations";
import { useWorkspaceJourney } from "./shared/useWorkspaceJourney";
import "./shared/workspace.css";

import { supplyKey, type Declaration } from "./supply/summary";
import UsageView from "./usage/UsageWorkspace.vue";
import WorkspaceSidebar from "./WorkspaceSidebar.vue";
import CreditsBadge from "./shared/CreditsBadge.vue";
import WorkspaceTopbar from "./WorkspaceTopbar.vue";

const Providers = defineAsyncComponent(() => import("./resources/Resources.vue"));
const RemoteApprovalsView = defineAsyncComponent(
  () => import("./supply/RemoteApprovalsView.vue")
);
const Scheduling = defineAsyncComponent(
  () => import("./scheduling/SchedulingView.vue")
);
const Configuration = defineAsyncComponent(
  () => import("./configuration/ConfigurationView.vue")
);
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

const runtimeView = canUseConsole(identity, "runtime.view");
const canObserve = runtimeView || canUseConsole(identity, "projects.observe");
const agent = canUseConsole(identity, "chat.customers.view");
const canConfigure =
  canUseConsole(identity, "chat.use") && canUseConsole(identity, "projects.manage");
const manageCustomers = computed(
  () => canConfigure && !!catalog.value?.consumptionEnabled
);
const consoleTarget = !canUseConsole(identity, "console.view")
  ? undefined
  : canUseConsole(identity, "platform.use")
    ? "/"
    : runtimeView
      ? "/runtime/workers"
      : "/?view=projects";
const preview = __LLM_DEMO__ && runtime?.mode === "mock";
const manager = !!demo && preview && canUseConsole(identity, "demo.control");

const inspection = computed(() =>
  !canObserve
    ? undefined
    : runtime?.mode === "api"
      ? createObservations(observationSource(runtime, captureTaskCaller()), runtimeView)
      : preview && demo
        ? createObservations(previewObservations(demo.data.value), runtimeView)
        : undefined
);

provide(
  qualifiedChannelsKey,
  computed(() => !!catalog.value?.requireQualifiedChannels)
);

const groupsEnabled = computed(
  () => canConfigure && !!catalog.value?.consumptionEnabled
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

const links = computed(() =>
  workspaceNavigation(route, activeTab.value, {
    agent,
    observe: canObserve,
    runtimeView,
    configure: canConfigure,
    customers: manageCustomers.value,
    consumption: !!catalog.value?.consumptionEnabled,
    enroll: !!catalog.value?.canCreateMembers,
    groups: groupsEnabled.value,
    fixed: !!consumption.fixed,
    membersTab: tab.value === "consumer-grants"
  })
);
const current = computed(() => links.value.find((l) => l.current));
const view = computed(
  () =>
    current.value?.page ??
    (agent
      ? "customers"
      : canObserve && route.name === "providers"
        ? "providers"
        : "models")
);
const tracing = computed(
  () => view.value === "scheduling" && route.query.tab === "traces"
);
const title = computed(
  () =>
    current.value?.title ??
    (view.value === "providers" ? resourceTabs[activeTab.value] : "模型")
);

const consumption = provideKeys();
const {
  intent,
  guideSelection,
  pending,
  groupStart,
  enrollmentGroup,
  resumeIssue,
  openGroups,
  groupsSaved,
  play,
  chooseDraft,
  consumeIssue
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
        ? tab.value === "services"
          ? "services"
          : providerPane.value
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
async function logout() {
  try {
    if (!(await logoutBrowser())) return;
  } catch {
    window.alert("退出未确认，请重试");
    return;
  }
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
function switchApp(target = consoleTarget) {
  if (!target || !consoleTarget) return;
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
  window.location.assign(target);
}
function openWallet(userId: string, from: string, to: string) {
  if (canReconcileWallets(identity))
    switchApp("/?" + new URLSearchParams({ view: "reconciliation", userId, from, to }));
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
      :links="links"
      @close="drawer = false"
      @switch-app="switchApp()"
    />
    <div class="gateway-stage">
      <WorkspaceTopbar
        :drawer="drawer"
        :group="current?.group"
        :title="title"
        :preview="preview"
        :can-reset-demo="manager"
        :dark="theme.dark"
        :has-catalog="!!catalog"
        :consumption-enabled="!!catalog?.consumptionEnabled"
        :display-name="identity.displayName"
        @open-drawer="drawer = true"
        @reset-demo="resetDemo"
        @toggle-theme="theme.toggle"
        @logout="logout"
        ><LoginMethods :user-id="identity.userId" /><CreditsBadge
          v-if="!agent && catalog?.consumptionEnabled"
          :base="base"
          :epoch="session.creditEpoch.value"
          :page="view"
      /></WorkspaceTopbar>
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
          v-if="
            groupsEnabled &&
            ((view === 'providers' && activeTab === 'model-groups') ||
              view === 'members')
          "
          class="resource-views channel-views"
          aria-label="用户与授权"
        >
          <router-link
            :to="resourceLink('model-groups')"
            :aria-current="
              view === 'providers' && tab === 'model-groups' ? 'page' : undefined
            "
            >{{ consumption.fixed ? "消费组" : "用户组" }}</router-link
          >
          <router-link
            :to="resourceLink('consumer-grants')"
            :aria-current="tab === 'consumer-grants' ? 'page' : undefined"
            >{{ consumption.fixed ? "成员授权" : "成员分组" }}</router-link
          >
          <router-link
            v-if="catalog?.canCreateMembers"
            :to="pagePaths.members"
            :aria-current="view === 'members' ? 'page' : undefined"
          >
            成员管理</router-link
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
            >{{ session.catalogError.value
            }}<button class="llm-button" @click="session.load(true)">
              重试
            </button></template
          >
        </section>
        <KeyPanel
          v-else-if="view === 'keys'"
          :intent="intent"
          :base="base"
          :resume-issue="resumeIssue"
          @consumed="consumeIssue"
        />
        <template v-else-if="view === 'providers' && activeTab === 'model-groups'">
          <component
            :is="consumption.fixed ? consumption.fixed.editor : GroupManagement"
            v-if="groupsEnabled"
            :key="tab"
            :members="tab === 'consumer-grants'"
            :base="base"
            :catalog="catalog"
            :start="groupStart"
            @consumed="groupStart = undefined"
            @saved="groupsSaved"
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
          :platform="canUseConsole(identity, 'platform.manage')"
        />
        <Members
          v-else-if="view === 'members'"
          :key="String(route.query.agentId ?? '')"
          :base="base"
          :manage-agents="manageCustomers"
          :initial-group="enrollmentGroup"
          :catalog="catalog"
          :can-grant="groupsEnabled"
          @grant="openGroups({ user: $event })"
        />
        <ChatPage v-else-if="view === 'chat'" :base="base" :mock="demo?.controls" />
        <UsageView
          v-else-if="view === 'usage' || tracing"
          :key="tracing ? 'traces' : 'usage'"
          :keys="consumption.keys.value"
          :tracing="tracing"
          :wallet="!!consoleTarget && canReconcileWallets(identity)"
          :admin="canConfigure"
          :preview="preview"
          :consumption="catalog.consumptionEnabled"
          :observe="canObserve"
          :runtime-view="runtimeView"
          :base="base"
          :models="catalog.models.filter((m) => !catalog?.videoModels?.includes(m))"
          :video-models="catalog.videoModels"
          :video-enabled="catalog.videoEnabled"
          @wallet="openWallet"
        />
        <VideoGuide
          v-else-if="
            view === 'guide' &&
            typeof route.query.model === 'string' &&
            catalog.videoModels?.includes(route.query.model)
          "
          :base="base"
          :catalog="catalog"
          :model="route.query.model"
        />
        <Guide
          v-else-if="view === 'guide'"
          :initial-selection="guideSelection"
          :base="base"
          :catalog="catalog"
        />
        <template v-else>
          <header v-if="view !== 'models'" class="llm-heading">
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
              aria-label="模型服务视图"
            >
              <router-link
                v-if="canConfigure"
                :to="resourceLink('services')"
                :aria-current="tab === 'services' ? 'page' : undefined"
                >服务概览</router-link
              >
              <router-link
                :to="resourceLink('instances')"
                :aria-current="
                  tab !== 'services' && providerPane === 'instances'
                    ? 'page'
                    : undefined
                "
              >
                内置供给
              </router-link>
              <router-link
                :to="resourceLink('hosts')"
                :aria-current="
                  tab !== 'services' && providerPane === 'hosts' ? 'page' : undefined
                "
              >
                远程 Host
              </router-link>
            </nav>
            <h2 v-else>
              {{
                view === "providers"
                  ? title
                  : view === "scheduling"
                    ? "调度详情"
                    : "应用配置"
              }}
            </h2>
            <div class="llm-tools">
              <span v-if="readAt" :title="readAt">观测于 {{ clock(readAt) }}</span>
              <button class="llm-button" :disabled="data?.loading" @click="observe">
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
            :manage="canConfigure"
            :observe="canObserve"
            :config="data?.config"
            :sample="data?.sample"
            :base="base"
            @refresh="session.load(true)"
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
