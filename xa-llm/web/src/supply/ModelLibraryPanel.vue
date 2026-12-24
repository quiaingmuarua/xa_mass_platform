<script setup lang="ts">
import {
  computed,
  defineAsyncComponent,
  inject,
  onBeforeUnmount,
  ref,
  watch
} from "vue";
import { ElDrawer, ElMessage } from "element-plus";
import { Plus, Search } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";
import { definitionTabs, resourceLink } from "../pages";
import type { Inventory } from "../resources/inventory";
import { useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import type { Model } from "../shared/observations";
import ModelGroups from "./ModelGroups.vue";
import ModelPrices from "./ModelPrices.vue";
import type { Price } from "./pricing";
import "./definitions.css";
import { definitionWriter, directorySchema, type Directory } from "./definitions";
import { SupplyFailure } from "./managed";
import { validId, validModel } from "./summary";

const prices = ref<Record<string, Price>>({});
const priceFilter = ref("");
const pricing = ref<InstanceType<typeof ModelPrices>>();
const ModelBatch = defineAsyncComponent(() => import("./ModelBatch.vue"));

const props = defineProps<{
  tab: "model-providers" | "actual-models";
  directory: Directory;
  base: string;
  inventory: Inventory;
  personal: boolean;
  catalog: Model[];
  aliases: string[];
}>();
const emit = defineEmits<{
  changed: [Directory];
}>();

const { transport, supply } = useWorkspaceApi();
const isPreview = inject(previewModeKey, false);
const route = useRoute();
const router = useRouter();
const codingOnly = ref(false);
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
const revision = ref(0);
const newMaker = ref("");
const makerName = ref("");
const batch = ref<{ maker: string; model?: string; paste?: boolean }>();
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

function finishBatch(owner: string) {
  batch.value = undefined;
  search.value = "";
  if (filter.value !== owner) filter.value = "";
  if (target.value || props.tab !== "actual-models")
    void router.replace(resourceLink("actual-models"));
}

function open(key?: string) {
  const item = key ? props.directory.actualModels[key] : undefined;
  codingOnly.value = !!item?.codingOnly;
  aliasText.value = item?.aliases?.join(", ") ?? "";
  defaultModel.value = !!key && props.directory.defaultModel === key;
  confirmedSteps.value = [];
  checkRequired.value = false;
  id.value = key ?? "";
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
    error.value = "";
  }
);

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
  const write = definitionWriter(props.base, signal.signal, transport);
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
        ...(!makers.value && maker.value
          ? {
              modelProvider: maker.value,
              codingOnly: codingOnly.value,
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
    <div class="llm-panel def-head">
      <div>
        <h2 v-if="emptyLibrary">模型库为空</h2>
        <h2 v-else>
          {{ Object.keys(directory.modelProviders).length }} 个厂商
          <span> · </span>
          {{ Object.keys(directory.actualModels).length }} 个实际模型
        </h2>
        <span>{{
          emptyLibrary
            ? "选择厂商和型号，或粘贴已有清单。也可以直接接入 API 渠道，保存时补齐模型。"
            : isPreview
              ? "新模型默认启用。禁用后停止接受新请求，保留渠道和账号配置。"
              : "登记后可直接添加到 API 渠道，成员通过用户组获得授权。"
        }}</span>
      </div>
      <div class="detail-actions">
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
    <div v-if="!emptyLibrary" class="def-tools">
      <label
        ><Search /><input
          v-model.trim="search"
          placeholder="搜索厂商、模型名称或 ID"
          type="search"
          aria-label="搜索厂商或模型"
      /></label>
      <select v-model="filter" aria-label="厂商">
        <option value="">全部厂商</option>
        <option v-if="byMaker.has('')" value="@none">未归属厂商</option>
        <option v-for="(v, k) in directory.modelProviders" :key="k" :value="k">
          {{ v.displayName }}
        </option>
      </select>
      <select
        v-model="priceFilter"
        aria-label="价格状态"
        :disabled="pricing?.phase !== 'ready'"
      >
        <option value="">全部价格状态</option>
        <option value="missing">未配置标准价格</option>
        <option value="priced">已配置标准价格</option>
      </select>
      <ModelPrices
        ref="pricing"
        v-model:prices="prices"
        :base="base"
        :directory="directory"
      />
    </div>
    <p v-if="!emptyLibrary" class="llm-muted">
      标准价格 · USD / 1M Tokens 普通输入 / 输出 / 缓存读 / 缓存写
    </p>
    <ModelGroups
      v-if="!emptyLibrary"
      :directory="directory"
      :inventory="inventory"
      :prices="pricing?.phase === 'ready' ? prices : undefined"
      :price-filter="pricing?.phase === 'ready' ? priceFilter : ''"
      :by-maker="byMaker"
      :search="search"
      :filter="filter"
      :default-id="directory.defaultModel"
      @price="pricing?.open($event)"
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
      @priced="pricing?.refresh()"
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
          <label
            >客户端别名<input v-model="aliasText" placeholder="多个别名用逗号分隔"
          /></label>
          <label class="inline-field"
            ><input v-model="codingOnly" type="checkbox" />仅允许编码客户端</label
          >
          <label class="inline-field"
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
        <div>
          <small>{{ selected }}</small>
          <h2>{{ entries[selected].displayName || selected }}</h2>
        </div>
        <button class="llm-button" @click="open(selected)">修改{{ label }}</button>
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
              directory.actualModels[key].codingOnly ? "仅编码" : "通用"
            }}</router-link
          ></template
        >
        <template v-else>
          <router-link
            v-if="model.modelProvider"
            :to="resourceLink('model-providers', undefined, model.modelProvider)"
            >厂商 · {{ model.modelProvider }}</router-link
          >
          <small v-else>厂商未知</small>
          <p>
            {{ model.codingOnly ? "仅编码" : "通用" }} · 客户端别名
            {{ model.aliases?.join("、") || "无" }}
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
.new-maker {
  display: grid;
  gap: 12px;
  padding: 16px;
  background: var(--rv-bg);
  border-radius: 10px;
}
</style>
