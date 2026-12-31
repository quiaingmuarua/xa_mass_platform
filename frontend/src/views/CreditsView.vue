<script setup lang="ts">
import PointAccount from "@/credits/PointAccount.vue";
import { consoleIdentity } from "@/console-identity";
const user = consoleIdentity.requireCurrent();
</script>
<template>
  <section>
    <h1>我的钱包</h1>
    <PointAccount :user-id="user.userId" />
  </section>
</template>
