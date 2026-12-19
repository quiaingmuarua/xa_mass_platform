<script setup lang="ts">
import { computed, ref } from "vue";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { Search, ArrowRight, Plus } from "@element-plus/icons-vue";
import type { Management } from "./managed";
import type { Directory } from "./definitions";
import { label } from "./onboarding";
import { keywords, presets, type Preset, type ReferenceModel } from "./references";
const props = defineProps<{
  memory: { query: string; top: number };
  view: Management;
  directory: Directory;
  model?: string;
}>();
const emit = defineEmits<{
  remember: [state: { query: string; top: number }];
  close: [];
  create: [preset?: Preset];
  local: [id: string];
  global: [id: string];
  file: [string];
}>();
const search = ref(props.memory.query);
const pane = ref<HTMLElement>();
const input = ref<HTMLInputElement>();
function restore() {
  input.value?.focus({ preventScroll: true });
  if (pane.value) pane.value.scrollTop = props.memory.top;
}
function navigate(event: KeyboardEvent) {
  if (
    event.isComposing ||
    !pane.value ||
    !["ArrowDown", "ArrowUp", "Enter"].includes(event.key)
  )
    return;
  const buttons = [...pane.value.querySelectorAll("button")];
  const i = buttons.findIndex((b) => b === event.target);
  if (event.key === "Enter" && event.target === input.value) {
    event.preventDefault();
    buttons[0]?.click();
  }
  if (event.key === "ArrowDown" || event.key === "ArrowUp") {
    event.preventDefault();
    const next =
      event.key === "ArrowDown" ? i + 1 : i === -1 ? buttons.length - 1 : i - 1;
    if (next === -1) input.value?.focus();
    else buttons[(next + buttons.length) % buttons.length]?.focus();
  }
}
function remember() {
  emit("remember", { query: search.value, top: pane.value?.scrollTop ?? 0 });
}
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
    hit?: string;
  };
  const local: Item[] = [],
    global: Item[] = [],
    defaults: Item[] = [];
  function add(
    target: Item[],
    item: Omit<Item, "matched">,
    mapping: Record<string, string> = {},
    refs: readonly ReferenceModel[] = []
  ) {
    function names(id: string) {
      const maker = props.directory.actualModels[id]?.modelProvider;
      return maker ? [maker, props.directory.modelProviders[maker]?.displayName] : [];
    }
    const hit = query
      ? (refs.find((m) => keywords(m).some((k) => k.toLowerCase().includes(query)))
          ?.name ??
        Object.entries(mapping).find(([m, up]) =>
          [m, up, ...names(m)].some((k) => k?.toLowerCase().includes(query))
        )?.[0])
      : undefined;
    if (
      hit ||
      [item.title, item.id, item.detail].some((s) => s.toLowerCase().includes(query))
    )
      target.push({
        ...item,
        hit,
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
        detail:
          (counts.get(id) ?? 0) + " 份账号 · " + (c.definitionId ?? "本地 · 未关联"),
        tag: c.definitionId
          ? def && def.definitionRevision !== c.definitionRevision
            ? "旧版 · 核对差异"
            : "添加账号"
          : "核对关联",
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
        detail:
          Object.keys(c.modelMapping).length +
          " 个映射" +
          (Object.hasOwn(props.view.apiProviders, id) ? " · 同名本地配置待核对" : ""),
        tag: c.addressMode === "fixed" ? "接入此 Host" : "文件部署",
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
    if (existing) continue;
    add(
      defaults,
      {
        id: p.id,
        title: p.name,
        detail: p.description,
        tag: "配置服务",
        action: () => emit("create", p)
      },
      {},
      p.models
    );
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
    @opened="restore"
  >
    <div ref="pane" class="pick" @keydown="navigate" @click.capture="remember">
      <div class="pick-context">
        {{ view.hostKey }} · 内置 Host <span v-if="model"> · {{ model }}</span>
      </div>
      <label
        ><Search /><input
          ref="input"
          v-model="search"
          autofocus
          autocomplete="off"
          type="search"
          aria-label="搜索服务"
          placeholder="搜索服务、厂商、渠道或模型"
          @input="pane?.scrollTo({ top: 0 })"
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
                {{ item.hit ? " · " + item.hit : "" }}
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
.pick > label,
.custom {
  position: sticky;
  z-index: 1;
  background: var(--rv-surface);
}
.pick > label {
  top: 0;
}
.pick > .custom {
  bottom: 0;
  background: var(--rv-surface);
}
.grid button {
  scroll-margin-block: 74px;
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
button:focus-visible,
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
