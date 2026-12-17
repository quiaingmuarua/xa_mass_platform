<script setup lang="ts">
import ChatSessionProvider from "@/llm/chat/ChatSessionProvider.vue";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { onMounted, provide, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { consoleIdentity, consoleUserSource } from "@/console-identity";
import { MockUserDirectorySource } from "@/user-directory-source";
import { createConsoleMock, consoleMockKey } from "@/console-mock";
import { useThemeStore } from "@/stores/theme";
import { isPublicRoute, lastPlatformPage } from "@/router/access";
const route = useRoute();
const lastPage = ref("");
provide(lastPlatformPage, lastPage);
watch(
  consoleIdentity.generation,
  () => {
    lastPage.value = "";
  },
  { flush: "sync" }
);
watch(
  () => route.fullPath,
  () => {
    if (consoleIdentity.current.value && !isPublicRoute(route) && route.name !== "llm")
      lastPage.value = route.fullPath;
  },
  { immediate: true }
);
const theme = useThemeStore();
onMounted(() => theme.apply());
if (consoleUserSource instanceof MockUserDirectorySource)
  provide(consoleMockKey, createConsoleMock(consoleUserSource));
</script>
<template>
  <el-config-provider :locale="zhCn">
    <router-view v-slot="{ Component }">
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
