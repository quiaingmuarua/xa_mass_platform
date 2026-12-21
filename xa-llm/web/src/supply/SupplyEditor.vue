<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { type resourceLink } from "../pages";
import { ElDrawer, ElMessage } from "element-plus";
import { demoKey } from "../preview/key";
import type { Pair } from "./onboarding";
import type { Directory } from "./definitions";
import MappingFields from "./MappingFields.vue";
import InstanceFields from "./InstanceFields.vue";
import AccountChannel from "./AccountChannel.vue";
import { validId, validMapping } from "./summary";
import { validEndpoint } from "./draft";
import {
  online,
  SupplyFailure,
  type Management,
  type EditSupply,
  type Verification
} from "./managed";
import type { Model } from "../shared/observations";

class InputError extends Error {}
export type AccountDraft = {
  id: string;
  count: number;
  usage: string;
  models: string[];
};
const props = defineProps<{
  view: Management;
  edit: EditSupply;
  catalog: Model[];
  directory?: Directory;
  base: string;
  adding?: {
    planned?: Record<string, Pair>;
    definition?: string;
    description?: string;
    draft?: AccountDraft;
    name: string;
    usage?: string;
    model?: string;
    candidates: string[];
    setup?: {
      target: {
        endpoint: string;
        authentication: string;
        modelMapping: Record<string, string>;
      };
      prepare: (signal: AbortSignal) => Promise<Management>;
      configure?: boolean;
      dirty?: boolean;
    };
  };
  back?: boolean;
  guided?: boolean;
  definitionLink?: ReturnType<typeof resourceLink>;
  versionDiff?: boolean;
}>();
const emit = defineEmits<{
  close: [];
  previous: [AccountDraft, string?];
  verified: [boolean];
  refresh: [];
  saved: [Management, string, string];
}>();
const demo = inject(demoKey, null);
const controller = new AbortController();
const initial = props.view;
const { action } = props.edit;
const draft = props.adding?.draft;
const id = draft?.id ?? props.edit.id ?? crypto.randomUUID();
const old = props.edit.id ? initial.providers[props.edit.id] : undefined;
const channel = ref(
  old?.apiProvider ?? props.edit.channel ?? Object.keys(initial.apiProviders)[0] ?? ""
);
const route = computed(() =>
  Object.hasOwn(initial.apiProviders, channel.value)
    ? initial.apiProviders[channel.value]
    : props.adding?.setup?.target
);
const awaitingTarget = computed(() => !!props.adding && !route.value);
const needsSelection = computed(
  () => !!props.adding && !props.adding.candidates.length
);
const endpoint = ref("");
const auth = ref("bearer");
const pairs = ref([["", ""]]);
const count = ref(old?.maxParallel ?? draft?.count ?? 1);
const usage = ref(old?.usageType ?? draft?.usage ?? props.adding?.usage ?? "");
function selectedModels() {
  const adding = props.adding;
  if (old) return [...old.models];
  if (!adding) return [];
  return (
    adding.draft?.models.filter((m) => adding.candidates.includes(m)) ??
    (adding.model && adding.candidates.includes(adding.model) ? [adding.model] : [])
  );
}
const models = ref(selectedModels());
const modelInfo = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
function modelLabel(id: string) {
  const definition = props.directory?.actualModels[id];
  const maker = definition?.modelProvider || props.adding?.planned?.[id]?.maker;
  const name = maker
    ? (props.directory?.modelProviders[maker]?.displayName ?? maker)
    : modelInfo.value.get(id)?.modelProvider;
  return name ?? "厂商未指定";
}
function modelName(id: string) {
  return (
    props.directory?.actualModels[id]?.displayName ||
    props.adding?.planned?.[id]?.displayName ||
    id
  );
}
function previous(selection?: string) {
  key.value = "";
  visible.value = false;
  confirmed.value = false;
  emit(
    "previous",
    { id, count: count.value, usage: usage.value, models: [...models.value] },
    selection
  );
}
const allowed = props.catalog.filter(
  (m) => m.allowed && !m.codingOnly && old?.models.includes(m.modelId)
);
const model = ref(allowed[0]?.modelId ?? "");
const visible = ref(false);
const key = ref("");
function suggestedCredential() {
  if (!channel.value) return "";
  return (
    "演示凭据 " +
    "ABCD"[
      Object.values(initial.providers).filter((p) => p.apiProvider === channel.value)
        .length % 4
    ]
  );
}
const credential = ref(suggestedCredential());
const confirmed = ref(false);
const saving = ref(false),
  dirty = ref(props.adding?.setup?.dirty ?? false),
  busy = ref(false),
  stale = ref(false),
  error = ref("");
watch(
  [models, count, usage, credential, key],
  () => {
    confirmed.value = false;
  },
  { flush: "sync" }
);
// Channel changes keep the drawer, form and capacity input mounted. Restore
// only the target's non-secret choices, never its credential or consent.
watch(
  () => props.edit.channel,
  (next) => {
    if (!props.adding) return;
    channel.value = next ?? "";
    key.value = "";
    visible.value = false;
    confirmed.value = false;
    credential.value = suggestedCredential();
    count.value = props.adding.draft?.count ?? count.value;
    usage.value = props.adding.draft?.usage ?? props.adding.usage ?? "";
    models.value = selectedModels();
    error.value = "";
  }
);
const recovery = ref("");
async function checkSaved() {
  if (saving.value) return;
  if (action !== "create") {
    emit("refresh");
    return;
  }
  saving.value = true;
  try {
    const current = demo
      ? demo.managed()
      : await online(props.base, controller.signal)();
    if (controller.signal.aborted) return;
    if (
      !current ||
      !("providers" in current) ||
      !current.available ||
      current.hostKey !== initial.hostKey
    )
      throw new SupplyFailure("unknown");
    const p = current.providers[id];
    recovery.value = p
      ? "已找到该账号 · " +
        p.models.join("、") +
        " · 并发 " +
        p.maxParallel +
        "。密钥无法回读，请核对账号详情。"
      : "当前 Host 未查到这份账号。请核对已保存的渠道，确认后再继续。";
  } catch {
    recovery.value = "未能读取当前 Host，请稍后重新核对。";
  } finally {
    saving.value = false;
  }
}
const verification = ref<Verification>();
const editing = action === "create" || action === "configure";
const needsKey = action === "create" || props.edit.replace;
const title = {
  channel: "新建本机服务",
  create: "添加账号",
  enable: "启用实例",
  disable: "停用实例",
  verify: "验证上游",
  configure: needsKey ? "替换 API Key" : "编辑配置"
}[action];
const submitTitle = {
  channel: "创建渠道",
  create: "保存账号",
  enable: "启用并参与调度",
  disable: "停用并排空",
  verify: "确认验证一次",
  configure: old?.enabled ? "保存并恢复服务" : "保存修改"
}[action];
const reasons: Record<string, string> = {
  authentication: "认证失败或权限不足",
  not_found: "地址或模型不可用",
  rate_limit: "供应商限流",
  upstream: "上游服务异常",
  network: "网络或 TLS 失败",
  address: "地址受限或无法解析",
  timeout: "请求超时，结果未确认",
  invalid_response: "响应格式或大小不符合要求",
  rejected: "请求被拒绝"
};
function discard() {
  return (
    !saving.value &&
    (stale.value || !dirty.value || window.confirm("放弃当前未保存的修改？"))
  );
}
function close() {
  if (discard()) {
    key.value = "";
    emit("close");
  }
}
onBeforeRouteLeave(discard);
onBeforeRouteUpdate(discard);
onBeforeUnmount(() => {
  controller.abort();
  key.value = "";
});
function input(edit: EditSupply) {
  const data: Record<string, unknown> = { revision: initial.revision };
  if (!validId(id)) throw new InputError("账号标识无效，请刷新核对");
  if (edit.action === "channel") {
    const mapping = Object.fromEntries(pairs.value);
    if (
      !validEndpoint(endpoint.value) ||
      !endpoint.value.startsWith("https:") ||
      new URL(endpoint.value).port
    )
      throw new InputError("请填写公网 HTTPS 443 的完整 Messages 地址");
    if (Object.keys(mapping).length !== pairs.value.length || !validMapping(mapping))
      throw new InputError("请填写 1–100 组有效、唯一且不串联的映射");
    Object.assign(data, {
      id,
      endpoint: endpoint.value,
      authentication: auth.value,
      modelMapping: mapping
    });
  } else if (edit.action === "verify") {
    if (!allowed.some((m) => m.modelId === model.value))
      throw new InputError("没有可验证的已授权普通模型");
    data.model = model.value;
  } else if (edit.action === "create" || edit.action === "configure") {
    if (!route.value || needsSelection.value)
      throw new InputError("请选择可供给模型的 API 渠道");
    if (
      !confirmed.value ||
      !models.value.length ||
      !models.value.every(
        (m) =>
          route.value &&
          Object.hasOwn(route.value.modelMapping, m) &&
          (!props.adding || props.adding.candidates.includes(m))
      )
    )
      throw new InputError("请选择模型并确认使用条件");
    const sum =
      Object.values(initial.providers).reduce((n, p) => n + p.maxParallel, 0) -
      (old?.maxParallel ?? 0) +
      count.value;
    if (!Number.isInteger(count.value) || count.value < 1 || sum > 15000)
      throw new InputError("实例预算须为正整数，Host 合计不超过 15000");
    Object.assign(data, {
      maxParallel: count.value,
      models: models.value,
      usageType: usage.value
    });
    if (edit.action === "create")
      Object.assign(data, { id, apiProvider: channel.value });
    if (needsKey) {
      if (demo) data.demoCredential = credential.value;
      else {
        if (!/^[!-~]{1,4096}$/.test(key.value))
          throw new InputError("请检查 Key 的长度和格式");
        data.apiKey = key.value;
      }
    }
  }
  return data;
}
async function submit(stop = false) {
  if (saving.value || stale.value) return;
  const edit: EditSupply = stop ? { action: "disable", id } : props.edit;
  saving.value = true;
  error.value = "";
  busy.value = false;
  verification.value = undefined;
  let preparedSetup = false;
  try {
    const body = input(edit);
    key.value = "";
    visible.value = false;
    if (props.adding?.setup) {
      // Keep the secret out of all service/definition writes. Use the
      // confirmed Host revision to reject concurrent target changes.
      preparedSetup = true;
      const prepared = await props.adding.setup.prepare(controller.signal);
      if (controller.signal.aborted) return;
      body.revision = prepared.revision;
    }
    const result = demo
      ? demo.modify(edit, body)
      : await online(props.base, controller.signal)(edit, body);
    if (controller.signal.aborted) return;
    if (!result) throw new SupplyFailure("unknown");
    dirty.value = false;
    if ("passed" in result) {
      verification.value = result;
      emit("verified", result.passed);
      return;
    }
    if (!props.guided && !props.adding)
      ElMessage.success(
        edit.action === "channel"
          ? "渠道已创建"
          : edit.action === "create"
            ? "实例已保存，默认停用"
            : stop
              ? "已停止接收，请排空后重新编辑"
              : "已更新，请核对当前路由"
      );
    emit("saved", result, id, edit.action === "channel" ? "channels" : "instances");
  } catch (e) {
    if (controller.signal.aborted) return;
    busy.value =
      e instanceof SupplyFailure &&
      e.code === "busy" &&
      action === "configure" &&
      !!old?.enabled;
    stale.value =
      preparedSetup ||
      !(e instanceof SupplyFailure || e instanceof InputError) ||
      (e instanceof SupplyFailure &&
        [
          "unknown",
          "revision_conflict",
          "install_failed",
          "save_failed",
          "storage_unavailable"
        ].includes(e.code));
    error.value =
      e instanceof SupplyFailure || e instanceof InputError
        ? e.message
        : "请求结果未确认，请关闭后刷新，不要重复提交。";
    if (preparedSetup) {
      error.value += " 已保存的配置会保留。请刷新核对服务与账号，再继续添加。";
    }
    if (stale.value && action === "create") {
      confirmed.value = false;
      error.value += " 核对账号 ID · " + id;
    }
  } finally {
    key.value = "";
    saving.value = false;
  }
}
</script>
<template>
  <ElDrawer
    class="xa-detail"
    :title="title"
    :close-on-click-modal="false"
    :model-value="true"
    size="min(600px,100%)"
    :before-close="close"
  >
    <form
      id="supply-edit"
      autocomplete="off"
      class="llm editor online-editor"
      @submit.prevent="submit()"
      @keydown.enter="
        ($event.target as HTMLElement).tagName === 'INPUT' && $event.preventDefault()
      "
      @input="dirty = true"
      @change="dirty = true"
    >
      <small
        >{{ demo ? "本地模拟 · 仅使用演示凭据" : "在线管理" }} ·
        {{ initial.hostKey }}</small
      >
      <fieldset class="edit-body" :disabled="saving || stale">
        <template v-if="action === 'channel'">
          <small>本机渠道 ID 自动生成。保存服务后，再为它添加账号。</small>
          <label
            >Endpoint · Anthropic Messages<input
              v-model.trim="endpoint"
              type="url"
              required
              placeholder="https://gateway.example.com/v1/messages"
          /></label>
          <label
            >认证方式<select v-model="auth">
              <option value="bearer">Bearer</option>
              <option value="x-api-key">x-api-key</option>
            </select></label
          >
          <small
            >仅支持公网 HTTPS
            443。保存后地址、认证和映射固定。请勿在地址中放置凭据。</small
          >
          <MappingFields
            v-model="pairs"
            :catalog="catalog.map((m) => m.modelId)"
            @changed="dirty = true"
          />
        </template>
        <template v-else>
          <label v-if="action === 'create' && !adding"
            >API 渠道<select
              v-model="channel"
              @change="
                models = [];
                key = '';
                visible = false;
                confirmed = false;
              "
            >
              <option v-for="(_, name) in initial.apiProviders" :key="name">
                {{ initial.apiProviders[name].endpoint }} · {{ name }}
              </option>
            </select></label
          >
          <AccountChannel
            v-if="adding?.definition !== undefined && directory"
            :directory="directory"
            :selected="adding.definition"
            :model="adding.model"
            @select="previous($event)"
            @create="previous('')"
          />
          <slot name="selection" />
          <div v-if="route" class="target">
            <div v-if="adding && adding.definition === undefined" class="service-title">
              <strong>{{ adding.name }}</strong>
              <button v-if="back" type="button" class="llm-text" @click="previous()">
                切换渠道
              </button>
            </div>
            <span v-if="versionDiff" class="llm-warning"
              >当前使用 Host 已采用的旧版映射，个人 Key
              只可选两版共同支持的模型。升级请前往 Host 渠道。</span
            >
            <small
              >{{ adding?.description || "上游请求地址" }} ·
              {{ route?.authentication === "bearer" ? "Bearer" : "x-api-key" }}
              认证</small
            >
            <code>{{ route?.endpoint }}</code>
            <small v-if="!adding || !demo"
              >该地址将接收上游 API Key 和模型输入，请核对完整地址。</small
            >
          </div>
          <small v-if="old">账号 ID · {{ id }}</small>
          <template v-if="editing">
            <label v-if="needsKey && demo"
              >演示凭据<select
                v-model="credential"
                :disabled="needsSelection"
                aria-label="演示凭据"
              >
                <option v-if="awaitingTarget" value="" disabled>选择渠道后可用</option>
                <option v-for="letter in ['A', 'B', 'C', 'D']" :key="letter">
                  演示凭据 {{ letter }}
                </option>
              </select></label
            >
            <div v-else-if="needsKey" class="secret-field">
              <label for="upstream-key">上游 API Key</label>
              <input
                id="upstream-key"
                v-model="key"
                :disabled="needsSelection"
                :type="visible ? 'text' : 'password'"
                required
                autocomplete="new-password"
                autocapitalize="off"
                :spellcheck="false"
                :placeholder="
                  awaitingTarget
                    ? '选择渠道后输入供应商 API Key'
                    : '请输入供应商 API Key'
                "
              />
              <button
                class="llm-text reveal"
                type="button"
                :disabled="needsSelection"
                :aria-pressed="visible"
                @click="visible = !visible"
              >
                {{ visible ? "隐藏" : "显示" }}
              </button>
            </div>
            <small v-if="needsKey && !demo"
              >保存后无法回读，由 {{ initial.hostKey }} 保管。<template
                v-if="edit.replace"
                >请在供应商侧撤销旧 Key。</template
              ></small
            >
            <InstanceFields
              v-model:models="models"
              v-model:count="count"
              v-model:usage="usage"
              :advanced="!!adding"
              :awaiting-target="awaitingTarget"
              :candidates="adding?.candidates ?? Object.keys(route?.modelMapping ?? {})"
            >
              <template v-if="adding" #model="{ model: m }">
                <b>{{ modelName(m) }}</b>
                <small
                  >{{ modelLabel(m) }} ·
                  {{
                    modelInfo.has(m)
                      ? modelInfo.get(m)?.codingOnly
                        ? "仅编码"
                        : "通用"
                      : "未上架"
                  }}</small
                >
              </template>
              <template v-if="adding" #identity>
                <b>实际模型 → 上游请求模型</b>
                <code v-for="m in adding.candidates" :key="m"
                  >{{ m }} → {{ route?.modelMapping[m] }}</code
                >
                <small>以下标识由系统管理，无需填写</small>
                <code>本地渠道 ID · {{ channel }}</code>
                <code>账号 ID · {{ id }}</code>
                <router-link v-if="definitionLink" :to="definitionLink"
                  >编辑渠道映射</router-link
                >
              </template>
            </InstanceFields>
            <slot name="setup" />
            <button
              v-if="adding?.setup?.configure"
              class="llm-text"
              type="button"
              @click="previous()"
            >
              核对渠道配置
            </button>
            <small v-if="!adding && !old">系统自动分配账号 ID</small>
            <small v-if="!adding">{{
              old?.enabled
                ? "仅在实例空闲时自动停接、修改、恢复。繁忙时保持原服务。"
                : "保存后保持停用，可单独验证或启用。"
            }}</small>
            <small v-else>新账号默认停用。保存后可先验证，再单独启用。</small>
          </template>
          <template v-if="action === 'verify'">
            <label
              >验证模型<select v-model="model" required>
                <option v-for="m in allowed" :key="m.modelId">{{ m.modelId }}</option>
              </select></label
            >
            <div v-if="model">{{ model }} → {{ route?.modelMapping[model] }}</div>
            <p v-else>仅能验证已上架且本人获准使用的普通模型。可以跳过验证直接启用。</p>
            <p class="llm-warning">
              {{
                demo
                  ? "模拟请求，不连接供应商。"
                  : "将发送一次固定的 Messages 请求，最多输出 8 个 Token，可能产生实际费用。"
              }}
            </p>
            <section v-if="verification" role="status" class="target">
              <b>{{
                verification.passed
                  ? "上游验证成功"
                  : (reasons[verification.result] ?? "验证未通过")
              }}</b
              ><span
                >HTTP {{ verification.status || "—" }} ·
                {{ verification.durationMillis }} ms</span
              >
              <code
                >请求 {{ verification.upstreamRequestModel || "—" }} · 返回
                {{ verification.upstreamModel || "—" }}</code
              >
            </section>
          </template>
          <template v-if="action === 'enable' || editing">
            <div v-if="!adding && models.length" class="mapping">
              <div v-for="m in models" :key="m">
                <code>{{ m }} → {{ route?.modelMapping[m] }}</code>
                <small
                  >{{ modelLabel(m) }} ·
                  {{
                    modelInfo.has(m)
                      ? modelInfo.get(m)?.codingOnly
                        ? "仅编码"
                        : "通用 Messages"
                      : "未上架"
                  }}</small
                >
              </div>
            </div>
            <small v-if="!adding"
              >同一实际模型的供给可能共同参与调度。若用途、用户范围或数据处理条件不同，请使用独立实际模型
              ID。</small
            >
            <label class="choice"
              ><input
                v-model="confirmed"
                :disabled="needsSelection"
                type="checkbox"
                required
              />已核对上游地址及资源使用条件，确认用途、用户范围和数据处理要求相容。</label
            >
          </template>
          <p v-if="action === 'enable'">
            启用 {{ count }} 份执行容量。无需先验证，启用后即可参与调度。
          </p>
          <p v-if="action === 'disable'">
            立即停止该实例接收新执行，已接管的请求自然完成。少量尚未交付的请求可能失败。
          </p>
        </template>
      </fieldset>
    </form>
    <template #footer>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="recovery" role="status">{{ recovery }}</p>
      <div class="detail-actions">
        <button class="llm-text" :disabled="saving" @click="close">
          {{ verification ? "完成" : "取消" }}
        </button>
        <button v-if="stale" class="llm-button" :disabled="saving" @click="checkSaved">
          刷新核对
        </button>

        <button v-if="busy" class="llm-button" :disabled="saving" @click="submit(true)">
          放弃修改，停用并排空
        </button>
        <button
          v-if="!verification && !stale"
          class="solid-action"
          form="supply-edit"
          type="submit"
          :disabled="
            saving ||
            needsSelection ||
            (action === 'verify' && !model) ||
            (editing && !models.length)
          "
        >
          {{ saving ? "处理中…" : submitTitle }}
        </button>
      </div>
    </template>
  </ElDrawer>
</template>
<style scoped>
.solid-action:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.online-editor .edit-body {
  display: contents;
}
.online-editor code {
  overflow-wrap: anywhere;
}
.online-editor {
  display: grid;
  gap: 16px;
  grid-template-columns: minmax(0, 1fr);
}
.target {
  display: grid;
  gap: 9px;
  background: var(--rv-bg);
  padding: 16px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  overflow-wrap: anywhere;
}
.mapping,
.mapping > div {
  display: grid;
  gap: 5px;
  overflow-wrap: anywhere;
}
.service-title {
  display: flex;
  justify-content: space-between;
  gap: 14px;
  align-items: center;
  font-size: 17px;
}
.service-title button {
  flex: none;
  font-size: 14px;
}
.secret-field {
  display: grid;
  gap: 7px;
  position: relative;
}
.xa-detail .editor .secret-field input {
  padding-right: 58px;
}
.reveal {
  line-height: 20px;
  position: absolute;
  right: 12px;
  bottom: 10px;
}
.online-editor .llm-text {
  justify-self: start;
}
.online-editor .choice {
  line-height: 1.6;
}
.online-editor .target {
  gap: 4px;
  background: var(--rv-primary-soft);
}
.online-editor .target code {
  margin-top: 4px;
}
.online-editor :deep(.available-models b) {
  font-weight: 550;
}
.online-editor :deep(.available-models small) {
  font-size: 12px;
}
small {
  line-height: 1.65;
  color: var(--rv-text-secondary);
}
code {
  font-size: 13px;
}
</style>
