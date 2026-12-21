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
import SupplyEditor, { type AccountDraft } from "./SupplyEditor.vue";
import ServiceModels from "./ServiceModels.vue";
import {
  presets,
  templatePairs,
  resolveReference,
  type Preset,
  type SuggestedPair
} from "./references";
import { validId } from "./summary";
import { declared, SupplyFailure, type Management } from "./managed";
import { validEndpoint } from "./draft";
import {
  definitionWriter,
  prepareAccountChannel,
  compare,
  type Directory
} from "./definitions";
import type { Model } from "../shared/observations";
const props = defineProps<{
  view?: Management;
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
  account?: AccountDraft;
  endpoint: string;
  auth: string;
  custom: boolean;
};
const emit = defineEmits<{
  close: [];
  back: [ServiceDraft, string?];
  changed: [Directory];
  saved: [Management, string, string];
  created: [string];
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
const prior = props.local ? initial?.apiProviders[props.local] : undefined;
const preset = ref(props.preset);
const id = ref(props.definition ?? props.preset?.id ?? props.local ?? "");
const title = ref(existing?.displayName ?? props.preset?.name ?? "");
const localId =
  props.local ?? props.draft?.hostId ?? (initial ? crypto.randomUUID() : "");
const account = shallowRef(props.draft?.account);
const endpoint = ref(
  existing?.endpoint ?? prior?.endpoint ?? props.preset?.endpoint ?? ""
);
const auth = ref(
  existing?.authentication ?? prior?.authentication ?? props.preset?.auth ?? "bearer"
);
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
      ? templatePairs(preset.value, props.directory, props.catalog)
      : [pair(props.model)]
);
const advanced = ref(false);
const extra = ref<HTMLDetailsElement>();
if (props.draft) {
  const d = props.draft;
  if (d.custom) preset.value = undefined;
  title.value = d.title;
  id.value = d.id;
  endpoint.value = d.endpoint;
  auth.value = d.auth as typeof auth.value;
  pairs.value = d.pairs;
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
const dirty = ref(false),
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
  if (pairs.value.some((p) => p.reference && !p.actual))
    errors.unshift("有模板型号需要核对，请选择独立的模型 ID 或明确排除。");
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
  if (!validId(id.value) || !title.value.trim())
    errors.push("请填写服务名称和全局渠道 ID");
  if (!existing && Object.hasOwn(directory.value.apiProviders, id.value))
    errors.push("全局渠道 ID 已使用，请返回选择已有渠道或修改 ID");
  if (initial && !prior && Object.hasOwn(initial.apiProviders, localId))
    errors.push("服务标识冲突，请关闭后重新添加");
  if (
    !validEndpoint(endpoint.value) ||
    !endpoint.value.startsWith("https://") ||
    new URL(endpoint.value).port
  )
    errors.push("请填写公网 HTTPS 443 的完整 Messages 地址");
  if (initial && prior && existing && !installed)
    errors.push(
      ...compare(declared(initial), localId, id.value, existing, initial).issues
    );
  if (initial && prior && !installed)
    for (const p of Object.values(initial.providers))
      if (
        p.apiProvider === localId &&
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
    if (
      preset.value &&
      problems.length &&
      pairs.value.length &&
      !pairs.value.some((p) => p.reference && !p.actual)
    )
      expand(false);
  },
  { immediate: true }
);
// A fixed, complete definition needs no configuration form. Opening the
// account editor only stages the target. No writes until the account is saved.
const direct =
  !!existing &&
  !prior &&
  !conflicts.value.length &&
  !pending.value.models.size &&
  !pending.value.makers.size;
const accountStep = ref(direct);
const saving = ref(false);
const failure = ref("");
const planned = computed(() =>
  Object.fromEntries(pairs.value.map((row) => [row.actual, row]))
);
const service = computed(() =>
  presets.find((p) => p.endpoint === endpoint.value && p.auth === auth.value)
);
const impact = computed(() => pending.value.models.size > 0 && props.personal);
const write = definitionWriter(props.base, abort.signal, demo);
function allowExit() {
  return (
    !saving.value &&
    (accountStep.value ||
      !!failure.value ||
      !dirty.value ||
      window.confirm("放弃未保存的服务配置？"))
  );
}
onBeforeRouteLeave(allowExit);
onBeforeRouteUpdate(allowExit);
function close(back = false, selection?: string) {
  if (back)
    emit(
      "back",
      {
        pairs: pairs.value,
        title: title.value,
        id: id.value,
        hostId: localId,
        account: account.value,
        endpoint: endpoint.value,
        auth: auth.value,
        custom: !preset.value
      },
      selection
    );
  else if (allowExit()) emit("close");
}
function next() {
  if (conflicts.value.length) return expand();
  if (!initial) {
    void saveTemplate();
    return;
  }
  const removed = account.value?.models.filter(
    (m) => !Object.hasOwn(pending.value.mapping, m)
  );
  if (
    removed?.length &&
    !window.confirm("以下模型会从当前账号草稿中移除，确认继续？\n" + removed.join("、"))
  )
    return;
  accountStep.value = true;
}
async function saveTemplate() {
  if (saving.value || failure.value) return;
  saving.value = true;
  try {
    await registerDefinitions();
    dirty.value = false;
    if (!abort.signal.aborted) emit("created", id.value);
  } catch (e) {
    if (!abort.signal.aborted)
      failure.value =
        (e instanceof SupplyFailure ? e.message : "保存结果待核对。") +
        " 已完成的登记会保留，请刷新核对后继续。";
  } finally {
    saving.value = false;
  }
}
function previous(draft: AccountDraft, selection?: string) {
  account.value = draft;
  if (direct || selection !== undefined) close(true, selection);
  else accountStep.value = false;
}
async function registerDefinitions() {
  const change = pending.value;
  const record = (d: Directory, what: string) => {
    if (abort.signal.aborted) throw new SupplyFailure("expired");
    directory.value = d;
    completed.value.push(what);
    emit("changed", d);
  };
  if (
    conflicts.value.length ||
    (initial && !existing) ||
    props.directory.revision !== directory.value.revision ||
    initial?.revision !== props.view?.revision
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
  if (installed) return;
  if (!initial)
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
}

async function prepare() {
  if (!initial || !existing) throw new SupplyFailure("revision_conflict");
  await registerDefinitions();
  if (installed) return initial;
  const result = await prepareAccountChannel(
    props.base,
    abort.signal,
    demo,
    initial,
    localId,
    id.value,
    existing,
    prior
  );
  completed.value.push("服务 " + title.value);
  return result;
}
</script>
<template>
  <SupplyEditor
    v-if="initial && accountStep"
    :view="initial"
    :base="base"
    :catalog="catalog"
    :directory="directory"
    :edit="{ action: 'create', channel: localId }"
    :adding="{
      name: title || id,
      model,
      draft: account,
      planned,
      definition: props.definition,
      description: service?.description,
      candidates: Object.keys(pending.mapping),
      usage: service?.usage,
      setup: {
        target: { endpoint, authentication: auth, modelMapping: pending.mapping },
        prepare,
        configure: !direct,
        dirty
      }
    }"
    :version-diff="
      installed && prior?.definitionRevision !== existing?.definitionRevision
    "
    back
    @previous="previous"
    @saved="(view, key) => emit('saved', view, key, localId)"
    @close="emit('close')"
    @refresh="emit('refresh')"
  >
    <template #setup>
      <small v-if="direct"
        >首次在 {{ initial.hostKey }} 使用此渠道。保存时将采用现有配置。</small
      >
      <details v-else class="impact">
        <summary>
          复用渠道 ·
          {{ pairs.length }} 条映射<span v-if="pending.models.size">
            · 登记或补齐 {{ pending.models.size }} 个模型</span
          >
        </summary>
        <span v-for="[k, name] in pending.makers" :key="k">登记厂商 · {{ name }}</span>
        <span v-for="m in pending.models.values()" :key="m.id"
          >{{ m.update ? "补齐厂商" : "登记模型" }} · {{ m.id }} → {{ m.maker }}</span
        >
        <span
          >{{ id }} ·
          {{
            installed
              ? "保留本机版本"
              : prior
                ? "关联已有本地渠道"
                : "在当前 Host 使用"
          }}。中途失败时，已完成项会保留。</span
        >
      </details>
      <small v-if="service?.coding" class="llm-warning"
        >仅用于编码代理，请保留客户端会话并核对订阅范围。</small
      >
      <small v-if="impact" class="llm-warning"
        >新登记的厂商归属会锁定，已有个人 Key 可能获得相应模型的使用资格。</small
      >
      <small v-for="done in completed" :key="done">✓ 已保存 {{ done }}</small>
    </template>
  </SupplyEditor>
  <ElDrawer
    v-else
    class="xa-detail"
    size="min(670px,100%)"
    :model-value="true"
    :title="
      installed
        ? '补齐模型厂商'
        : prior
          ? '关联已有服务'
          : existing
            ? '核对模型信息'
            : preset
              ? '添加 API 渠道'
              : '自定义 API 渠道'
    "
    :before-close="() => close()"
    :close-on-click-modal="false"
  >
    <form
      id="register-service"
      class="llm editor connect-form"
      :inert="saving || !!failure"
      @keydown.enter="
        ($event.target as HTMLElement).tagName === 'INPUT' && $event.preventDefault()
      "
      @submit.prevent="next"
      @input="dirty = true"
      @change="dirty = true"
    >
      <small class="connect-crumb"
        >{{ initial ? initial.hostKey + " · " : ""
        }}{{
          preset
            ? "这里只调整渠道支持范围，账号供给模型单独选择。"
            : "确认服务信息和模型映射。"
        }}</small
      >
      <p v-if="preset?.coding" class="llm-warning">
        OpenCode Go
        用于编码代理。请使用独立的仅编码模型并保留客户端会话，核对订阅范围及超额余额设置。未上架的模型需在上架时核对用途。
      </p>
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
      <code v-if="preset">{{ endpoint }} · {{ auth }}</code>
      <p v-if="preset && definitions.length" class="llm-warning">
        已有相同服务目标，请核对现有配置。继续会创建另一份独立渠道。
      </p>
      <div
        v-for="row in pairs.filter((r) => r.reference && !r.actual)"
        :key="row.reference"
        class="connect-block"
      >
        <b>{{ row.displayName }} · 待核对</b>
        <span>{{
          alternatives(row)
            .map((option) =>
              [option.id, option.description, option.reason].filter(Boolean).join(" · ")
            )
            .join(" / ") || "请在映射中确认模型 ID"
        }}</span>
        <button type="button" class="llm-button" @click="expand()">
          核对实际模型 ID
        </button>
        <button
          type="button"
          class="llm-text"
          @click="
            pairs = pairs.filter((p) => p !== row);
            dirty = true;
          "
        >
          本次不登记 {{ row.displayName }}
        </button>
      </div>
      <ServiceModels
        v-if="preset"
        v-model="pairs"
        :preset="preset"
        :directory="directory"
        :catalog="catalog"
        @changed="dirty = true"
        @resolve="expand(false)"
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
        </div>
        <small>创建后目标和认证方式固定。此处请勿填写密钥。</small>
        <p v-if="!existing && !preset && definitions.length" class="llm-warning">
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
      <small v-if="preset && !pairs.length">请为渠道保留至少一个模型。</small>
      <div v-else-if="conflicts.length" role="alert" class="llm-warning">
        {{ conflicts[0] }}
      </div>
      <small v-if="!initial"
        >将登记 {{ pending.makers.size }} 个新厂商、{{ pending.models.size }} 个模型和
        {{ pairs.length }} 条渠道映射。分项保存，不会添加账号或自动上架。</small
      >
      <small v-if="!initial && impact" class="llm-warning"
        >新登记的厂商归属会锁定，已有个人 Key 可能获得相应模型的使用资格。</small
      >
    </form>
    <template #footer>
      <p v-if="failure" role="alert">{{ completed.join(" · ") }} {{ failure }}</p>
      <div class="detail-actions">
        <button class="llm-text" @click="close()">取消</button>
        <button v-if="failure" class="llm-button" @click="emit('refresh')">
          刷新核对</button
        ><button v-else class="llm-button" :disabled="saving" @click="close(true)">
          {{ initial ? "返回渠道选择" : "返回模板选择" }}
        </button>
        <button
          class="solid-action"
          form="register-service"
          :disabled="saving || !!failure || !!conflicts.length"
        >
          {{
            saving
              ? "保存中…"
              : !initial
                ? "保存渠道"
                : account
                  ? "返回账号"
                  : "继续添加账号"
          }}
        </button>
      </div>
    </template>
  </ElDrawer>
</template>
<style scoped>
.impact {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.impact summary {
  cursor: pointer;
  color: var(--rv-primary);
}
.impact > span {
  display: block;
  margin-top: 6px;
}
code {
  font-size: 12px;
  overflow-wrap: anywhere;
}
details {
  display: grid;
  gap: 14px;
  min-width: 0;
}
details > summary {
  cursor: pointer;
  font-weight: 600;
}
details:not(.technical, .impact) > summary {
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
