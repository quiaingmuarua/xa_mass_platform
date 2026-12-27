<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ElDrawer } from "element-plus";
import { ArrowDown } from "@element-plus/icons-vue";
import AppSwitch from "@/layouts/AppSwitch.vue";
import type { WorkspaceLink } from "./navigation";

const props = defineProps<{
  drawer: boolean;
  consoleTarget?: string;
  links: WorkspaceLink[];
}>();

const emit = defineEmits<{ close: []; switchApp: [] }>();
const advanced = ref(false);
const selected = computed(() => props.links.find((entry) => entry.current));
watch(
  selected,
  (item) => {
    if (item?.group === "高级管理") advanced.value = true;
  },
  { immediate: true }
);
</script>
<template>
  <component
    :is="drawer ? ElDrawer : 'aside'"
    v-bind="
      drawer
        ? {
            modelValue: true,
            direction: 'ltr',
            size: 'min(284px, 90vw)',
            withHeader: false,
            title: 'XA LLM 导航'
          }
        : {}
    "
    class="gateway-side"
    @update:model-value="emit('close')"
  >
    <AppSwitch llm :target="consoleTarget" @switch="emit('switchApp')" />
    <nav aria-label="XA LLM 导航">
      <template v-for="(item, index) in links" :key="item.title">
        <template v-if="item.group !== links[index - 1]?.group">
          <button
            v-if="item.group === '高级管理'"
            class="group-toggle"
            :aria-expanded="advanced"
            @click="advanced = !advanced"
          >
            {{ item.group }}<ArrowDown />
          </button>
          <span v-else>{{ item.group }}</span>
        </template>
        <router-link
          v-show="item.group !== '高级管理' || advanced"
          :to="item.to"
          :aria-current="item.current ? 'page' : 'false'"
          :class="{ selected: item.current }"
          @click="emit('close')"
          ><component :is="item.icon" />{{ item.title }}</router-link
        >
      </template>
    </nav>
  </component>
</template>
