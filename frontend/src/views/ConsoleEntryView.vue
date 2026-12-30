<script setup lang="ts">
import { defineAsyncComponent } from "vue";
import { useRoute } from "vue-router";
import { ElEmpty } from "element-plus";
import "element-plus/es/components/empty/style/css";
import { isPublicRoute } from "@/router/access";
import ScopeView from "./ScopeView.vue";
import LoginView from "./LoginView.vue";
import CreditsView from "./CreditsView.vue";
import ConsoleSessionProvider from "@/layouts/ConsoleSessionProvider.vue";
const route = useRoute();
const WalletReconciliationView = defineAsyncComponent(
  () => import("@/credits/WalletReconciliationView.vue")
);
const UserManagementView = defineAsyncComponent(
  () => import("./UserManagementView.vue")
);
</script>
<template>
  <LoginView v-if="isPublicRoute(route)" />
  <ConsoleSessionProvider v-else>
    <UserManagementView v-if="route.query.view === 'users'" />
    <ScopeView
      v-else-if="route.query.view === 'supply' || route.query.view === 'projects'"
      :supply="route.query.view === 'supply'"
    />
    <WalletReconciliationView v-else-if="route.query.view === 'reconciliation'" />
    <CreditsView v-else-if="route.query.view === 'credits'" />
    <el-empty v-else description="尚未分配可用的业务 Project，请联系管理员。" />
  </ConsoleSessionProvider>
</template>
