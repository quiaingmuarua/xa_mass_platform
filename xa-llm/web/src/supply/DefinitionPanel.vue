<script setup lang="ts">
import {
  defineAsyncComponent,
  nextTick,
  shallowRef,
  computed,
  ref,
  inject,
  onBeforeUnmount,
  watch
} from "vue";
import { ElDialog, ElDrawer, ElMessage } from "element-plus";
import { Plus, Search, ArrowRight } from "@element-plus/icons-vue";
import {
  useRoute,
  useRouter,
  onBeforeRouteUpdate,
  onBeforeRouteLeave
} from "vue-router";
import {
  definitionTabs,
  desktopLink,
  resourceLink,
  type DefinitionTab
} from "../pages";
import { demoKey } from "../preview/key";
import { useJourney } from "../shared/journey";
import { supplyRequest, SupplyFailure } from "./managed";
import { desktopNames as indexNames, channelDesktop, saveDesktop } from "./desktop";
import type { Inventory } from "../resources/inventory";
import {
  definitionWriter,
  directorySchema,
  sameMapping,
  type Directory
} from "./definitions";
import { validId, validMapping, validModel } from "./summary";
import { validEndpoint } from "./draft";
import type { Model } from "../shared/observations";
import ChannelCatalog from "../reference/ChannelCatalog.vue";
import { inspect, type Start } from "./onboarding";
import { presets, type Preset, type SuggestedPair } from "./references";
import ServiceModels from "./ServiceModels.vue";
import Publication from "../reference/Publication.vue";
const ModelBatch = defineAsyncComponent(() => import("./ModelBatch.vue"));
import ChannelFields from "./ChannelFields.vue";
import RegisterService from "./RegisterService.vue";
import ModelGroups from "./ModelGroups.vue";
import MappingFields from "./MappingFields.vue";
import DesktopPanel from "./DesktopPanel.vue";

const props = defineProps<{
  tab: DefinitionTab;
  directory: Directory;
  base: string;
  inventory: Inventory;
  personal: boolean;
  hostNotice?: string;
  publishedModels?: string[];
  catalog: Model[];
  aliases: string[];
  legacy?: Record<string, string>;
}>();
const emit = defineEmits<{
  changed: [Directory];
  refresh: [];
  configure: [string];
  magpie: [];
  account: [start: Start];
}>();
const demo = inject(demoKey, null);
const journey = useJourney();
const previewModels = computed(() =>
  demo ? new Map(demo.data.value.models.map((m) => [m.id, m])) : undefined
);
function setEnabled(id: string, enabled: boolean) {
  try {
    demo?.setEnabled(id, enabled);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : "请刷新后核对模型状态。");
  }
}
const route = useRoute(),
  router = useRouter();
const picked = shallowRef<Preset>();
const createdChannel = ref("");
const pasting = ref(false);
function importRows(rows: SuggestedPair[]) {
  scopeRows.value = rows;
  edits.value.clear();
  activate.value.clear();
  registerMaker.value.clear();
  error.value = "";
  if (rows.some((r) => r.actual !== r.upstream))
    void nextTick(() => {
      if (mappingEditor.value) mappingEditor.value.open = true;
    });
}
function created(key: string) {
  createdChannel.value = key;
  editing.value = false;
  picked.value = undefined;
  void router.replace(resourceLink("api-providers", undefined, key));
}
const search = ref(""),
  filter = ref(""),
  published = ref(""),
  editing = ref(false),
  creating = ref(false),
  saving = ref(false),
  error = ref("");
const id = ref(""),
  name = ref(""),
  maker = ref(""),
  mode = ref("fixed"),
  auth = ref("bearer"),
  endpoint = ref(""),
  pairs = ref<string[][]>([]);
const generatedId = ref("");
const mappingEditor = ref<HTMLDetailsElement>();
const extensions = ref(new Map<string, SuggestedPair>());
const service = computed(() =>
  presets.find((p) => p.endpoint === endpoint.value && p.auth === auth.value)
);
const scopeRows = computed<SuggestedPair[]>({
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
function manualMapping() {
  if (!pairs.value.some(([id, up]) => !id && !up)) pairs.value.push(["", ""]);
  if (mappingEditor.value) mappingEditor.value.open = true;
  void nextTick(() =>
    mappingEditor.value
      ?.querySelector<HTMLInputElement>("input[aria-label='实际模型']:invalid")
      ?.focus()
  );
}
const revision = ref(0),
  newMaker = ref("");
const makerName = ref("");
const emptyLibrary = computed(
  () =>
    !Object.keys(props.directory.actualModels).length &&
    !Object.keys(props.directory.modelProviders).length
);
const emptyChannels = computed(() => !Object.keys(props.directory.apiProviders).length);
const batch = ref<{ maker: string; model?: string; paste?: boolean }>();
function finishBatch(owner: string) {
  batch.value = undefined;
  search.value = published.value = "";
  if (filter.value !== owner) filter.value = "";
  if (target.value || props.tab !== "actual-models")
    void router.replace(resourceLink("actual-models"));
}
const signal = new AbortController();
onBeforeUnmount(() => signal.abort());
const makers = computed(() => props.tab === "model-providers"),
  channels = computed(() => props.tab === "api-providers");
const desktop = computed(() => channels.value && route.query.action === "desktop");
const desktopNames = computed(() => indexNames(props.directory));
const edits = ref(new Map<string, string>());
const registerMaker = ref(new Map<string, string>());
const activate = ref(new Set<string>());
const confirmedSteps = ref<string[]>([]);
const checkRequired = ref(false);
const initialChannel = ref<Directory["apiProviders"][string]>();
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
  const current = d.apiProviders[id.value];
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
const channelAction = computed(() =>
  !draftPlan.value.changes.length
    ? "保存渠道"
    : writeChannel.value
      ? "保存渠道和入口"
      : "保存入口映射"
);
const kind = computed(() =>
  makers.value ? "modelProviders" : channels.value ? "apiProviders" : "actualModels"
);
const label = computed(() => definitionTabs[props.tab]);
const target = computed(() => String(route.query.definition ?? ""));
const entries = computed(() => props.directory[kind.value]);
const selected = computed(() =>
  Object.hasOwn(entries.value, target.value) ? target.value : ""
);
const current = computed(() => props.directory.apiProviders[selected.value]);
const mappingRows = computed(() =>
  Object.entries(current.value?.modelMapping ?? {}).map(([id, upstream]) => {
    const maker = props.directory.actualModels[id].modelProvider;
    const entry = maker ? props.directory.desktopMappings?.[maker] : undefined;
    return {
      id,
      upstream,
      maker: maker ? props.directory.modelProviders[maker].displayName : undefined,
      path: maker ? "/desktop/" + maker : undefined,
      names: desktopNames.value.get(id),
      enabled: entry?.enabled,
      full: !!entry && Object.keys(entry.models).length >= 100
    };
  })
);
const focusModel = ref("");
const supply = computed(() => props.inventory.models.get(selected.value));
const previewModel = computed(() => previewModels.value?.get(selected.value));
const model = computed(() => props.directory.actualModels[selected.value]);
const unregistered = computed(() =>
  [...props.inventory.models.values()].filter(
    (m) => m.catalog && !Object.hasOwn(props.directory.actualModels, m.id)
  )
);
const byMaker = computed(() => {
  const groups = new Map<string, string[]>();
  for (const [key, m] of Object.entries(props.directory.actualModels)) {
    const group = m.modelProvider ?? "";
    const list = groups.get(group) ?? [];
    list.push(key);
    groups.set(group, list);
  }
  return groups;
});
const rows = computed(() =>
  Object.entries(props.directory.apiProviders).filter(
    ([key, c]) =>
      (!filter.value || c.addressMode === filter.value) &&
      (!published.value || c.authentication === published.value) &&
      (!search.value ||
        [
          key,
          c.displayName,
          ...Object.values(c.modelMapping),
          ...Object.keys(c.modelMapping).flatMap((id) => [
            id,
            props.directory.actualModels[id].displayName ?? "",
            ...(desktopNames.value.get(id) ?? [])
          ])
        ].some((x) => x.toLowerCase().includes(search.value.toLowerCase())))
  )
);
const extraRows = computed(() =>
  scopeRows.value.filter((r) => extensions.value.has(r.actual))
);
const registrations = computed(() =>
  inspect(
    extraRows.value,
    props.directory,
    props.catalog,
    !!service.value?.coding,
    props.personal
  )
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
const problem = computed(() => {
  if (kind.value === "actualModels") {
    if (maker.value === "@new") {
      if (!validId(newMaker.value) || !makerName.value)
        return "请填写厂商名称和有效的厂商 ID";
      if (Object.hasOwn(props.directory.modelProviders, newMaker.value))
        return "该厂商已存在，请直接选择";
    }
  }
  if (!(kind.value === "actualModels" ? validModel(id.value) : validId(id.value)))
    return "请填写合法的稳定 ID";
  if (creating.value && Object.hasOwn(entries.value, id.value)) return "ID 已存在";

  if (kind.value !== "actualModels" && !name.value) return "请填写显示名称";
  if (channels.value) {
    if (
      mode.value === "fixed" &&
      (!endpoint.value.startsWith("https://") ||
        !validEndpoint(endpoint.value) ||
        new URL(endpoint.value).port)
    )
      return "请填写完整的公网 HTTPS 请求地址，使用 443 端口";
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
    if (missing.value.length) return "请先登记映射中的实际模型";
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
  }
  return "";
});
function open(key?: string) {
  focusModel.value = "";
  edits.value.clear();
  pasting.value = false;
  registerMaker.value.clear();
  extensions.value.clear();
  activate.value.clear();
  confirmedSteps.value = [];
  checkRequired.value = false;
  generatedId.value = channels.value && !key ? crypto.randomUUID() : "";
  id.value = key ?? generatedId.value;
  creating.value = !key;
  editing.value = true;
  error.value = "";
  revision.value = props.directory.revision;
  name.value = key ? (entries.value[key]?.displayName ?? "") : "";
  maker.value = key ? (props.directory.actualModels[key]?.modelProvider ?? "") : "";
  newMaker.value =
    maker.value && !Object.hasOwn(props.directory.modelProviders, maker.value)
      ? maker.value
      : "";
  makerName.value = newMaker.value;
  if (newMaker.value) maker.value = "@new";
  const c = channels.value && key ? props.directory.apiProviders[key] : undefined;
  initialChannel.value = c;
  mode.value = c?.addressMode ?? "fixed";
  auth.value = c?.authentication ?? "bearer";
  endpoint.value = c?.endpoint ?? "";
  pairs.value = c ? Object.entries(c.modelMapping) : [["", ""]];
}
function editMapping(modelId: string) {
  open(selected.value);
  focusModel.value = modelId;
}
function closeDesktop(next?: Directory) {
  if (next) {
    emit("changed", next);
    ElMessage.success("已保存客户端共享入口");
  }
  void router.replace(resourceLink("api-providers", undefined, selected.value));
}
function discardChannelDraft() {
  if (!editing.value || !channels.value || picked.value) return true;
  if (saving.value) return false;
  const modified = creating.value
    ? id.value !== generatedId.value ||
      mode.value !== "fixed" ||
      auth.value !== "bearer" ||
      name.value ||
      endpoint.value ||
      pairs.value.some(([model, up]) => model || up)
    : writeChannel.value;
  return (
    !(modified || draftPlan.value.changes.length || draftPlan.value.issue) ||
    window.confirm("放弃未保存的渠道和客户端名称修改？已保存的内容会保留。")
  );
}
onBeforeRouteUpdate(discardChannelDraft);
onBeforeRouteLeave((to) => to.name === "login" || discardChannelDraft());
function close() {
  if (saving.value || !discardChannelDraft()) return;
  const toDetail = editing.value && channels.value && !!selected.value;
  editing.value = false;
  error.value = "";
  if (!toDetail && (target.value || desktop.value))
    void router.replace(
      resourceLink(channels.value ? "api-providers" : "actual-models")
    );
}
watch(
  () => route.fullPath,
  () => {
    editing.value = false;
    batch.value = undefined;
    picked.value = undefined;
    error.value = "";
  }
);
// The directory has one revision across channels and maker entries. Never
// retry a partially acknowledged sequence until the administrator reads it back.
async function recheck() {
  if (saving.value) return;
  saving.value = true;
  try {
    const next =
      demo?.data.value.directory ??
      directorySchema.parse(
        await supplyRequest(props.base, signal.signal, "/definitions")
      );
    if (signal.signal.aborted) return;
    if (!channels.value) {
      emit("changed", next);
      editing.value = false;
      ElMessage.info("已重新读取模型库，请核对已保存的厂商和模型。");
      return;
    }
    const prior = next.apiProviders[id.value];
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
      editing.value = false;
      void router.replace(resourceLink("api-providers", undefined, id.value));
      ElMessage.success("已核对，当前渠道和入口与草稿一致");
    }
  } catch {
    error.value = "暂时无法读取最新定义，请稍后再次核对。";
  } finally {
    saving.value = false;
  }
}
async function save(extra?: "actual-models", extraId?: string) {
  if (saving.value || (!extra && problem.value)) return;
  const key = extraId ?? id.value,
    tab = extra ?? props.tab;
  const registration =
    extra === "actual-models" ? registerMaker.value.get(key) : undefined;
  if (
    extra &&
    !window.confirm(
      "确认独立登记 " +
        key +
        (registration ? "，归属 " + registration : "") +
        "？关闭当前草稿后，该定义仍然保留。"
    )
  )
    return;
  const data: Record<string, unknown> = extra
    ? registration
      ? { modelProvider: registration }
      : {}
    : {
        ...(name.value ? { displayName: name.value } : {}),
        ...(channels.value
          ? {
              addressMode: mode.value,
              authentication: auth.value,
              ...(mode.value === "fixed" ? { endpoint: endpoint.value } : {}),
              modelMapping: Object.fromEntries(pairs.value)
            }
          : !makers.value && maker.value
            ? { modelProvider: maker.value === "@new" ? newMaker.value : maker.value }
            : {})
      };
  const channelEdit = !extra && tab === "api-providers";
  if (
    channelEdit &&
    (checkRequired.value || revision.value !== props.directory.revision)
  ) {
    checkRequired.value = true;
    error.value = "定义已更新，请重新核对后保存。";
    return;
  }
  const changes = channelEdit ? draftPlan.value.changes : [];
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
    if (tab === "actual-models" && !extra && maker.value === "@new") {
      result = await definitionWriter(props.base, signal.signal, demo)(
        "model-providers",
        newMaker.value,
        { displayName: makerName.value },
        revision.value,
        true
      );
      if (signal.signal.aborted) return;
      maker.value = newMaker.value;
      confirmedSteps.value.push("已登记厂商 " + makerName.value);
    }
    if (channelEdit && extraRows.value.length) {
      const todo = registrations.value,
        write = definitionWriter(props.base, signal.signal, demo);
      for (const [owner, displayName] of todo.makers) {
        result = await write(
          "model-providers",
          owner,
          { displayName },
          result.revision,
          true
        );
        confirmedSteps.value.push("登记厂商 " + displayName);
      }
      for (const m of todo.models.values()) {
        result = await write(
          "actual-models",
          m.id,
          { modelProvider: m.maker, displayName: m.displayName },
          result.revision,
          !m.update,
          service.value?.coding
        );
        confirmedSteps.value.push("登记型号 " + m.id);
      }
    }
    if (!channelEdit || writeChannel.value) {
      result = await definitionWriter(props.base, signal.signal, demo)(
        tab,
        key,
        data,
        result.revision,
        creating.value || !!extra
      );
      if (signal.signal.aborted) return;
      if (channelEdit) {
        if (creating.value) createdChannel.value = key;
        confirmedSteps.value.push("渠道已保存");
        creating.value = false;
        initialChannel.value = result.apiProviders[key];
      }
    }
    for (const change of changes) {
      result = await saveDesktop(props.base, signal.signal, demo, result, change);
      if (signal.signal.aborted) return;
      confirmedSteps.value.push(change.maker + " 入口已保存");
    }
    revision.value = result.revision;
    emit("changed", result);
    if (!extra) {
      editing.value = false;
      void router.replace(resourceLink(tab, undefined, key));
    }
    if (!channelEdit || changes.length)
      ElMessage.success(
        changes.length ? "已保存渠道与客户端映射" : "已保存" + definitionTabs[tab]
      );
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
  <section class="definitions">
    <div class="llm-panel def-head">
      <div>
        <h2 v-if="channels">
          {{ Object.keys(directory.apiProviders).length }} 个 API 渠道
        </h2>
        <h2 v-else-if="emptyLibrary">模型库为空</h2>
        <h2 v-else>
          {{ Object.keys(directory.modelProviders).length }} 个厂商 <span> · </span>
          {{ Object.keys(directory.actualModels).length }} 个实际模型
        </h2>
        <span>{{
          channels
            ? "选择服务或填写网关地址。每个账号单独配置密钥和并发。"
            : emptyLibrary
              ? "选择厂商和型号，或粘贴已有清单。也可以直接接入 API 渠道，保存时补齐模型。"
              : demo
                ? "新模型默认启用。禁用后停止接受新请求，保留渠道和账号配置。"
                : "这里仅显示已登记的模型。上架和使用权限由 Gateway 管理。"
        }}</span>
      </div>
      <div v-if="channels" class="detail-actions">
        <button type="button" class="llm-button" @click="emit('magpie')">
          接入 Magpie
        </button>
        <router-link class="llm-button" :to="desktopLink()">兼容入口设置</router-link>
        <button class="solid-action" @click="open()"><Plus />添加 API 渠道</button>
      </div>
      <div v-else class="detail-actions">
        <button
          class="llm-button"
          type="button"
          @click="batch = { maker: '', paste: true }"
        >
          粘贴 JSON
        </button>
        <button
          class="solid-action"
          @click="batch = { maker: filter === '@none' ? '' : filter }"
        >
          <Plus />添加模型
        </button>
      </div>
    </div>
    <div v-if="channels ? !emptyChannels : !emptyLibrary" class="def-tools">
      <label
        ><Search /><input
          v-model.trim="search"
          :placeholder="
            channels ? '搜索渠道、模型、客户端或上游名称' : '搜索厂商、模型名称或 ID'
          "
          type="search"
          :aria-label="channels ? '搜索 API 渠道' : '搜索厂商或模型'"
      /></label>
      <select v-if="channels" v-model="filter" aria-label="地址来源">
        <option value="">全部来源</option>
        <option value="fixed">固定公网</option>
        <option value="host">Host 指定</option>
      </select>
      <select v-else v-model="filter" aria-label="厂商">
        <option value="">全部厂商</option>
        <option v-if="byMaker.has('')" value="@none">未归属厂商</option>
        <option v-for="(v, k) in directory.modelProviders" :key="k" :value="k">
          {{ v.displayName }}
        </option>
      </select>
      <select v-if="channels" v-model="published" aria-label="认证">
        <option value="">全部认证</option>
        <option>bearer</option>
        <option>x-api-key</option>
        <option>none</option>
      </select>
      <select v-else v-model="published" aria-label="服务状态">
        <option value="">全部状态</option>
        <option value="yes">{{ demo ? "已启用" : "已上架" }}</option>
        <option value="no">{{ demo ? "已禁用" : "未上架" }}</option>
      </select>
    </div>
    <ModelGroups
      v-if="!channels && !emptyLibrary"
      :directory="directory"
      :inventory="inventory"
      :by-maker="byMaker"
      :search="search"
      :filter="filter"
      :status="published"
      :preview-models="previewModels"
      :default-id="demo?.data.value.defaultModel"
      @enable="setEnabled"
      @add="batch = { maker: $event }"
    />
    <div v-else-if="channels && !emptyChannels" class="llm-panel def-list">
      <div class="def-row def-label">
        <span>API 渠道</span><span>服务目标</span><span>模型范围</span>
      </div>
      <router-link
        v-for="[key, v] in rows"
        :key="key"
        :to="resourceLink(tab, undefined, key)"
        class="def-row"
      >
        <div>
          <b>{{ v.displayName || key }}</b>
        </div>
        <span
          >{{ v.addressMode === "host" ? "由 Host 指定" : v.endpoint?.split("/")[2]
          }}<small>{{ v.authentication }}</small></span
        >
        <span>{{ Object.keys(v.modelMapping).length }} 个模型</span>
        <ArrowRight
      /></router-link>
      <p v-if="!rows.length" class="llm-empty">暂无匹配的{{ label }}</p>
    </div>
    <details v-if="!channels && unregistered.length" class="llm-panel def-extra">
      <summary>已上架未登记 · {{ unregistered.length }} 个</summary>
      <button
        v-for="m in unregistered"
        :key="m.id"
        class="llm-text"
        @click="batch = { maker: m.catalog?.modelProvider || '', model: m.id }"
      >
        登记 {{ m.id
        }}{{ m.catalog?.modelProvider ? " · " + m.catalog.modelProvider : "" }}
      </button>
    </details>
    <ModelBatch
      v-if="batch"
      :initial="batch"
      :base="base"
      :catalog="catalog"
      :aliases="aliases"
      :personal="personal"
      :directory="directory"
      @changed="emit('changed', $event)"
      @close="batch = undefined"
      @done="finishBatch"
    />
    <RegisterService
      v-else-if="picked"
      :base="base"
      :catalog="catalog"
      :directory="directory"
      :personal="personal"
      :preset="picked"
      @back="picked = undefined"
      @close="
        picked = undefined;
        close();
      "
      @created="created"
      @changed="emit('changed', $event)"
      @refresh="
        picked = undefined;
        editing = false;
        emit('refresh');
      "
    />
    <DesktopPanel
      v-else-if="desktop && (!target || selected)"
      :key="selected"
      :directory="directory"
      :base="base"
      :channel-id="selected"
      :personal="personal"
      :published="publishedModels"
      @saved="closeDesktop"
      @close="closeDesktop()"
    />
    <component
      :is="channels && editing && creating ? ElDialog : ElDrawer"
      v-else-if="editing || target"
      :model-value="true"
      class="xa-detail"
      :class="{
        'xa-form-dialog': channels && editing && creating,
        'channel-dialog': channels && editing && creating
      }"
      v-bind="
        channels && editing && creating
          ? { width: 'min(980px,96vw)', top: 'min(5vh,44px)' }
          : { size: channels ? 'min(820px,100%)' : 'min(640px,100%)' }
      "
      :title="
        editing && creating && channels
          ? '添加 API 渠道'
          : (editing ? (creating ? '新增' : '修改') + (channels ? ' ' : '') : '') +
            label +
            (editing ? '' : '详情')
      "
      :before-close="close"
      :close-on-click-modal="!editing"
    >
      <div
        v-if="editing"
        class="llm editor definition-form"
        :class="{ 'channel-edit': channels }"
        :inert="saving"
      >
        <template v-if="tab === 'actual-models'">
          <label
            >模型厂商<select
              v-model="maker"
              :disabled="
                !!directory.makersLocked && !!directory.actualModels[id]?.modelProvider
              "
              @change="error = ''"
            >
              <option value="">暂未指定</option>
              <option v-for="(m, k) in directory.modelProviders" :key="k" :value="k">
                {{ m.displayName }}{{ m.displayName === k ? "" : " · " + k }}
              </option>
              <option value="@new">＋ 其他厂商</option>
            </select></label
          >
          <small
            v-if="directory.makersLocked && directory.actualModels[id]?.modelProvider"
            >消费路由已锁定此模型的厂商。</small
          >
          <small v-if="personal && maker && !directory.actualModels[id]?.modelProvider"
            >登记后厂商归属会锁定，请核对已有个人 Key 的使用范围。</small
          >
          <div v-if="maker === '@new'" class="new-maker">
            <label
              >厂商名称<input
                v-model.trim="makerName"
                placeholder="例如 OpenAI"
                maxlength="128"
            /></label>
            <label
              >厂商 ID<input
                v-model.trim="newMaker"
                placeholder="例如 OpenAI"
                maxlength="64"
            /></label>
            <small>保存时先登记厂商，再添加模型。已登记的厂商会保留。</small>
          </div>
          <label
            >模型名称<input
              v-model.trim="name"
              placeholder="例如 Claude Haiku 4.5"
              maxlength="128"
          /></label>
        </template>
        <label v-if="!channels" class="inline-field"
          >{{ tab === "actual-models" ? "实际模型 ID" : "稳定 ID"
          }}<input
            v-model.trim="id"
            :disabled="!creating"
            autocomplete="off"
            placeholder="例如 claude-haiku-4.5"
            @input="error = ''"
        /></label>
        <label v-if="makers" class="inline-field"
          >显示名称<input
            v-model.trim="name"
            maxlength="128"
            placeholder="模型厂商名称"
        /></label>
        <template v-if="channels">
          <button
            v-if="creating"
            type="button"
            class="llm-text"
            @click="discardChannelDraft() && emit('magpie')"
          >
            接入 Magpie · 从网关发现模型 →
          </button>
          <p v-if="creating && hostNotice" role="status">{{ hostNotice }}</p>
          <ChannelFields
            v-model:name="name"
            v-model:channel-id="id"
            v-model:address="endpoint"
            v-model:mode="mode"
            v-model:auth="auth"
            :creating="creating"
            :catalog="catalog"
            :has-models="pairs.some(([model, up]) => !!model || !!up)"
            :directory="directory"
            :busy="checkRequired"
            @paste="pasting = $event"
            @imported="importRows"
            @fill="picked = $event"
          >
            <ServiceModels
              v-if="creating"
              v-model="scopeRows"
              :directory="directory"
              :catalog="catalog"
              @manual="manualMapping"
            />
          </ChannelFields>
          <template v-if="!creating && service">
            <ChannelCatalog
              v-model="scopeRows"
              :directory="directory"
              :catalog="catalog"
              :preset="service"
              editing
            />
            <small
              >更新后，已安装的账号仍使用原版本。请在 Host
              渠道核对差异并显式采用。</small
            >
          </template>
          <template v-if="!pasting">
            <p v-if="registrations.models.size" class="llm-warning">
              保存时同时登记<template v-if="registrations.makers.size">
                {{ registrations.makers.size }} 个厂商、</template
              >
              {{ registrations.models.size }} 个型号。请核对厂商归属，保存后将锁定。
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
                  :catalog="Object.keys(directory.actualModels)"
                  :directory="directory"
                  :supply="inventory.models"
                  :desktop-names="desktopNames"
                  :desktop-edits="edits"
                  :activating="activate"
                  :focus-model="focusModel"
                  :creating-channel="creating"
                  definitions
                  @desktop="(key, value) => edits.set(key, value)"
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
              <small v-if="aliases.includes(key)"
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
                  <option value="">暂不指定厂商 · 仅配置上游</option>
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
                  :disabled="saving || checkRequired"
                  @click="save('actual-models', key)"
                >
                  登记实际模型
                </button>
              </template>
            </div>

            <div v-if="draftPlan.changes.length" class="mapping-impact" role="status">
              <b>客户端名称由同厂商的渠道共用</b>
              <div v-for="change in draftPlan.changes" :key="change.maker">
                <strong v-if="!change.enabled"
                  >{{ change.maker }} · 保存后仍停用</strong
                >
                <p v-for="line in change.delta" :key="line">{{ line }}</p>
                <small v-if="change.others.length"
                  >其他相关渠道 · {{ change.others.join("、") }}</small
                >
              </div>
              <small v-if="!personal"
                >当前为平台登录模式。启用个人 API Key 模式后才能使用兼容入口。</small
              >
            </div>
            <p v-if="confirmedSteps.length" role="status">
              {{ confirmedSteps.join(" · ") }}
            </p>
          </template>
        </template>
        <p v-if="!channels && confirmedSteps.length" role="status">
          {{ confirmedSteps.join(" · ") }}，已完成项会保留。
        </p>
        <template v-if="!pasting">
          <p
            v-if="
              error ||
              (problem &&
                ((!channels && !!id) ||
                  (id && name && pairs.some(([key]) => key) && !missing.length)))
            "
            :class="error || draftPlan.issue ? 'llm-warning' : 'llm-muted'"
            :role="error || draftPlan.issue ? 'alert' : 'status'"
          >
            {{ error || problem }}
          </p>
          <div class="detail-actions form-actions">
            <span v-if="channels && creating" class="draft-total" role="status"
              >已选 {{ pairs.filter(([model]) => model).length }} 个模型
              <template
                v-if="problem && (!name || !endpoint || !pairs.some(([m]) => m))"
              >
                ·
                {{
                  !name
                    ? "请填写渠道名称"
                    : mode === "fixed" && !endpoint
                      ? "请填写有效地址"
                      : !pairs.some(([m]) => m)
                        ? "请选择型号"
                        : ""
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
                !!problem ||
                saving ||
                (channels && !writeChannel && !draftPlan.changes.length)
              "
              @click="save()"
            >
              {{
                saving
                  ? "保存中…"
                  : channels
                    ? channelAction
                    : makers
                      ? "保存厂商"
                      : "保存模型"
              }}
            </button>
          </div>
        </template>
      </div>
      <div v-else-if="selected" class="llm editor definition-form">
        <div>
          <small>{{ selected }}</small>
          <h2>{{ entries[selected].displayName || selected }}</h2>
        </div>
        <button class="llm-button" @click="open(selected)">
          {{ channels ? "编辑渠道和模型映射" : "修改" + label }}
        </button>
        <template v-if="makers">
          <button class="solid-action" @click="batch = { maker: selected }">
            <Plus />在此厂商下新增模型
          </button>
          <h3>关联的实际模型</h3>
          <router-link
            v-for="key in byMaker.get(selected)"
            :key="key"
            :to="resourceLink('actual-models', undefined, key)"
            >{{ key
            }}<template v-if="!demo">
              · {{ inventory.models.get(key)?.catalog ? "已上架" : "未上架" }}</template
            ><template v-else-if="!previewModels?.get(key)?.listed">
              · 已禁用</template
            ></router-link
          ></template
        >
        <template v-else-if="channels">
          <button
            v-if="current.addressMode === 'fixed'"
            type="button"
            class="solid-action"
            @click="
              emit('account', {
                definition: selected,
                models:
                  createdChannel === selected
                    ? Object.keys(current.modelMapping)
                    : undefined
              })
            "
          >
            为此渠道添加账号
          </button>
          <p v-if="hostNotice" role="status">{{ hostNotice }}</p>
          <h3>渠道配置 · v{{ current.definitionRevision }}</h3>
          <span
            >{{ current.endpoint || "由 Host 选择并确认本地目标" }} ·
            {{ current.authentication }}</span
          >
          <div class="mapping-title">
            <h3>模型名称对照</h3>
            <router-link
              v-if="mappingRows.some((r) => r.maker)"
              class="llm-button"
              replace
              :to="desktopLink(selected)"
              >入口地址与开关</router-link
            >
            <small v-else>请先为实际模型登记厂商，再配置兼容入口。</small>
          </div>
          <div class="channel-names">
            <div class="name-row name-labels">
              <b>客户端请求名</b><b>实际模型</b><b>上游请求模型</b>
            </div>
            <div v-for="r in mappingRows" :key="r.id" class="name-row">
              <div data-label="客户端请求名">
                <template v-if="r.names">
                  <button
                    type="button"
                    class="llm-text"
                    :aria-label="'修改 ' + r.id + ' 的客户端请求名'"
                    @click="editMapping(r.id)"
                  >
                    {{ r.names.join("、") }}
                  </button>
                  <small :title="base + r.path"
                    >{{ r.path
                    }}{{
                      !r.enabled
                        ? " · 入口已停用"
                        : !personal
                          ? " · 个人模式未启用"
                          : ""
                    }}</small
                  >
                </template>
                <button
                  v-else-if="r.maker && !r.full"
                  type="button"
                  class="llm-text"
                  :aria-label="'为 ' + r.id + ' 添加客户端请求名'"
                  @click="editMapping(r.id)"
                >
                  添加名称
                </button>
                <small v-else>{{ r.maker ? "入口名称已满" : "未指定厂商" }}</small>
              </div>
              <div data-label="实际模型">
                <router-link :to="resourceLink('actual-models', undefined, r.id)">{{
                  r.id
                }}</router-link>
                <small v-if="r.maker">{{ r.maker }}</small>
              </div>
              <div data-label="上游请求模型">{{ r.upstream }}</div>
            </div>
          </div>
          <small
            >兼容入口按路径区分同名请求。当前分组决定个人 Key
            的渠道，渠道决定上游请求名。 原生 API 别名独立配置。</small
          >
          <router-link :to="resourceLink('instances')"
            >前往执行资源管理账号与生效配置 →</router-link
          >
          <button
            v-if="personal && journey?.openGroups && mappingRows.some((r) => r.maker)"
            class="llm-button"
            @click="
              journey.openGroups({
                create: true,
                service: {
                  channel: selected,
                  models: Object.keys(current.modelMapping)
                }
              })
            "
          >
            用此渠道创建模型分组
          </button>
          <button class="llm-button" @click="emit('configure', selected)">
            生成 Host 文件
          </button>
        </template>
        <template v-else>
          <router-link
            v-if="model.modelProvider"
            :to="resourceLink('model-providers', undefined, model.modelProvider)"
            >厂商 · {{ model.modelProvider }}</router-link
          >
          <small v-else>厂商未知</small>
          <p
            v-if="legacy?.[selected] && legacy[selected] !== model.modelProvider"
            class="llm-warning"
          >
            启动声明厂商为 {{ legacy[selected] }}，当前使用全局归属。
          </p>
          <p v-if="aliases.includes(selected)" class="llm-warning">
            该 ID 与当前客户端别名冲突，请核对目录。
          </p>
          <div v-if="previewModel">
            {{ previewModel.listed ? "已启用" : "已禁用" }} ·
            {{ previewModel.coding ? "仅编码" : "通用" }} · 别名
            {{ previewModel.aliases.join("、") || "—" }}
          </div>
          <div v-else>
            {{
              supply?.catalog
                ? "已上架 · " + (supply.catalog.codingOnly ? "仅编码" : "通用")
                : "未上架"
            }}
            · 别名 {{ supply?.catalog?.aliases?.join("、") || "—" }}
            <Publication
              v-if="!supply?.catalog"
              :ids="[selected]"
              :maker="model.modelProvider ?? undefined"
            />
          </div>
          <button
            v-if="previewModel && selected !== demo?.data.value.defaultModel"
            class="llm-button"
            @click="setEnabled(selected, !previewModel.listed)"
          >
            {{ previewModel.listed ? "禁用模型" : "启用模型" }}
          </button>
          <small v-else-if="previewModel"
            >当前默认模型。请先在其他模型的供给详情中设置新默认模型，再禁用此项。</small
          >
          <router-link :to="resourceLink('models', undefined, selected)"
            >查看模型供给和调度观察 →</router-link
          >
        </template>
      </div>
      <p v-else>当前目录没有这个定义，请返回列表刷新。</p></component
    >
  </section>
</template>
<style scoped>
.new-maker {
  display: grid;
  gap: 12px;
  padding: 16px;
  background: var(--rv-bg);
  border-radius: 10px;
}

.definition-form .form-actions {
  position: sticky;
  bottom: 0;
  justify-content: flex-end;
  background: var(--rv-surface);
  padding-block: 12px;
}
.definitions,
.definition-form {
  display: grid;
  gap: 16px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.def-head,
.def-tools,
.def-tools label {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.def-head {
  justify-content: space-between;
  padding: 22px;
}
.def-head h2 {
  margin: 6px 0;
  font-size: 23px;
}
.def-head span,
.definitions small,
.def-label,
.definition-form small {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.def-head svg,
.def-tools svg,
.def-row svg {
  width: 16px;
}
.def-tools label {
  flex: 1;
  gap: 6px;
}
.def-tools label {
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  padding: 0 12px;
  border-radius: 9px;
}
.def-tools label:focus-within {
  border-color: var(--rv-primary);
}
.def-tools input {
  outline: none;
  border: none;
  height: 36px;
  background: transparent;
  color: var(--rv-text);
  flex: 1;
  min-width: 120px;
}
.def-list {
  overflow: hidden;
}
.def-row {
  display: grid;
  align-items: center;
  grid-template-columns: 1.25fr 1.4fr 0.75fr 16px;
  gap: 12px;
  padding: 15px 20px;
  color: var(--rv-text);
  text-decoration: none;
  border-bottom: 1px solid var(--rv-border);
  overflow-wrap: anywhere;
}
.def-row small {
  display: block;
  margin-top: 4px;
  font-family: monospace;
}
.def-row:hover,
.def-label {
  background: var(--rv-bg);
}
.def-row span {
  justify-self: start;
}
.def-extra {
  padding: 14px 18px;
}
.def-extra summary {
  cursor: pointer;
  font-size: 14px;
  color: var(--rv-text-secondary);
}
.def-extra button {
  display: block;
  margin-top: 10px;
}
.definition-form a {
  color: var(--rv-primary);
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
.mapping-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.channel-names {
  font-size: 13px;
}
.name-row {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
  padding: 11px 0;
  border-bottom: 1px solid var(--rv-border);
}
.name-row a,
.name-row small {
  display: block;
}
.name-row button {
  overflow-wrap: anywhere;
  text-align: left;
}
.name-row small {
  margin-top: 3px;
}
.name-labels {
  color: var(--rv-text-secondary);
}
@media (max-width: 560px) {
  .name-row {
    grid-template-columns: minmax(0, 1fr);
    gap: 6px;
  }
  .name-labels {
    display: none;
  }
  .name-row > div {
    display: grid;
    grid-template-columns: 100px minmax(0, 1fr);
    align-items: baseline;
    column-gap: 8px;
  }
  .name-row :is(button, small, a) {
    grid-column: 2;
  }
  .name-row [data-label]::before {
    content: attr(data-label);
    color: var(--rv-text-secondary);
    font-size: 12px;
  }
}
@media (max-width: 720px) {
  .def-row {
    grid-template-columns: 1fr 1fr;
    font-size: 13px;
    padding: 12px;
  }
  .def-label,
  .def-row svg {
    display: none;
  }
}
</style>
