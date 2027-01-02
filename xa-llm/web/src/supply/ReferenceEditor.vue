<script setup lang="ts">
import { computed, ref, watch, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { resourceLink } from "../pages";
import { useWorkspaceApi } from "../shared/api";
import {
  compare,
  applyReference,
  hostAddress,
  localTarget,
  sameRoutes,
  type Endpoints,
  downloadJSON,
  fragment,
  type Directory,
  type Reference
} from "./definitions";
import { hostTargetIssue, states, SupplyFailure, type Management } from "./managed";
import { authenticationLabel, validId, origin, type Declaration } from "./summary";
import { nativeName, routeEntries, type Protocol } from "../shared/protocols";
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
const endpoints = ref<Endpoints>({});
const error = ref(""),
  saving = ref(false),
  confirmed = ref(false);
const comparison = computed(() =>
  previous && c.value
    ? compare(props.source, name.value, definition.value, c.value, live.value)
    : undefined
);
const oldRoutes = computed(() => {
  const installed = live.value?.apiProviders[name.value];
  return new Map(installed ? routeEntries(installed) : []);
});
const nextRoutes = computed(() => (c.value ? routeEntries(c.value) : []));
const resolved = computed(() =>
  Object.fromEntries(
    nextRoutes.value
      .filter(([p, r]) => r.addressMode === "host" && !oldRoutes.value.has(p))
      .map(([p]) => [p, hostAddress(p, endpoints.value[p])])
  )
);
function prior(p: Protocol) {
  return (
    oldRoutes.value.get(p) ??
    previous?.protocols?.[p] ??
    (!previous?.protocols && p === (c.value?.protocol ?? "anthropic_messages")
      ? previous
      : undefined)
  );
}
watch(
  c,
  () => {
    confirmed.value = false;
    error.value = "";
    endpoints.value = {};
    if (!previous && !live.value) name.value = definition.value;
  },
  { immediate: true }
);
const issues = computed(() => {
  if (live.value?.revision !== hostRevision)
    return ["Host 配置已更新，请关闭后重新核对。"];
  if (!c.value) return ["请选择全局渠道"];
  if (!validId(name.value)) return ["请填写 Host 内渠道名"];
  if (!previous && Object.hasOwn(props.source.apiProviders, name.value))
    return ["本机名称已使用"];
  if (!live.value && (c.value.protocols || previous?.protocols))
    return ["请在独立 Host 配置向导中生成新引用，保留原账号及凭据。"];
  if (adopt && live.value?.requireQualifiedChannels && c.value.protocol === "seedance")
    return ["视频账号保留原渠道，请为新版本创建独立引用。"];
  const list = [...(comparison.value?.issues ?? [])];
  for (const [p, url] of Object.entries(resolved.value)) {
    const issue = live.value
      ? hostTargetIssue(live.value, url)
      : !url
        ? "请填写服务地址"
        : "";
    if (issue) list.push(nativeName(p) + " · " + issue);
  }
  for (const [id] of comparison.value?.instances ?? []) {
    const v = live.value?.providers[id]?.video;
    if (v && (v.queued || v.running || v.uncertain))
      list.push(id + " · 请先完成已有视频任务及对账");
  }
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
    downloadJSON(file, fragment(local, definition.value, def, adopt, {}));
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
      resolved.value,
      previous
    );
    const addresses = {
      ...Object.fromEntries([...oldRoutes.value].map(([key, r]) => [key, r.endpoint])),
      ...resolved.value
    };
    if (
      !sameRoutes(
        localTarget(definition.value, def, addresses),
        result.apiProviders[local]
      )
    )
      throw new SupplyFailure("revision_conflict");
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
            :disabled="!live && !!item.protocols"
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
        <strong
          >渠道 v{{ c.definitionRevision }} ·
          {{ previous ? "采用差异" : "配置预览" }}</strong
        >
        <section v-for="[protocol, r] in nextRoutes" :key="protocol">
          <b
            >{{ nativeName(protocol) }} · {{ authenticationLabel(r.authentication) }}
            {{ prior(protocol) ? "" : " · 新增" }}</b
          >
          <label v-if="Object.hasOwn(resolved, protocol)">
            {{ nativeName(protocol) }} 服务地址<input
              v-model.trim="endpoints[protocol]"
              maxlength="2048"
              autocomplete="off"
              @input="confirmed = false"
            />
          </label>
          <code>{{
            r.endpoint ||
            oldRoutes.get(protocol)?.endpoint ||
            resolved[protocol] ||
            "由 Host 指定"
          }}</code>
          <div v-for="(up, m) in r.modelMapping" :key="m" class="ref-row">
            <b>{{ m }}</b
            ><span>{{ prior(protocol)?.modelMapping[m] === up ? "保留" : "新增" }}</span
            ><span>{{ up }}</span>
          </div>
        </section>
        <fieldset v-for="[key, p] in comparison?.instances" :key="key">
          <legend>{{ key }} · {{ p.maxParallel }} 份共享容量</legend>
          <div>
            当前 {{ p.models.join("、") }} ·
            {{ p.credentialConfigured ? "已配置凭据" : "无凭据" }}
          </div>
          <router-link v-if="live" :to="resourceLink('instances', source.hostKey, key)"
            >{{ states[live.providers[key].state] }} · 管理实例 →</router-link
          >
          <small v-if="adopt">采用只更新本机渠道，已选协议和型号保持不变。</small>
        </fieldset>
        <p v-if="!live">
          摘要无法证明真实地址或当前运行状态。核对原文件目标、认证及版本，保留凭据和身份。{{
            adopt
              ? "完整替换该渠道映射，保留已有账号的能力范围。"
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
