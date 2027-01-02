<script setup lang="ts">
import { inject, onBeforeUnmount, provide } from "vue";
import { can } from "@/access-policy";
import { parseRuntimeViewerConfig } from "@/runtime-viewer/config";
import { captureTaskCaller } from "../identity";
import { demoKey } from "../preview/key";
import { chatSessionKey, createChatSession } from "./session";
import { chatApi } from "./source";

const demo = inject(demoKey, null);

const config = parseRuntimeViewerConfig(import.meta.env);
const session = createChatSession(
  config.ok && config.value.mode === "api"
    ? chatApi(captureTaskCaller(), config.value.apiBaseUrl)
    : __LLM_DEMO__ && config.ok && config.value.mode === "mock" && demo
      ? demo.source(
          captureTaskCaller().userId,
          can(captureTaskCaller(), "projects.manage"),
          can(captureTaskCaller(), "runtime.view"),
          can(captureTaskCaller(), "chat.members.create")
        )
      : undefined,
  captureTaskCaller().userId
);
provide(chatSessionKey, session);
onBeforeUnmount(session.dispose);
</script>
<template><slot /></template>
