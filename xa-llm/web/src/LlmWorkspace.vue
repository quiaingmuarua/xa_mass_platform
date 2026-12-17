<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch, watchEffect } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElDrawer } from "element-plus";
import {
  User,
  Histogram,
  ChatLineRound,
  Cpu,
  DataLine,
  RefreshRight,
  SetUp,
  Warning,
  Menu,
  Moon,
  Sunny,
  SwitchButton,
  Box,
  Reading
} from "@element-plus/icons-vue";
import AppSwitch from "@/layouts/AppSwitch.vue";
import { canUseConsole } from "@/access-policy";
import { llmIdentity, captureTaskCaller } from "./identity";
import { pagePaths } from "./pages";
import Members from "./members/Members.vue";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { useThemeStore } from "@/stores/theme";
import { chatSessionKey } from "./chat/session";
import UsageView from "./usage/UsageView.vue";
import ChatPage from "./chat/ChatPage.vue";
import ModelCatalog from "./resources/ModelCatalog.vue";
import Providers from "./resources/ModelResources.vue";
import Guide from "./resources/Guide.vue";
import Scheduling from "./scheduling/SchedulingView.vue";
import Configuration from "./configuration/ConfigurationView.vue";
import { clock, createObservations, observationSource } from "./shared/observations";
import "./shared/workspace.css";
import "./shared/layout.css";
import { previewObservations } from "./preview";

const route = useRoute();
const router = useRouter();
const session = inject(chatSessionKey)!;
const { availability, catalog } = session;
const runtime = inject(runtimeViewerConfigKey, undefined);
const identity = llmIdentity.requireCurrent();
const theme = useThemeStore();
const canObserve = canUseConsole(identity, "runtime.view");
const consoleTarget = !canUseConsole(identity, "console.view")
  ? undefined
  : canUseConsole(identity, "platform.use")
    ? "/"
    : "/runtime/workers";
const preview =
  import.meta.env.DEV &&
  import.meta.env.MODE === "llm-preview" &&
  runtime?.mode === "mock";
const inspection = !canObserve
  ? undefined
  : runtime?.mode === "api"
    ? createObservations(observationSource(runtime, captureTaskCaller()))
    : import.meta.env.DEV && preview
      ? createObservations(previewObservations())
      : undefined;
const pages = [
  { id: "models", title: "模型", icon: Box, group: "Gateway" },
  { id: "providers", title: "Providers", icon: Cpu, restricted: true },
  { id: "chat", title: "Playground", icon: ChatLineRound },
  { id: "usage", title: "使用情况", icon: Histogram, group: "Activity" },
  { id: "guide", title: "接入指南", icon: Reading, group: "Developer" },
  { id: "members", title: "成员开通", icon: User, group: "Management" },
  {
    id: "scheduling",
    title: "调度观测",
    icon: DataLine,
    group: "System",
    restricted: true
  },
  { id: "configuration", title: "配置观测", icon: SetUp, restricted: true }
] as const;
const visible = computed(() =>
  pages.filter(
    (p) =>
      (!("restricted" in p) || canObserve) &&
      (p.id !== "members" || catalog.value?.canCreateMembers)
  )
);
const page = computed(() => visible.value.find((p) => p.id === route.name) ?? pages[0]);
const view = computed(() => page.value.id);
const drawer = ref(false);
const data = computed(() => inspection?.state.value);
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
function changeModel(model: string) {
  if (!catalog.value?.playgroundModels.includes(model)) return;
  const c = session.current.value;
  if (c.model !== model && c.turns.at(-1)?.status === "streaming") session.create();
  session.current.value.model = model;
  void router.push(pagePaths.chat);
}
function observe() {
  const id = view.value;
  if (
    availability.value !== "enabled" ||
    id === "chat" ||
    id === "usage" ||
    id === "members" ||
    id === "guide"
  )
    inspection?.clear();
  else if (inspection) void inspection.refresh(id);
}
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
  document.title = page.value.title + " · XA LLM";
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
watch([view, availability], observe, { immediate: true });
onBeforeUnmount(() => inspection?.clear());
void session.load();
</script>

<template>
  <div class="gateway">
    <component
      :is="drawer ? ElDrawer : 'aside'"
      v-bind="
        drawer
          ? {
              modelValue: true,
              direction: 'ltr',
              size: '242px',
              withHeader: false,
              title: 'XA LLM 导航'
            }
          : {}
      "
      class="gateway-side"
      @update:model-value="drawer = false"
    >
      <AppSwitch llm :target="consoleTarget" @switch="switchApp" />
      <nav aria-label="XA LLM 导航">
        <template v-for="item in visible" :key="item.id">
          <span v-if="'group' in item">{{ item.group }}</span>
          <router-link
            :to="pagePaths[item.id]"
            :aria-current="view === item.id ? 'page' : undefined"
            :class="{ selected: view === item.id }"
            @click="drawer = false"
          >
            <component :is="item.icon" />{{ item.title }}
          </router-link>
        </template>
      </nav>
    </component>
    <div class="gateway-stage">
      <header class="gateway-bar">
        <button
          class="gateway-menu"
          aria-label="打开导航"
          :aria-expanded="drawer"
          @click="drawer = true"
        >
          <Menu />
        </button>
        <h1>{{ page.title }}</h1>
        <span v-if="preview" class="gateway-mock">本地预览</span>
        <span class="gateway-spacer"></span>
        <button
          :aria-label="theme.dark ? '切换到浅色' : '切换到深色'"
          @click="theme.toggle"
        >
          <Sunny v-if="theme.dark" /><Moon v-else />
        </button>
        <span class="gateway-person"
          ><b>{{ identity.displayName.slice(0, 1).toUpperCase() }}</b
          ><span>{{ identity.displayName }}</span></span
        >
        <button aria-label="退出登录" @click="logout"><SwitchButton /></button>
      </header>
      <main
        class="llm"
        :class="{ 'llm-chat': view === 'chat' && availability === 'enabled' }"
      >
        <section
          v-if="availability !== 'enabled' || !catalog"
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
        <Members v-else-if="view === 'members'" :base="base" :catalog="catalog" />
        <ChatPage v-else-if="view === 'chat'" />
        <UsageView
          v-else-if="view === 'usage'"
          :admin="identity.role === 'admin'"
          :preview="preview"
          :base="base"
          :models="catalog.models"
        />
        <Guide v-else-if="view === 'guide'" :base="base" :catalog="catalog" />
        <template v-else>
          <header class="llm-heading">
            <h2>
              {{
                view === "models"
                  ? "模型目录"
                  : view === "providers"
                    ? "模型供给"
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
            :config="data?.config"
            :sample="data?.sample"
            :base="base"
            @use="changeModel"
          />
          <Providers v-else-if="view === 'providers' && data" :data="data" />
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
          <div v-else class="llm-panel llm-empty">
            {{ data?.loading ? "正在读取应用声明…" : "应用声明不可用" }}
          </div>
        </template>
      </main>
    </div>
  </div>
</template>
