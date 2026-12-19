<script setup lang="ts">
import {
  computed,
  inject,
  nextTick,
  watch,
  ref,
  onBeforeUnmount,
  shallowRef
} from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { ElDrawer } from "element-plus";
import { Plus, Close } from "@element-plus/icons-vue";
import { demoKey } from "../preview/key";
import { inspect } from "./onboarding";
import ServiceModels from "./ServiceModels.vue";
import { resolveReference, type Preset, type SuggestedPair } from "./references";
import { validId } from "./summary";
import { declared, SupplyFailure, type Management } from "./managed";
import { validEndpoint } from "./draft";
import {
  definitionWriter,
  applyReference,
  compare,
  type Directory
} from "./definitions";
import type { Model } from "../shared/observations";
const props = defineProps<{
  view: Management;
  directory: Directory;
  base: string;
  catalog: Model[];
  personal: boolean;
  model?: string;
  preset?: Preset;
  draft?: ServiceDraft;
  definition?: string;
  local?: string;
}>();
export type ServiceDraft = {
  pairs: SuggestedPair[];
  title: string;
  id: string;
  hostId: string;
  endpoint: string;
  auth: string;
  custom: boolean;
};
const emit = defineEmits<{
  close: [];
  back: [ServiceDraft];
  changed: [Directory];
  ready: [Management, string, string[]];
  refresh: [];
}>();
const demo = inject(demoKey, null);
const abort = new AbortController();
onBeforeUnmount(() => abort.abort());
const initial = props.view;
const directory = shallowRef(props.directory);
const existing = props.definition
  ? directory.value.apiProviders[props.definition]
  : undefined;
const prior = props.local ? initial.apiProviders[props.local] : undefined;
const preset = ref(props.preset);
const id = ref(props.definition ?? props.preset?.id ?? props.local ?? "");
const title = ref(existing?.displayName ?? props.preset?.name ?? "");
const hostId = ref(props.local ?? "");
const endpoint = ref(
  existing?.endpoint ?? prior?.endpoint ?? props.preset?.endpoint ?? ""
);
const auth = ref(
  existing?.authentication ?? prior?.authentication ?? props.preset?.auth ?? "bearer"
);
const localId = computed(() => hostId.value || id.value);
const byId = new Map(props.catalog.map((m) => [m.modelId, m]));
const known = computed(() => [
  ...new Set([...byId.keys(), ...Object.keys(directory.value.actualModels)])
]);
function makerOf(model: string) {
  return Object.hasOwn(directory.value.actualModels, model)
    ? directory.value.actualModels[model].modelProvider
    : undefined;
}
function pair(actual = "", upstream = ""): SuggestedPair {
  return {
    actual,
    upstream,
    maker: makerOf(actual) ?? byId.get(actual)?.modelProvider ?? "",
    makerName: ""
  };
}
// An installed channel keeps its own adopted version. Completing maker
// metadata must never adopt a newer mapping or change existing instances.
const installed = !!prior?.definitionId && prior.definitionId === props.definition;
const locked =
  installed && existing && prior
    ? Object.fromEntries(
        Object.entries(prior.modelMapping).filter(([id]) =>
          Object.hasOwn(existing.modelMapping, id)
        )
      )
    : (existing?.modelMapping ?? prior?.modelMapping);
const pairs = ref<SuggestedPair[]>(
  locked
    ? Object.entries(locked).map(([a, b]) => pair(a, b))
    : preset.value
      ? []
      : [pair(props.model)]
);
const advanced = ref(false);
const extra = ref<HTMLDetailsElement>();
const form = ref<HTMLFormElement>();
if (props.draft) {
  const d = props.draft;
  if (d.custom) preset.value = undefined;
  title.value = d.title;
  id.value = d.id;
  hostId.value = d.hostId;
  endpoint.value = d.endpoint;
  auth.value = d.auth as typeof auth.value;
  pairs.value = d.pairs;
} else if (preset.value && props.model) {
  for (const m of preset.value.models) {
    const candidate = resolveReference(
      m,
      props.directory.actualModels,
      props.catalog,
      preset.value.coding
    );
    if (!candidate.conflict && candidate.actual === props.model)
      pairs.value = [candidate];
  }
}
function expand(focus = true) {
  advanced.value = true;
  if (focus)
    void nextTick(() => {
      const field =
        extra.value?.querySelector<HTMLInputElement>(
          "input:invalid, input[aria-invalid=true]"
        ) ?? extra.value?.querySelector<HTMLInputElement>("input:not([readonly])");
      field?.focus();
    });
}
function alternatives(row: SuggestedPair) {
  const service = preset.value;
  const item = service?.models.find((m) => m.id === row.reference);
  if (!item || !service) return [];
  const ref = resolveReference(
    item,
    directory.value.actualModels,
    props.catalog,
    service.coding
  );
  if (!ref.conflict) return [];
  return ref.related.map((id) => {
    const local = byId.get(id);
    const maker = makerOf(id) ?? local?.modelProvider;
    const reason =
      maker && maker !== item.maker
        ? "厂商不同"
        : local && local.codingOnly !== service.coding
          ? "用途不同"
          : "";
    return {
      id,
      reason,
      description: !local ? "未上架" : local.codingOnly ? "仅编码" : "通用"
    };
  });
}
function actualChanged(i: number, value: string) {
  const old = pairs.value[i];
  const next = pair(value);
  pairs.value[i] = old.reference
    ? { ...old, actual: value, maker: next.maker || old.maker }
    : next;
}
function addRow() {
  pairs.value.push(pair());
  dirty.value = true;
  expand();
}
const review = ref(false),
  busy = ref(false),
  error = ref(""),
  dirty = ref(false),
  completed = ref<string[]>([]);
const pending = computed(() =>
  inspect(
    pairs.value,
    directory.value,
    props.catalog,
    !!preset.value?.coding,
    props.personal
  )
);
const conflicts = computed(() => {
  const errors = [...pending.value.problems];
  for (const row of pairs.value) {
    const item = preset.value?.models.find((m) => m.id === row.reference);
    if (item && row.actual) {
      if (
        byId.get(row.actual)?.modelProvider &&
        byId.get(row.actual)?.modelProvider !== item.maker
      )
        errors.push(row.actual + " 的目录厂商不同，请核对实际模型");
      const maker = makerOf(row.actual) ?? row.maker;
      if (maker !== item.maker)
        errors.push(row.actual + " 的厂商不同，请另选实际模型或移除此项");
      if (
        byId.has(row.actual) &&
        byId.get(row.actual)?.codingOnly !== preset.value?.coding
      )
        errors.push(row.actual + " 的使用条件不同，请确认独立的实际模型 ID");
    }
  }
  if (!validId(id.value) || !title.value.trim() || !validId(localId.value))
    errors.push("请填写服务名称、渠道 ID 和本机 ID");
  if (!existing && Object.hasOwn(directory.value.apiProviders, id.value))
    errors.push("全局渠道 ID 已使用，请返回选择已有渠道或修改 ID");
  if (!prior && Object.hasOwn(initial.apiProviders, localId.value))
    errors.push("本机 ID 已使用，请选择其他名称或返回核对已有渠道");
  if (
    !validEndpoint(endpoint.value) ||
    !endpoint.value.startsWith("https://") ||
    new URL(endpoint.value).port
  )
    errors.push("请填写公网 HTTPS 443 的完整 Messages 地址");
  if (prior && existing && !installed)
    errors.push(
      ...compare(declared(initial), localId.value, id.value, existing, initial).issues
    );
  if (prior && !installed)
    for (const p of Object.values(initial.providers))
      if (
        p.apiProvider === localId.value &&
        (p.state !== "disabled" ||
          p.verifying ||
          p.activeExecutions ||
          p.installedWorkers)
      ) {
        errors.push("关联已有渠道前，请先停用相关实例，等待排空和验证结束");
        break;
      }
  return errors;
});
const definitions = computed(() =>
  Object.entries(directory.value.apiProviders).filter(
    ([, c]) =>
      c.addressMode === "fixed" &&
      c.endpoint === endpoint.value &&
      c.authentication === auth.value
  )
);
watch(
  conflicts,
  (problems) => {
    if (preset.value && problems.length && pairs.value.length) expand(false);
  },
  { immediate: true }
);
const write = definitionWriter(props.base, abort.signal, demo);
function allowExit() {
  return (
    !busy.value &&
    (!dirty.value || window.confirm("离开后放弃未提交内容，已保存的定义仍然保留。"))
  );
}
onBeforeRouteLeave(allowExit);
onBeforeRouteUpdate(allowExit);
function close(back = false) {
  if (busy.value || (!back && !allowExit())) return;
  if (back)
    emit("back", {
      pairs: pairs.value,
      title: title.value,
      id: id.value,
      hostId: hostId.value,
      endpoint: endpoint.value,
      auth: auth.value,
      custom: !preset.value
    });
  else emit("close");
}
async function submit() {
  if (busy.value || error.value) return;
  if (conflicts.value.length) {
    expand();
    return;
  }
  if (!review.value) {
    review.value = true;
    void nextTick(() => form.value?.scrollIntoView?.({ block: "start" }));
    return;
  }
  const change = pending.value;
  busy.value = true;
  const record = (d: Directory, what: string) => {
    if (abort.signal.aborted) throw new SupplyFailure("expired");
    directory.value = d;
    completed.value.push(what);
    emit("changed", d);
  };
  try {
    if (
      props.directory.revision !== directory.value.revision ||
      initial.revision !== props.view.revision
    )
      throw new SupplyFailure("revision_conflict");
    for (const [key, displayName] of change.makers)
      record(
        await write(
          "model-providers",
          key,
          { displayName },
          directory.value.revision,
          true
        ),
        "厂商 " + key
      );
    for (const m of change.models.values())
      record(
        await write(
          "actual-models",
          m.id,
          {
            modelProvider: m.maker,
            ...(m.displayName ? { displayName: m.displayName } : {})
          },
          directory.value.revision,
          !m.update
        ),
        "模型 " + m.id
      );
    if (installed) {
      dirty.value = false;
      emit("ready", initial, localId.value, []);
      return;
    }
    if (!existing)
      record(
        await write(
          "api-providers",
          id.value,
          {
            displayName: title.value,
            addressMode: "fixed",
            endpoint: endpoint.value,
            authentication: auth.value,
            modelMapping: change.mapping
          },
          directory.value.revision,
          true
        ),
        "渠道 " + id.value
      );
    const def = directory.value.apiProviders[id.value];
    const result = await applyReference(
      props.base,
      abort.signal,
      demo,
      initial.hostKey,
      initial.revision,
      localId.value,
      id.value,
      def,
      endpoint.value,
      prior
    );
    if (!abort.signal.aborted) {
      dirty.value = false;
      emit("ready", result, localId.value, locked ? [] : Object.keys(change.mapping));
    }
  } catch (e) {
    if (!abort.signal.aborted)
      error.value =
        e instanceof SupplyFailure
          ? e.message
          : "操作结果未确认，请读取实际状态，勿重复提交。";
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <ElDrawer
    class="xa-detail"
    size="min(670px,100%)"
    :model-value="true"
    :title="
      review
        ? '确认接入配置'
        : installed
          ? '补齐已引用模型的厂商'
          : existing
            ? '引用已有服务'
            : prior
              ? '关联本机渠道'
              : '配置服务'
    "
    :before-close="() => close()"
    :close-on-click-modal="false"
  >
    <form
      id="register-service"
      ref="form"
      class="llm editor connect-form"
      @keydown.enter="
        ($event.target as HTMLElement).tagName === 'INPUT' && $event.preventDefault()
      "
      @submit.prevent="submit"
      @input="dirty = true"
      @change="dirty = true"
    >
      <span class="connect-crumb"
        >{{ demo ? "本地模拟 · " : "" }}{{ initial.hostKey }} / 服务配置与模型 →
        添加账号 → 启用</span
      >
      <p v-if="preset?.coding" class="llm-warning">
        OpenCode Go
        用于编码代理。请使用独立的仅编码模型并保留客户端会话，核对订阅范围及超额余额设置。未上架的模型需在上架时核对用途。
      </p>
      <template v-if="!review">
        <div v-if="preset" class="connect-row">
          <strong>{{ preset.name }}</strong
          ><a :href="preset.docs" target="_blank" rel="noreferrer">官方说明 ↗</a>
          <button
            type="button"
            class="llm-text"
            @click="
              preset = undefined;
              advanced = true;
              title = '';
              id = '';
              dirty = true;
            "
          >
            改为自定义服务
          </button>
        </div>
        <ServiceModels
          v-if="preset"
          v-model="pairs"
          :preset="preset"
          :directory="directory"
          :catalog="catalog"
          @changed="dirty = true"
          @resolve="expand"
        />
        <button
          v-if="preset"
          class="llm-button"
          type="button"
          :disabled="pairs.length >= 100"
          @click="addRow"
        >
          <Plus />添加未收录模型
        </button>
        <details
          ref="extra"
          :class="{ technical: !!preset }"
          :open="!preset || advanced"
          @toggle="advanced = ($event.target as HTMLDetailsElement).open"
        >
          <summary v-if="preset">高级设置 · 渠道身份、地址与模型映射</summary>
          <summary v-else>服务配置</summary>
          <div class="fields">
            <label
              >服务名称<input
                v-model.trim="title"
                :readonly="!!existing || !!preset"
                maxlength="128"
                required
                placeholder="服务显示名称"
            /></label>
            <label
              >全局渠道 ID<input
                v-model.trim="id"
                :readonly="!!existing"
                :aria-invalid="!existing && Object.hasOwn(directory.apiProviders, id)"
                maxlength="64"
                required
                placeholder="service-id"
            /></label>
          </div>
          <label
            >完整 Messages 地址<input
              v-model.trim="endpoint"
              :readonly="!!locked || !!preset"
              type="url"
              placeholder="https://gateway.example.com/v1/messages"
              required
              autocomplete="off"
          /></label>
          <div class="fields">
            <label
              >认证方式<select v-model="auth" :disabled="!!locked || !!preset">
                <option value="bearer">Bearer</option>
                <option value="x-api-key">x-api-key</option>
              </select></label
            >
            <label
              >Host 本地渠道 ID<input
                v-model.trim="hostId"
                :readonly="!!prior"
                :aria-invalid="!prior && Object.hasOwn(initial.apiProviders, localId)"
                :placeholder="id || '默认与全局 ID 相同'"
                maxlength="64"
            /></label>
          </div>
          <small>创建后目标和认证方式固定。地址中请勿填写密钥。</small>
          <p v-if="!existing && definitions.length" class="llm-warning">
            已有相同目标和认证方式的渠道
            {{
              definitions.map(([k]) => k).join("、")
            }}。可返回选择复用，继续将创建独立定义。
          </p>
          <h3>{{ preset ? "本次模型映射" : "模型范围" }}</h3>
          <small
            >请选择稳定的实际模型
            ID，渠道专用名称只填在上游请求模型中。映射不会自动上架或授权模型。</small
          >
          <datalist id="connect-models">
            <option v-for="key in known" :key="key" :value="key" />
          </datalist>
          <datalist id="connect-makers">
            <option v-for="(maker, k) in directory.modelProviders" :key="k" :value="k">
              {{ maker.displayName }}
            </option>
          </datalist>
          <section v-for="(row, i) in pairs" :key="i" class="connect-block">
            <template v-if="row.reference && alternatives(row).length">
              <strong>请为 {{ row.reference }} 确认实际模型，也可填写新 ID</strong>
              <button
                v-for="choice in alternatives(row)"
                :key="choice.id"
                class="llm-button"
                type="button"
                :disabled="!!choice.reason"
                :aria-pressed="choice.id === row.actual"
                @click="
                  actualChanged(i, choice.id);
                  dirty = true;
                "
              >
                {{ choice.id }} · {{ choice.description }} {{ choice.reason }}
              </button>
            </template>
            <div class="fields">
              <label
                >实际模型 ID<input
                  v-model.trim="row.actual"
                  list="connect-models"
                  :readonly="!!locked"
                  required
                  placeholder="选择或填写新 ID"
                  @input="
                    actualChanged(i, ($event.target as HTMLInputElement).value.trim())
                  "
              /></label>
              <label
                >上游请求模型<input
                  v-model.trim="row.upstream"
                  :readonly="!!locked"
                  required
                  placeholder="供应商的模型名称"
              /></label>
            </div>
            <div class="connect-row">
              <small v-if="row.actual"
                >{{
                  !byId.has(row.actual)
                    ? "未上架 · 可提前供给"
                    : byId.get(row.actual)?.codingOnly
                      ? "已上架 · 仅编码"
                      : "已上架 · 通用"
                }}
                {{ makerOf(row.actual) ? " · 厂商 " + makerOf(row.actual) : "" }}</small
              >
              <template v-if="!locked"
                ><button
                  class="llm-text"
                  type="button"
                  @click="
                    row.upstream = row.actual;
                    dirty = true;
                  "
                >
                  填入同名
                </button>
                <button
                  class="llm-text"
                  type="button"
                  aria-label="移除模型"
                  @click="
                    pairs.splice(i, 1);
                    dirty = true;
                  "
                >
                  <Close /></button
              ></template>
            </div>
            <div v-if="row.actual && !makerOf(row.actual)" class="fields">
              <label
                >模型厂商 ID<input
                  v-model.trim="row.maker"
                  list="connect-makers"
                  required
                  maxlength="64"
                  placeholder="选择或登记厂商"
              /></label>
              <label
                v-if="row.maker && !Object.hasOwn(directory.modelProviders, row.maker)"
                >新厂商显示名<input
                  v-model.trim="row.makerName"
                  :placeholder="row.maker"
                  maxlength="128"
              /></label>
            </div>
          </section>
          <button
            v-if="!locked && !preset"
            type="button"
            class="llm-button"
            :disabled="pairs.length >= 100"
            @click="
              pairs.push(pair());
              dirty = true;
            "
          >
            <Plus />添加模型
          </button>
        </details>
        <small v-if="preset && !pairs.length"
          >勾选本次要接入的模型。只有选中的映射会被登记。</small
        >
        <div v-else-if="conflicts.length" role="alert" class="llm-warning">
          {{ conflicts[0] }}
        </div>
      </template>
      <template v-else>
        <section class="connect-block">
          <b>{{ title }} · {{ id }}</b
          ><code>{{ endpoint }}</code
          ><span>{{ auth }} · {{ initial.hostKey }} / {{ localId }}</span>
          <div v-for="p in pairs" :key="p.actual">
            {{ p.maker }} · {{ p.actual }} → {{ p.upstream }} ·
            {{
              pending.unpublished.has(p.actual)
                ? "未上架"
                : byId.get(p.actual)?.codingOnly
                  ? "仅编码"
                  : "通用 Messages"
            }}
          </div>
        </section>
        <h3>本次操作</h3>
        <div v-for="[k, name] in pending.makers" :key="k">
          登记模型厂商 · {{ name }} ({{ k }})
        </div>
        <div v-for="m in pending.models.values()" :key="m.id">
          {{ m.update ? "补齐厂商" : "登记实际模型" }} · {{ m.id }} → {{ m.maker }}
        </div>
        <p v-if="pending.models.size && personal" class="llm-warning">
          登记后已有厂商归属将锁定。此前获准的用户可能通过已有 Key 访问符合条件的模型。
        </p>
        <div>{{ existing ? "复用" : "创建" }}全局渠道 · {{ id }}</div>
        <div>
          {{
            installed ? "保持已有引用" : prior ? "关联已有本地渠道" : "引用至当前 Host"
          }}
          · {{ localId }}
        </div>
        <small>配置逐项生效。退出后保留已保存的对象，不修改其他实例或用户授权。</small>
        <p v-for="done in completed" :key="done">✓ 已保存 {{ done }}</p>
      </template>
      <p v-if="error" class="llm-warning" role="alert">
        {{ error }} 已确认的配置会保留，刷新后请先选择已存在的对象。
      </p>
    </form>
    <template #footer
      ><div class="detail-actions">
        <button class="llm-text" :disabled="busy" @click="close()">取消</button>
        <button
          v-if="!error"
          class="llm-button"
          :disabled="busy"
          @click="review ? (review = false) : close(true)"
        >
          返回
        </button>
        <button v-if="error" class="llm-button" @click="emit('refresh')">
          刷新核对
        </button>
        <button
          v-else
          class="solid-action"
          form="register-service"
          :disabled="busy || !!conflicts.length"
        >
          {{ busy ? "提交中…" : review ? "确认并继续" : "检查配置" }}
        </button>
      </div></template
    >
  </ElDrawer>
</template>
<style scoped>
details {
  display: grid;
  gap: 14px;
  min-width: 0;
}
details > summary {
  cursor: pointer;
  font-weight: 600;
}
details:not(.technical) > summary {
  display: none;
}
details.technical > summary {
  font-weight: 500;
  color: var(--rv-primary);
}
details > * + * {
  margin-top: 12px;
}
</style>
