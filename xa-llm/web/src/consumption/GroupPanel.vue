<script setup lang="ts">
import { computed, inject, onMounted, ref, shallowRef } from "vue";
import { Plus, Search, ArrowDown, ArrowRight } from "@element-plus/icons-vue";
import { llmIdentity } from "../identity";
import { useJourney } from "../shared/journey";
import { demoKey } from "../preview/key";
import {
  makerRoutes,
  serviceRoutes,
  type GroupDraft,
  type GroupStart,
  type ModelGroup
} from "./groups";
import type { LivePolicy } from "./policy";
import type { ChatCatalog } from "../chat/source";
import GroupEditor from "./GroupEditor.vue";

const demo = inject(demoKey)!;
const journey = useJourney();
const props = defineProps<{
  start?: GroupStart;
  live?: LivePolicy;
  catalog: ChatCatalog;
}>();
const groups = computed(() => props.live?.groups ?? demo.keyGroups);
const catalog = computed(() =>
  props.live
    ? props.catalog.models.map((id) => ({
        id,
        listed: true,
        coding: !props.catalog.playgroundModels.includes(id)
      }))
    : demo.data.value.models
);
const emit = defineEmits<{ consumed: []; saved: [] }>();
const start = props.start;
const query = ref("");
const status = ref("");
const expanded = ref("");
const saved = ref("");
const draft = shallowRef<GroupDraft>();
const confirmOnly = ref(false);
const directory = computed(() => props.live?.directory ?? demo.data.value.directory);
const routes = computed(() => makerRoutes(directory.value));
const listed = computed(
  () => new Set(catalog.value.filter((m) => m.listed).map((m) => m.id))
);
const recommended = computed(
  () => props.live?.recommended ?? demo.groups.recommended.value
);
const cards = computed(() => {
  const term = query.value.trim().toLowerCase();
  return groups.value
    .flatMap((g) => {
      if (status.value && (status.value === "enabled") !== g.enabled) return [];
      const pairs = Object.entries(g.routes).map(
        ([maker, { channel: id, models }]) => ({
          maker,
          id,
          title: directory.value.modelProviders[maker]?.displayName || maker,
          channel: directory.value.apiProviders[id]?.displayName || id,
          models,
          stale: models.some((m) => !routes.value.get(maker)?.get(id)?.includes(m))
        })
      );
      if (
        term &&
        ![
          g.name,
          g.description,
          g.id,
          ...pairs.flatMap((p) => [p.title, p.maker, p.id, p.channel, ...p.models])
        ].some((t) => t.toLowerCase().includes(term))
      )
        return [];
      const count = new Set(
        pairs.flatMap((p) =>
          p.models.filter(
            (m) =>
              listed.value.has(m) && routes.value.get(p.maker)?.get(p.id)?.includes(m)
          )
        )
      ).size;
      return [
        {
          g,
          pairs,
          count,
          channels: new Set(Object.values(g.routes).map((r) => r.channel)).size
        }
      ];
    })
    .sort(
      (a, b) =>
        Number(b.g.id === saved.value) - Number(a.g.id === saved.value) ||
        Number(b.g.enabled) - Number(a.g.enabled) ||
        Number(b.g.id === recommended.value) - Number(a.g.id === recommended.value)
    );
});
function open(
  g?: ModelGroup,
  action: "edit" | "copy" | "toggle" = "edit",
  seed?: GroupStart
) {
  const service = seed?.service;
  const create = !g || action === "copy";
  const selection = service
    ? serviceRoutes(directory.value, service)
    : (g?.routes ?? {});
  confirmOnly.value = action === "toggle";
  draft.value = {
    id: create ? "group-" + crypto.randomUUID() : g!.id,
    revision: create ? 0 : g!.revision,
    name: service
      ? directory.value.apiProviders[service.channel]?.displayName + " 分组"
      : action === "copy"
        ? g!.name + " 副本"
        : (g?.name ?? ""),
    description: g?.description ?? "",
    enabled: action === "toggle" ? !g!.enabled : create || !!g?.enabled,
    recommended: !create && g?.id === recommended.value && action !== "toggle",
    routes: selection
  };
}
function applied(next: ModelGroup, joinSelf: boolean) {
  draft.value = undefined;
  saved.value = next.id;
  expanded.value = next.revision === 1 ? next.id : "";
  query.value = status.value = "";
  emit("saved");
  if (joinSelf && next.enabled)
    journey.openGroups?.({
      ...start,
      user: llmIdentity.requireCurrent().userId,
      group: next.id,
      create: false,
      returnKey: start?.returnKey ?? false
    });
}
function grant(g: ModelGroup) {
  const service = start?.service;
  journey.openGroups?.({
    user: start?.user,
    returnKey: start?.returnKey,
    goal: start?.goal,
    group: g.id,
    service:
      service && Object.values(g.routes).some((r) => r.channel === service.channel)
        ? service
        : undefined
  });
}
onMounted(() => {
  if (start?.create) open(undefined, "edit", start);
  emit("consumed");
});
</script>
<template>
  <section class="group-panel">
    <header>
      <div>
        <h2>模型分组</h2>
        <p>按型号设置范围，同一厂商共用一个渠道。每位成员只属于一个分组。</p>
      </div>
      <button
        type="button"
        class="solid-action"
        :disabled="groups.length >= 128"
        @click="open()"
      >
        <Plus />创建分组
      </button>
    </header>
    <div class="filters">
      <label
        ><Search /><input
          v-model="query"
          type="search"
          aria-label="搜索分组"
          placeholder="搜索分组、厂商、渠道或型号"
      /></label>
      <select v-model="status" aria-label="分组状态">
        <option value="">全部状态</option>
        <option value="enabled">已启用</option>
        <option value="disabled">已停用</option>
      </select>
    </div>
    <p v-if="saved" role="status" class="result">
      {{ groups.find((g) => g.id === saved)?.name }} 已保存。{{
        groups.find((g) => g.id === saved)?.revision === 1
          ? "新分组暂未授权给任何用户。"
          : "已有 Key 的新请求按当前分组生效。"
      }}
    </p>
    <div class="cards">
      <article
        v-for="{ g, pairs, count, channels } in cards"
        :key="g.id"
        class="llm-panel"
        :class="{ disabled: !g.enabled, latest: g.id === saved }"
      >
        <div class="group-title">
          <h3>{{ g.name }}</h3>
          <span v-if="g.id === recommended">默认推荐</span
          ><span v-if="!g.enabled">已停用</span>
          <button class="llm-text" @click="open(g)">编辑</button>
        </div>
        <p v-if="g.description">{{ g.description }}</p>
        <div class="makers">
          <span v-for="p in pairs.slice(0, 6)" :key="p.maker"
            >{{ p.title }} · {{ p.models.length }}</span
          ><span v-if="pairs.length > 6">+ {{ pairs.length - 6 }}</span>
        </div>
        <button
          class="coverage"
          :aria-expanded="expanded === g.id"
          :aria-label="g.name + ' 的模型与渠道'"
          @click="expanded = expanded === g.id ? '' : g.id"
        >
          {{ pairs.length }} 个厂商 · {{ channels }} 个渠道 · {{ count }} 个已上架模型
          <ArrowDown v-if="expanded === g.id" /><ArrowRight v-else />
        </button>
        <small v-if="pairs.some((p) => p.stale)" class="issue"
          >存在失效映射，请编辑核对。</small
        >
        <div v-if="expanded === g.id" class="info">
          <div v-for="p in pairs" :key="p.maker">
            <strong>{{ p.title }} → {{ p.channel }}</strong>
            <small>{{ p.maker }} → {{ p.id }}</small>
            <small>{{
              p.models
                .map((m) => m + (listed.has(m) ? "" : "（当前目录未见）"))
                .join(" · ") || "没有对应型号"
            }}</small>
          </div>
          <small>{{ g.id }} · 修订 {{ g.revision }}</small>
        </div>
        <footer>
          <button class="llm-text" @click="open(g, 'copy')">复制为新组</button>
          <button class="llm-text" @click="open(g, 'toggle')">
            {{ g.enabled ? "停用" : "恢复" }}
          </button>
          <button v-if="g.enabled" class="llm-button" @click="grant(g)">
            分配给用户
          </button>
        </footer>
      </article>
    </div>
    <p v-if="!cards.length" class="llm-panel llm-empty">未找到匹配的分组</p>
    <GroupEditor
      v-if="draft"
      :initial="draft"
      :catalog="catalog"
      :live="live"
      :confirm-only="confirmOnly"
      :routes="routes"
      @close="draft = undefined"
      @saved="applied"
    />
  </section>
</template>
<style scoped>
.group-panel {
  max-width: 1180px;
  display: grid;
  gap: 16px;
  font-size: 14px;
  overflow-wrap: anywhere;
}
header,
.group-title,
.filters,
.filters label,
.makers,
.coverage,
footer {
  display: flex;
  align-items: center;
  gap: 12px;
}
header,
.coverage {
  justify-content: space-between;
}
h2,
h3,
p {
  margin: 0;
}
h2 {
  font-size: 20px;
}
h3 {
  font-size: 17px;
}
p,
.coverage,
small {
  color: var(--rv-text-secondary);
  font-size: 13px;
  line-height: 1.6;
}
p {
  margin-top: 5px;
}
header button,
.group-title button,
.group-title span {
  flex: none;
}
.group-title button {
  margin-left: auto;
}
.filters label,
.filters select {
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  color: var(--rv-text);
  padding: 0 12px;
  min-height: 40px;
}
.filters label {
  flex: 1;
  min-width: 0;
}
.filters label:focus-within {
  border-color: var(--rv-primary);
}
.filters input {
  width: 100%;
  min-width: 0;
  outline: none;
  border: none;
  background: none;
  font: inherit;
  color: inherit;
}
svg {
  width: 16px;
  flex: none;
}
.cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 390px), 1fr));
  gap: 14px;
  align-items: start;
}
article {
  padding: 18px 20px;
  min-width: 0;
}
article.latest {
  border-color: var(--rv-primary);
}
.makers {
  margin: 16px 0 12px;
  flex-wrap: wrap;
  gap: 6px;
}
.makers span,
.group-title span {
  font-size: 12px;
  padding: 4px 9px;
  border-radius: 6px;
  background: var(--rv-bg);
}
.group-title span,
.result {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.result {
  padding: 10px 14px;
  margin: 0;
  border-radius: 9px;
}
.disabled h3,
.disabled .group-title span {
  color: var(--rv-text-secondary);
}
.disabled .group-title span {
  background: var(--rv-bg);
}
.coverage {
  cursor: pointer;
  background: none;
  border: 0;
  width: 100%;
  text-align: left;
  padding: 4px 0;
}
.coverage:hover {
  color: var(--rv-primary);
}
.issue {
  color: var(--rv-warning);
}
.info {
  border-radius: 8px;
  margin-top: 10px;
  background: var(--rv-bg);
  padding: 12px;
  display: grid;
  font-size: 13px;
  gap: 10px;
}
small {
  display: block;
  font-size: 12px;
}
footer {
  padding-top: 12px;
  margin-top: 14px;
  border-top: 1px solid var(--rv-border);
  flex-wrap: wrap;
  gap: 16px;
}
footer .llm-button {
  margin-left: auto;
}
@media (max-width: 580px) {
  header {
    align-items: start;
    flex-wrap: wrap;
  }
  article {
    padding: 14px;
  }
  .filters {
    gap: 6px;
  }
  .filters select {
    max-width: 108px;
  }
}
</style>
