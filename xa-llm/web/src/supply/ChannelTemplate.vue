<script setup lang="ts">
import { computed, ref } from "vue";
import type { Directory } from "./definitions";
import { nativeName, type Protocol } from "../shared/protocols";
import { validModel, authenticationLabel } from "./summary";
import { importTemplate, officialRoutes, type ChannelDocument } from "./templates";
import { useReference } from "../reference/catalog";
import type { Preset } from "./references";

const props = defineProps<{
  directory: Directory;
  preset?: Preset;
  editing: boolean;
}>();
const doc = defineModel<ChannelDocument>({ required: true });
const emit = defineEmits<{ pending: [open: boolean]; changed: []; back: [] }>();
const { snapshot } = useReference();
const text = ref("");
const editingJson = ref(false),
  error = ref("");
const model = ref(""),
  upstream = ref("");
const names = ref<Protocol[]>(["anthropic_messages", "openai_responses"]);
const source = computed(
  () => props.preset && snapshot.value?.providers.get(props.preset.catalog)
);
const options = computed(() => [
  ...new Set([
    ...Object.keys(props.directory.actualModels),
    ...(source.value?.keys() ?? [])
  ])
]);
const targets = computed(() => (props.preset ? officialRoutes(props.preset) : {}));
function edit(open: boolean) {
  editingJson.value = open;
  error.value = "";
  text.value = open ? JSON.stringify(doc.value, null, 2) : "";
  emit("pending", open);
}
function preview() {
  try {
    const next = importTemplate(text.value, true);
    if (!next) return;
    if (props.editing && next.id !== doc.value.id)
      throw new Error("更新时不可更换渠道 ID。");
    if (props.preset)
      for (const [name, route] of Object.entries(next.protocols)) {
        const target = targets.value[name as Protocol];
        if (
          !target ||
          route.endpoint !== target.endpoint ||
          route.authentication !== target.authentication ||
          route.addressMode !== target.addressMode
        )
          throw new Error(
            "预设的目标地址和认证方式不可更改。自定义目标请切换配置方式，导入标准 JSON。"
          );
      }
    doc.value = next;
    emit("changed");
    edit(false);
  } catch (e) {
    error.value = (e as Error).message;
    if (error.value.includes("凭据")) text.value = "";
  }
}
function add() {
  const id = model.value;
  const mapped = upstream.value || id;
  if (!validModel(id) || !validModel(mapped) || !names.value.length) {
    error.value = "请填写有效的实际型号、上游名称并选择协议。";
    return;
  }
  const protocols = { ...doc.value.protocols };
  for (const p of names.value) {
    const target = targets.value[p];
    if (!target) return;
    const route = protocols[p] ?? target;
    if (
      route.authentication !== target.authentication ||
      route.endpoint !== target.endpoint ||
      (Object.hasOwn(route.modelMapping, id) && route.modelMapping[id] !== mapped)
    ) {
      error.value = "该协议已有其他目标或映射，请在 JSON 中核对。";
      return;
    }
    protocols[p] = { ...route, modelMapping: { ...route.modelMapping, [id]: mapped } };
  }
  doc.value = { ...doc.value, protocols };
  model.value = upstream.value = error.value = "";
  emit("changed");
}
function remove(p: Protocol, id: string) {
  const protocols = { ...doc.value.protocols };
  const route = protocols[p]!;
  const modelMapping = { ...route.modelMapping };
  delete modelMapping[id];
  if (Object.keys(modelMapping).length) protocols[p] = { ...route, modelMapping };
  else delete protocols[p];
  doc.value = { ...doc.value, protocols };
  emit("changed");
}
function choose(p: Protocol) {
  if (p === "seedance" || names.value.includes("seedance")) names.value = [p];
  else
    names.value = names.value.includes(p)
      ? names.value.filter((x) => x !== p)
      : [...names.value, p];
}
</script>
<template>
  <section class="template-editor">
    <div class="detail-actions">
      <strong>{{ preset?.name || "标准渠道模板" }}</strong>
      <button v-if="!editingJson" type="button" class="llm-button" @click="edit(true)">
        编辑 JSON
      </button>
      <button
        v-if="!editing && !editingJson"
        type="button"
        class="llm-text"
        @click="emit('back')"
      >
        切换配置方式
      </button>
    </div>
    <template v-if="editingJson">
      <textarea
        v-model="text"
        aria-label="渠道 JSON"
        rows="14"
        autocomplete="off"
        spellcheck="false"
      ></textarea>
      <small>只填写渠道定义。请勿包含 API Key、凭据文件或提交确认信息。</small>
      <div class="detail-actions">
        <button class="llm-button" type="button" @click="edit(false)">取消编辑</button>
        <button class="solid-action" type="button" @click="preview">预览配置</button>
      </div>
    </template>
    <template v-else>
      <div class="fields">
        <label
          >渠道名称<input
            v-model.trim="doc.displayName"
            aria-label="渠道名称"
            required
            maxlength="128"
        /></label>
        <label
          >渠道 ID<input
            v-model.trim="doc.id"
            aria-label="渠道 ID"
            :disabled="editing"
            required
            maxlength="64"
        /></label>
      </div>
      <div v-if="preset" class="compose">
        <b>选择协议，再添加型号</b>
        <div class="switches">
          <button
            v-for="(_, p) in targets"
            :key="p"
            type="button"
            class="llm-button"
            :aria-pressed="names.includes(p)"
            @click="choose(p)"
          >
            {{ nativeName(p) }}
          </button>
        </div>
        <div class="fields">
          <label
            >实际模型 ID<input
              v-model.trim="model"
              list="template-models"
              aria-label="实际模型 ID"
              maxlength="128"
              placeholder="选择已有型号或输入新 ID"
              @keydown.enter.prevent="add"
          /></label>
          <label
            >上游请求型号<input
              v-model.trim="upstream"
              aria-label="上游请求型号"
              maxlength="128"
              :placeholder="model || '默认与实际模型相同'"
              @keydown.enter.prevent="add"
          /></label>
        </div>
        <datalist id="template-models">
          <option v-for="id in options" :key="id" :value="id">
            {{ directory.actualModels[id]?.displayName || source?.get(id)?.name }}
          </option>
        </datalist>
        <div class="detail-actions">
          <button
            type="button"
            class="llm-button"
            :disabled="!model || !names.length"
            @click="add"
          >
            添加型号
          </button>
          <small>每次只添加选中组合。上游是否可用以账号实测为准。</small>
        </div>
      </div>
      <template v-for="(r, p) in doc.protocols" :key="p"
        ><article v-if="r">
          <b>{{ nativeName(p) }} · {{ authenticationLabel(r.authentication) }}</b>
          <code>{{ r.endpoint || "由执行 Host 指定地址" }}</code>
          <div v-for="(up, id) in r.modelMapping" :key="id" class="pair">
            <span>{{ id }} → {{ up }}</span>
            <small>{{ directory.actualModels[id] ? "已登记" : "待登记" }}</small>
            <button
              v-if="!editing"
              type="button"
              class="llm-text"
              @click="remove(p, id)"
            >
              移除
            </button>
          </div>
        </article></template
      >
    </template>
    <div v-if="error" role="alert" class="llm-warning">{{ error }}</div>
  </section>
</template>
<style scoped>
.template-editor,
.compose,
article,
label {
  display: grid;
  gap: 10px;
  min-width: 0;
}
.fields {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.compose,
article {
  padding: 14px;
  border-radius: 10px;
  border: 1px solid var(--rv-border);
}
.compose {
  background: var(--rv-bg);
}
.switches,
.pair {
  display: flex;
  gap: 10px;
  align-items: center;
  flex-wrap: wrap;
}
.switches button[aria-pressed="true"] {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  border-color: var(--rv-primary);
}
.pair span {
  flex: 1;
  overflow-wrap: anywhere;
  font-size: 13px;
}
article code {
  font-size: 12px;
  color: var(--rv-text-secondary);
  white-space: normal;
  overflow-wrap: anywhere;
}
textarea {
  font: 13px/1.6 monospace;
  resize: vertical;
}
@media (max-width: 560px) {
  .fields {
    grid-template-columns: 1fr;
  }
}
</style>
