<script setup lang="ts">
import { onBeforeUnmount, provide } from "vue";
import { can } from "@/access-policy";
import { captureTaskCaller } from "../identity";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";
import { chatApi } from "./source";
import { inject } from "vue";
import { demoKey } from "../preview/key";
const demo = inject(demoKey, null);
import { createChatSession, chatSessionKey } from "./session";

const config = parseRuntimeViewerConfig(import.meta.env);
const session = createChatSession(
  config.ok && config.value.mode === "api"
    ? chatApi(captureTaskCaller(), config.value.apiBaseUrl)
    : import.meta.env.DEV && import.meta.env.MODE === "llm-preview" && demo
      ? demo.source(
          captureTaskCaller().userId,
          can(captureTaskCaller(), "chat.members.create"),
          can(captureTaskCaller(), "runtime.view")
        )
      : undefined
);
provide(chatSessionKey, session);
onBeforeUnmount(session.dispose);
</script>
<template><slot /></template>
