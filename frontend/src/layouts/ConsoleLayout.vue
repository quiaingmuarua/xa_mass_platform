<script setup lang="ts">
import LoginMethods from "@/LoginMethods.vue";
import { computed, onMounted, onBeforeUnmount, provide, ref, watch, inject } from "vue";
import { useRoute } from "vue-router";
import { consoleIdentity } from "@/console-identity";
import { canUseConsole } from "@/access-policy";
import { consoleMockKey } from "@/console-mock";
import { Connection, Menu, Moon, Sunny, View } from "@element-plus/icons-vue";
import ConsoleNavigation from "./ConsoleNavigation.vue";
import AppSwitch from "./AppSwitch.vue";
import BuildInfo from "./BuildInfo.vue";
import ConfigErrorView from "@/views/ConfigErrorView.vue";
import type { RuntimeViewerConfigError } from "@/runtime-viewer/types";

import {
  createMessageAvailability,
  messageAvailabilityKey
} from "@/message-campaigns/availability";
import { useThemeStore } from "@/stores/theme";
import { messageTaskSourceKey } from "@/message-campaigns/task-source";
import { ApiMessageTaskSource } from "@/message-campaigns/api-task-source";
import { createMessageSession, messageSessionKey } from "@/message-campaigns/workbench";
import { batchCheckContextKey, createBatchCheckContext } from "@/batch-checks/context";
import { ApiBatchCheckTaskSource } from "@/batch-checks/task-source";
import { taskSessionKey } from "@/task-workbench/session";

defineProps<{ runtimeError?: RuntimeViewerConfigError }>();
const demo = import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock";
const identity = consoleIdentity.requireCurrent();
const mock = inject(consoleMockKey, undefined);
const batchChecks = createBatchCheckContext(
  demo ? mock!.batchChecks : new ApiBatchCheckTaskSource()
);
provide(batchCheckContextKey, batchChecks);
const messages = createMessageAvailability(demo);
provide(messageAvailabilityKey, messages);
provide(
  messageTaskSourceKey,
  demo
    ? mock!.messages
    : new ApiMessageTaskSource(() =>
        messages.state.value.status === "enabled"
          ? messages.state.value.catalog
          : undefined
      )
);
provide(messageSessionKey, createMessageSession());
const showLlm = ref(false);
const openLlm = computed(() => (showLlm.value ? "/llm/" : ""));
const mobileNavigation = ref(false);
const taskSession = inject(taskSessionKey, undefined);
function loadPlatform() {
  const probeAll = () => {
    showLlm.value = canUseConsole(identity, "chat.use") && (!demo || __LLM_DEMO__);
    if (canUseConsole(identity, "messages.use")) void messages.load();
    if (canUseConsole(identity, "batch-checks.tasks")) void batchChecks.load();
  };
  if (!canUseConsole(identity, "platform.use") || demo || !taskSession) {
    probeAll();
    return;
  }
  void taskSession.ensureDirectory().then(() => {
    const projects = taskSession.directory.value;
    if (!projects) {
      probeAll();
      return;
    }
    const declared = new Set(projects.map((item) => item.projectId));
    showLlm.value = canUseConsole(identity, "chat.use") && declared.has("chat");
    if (canUseConsole(identity, "messages.use")) {
      if (declared.has("messages") || route.path.startsWith("/messages"))
        void messages.load();
      else messages.markDisabled();
    }
    if (canUseConsole(identity, "batch-checks.tasks")) {
      if (declared.has("batch-checks") || route.path.startsWith("/batch-checks"))
        void batchChecks.load();
      else batchChecks.markDisabled();
    }
  });
}
onBeforeUnmount(() => {
  messages.dispose();
  batchChecks.dispose();
});
const theme = useThemeStore();
const route = useRoute();
loadPlatform();
watch(
  () => route.fullPath,
  () => {
    mobileNavigation.value = false;
  }
);
const referencePage = computed(() => route.meta.section === "Reference");
const runtimePage = computed(() => route.meta.section === "Runtime");
const sourceLabel = computed(() => {
  if (route.path === "/") return "开发环境";
  if (referencePage.value) return "Build reference";
  if (route.meta.section === "Scenarios")
    return demo ? "Mock source" : `${String(route.meta.title)} API`;
  return demo ? "Mock source" : "API source";
});
const pageTitle = computed(() =>
  route.path === "/"
    ? route.query.view === "users"
      ? "用户管理"
      : route.query.view === "credits"
        ? "我的钱包"
        : "控制台"
    : String(route.meta.title ?? "Runtime")
);
const pageSection = computed(() =>
  route.path === "/" ? "Console" : String(route.meta.section ?? "Runtime")
);

onMounted(() => theme.apply());
</script>

<template>
  <div class="runtime-shell">
    <aside class="runtime-sidebar" aria-label="Main navigation">
      <AppSwitch :target="openLlm" class="runtime-brand" />

      <ConsoleNavigation :llm="showLlm" />

      <div v-if="runtimePage" class="runtime-sidebar__note">
        <span class="runtime-sidebar__note-title">
          <el-icon aria-hidden="true"><View /></el-icon>
          Runtime API
        </span>
        <p>Tasks 统一提供按 Project 的 RPC / 有限任务管理与跨 Project 全局调度观察。</p>
      </div>
    </aside>

    <el-drawer
      v-model="mobileNavigation"
      title="Navigation"
      direction="ltr"
      size="236px"
      class="console-navigation-drawer"
    >
      <ConsoleNavigation :llm="showLlm" @navigate="mobileNavigation = false" />
    </el-drawer>

    <div class="runtime-stage">
      <header class="runtime-topbar">
        <el-button
          circle
          class="console-menu-toggle"
          aria-label="Open navigation"
          :aria-expanded="mobileNavigation"
          @click="mobileNavigation = true"
        >
          <el-icon><Menu /></el-icon>
        </el-button>
        <div class="runtime-mobile-brand">
          <AppSwitch :target="openLlm" />
        </div>
        <el-breadcrumb separator="/">
          <el-breadcrumb-item>{{ pageSection }}</el-breadcrumb-item>
          <el-breadcrumb-item>{{ pageTitle }}</el-breadcrumb-item>
        </el-breadcrumb>
        <div class="runtime-topbar__actions">
          <BuildInfo
            ><span class="console-current-user" data-testid="current-user"
              >{{ identity.displayName }} · {{ identity.userId }}</span
            ></BuildInfo
          >
          <span class="source-badge">{{ identity.access?.label ?? identity.role }}</span
          ><LoginMethods :user-id="identity.userId" />
          <el-button @click="consoleIdentity.logout()">退出</el-button>
          <span
            class="source-badge"
            :class="{
              'source-badge--mock': !referencePage && demo
            }"
            data-testid="source-badge"
          >
            <el-icon aria-hidden="true"><Connection /></el-icon>
            {{ sourceLabel }}
          </span>
          <el-button
            circle
            class="theme-toggle"
            :aria-label="theme.dark ? 'Switch to light mode' : 'Switch to dark mode'"
            data-testid="theme-toggle"
            @click="theme.toggle"
          >
            <el-icon>
              <Sunny v-if="theme.dark" />
              <Moon v-else />
            </el-icon>
          </el-button>
        </div>
      </header>

      <main class="runtime-main">
        <ConfigErrorView v-if="runtimeError" :error="runtimeError" />
        <slot v-else><router-view /></slot>
      </main>
    </div>
  </div>
</template>

<style>
.console-current-user {
  white-space: nowrap;
}
.runtime-topbar__actions .source-badge {
  flex-shrink: 0;
  white-space: nowrap;
}
.el-button.console-menu-toggle {
  display: none;
}
.console-navigation-drawer {
  --el-drawer-bg-color: var(--rv-sidebar);
  color: #fff;
}
.console-navigation-drawer .el-drawer__body {
  padding: 0;
}
.console-navigation-drawer .el-drawer__header {
  color: #fff;
  margin-bottom: 0;
}
@media (max-width: 760px) {
  .el-button.console-menu-toggle {
    display: inline-flex;
    margin-right: 10px;
  }
}
</style>
