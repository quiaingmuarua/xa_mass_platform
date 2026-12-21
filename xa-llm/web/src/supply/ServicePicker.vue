<script setup lang="ts">
import { computed, ref } from "vue";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { Search, ArrowRight, Plus } from "@element-plus/icons-vue";
import type { Directory } from "./definitions";
import { keywords, presets, type Preset } from "./references";
const props = defineProps<{
  memory: { query: string; top: number };
  onlineOnly?: boolean;
  directory: Directory;
}>();
const emit = defineEmits<{
  remember: [state: { query: string; top: number }];
  close: [];
  create: [preset?: Preset];
  host: [];
}>();
const search = ref(props.memory.query);
const pane = ref<HTMLElement>();
const input = ref<HTMLInputElement>();
function restore() {
  input.value?.focus({ preventScroll: true });
  if (pane.value && props.memory.top && !pane.value.scrollTop)
    pane.value.scrollTop = props.memory.top;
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
const query = computed(() => search.value.trim().toLowerCase());
const choices = computed(() =>
  presets.flatMap((p) => {
    const q = query.value;
    const hit =
      q && p.models.find((m) => keywords(m).some((k) => k.toLowerCase().includes(q)));
    if (
      !hit &&
      ![p.id, p.name, p.description, p.endpoint].some((s) =>
        s.toLowerCase().includes(q)
      )
    )
      return [];
    const existing = Object.values(props.directory.apiProviders).some(
      (c) => c.endpoint === p.endpoint && c.authentication === p.auth
    );
    return [{ preset: p, existing, hit: hit && hit.name }];
  })
);
const showHost = computed(
  () => !props.onlineOnly && "本地模型 / gateway host".includes(query.value)
);
</script>
<template>
  <ElDialog
    title="添加 API 渠道"
    class="xa-picker"
    width="min(680px,94vw)"
    :model-value="true"
    :before-close="() => emit('close')"
    align-center
    @open-auto-focus="restore"
  >
    <div ref="pane" class="pick" @keydown="navigate" @click.capture="remember">
      <div class="pick-context">
        选择模板或自定义 Messages 服务。这里只登记服务信息，无需账号密钥。
      </div>
      <label
        ><Search /><input
          ref="input"
          v-model="search"
          autofocus
          autocomplete="off"
          type="search"
          aria-label="搜索服务"
          placeholder="搜索模板、厂商或模型"
          @input="pane?.scrollTo({ top: 0 })"
      /></label>
      <section v-if="choices.length">
        <h3>常用服务模板</h3>
        <div class="grid">
          <button
            v-for="{ preset, existing, hit } in choices"
            :key="preset.id"
            type="button"
            @click="emit('create', preset)"
          >
            <span class="service-icon" :data-tone="preset.name.charCodeAt(0) % 3">{{
              preset.name[0]
            }}</span>
            <span class="service-info"
              ><b>{{ preset.name }}</b>
              <small>{{ preset.endpoint.split("/")[2] }}</small>
              <small
                >{{ preset.description }} · {{ preset.models.length }} 个模型{{
                  hit ? " · " + hit : ""
                }}</small
              >
              <small v-if="existing">已有相同目标，请先核对</small>
            </span>
            <ArrowRight />
          </button>
        </div>
      </section>
      <button v-if="showHost" type="button" @click="emit('host')">
        本地模型 / Gateway <small>由 Host 提供地址 · 文件部署</small>
      </button>
      <p v-if="!choices.length && !showHost">
        未找到匹配的模板，可以自定义 Messages 服务。
      </p>
      <button type="button" class="custom" @click="emit('create')">
        <Plus />自定义服务 <small>Messages 中转站 / 官方 API</small>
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
.service-info {
  min-width: 0;
  line-height: 1.4;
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
