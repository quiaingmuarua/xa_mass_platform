<script setup lang="ts">
import { computed, ref, inject, onBeforeUnmount, watch } from "vue";
import { ElDrawer, ElMessage } from "element-plus";
import { Plus, Search, ArrowRight } from "@element-plus/icons-vue";
import { useRoute, useRouter } from "vue-router";
import { definitionTabs, resourceLink, type DefinitionTab } from "../pages";
import { demoKey } from "../preview/key";
import { supplyRequest, SupplyFailure, type Management } from "./managed";
import type { Inventory } from "../resources/inventory";
import {
  directorySchema,
  paths,
  sameMapping,
  type Directory,
  type Reference
} from "./definitions";
import { validId, validMapping, validModel, origin } from "./summary";
import { validEndpoint } from "./draft";
import MappingFields from "./MappingFields.vue";

const props = defineProps<{
  tab: DefinitionTab;
  directory: Directory;
  base: string;
  inventory: Inventory;
  managed?: Management;
  aliases: string[];
  legacy?: Record<string, string>;
}>();
const emit = defineEmits<{
  changed: [Directory];
  reference: [Reference];
  configure: [];
}>();
const demo = inject(demoKey, null);
const route = useRoute(),
  router = useRouter();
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
const revision = ref(0),
  newMaker = ref("");
const signal = new AbortController();
onBeforeUnmount(() => signal.abort());
const makers = computed(() => props.tab === "model-providers"),
  channels = computed(() => props.tab === "api-providers");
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
const supply = computed(() => props.inventory.models.get(selected.value));
const model = computed(() => props.directory.actualModels[selected.value]);
const unregistered = computed(() =>
  [...props.inventory.models.values()].filter(
    (m) => m.catalog && !Object.hasOwn(props.directory.actualModels, m.id)
  )
);
const refs = computed(() =>
  [...props.inventory.byHost.values()].flatMap((s) =>
    Object.entries(s.apiProviders).flatMap(([local, c]) =>
      c.definitionId ? [{ s, local, c }] : []
    )
  )
);
const mapped = computed(() => {
  const references = new Map<string, number>();
  for (const { c } of refs.value)
    if (c.definitionId)
      references.set(c.definitionId, (references.get(c.definitionId) ?? 0) + 1);
  const byMaker = new Map<string, string[]>(),
    byModel = new Map<string, string[]>();
  for (const [key, m] of Object.entries(props.directory.actualModels))
    if (m.modelProvider) {
      const list = byMaker.get(m.modelProvider) ?? [];
      list.push(key);
      byMaker.set(m.modelProvider, list);
    }
  for (const [key, c] of Object.entries(props.directory.apiProviders))
    for (const actual of Object.keys(c.modelMapping)) {
      const list = byModel.get(actual) ?? [];
      list.push(key);
      byModel.set(actual, list);
    }
  return { byMaker, byModel, references };
});
const rows = computed(() =>
  Object.entries(entries.value).filter(([key, value]) => {
    const c = props.directory.apiProviders[key],
      m = props.directory.actualModels[key],
      s = props.inventory.models.get(key);
    return (
      (!filter.value ||
        (channels.value
          ? c.addressMode === filter.value
          : m?.modelProvider === filter.value)) &&
      (!published.value ||
        (channels.value
          ? c.authentication === published.value
          : published.value === "empty"
            ? !s?.declared.size
            : !!s?.catalog === (published.value === "yes"))) &&
      [
        key,
        value.displayName,
        ...(channels.value ? Object.keys(c.modelMapping) : [])
      ].some((x) => x?.toLowerCase().includes(search.value.toLowerCase()))
    );
  })
);
const missing = computed(() => [
  ...new Set(
    pairs.value
      .map((p) => p[0])
      .filter((k) => validModel(k) && !Object.hasOwn(props.directory.actualModels, k))
  )
]);
const problem = computed(() => {
  if (!(kind.value === "actualModels" ? validModel(id.value) : validId(id.value)))
    return "请填写合法的稳定 ID";
  if (creating.value && Object.hasOwn(entries.value, id.value)) return "ID 已存在";
  if (
    creating.value &&
    kind.value === "actualModels" &&
    props.aliases.includes(id.value)
  )
    return "此名称已用于客户端别名";
  if (kind.value !== "actualModels" && !name.value) return "请填写显示名称";
  if (channels.value) {
    if (
      mode.value === "fixed" &&
      (!endpoint.value.startsWith("https://") ||
        !validEndpoint(endpoint.value) ||
        new URL(endpoint.value).port)
    )
      return "请填写完整公网 HTTPS Messages 地址，使用 443 端口";
    if (missing.value.length) return "请先登记映射中的实际模型";
    if (
      !validMapping(Object.fromEntries(pairs.value)) ||
      new Set(pairs.value.map((p) => p[0])).size !== pairs.value.length
    )
      return "请完整填写 1–100 条映射，不允许重复和链式映射";
  }
  return "";
});
function open(key?: string, register = false) {
  id.value = key ?? "";
  creating.value = !key || register;
  editing.value = true;
  error.value = "";
  revision.value = props.directory.revision;
  name.value = key && !register ? (entries.value[key]?.displayName ?? "") : "";
  const m = key && props.inventory.models.get(key)?.catalog?.modelProvider;
  maker.value =
    register && m
      ? m
      : key
        ? (props.directory.actualModels[key]?.modelProvider ?? "")
        : "";
  newMaker.value =
    maker.value && !Object.hasOwn(props.directory.modelProviders, maker.value)
      ? maker.value
      : "";
  if (newMaker.value) maker.value = "";
  const c = channels.value && key ? props.directory.apiProviders[key] : undefined;
  mode.value = c?.addressMode ?? "fixed";
  auth.value = c?.authentication ?? "bearer";
  endpoint.value = c?.endpoint ?? "";
  pairs.value = c ? Object.entries(c.modelMapping) : [["", ""]];
}
function close() {
  if (saving.value) return;
  editing.value = false;
  error.value = "";
  if (target.value) void router.replace(resourceLink(props.tab));
}
watch(
  () => route.fullPath,
  () => {
    editing.value = false;
    error.value = "";
  }
);
async function save(extra?: "actual-models" | "model-providers", extraId?: string) {
  if (saving.value || (!extra && problem.value)) return;
  const key = extraId ?? id.value,
    tab = extra ?? props.tab;
  if (
    extra &&
    !window.confirm("确认独立登记 " + key + "？关闭当前草稿后，该定义仍然保留。")
  )
    return;
  const data: Record<string, unknown> = extra
    ? extra === "actual-models"
      ? {}
      : { displayName: key }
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
            ? { modelProvider: maker.value }
            : {})
      };
  saving.value = true;
  error.value = "";
  try {
    const result = demo
      ? demo.define(
          extra === "actual-models"
            ? "actualModels"
            : extra === "model-providers"
              ? "modelProviders"
              : kind.value,
          key,
          data,
          revision.value
        )
      : directorySchema.parse(
          await supplyRequest(props.base, signal.signal, "/definitions/" + paths[tab], {
            operation: creating.value || extra ? "create" : "update",
            id: key,
            revision: revision.value,
            ...data
          })
        );
    if (signal.signal.aborted) return;
    revision.value = result.revision;
    emit("changed", result);
    if (extra) {
      if (extra === "model-providers") {
        maker.value = key;
        newMaker.value = "";
      }
    } else {
      editing.value = false;
      void router.replace(resourceLink(tab, undefined, key));
    }
    ElMessage.success("已保存" + definitionTabs[tab]);
  } catch (e) {
    error.value =
      e instanceof SupplyFailure ? e.message : "保存失败，请刷新并核对定义。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <section class="definitions">
    <div class="llm-panel def-head">
      <div>
        <small
          >{{ demo ? "模拟目录" : "全局定义" }} · 修订 {{ directory.revision }}</small
        >
        <h2>{{ Object.keys(entries).length }} 个 {{ label }}</h2>
        <span>{{
          channels
            ? "一次维护渠道规则，各 Host 选择采用版本。"
            : makers
              ? "登记模型来源，查看关联的实际模型和上架情况。"
              : "登记模型身份与厂商。上架、用途及用户授权由 Gateway 单独管理。"
        }}</span>
      </div>
      <button class="solid-action" @click="open()"><Plus />新增 {{ label }}</button>
    </div>
    <div class="def-tools">
      <label
        ><Search /><input v-model.trim="search" :placeholder="'搜索' + label + '、ID'"
      /></label>
      <select v-if="channels" v-model="filter" aria-label="地址来源">
        <option value="">全部来源</option>
        <option value="fixed">固定公网</option>
        <option value="host">Host 指定</option>
      </select>
      <select v-else-if="!makers" v-model="filter" aria-label="厂商">
        <option value="">全部厂商</option>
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
      <select v-else-if="!makers" v-model="published" aria-label="服务状态">
        <option value="">全部状态</option>
        <option value="yes">已上架</option>
        <option value="no">未上架</option>
        <option value="empty">未见声明供给</option>
      </select>
    </div>
    <div class="llm-panel def-list">
      <div class="def-row def-label">
        <span>{{ label }} / ID</span
        ><span>{{ makers ? "实际模型" : channels ? "访问方式" : "模型厂商" }}</span
        ><span>{{ channels ? "映射 · 已知引用" : "目录状态" }}</span
        ><span>{{ makers ? "关联渠道" : channels ? "版本" : "渠道 · 声明实例" }}</span>
      </div>
      <router-link
        v-for="[key, v] in rows"
        :key="key"
        :to="resourceLink(tab, undefined, key)"
        class="def-row"
      >
        <div>
          <b>{{ v.displayName || key }}</b
          ><small v-if="v.displayName && v.displayName !== key">{{ key }}</small>
        </div>
        <template v-if="makers"
          ><span>{{ mapped.byMaker.get(key)?.length ?? 0 }} 个模型</span
          ><span
            >{{
              mapped.byMaker.get(key)?.filter((m) => inventory.models.get(m)?.catalog)
                .length ?? 0
            }}
            已上架</span
          ><span
            >{{
              new Set(
                mapped.byMaker.get(key)?.flatMap((m) => mapped.byModel.get(m) ?? [])
              ).size
            }}
            个渠道</span
          ></template
        >
        <template v-else-if="channels"
          ><span
            >{{
              directory.apiProviders[key].addressMode === "host"
                ? "Host 指定"
                : "固定公网"
            }}<small>{{ directory.apiProviders[key].authentication }}</small></span
          >
          <span
            >{{ Object.keys(directory.apiProviders[key].modelMapping).length }} 个模型 ·
            {{ mapped.references.get(key) ?? 0 }} 份引用</span
          ><span class="llm-badge"
            >v{{ directory.apiProviders[key].definitionRevision }}</span
          ></template
        >
        <template v-else
          ><span>{{ directory.actualModels[key].modelProvider || "—" }}</span
          ><span>{{ inventory.models.get(key)?.catalog ? "已上架" : "未上架" }}</span
          ><span
            >{{ mapped.byModel.get(key)?.length ?? 0 }} 个渠道 ·
            {{ inventory.models.get(key)?.declared.size ?? 0 }} 份声明</span
          ></template
        ><ArrowRight
      /></router-link>
      <p v-if="!rows.length" class="llm-empty">暂无匹配的{{ label }}</p>
    </div>
    <section
      v-if="tab === 'actual-models' && unregistered.length"
      class="llm-panel def-extra"
    >
      <h3>目录中尚未登记的模型</h3>
      <button
        v-for="m in unregistered"
        :key="m.id"
        class="llm-text"
        @click="open(m.id, true)"
      >
        登记 {{ m.id }} · {{ m.catalog?.modelProvider || "厂商未知" }}
      </button>
    </section>
    <ElDrawer
      v-if="editing || target"
      :model-value="true"
      class="xa-detail"
      size="min(640px,100%)"
      :title="
        (editing ? (creating ? '新增' : '修改') : '') + label + (editing ? '' : '详情')
      "
      :before-close="close"
    >
      <div v-if="editing" class="llm editor definition-form">
        <label
          >稳定 ID<input v-model.trim="id" :disabled="!creating" autocomplete="off"
        /></label>
        <label
          >显示名称<input
            v-model.trim="name"
            maxlength="128"
            :placeholder="tab === 'actual-models' ? '可选' : ''"
        /></label>
        <template v-if="channels">
          <label
            >地址来源<select
              v-model="mode"
              :disabled="!creating"
              @change="
                auth = 'bearer';
                endpoint = '';
              "
            >
              <option value="fixed">固定公网 HTTPS</option>
              <option value="host">由 Host 提供</option>
            </select></label
          >
          <label v-if="mode === 'fixed'"
            >Messages Endpoint<input
              v-model.trim="endpoint"
              :disabled="!creating"
              autocomplete="off"
              placeholder="https://gateway.example.com/v1/messages"
          /></label>
          <small v-else
            >本地访问地址由部署者在 Host
            文件中确认，受管在线渠道仅支持固定公网地址。</small
          >
          <label
            >认证方式<select v-model="auth" :disabled="!creating">
              <option value="bearer">Bearer</option>
              <option value="x-api-key">x-api-key</option>
              <option v-if="mode === 'host'" value="none">免认证 · 仅本机回环</option>
            </select></label
          >
          <small>地址与认证创建后固定。更新映射不会自动改变已安装的资源。</small>
          <MappingFields
            v-model="pairs"
            :catalog="Object.keys(directory.actualModels)"
            definitions
          />
          <button
            v-for="key in missing"
            :key="key"
            class="llm-button"
            :disabled="saving || aliases.includes(key)"
            @click="save('actual-models', key)"
          >
            {{ aliases.includes(key) ? "该名称是入口别名" : "登记实际模型" }} ·
            {{ key }}
          </button>
        </template>
        <template v-else-if="!makers">
          <label
            >模型厂商<select
              v-model="maker"
              :disabled="
                !!directory.makersLocked && !!directory.actualModels[id]?.modelProvider
              "
            >
              <option value="">暂未指定</option>
              <option v-for="(m, k) in directory.modelProviders" :key="k" :value="k">
                {{ m.displayName }} · {{ k }}
              </option>
            </select></label
          >
          <p v-if="directory.makersLocked && directory.actualModels[id]?.modelProvider">
            消费路由已锁定此模型的厂商。更换厂商请登记新的模型 ID。
          </p>
          <label v-else
            >就地登记厂商<input
              v-model.trim="newMaker"
              placeholder="厂商 ID，名称可稍后修改"
          /></label>
          <button
            v-if="newMaker"
            class="llm-button"
            :disabled="
              !validId(newMaker) ||
              saving ||
              Object.hasOwn(directory.modelProviders, newMaker)
            "
            @click="save('model-providers', newMaker)"
          >
            登记厂商 {{ newMaker }}
          </button>
        </template>
        <p v-if="problem || error" class="llm-warning">{{ error || problem }}</p>
        <div class="detail-actions">
          <button class="llm-button" @click="close">取消</button
          ><button class="solid-action" :disabled="!!problem || saving" @click="save()">
            保存定义
          </button>
        </div>
      </div>
      <div v-else-if="selected" class="llm editor definition-form">
        <div>
          <small>{{ selected }}</small>
          <h2>{{ entries[selected].displayName || selected }}</h2>
        </div>
        <button class="llm-button" @click="open(selected)">修改{{ label }}</button>
        <template v-if="makers"
          ><h3>关联的实际模型</h3>
          <router-link
            v-for="key in mapped.byMaker.get(selected)"
            :key="key"
            :to="resourceLink('actual-models', undefined, key)"
            >{{ key }} ·
            {{ inventory.models.get(key)?.catalog ? "已上架" : "未上架" }} ·
            {{ mapped.byModel.get(key)?.join("、") || "暂无渠道" }}</router-link
          ></template
        >
        <template v-else-if="channels">
          <h3>Anthropic Messages · v{{ current.definitionRevision }}</h3>
          <span
            >{{ current.endpoint || "由 Host 选择并确认本地目标" }} ·
            {{ current.authentication }}</span
          >
          <div v-for="(up, key) in current.modelMapping" :key="key">
            <router-link :to="resourceLink('actual-models', undefined, key)">{{
              key
            }}</router-link>
            → {{ up }}
          </div>
          <h3>已知 Host 引用</h3>
          <small>仅覆盖已取得的声明。离线摘要无法证明真实目标或当前在线状态。</small>
          <router-link
            v-for="r in refs.filter((r) => r.c.definitionId === selected)"
            :key="JSON.stringify([r.s.hostKey, r.local])"
            :to="resourceLink('channels', r.s.hostKey, r.local)"
          >
            {{ r.s.hostKey }} / {{ r.local }} · {{ origin(r.s) }} · v{{
              r.c.definitionRevision
            }}
            ·
            {{
              r.c.definitionRevision !== current.definitionRevision
                ? "版本差异"
                : sameMapping(r.c.modelMapping, current.modelMapping) &&
                    r.c.authentication === current.authentication
                  ? "映射一致"
                  : "配置差异"
            }}
          </router-link>
          <button
            v-if="managed?.available && current.addressMode === 'fixed'"
            class="solid-action"
            @click="emit('reference', { host: managed.hostKey, definition: selected })"
          >
            引用到 {{ managed.hostKey }}
          </button>
          <button class="llm-button" @click="emit('configure')">生成 Host 文件</button>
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
          <div>
            {{
              supply?.catalog
                ? "已上架 · " + (supply.catalog.codingOnly ? "仅编码" : "普通 Messages")
                : "未上架"
            }}
            · 别名 {{ supply?.catalog?.aliases?.join("、") || "—" }}
          </div>
          <h3>渠道支持</h3>
          <router-link
            v-for="key in mapped.byModel.get(selected)"
            :key="key"
            :to="resourceLink('api-providers', undefined, key)"
            >{{ key }} →
            {{ directory.apiProviders[key].modelMapping[selected] }}</router-link
          >
          <h3>已知供给</h3>
          <router-link
            v-for="p in supply?.instances"
            :key="p.key"
            :to="resourceLink('instances', p.host, p.id)"
            >{{ p.host }} / {{ p.id }}</router-link
          >
          <router-link :to="resourceLink('models', undefined, selected)"
            >查看模型供给和调度观察 →</router-link
          >
        </template>
      </div>
      <p v-else>当前目录没有这个定义，请返回列表刷新。</p></ElDrawer
    >
  </section>
</template>
<style scoped>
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
  grid-template-columns: 1.3fr 1fr 1fr 1fr 16px;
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
  display: grid;
  gap: 12px;
  padding: 18px;
  justify-items: start;
}
.definition-form a {
  color: var(--rv-primary);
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
