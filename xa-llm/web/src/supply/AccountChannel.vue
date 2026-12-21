<script setup lang="ts">
import { computed } from "vue";
import { Plus } from "@element-plus/icons-vue";
import type { Directory } from "./definitions";

const props = defineProps<{
  directory: Directory;
  selected?: string;
  model?: string;
}>();
const emit = defineEmits<{ select: [id: string]; create: [] }>();

// The account list always comes from saved definitions. A template or a
// Host-local name cannot establish the identity of a global channel.
const channels = computed(() => {
  const options = Object.entries(props.directory.apiProviders).filter(
    ([, c]) => c.addressMode === "fixed"
  );
  const names = new Set<string>(),
    duplicates = new Set<string>();
  for (const [, c] of options) {
    if (names.has(c.displayName)) duplicates.add(c.displayName);
    names.add(c.displayName);
  }
  return options.map(([id, c]) => ({
    id,
    name: duplicates.has(c.displayName) ? c.displayName + " · " + id : c.displayName,
    domain: c.endpoint?.split("/")[2],
    supported: !props.model || Object.hasOwn(c.modelMapping, props.model)
  }));
});
</script>
<template>
  <div class="account-channel">
    <div class="channel-label">
      <label for="account-api-channel">API 渠道</label>
      <button type="button" class="llm-text" @click="emit('create')">
        <Plus />添加 API 渠道
      </button>
    </div>
    <select
      id="account-api-channel"
      :value="selected ?? ''"
      :disabled="!channels.length"
      @change="emit('select', ($event.target as HTMLSelectElement).value)"
    >
      <option value="" disabled>
        {{ channels.length ? "请选择 API 渠道" : "暂无可在线接入的 API 渠道" }}
      </option>
      <option
        v-for="c in channels"
        :key="c.id"
        :value="c.id"
        :disabled="!c.supported && selected !== c.id"
      >
        {{ c.name }} · {{ c.domain }}{{ c.supported ? "" : " · 不支持 " + model }}
      </option>
    </select>
    <small v-if="!selected && model">为 {{ model }} 添加供给</small>
    <small v-if="!channels.length"
      >请先添加固定公网渠道。由 Host 指定地址的服务请使用文件部署。</small
    >
  </div>
</template>
<style scoped>
.account-channel {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 9px;
  min-width: 0;
}
.channel-label {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.channel-label button {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 13px;
}
.channel-label svg {
  width: 15px;
}
small {
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
</style>
