<script setup lang="ts">
import { onBeforeUnmount, provide } from "vue";
import { captureTaskCaller } from "@/console-identity";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";
import { chatApi } from "./source";
import { createChatSession, chatSessionKey } from "./session";

const config = parseRuntimeViewerConfig(import.meta.env);
const session = createChatSession(
  config.ok && config.value.mode === "api"
    ? chatApi(captureTaskCaller(), config.value.apiBaseUrl)
    : undefined
);
provide(chatSessionKey, session);
onBeforeUnmount(session.dispose);
</script>
<template><slot /></template>
