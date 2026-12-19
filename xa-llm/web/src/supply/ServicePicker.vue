<script setup lang="ts">
import { computed, ref } from "vue";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { Search, ArrowRight, Plus } from "@element-plus/icons-vue";
import type { Management } from "./managed";
import type { Directory } from "./definitions";
import { label, presets, type Preset } from "./onboarding";
const props = defineProps<{ view: Management; directory: Directory; model?: string }>();
const emit = defineEmits<{
  close: [];
  create: [preset?: Preset];
  local: [id: string];
  global: [id: string];
  file: [string];
}>();
const search = ref("");
const groups = computed(() => {
  const query = search.value.trim().toLowerCase();
  const installed = new Set<string>();
  type Item = {
    id: string;
    title: string;
    detail: string;
    action: () => void;
    tag: string;
    matched: boolean;
  };
  const local: Item[] = [],
    global: Item[] = [],
    defaults: Item[] = [];
  function add(
    target: Item[],
    item: Omit<Item, "matched">,
    mapping: Record<string, string> = {}
  ) {
    if (
      [
        item.title,
        item.id,
        item.detail,
        ...Object.keys(mapping),
        ...Object.values(mapping)
      ].some((s) => s.toLowerCase().includes(query))
    )
      target.push({
        ...item,
        matched: !!props.model && Object.hasOwn(mapping, props.model)
      });
  }
  const counts = new Map<string, number>();
  for (const p of Object.values(props.view.providers))
    counts.set(p.apiProvider, (counts.get(p.apiProvider) ?? 0) + 1);
  for (const [id, c] of Object.entries(props.view.apiProviders)) {
    const def = c.definitionId && props.directory.apiProviders[c.definitionId];
    if (c.definitionId) installed.add(c.definitionId);
    add(
      local,
      {
        id,
        title: label(def ? def.displayName : undefined, id),
        detail: (counts.get(id) ?? 0) + " 份账号 · " + (c.definitionId ?? "仅本机"),
        tag: c.definitionId ? "添加账号" : "核对关联",
        action: () => emit("local", id)
      },
      c.modelMapping
    );
  }
  for (const [id, c] of Object.entries(props.directory.apiProviders)) {
    if (installed.has(id)) continue;
    add(
      global,
      {
        id,
        title: label(c.displayName, id),
        detail: Object.keys(c.modelMapping).length + " 个映射",
        tag: c.addressMode === "fixed" ? "引用" : "文件部署",
        action: () =>
          c.addressMode === "fixed" ? emit("global", id) : emit("file", id)
      },
      c.modelMapping
    );
  }
  for (const p of presets) {
    const existing = Object.values(props.directory.apiProviders).some(
      (c) => c.endpoint === p.endpoint && c.authentication === p.auth
    );
    add(defaults, {
      id: p.id,
      title: p.name,
      detail: p.description,
      tag: existing ? "另建定义" : "预设",
      action: () => emit("create", p)
    });
  }
  return [
    { title: "此 Host 已配置", items: local },
    { title: "已有全局渠道", items: global },
    { title: "常用服务", items: defaults }
  ].filter((g) => g.items.length);
});
</script>
<template>
  <ElDialog
    title="接入 Provider"
    class="xa-picker"
    width="min(680px,94vw)"
    :model-value="true"
    :before-close="() => emit('close')"
    align-center
  >
    <div class="pick">
      <div class="pick-context">
        {{ view.hostKey }} · 内置 Host <span v-if="model"> · {{ model }}</span>
      </div>
      <label
        ><Search /><input
          v-model="search"
          autofocus
          autocomplete="off"
          type="search"
          aria-label="搜索服务"
          placeholder="搜索服务、渠道或模型"
      /></label>
      <section v-for="group in groups" :key="group.title">
        <h3>{{ group.title }}</h3>
        <div class="grid">
          <button
            v-for="item in group.items"
            :key="item.id"
            type="button"
            @click="item.action"
          >
            <span class="service-icon" :data-tone="item.title.charCodeAt(0) % 3">{{
              item.title.slice(0, 1).toUpperCase()
            }}</span>
            <span
              ><b>{{ item.title }}</b
              ><small
                >{{ item.detail }} · {{ item.tag }}
                {{ item.matched ? " · 匹配" : "" }}</small
              ></span
            >
            <ArrowRight />
          </button>
        </div>
      </section>
      <p v-if="!groups.length">未找到匹配的服务，可以自定义 Messages 服务。</p>
      <button type="button" class="custom" @click="emit('create')">
        <Plus />自定义服务 <small>Anthropic Messages</small>
      </button>
    </div>
  </ElDialog>
</template>
<style scoped>
.pick {
  max-height: 73dvh;
  overflow: auto;
  display: grid;
  gap: 17px;
  padding: 2px;
  overflow-wrap: anywhere;
  color: var(--rv-text);
}
.pick-context,
small {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
h3 {
  font-size: 13px;
  margin: 0 0 8px;
}
.grid {
  display: grid;
  gap: 10px;
  grid-template-columns: repeat(auto-fit, minmax(min(260px, 100%), 1fr));
}
button,
label {
  display: flex;
  align-items: center;
  gap: 12px;
  text-align: left;
  padding: 13px;
  background: var(--rv-surface);
  color: inherit;
  border: 1px solid var(--rv-border);
  border-radius: 12px;
  font: inherit;
  cursor: pointer;
  min-width: 0;
}
small {
  display: block;
  margin-top: 4px;
}
button:hover,
label:focus-within {
  border-color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
svg {
  width: 15px;
  flex: none;
}
.grid button svg {
  margin-left: auto;
}
input {
  background: transparent;
  font: inherit;
  color: inherit;
  border: 0;
  outline: 0;
  width: 100%;
}
.custom {
  border-style: dashed;
  color: var(--rv-primary);
  justify-content: center;
}
</style>
