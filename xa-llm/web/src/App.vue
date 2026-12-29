<script setup lang="ts">
import { provide, onMounted } from "vue";
import { ElConfigProvider } from "element-plus";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { useThemeStore } from "@/stores/theme";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";
import { llmIdentity } from "./identity";
import ChatSessionProvider from "./chat/ChatSessionProvider.vue";
const config = parseRuntimeViewerConfig(import.meta.env);
if (config.ok) provide(runtimeViewerConfigKey, config.value);
const theme = useThemeStore();
onMounted(() => theme.apply());
</script>
<template>
  <ElConfigProvider :locale="zhCn">
    <p v-if="!config.ok">服务地址配置无效</p>
    <router-view v-else v-slot="{ Component, route }">
      <component
        :is="Component"
        v-if="route.name === 'login' || route.name === 'invite'"
      />
      <ChatSessionProvider
        v-else-if="llmIdentity.current.value"
        :key="llmIdentity.current.value.userId"
      >
        <component :is="Component" />
      </ChatSessionProvider>
    </router-view>
  </ElConfigProvider>
</template>
