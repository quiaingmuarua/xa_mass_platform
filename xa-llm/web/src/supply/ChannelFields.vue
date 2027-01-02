<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { messagesAddress, videoAddress, responsesAddress } from "./draft";
import ProtocolField from "./ProtocolField.vue";
import { presets, type Preset } from "./references";
import type { Pair } from "./onboarding";
import type { Model } from "../shared/observations";
import { quickFill } from "./quickFill";
import { importTemplate, type ChannelDocument } from "./templates";
import { validId } from "./summary";
import type { Directory } from "./definitions";

const props = defineProps<{
  directory: Directory;
  creating: boolean;
  catalog: Model[];
  hasModels: boolean;
  preset?: Preset;
  busy?: boolean;
  supportsVideo?: boolean;
}>();
const emit = defineEmits<{
  fill: [service?: Preset];
  imported: [rows: Pair[]];
  template: [doc: ChannelDocument];
  paste: [open: boolean];
}>();
const input = ref(""),
  pasteError = ref(""),
  pasting = ref(false);
const sample = JSON.stringify(
  {
    name: "My relay",
    baseUrl: "https://gateway.example.com",
    modelProvider: "Lab",
    modelMapping: { "model-a": "vendor/model-a" }
  },
  null,
  2
);
function togglePaste(open: boolean) {
  pasting.value = open;
  input.value = pasteError.value = "";
  emit("paste", open);
}
function applyPaste() {
  try {
    const template = importTemplate(input.value);
    if (template) {
      if (props.hasModels && !window.confirm("使用此模板替换当前渠道草稿？")) return;
      togglePaste(false);
      emit("template", template);
      return;
    }
    const draft = quickFill(input.value, true, props.directory, props.catalog);
    if (
      (props.hasModels ||
        (draft.endpoint && address.value && draft.endpoint !== address.value) ||
        (draft.name && name.value && name.value !== draft.name)) &&
      !window.confirm("填入会替换当前草稿的模型清单和 JSON 指定的字段，继续？")
    )
      return;
    if (draft.name) name.value = draft.name;
    if (draft.endpoint) {
      full.value = true;
      typed.value = address.value = draft.endpoint;
    }
    if (draft.authentication) auth.value = draft.authentication;
    emit("imported", draft.rows);
    togglePaste(false);
  } catch (e) {
    pasteError.value = e instanceof Error ? e.message : "无法读取 JSON。";
    if (pasteError.value.includes("凭据")) input.value = "";
  }
}
const name = defineModel<string>("name", { required: true });
const address = defineModel<string>("address", { required: true });
const auth = defineModel<string>("auth", { required: true });
const id = defineModel<string>("channelId", { required: true });
const mode = defineModel<string>("mode", { default: "fixed" });
const protocol = defineModel<"seedance" | "anthropic_messages" | "openai_responses">(
  "protocol",
  {
    default: "anthropic_messages"
  }
);
const video = computed(() => protocol.value === "seedance");
function changeProtocol() {
  mode.value = "fixed";
  auth.value = "bearer";
  full.value = false;
  address.value = typed.value = "";
}
const full = ref(false);
const typed = ref(address.value);
const manual = computed(
  () => props.creating && !props.preset && mode.value === "fixed"
);
const finalAddress = computed(() =>
  video.value
    ? videoAddress(typed.value)
    : protocol.value === "openai_responses"
      ? responsesAddress(typed.value)
      : messagesAddress(typed.value, full.value)
);
function update() {
  if (manual.value) address.value = finalAddress.value;
}
watch([address, manual], ([value]) => {
  if (!manual.value || value !== finalAddress.value) typed.value = value;
});
const suggestions = computed(() =>
  presets.filter(
    (p) =>
      props.preset?.id === p.id || !Object.hasOwn(props.directory.apiProviders, p.id)
  )
);
const collision = computed(
  () => props.creating && Object.hasOwn(props.directory.apiProviders, id.value)
);
const existing = computed(() =>
  props.creating && address.value && mode.value === "fixed"
    ? Object.values(props.directory.apiProviders)
        .filter(
          (c) =>
            c.addressMode === "fixed" &&
            c.endpoint === address.value &&
            c.authentication === auth.value
        )
        .map((c) => c.displayName)
    : []
);
</script>
<template>
  <section class="channel-fields" :class="{ composing: creating }">
    <nav
      v-if="creating && !video && (suggestions.length || manual)"
      class="quick-fill"
      aria-label="渠道配置方式"
    >
      <button
        type="button"
        :aria-pressed="!preset && !pasting"
        :disabled="busy"
        @click="pasting ? togglePaste(false) : emit('fill')"
      >
        {{ preset || pasting ? "返回手动填写" : "自定义" }}
      </button>
      <button
        v-if="manual"
        type="button"
        :disabled="busy"
        :aria-pressed="pasting"
        @click="togglePaste(!pasting)"
      >
        粘贴 JSON
      </button>
      <button
        v-for="service in suggestions"
        :key="service.id"
        type="button"
        :title="service.description"
        :disabled="busy || pasting"
        :aria-pressed="preset?.id === service.id"
        @click="emit('fill', service)"
      >
        {{ service.name }}
      </button>
    </nav>
    <div v-if="pasting" class="paste">
      <strong>填入渠道配置</strong>
      <span
        >可粘贴带 protocols 的渠道模板或单协议型号清单。请移除 API
        Key，账号凭据单独填写。</span
      >
      <textarea
        v-model="input"
        aria-label="渠道 JSON"
        rows="8"
        spellcheck="false"
        autocomplete="off"
        maxlength="65536"
        :placeholder="sample"
        @input="pasteError = ''"
        @keydown.ctrl.enter.prevent="applyPaste"
      />
      <small v-if="pasteError" role="alert">{{ pasteError }}</small>
      <div class="detail-actions">
        <button
          type="button"
          class="llm-text"
          :disabled="!!input.trim()"
          @click="
            input = sample;
            pasteError = '';
          "
        >
          填入示例
        </button>
        <button type="button" class="llm-button" @click="togglePaste(false)">
          返回表单
        </button>
        <button
          type="button"
          class="solid-action"
          :disabled="!input.trim()"
          @click="applyPaste"
        >
          填入表单
        </button>
      </div>
    </div>
    <div v-show="!pasting" class="connection">
      <div class="settings">
        <label
          >渠道名称<input
            v-model.trim="name"
            aria-label="渠道名称"
            required
            maxlength="128"
            placeholder="例如 My Gateway"
            autocomplete="off"
        /></label>
        <label
          v-if="(supportsVideo && !preset) || video || protocol === 'openai_responses'"
          >接口协议
          <select
            v-model="protocol"
            aria-label="接口协议"
            :disabled="!creating"
            @change="changeProtocol"
          >
            <option value="anthropic_messages">对话 · Anthropic Messages</option>
            <option value="openai_responses">对话 · OpenAI Responses</option>
            <option value="seedance">视频 · Seedance Native</option>
          </select>
        </label>
        <label v-if="!preset && creating && !video">
          访问方式<select
            v-model="mode"
            aria-label="访问方式"
            @change="
              if (auth === 'none') auth = 'bearer';
              address = '';
            "
          >
            <option value="fixed">固定公网地址</option>
            <option value="host">由 Host 指定地址</option>
          </select>
        </label>
        <label
          >认证方式<select
            v-model="auth"
            aria-label="认证方式"
            :disabled="
              !creating || !!preset || video || protocol === 'openai_responses'
            "
          >
            <option value="bearer">Bearer</option>
            <option value="x-api-key">x-api-key</option>
            <option v-if="mode === 'host'" value="none">免认证</option>
          </select></label
        >
      </div>
      <div>
        <div class="address-heading">
          <label v-if="mode === 'fixed'" for="channel-address">{{
            manual && !full && protocol !== "openai_responses" ? "Base URL" : "API 地址"
          }}</label>
          <button
            v-if="manual && protocol === 'anthropic_messages'"
            type="button"
            class="llm-text"
            @click="
              full = !full;
              update();
            "
          >
            {{ full ? "改填 Base URL" : "填写完整请求地址" }}
          </button>
          <a v-if="preset" :href="preset.docs" target="_blank" rel="noreferrer"
            >官方说明 ↗</a
          >
        </div>
        <template v-if="mode === 'fixed'">
          <input
            id="channel-address"
            :value="manual ? typed : address"
            type="url"
            required
            :readonly="!creating || !!preset"
            autocomplete="off"
            :placeholder="
              video
                ? 'https://cheapi.cc/doubao/api/v3'
                : protocol === 'openai_responses'
                  ? 'https://api.example.com/v1/responses'
                  : 'https://gateway.example.com/v1/messages'
            "
            @input="
              typed = ($event.target as HTMLInputElement).value.trim();
              update();
            "
          />
          <template v-if="manual">
            <small v-if="finalAddress" class="target"
              >实际请求地址 · {{ finalAddress }}</small
            >
            <small v-else-if="typed" class="llm-warning" role="alert"
              >请填写公网 HTTPS 地址{{
                protocol === "openai_responses"
                  ? "，以 /responses 结尾"
                  : full
                    ? "，以 /v1/messages 结尾"
                    : ""
              }}。仅支持 443 端口，不包含凭据、查询参数或其他协议的接口路径。</small
            >
            <small
              >保存后目标和认证方式固定。{{
                video
                  ? "支持内置账号。自动补齐视频任务路径，凭据仅用于同一上游。"
                  : protocol === "openai_responses"
                    ? "请填写完整的 Responses 请求地址。"
                    : full
                      ? ""
                      : "将自动补齐 /v1/messages。"
              }}</small
            >
          </template>
          <small v-else-if="!preset">渠道已保存，地址与认证方式固定。</small>
          <small v-else>地址与认证方式固定 · 资料核对于 {{ preset.reviewedAt }}</small>
        </template>
        <small v-else
          >添加账号时在受管 Host 上填写服务地址。独立 Host 在本机部署文件中配置。</small
        >
        <p v-if="existing.length" class="llm-warning">
          已有相同地址和认证方式的渠道「{{
            existing.join("、")
          }}」。可取消并复用已有渠道。
        </p>
      </div>
      <ProtocolField v-if="!video" :responses="protocol === 'openai_responses'" />
      <p v-else>
        Seedance Native · 方舟和 Krill 使用 /api/v3，CheAPI 主站使用
        /doubao/api/v3。保存后需在用户组确认开放和倍率。生成可能消耗上游额度。
      </p>
      <details :open="collision || !validId(id)">
        <summary>高级设置 · 渠道 ID</summary>
        <label
          >全局渠道 ID<input
            v-model.trim="id"
            aria-label="全局渠道 ID"
            :disabled="!creating"
            required
            maxlength="64"
            autocomplete="off"
            :aria-invalid="collision || !validId(id)"
        /></label>
        <small v-if="collision" role="alert">ID 已被使用，请修改或复用已有渠道。</small>
        <small v-else-if="!validId(id)" role="alert"
          >请使用 1–64 位字母、数字、短横线或下划线。</small
        >
        <small v-else-if="creating">已自动填写，保存后不可更改。</small>
      </details>
    </div>
    <slot v-if="!pasting" />
  </section>
</template>
<style scoped>
.paste {
  display: grid;
  gap: 12px;
  grid-column: 1/-1;
}
.paste textarea {
  width: 100%;
  resize: vertical;
  font: 13px/1.6 monospace;
  background: var(--rv-surface);
  color: var(--rv-text);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  padding: 12px;
}
.paste small[role="alert"] {
  color: var(--rv-warning);
}
.target {
  display: block;
  color: var(--rv-primary);
  overflow-wrap: anywhere;
  padding: 6px 0;
}
.channel-fields,
.connection {
  display: grid;
  gap: 14px;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
  color: var(--rv-text);
  font-size: 14px;
  line-height: 1.5;
  align-content: start;
}
.channel-fields.composing {
  grid-template-columns: minmax(0, 0.96fr) minmax(0, 1.14fr);
  gap: 18px 24px;
}
.composing .connection {
  border-right: 1px solid var(--rv-border);
  padding-right: 24px;
}
.channel-fields label {
  min-width: 0;
}
.settings {
  display: grid;
  gap: 12px;
  grid-template-columns: repeat(2, minmax(0, 1fr));
}
.settings:has(select[aria-label="访问方式"]) > label:first-child {
  grid-column: 1 / -1;
}
.address-heading {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  justify-content: space-between;
  margin-bottom: 7px;
}
.address-heading .choice {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  font-weight: 400;
}
.quick-fill {
  grid-column: 1/-1;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(130px, 100%), 1fr));
  gap: 5px;
  border-radius: 11px;
  background: var(--rv-bg);
  padding: 5px;
}
.quick-fill button {
  display: block;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--rv-text-secondary);
  font-size: 14px;
  font-weight: 550;
  min-height: 36px;
  cursor: pointer;
  padding: 7px 10px;
}
.quick-fill button:hover {
  color: var(--rv-primary);
}
.quick-fill [aria-pressed="true"] {
  background: var(--rv-surface-raised);
  color: var(--rv-primary);
  box-shadow: 0 1px 4px #00173e1a;
}
.connection :deep(.protocol .options) {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
}
.connection :deep(.protocol .options span) {
  grid-column: 1/-1;
}
.connection :deep(.protocol .options button) {
  font-size: 12px;
  padding: 6px 3px;
  gap: 2px 6px;
}
.connection :deep(.protocol .options small) {
  font-size: 11px;
}
.channel-fields small,
.channel-fields a,
summary {
  font-size: 13px;
  color: var(--rv-text-secondary);
  font-weight: 400;
  line-height: 1.6;
}
input + small,
details label {
  display: block;
  margin-top: 6px;
}
.channel-fields a,
summary {
  color: var(--rv-primary);
  cursor: pointer;
}
.channel-fields small[role="alert"] {
  color: var(--rv-warning);
}
@media (max-width: 850px) {
  .channel-fields.composing {
    grid-template-columns: minmax(0, 1fr);
    gap: 16px;
  }
  .composing .connection {
    border-right: none;
    padding: 0 0 16px;
    border-bottom: 1px solid var(--rv-border);
  }
}
@media (max-width: 590px) {
  .quick-fill {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .quick-fill button {
    font-size: 13px;
    padding: 6px;
  }
  .settings {
    grid-template-columns: minmax(0, 1fr) minmax(110px, 38%);
  }
}
</style>
