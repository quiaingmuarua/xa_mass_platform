<script setup lang="ts">
import zhCn from "element-plus/es/locale/lang/zh-cn";
import { onMounted, provide, watch } from "vue";
import { useRouter } from "vue-router";
import { consoleIdentity, consoleUserSource } from "@/console-identity";
import { MockUserDirectorySource } from "@/user-directory-source";
import { createConsoleMock, consoleMockKey } from "@/console-mock";
import { useThemeStore } from "@/stores/theme";
import { isPublicRoute } from "@/router/access";
const router = useRouter();
watch(consoleIdentity.current, (user) => {
  if (!user && !isPublicRoute(router.currentRoute.value))
    void router.replace({ name: "login" });
});
const theme = useThemeStore();
onMounted(() => theme.apply());
if (consoleUserSource instanceof MockUserDirectorySource)
  provide(consoleMockKey, createConsoleMock(consoleUserSource));
</script>
<template>
  <el-config-provider :locale="zhCn">
    <router-view v-slot="{ Component, route }">
      <component :is="Component" v-if="isPublicRoute(route)" key="public" />
      <component
        :is="Component"
        v-else-if="consoleIdentity.current.value"
        :key="consoleIdentity.generation.value"
      />
    </router-view>
  </el-config-provider>
</template>
