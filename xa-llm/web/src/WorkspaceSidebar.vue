<script setup lang="ts">
import { ref, type Component } from "vue";
import { ElDrawer } from "element-plus";
import {
  ArrowDown,
  Collection,
  Connection,
  Cpu,
  DataAnalysis,
  Document,
  User,
  FolderOpened,
  Share
} from "@element-plus/icons-vue";
import AppSwitch from "@/layouts/AppSwitch.vue";
import {
  customerTabs,
  customerTab,
  executionSections,
  pagePaths,
  resourceLink,
  resourceTabs,
  type Page,
  type Tab
} from "./pages";

export interface WorkspaceNavItem {
  readonly id: Exclude<Page, "login">;
  readonly title: string;
  readonly icon: Component;
  readonly group?: string;
  readonly restricted?: boolean;
}

defineProps<{
  drawer: boolean;
  consoleTarget?: string;
  visible: readonly WorkspaceNavItem[];
  tracing: boolean;
  groupsEnabled: boolean;
  canCreateMembers: boolean;
  canConfigure: boolean;
  agent?: boolean;
  view: string;
  activeTab: Tab;
  section?: keyof typeof executionSections;
  providerPane: "instances" | "hosts";
}>();

const emit = defineEmits<{
  close: [];
  switchApp: [];
}>();

const expanded = ref(true);
const definitionExpanded = ref(true);
const definitions = ["actual-models", "api-providers"] as const;
const icons = {
  "actual-models": Collection,
  "model-groups": FolderOpened,
  "api-providers": Connection,
  overview: DataAnalysis,
  instances: Cpu
};
</script>
<template>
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
    @update:model-value="emit('close')"
  >
    <AppSwitch llm :target="consoleTarget" @switch="emit('switchApp')" />
    <nav aria-label="XA LLM 导航">
      <template v-for="item in visible" :key="item.id">
        <span v-if="item.group">{{ item.group }}</span>
        <router-link
          v-if="item.id === 'scheduling'"
          :to="{ path: pagePaths.scheduling, query: { tab: 'traces' } }"
          :class="{ selected: tracing }"
          :aria-current="tracing ? 'page' : 'false'"
          @click="emit('close')"
          ><Share />调用追踪</router-link
        >
        <template
          v-if="
            groupsEnabled &&
            (item.id === 'members' ||
              (item.id === 'configuration' && !canCreateMembers))
          "
        >
          <span v-if="item.id !== 'members'">管理</span>
          <router-link
            :to="resourceLink('model-groups')"
            :class="{
              selected: activeTab === 'model-groups' && view === 'providers'
            }"
            @click="emit('close')"
            ><FolderOpened />用户组</router-link
          >
        </template>
        <template v-if="item.id === 'providers'">
          <template v-if="canConfigure">
            <button
              class="group-toggle"
              :aria-expanded="definitionExpanded"
              @click="definitionExpanded = !definitionExpanded"
            >
              全局定义<ArrowDown />
            </button>
            <template v-for="key in definitions" :key="key">
              <router-link
                v-show="definitionExpanded"
                :to="resourceLink(key)"
                :class="{ selected: view === 'providers' && activeTab === key }"
                :aria-current="
                  view === 'providers' && activeTab === key ? 'page' : undefined
                "
                @click="emit('close')"
                ><component :is="icons[key]" />{{ resourceTabs[key] }}</router-link
              >
            </template>
          </template>
          <button
            class="group-toggle"
            :aria-expanded="expanded"
            @click="expanded = !expanded"
          >
            执行资源<ArrowDown />
          </button>
          <router-link
            v-for="(label, key) in executionSections"
            v-show="expanded"
            :key="key"
            :to="resourceLink(key === 'instances' ? providerPane : key)"
            :aria-current="section === key ? 'page' : undefined"
            :class="{ selected: section === key }"
            @click="emit('close')"
            ><component :is="icons[key]" />{{ label }}</router-link
          >
        </template>
        <template v-else-if="item.id === 'customers' && agent">
          <router-link
            v-for="(label, key) in customerTabs"
            :key="key"
            :to="{
              path: pagePaths.customers,
              query: {
                tab: key,
                period: $route.query.period,
                from: $route.query.from,
                to: $route.query.to
              }
            }"
            :aria-current="customerTab($route.query.tab) === key ? 'page' : 'false'"
            :class="{ selected: customerTab($route.query.tab) === key }"
            @click="emit('close')"
          >
            <component
              :is="key === 'overview' ? DataAnalysis : key === 'list' ? User : Document"
            />{{ label }}
          </router-link>
        </template>
        <router-link
          v-else
          :to="pagePaths[item.id]"
          :aria-current="!tracing && view === item.id ? 'page' : 'false'"
          :class="{ selected: !tracing && view === item.id }"
          @click="emit('close')"
        >
          <component :is="item.icon" />{{ item.title }}
        </router-link>
      </template>
    </nav>
  </component>
</template>
