<script setup lang="ts">
import { mappings, nativeName } from "../shared/protocols";
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from "vue";
import { ElDrawer, ElMessage } from "element-plus";
import { Plus, Search } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";
import { definitionTabs, resourceLink } from "../pages";
import { useWorkspaceApi } from "../shared/api";
import type { Model } from "../shared/observations";
import ModelGroups from "./ModelGroups.vue";
import { useReference } from "../reference/catalog";
import { useModelProfile } from "../reference/profile";
import ModelFacts from "../reference/ModelFacts.vue";
import "./definitions.css";
import { libraryPath, snapshotSchema } from "../reference/library";
import {
  downloadJSON,
  definitionWriter,
  modelLibrary,
  directorySchema,
  type Directory
} from "./definitions";
import { SupplyFailure } from "./managed";
import { validId, validModel } from "./summary";

const { snapshot, failed: referenceError } = useReference();
const priceFilter = ref("");
const kindFilter = ref("");
const profile = useModelProfile(true);
const ModelBatch = defineAsyncComponent(() => import("./ModelBatch.vue"));

const props = defineProps<{
  tab: "model-providers" | "actual-models";
  directory: Directory;
  base: string;
  personal: boolean;
  catalog: Model[];
  aliases: string[];
}>();
const emit = defineEmits<{
  changed: [Directory];
}>();

const { transport, supply } = useWorkspaceApi();
const route = useRoute();
const router = useRouter();
const aliasText = ref("");
const defaultModel = ref(false);
const search = ref("");
const filter = ref("");
const editing = ref(false);
const saving = ref(false);
const error = ref("");
const id = ref("");
const name = ref("");
const maker = ref("");
const revision = ref(0),
  profileRevision = ref(0);
const newMaker = ref("");
const makerName = ref("");
const batch = ref<{ maker: string; json?: string }>();
const confirmedSteps = ref<string[]>([]);
const checkRequired = ref(false);

const signal = new AbortController();
onBeforeUnmount(() => signal.abort());

const emptyLibrary = computed(
  () =>
    !Object.keys(props.directory.actualModels).length &&
    !Object.keys(props.directory.modelProviders).length
);
const makers = computed(() => props.tab === "model-providers");
const kind = computed(() => (makers.value ? "modelProviders" : "actualModels"));
const label = computed(() => definitionTabs[props.tab]);
const target = computed(() => String(route.query.definition ?? ""));
const entries = computed(() => props.directory[kind.value]);
const selected = computed(() =>
  Object.hasOwn(entries.value, target.value) ? target.value : ""
);
const model = computed(() => props.directory.actualModels[selected.value]);
const spec = computed(() =>
  profile(
    selected.value,
    model.value?.modelProvider,
    model.value?.kind === "video",
    undefined,
    model.value?.profile
  )
);
const channels = computed(() => {
  const key = selected.value;
  if (!key || makers.value) return [];
  return Object.entries(props.directory.apiProviders).flatMap(([id, v]) => {
    const names = mappings(v)
      .filter((m) => m.id === key)
      .map((m) =>
        v.protocols ? nativeName(m.protocol) + " → " + m.upstream : m.upstream
      );
    return names.length
      ? [{ id, name: v.displayName, upstream: names.join(" · ") }]
      : [];
  });
});
const blockers = computed(() => {
  const key = selected.value;
  if (!key || makers.value) return [];
  return [
    ...channels.value.map((v) => "API 渠道 · " + v.name),
    ...Object.entries(props.directory.desktopMappings ?? {})
      .filter(([, v]) => Object.values(v.models).includes(key))
      .map(([k]) => "Desktop · " + k)
  ];
});
async function deleteModel() {
  const key = selected.value,
    revision = props.directory.revision;
  if (
    !key ||
    saving.value ||
    makers.value ||
    blockers.value.length ||
    checkRequired.value
  )
    return;
  if (
    !window.confirm(
      "删除实际模型 " +
        key +
        "？" +
        (props.directory.defaultModel === key ? "同时清除默认型号。" : "") +
        (model.value.aliases?.length ? "此模型的原生别名也会删除。" : "") +
        "历史用量保留。此操作无法撤销。"
    )
  )
    return;
  saving.value = true;
  try {
    const next = directorySchema.parse(
      await supply(props.base, signal.signal, "/definitions/models", {
        revision,
        operation: "delete",
        id: key
      })
    );
    if (signal.signal.aborted) return;
    if (Object.hasOwn(next.actualModels, key) || next.revision !== revision + 1)
      throw new Error();
    emit("changed", next);
    ElMessage.success("已删除实际模型 " + key);
    if (target.value === key) void router.replace(resourceLink("actual-models"));
  } catch (e) {
    if (signal.signal.aborted) return;
    checkRequired.value = true;
    error.value =
      e instanceof SupplyFailure ? e.message : "删除结果未确认，请重新读取并核对。";
  } finally {
    saving.value = false;
  }
}
// JSON object iteration order can change after a Runtime restart. Use the same stable IDs as export.
const makerIds = computed(() => Object.keys(props.directory.modelProviders).sort());
const byMaker = computed(() => {
  const groups = new Map<string, string[]>(makerIds.value.map((id) => [id, []]));
  for (const key of Object.keys(props.directory.actualModels).sort()) {
    const group = props.directory.actualModels[key].modelProvider ?? "";
    const list = groups.get(group) ?? [];
    list.push(key);
    groups.set(group, list);
  }
  return groups;
});
const problem = computed(() => {
  if (!makers.value) {
    if (!maker.value) return "请选择厂商";
    if (maker.value === "@new") {
      if (!validId(newMaker.value) || !makerName.value)
        return "请填写厂商名称和有效的厂商 ID";
      if (Object.hasOwn(props.directory.modelProviders, newMaker.value))
        return "该厂商已存在，请直接选择";
    }
  }
  if (!(makers.value ? validId(id.value) : validModel(id.value)))
    return "请填写合法的稳定 ID";
  return makers.value && !name.value ? "请填写显示名称" : "";
});

async function exportModels() {
  saving.value = true;
  try {
    const result = snapshotSchema.parse(
      await supply(props.base, signal.signal, libraryPath)
    );
    if (signal.signal.aborted) return;
    downloadJSON("xa-llm-models.v1.json", JSON.stringify(result.document, null, 2));
  } catch {
    if (!signal.signal.aborted) ElMessage.error("导出失败，请刷新模型库后再试。");
  } finally {
    saving.value = false;
  }
}
function editProfile() {
  const { modelProvider, displayName, kind, profile } = model.value;
  const id = selected.value;
  if (!modelProvider) return;
  batch.value = {
    maker: modelProvider,
    json: JSON.stringify(
      {
        schemaVersion: 1,
        models: [
          {
            id,
            modelProvider,
            displayName: displayName || id,
            kind: kind ?? "chat",
            profile: profile ?? {}
          }
        ]
      },
      null,
      2
    )
  };
}

function finishBatch(owner: string) {
  batch.value = undefined;
  search.value = priceFilter.value = kindFilter.value = "";
  if (filter.value !== owner) filter.value = "";
  if (target.value || props.tab !== "actual-models")
    void router.replace(resourceLink("actual-models"));
}

function open(key?: string) {
  const item = key ? props.directory.actualModels[key] : undefined;
  aliasText.value = item?.aliases?.join(", ") ?? "";
  defaultModel.value = !!key && props.directory.defaultModel === key;
  confirmedSteps.value = [];
  checkRequired.value = false;
  id.value = key ?? "";
  editing.value = true;
  error.value = "";
  revision.value = props.directory.revision;
  profileRevision.value = props.directory.profileRevision ?? 0;
  name.value = key ? (entries.value[key]?.displayName ?? "") : "";
  maker.value = key ? (props.directory.actualModels[key]?.modelProvider ?? "") : "";
  newMaker.value =
    maker.value && !Object.hasOwn(props.directory.modelProviders, maker.value)
      ? maker.value
      : "";
  makerName.value = newMaker.value;
  if (newMaker.value) maker.value = "@new";
}

function close() {
  if (saving.value) return;
  editing.value = false;
  error.value = "";
  if (target.value) void router.replace(resourceLink("actual-models"));
}

watch(
  () => route.fullPath,
  () => {
    editing.value = false;
    batch.value = undefined;
    checkRequired.value = false;
    error.value = "";
  }
);

// Re-read both versions before another edit after an uncertain response.
async function recheck() {
  if (saving.value) return;
  saving.value = true;
  try {
    const next = directorySchema.parse(
      await supply(props.base, signal.signal, "/definitions")
    );
    if (signal.signal.aborted) return;
    emit("changed", next);
    checkRequired.value = false;
    error.value = "";
    editing.value = false;
    ElMessage.info("已重新读取模型库，请核对已保存的厂商和模型。");
  } catch {
    error.value = "暂时无法读取最新定义，请稍后再次核对。";
  } finally {
    saving.value = false;
  }
}

async function save() {
  if (saving.value || problem.value || checkRequired.value) return;
  saving.value = true;
  error.value = "";
  const write = definitionWriter(props.base, signal.signal, transport);
  try {
    if (!makers.value && maker.value === "@new") {
      if (
        props.directory.revision !== revision.value ||
        (props.directory.profileRevision ?? 0) !== profileRevision.value
      )
        throw new SupplyFailure("revision_conflict");
      const next = await modelLibrary(props.base, signal.signal, transport).register(
        props.directory,
        new Map([[newMaker.value, makerName.value]]),
        []
      );
      revision.value = next.revision;
      profileRevision.value = next.profileRevision ?? 0;
      maker.value = newMaker.value;
      emit("changed", next);
      confirmedSteps.value.push("已登记厂商 " + makerName.value);
    }
    const result = await write(
      props.tab,
      id.value,
      {
        profileRevision: profileRevision.value,
        ...(name.value ? { displayName: name.value } : {}),
        ...(!makers.value && maker.value
          ? {
              modelProvider: maker.value,
              defaultModel: defaultModel.value,
              aliases: aliasText.value.split(/[,，\s]+/).filter(Boolean)
            }
          : {})
      },
      revision.value,
      false
    );
    if (signal.signal.aborted) return;
    emit("changed", result);
    editing.value = false;
    ElMessage.success("已保存" + label.value);
  } catch (e) {
    if (signal.signal.aborted) return;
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
    <div class="library-summary">
      <div v-if="emptyLibrary">
        <h2>模型库为空</h2>
        <span
          >选择厂商和型号，或粘贴已有清单。也可以直接接入 API
          渠道，保存时补齐模型。</span
        >
      </div>
      <div v-else class="totals">
        <span
          ><b>{{ Object.keys(directory.actualModels).length }}</b> 个模型</span
        >
        <span
          ><b>{{ Object.keys(directory.modelProviders).length }}</b> 个厂商</span
        >
      </div>
      <div class="detail-actions">
        <button
          v-if="!emptyLibrary"
          class="llm-text"
          type="button"
          :disabled="saving"
          @click="exportModels"
        >
          导出 JSON
        </button>
        <button
          class="llm-button"
          type="button"
          @click="batch = { maker: '', json: '' }"
        >
          导入 JSON
        </button>
        <button
          class="solid-action"
          @click="batch = { maker: filter === '@none' ? '' : filter }"
        >
          <Plus />添加模型
        </button>
      </div>
    </div>
    <div v-if="!emptyLibrary" class="def-tools">
      <label
        ><Search /><input
          v-model.trim="search"
          placeholder="搜索模型、ID、能力或厂商"
          type="search"
          aria-label="搜索厂商或模型"
      /></label>
      <select v-model="filter" aria-label="厂商">
        <option value="">全部厂商</option>
        <option v-if="byMaker.has('')" value="@none">未归属厂商</option>
        <option v-for="k in makerIds" :key="k" :value="k">
          {{ directory.modelProviders[k].displayName }}
        </option>
      </select>
      <select v-model="kindFilter" aria-label="模型分类">
        <option value="">全部分类</option>
        <option value="chat">文本</option>
        <option value="video">视频</option>
        <option value="incomplete">规格待补充</option>
      </select>
      <select v-model="priceFilter" aria-label="价格状态" :disabled="!snapshot">
        <option value="">全部价格状态</option>
        <option value="missing">暂无参考价</option>
        <option value="exact">型号匹配</option>
        <option value="official">官方请求名匹配</option>
        <option value="ambiguous">需核对参考身份</option>
      </select>
    </div>
    <div v-if="!emptyLibrary" class="legend">
      <span v-if="snapshot">官方参考价按输入 / 输出展示，单位为美元 / 百万 Token</span>
      <span v-if="snapshot">models.dev · {{ snapshot.date }}</span>
      <span v-else>{{
        referenceError ? "参考资料读取失败，请刷新后重试。" : "正在读取参考资料…"
      }}</span>
    </div>
    <ModelGroups
      v-if="!emptyLibrary"
      :directory="directory"
      :kind-filter="kindFilter"
      :price-filter="snapshot ? priceFilter : ''"
      :by-maker="byMaker"
      :search="search"
      :filter="filter"
      :default-id="directory.defaultModel"
      @add="batch = { maker: $event }"
    />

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
    <ElDrawer
      v-else-if="editing || target"
      :model-value="true"
      class="xa-detail"
      size="min(640px,100%)"
      :title="editing ? '修改' + label : label + '详情'"
      :before-close="close"
      :close-on-click-modal="!editing"
    >
      <div v-if="editing" class="llm editor definition-form" :inert="saving">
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
              <option v-for="k in makerIds" :key="k" :value="k">
                {{ directory.modelProviders[k].displayName
                }}{{ directory.modelProviders[k].displayName === k ? "" : " · " + k }}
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
                placeholder="厂商名称"
                maxlength="128"
            /></label>
            <label
              >厂商 ID<input
                v-model.trim="newMaker"
                placeholder="厂商 ID"
                maxlength="64"
            /></label>
            <small>保存时先登记厂商，再添加模型。已登记的厂商会保留。</small>
          </div>
          <label
            >模型名称<input
              v-model.trim="name"
              placeholder="模型显示名"
              maxlength="128"
          /></label>
          <label
            >客户端别名<input v-model="aliasText" placeholder="多个别名用逗号分隔"
          /></label>
          <small v-if="directory.actualModels[id]?.kind === 'video'"
            >视频模型 · 仅用于 Seedance API</small
          >
          <label
            v-if="directory.actualModels[id]?.kind !== 'video'"
            class="inline-field"
            ><input v-model="defaultModel" type="checkbox" />设为默认型号</label
          >
        </template>
        <label class="inline-field"
          >{{ tab === "actual-models" ? "实际模型 ID" : "稳定 ID"
          }}<input v-model="id" disabled
        /></label>
        <label v-if="makers" class="inline-field"
          >显示名称<input
            v-model.trim="name"
            maxlength="128"
            placeholder="模型厂商名称"
        /></label>
        <p v-if="confirmedSteps.length" role="status">
          {{ confirmedSteps.join(" · ") }}，已完成项会保留。
        </p>
        <p
          v-if="error || problem"
          :class="error ? 'llm-warning' : 'llm-muted'"
          :role="error ? 'alert' : 'status'"
        >
          {{ error || problem }}
        </p>
        <div class="detail-actions form-actions">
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
            :disabled="!!problem || saving"
            @click="save"
          >
            {{ saving ? "保存中…" : makers ? "保存厂商" : "保存模型" }}
          </button>
        </div>
      </div>
      <div v-else-if="selected" class="llm editor definition-form">
        <ModelFacts
          v-if="!makers"
          :profile="spec"
          :name="model.displayName"
          :maker="model.modelProvider"
          :maker-name="
            model.modelProvider &&
            directory.modelProviders[model.modelProvider]?.displayName
          "
        >
          <div class="detail-actions">
            <router-link
              v-if="model.modelProvider"
              :to="resourceLink('model-providers', undefined, model.modelProvider)"
              >厂商详情</router-link
            >
            <small v-if="model.aliases?.length"
              >客户端别名 · {{ model.aliases.join("、") }}</small
            >
            <small v-if="directory.defaultModel === selected">默认模型</small>
          </div>
        </ModelFacts>
        <div v-else>
          <h2>{{ entries[selected].displayName || selected }}</h2>
          <div class="definition-identity">
            厂商 ID · <code>{{ selected }}</code>
          </div>
        </div>
        <div class="detail-actions">
          <button
            v-if="!makers && model?.modelProvider"
            type="button"
            class="llm-button"
            :disabled="saving || checkRequired"
            @click="editProfile"
          >
            编辑 JSON
          </button>
          <button
            class="llm-button"
            :disabled="saving || checkRequired"
            @click="open(selected)"
          >
            修改{{ label }}
          </button>
          <button
            v-if="checkRequired"
            class="llm-button"
            :disabled="saving"
            @click="recheck"
          >
            重新读取模型库
          </button>
          <button
            v-else-if="!makers"
            class="llm-button delete-model"
            :disabled="!!blockers.length || saving"
            @click="deleteModel"
          >
            删除实际模型
          </button>
        </div>
        <p v-if="blockers.length" class="llm-muted">
          仍被 {{ blockers.join("、") }} 引用，无法删除。
        </p>
        <p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
        <template v-if="makers">
          <button class="solid-action" @click="batch = { maker: selected }">
            <Plus />在此厂商下新增模型
          </button>
          <h3>关联的实际模型</h3>
          <router-link
            v-for="key in byMaker.get(selected)"
            :key="key"
            :to="resourceLink('actual-models', undefined, key)"
            >{{ key }} ·
            {{
              directory.actualModels[key].kind === "video" ? "视频" : "对话"
            }}</router-link
          ></template
        >
        <template v-else>
          <section v-if="channels.length" class="model-channels">
            <strong>当前渠道定义 · 上游请求名</strong>
            <div v-for="channel in channels" :key="channel.id">
              <router-link :to="resourceLink('api-providers', undefined, channel.id)">
                {{ channel.name }}
              </router-link>
              <code>{{ channel.upstream }}</code>
            </div>
            <small
              >厂商由模型库登记。每个渠道单独指定上游名称，历史调用以当次记录为准。</small
            >
          </section>
          <p v-else class="llm-muted">暂无 API 渠道引用该实际模型。</p>
          <p v-if="spec.status === 'official'" class="llm-muted">
            按同厂商官方请求名匹配 {{ spec.standard?.canonical }}，仅用于参考定价。
          </p>
          <p v-if="!snapshot && !spec.video" class="llm-muted">
            {{ referenceError ? "参考资料读取失败" : "正在读取参考资料…" }}
          </p>
          <router-link :to="resourceLink('models', undefined, selected)"
            >查看模型供给和调度观察 →</router-link
          >
        </template>
      </div>
      <p v-else>当前目录没有这个定义，请返回列表刷新。</p>
    </ElDrawer>
  </section>
</template>
<style scoped>
.library-summary,
.totals,
.legend {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.library-summary,
.legend {
  justify-content: space-between;
}
.library-summary svg {
  width: 16px;
}
.library-summary .solid-action {
  min-height: 36px;
}
.totals {
  gap: 18px;
}
.totals b {
  font-size: 19px;
  color: var(--rv-text);
  margin-right: 2px;
  font-weight: 600;
}
.legend {
  font-size: 12px;
  gap: 6px;
}
.def-tools select {
  font-size: 13px;
  max-width: 165px;
  min-height: 38px;
}
.def-tools label {
  min-width: 200px;
}
@media (max-width: 680px) {
  .definitions .def-tools {
    gap: 6px;
  }
  .definitions .def-tools label {
    flex-basis: 100%;
  }
  .def-tools select {
    flex: 1;
    min-width: 0;
    padding-inline: 6px;
  }
  .totals b {
    font-size: 16px;
  }
  .totals {
    gap: 10px;
  }
  .library-summary .detail-actions {
    gap: 6px;
  }
}

.delete-model:not(:disabled) {
  color: var(--el-color-danger);
}
.definition-form p {
  margin: 0;
}
.definition-identity,
.model-channels {
  overflow-wrap: anywhere;
}
.model-channels {
  display: grid;
  gap: 10px;
  padding: 14px;
  border-radius: 10px;
  background: var(--rv-bg);
}
.model-channels div {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
  gap: 10px;
}
.new-maker {
  display: grid;
  gap: 12px;
  padding: 16px;
  background: var(--rv-bg);
  border-radius: 10px;
}
</style>
