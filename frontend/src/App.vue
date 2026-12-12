<script setup lang="ts">
import ChatSessionProvider from "@/llm/chat/ChatSessionProvider.vue";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { onMounted, provide } from "vue";
import { consoleIdentity, consoleUserSource } from "@/console-identity";
import { MockUserDirectorySource } from "@/user-directory-source";
import { createConsoleMock, consoleMockKey } from "@/console-mock";
import { useThemeStore } from "@/stores/theme";
import { isPublicRoute } from "@/router/access";
const theme = useThemeStore();
onMounted(() => theme.apply());
if (consoleUserSource instanceof MockUserDirectorySource)
  provide(consoleMockKey, createConsoleMock(consoleUserSource));
</script>
<template>
  <el-config-provider :locale="zhCn">
    <router-view v-slot="{ Component, route }">
      <component :is="Component" v-if="isPublicRoute(route)" key="public" />
      <ChatSessionProvider
        v-else-if="consoleIdentity.current.value"
        :key="consoleIdentity.generation.value"
      >
        <component :is="Component" />
      </ChatSessionProvider>
    </router-view>
  </el-config-provider>
</template>
