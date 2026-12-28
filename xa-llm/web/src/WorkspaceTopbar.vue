<script setup lang="ts">
import { Menu, Moon, RefreshLeft, Sunny, SwitchButton } from "@element-plus/icons-vue";
import BuildInfo from "@/layouts/BuildInfo.vue";

defineProps<{
  drawer: boolean;
  group?: string;
  title: string;
  preview: boolean;
  canResetDemo: boolean;
  dark: boolean;
  hasCatalog: boolean;
  consumptionEnabled: boolean;
  displayName: string;
}>();

const emit = defineEmits<{
  openDrawer: [];
  resetDemo: [];
  toggleTheme: [];
  logout: [];
}>();
</script>
<template>
  <header class="gateway-bar">
    <button
      class="gateway-menu"
      aria-label="打开导航"
      :aria-expanded="drawer"
      @click="emit('openDrawer')"
    >
      <Menu />
    </button>
    <h1>
      <span v-if="group && group !== title" class="path-segment"
        >{{ group }} <span class="crumb">/</span></span
      >{{ title }}
    </h1>
    <slot />
    <span v-if="preview" class="gateway-mock">模拟数据</span>
    <span class="gateway-spacer"></span>
    <button
      v-if="canResetDemo"
      class="reset-demo"
      aria-label="重置演示数据"
      title="重置演示数据"
      @click="emit('resetDemo')"
    >
      <RefreshLeft />
    </button>
    <button
      :aria-label="dark ? '切换到浅色' : '切换到深色'"
      @click="emit('toggleTheme')"
    >
      <Sunny v-if="dark" /><Moon v-else />
    </button>
    <BuildInfo
      ><template #details
        ><template v-if="hasCatalog"
          ><dt>消费模式</dt>
          <dd>
            {{ consumptionEnabled ? "个人 API Key" : "未配置消费" }}
          </dd></template
        ></template
      ><span class="gateway-person"
        ><b>{{ displayName.slice(0, 1).toUpperCase() }}</b
        ><span>{{ displayName }}</span></span
      ></BuildInfo
    >
    <button aria-label="退出登录" @click="emit('logout')">
      <SwitchButton />
    </button>
  </header>
</template>
