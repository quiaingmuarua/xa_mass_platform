<script setup lang="ts">
import {
  computed,
  inject,
  nextTick,
  onBeforeUnmount,
  reactive,
  ref,
  shallowRef,
  toRefs,
  watch
} from "vue";
import { ElDialog, ElDrawer, ElMessage } from "element-plus";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { useWorkspaceApi } from "../shared/api";
import { qualifiedChannelsKey } from "../shared/context";
import { SupplyFailure } from "./managed";
import { desktopNames as indexNames, channelDesktop, saveDesktop } from "./desktop";
import {
  definitionWriter,
  modelLibrary,
  directorySchema,
  sameMapping,
  type Directory
} from "./definitions";
import { validId, validMapping, validModel } from "./summary";
import { responsesAddress, validEndpoint, videoAddress } from "./draft";
import type { Model } from "../shared/observations";
import ChannelCatalog from "../reference/ChannelCatalog.vue";
import { inspect, type Pair } from "./onboarding";
import { presets, type Preset } from "./references";
import ServiceModels from "./ServiceModels.vue";
import ChannelFields from "./ChannelFields.vue";
import ChannelTemplate from "./ChannelTemplate.vue";
import MappingFields from "./MappingFields.vue";
import { templateFor, checkTemplate, type ChannelDocument } from "./templates";
function templateIds(doc: ChannelDocument) {
  return [
    ...new Set(Object.values(doc.protocols).flatMap((r) => Object.keys(r.modelMapping)))
  ];
}

const props = defineProps<{
  base: string;
  directory: Directory;
  catalog: Model[];
  personal: boolean;
  definition?: string;
  focusModel?: string;
  hostNotice?: string;
  initialPreset?: Preset["id"] | "custom";
  fileOnly?: boolean;
  model?: string;
}>();
const emit = defineEmits<{
  changed: [Directory];
  saved: [id: string, models: string[]];
  close: [];
  magpie: [];
}>();
const { transport, supply } = useWorkspaceApi();
const strict = inject(
  qualifiedChannelsKey,
  computed(() => false)
);
const saving = ref(false),
  error = ref(""),
  dirty = ref(false);
const revision = ref(props.directory.revision);
const initialChannel = shallowRef(
  props.definition ? props.directory.apiProviders[props.definition] : undefined
);
const creating = ref(!initialChannel.value);
const byId = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const aliases = computed(() => new Set(props.catalog.flatMap((m) => m.aliases ?? [])));
const preset = shallowRef<Preset | undefined>(
  props.definition ? undefined : presets.find((p) => p.id === props.initialPreset)
);
const native = ref<ChannelDocument>();
const templateMakers = ref<Record<string, string>>({});
function openTemplate(doc: ChannelDocument, service?: Preset) {
  native.value = doc;
  preset.value = service;
  const maker =
    service?.id === "ark-native"
      ? "ByteDance"
      : service?.id === "deepseek-direct"
        ? "DeepSeek"
        : "";
  templateMakers.value = { "": maker };
}
if (initialChannel.value?.protocols)
  openTemplate(templateFor(props.definition!, initialChannel.value));
else if (preset.value && "responses" in preset.value)
  openTemplate(
    { id: preset.value.id, displayName: preset.value.name, protocols: {} },
    preset.value
  );
function draftFor(service?: Preset) {
  const existing = initialChannel.value;
  const start = props.model ?? "";
  return {
    id: props.definition ?? service?.id ?? crypto.randomUUID(),
    name: existing?.displayName ?? service?.name ?? "",
    mode: existing?.addressMode ?? "fixed",
    protocol:
      existing?.protocol ??
      (!service && props.directory.actualModels[start]?.kind === "video"
        ? ("seedance" as const)
        : ("anthropic_messages" as const)),
    auth: existing?.authentication ?? service?.auth ?? "bearer",
    endpoint: existing?.endpoint ?? service?.endpoint ?? "",
    pairs: existing
      ? Object.entries(existing.modelMapping)
      : service
        ? []
        : [[start, start]],
    edits: new Map<string, string>(),
    extensions: new Map<string, Pair>(),
    registerMaker: new Map<string, string>(),
    activate: new Set<string>()
  };
}
// Switching services only replaces the form values. Unsaved drafts never cross destinations.
const form = reactive(draftFor(preset.value));
const {
  id,
  name,
  mode,
  protocol,
  auth,
  endpoint,
  pairs,
  edits,
  extensions,
  registerMaker,
  activate
} = toRefs(form);
const drafts = new Map<string, typeof form>();
function fill(next?: Preset) {
  if (
    !creating.value ||
    checkRequired.value ||
    saving.value ||
    preset.value?.id === next?.id
  )
    return;
  drafts.set(preset.value?.id ?? "", { ...form });
  if (next && "responses" in next) {
    openTemplate({ id: next.id, displayName: next.name, protocols: {} }, next);
    return;
  }
  preset.value = next;
  Object.assign(form, drafts.get(next?.id ?? "") ?? draftFor(next));
  error.value = "";
  if (mappingEditor.value) mappingEditor.value.open = false;
}
const mappingEditor = ref<HTMLDetailsElement>();
const pasting = ref(false);
function importRows(rows: Pair[]) {
  if (strict.value && initialChannel.value) {
    const fixed = initialChannel.value.modelMapping;
    rows = [
      ...scopeRows.value.filter((p) => Object.hasOwn(fixed, p.actual)),
      ...rows.filter((p) => !Object.hasOwn(fixed, p.actual))
    ];
  }
  scopeRows.value = rows;
  dirty.value = true;
  edits.value.clear();
  activate.value.clear();
  registerMaker.value.clear();
  error.value = "";
  if (rows.some((r) => r.actual !== r.upstream))
    void nextTick(() => {
      if (mappingEditor.value) mappingEditor.value.open = true;
    });
}
const video = computed(() => protocol.value === "seedance");
const service = computed(() =>
  presets.find((p) => p.endpoint === endpoint.value && p.auth === auth.value)
);
const provider = computed(() => (creating.value ? preset.value : service.value));
const scopeRows = computed<Pair[]>({
  get: () =>
    pairs.value.map(([actual, upstream]) => ({
      actual,
      upstream,
      maker: props.directory.actualModels[actual]?.modelProvider ?? "",
      makerName: "",
      ...(extensions.value.has(actual)
        ? { ...extensions.value.get(actual), actual, upstream }
        : {})
    })),
  set: (rows) => {
    extensions.value = new Map(
      rows.filter((r) => r.displayName && r.maker).map((r) => [r.actual, r])
    );
    pairs.value = rows.map((r) => [r.actual, r.upstream]);
  }
});
function manualMapping(upstream = "") {
  if (
    !pairs.value.some(([id, up]) => !id && up === upstream) &&
    pairs.value.length < 100
  )
    pairs.value.push(["", upstream]);
  if (mappingEditor.value) mappingEditor.value.open = true;
  void nextTick(() =>
    mappingEditor.value
      ?.querySelector<HTMLInputElement>("input[aria-label='实际模型']:invalid")
      ?.focus()
  );
}
const signal = new AbortController();
onBeforeUnmount(() => signal.abort());
const desktopNames = computed(() => indexNames(props.directory));
const confirmedSteps = ref<string[]>([]);
const checkRequired = ref(false);
const draftPlan = computed(() =>
  channelDesktop(
    props.directory,
    id.value,
    pairs.value.map(([model]) => model),
    edits.value,
    activate.value
  )
);
function matchesChannel(d: Directory) {
  const key = native.value?.id ?? id.value;
  const current = d.apiProviders[key];
  if (native.value) {
    if (!current || current.displayName !== native.value.displayName) return false;
    const actual = templateFor(key, current).protocols;
    return (
      Object.keys(actual).length === Object.keys(native.value.protocols).length &&
      Object.entries(native.value.protocols).every(([name, r]) => {
        const route = actual[name as keyof typeof actual];
        return (
          !!route &&
          route.endpoint === r.endpoint &&
          route.authentication === r.authentication &&
          route.addressMode === r.addressMode &&
          sameMapping(route.modelMapping, r.modelMapping)
        );
      })
    );
  }
  return (
    !!current &&
    current.displayName === name.value &&
    current.addressMode === mode.value &&
    current.authentication === auth.value &&
    (current.endpoint ?? "") === endpoint.value &&
    sameMapping(current.modelMapping, Object.fromEntries(pairs.value))
  );
}
const writeChannel = computed(() => creating.value || !matchesChannel(props.directory));
// A slash can be part of a valid upstream name. Never infer or strip a prefix.
const prefixedNames = computed(() =>
  pairs.value
    .filter(
      ([actual, upstream]) =>
        actual.includes("/") &&
        actual === upstream &&
        initialChannel.value?.modelMapping[actual] !== upstream
    )
    .map(([actual]) => actual)
);
watch(
  [mappingEditor, () => prefixedNames.value.length],
  ([editor, count]) => {
    if (count && editor) editor.open = true;
  },
  { flush: "post" }
);
const channelAction = computed(() =>
  !draftPlan.value.changes.length
    ? "保存渠道"
    : writeChannel.value
      ? "保存渠道和入口"
      : "保存入口映射"
);
const extraRows = computed(() =>
  scopeRows.value.filter((r) => extensions.value.has(r.actual))
);
const registrations = computed(() =>
  inspect(extraRows.value, props.directory, props.catalog, props.personal)
);
const missing = computed(() => [
  ...new Set(
    pairs.value
      .map((p) => p[0])
      .filter(
        (k) =>
          validModel(k) &&
          !Object.hasOwn(props.directory.actualModels, k) &&
          !extensions.value.has(k)
      )
  )
]);
const templatePlan = computed(() => {
  const doc = native.value;
  if (!doc) return;
  const plan = checkTemplate(doc, props.directory, initialChannel.value);
  if (!Object.keys(doc.protocols).length) plan.issue = "请添加至少一个协议和型号";
  for (const m of plan.models.values()) {
    m.maker = templateMakers.value[m.id] ?? templateMakers.value[""] ?? "";
    if (!validId(m.maker)) {
      plan.issue = "请确认 " + m.id + " 的模型厂商";
      continue;
    }
    if (!Object.hasOwn(props.directory.modelProviders, m.maker))
      plan.makers.set(m.maker, m.maker);
  }
  return plan;
});
const problem = computed(() => {
  if (templatePlan.value) return templatePlan.value.issue;
  if (!validId(id.value)) return "请填写合法的渠道 ID";
  if (creating.value && Object.hasOwn(props.directory.apiProviders, id.value))
    return "渠道 ID 已存在";
  if (!name.value.trim()) return "请填写渠道名称";
  if (
    mode.value === "fixed" &&
    (!endpoint.value.startsWith("https://") ||
      (video.value
        ? videoAddress(endpoint.value) !== endpoint.value
        : protocol.value === "openai_responses"
          ? !responsesAddress(endpoint.value)
          : !validEndpoint(endpoint.value)) ||
      new URL(endpoint.value).port)
  )
    return "请填写完整的公网 HTTPS 请求地址，使用 443 端口";
  for (const [id] of pairs.value) {
    const model = props.directory.actualModels[id];
    if (model && (model.kind === "video") !== video.value)
      return "模型类型与渠道协议不符，请核对 " + id;
  }
  if (extraRows.value.length) {
    if (registrations.value.problems.length) return registrations.value.problems[0];
    if (
      extraRows.value.some(
        (r) =>
          props.directory.actualModels[r.actual]?.modelProvider &&
          props.directory.actualModels[r.actual].modelProvider !== r.maker
      )
    )
      return "已登记的厂商归属已变化，请重新核对";
  }
  if (draftPlan.value.issue) return draftPlan.value.issue;
  if (missing.value.length) {
    const first = missing.value[0];
    return aliases.value.has(first)
      ? "「" + first + "」已用作入口别名，请换用实际模型 ID"
      : "请先点击「登记实际模型」确认 " + first + "，再保存渠道";
  }
  if (
    strict.value &&
    initialChannel.value &&
    Object.entries(initialChannel.value.modelMapping).some(
      ([id, up]) => Object.fromEntries(pairs.value)[id] !== up
    )
  )
    return "已有映射不可修改或移除。请另建 API 渠道。";
  if (!pairs.value.length) return "请添加实际模型";
  const seen = new Set<string>();
  for (const [modelId, up] of pairs.value) {
    if (!modelId) return "请填写实际模型 ID";
    if (!validModel(modelId)) return "实际模型 ID 格式不正确";
    if (seen.has(modelId)) return modelId + " 在本渠道中只能映射一次";
    seen.add(modelId);
    if (!up)
      return "请为 " + modelId + " 填写上游请求模型，名称相同时可点「填入同名」。";
    if (!validModel(up)) return modelId + " 的上游请求模型名称无效";
  }
  if (!validMapping(Object.fromEntries(pairs.value)))
    return "同一渠道不允许链式映射，最多可添加 100 个实际模型。";
  return "";
});
const finished = ref(false);
function discardChannelDraft() {
  const changed = creating.value
    ? dirty.value
    : writeChannel.value || draftPlan.value.changes.length || draftPlan.value.issue;
  return (
    finished.value ||
    (!saving.value &&
      (!changed ||
        window.confirm("放弃未保存的渠道和客户端名称修改？已保存的内容会保留。")))
  );
}
onBeforeRouteUpdate(discardChannelDraft);
onBeforeRouteLeave((to) => to.name === "login" || discardChannelDraft());
function close() {
  if (discardChannelDraft()) emit("close");
}
function finish() {
  finished.value = true;
  if (native.value) {
    emit("saved", native.value.id, templateIds(native.value));
    return;
  }
  emit(
    "saved",
    id.value,
    pairs.value.map(([model]) => model)
  );
}
// The directory has one revision across channels and maker entries. Never
// retry a partially acknowledged sequence until the administrator reads it back.
async function recheck() {
  if (saving.value) return;
  saving.value = true;
  try {
    const next = directorySchema.parse(
      await supply(props.base, signal.signal, "/definitions")
    );
    if (signal.signal.aborted) return;
    const prior = next.apiProviders[native.value?.id ?? id.value];
    if (prior && matchesChannel(next)) creating.value = false;
    else if (
      prior &&
      (creating.value ||
        prior.definitionRevision !== initialChannel.value?.definitionRevision ||
        prior.displayName !== initialChannel.value?.displayName)
    ) {
      error.value = "此渠道已有其他修改，请关闭草稿并核对最新渠道。";
      emit("changed", next);
      return;
    }
    revision.value = next.revision;
    emit("changed", next);
    checkRequired.value = false;
    error.value = "";
    confirmedSteps.value = prior && matchesChannel(next) ? ["渠道已核对"] : [];
    const remaining = channelDesktop(
      next,
      id.value,
      pairs.value.map(([key]) => key),
      edits.value,
      activate.value
    );
    if (
      prior &&
      matchesChannel(next) &&
      !remaining.changes.length &&
      !remaining.issue
    ) {
      finish();
      ElMessage.success("已核对，当前渠道和入口与草稿一致");
    }
  } catch {
    error.value = "暂时无法读取最新定义，请稍后再次核对。";
  } finally {
    saving.value = false;
  }
}
const write = definitionWriter(props.base, signal.signal, transport);
async function save(extraId?: string) {
  if (
    saving.value ||
    checkRequired.value ||
    pasting.value ||
    (!extraId && problem.value)
  )
    return;
  if (revision.value !== props.directory.revision) {
    checkRequired.value = true;
    error.value = "定义已更新，请重新核对后保存。";
    return;
  }
  const registration = extraId ? registerMaker.value.get(extraId) : undefined;
  if (
    extraId &&
    !window.confirm(
      "确认独立登记 " +
        extraId +
        (registration ? "，归属 " + registration : "") +
        "？关闭当前草稿后，该定义仍然保留。"
    )
  )
    return;
  const changes = extraId || native.value ? [] : draftPlan.value.changes;
  if (
    changes.length &&
    !window.confirm(
      [
        (writeChannel.value ? "先保存渠道，再" : "") + "更新以下厂商共享的兼容入口。",
        ...changes.flatMap((change) => [
          change.maker + " · " + (change.enabled ? "启用" : "停用"),
          ...change.delta,
          ...(change.others.length
            ? ["其他相关渠道 · " + change.others.join("、")]
            : [])
        ]),
        ...(changes.some((c) => c.confirmChange)
          ? ["更改名称或目标会影响已有客户端，请通知使用者核对并新建会话。"]
          : []),
        "分项保存，已完成项会保留。确认继续？"
      ].join("\n")
    )
  )
    return;
  saving.value = true;
  error.value = "";
  const before = props.directory;
  let result = before;
  try {
    const library = modelLibrary(props.base, signal.signal, transport);
    if (extraId && !registration) throw new SupplyFailure("unknown_model_provider");
    const pending = templatePlan.value ?? registrations.value;
    result = await library.register(
      before,
      extraId ? new Map() : pending.makers,
      extraId ? [{ id: extraId, maker: registration! }] : pending.models.values(),
      video.value
    );
    if (result !== before)
      confirmedSteps.value.push(
        extraId ? "登记型号 " + extraId : "已登记 " + pending.models.size + " 个型号"
      );
    if (!extraId) {
      if (writeChannel.value) {
        const doc = native.value;
        result = await write(
          "api-providers",
          doc?.id ?? id.value,
          doc
            ? { displayName: doc.displayName, protocols: doc.protocols }
            : {
                displayName: name.value,
                addressMode: mode.value,
                ...(protocol.value !== "anthropic_messages"
                  ? { protocol: protocol.value }
                  : {}),
                authentication: auth.value,
                ...(mode.value === "fixed" ? { endpoint: endpoint.value } : {}),
                modelMapping: Object.fromEntries(pairs.value)
              },
          result.revision,
          creating.value
        );
        if (signal.signal.aborted) return;
        confirmedSteps.value.push("渠道已保存");
        creating.value = false;
        initialChannel.value = result.apiProviders[doc?.id ?? id.value];
      }
      for (const change of changes) {
        result = await saveDesktop(
          props.base,
          signal.signal,
          transport,
          result,
          change
        );
        if (signal.signal.aborted) return;
        confirmedSteps.value.push(change.maker + " 入口已保存");
      }
    }
    revision.value = result.revision;
    emit("changed", result);
    if (!extraId) finish();
    if (changes.length) ElMessage.success("已保存渠道与客户端映射");
  } catch (e) {
    if (signal.signal.aborted) return;
    if (result !== before) {
      revision.value = result.revision;
      emit("changed", result);
    }
    checkRequired.value = true;
    error.value =
      e instanceof SupplyFailure ? e.message : "保存结果未确认，请刷新并核对定义。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <component
    :is="definition ? ElDrawer : ElDialog"
    :model-value="true"
    class="xa-detail"
    :class="{ 'xa-form-dialog': !definition, 'channel-dialog': !definition }"
    v-bind="
      definition
        ? { size: 'min(820px,100%)' }
        : { width: 'min(980px,96vw)', top: 'min(5vh,44px)' }
    "
    :title="definition ? '修改 API 渠道' : '添加 API 渠道'"
    :before-close="close"
    :close-on-click-modal="false"
  >
    <div
      class="llm editor definition-form channel-edit"
      :inert="saving"
      @input="($event.target as HTMLInputElement).type !== 'search' && (dirty = true)"
    >
      <button
        v-if="creating && !fileOnly"
        type="button"
        class="llm-text"
        @click="discardChannelDraft() && emit('magpie')"
      >
        接入 Magpie · 从网关发现模型 →
      </button>
      <p v-if="creating && hostNotice" role="status">{{ hostNotice }}</p>
      <template v-if="native">
        <ChannelTemplate
          v-model="native"
          :directory="directory"
          :preset="preset"
          :editing="!!definition"
          @pending="pasting = $event"
          @changed="
            dirty = true;
            error = '';
          "
          @back="
            native = undefined;
            preset = undefined;
            Object.assign(form, drafts.get('') ?? draftFor());
            error = '';
          "
        />
        <template v-if="!pasting && templatePlan">
          <datalist id="template-makers">
            <option v-for="(info, k) in directory.modelProviders" :key="k" :value="k">
              {{ info.displayName }}
            </option>
          </datalist>
          <label
            v-for="m in templatePlan.models.values()"
            :key="m.id"
            class="inline-field"
          >
            同时登记 · {{ m.id }} · {{ m.kind === "video" ? "视频" : "文本" }}
            <input
              :value="templateMakers[m.id] ?? templateMakers['']"
              list="template-makers"
              :aria-label="m.id + ' 的厂商 ID'"
              required
              maxlength="64"
              placeholder="选择或输入厂商 ID"
              @input="
                templateMakers[m.id] = ($event.target as HTMLInputElement).value.trim()
              "
            />
          </label>
          <small v-if="templatePlan.models.size"
            >先提交模型库登记，再保存渠道。已登记的型号会保留，厂商归属锁定。{{
              templatePlan.makers.size
                ? "新增厂商 · " + [...templatePlan.makers.keys()].join("、")
                : ""
            }}</small
          >
        </template>
      </template>
      <button
        v-if="!native && initialChannel"
        type="button"
        class="llm-text"
        @click="openTemplate(templateFor(id, initialChannel))"
      >
        用标准 JSON 扩展协议
      </button>
      <ChannelFields
        v-if="!native"
        v-model:name="name"
        v-model:channel-id="id"
        v-model:address="endpoint"
        v-model:protocol="protocol"
        v-model:mode="mode"
        v-model:auth="auth"
        :supports-video="!fileOnly && strict"
        :creating="creating"
        :catalog="catalog"
        :has-models="pairs.some(([model, up]) => !!model || !!up)"
        :directory="directory"
        :preset="preset"
        :busy="checkRequired"
        @paste="pasting = $event"
        @imported="importRows"
        @template="
          openTemplate($event);
          dirty = true;
        "
        @fill="fill"
      >
        <ChannelCatalog
          v-if="provider && (creating || !strict)"
          :key="provider.id"
          v-model="scopeRows"
          :editing="!creating"
          :directory="directory"
          :catalog="catalog"
          :preset="provider"
          @manual="manualMapping"
          @changed="dirty = true"
        />
        <ServiceModels
          v-else-if="creating"
          v-model="scopeRows"
          :video="video"
          :directory="directory"
          :catalog="catalog"
          @changed="dirty = true"
          @manual="manualMapping"
        />
      </ChannelFields>
      <p v-if="!native && strict && !creating">
        已有映射固定，只可追加新型号。新增账号可使用新版，原有实例不变。
      </p>
      <template v-else-if="!native && !creating && service">
        <small
          >更新后，已安装的账号仍使用原版本。请在 Host 渠道核对差异并显式采用。</small
        >
      </template>
      <template v-if="!pasting">
        <template v-if="!native">
          <p v-if="registrations.models.size" class="llm-warning">
            保存时同时登记<template v-if="registrations.makers.size">
              {{ registrations.makers.size }} 个厂商、</template
            >
            {{ registrations.models.size }} 个型号。请核对厂商归属，保存后将锁定。
            <template v-if="personal">请核对已有个人 Key 的适用范围。</template>
          </p>
          <p v-if="prefixedNames.length" class="llm-warning" role="status">
            {{ prefixedNames.length }} 个上游请求名沿用了带前缀的实际模型 ID，包括
            <code>{{ prefixedNames[0] }}</code
            >。网关会发送完整名称。若上游使用其他名称，请在模型映射中修改「上游请求模型」。
          </p>
          <details
            ref="mappingEditor"
            class="advanced-mappings"
            :open="!creating || !!missing.length || !!draftPlan.issue"
          >
            <summary v-if="creating">模型映射、自定义型号与客户端请求名</summary>
            <div class="mapping-editor">
              <MappingFields
                v-model="pairs"
                :catalog="
                  Object.keys(directory.actualModels).filter(
                    (id) => (directory.actualModels[id].kind === 'video') === video
                  )
                "
                :directory="directory"
                :published="byId"
                :desktop-names="desktopNames"
                :desktop-edits="edits"
                :activating="activate"
                :focus-model="focusModel"
                :creating-channel="creating"
                :fixed="strict ? initialChannel?.modelMapping : undefined"
                :definitions="!video"
                @desktop="
                  (key, value) => {
                    edits.set(key, value);
                    dirty = true;
                  }
                "
                @changed="dirty = true"
              />
            </div>
            <label
              v-for="owner in draftPlan.inactive"
              :key="owner"
              class="choice enable-entry"
            >
              <input v-model="activate" type="checkbox" :value="owner" />
              启用 {{ directory.modelProviders[owner].displayName }} 共享入口
              <small>影响该厂商所有已配置名称</small>
            </label>
          </details>
          <div v-for="key in missing" :key="key" class="detail-actions registration">
            <b>{{ key }}</b>
            <small v-if="aliases.has(key)"
              >该名称已用作入口别名，请换用实际模型 ID。</small
            >
            <template v-else>
              <select
                :aria-label="'为 ' + key + ' 选择厂商'"
                :value="registerMaker.get(key) ?? ''"
                @change="
                  registerMaker.set(key, ($event.target as HTMLSelectElement).value)
                "
              >
                <option value="">选择已登记的厂商</option>
                <option
                  v-for="(info, owner) in directory.modelProviders"
                  :key="owner"
                  :value="owner"
                >
                  {{ info.displayName
                  }}{{ info.displayName === owner ? "" : " · " + owner }}
                </option>
              </select>
              <button
                class="llm-button"
                :disabled="saving || checkRequired || !registerMaker.get(key)"
                @click="save(key)"
              >
                登记实际模型
              </button>
            </template>
          </div>

          <div v-if="draftPlan.changes.length" class="mapping-impact" role="status">
            <b>客户端名称由同厂商的渠道共用</b>
            <div v-for="change in draftPlan.changes" :key="change.maker">
              <strong v-if="!change.enabled">{{ change.maker }} · 保存后仍停用</strong>
              <p v-for="line in change.delta" :key="line">{{ line }}</p>
              <small v-if="change.others.length"
                >其他相关渠道 · {{ change.others.join("、") }}</small
              >
            </div>
            <small v-if="!personal"
              >请先配置个人 API Key，客户端接入需要本人有效的消费凭据。</small
            >
          </div>
        </template>
        <p v-if="confirmedSteps.length" role="status">
          {{ confirmedSteps.join(" · ") }}
        </p>
        <p
          v-if="error || ((!creating || native) && problem)"
          :class="error || draftPlan.issue ? 'llm-warning' : 'llm-muted'"
          :role="error || draftPlan.issue ? 'alert' : 'status'"
        >
          {{ error || problem }}
        </p>
        <div class="detail-actions form-actions">
          <span v-if="native" class="draft-total"
            >{{ Object.keys(native.protocols).length }} 个协议 ·
            {{ templateIds(native).length }} 个实际模型</span
          >
          <span v-else-if="creating" class="draft-total" role="status"
            >已选 {{ pairs.filter(([model]) => model).length }} 个模型
            <template v-if="problem && !error">
              ·
              {{
                !name
                  ? "请填写渠道名称"
                  : mode === "fixed" && !endpoint
                    ? "请填写有效地址"
                    : !pairs.some(([m]) => m)
                      ? "请选择型号"
                      : problem
              }}</template
            ></span
          >
          <button class="llm-button" :disabled="saving" @click="close">取消</button>
          <button
            v-if="checkRequired"
            class="solid-action"
            :disabled="saving"
            @click="recheck"
          >
            重新核对已保存内容
          </button>
          <button
            v-else
            class="solid-action"
            :disabled="
              !!problem || saving || (!writeChannel && !draftPlan.changes.length)
            "
            @click="save()"
          >
            {{ saving ? "保存中…" : native ? "保存渠道" : channelAction }}
          </button>
        </div>
      </template>
    </div>
  </component>
</template>
<style scoped>
.channel-edit {
  display: grid;
  min-width: 0;
  overflow-wrap: anywhere;
}
.channel-edit small {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.channel-edit {
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 16px;
}
.channel-edit > :not(.inline-field) {
  grid-column: 1 / -1;
}
.advanced-mappings > summary {
  font-size: 14px;
  cursor: pointer;
  color: var(--rv-primary);
  font-weight: 500;
}
.advanced-mappings[open] > summary {
  margin-bottom: 14px;
}
.channel-edit .mapping-editor {
  display: grid;
  gap: 12px;
  grid-template-columns: minmax(0, 1fr);
}
.channel-edit .form-actions {
  justify-content: flex-end;
  position: sticky;
  bottom: -24px;
  background: var(--rv-surface);
  border-top: 1px solid var(--rv-border);
  padding: 12px 0;
}
.channel-dialog .channel-edit .form-actions {
  bottom: -20px;
  padding: 14px 0 6px;
}
@media (max-width: 600px) {
  .channel-dialog .channel-edit .form-actions {
    bottom: -14px;
  }
}
.channel-edit .enable-entry {
  flex-wrap: wrap;
}
.channel-edit .registration select {
  width: auto;
  flex: 1;
}
@media (max-width: 560px) {
  .channel-edit {
    grid-template-columns: minmax(0, 1fr);
  }
}
.definition-form .solid-action:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.mapping-impact p {
  margin: 4px 0;
}
.mapping-impact {
  display: grid;
  gap: 10px;
  background: var(--rv-bg);
  padding: 14px;
  font-size: 13px;
  border-top: 1px solid var(--rv-border);
  padding-top: 10px;
}
</style>
