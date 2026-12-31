<script setup lang="ts">
import { decide } from "../consumption/access";
import { useJourney } from "../shared/journey";
import { computed, ref, toRefs, watch } from "vue";
import { eligible, useKeys } from "../consumption/keys";
import {
  ArrowRight,
  Search,
  Grid,
  List,
  VideoPlay,
  Reading,
  Connection
} from "@element-plus/icons-vue";
import { ElDrawer } from "element-plus";
import { useRoute } from "vue-router";
import { resourceLink } from "../pages";
import type { ChatCatalog } from "../chat/source";
import {
  modelSources,
  type Configuration,
  type Observation
} from "../shared/observations";
import CopyValue from "../shared/CopyValue.vue";
import PriceTable from "../shared/PriceTable.vue";
import { multiplierLabel, priceSummary } from "../shared/pricing";

const props = defineProps<{
  base: string;
  catalog: ChatCatalog;
  config?: Configuration;
  observe: boolean;
  sample?: Observation["sample"];
}>();
const emit = defineEmits<{ use: [model: string, keyId?: string, channel?: string] }>();
const selection = ref("");
const actionError = ref("");
watch([selection, () => props.catalog], () => {
  actionError.value = "";
});
const { keys, choices, prices, groupGap, load, run, error, busy } = useKeys(props.base);
const refresh = () => run(load);
watch(
  () => props.catalog,
  (catalog) => {
    if (catalog.consumptionEnabled) void refresh();
  },
  { immediate: true }
);
const key = computed(() => keys.value.find((k) => k.keyId === selection.value));
const authorized = computed(
  () => new Set(Object.values(choices.value).flatMap((c) => Object.keys(c.models)))
);
function target(id: string) {
  return key.value && eligible(key.value, choices.value, id);
}
const sources = computed(() => modelSources(props.sample));
const journey = useJourney();
const { query, filter, list, maker } = toRefs(journey.filters.models);
function tryModel(model: string) {
  actionError.value = "";
  const decision = decide(
    props.catalog,
    model,
    keys.value,
    choices.value,
    selection.value || undefined
  );
  if (decision.state === "create-key") {
    journey.createFor({ model, destination: "playground" });
  } else if (decision.state === "ready") {
    emit("use", model, decision.keyId, decision.channel);
  } else if (decision.state === "choose-key") {
    emit("use", model);
  } else if (decision.state === "unavailable") {
    actionError.value = decision.reason;
  }
}
const channelsByModel = computed(() => {
  const index = new Map<string, string[]>();
  for (const [id, c] of Object.entries(choices.value)) {
    for (const model of Object.keys(c.models)) {
      const ids = index.get(model) ?? [];
      ids.push(id);
      index.set(model, ids);
    }
  }
  return index;
});
const route = useRoute();
const models = computed(() => {
  const grants = props.catalog.consumptionEnabled
    ? new Set(
        props.catalog.models.filter(
          (id) => authorized.value.has(id) && (!selection.value || target(id))
        )
      )
    : new Set(props.catalog.models);
  const playground = new Set(props.catalog.playgroundModels);
  const settings = new Map(props.config?.models.map((m) => [m.modelId, m]));
  const scope = props.catalog.consumptionEnabled
    ? grants
    : new Set([...settings.keys(), ...grants]);
  return Array.from(scope, (id) => {
    const item = settings.get(id);
    const aliases = item?.aliases ?? props.catalog.aliases?.[id] ?? [];
    return {
      id,
      aliases,
      maker:
        item?.modelProvider ??
        (Object.hasOwn(props.catalog.modelProviders ?? {}, id)
          ? props.catalog.modelProviders?.[id]
          : undefined),
      allowed: grants.has(id),
      video: props.catalog.videoModels?.includes(id),
      playground: playground.has(id),
      channel: target(id),
      offer:
        target(id) ??
        (channelsByModel.value.get(id)?.length === 1
          ? channelsByModel.value.get(id)?.[0]
          : undefined),
      codingOnly:
        !props.catalog.videoModels?.includes(id) &&
        (item?.codingOnly ?? !playground.has(id))
    };
  });
});
const groups = computed<Record<string, typeof models.value>>(() => ({
  全部模型: models.value,
  ...(models.value.some((m) => m.video)
    ? {
        对话: models.value.filter((m) => !m.video),
        视频: models.value.filter((m) => m.video)
      }
    : {}),
  ...(props.observe && !props.catalog.consumptionEnabled
    ? { 本人已授权: models.value.filter((m) => m.allowed) }
    : {}),
  支持试用: models.value.filter((m) => m.playground),
  仅编码: models.value.filter((m) => m.codingOnly)
}));
const visible = computed(() => {
  const search = query.value.trim().toLowerCase();
  return (
    groups.value[filter.value as keyof typeof groups.value] ?? models.value
  ).filter(
    (m) =>
      (!maker.value || maker.value === m.maker) &&
      [
        m.id,
        m.maker ?? "",
        props.catalog.modelDisplayNames?.[m.id] ?? "",
        props.catalog.providerDisplayNames?.[m.maker ?? ""] ?? "",
        ...m.aliases
      ].some((id) => id.toLowerCase().includes(search))
  );
});

const makers = computed(() => [
  ...new Set(models.value.flatMap((m) => (m.maker ? [m.maker] : [])))
]);
const detail = computed(() => models.value.find((m) => m.id === route.query.model));
const quotes = computed(() => {
  const model = detail.value;
  if (!model?.allowed || model.video) return [];
  return Object.entries(choices.value).filter(
    ([id, c]) =>
      (!key.value || model.channel === id) && Object.hasOwn(c.models, model.id)
  );
});
function tone(name: string | undefined) {
  return (
    (
      {
        DeepSeek: "blue",
        Qwen: "purple",
        Anthropic: "terracotta",
        Google: "green",
        Mistral: "orange"
      } as Record<string, string>
    )[name ?? ""] ?? ""
  );
}
</script>
<template>
  <section class="endpoint">
    <div class="llm-inline"><Connection /><b>对话 API 入口</b></div>
    <router-link
      v-if="catalog.videoModels?.length"
      class="llm-text"
      :to="{ path: '/llm/guide', query: { model: catalog.videoModels[0] } }"
      >视频 API 入口</router-link
    >
    <div class="endpoint-url">
      <span>Base URL</span><code>{{ base }}</code
      ><CopyValue label="Base URL" :value="base" />
    </div>
    <router-link to="/llm/guide">接入指南<ArrowRight /></router-link>
  </section>
  <section class="catalog" :class="{ compact: list }">
    <div v-if="catalog.consumptionEnabled" class="llm-tools">
      <label
        >查看范围
        <select v-model="selection" aria-label="模型授权范围">
          <option value="">用户组 · {{ authorized.size }} 个型号</option>
          <option v-for="k in keys" :key="k.keyId" :value="k.keyId">
            {{ k.name }} · {{ k.keyId.slice(0, 8) }}
          </option>
        </select></label
      >
      <small v-if="busy">正在核对用户组和个人 Key…</small>
      <small v-else-if="error" role="alert"
        >{{ error }} <button class="llm-text" @click="refresh">重试</button></small
      >
      <small v-else-if="groupGap">{{ groupGap }}</small>
      <small v-else-if="selection && !key">所选 Key 已不可用，请重新选择。</small>
      <small v-if="!busy && !error && !groupGap && !keys.length"
        >还没有个人 Key？选择模型后即可创建。</small
      >
      <router-link to="/llm/keys">{{
        keys.length ? "管理 Key" : "创建个人 Key"
      }}</router-link>
    </div>
    <p v-if="actionError" class="llm-warning" role="alert">{{ actionError }}</p>
    <header class="model-tools">
      <div class="gateway-tabs">
        <button
          v-for="(items, name) in groups"
          :key="name"
          :aria-pressed="name === filter"
          @click="filter = name"
        >
          {{ name }} <small>{{ items.length }}</small>
        </button>
      </div>
      <div class="llm-tools">
        <label class="gateway-search"
          ><Search /><input
            v-model="query"
            type="search"
            placeholder="搜索模型、别名或厂商"
            aria-label="搜索模型"
        /></label>
        <select v-model="maker" aria-label="筛选厂商">
          <option value="">全部厂商</option>
          <option v-for="m in makers" :key="m">{{ m }}</option>
        </select>
        <div class="layout-mode">
          <button aria-label="卡片视图" :aria-pressed="!list" @click="list = false">
            <Grid /></button
          ><button aria-label="列表视图" :aria-pressed="list" @click="list = true">
            <List />
          </button>
        </div>
      </div>
    </header>
    <div class="model-results">
      <article v-for="m in visible" :key="m.id" class="model-card">
        <div class="card-top">
          <div :class="['maker-icon', tone(m.maker)]">
            <span v-if="m.maker">{{ m.maker.slice(0, 1).toUpperCase() }}</span
            ><Grid v-else />
          </div>
          <span class="maker">{{
            (m.maker && catalog.providerDisplayNames?.[m.maker]) ??
            m.maker ??
            "厂商未知"
          }}</span>
          <span v-if="m.id === catalog.defaultModel" class="llm-badge primary"
            >默认</span
          >
        </div>
        <div class="model-identity">
          <div class="model-name">
            <router-link
              :to="{ path: m.video ? '/llm/guide' : '/llm/', query: { model: m.id } }"
              >{{ catalog.modelDisplayNames?.[m.id] || m.id }}</router-link
            ><CopyValue label="模型 ID" :value="m.id" />
          </div>
          <code
            v-if="
              catalog.modelDisplayNames?.[m.id] &&
              catalog.modelDisplayNames[m.id] !== m.id
            "
            >{{ m.id }}</code
          >
        </div>
        <div class="model-offer">
          <div class="aliases">
            <span v-for="alias in m.aliases" :key="alias"
              >别名 <code>{{ alias }}</code
              ><CopyValue :value="alias" label="别名"
            /></span>
          </div>
          <small v-if="m.video">Seedance · 文生视频与多模态参考 · 按组授权与计价</small>
          <small v-else-if="m.offer && choices[m.offer]">
            {{ choices[m.offer].displayName }} ·
            {{ multiplierLabel(choices[m.offer].multiplier) }}
          </small>
          <router-link
            v-if="!m.video && catalog.consumptionEnabled && m.allowed"
            class="model-price"
            :aria-label="'查看 ' + m.id + ' 的渠道价格'"
            :to="{ path: '/llm/', query: { model: m.id } }"
          >
            {{
              m.offer && choices[m.offer]
                ? priceSummary(prices[m.id]?.rates, choices[m.offer].multiplier)
                : "查看各渠道价格"
            }}
            <ArrowRight />
          </router-link>
        </div>
        <div class="model-bottom">
          <span class="usage-mode">{{
            !m.allowed ? "未授权" : m.video ? "视频" : m.codingOnly ? "仅编码" : "通用"
          }}</span>
          <router-link
            v-if="!m.allowed && observe"
            :to="resourceLink('models', undefined, m.id)"
            >查看模型供给</router-link
          >
          <div v-if="m.allowed" class="actions">
            <router-link
              :to="{
                path: '/llm/guide',
                query: {
                  model: m.id,
                  keyId: key?.keyId,
                  client: m.codingOnly ? 'claude' : undefined
                }
              }"
              ><Reading />{{
                m.video
                  ? "视频接入指南"
                  : m.codingOnly
                    ? "使用 Claude Code"
                    : "接入应用"
              }}</router-link
            >
            <button
              v-if="m.video && catalog.videoEnabled && !m.channel"
              class="llm-button primary-action"
              :disabled="busy || !!error"
              @click="
                journey.createFor({ model: m.id, destination: 'guide', client: 'http' })
              "
            >
              创建 Key
            </button>
            <button
              v-if="m.playground"
              class="llm-button primary-action"
              :disabled="busy || !!error"
              @click="tryModel(m.id)"
            >
              <VideoPlay />立即试用
            </button>
          </div>
        </div>
        <small v-if="sample && sources.has(m.id)" class="supply"
          >采样来源 · {{ [...sources.get(m.id)!].join(" / ") }}</small
        >
      </article>
    </div>
    <div v-if="!visible.length" class="llm-empty">
      {{
        models.length
          ? "没有匹配的模型"
          : busy
            ? "正在读取授权范围"
            : error
              ? "暂时无法确认可用模型。"
              : selection
                ? "当前 Key 无可用型号，请在个人 API Key 中核对渠道选择。"
                : journey.joinFor
                  ? "本人暂无已授权模型。可接入新服务，或选择已开通的分组。"
                  : "暂无已授权模型，请联系管理员确认访问范围。"
      }}
      <button
        v-if="models.length"
        class="llm-text"
        @click="
          maker = query = '';
          filter = '全部模型';
        "
      >
        重置筛选
      </button>
      <div
        v-else-if="!busy && !error && !selection && journey.joinFor"
        class="detail-actions"
      >
        <router-link :to="resourceLink('services')">查看模型服务</router-link>
        <button class="llm-text" @click="journey.joinFor()">选择本人分组</button>
      </div>
    </div>
    <p v-if="!detail && route.query.model" class="llm-muted">当前目录中没有该模型。</p>
    <p class="sample-note">
      模型权限与在线供给相互独立。客户端别名和用量均归属实际模型。
    </p>
  </section>
  <ElDrawer
    v-if="detail"
    :model-value="true"
    class="xa-detail"
    title="模型详情"
    size="min(550px,100%)"
    @close="$router.replace('/llm/')"
  >
    <div class="llm">
      <div class="detail-title">
        <h2>{{ catalog.modelDisplayNames?.[detail.id] || detail.id }}</h2>
        <CopyValue label="模型 ID" :value="detail.id" />
      </div>
      <dl class="detail-facts">
        <dt>模型 ID</dt>
        <dd>{{ detail.id }}</dd>
        <dt>模型厂商</dt>
        <dd>{{ detail.maker ?? "—" }}</dd>
        <dt>用途</dt>
        <dd>{{ detail.codingOnly ? "仅编码" : "通用" }}</dd>
        <dt>客户端别名</dt>
        <dd>{{ detail.aliases.join("、") || "—" }}</dd>
        <dt>本人权限</dt>
        <dd>{{ detail.allowed ? "已授权" : "未授权" }}</dd>
      </dl>
      <template v-if="detail.allowed">
        <template v-if="quotes.length">
          <h3>{{ key ? key.name + " 的适用价格" : "按渠道比较价格" }}</h3>
          <section v-for="[id, choice] in quotes" :key="id" class="channel-quote">
            <strong
              >{{ choice.displayName }} <small>{{ id }}</small></strong
            >
            <PriceTable
              :rates="prices[detail.id]?.rates"
              :revision="prices[detail.id]?.revision"
              :multiplier="choice.multiplier"
            />
          </section>
        </template>
        <h3>接入方式</h3>
        <div class="endpoint-url">
          <code>{{ base }}</code
          ><CopyValue label="Base URL" :value="base" />
        </div>
        <div class="sdk-name">
          <span>SDK 模型名称</span><code>{{ detail.id }}</code
          ><CopyValue label="SDK 模型名称" :value="detail.id" />
        </div>
        <div class="detail-actions">
          <button
            v-if="detail.playground"
            class="solid-action"
            :disabled="busy || !!error"
            @click="tryModel(detail.id)"
          >
            进入 Playground
          </button>

          <router-link
            :to="{ path: '/llm/guide', query: { model: detail.id, keyId: key?.keyId } }"
            >接入指南</router-link
          >
        </div>
      </template>
      <router-link v-if="observe" :to="resourceLink('models', undefined, detail.id)"
        >查看资源供给 →</router-link
      >
    </div>
  </ElDrawer>
</template>
<style scoped>
.model-price {
  position: relative;
  font-size: 13px;
  line-height: 1.6;
  color: var(--rv-primary);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.model-identity,
.model-offer {
  min-width: 0;
  overflow-wrap: anywhere;
}
.model-offer {
  display: grid;
  gap: 4px;
  margin: 8px 0 12px;
}
.model-price svg {
  width: 12px;
}
.channel-quote {
  margin: 12px 0;
  padding: 12px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  display: grid;
  gap: 8px;
  overflow-wrap: anywhere;
}
.channel-quote small {
  font-weight: 400;
  color: var(--rv-text-secondary);
}
.endpoint,
.endpoint-url,
.endpoint a,
.model-tools,
.card-top,
.model-name,
.model-bottom,
.aliases span,
.actions,
.actions a,
.sdk-name,
.layout-mode {
  display: flex;
  align-items: center;
  gap: 8px;
}
.endpoint {
  padding: 12px 16px;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  border-radius: 12px;
  gap: 20px;
  flex-wrap: wrap;
}
.endpoint svg,
.layout-mode svg,
.actions svg,
.maker-icon svg {
  width: 16px;
}
.endpoint .llm-inline svg,
.usage-mode {
  color: var(--rv-text-secondary);
}
.endpoint a {
  margin-left: auto;
  font-size: 13px;
}
.endpoint-url,
.sdk-name {
  font-size: 13px;
  color: var(--rv-text-secondary);
  min-width: 0;
  flex-wrap: wrap;
}
code {
  font-family: ui-monospace, Consolas, monospace;
  color: var(--rv-text);
  overflow-wrap: anywhere;
}
.model-tools,
.model-bottom {
  justify-content: space-between;
  flex-wrap: wrap;
}
.model-tools {
  margin: 0 0 15px;
}
.gateway-tabs small {
  font-size: 12px;
  background: var(--rv-bg);
  padding: 2px 5px;
  border-radius: 5px;
}
.layout-mode {
  padding: 3px;
  gap: 0;
  background: var(--rv-bg);
  border-radius: 8px;
  border: 1px solid var(--rv-border);
}
.layout-mode button {
  background: none;
  color: var(--rv-text-secondary);
  border: 0;
  display: grid;
  place-items: center;
  cursor: pointer;
  width: 30px;
  height: 26px;
  border-radius: 5px;
}
.layout-mode button[aria-pressed="true"] {
  background: var(--rv-surface);
  box-shadow: 0 1px 4px #17204a18;
  color: var(--rv-primary);
}
.model-results {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 305px), 1fr));
  gap: 16px;
}
.model-card {
  position: relative;
  display: flex;
  flex-direction: column;
  min-width: 0;
  padding: 19px 20px 13px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border-strong);
  border-radius: 14px;
  transition:
    border-color 0.15s,
    box-shadow 0.15s;
}
.model-card:hover {
  border-color: color-mix(in srgb, var(--rv-primary) 58%, var(--rv-border));
  box-shadow: 0 5px 18px #141a5610;
}
.card-top {
  color: var(--rv-text-secondary);
  font-weight: 500;
  gap: 10px;
  font-size: 14px;
}
.card-top .llm-badge {
  margin-left: auto;
}
.maker-icon {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  flex: none;
  border-radius: 10px;
  font-size: 18px;
  font-weight: 700;
  color: var(--rv-text-secondary);
  background: var(--rv-bg);
}
.maker-icon.blue {
  background: #e4efff;
  color: #215cdf;
}
.maker-icon.purple {
  background: #eee8ff;
  color: #6a44d5;
}
.maker-icon.terracotta {
  background: #ffede3;
  color: #ad4928;
}
.maker-icon.green {
  background: #d9f6ee;
  color: #167657;
}
.maker-icon.orange {
  background: #ffebce;
  color: #925004;
}
.model-identity code {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.catalog > .llm-tools {
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 15px;
}
.catalog > .llm-tools label,
.catalog > .llm-tools select {
  max-width: 100%;
}
.catalog > .llm-tools a {
  margin-left: auto;
}
.model-name {
  margin: 10px 0 4px;
}
.model-name a {
  font-size: 18px;
  font-weight: 650;
  color: var(--rv-text);
  letter-spacing: -0.03em;
}
.model-name a::after {
  content: "";
  position: absolute;
  inset: 0;
  border-radius: 14px;
}
.model-name a:hover {
  color: var(--rv-primary);
  text-decoration: none;
}
.card-top,
.model-name,
.aliases,
.actions {
  overflow-wrap: anywhere;
}
.actions,
.aliases span,
.model-name button {
  position: relative;
}
.aliases {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.aliases:empty {
  display: none;
}
.model-bottom {
  margin-top: auto;
  border-top: 1px solid var(--rv-border);
  padding-top: 11px;
  font-size: 12px;
  min-height: 44px;
  row-gap: 8px;
}
.actions {
  gap: 12px;
  font-size: 13px;
  flex-wrap: wrap;
}
.actions a {
  gap: 5px;
}
.supply {
  font-size: 12px;
  color: var(--rv-text-secondary);
  margin-top: 6px;
}
.sample-note {
  margin-top: 18px;
}
@media (min-width: 1100px) {
  .compact .model-results {
    grid-template-columns: 1fr;
    gap: 0;
  }
  .compact .model-card {
    display: grid;
    grid-template-columns: 16% minmax(0, 1fr) minmax(0, 1.25fr) minmax(185px, 24%);
    align-items: center;
    gap: 12px;
    border-radius: 0;
    padding: 12px 18px;
  }
  .compact .model-card:first-child {
    border-radius: 12px 12px 0 0;
  }
  .compact .model-card:last-child {
    border-radius: 0 0 12px 12px;
  }
  .compact .model-card + .model-card {
    border-top: none;
  }
  .compact .model-card > div {
    margin: 0;
    padding: 0;
    border: none;
  }
  .compact .model-name {
    margin: 0;
  }
  .compact .supply {
    grid-column: 2/-1;
    margin-top: -9px;
  }
}
@media (max-width: 1099px) {
  .compact .model-results {
    grid-template-columns: 1fr;
    gap: 8px;
  }
  .compact .model-card {
    padding: 12px;
  }
  .compact .model-name {
    margin: 6px 0;
  }
  .compact .aliases {
    min-height: 0;
    margin-bottom: 5px;
  }
}
@media (max-width: 610px) {
  .model-tools .llm-tools {
    display: grid;
    grid-template-columns: 1fr auto;
    width: 100%;
  }
  .gateway-search {
    grid-column: 1/-1;
  }
  .endpoint {
    gap: 8px;
    padding: 14px;
  }
  .endpoint-url {
    order: 3;
    width: 100%;
    gap: 5px;
  }
  .endpoint-url code {
    flex: 1;
  }
  .model-card {
    padding: 16px;
  }
  .gateway-tabs {
    width: 100%;
  }
}
</style>
