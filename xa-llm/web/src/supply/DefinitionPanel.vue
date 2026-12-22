<script setup lang="ts">
import {
  defineAsyncComponent,
  computed,
  ref,
  inject,
  onBeforeUnmount,
  watch
} from "vue";
import { ElDrawer, ElMessage } from "element-plus";
import { Plus, Search, ArrowRight } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";
import {
  definitionTabs,
  desktopLink,
  resourceLink,
  type DefinitionTab
} from "../pages";
import { demoKey } from "../preview/key";
import { useJourney } from "../shared/journey";
import { supplyRequest, SupplyFailure } from "./managed";
import { desktopNames as indexNames } from "./desktop";
import type { Inventory } from "../resources/inventory";
import { definitionWriter, directorySchema, type Directory } from "./definitions";
import { authenticationLabel, validId, validModel } from "./summary";
import type { Model } from "../shared/observations";
import type { Start } from "./onboarding";
import ChannelEditor from "./ChannelEditor.vue";
import Publication from "../reference/Publication.vue";
const ModelBatch = defineAsyncComponent(() => import("./ModelBatch.vue"));
import ModelGroups from "./ModelGroups.vue";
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
const createdChannel = ref("");
function savedChannel(key: string) {
  if (!id.value) createdChannel.value = key;
  editing.value = false;
  void router.replace(resourceLink("api-providers", undefined, key));
}
const search = ref(""),
  filter = ref(""),
  published = ref(""),
  editing = ref(false),
  saving = ref(false),
  error = ref("");
const id = ref(""),
  name = ref(""),
  maker = ref("");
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
const confirmedSteps = ref<string[]>([]);
const checkRequired = ref(false);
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
  return makers.value && !name.value ? "请填写显示名称" : "";
});
function open(key?: string) {
  focusModel.value = "";
  confirmedSteps.value = [];
  checkRequired.value = false;
  id.value = key ?? "";
  editing.value = true;
  error.value = "";
  if (channels.value) return;
  revision.value = props.directory.revision;
  name.value = key ? (entries.value[key]?.displayName ?? "") : "";
  maker.value = key ? (props.directory.actualModels[key]?.modelProvider ?? "") : "";
  newMaker.value =
    maker.value && !Object.hasOwn(props.directory.modelProviders, maker.value)
      ? maker.value
      : "";
  makerName.value = newMaker.value;
  if (newMaker.value) maker.value = "@new";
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
function close() {
  if (saving.value) return;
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
    emit("changed", next);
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
  const write = definitionWriter(props.base, signal.signal, demo);
  try {
    if (!makers.value && maker.value === "@new") {
      const next = await write(
        "model-providers",
        newMaker.value,
        { displayName: makerName.value },
        revision.value,
        true
      );
      if (signal.signal.aborted) return;
      revision.value = next.revision;
      maker.value = newMaker.value;
      emit("changed", next);
      confirmedSteps.value.push("已登记厂商 " + makerName.value);
    }
    const result = await write(
      props.tab,
      id.value,
      {
        ...(name.value ? { displayName: name.value } : {}),
        ...(!makers.value && maker.value ? { modelProvider: maker.value } : {})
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
            ? "配置渠道的认证方式和模型范围。服务地址可以由执行 Host 在首次接入时指定。"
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
        <option value="bearer">Bearer</option>
        <option>x-api-key</option>
        <option value="none">免认证</option>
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
          }}<small>{{ authenticationLabel(v.authentication) }}</small></span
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
    <ChannelEditor
      v-else-if="channels && editing"
      :base="base"
      :directory="directory"
      :catalog="catalog"
      :personal="personal"
      :definition="id || undefined"
      :focus-model="focusModel"
      :host-notice="hostNotice"
      @magpie="emit('magpie')"
      @changed="emit('changed', $event)"
      @saved="savedChannel"
      @close="close"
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
    <ElDrawer
      v-else-if="editing || target"
      :model-value="true"
      class="xa-detail"
      :size="channels ? 'min(820px,100%)' : 'min(640px,100%)'"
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
            {{ authenticationLabel(current.authentication) }}</span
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
      <p v-else>当前目录没有这个定义，请返回列表刷新。</p>
    </ElDrawer>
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
.definition-form .solid-action:disabled {
  opacity: 0.55;
  cursor: not-allowed;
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
