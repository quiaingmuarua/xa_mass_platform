<script setup lang="ts">
import { computed, inject, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ArrowDown, Refresh, Search, Plus, Key, Check } from "@element-plus/icons-vue";
import { chatSessionKey } from "../chat/session";
import type { ChatCatalog } from "../chat/source";
import {
  clients,
  assigned,
  guideModels,
  forKey,
  channelFor,
  type Client,
  type GuideModel,
  type GuideIntent
} from "../consumption/access";
import { useKeys } from "../consumption/keys";
import { useJourney } from "../shared/journey";
import { previewModeKey } from "../shared/context";
import CopyValue from "../shared/CopyValue.vue";
import GuideConfig from "./GuideConfig.vue";

const props = defineProps<{
  base: string;
  catalog: ChatCatalog;
  initialSelection?: string[];
}>();
const journey = useJourney();
const route = useRoute(),
  router = useRouter();
const isPreview = inject(previewModeKey, false);
const personal = computed(() => isPreview || !!props.catalog.consumptionEnabled);
const { keys, choices, error, busy, load, run, groupGap } = useKeys(props.base);
const session = inject(chatSessionKey)!;
const loaded = ref(!personal.value);
function refresh(includeCatalog = false) {
  void run(async () => {
    await Promise.all([load(), includeCatalog ? session.load(true, true) : undefined]);
    loaded.value = true;
  });
}
onMounted(() => {
  if (personal.value) refresh();
});

const target = computed(() => String(route.query.model ?? ""));
const targetMaker = computed(() => props.catalog.modelProviders?.[target.value] ?? "");
const missing = computed(
  () => !!target.value && !props.catalog.models.includes(target.value)
);
const codingOnly = computed(
  () =>
    !!target.value &&
    !missing.value &&
    !props.catalog.playgroundModels.includes(target.value)
);
const client = computed<Client>(() =>
  codingOnly.value
    ? "claude"
    : typeof route.query.client === "string" &&
        Object.hasOwn(clients, route.query.client)
      ? (route.query.client as Client)
      : "claude"
);
const desktop = computed(() => client.value === "desktop");
const focused = computed(
  () => !!target.value && !desktop.value && client.value !== "pi"
);
const mapped = computed(
  () => desktop.value && personal.value && route.query.native !== "1"
);
const pinned = computed(() => String(route.query.keyId ?? ""));
const scope = computed(() => String(route.query.maker ?? targetMaker.value));
const makerName = (id: string) =>
  props.catalog.providerDisplayNames?.[id] || id || "厂商未登记";
const channelName = (id: string) => choices.value[id]?.displayName || id;
const candidates = computed(() => guideModels(props.catalog, client.value));
const forClient = (m: GuideModel) => !mapped.value || !!m.desktop.length;
const suitable = (m: GuideModel) =>
  forClient(m) &&
  (!scope.value || m.maker === scope.value) &&
  (!target.value || m.id === target.value);
const grants = computed(() => {
  const result = new Map<string, Set<string>>();
  for (const c of Object.values(choices.value))
    for (const [id, maker] of Object.entries(c.models)) {
      if (!result.has(maker)) result.set(maker, new Set());
      result.get(maker)!.add(id);
    }
  return result;
});
const authorized = computed(() =>
  candidates.value.filter(
    (m) => !personal.value || grants.value.get(m.maker)?.has(m.id)
  )
);
const options = computed(() =>
  keys.value.map((key) => {
    const models = forKey(candidates.value, choices.value, key);
    return {
      key,
      models,
      count: models.filter(forClient).length,
      valid: models.some(suitable)
    };
  })
);
const available = computed(() => options.value.filter((o) => o.valid));
const selected = computed(() =>
  pinned.value
    ? options.value.find((o) => o.key.keyId === pinned.value)
    : available.value.length === 1
      ? available.value[0]
      : undefined
);
const key = computed(() => selected.value?.key);
const visible = computed(() =>
  personal.value ? (selected.value?.models ?? []) : candidates.value
);
const makers = computed(() => {
  const ids = new Set(
    (key.value ? visible.value : authorized.value).map((m) => m.maker).filter(Boolean)
  );
  if (scope.value) ids.add(scope.value);
  return [...ids];
});
const mappedMakers = computed(() => [
  ...new Set(visible.value.filter(forClient).map((m) => m.maker))
]);
const maker = computed(
  () =>
    scope.value ||
    (mapped.value && mappedMakers.value.length === 1 ? mappedMakers.value[0] : "")
);
const subset = ref<string[] | undefined>(props.initialSelection?.slice());
const targetOnly = computed(
  () => !!target.value && subset.value?.length === 1 && subset.value[0] === target.value
);
const selectionChanged = ref(false);
const full = computed(() => {
  if (target.value && !targetMaker.value && route.query.maker === undefined)
    return visible.value.filter((m) => m.id === target.value);
  return visible.value.filter((m) => !maker.value || m.maker === maker.value);
});
const included = computed(() => full.value.filter(forClient));
const problem = computed(() => {
  if (personal.value) {
    if (error.value) return "读取个人 Key 或分组失败，请刷新后核对。";
    if (!loaded.value || busy.value) return "正在读取个人 Key 和分组…";
    if (groupGap.value)
      return groupGap.value + (journey.joinFor ? "" : "请联系管理员核对分组。");
  }
  if (missing.value)
    return "原目标 " + target.value + " 已不在本人目录中，请返回模型页核对资格。";
  if (!props.catalog.models.length)
    return "暂无获准访问的模型。请联系管理员核对用户组和渠道授权。";
  if (!candidates.value.length) return "当前目录只有仅编码模型，请使用 Claude Code。";
  if (personal.value) {
    if (pinned.value && !key.value) return "指定的 Key 已撤销或失效，请重新选择。";
    if (mapped.value && !authorized.value.some(suitable))
      return "当前范围没有可用的兼容名称。请核对映射和授权，或改用原生 API。";
    if (!authorized.value.some(suitable))
      return "没有覆盖当前范围的已授权渠道，请联系管理员核对厂商、模型和渠道授权。";
    if (key.value && !selected.value?.valid)
      return "所选 Key 无法用于当前范围，请核对分配、用途和渠道覆盖。";
    if (!key.value)
      return available.value.length
        ? "有 " + available.value.length + " 把 Key 符合条件，请选择本次接入身份。"
        : "请先创建一把符合当前范围的个人 Key。";
  }
  if (mapped.value && !maker.value)
    return "请为 Desktop 选择一个厂商。不同厂商可能使用相同的兼容名称。";
  if (!included.value.length) return "当前筛选范围没有适用模型。";
  return "";
});
const canCreate = computed(
  () =>
    personal.value &&
    loaded.value &&
    !error.value &&
    !missing.value &&
    authorized.value.some(suitable)
);
const search = ref("");
const query = computed(() => search.value.trim().toLowerCase());
const groups = computed(() => {
  const grouped = new Map<string, GuideModel[]>();
  for (const m of included.value) {
    if (
      query.value &&
      ![
        m.id,
        m.name,
        m.maker,
        makerName(m.maker),
        ...(mapped.value ? m.desktop : m.aliases)
      ].some((s) => s.toLowerCase().includes(query.value))
    )
      continue;
    if (!grouped.has(m.maker)) grouped.set(m.maker, []);
    grouped.get(m.maker)!.push(m);
  }
  return [...grouped];
});
const channels = computed(
  () =>
    new Set(
      included.value
        .map((m) => key.value && assigned(key.value)[m.maker])
        .filter(Boolean)
    )
);
const pi = computed(() => client.value === "pi");
const output = computed(() => {
  if (problem.value) return [];
  if (!pi.value || !subset.value) return included.value;
  const ids = new Set(subset.value);
  return included.value.filter((m) => ids.has(m.id));
});
const removed = computed(() =>
  mapped.value ? full.value.filter((m) => !m.desktop.length) : []
);
const folded = ref(new Set<string>());
function toggle(id: string) {
  if (folded.value.has(id)) folded.value.delete(id);
  else folded.value.add(id);
}
watch(
  [included, loaded, busy, error],
  () => {
    if (!loaded.value || busy.value || error.value || !pi.value || !subset.value)
      return;
    const allowed = new Set(included.value.map((m) => m.id));
    const next = subset.value.filter((id) => allowed.has(id));
    if (next.length !== subset.value.length) {
      subset.value = next;
      selectionChanged.value = true;
    }
  },
  { immediate: true }
);
watch([client, scope, target, pinned], () => {
  search.value = "";
  folded.value.clear();
});
function mode(value: "all" | "one" | "custom") {
  if (value === "custom" && subset.value && !targetOnly.value) return;
  selectionChanged.value = false;
  subset.value =
    value === "all"
      ? undefined
      : value === "one"
        ? [target.value]
        : included.value.map((m) => m.id);
}
const step = computed(() =>
  client.value === "pi"
    ? "静态模型清单"
    : mapped.value
      ? "厂商兼容映射"
      : desktop.value
        ? "原生 API 入口"
        : target.value
          ? "指定模型"
          : "模型发现"
);
function navigate(change: Record<string, string | undefined>) {
  const q: Record<string, string | undefined> = {
    model: target.value || undefined,
    maker: typeof route.query.maker === "string" ? route.query.maker : undefined,
    keyId: pinned.value || undefined,
    native: route.query.native === "1" ? "1" : undefined,
    client: client.value,
    ...change
  };
  if (
    "maker" in change &&
    change.maker &&
    target.value &&
    targetMaker.value !== change.maker
  )
    delete q.model;
  if (change.client && change.client !== "desktop") delete q.native;
  void router.push({ path: "/llm/guide", query: q });
}
function createKey(join = false) {
  const goal: GuideIntent = {
    destination: "guide",
    client: client.value,
    keyId: key.value?.keyId ?? (pinned.value || undefined),
    maker: maker.value || (target.value ? "" : undefined),
    model: target.value || undefined,
    selectedModels: pi.value ? subset.value?.slice() : undefined,
    native: desktop.value && !mapped.value
  };
  if (join) journey.joinFor?.(goal);
  else journey.createFor(goal);
}
function tryModel(id: string) {
  const m = output.value.find((item) => item.id === id);
  if (!m || m.coding || busy.value) return;
  const channel =
    key.value && channelFor(assigned(key.value), choices.value, id, m.maker);
  if (personal.value && !channel) return;
  journey.play({ model: id, keyId: key.value?.keyId, channel });
}
</script>
<template>
  <section class="guide">
    <router-link
      v-if="catalog.videoModels?.length"
      class="llm-text"
      :to="{ path: '/llm/guide', query: { model: catalog.videoModels[0] } }"
      >Seedance 视频 API →</router-link
    >
    <header class="heading">
      <div>
        <h2>
          {{
            target
              ? "接入 " + (catalog.modelDisplayNames?.[target] || target)
              : "接入指南"
          }}
        </h2>
        <p v-if="codingOnly">仅限编码客户端。使用个人 API Key 在新会话中启动。</p>
        <p v-else>
          {{
            target
              ? "选择客户端并复制当前模型的配置。"
              : "选择客户端和个人 Key，查看可用模型及启动方式。"
          }}
        </p>
      </div>
      <button
        v-if="personal"
        class="llm-button"
        :disabled="busy"
        @click="refresh(true)"
      >
        <Refresh />{{ busy ? "读取中…" : "刷新资格" }}
      </button>
    </header>
    <div class="gateway-tabs" role="group" aria-label="接入客户端">
      <template v-for="(title, id) in clients" :key="id"
        ><button
          v-if="!codingOnly || id === 'claude'"
          :aria-pressed="client === id"
          :aria-label="title"
          @click="navigate({ client: id })"
        >
          <span v-if="id === 'sdk'" class="sdk-name">Anthropic </span
          >{{ id === "sdk" ? "SDK" : title }}
        </button></template
      >
    </div>
    <div class="layout">
      <div class="llm-panel scope">
        <div class="section-heading">
          <h3>接入身份</h3>
          <router-link v-if="personal" to="/llm/keys">管理 Key</router-link>
        </div>
        <p v-if="target" class="focus">
          当前目标 <b>{{ target }}</b
          ><button
            class="llm-text"
            @click="navigate({ model: undefined, maker: undefined })"
          >
            解除限定
          </button>
        </p>
        <label v-if="personal"
          >个人 API Key
          <select
            aria-label="接入 Key"
            :value="key?.keyId ?? pinned"
            :disabled="busy || !options.length"
            @change="
              navigate({
                keyId: ($event.target as HTMLSelectElement).value || undefined
              })
            "
          >
            <option value="" disabled>
              {{
                !loaded ? "正在读取…" : options.length ? "选择个人 Key" : "暂无个人 Key"
              }}
            </option>
            <option v-if="pinned && !key" :value="pinned" disabled>
              原 Key 已失效
            </option>
            <option
              v-for="item in options"
              :key="item.key.keyId"
              :value="item.key.keyId"
              :disabled="!item.valid"
            >
              {{ item.key.name }} · {{ item.key.keyId.slice(0, 8) }}
              <template v-if="!item.valid"> · 当前不适用</template>
              <template v-else-if="!focused">
                · {{ Object.keys(item.key.assignments).length }} 个厂商 ·
                {{ item.count }} 个模型
              </template>
            </option>
          </select></label
        >
        <p v-else>此部署未启用个人 Key。平台登录密钥不能用于调用模型。</p>
        <label v-if="!focused"
          >模型厂商
          <select
            aria-label="接入厂商"
            :value="maker"
            :disabled="busy || !makers.length"
            @change="navigate({ maker: ($event.target as HTMLSelectElement).value })"
          >
            <option value="" :disabled="mapped">
              {{ mapped ? "请选择映射厂商" : "全部授权厂商" }}
            </option>
            <option v-for="id in makers" :key="id" :value="id">
              {{ makerName(id)
              }}{{
                mapped && !authorized.some((m) => m.maker === id && m.desktop.length)
                  ? " · 暂无映射"
                  : ""
              }}
            </option>
          </select></label
        >
        <label v-if="desktop && personal" class="check"
          ><input
            type="checkbox"
            :checked="!mapped"
            @change="navigate({ native: mapped ? '1' : undefined })"
          />使用原生 API 配置</label
        >
        <p v-if="(scope || target) && !mapped && !focused" class="hint">
          厂商筛选只影响预览、清单和示例。原生 API 的模型发现仍按{{
            personal ? "整把 Key" : "账号"
          }}的权限返回模型。
        </p>
        <p v-if="focused && !problem" class="ready">
          <Check />已获授权
          <span v-if="key && targetMaker">
            · {{ channelName(assigned(key)[targetMaker]) }}</span
          >
        </p>
        <p v-if="problem" role="status" class="notice">
          {{ problem }} <router-link v-if="missing" to="/llm/">返回模型页</router-link>
        </p>
        <button
          v-if="personal && loaded && !busy && !error && groupGap && journey.joinFor"
          class="solid-action"
          @click="createKey(true)"
        >
          选择分组并继续配置
        </button>
        <button
          v-if="canCreate"
          :class="problem && !available.length ? 'solid-action' : 'llm-text new-key'"
          :disabled="busy || keys.length >= 32"
          @click="createKey()"
        >
          <Plus />{{
            keys.length >= 32
              ? "已达到 Key 数量上限"
              : target
                ? "为 " + target + " 创建 Key"
                : maker
                  ? "为 " + makerName(maker) + " 创建 Key"
                  : "创建个人 API Key"
          }}
        </button>
        <template v-if="!problem && !focused">
          <div class="range">
            <div class="section-heading">
              <h3>接入范围</h3>
              <span class="ready"><Check />具备调用资格</span>
            </div>
            <p class="summary">
              {{ new Set(included.map((m) => m.maker).filter(Boolean)).size }} 个厂商 ·
              {{ included.length }} 个模型<template v-if="personal">
                · {{ channels.size }} 个渠道</template
              >
            </p>
            <div v-if="pi" class="modes">
              <button :aria-pressed="!subset" @click="mode('all')">全部模型</button>
              <button v-if="target" :aria-pressed="targetOnly" @click="mode('one')">
                仅当前目标
              </button>
              <button :aria-pressed="!!subset && !targetOnly" @click="mode('custom')">
                自定义范围
              </button>
            </div>
            <p v-if="pi && selectionChanged" role="status">
              已移除超出当前范围的选择，请核对清单。
            </p>
            <label v-if="included.length > 4" class="finder"
              ><Search /><input
                v-model="search"
                aria-label="搜索接入模型"
                type="search"
                placeholder="搜索模型、厂商或别名"
            /></label>
            <p v-if="!groups.length">没有匹配项。搜索不改变配置范围。</p>
            <section v-for="[id, items] in groups" :key="id" class="model-group">
              <button
                type="button"
                class="group-title"
                :aria-expanded="!folded.has(id)"
                @click="toggle(id)"
              >
                <ArrowDown /><b>{{ makerName(id) }}</b
                ><span>{{ items.length }}</span
                ><small v-if="key">{{ channelName(assigned(key)[id]) }}</small>
              </button>
              <template v-if="!folded.has(id)">
                <div
                  v-for="m in items"
                  :key="m.id"
                  class="model-row"
                  :class="{ highlight: m.id === target }"
                >
                  <input
                    v-if="pi && subset"
                    v-model="subset"
                    type="checkbox"
                    :aria-label="'清单包含 ' + m.id"
                    :value="m.id"
                    @change="selectionChanged = false"
                  />
                  <div>
                    <b>{{ m.name }}</b>
                    <small v-if="m.id === target" class="tag">当前目标</small>
                    <code v-if="m.name !== m.id">{{ m.id }}</code>
                    <small v-if="m.coding">仅编码 · 需有效会话</small>
                    <template v-if="mapped"
                      ><small v-for="alias in m.desktop" :key="alias"
                        >{{ alias }} → {{ m.id }}</small
                      ></template
                    >
                    <template v-else>
                      <small v-if="m.aliases.length"
                        >入口别名 {{ m.aliases.join("、") }}</small
                      >
                      <small v-if="client === 'claude'">{{
                        [m.id, ...m.aliases].some((name) =>
                          /claude|anthropic/i.test(name)
                        )
                          ? "名称符合发现筛选条件"
                          : "可能被过滤，可用 ID 启动"
                      }}</small>
                    </template>
                  </div>
                  <CopyValue :value="m.id" label="模型 ID" /></div
              ></template>
            </section>
            <small v-if="removed.length"
              >{{
                removed.map((m) => m.id).join("、")
              }}
              缺少启用的兼容映射，未包含在此入口中。</small
            >
            <small class="hint"
              >范围按目录授权和用途计算，实际可执行情况以调用结果为准。</small
            >
          </div></template
        >
      </div>
      <div class="llm-panel config">
        <div class="section-heading">
          <h3>接入配置</h3>
          <span class="tag">{{ step }}</span>
        </div>
        <div v-if="!output.length" class="empty">
          <Key /><b>{{ problem ? "准备接入配置" : "尚未选择模型" }}</b>
          <p>
            {{
              problem
                ? "确认接入身份和模型范围后，这里将生成 " +
                  clients[client] +
                  " 的配置。"
                : "请在自定义范围中勾选模型，或主动切换到全部模型。"
            }}
          </p>
        </div>
        <GuideConfig
          v-else
          :key="client"
          :client="client"
          :models="output"
          :env="personal ? 'XA_LLM_API_KEY' : 'XA_MASS_API_KEY'"
          :base="mapped ? base + '/desktop/' + maker : base"
          :mapped="mapped"
          :target="target"
          :busy="busy"
          :preview="isPreview"
          @play="tryModel"
        />
      </div>
    </div>
  </section>
</template>
<style scoped>
.guide {
  max-width: 1200px;
  display: grid;
  gap: 18px;
  color: var(--rv-text);
  font-size: 14px;
  line-height: 1.55;
  overflow-wrap: anywhere;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
}
h2,
h3,
p {
  margin: 0;
}
h2 {
  font-size: 23px;
}
h3 {
  font-size: 16px;
}
.heading,
.section-heading,
.ready,
.focus,
.check,
.group-title,
.model-row,
.modes,
.new-key {
  display: flex;
  align-items: center;
  gap: 8px;
}
.heading,
.section-heading {
  justify-content: space-between;
  flex-wrap: wrap;
}
.heading p,
p,
.model-group small,
.hint,
.summary,
.empty {
  color: var(--rv-text-secondary);
}
svg {
  width: 16px;
  flex: none;
}
p,
.new-key,
.section-heading a {
  font-size: 13px;
}
.guide a {
  color: var(--rv-primary);
  text-decoration: none;
}
.guide a:hover {
  text-decoration: underline;
}
.gateway-tabs {
  justify-self: start;
  flex-wrap: wrap;
  max-width: 100%;
}
.layout {
  display: grid;
  grid-template-columns: minmax(335px, 0.8fr) minmax(0, 1.2fr);
  align-items: start;
  gap: 18px;
}
.scope,
.config,
.range {
  display: grid;
  align-content: start;
  grid-template-columns: minmax(0, 1fr);
  min-width: 0;
  gap: 15px;
}
.scope,
.config {
  padding: 22px;
}
.scope label:not(.check) {
  display: grid;
  gap: 6px;
  font-weight: 500;
  font-size: 13px;
}
select,
.finder input {
  display: block;
  box-sizing: border-box;
  min-width: 0;
  width: 100%;
  padding: 0 10px;
  height: 38px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  color: var(--rv-text);
  font: inherit;
}
.finder {
  position: relative;
}
.finder svg {
  position: absolute;
  left: 10px;
  top: 11px;
  color: var(--rv-text-secondary);
}
.finder input {
  padding-left: 33px;
}
.notice,
.focus,
.tag {
  background: var(--rv-primary-soft);
  padding: 10px 12px;
  border-radius: 8px;
  color: var(--rv-text);
}
.focus {
  flex-wrap: wrap;
}
.focus button {
  margin-left: auto;
}
.notice {
  line-height: 1.65;
}
.new-key {
  justify-self: start;
}
.tag {
  font-size: 12px;
  padding: 3px 8px;
  color: var(--rv-primary);
}
.ready {
  font-size: 12px;
  color: var(--el-color-success);
  gap: 3px;
}
.range {
  border-top: 1px solid var(--rv-border);
  padding-top: 18px;
  gap: 9px;
}
.group-title,
.modes button {
  font: inherit;
  cursor: pointer;
  color: inherit;
  background: none;
  border: 0;
  text-align: left;
}
.modes {
  font-size: 12px;
  gap: 2px;
  padding: 3px;
  border-radius: 8px;
  flex-wrap: wrap;
  background: var(--rv-bg);
}
.modes button {
  flex: auto;
  padding: 6px;
  text-align: center;
  border-radius: 6px;
}
.modes button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-surface);
}
.group-title {
  width: 100%;
  padding: 10px 0;
  flex-wrap: wrap;
}
.group-title svg {
  width: 13px;
}
.group-title[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
.group-title span {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.group-title small {
  margin-left: auto;
}
.model-group + .model-group {
  border-top: 1px solid var(--rv-border);
}
.model-row {
  padding: 7px 4px 7px 21px;
  align-items: flex-start;
  border-radius: 7px;
}
input[type="checkbox"] {
  accent-color: var(--rv-primary);
}
.model-row > div {
  flex: 1;
  min-width: 0;
}
.model-row b {
  font-size: 13px;
  font-weight: 500;
}
.model-row small:not(.tag),
.model-row code {
  display: block;
  font-size: 12px;
}
.model-row.highlight {
  background: var(--rv-primary-soft);
}
.empty {
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 9px;
  padding: 65px 15px;
}
.empty svg {
  width: 32px;
  margin-bottom: 6px;
}
.empty b {
  font-size: 16px;
  color: var(--rv-text);
}
@media (max-width: 1010px) {
  .layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .scope,
  .config {
    padding: 16px;
  }
  .heading p {
    max-width: 56vw;
  }
}
@media (max-width: 560px) {
  .guide {
    gap: 14px;
  }
  .heading p {
    display: none;
  }
  .gateway-tabs {
    gap: 2px;
    width: 100%;
    justify-content: space-between;
  }
  .gateway-tabs button {
    font-size: 12px;
    padding-inline: 3px;
  }
  .sdk-name {
    display: none;
  }
  .model-row {
    padding-left: 8px;
  }
}
</style>
