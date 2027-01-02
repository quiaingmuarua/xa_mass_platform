<script setup lang="ts">
import type { DefinitionTab } from "../pages";
import type { Model } from "../shared/observations";
import ApiChannelsPanel from "./ApiChannelsPanel.vue";
import ModelLibraryPanel from "./ModelLibraryPanel.vue";
import type { Directory } from "./definitions";
import type { Management } from "./managed";
import type { Start } from "./onboarding";

defineProps<{
  tab: DefinitionTab;
  directory: Directory;
  base: string;
  personal: boolean;
  hostNotice?: string;
  online?: boolean;
  host?: Management;
  checking?: boolean;
  publishedModels?: string[];
  catalog: Model[];
  aliases: string[];
  legacy?: Record<string, string>;
}>();

const emit = defineEmits<{
  changed: [Directory];
  configure: [string];
  magpie: [];
  account: [start: Start];
}>();
</script>
<template>
  <ApiChannelsPanel
    v-if="tab === 'api-providers'"
    :directory="directory"
    :base="base"
    :personal="personal"
    :host-notice="hostNotice"
    :online="online"
    :host="host"
    :checking="checking"
    :published-models="publishedModels"
    :catalog="catalog"
    @changed="emit('changed', $event)"
    @configure="emit('configure', $event)"
    @magpie="emit('magpie')"
    @account="emit('account', $event)"
  />
  <ModelLibraryPanel
    v-else
    :tab="tab"
    :directory="directory"
    :base="base"
    :personal="personal"
    :catalog="catalog"
    :aliases="aliases"
    @changed="emit('changed', $event)"
  />
</template>
