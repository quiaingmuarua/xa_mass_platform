<script setup lang="ts">
import { computed, inject } from "vue";
import { useRoute } from "vue-router";
import {
  Collection,
  Document,
  FolderOpened,
  Link,
  Message,
  ChatDotRound,
  ChatLineRound,
  Tickets,
  User
} from "@element-plus/icons-vue";
import { chatSessionKey } from "@/chat/session";
import { useSmsAvailability } from "@/sms/availability";
import { useMessageAvailability } from "@/message-campaigns/availability";
import { useBatchChecks } from "@/batch-checks/context";
import { consoleIdentity } from "@/console-identity";
import { canUseConsole, type Permission } from "@/access-policy";
const allowed = (permission: Permission) =>
  canUseConsole(consoleIdentity.current.value, permission);
const emit = defineEmits<{ navigate: [] }>();
const route = useRoute();
const chat = inject(chatSessionKey, undefined);
const sms = useSmsAvailability();
const smsEnabled = computed(() => sms.state.value.status === "enabled");
const messages = useMessageAvailability();
const batchChecks = useBatchChecks();
const batchChecksEnabled = computed(() => batchChecks.state.value.status === "enabled");
const messagesEnabled = computed(() =>
  ["enabled", "demo"].includes(messages.state.value.status)
);
</script>

<template>
  <nav
    class="runtime-navigation"
    aria-label="Main navigation"
    @click="emit('navigate')"
  >
    <template v-if="allowed('runtime.view')">
      <span class="runtime-navigation__eyebrow">RUNTIME</span>
      <router-link class="runtime-navigation__link" to="/runtime/projects">
        <el-icon><FolderOpened /></el-icon>
        <span>Projects</span>
      </router-link>
      <router-link class="runtime-navigation__link" to="/runtime/workers">
        <el-icon><Collection /></el-icon>
        <span>Workers</span>
      </router-link>
      <router-link class="runtime-navigation__link" to="/runtime/tasks">
        <el-icon><Tickets /></el-icon>
        <span>Tasks</span>
      </router-link>
      <span class="runtime-navigation__eyebrow runtime-navigation__eyebrow--section"
        >STORAGE</span
      >
      <router-link class="runtime-navigation__link" to="/storage/tasks">
        <el-icon><Document /></el-icon><span>任务历史</span>
      </router-link>
    </template>
    <template
      v-if="
        (allowed('chat.use') && chat?.availability.value === 'enabled') ||
        (allowed('sms.use') && smsEnabled) ||
        (allowed('messages.use') && messagesEnabled) ||
        (allowed('batch-checks.tasks') && batchChecksEnabled)
      "
    >
      <span class="runtime-navigation__eyebrow runtime-navigation__eyebrow--section"
        >SCENARIOS</span
      >
      <router-link
        v-if="allowed('chat.use') && chat?.availability.value === 'enabled'"
        class="runtime-navigation__link"
        to="/chat"
      >
        <el-icon><ChatLineRound /></el-icon><span>Chat</span>
      </router-link>
      <router-link
        v-if="allowed('sms.use') && smsEnabled"
        class="runtime-navigation__link"
        :class="{ 'router-link-active': route.path.startsWith('/sms') }"
        :aria-current="route.path.startsWith('/sms') ? 'page' : undefined"
        to="/sms"
      >
        <el-icon><Message /></el-icon><span>SMS</span>
      </router-link>
      <router-link
        v-if="allowed('messages.use') && messagesEnabled"
        class="runtime-navigation__link"
        to="/messages"
        :class="{ 'router-link-active': route.path.startsWith('/messages') }"
        :aria-current="route.path.startsWith('/messages') ? 'page' : undefined"
      >
        <el-icon><ChatDotRound /></el-icon><span>Messages</span>
      </router-link>
      <router-link
        v-if="allowed('batch-checks.tasks') && batchChecksEnabled"
        class="runtime-navigation__link"
        to="/batch-checks"
        :class="{ 'router-link-active': route.path.startsWith('/batch-checks') }"
        :aria-current="route.path.startsWith('/batch-checks') ? 'page' : undefined"
      >
        <el-icon><Tickets /></el-icon><span>批量检查</span>
      </router-link>
    </template>
    <template v-if="allowed('users.manage') || allowed('credits.view')">
      <span class="runtime-navigation__eyebrow runtime-navigation__eyebrow--section"
        >CONSOLE</span
      >
      <router-link
        v-if="allowed('users.manage')"
        class="runtime-navigation__link"
        :class="{
          'router-link-active': route.path === '/' && route.query.view === 'users'
        }"
        to="/?view=users"
        active-class=""
        exact-active-class=""
      >
        <el-icon><User /></el-icon><span>用户管理</span>
      </router-link>
      <router-link
        v-if="allowed('credits.view')"
        class="runtime-navigation__link"
        :class="{
          'router-link-active': route.path === '/' && route.query.view === 'credits'
        }"
        to="/?view=credits"
        active-class=""
        exact-active-class=""
      >
        <el-icon><Tickets /></el-icon><span>我的积分</span>
      </router-link>
    </template>
    <template v-if="allowed('reference.view')">
      <span class="runtime-navigation__eyebrow runtime-navigation__eyebrow--section">
        REFERENCE
      </span>
      <a class="runtime-navigation__link" href="/scalar">
        <el-icon><Link /></el-icon>
        <span>API Docs</span>
      </a>
      <a class="runtime-navigation__link" href="/docs/">
        <el-icon><Document /></el-icon>
        <span>项目文档</span>
      </a>
      <router-link class="runtime-navigation__link" to="/reference/error-codes">
        <el-icon><Collection /></el-icon>
        <span>Code Dictionary</span>
      </router-link>
    </template>
  </nav>
  <div
    v-if="allowed('chat.use') && chat?.availability.value === 'unavailable'"
    class="runtime-sidebar__note"
    role="status"
  >
    <p>Chat 可用性未确认</p>
    <el-button size="small" @click="chat.load(true)">重试 Chat 可用性</el-button>
  </div>
  <div
    v-if="allowed('sms.use') && sms.state.value.status === 'unavailable'"
    class="runtime-sidebar__note"
    role="status"
  >
    <p>SMS 可用性未确认</p>
    <el-button size="small" @click="sms.load(true)">重试 SMS 可用性</el-button>
  </div>
  <div
    v-if="allowed('messages.use') && messages.state.value.status === 'unavailable'"
    class="runtime-sidebar__note"
    role="status"
  >
    <p>Messages 可用性未确认</p>
    <el-button size="small" @click="messages.load(true)"
      >重试 Messages 可用性</el-button
    >
  </div>
  <div
    v-if="
      allowed('batch-checks.tasks') && batchChecks.state.value.status === 'unavailable'
    "
    class="runtime-sidebar__note"
    role="status"
  >
    <p>批量检查可用性未确认</p>
    <el-button size="small" @click="batchChecks.load(true)"
      >重试批量检查可用性</el-button
    >
  </div>
</template>
