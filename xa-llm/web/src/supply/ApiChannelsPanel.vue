<script setup lang="ts">
import { mappings, nativeName, modelIds } from "./summary";
import { computed, ref, watch } from "vue";
import { ElDrawer, ElMessage } from "element-plus";
import { ArrowRight, Plus, Search } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";
import { definitionTabs, desktopLink, resourceLink } from "../pages";
import { useJourney } from "../shared/journey";
import type { Model } from "../shared/observations";
import ChannelEditor from "./ChannelEditor.vue";
import DesktopPanel from "./DesktopPanel.vue";
import "./definitions.css";
import { downloadJSON, type Directory } from "./definitions";
import { templateFor } from "./templates";
import type { Management } from "./managed";
import { desktopNames as indexNames } from "./desktop";
import type { Start } from "./onboarding";
import { authenticationLabel } from "./summary";

const props = defineProps<{
  directory: Directory;
  base: string;
  personal: boolean;
  hostNotice?: string;
  online?: boolean;
  host?: Management;
  checking?: boolean;
  publishedModels?: string[];
  catalog: Model[];
}>();
const emit = defineEmits<{
  changed: [Directory];
  configure: [string];
  magpie: [];
  account: [start: Start];
}>();

const journey = useJourney();
const route = useRoute();
const router = useRouter();
const label = definitionTabs["api-providers"];
const createdChannel = ref("");
const search = ref("");
const filter = ref("");
const published = ref("");
const editing = ref(false);
const id = ref("");
const focusModel = ref("");

const emptyChannels = computed(() => !Object.keys(props.directory.apiProviders).length);
const desktop = computed(() => route.query.action === "desktop");
const desktopNames = computed(() => indexNames(props.directory));
const target = computed(() => String(route.query.definition ?? ""));
const selected = computed(() =>
  Object.hasOwn(props.directory.apiProviders, target.value) ? target.value : ""
);
const current = computed(() => props.directory.apiProviders[selected.value]);
const mappingRows = computed(() =>
  mappings(current.value).map(({ id: modelId, upstream, protocol }) => {
    const maker = props.directory.actualModels[modelId].modelProvider;
    const entry = maker ? props.directory.desktopMappings?.[maker] : undefined;
    return {
      id: modelId,
      protocol,
      upstream,
      maker: maker ? props.directory.modelProviders[maker].displayName : undefined,
      path: maker ? "/desktop/" + maker : undefined,
      names: desktopNames.value.get(modelId),
      enabled: entry?.enabled,
      full: !!entry && Object.keys(entry.models).length >= 100
    };
  })
);
const rows = computed(() =>
  Object.entries(props.directory.apiProviders).filter(
    ([key, c]) =>
      Object.values(c.protocols ?? { single: c }).some(
        (r) =>
          (!filter.value || r.addressMode === filter.value) &&
          (!published.value || r.authentication === published.value)
      ) &&
      (!search.value ||
        [
          key,
          c.displayName,
          ...mappings(c).map((r) => r.upstream),
          ...modelIds(c).flatMap((modelId) => [
            modelId,
            props.directory.actualModels[modelId].displayName ?? "",
            ...(desktopNames.value.get(modelId) ?? [])
          ])
        ].some((x) => x.toLowerCase().includes(search.value.toLowerCase())))
  )
);

const supply = computed(() => {
  const result = new Map<
    string,
    { count: number; capacity: number; versions: Set<number> }
  >();
  const host = props.host;
  if (!host?.available) return result;
  for (const route of Object.values(host.apiProviders)) {
    if (!route.definitionId || !route.definitionRevision) continue;
    const entry = result.get(route.definitionId) ?? {
      count: 0,
      capacity: 0,
      versions: new Set<number>()
    };
    entry.versions.add(route.definitionRevision);
    result.set(route.definitionId, entry);
  }
  for (const provider of Object.values(host.providers)) {
    const id = host.apiProviders[provider.apiProvider]?.definitionId;
    const row = id && result.get(id);
    if (row) {
      row.count++;
      row.capacity += provider.maxParallel;
    }
  }
  return result;
});
function outdated(id: string) {
  const info = supply.value.get(id);
  return (
    info &&
    [...info.versions].some(
      (v) => v !== props.directory.apiProviders[id].definitionRevision
    )
  );
}
function savedChannel(key: string) {
  if (!id.value) createdChannel.value = key;
  editing.value = false;
  void router.replace(resourceLink("api-providers", undefined, key));
}

function open(key?: string) {
  focusModel.value = "";
  id.value = key ?? "";
  editing.value = true;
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
  const toDetail = editing.value && !!selected.value;
  editing.value = false;
  if (!toDetail && (target.value || desktop.value))
    void router.replace(resourceLink("api-providers"));
}

watch(
  () => route.fullPath,
  () => {
    editing.value = false;
  }
);
</script>
<template>
  <section class="definitions">
    <div class="llm-panel def-head">
      <div>
        <h2>{{ Object.keys(directory.apiProviders).length }} 个 API 渠道</h2>
        <span
          >配置渠道的认证方式和模型范围。服务地址可以由执行 Host
          在首次接入时指定。</span
        >
      </div>
      <div class="detail-actions">
        <button type="button" class="llm-button" @click="emit('magpie')">
          接入 Magpie
        </button>
        <router-link class="llm-button" :to="desktopLink()">兼容入口设置</router-link>
        <button class="solid-action" @click="open()"><Plus />添加 API 渠道</button>
      </div>
    </div>
    <div v-if="!emptyChannels" class="def-tools">
      <label
        ><Search /><input
          v-model.trim="search"
          placeholder="搜索渠道、模型、客户端或上游名称"
          type="search"
          aria-label="搜索 API 渠道"
      /></label>
      <select v-model="filter" aria-label="地址来源">
        <option value="">全部来源</option>
        <option value="fixed">固定公网</option>
        <option value="host">Host 指定</option>
      </select>
      <select v-model="published" aria-label="认证">
        <option value="">全部认证</option>
        <option value="bearer">Bearer</option>
        <option>x-api-key</option>
        <option value="none">免认证</option>
      </select>
    </div>
    <div v-if="!emptyChannels" class="llm-panel def-list">
      <div class="def-row def-label">
        <span>API 渠道</span><span>服务目标</span><span>模型范围</span>
      </div>
      <router-link
        v-for="[key, v] in rows"
        :key="key"
        :to="resourceLink('api-providers', undefined, key)"
        class="def-row"
      >
        <div>
          <b>{{ v.displayName || key }}</b>
          <small>{{ key }} · v{{ v.definitionRevision }}</small>
          <small v-if="v.protocols">{{
            Object.keys(v.protocols).map(nativeName).join(" · ")
          }}</small>
          <small v-else>{{ nativeName(v.protocol ?? "anthropic_messages") }}</small>
        </div>
        <span v-if="v.protocols">
          <small v-for="[name, native] in Object.entries(v.protocols)" :key="name">
            {{ nativeName(name) }} ·
            {{
              native.addressMode === "host"
                ? "由 Host 指定"
                : native.endpoint?.split("/")[2]
            }}
            ·
            {{ authenticationLabel(native.authentication) }}
          </small>
        </span>
        <span v-else
          >{{ v.addressMode === "host" ? "由 Host 指定" : v.endpoint?.split("/")[2]
          }}<small>{{ authenticationLabel(v.authentication) }}</small></span
        >
        <span
          >{{ modelIds(v).length }} 个模型
          <small v-if="online"
            >本机 {{ supply.get(key)?.count ?? 0 }} 个账号 ·
            {{ supply.get(key)?.capacity ?? 0 }} 并发</small
          >
          <small v-if="outdated(key)">存在旧版引用</small>
        </span>
        <ArrowRight
      /></router-link>
      <p v-if="!rows.length" class="llm-empty">暂无匹配的{{ label }}</p>
    </div>

    <ChannelEditor
      v-if="editing"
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
      v-else-if="target"
      :model-value="true"
      class="xa-detail"
      size="min(820px,100%)"
      :title="label + '详情'"
      :before-close="close"
      :close-on-click-modal="true"
    >
      <div v-if="selected" class="llm editor definition-form">
        <div>
          <small>{{ selected }}</small>
          <h2>{{ current.displayName || selected }}</h2>
        </div>
        <p v-if="current.protocols">同一账号的文本协议共享并发，视频使用独立账号。</p>
        <p v-if="online && supply.has(selected)">
          {{ host?.hostKey }} · 已采用
          {{ [...supply.get(selected)!.versions].map((v) => "v" + v).join("、") }} ·
          {{ supply.get(selected)?.count }} 个账号 ·
          {{ supply.get(selected)?.capacity }} 份配置并发
        </p>
        <p v-if="outdated(selected)" class="llm-warning">
          存在旧版引用。已有账号保持原范围，前往内置供给核对差异或为新账号单独采用新版。
        </p>
        <div class="detail-actions">
          <button class="llm-button" @click="open(selected)">
            {{ current.protocols ? "更新模板" : "编辑渠道和模型映射" }}
          </button>
          <button
            class="llm-button"
            @click="
              downloadJSON(
                selected + '.channel.json',
                JSON.stringify(templateFor(selected, current), null, 2)
              )
            "
          >
            导出 JSON
          </button>
          <span v-if="checking" role="status">正在确认接入方式…</span>
          <button
            v-else-if="online"
            type="button"
            class="solid-action"
            @click="
              emit('account', {
                definition: selected,
                models: createdChannel === selected ? modelIds(current) : undefined
              })
            "
          >
            为此渠道添加账号
          </button>
          <button
            v-if="!checking && current.protocol !== 'seedance'"
            :class="online ? 'llm-button' : 'solid-action'"
            @click="emit('configure', selected)"
          >
            生成独立 Host 配置
          </button>
          <small v-if="!checking && !online && !hostNotice"
            >未启用内置在线管理。生成配置后在独立 Host
            上安装，凭据仅保存在目标主机。</small
          >
          <p v-if="hostNotice" role="status">{{ hostNotice }}</p>
        </div>
        <h3>渠道配置 · v{{ current.definitionRevision }}</h3>
        <template v-if="current.protocols">
          <span
            v-for="[protocol, native] in Object.entries(current.protocols)"
            :key="protocol"
          >
            {{ nativeName(protocol) }} · {{ native.endpoint || "由 Host 指定" }} ·
            {{ authenticationLabel(native.authentication) }}
          </span>
        </template>
        <span v-else
          ><span v-if="current.protocol === 'openai_responses'"
            >OpenAI Responses · </span
          >{{ current.endpoint || "由 Host 选择并确认本地目标" }} ·
          {{ authenticationLabel(current.authentication) }}</span
        >
        <div class="mapping-title">
          <h3>模型名称对照</h3>
          <router-link
            v-if="
              mappingRows.some((r) => r.protocol === 'anthropic_messages' && r.maker)
            "
            class="llm-button"
            replace
            :to="desktopLink(selected)"
            >入口地址与开关</router-link
          >
          <small
            v-else-if="
              current.protocol !== 'openai_responses' && current.protocol !== 'seedance'
            "
            >请先为实际模型登记厂商，再配置兼容入口。</small
          >
        </div>
        <div class="channel-names">
          <div class="name-row name-labels">
            <b>客户端请求名</b><b>实际模型</b><b>上游请求模型</b>
          </div>
          <div v-for="r in mappingRows" :key="r.protocol + r.id" class="name-row">
            <div data-label="客户端请求名">
              <span v-if="r.protocol !== 'anthropic_messages'">{{
                nativeName(r.protocol)
              }}</span>
              <template v-else-if="r.names">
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
                    !r.enabled ? " · 入口已停用" : !personal ? " · 个人模式未启用" : ""
                  }}</small
                >
              </template>
              <button
                v-else-if="r.maker && !r.full && !current.protocols"
                type="button"
                class="llm-text"
                :aria-label="'为 ' + r.id + ' 添加客户端请求名'"
                @click="editMapping(r.id)"
              >
                添加名称
              </button>
              <small v-else>{{
                current.protocols
                  ? "见兼容入口设置"
                  : r.maker
                    ? "入口名称已满"
                    : "未指定厂商"
              }}</small>
            </div>
            <div data-label="实际模型">
              <small v-if="current.protocols">{{ nativeName(r.protocol) }}</small>
              <router-link :to="resourceLink('actual-models', undefined, r.id)">{{
                r.id
              }}</router-link>
              <small v-if="r.maker">{{ r.maker }}</small>
            </div>
            <div data-label="上游请求模型">{{ r.upstream }}</div>
          </div>
        </div>
        <small v-if="current.protocol === 'openai_responses'"
          >Codex 使用个人 Key，Base URL 为平台地址加 /api/v1/llm/v1。</small
        >
        <small v-else
          >兼容入口按路径区分同名请求。每把个人 Key
          从用户组授权的渠道中选择去向，渠道决定上游请求名。原生 API
          别名独立配置。</small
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
                models: modelIds(current)
              }
            })
          "
        >
          用此渠道创建用户组
        </button>
      </div>
      <p v-else>当前目录没有这个定义，请返回列表刷新。</p>
    </ElDrawer>
  </section>
</template>
<style scoped>
.def-label {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.def-row svg {
  width: 16px;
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
