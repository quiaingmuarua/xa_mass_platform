<script setup lang="ts">
import { computed, inject, onBeforeUnmount, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ChatLineRound,
  Cpu,
  DataLine,
  RefreshRight,
  SetUp,
  Warning
} from "@element-plus/icons-vue";
import { canUseConsole } from "@/access-policy";
import { consoleIdentity, captureTaskCaller } from "@/console-identity";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { chatSessionKey } from "./chat/session";
import ChatPage from "./chat/ChatPage.vue";
import Resources from "./resources/ModelResources.vue";
import Scheduling from "./scheduling/SchedulingView.vue";
import Configuration from "./configuration/ConfigurationView.vue";
import {
  clock,
  createObservations,
  observationSource,
  type ObservationView
} from "./shared/observations";
import "./shared/workspace.css";

const route = useRoute();
const router = useRouter();
const session = inject(chatSessionKey)!;
const { availability, catalog } = session;
const runtime = inject(runtimeViewerConfigKey, undefined);
const canObserve = canUseConsole(consoleIdentity.requireCurrent(), "runtime.view");
const inspection =
  canObserve && runtime?.mode === "api"
    ? createObservations(observationSource(runtime, captureTaskCaller()))
    : undefined;
const tabs = [
  { id: "resources", title: "模型资源", icon: Cpu },
  { id: "scheduling", title: "调度观测", icon: DataLine, restricted: true },
  { id: "configuration", title: "配置观测", icon: SetUp, restricted: true },
  { id: "chat", title: "Playground", icon: ChatLineRound }
].filter((t) => !t.restricted || canObserve);
const view = computed(
  () =>
    (tabs.find((t) => t.id === route.query.view)?.id ?? "resources") as
      | ObservationView
      | "chat"
);
const data = computed(() => inspection?.state.value);
const readAt = computed(
  () =>
    data.value?.pool?.observedAt ??
    data.value?.sample?.generatedAt ??
    data.value?.bindings?.readAt
);
function changeModel(model: string) {
  if (!catalog.value?.playgroundModels.includes(model)) return;
  session.current.value.model = model;
  void router.push({ path: "/llm", query: { view: "chat" } });
}
function refresh() {
  if (inspection && view.value !== "chat") void inspection.refresh(view.value);
  else void session.load(true);
}
watch(
  () => route.query.view,
  (raw) => {
    if (raw !== undefined && !tabs.some((t) => t.id === raw && raw !== "resources"))
      void router.replace({ path: "/llm" });
  },
  { immediate: true }
);
watch(
  [view, availability],
  ([tab, status]) => {
    if (tab === "chat" || status !== "enabled") inspection?.clear();
    else if (inspection) void inspection.refresh(tab);
  },
  { immediate: true }
);
onBeforeUnmount(() => inspection?.clear());
void session.load();
</script>

<template>
  <section class="llm" aria-label="XA LLM">
    <nav class="llm-tabs" aria-label="XA LLM 工作区">
      <router-link
        v-for="tab in tabs"
        :key="tab.id"
        :to="{ path: '/llm', query: tab.id === 'resources' ? {} : { view: tab.id } }"
        :aria-current="view === tab.id ? 'page' : undefined"
        :class="{ selected: view === tab.id }"
      >
        <component :is="tab.icon" />{{ tab.title }}
      </router-link>
    </nav>
    <section v-if="availability !== 'enabled' || !catalog" class="llm-panel llm-notice">
      <template v-if="availability === 'loading'">正在读取模型目录…</template>
      <template v-else-if="availability === 'disabled'"
        >此实例未启用 XA LLM，或当前用户无权访问。</template
      >
      <template v-else
        >暂时无法读取模型目录。<button class="llm-button" @click="session.load(true)">
          重试
        </button></template
      >
    </section>
    <ChatPage v-else-if="view === 'chat'" />
    <template v-else>
      <header class="llm-heading">
        <h1>{{ tabs.find((t) => t.id === view)?.title }}</h1>
        <div class="llm-tools">
          <span v-if="readAt" :title="readAt">观测于 {{ clock(readAt) }}</span>
          <button class="llm-button" :disabled="data?.loading" @click="refresh">
            <RefreshRight />{{ data?.loading ? "读取中" : "刷新" }}
          </button>
        </div>
      </header>
      <div v-if="data?.errors.length" role="alert" class="llm-warning">
        <Warning />{{ data.errors.join("、") }}暂时不可用。可刷新重试。
      </div>
      <Resources
        v-if="view === 'resources'"
        :catalog="catalog"
        :data="data"
        @use="changeModel"
      />
      <Scheduling
        v-else-if="view === 'scheduling' && data?.config"
        :key="data.config.poolName"
        :data="data"
        :config="data.config"
      />
      <Configuration
        v-else-if="view === 'configuration' && data?.config"
        :data="data"
        :config="data.config"
        :catalog="catalog"
      />
      <div v-else-if="data?.loading" class="llm-panel llm-empty">正在读取应用声明…</div>
    </template>
  </section>
</template>
