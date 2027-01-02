<script setup lang="ts">
import { computed, ref, watch, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { resourceLink } from "../pages";
import { useWorkspaceApi } from "../shared/api";
import {
  compare,
  applyReference,
  downloadJSON,
  fragment,
  type Directory,
  type Reference
} from "./definitions";
import { hostTargetIssue, states, SupplyFailure, type Management } from "./managed";
import { authenticationLabel, validId, origin, type Declaration } from "./summary";
import { messagesAddress, responsesAddress, validEndpoint } from "./draft";
const props = defineProps<{
  target: Reference;
  directory: Directory;
  source: Declaration;
  managed?: Management;
  base: string;
}>();
const emit = defineEmits<{
  close: [];
  saved: [Management, string, string];
}>();
const { transport } = useWorkspaceApi();
const live = computed(() =>
  props.managed?.hostKey === props.target.host ? props.managed : undefined
);
const hostRevision = live.value?.revision;
const previous = props.target.local
  ? props.source.apiProviders[props.target.local]
  : undefined;
const definition = ref(previous?.definitionId ?? props.target.definition ?? "");
const name = ref(
  props.target.local ?? (live.value ? crypto.randomUUID() : definition.value)
);
const c = computed(() => props.directory.apiProviders[definition.value]);
const adopt = !!previous?.definitionId;
const title = adopt ? "采用最新定义" : previous ? "关联全局渠道" : "引用全局渠道";
const endpoint = ref(""),
  error = ref(""),
  saving = ref(false),
  confirmed = ref(false);
const comparison = computed(() =>
  previous && c.value
    ? compare(props.source, name.value, definition.value, c.value, live.value)
    : undefined
);
const choices = ref<Record<string, string[]>>({});
const allModels = computed(() => [
  ...new Set([
    ...Object.keys(previous?.modelMapping ?? {}),
    ...Object.keys(c.value?.modelMapping ?? {})
  ])
]);
const updates = computed(() =>
  Object.fromEntries(
    (comparison.value?.instances ?? []).flatMap(([id, p]) => {
      const next = choices.value[id] ?? [];
      return next.length === p.models.length && next.every((m) => p.models.includes(m))
        ? []
        : [[id, next]];
    })
  )
);
watch(
  c,
  () => {
    confirmed.value = false;
    error.value = "";
    if (!previous) {
      if (!live.value) name.value = definition.value;
      endpoint.value = "";
    }
    choices.value = Object.fromEntries(
      (comparison.value?.instances ?? []).map(([id, p]) => [
        id,
        p.models.filter((m) => Object.hasOwn(c.value.modelMapping, m))
      ])
    );
  },
  { immediate: true }
);
const targetAddress = computed(() =>
  c.value?.protocol === "openai_responses"
    ? responsesAddress(endpoint.value, true)
    : messagesAddress(endpoint.value, false, true)
);
const issues = computed(() => {
  if (live.value?.revision !== hostRevision)
    return ["Host 配置已更新，请关闭后重新核对。"];
  if (!c.value) return ["请选择全局渠道"];
  if (previous?.protocols || c.value.protocols)
    return ["多协议渠道请使用管理 API 采用或更新。"];
  if (!validId(name.value)) return ["请填写 Host 内渠道名"];
  if (!previous && Object.hasOwn(props.source.apiProviders, name.value))
    return ["本机名称已使用"];
  if (live.value && !previous && c.value.addressMode === "host") {
    const issue = hostTargetIssue(live.value, targetAddress.value);
    if (issue) return [issue];
  }
  if (
    !previous &&
    !live.value &&
    c.value.addressMode === "host" &&
    ((c.value.protocol === "openai_responses"
      ? !responsesAddress(endpoint.value, true)
      : !validEndpoint(endpoint.value)) ||
      (c.value.authentication === "none" && !endpoint.value.startsWith("http:")))
  )
    return ["请填写本机服务地址，免认证仅支持 127.0.0.1 回环 HTTP"];
  const list = [...(comparison.value?.issues ?? [])];
  if (adopt && Object.values(updates.value).some((models) => !models.length))
    list.push("请为每份受影响的实例选择至少一个实际模型。");
  return list;
});
const signal = new AbortController();
onBeforeUnmount(() => signal.abort());
async function confirm() {
  if (issues.value.length || saving.value || !confirmed.value) return;
  const local = name.value,
    def = c.value;
  if (!live.value) {
    const file =
      (props.source.deployment === "remote" ? "worker" : "builtin") +
      ".channel-" +
      (adopt ? "update" : "link") +
      ".fragment.json";
    downloadJSON(file, fragment(local, definition.value, def, adopt, updates.value));
    return;
  }
  saving.value = true;
  try {
    const result = await applyReference(
      props.base,
      signal.signal,
      transport,
      props.source.hostKey,
      hostRevision,
      local,
      definition.value,
      def,
      def.addressMode === "host" ? targetAddress.value : endpoint.value,
      previous,
      updates.value
    );
    if (!signal.signal.aborted) emit("saved", result, local, "channels");
  } catch (e) {
    error.value = e instanceof SupplyFailure ? e.message : "操作结果未知，请刷新核对。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <ElDrawer
    :model-value="true"
    :title="title"
    class="xa-detail"
    size="min(650px,100%)"
    @close="emit('close')"
  >
    <div class="llm editor ref-editor">
      <small
        >{{ source.hostKey }} · {{ origin(source) }}
        {{
          previous?.definitionRevision ? " · v" + previous.definitionRevision : ""
        }}</small
      >
      <label
        >全局渠道<select v-model="definition" :disabled="adopt">
          <option disabled value="">请选择</option>
          <option
            v-for="(item, id) in directory.apiProviders"
            :key="id"
            :disabled="!!item.protocols"
            :value="id"
          >
            {{ item.displayName }} · {{ id }} · v{{ item.definitionRevision }}
          </option>
        </select></label
      >
      <small v-if="live"
        >本地渠道 ID · {{ name }}{{ previous ? "" : "（自动生成）" }}</small
      >
      <label v-else
        >Host 内渠道名称<input
          v-model.trim="name"
          :disabled="!!previous"
          maxlength="64"
          @input="confirmed = false"
      /></label>
      <template v-if="c">
        <p>
          {{ c.endpoint || "Host 自选地址" }} ·
          {{ authenticationLabel(c.authentication) }} · v{{ c.definitionRevision }}
        </p>
        <label v-if="!previous && c.addressMode === 'host'"
          >{{ live ? "当前 Host 服务地址" : "模拟本机地址"
          }}<input
            v-model.trim="endpoint"
            :placeholder="
              c.protocol === 'openai_responses'
                ? 'https://api.openai.com/v1/responses'
                : 'http://127.0.0.1:18090/v1/messages'
            "
            @input="confirmed = false"
          /><code v-if="live">{{ targetAddress }}</code></label
        >
        <small v-if="live && previous"
          >当前目标 {{ live.apiProviders[name].endpoint }}</small
        >
        <h3>{{ previous ? "映射差异" : "模型映射" }}</h3>
        <div v-for="m in allModels" :key="m" class="ref-row">
          <b>{{ m }}</b
          ><span v-if="previous">{{ previous.modelMapping[m] ?? "新增" }} → </span
          ><span>{{ c.modelMapping[m] ?? "移除" }}</span>
        </div>
        <fieldset v-for="[key, p] in comparison?.instances" :key="key">
          <legend>{{ key }} · {{ p.maxParallel }} 份共享容量</legend>
          <div>
            当前 {{ p.models.join("、") }} ·
            {{ p.credentialConfigured ? "已配置凭据" : "无凭据" }}
          </div>
          <router-link v-if="live" :to="resourceLink('instances', source.hostKey, key)"
            >{{ states[live.providers[key].state] }} · 管理实例 →</router-link
          >
          <template v-if="adopt"
            ><label v-for="(_, m) in c.modelMapping" :key="m" class="check"
              ><input
                v-model="choices[key]"
                type="checkbox"
                :value="m"
                @change="confirmed = false"
              />{{ m }}</label
            ></template
          >
        </fieldset>
        <p v-if="!live">
          摘要无法证明真实地址或当前运行状态。核对原文件目标、认证及版本，保留凭据和身份。{{
            adopt
              ? "完整替换该渠道映射，仅调整列出的实例 models。"
              : "仅合并引用信息并核对显式认证。"
          }}
          先备份、合并到副本并执行
          --check。停接、排空并停机后部署，重启后重新核对摘要。片段不可独立运行。
        </p>
        <p v-else-if="adopt">
          所有相关实例必须先停用，保存后仍保持停用。保留凭据、配置容量和 Worker 身份。
        </p>
      </template>
      <p v-for="message in issues" :key="message" class="llm-warning">{{ message }}</p>
      <p v-if="error" class="llm-warning">{{ error }}</p>
      <label class="check"
        ><input
          v-model="confirmed"
          type="checkbox"
        />我已核对目标、认证、模型映射和相关实例</label
      >
      <div class="detail-actions">
        <button class="llm-button" @click="emit('close')">取消</button
        ><button
          class="solid-action"
          :disabled="saving || !!issues.length || !confirmed"
          @click="confirm"
        >
          {{ live ? "确认" + title : "下载配置片段" }}
        </button>
      </div>
    </div></ElDrawer
  >
</template>
<style scoped>
.ref-editor {
  display: grid;
  gap: 16px;
  overflow-wrap: anywhere;
}
.ref-row {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}
.ref-row b {
  flex: 1;
}
.ref-editor fieldset {
  display: grid;
  gap: 10px;
  min-width: 0;
  border: 1px solid var(--rv-border);
  border-radius: 12px;
  padding: 14px;
}
.ref-editor a {
  color: var(--rv-primary);
}
.ref-editor label.check {
  display: flex;
  align-items: center;
  gap: 9px;
}
.check input {
  width: 16px;
  height: 16px;
}
</style>
