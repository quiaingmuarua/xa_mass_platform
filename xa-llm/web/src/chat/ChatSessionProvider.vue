<script setup lang="ts">
import { onBeforeUnmount, provide } from "vue";
import { captureTaskCaller } from "../identity";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";
import { chatApi } from "./source";
import { previewChat } from "../preview";
import { createChatSession, chatSessionKey } from "./session";

const config = parseRuntimeViewerConfig(import.meta.env);
const session = createChatSession(
  config.ok && config.value.mode === "api"
    ? chatApi(captureTaskCaller(), config.value.apiBaseUrl)
    : import.meta.env.DEV && import.meta.env.MODE === "llm-preview"
      ? previewChat(["admin", "llm-admin"].includes(captureTaskCaller().role))
      : undefined
);
provide(chatSessionKey, session);
onBeforeUnmount(session.dispose);
</script>
<template><slot /></template>
