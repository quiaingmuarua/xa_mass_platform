<script setup lang="ts">
import UsdAccount from "@/credits/UsdAccount.vue";
import { consoleIdentity } from "@/console-identity";
const user = consoleIdentity.requireCurrent();
</script>
<template>
  <section>
    <h1>我的账户</h1>
    <UsdAccount :user-id="user.userId" />
  </section>
</template>
