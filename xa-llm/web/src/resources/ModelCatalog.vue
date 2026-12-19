<script setup lang="ts">
import { useJourney } from "../shared/journey";
import { computed, toRefs } from "vue";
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
import CopyValue from "./CopyValue.vue";

const props = defineProps<{
  base: string;
  catalog: ChatCatalog;
  config?: Configuration;
  observe: boolean;
  sample?: Observation["sample"];
}>();
defineEmits<{ use: [model: string] }>();
const sources = computed(() => modelSources(props.sample));
const { query, filter, list, maker } = toRefs(useJourney().filters.models);
const route = useRoute();
const models = computed(() => {
  const grants = new Set(props.catalog.models);
  const playground = new Set(props.catalog.playgroundModels);
  const settings = new Map(props.config?.models.map((m) => [m.modelId, m]));
  return Array.from(new Set([...settings.keys(), ...grants]), (id) => {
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
      playground: playground.has(id),
      restricted: item?.restricted,
      codingOnly: item?.codingOnly ?? !playground.has(id)
    };
  });
});
const groups = computed<Record<string, typeof models.value>>(() => ({
  全部模型: models.value,
  ...(props.observe ? { 本人已授权: models.value.filter((m) => m.allowed) } : {}),
  支持试用: models.value.filter((m) => m.playground),
  仅编码: models.value.filter((m) => m.codingOnly)
}));
const visible = computed(() => {
  const search = query.value.trim().toLowerCase();
  return groups.value[filter.value as keyof typeof groups.value].filter(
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
    <div class="llm-inline"><Connection /><b>Anthropic Messages</b></div>
    <div class="endpoint-url">
      <span>Base URL</span><code>{{ base }}</code
      ><CopyValue label="Base URL" :value="base" />
    </div>
    <router-link to="/llm/guide">接入指南<ArrowRight /></router-link>
  </section>
  <section class="catalog" :class="{ compact: list }">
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
        <div class="model-name">
          <router-link :to="{ path: '/llm/', query: { model: m.id } }">{{
            m.id
          }}</router-link
          ><CopyValue label="模型 ID" :value="m.id" />
        </div>
        <small v-if="catalog.modelDisplayNames?.[m.id]">{{
          catalog.modelDisplayNames[m.id]
        }}</small>
        <div class="aliases">
          <span v-for="alias in m.aliases" :key="alias"
            >别名 <code>{{ alias }}</code
            ><CopyValue :value="alias" label="别名"
          /></span>
        </div>
        <div class="model-bottom">
          <span class="usage-mode">{{
            !m.allowed ? "未授权" : m.codingOnly ? "仅编码客户端" : "标准 Messages"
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
                query: { model: m.id, client: m.codingOnly ? 'claude' : undefined }
              }"
              ><Reading />{{ m.codingOnly ? "配置 Claude Code" : "接入" }}</router-link
            >
            <button
              v-if="m.playground"
              class="llm-button primary-action"
              @click="$emit('use', m.id)"
            >
              <VideoPlay />试用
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
        models.length ? "没有匹配的模型" : "暂无已授权模型，请联系管理员确认访问范围。"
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
        <h2>{{ detail.id }}</h2>
        <CopyValue label="模型 ID" :value="detail.id" />
      </div>
      <dl class="detail-facts">
        <dt>模型厂商</dt>
        <dd>{{ detail.maker ?? "—" }}</dd>
        <dt>用途</dt>
        <dd>{{ detail.codingOnly ? "仅编码客户端" : "标准 Messages" }}</dd>
        <dt>客户端别名</dt>
        <dd>{{ detail.aliases.join("、") || "—" }}</dd>
        <dt>本人权限</dt>
        <dd>{{ detail.allowed ? "已授权" : "未授权" }}</dd>
      </dl>
      <template v-if="detail.allowed">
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
            @click="$emit('use', detail.id)"
          >
            进入 Playground
          </button>
          <router-link
            :to="{ path: '/llm/guide', query: { model: detail.id, client: 'claude' } }"
            >Claude Code 配置</router-link
          >
          <router-link :to="{ path: '/llm/guide', query: { model: detail.id } }"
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
  padding: 14px 18px;
  border: 1px solid var(--rv-border);
  background: linear-gradient(110deg, var(--rv-primary-soft), var(--rv-surface));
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
.model-name {
  margin: 12px 0 4px;
}
.model-name a {
  font-size: 16px;
  font-weight: 620;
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
  min-height: 25px;
  color: var(--rv-text-secondary);
  margin-bottom: 13px;
}
.model-bottom {
  margin-top: auto;
  border-top: 1px solid var(--rv-border);
  padding-top: 11px;
  font-size: 12px;
  min-height: 44px;
}
.actions {
  gap: 14px;
  font-size: 13px;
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
    grid-template-columns: 18% 1fr 23% 25%;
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
