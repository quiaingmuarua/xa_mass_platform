<script setup lang="ts">
import { modelIds } from "../shared/protocols";
import { computed, onMounted, ref, shallowRef } from "vue";
import { Plus, Search, ArrowDown, ArrowRight } from "@element-plus/icons-vue";
import { llmIdentity } from "../identity";
import { useJourney } from "../shared/journey";
import {
  makerRoutes,
  targetRoutes,
  grants,
  type GroupDraft,
  type GroupStart,
  type ModelGroup
} from "./groups";
import type { LivePolicy } from "./policy";
import type { ChatCatalog } from "../chat/source";
import GroupEditor from "./GroupEditor.vue";
import { multiplierLabel, standardMultiplier } from "../shared/pricing";

const journey = useJourney();
const props = defineProps<{
  start?: GroupStart;
  live: LivePolicy;
  catalog: ChatCatalog;
}>();
const groups = computed(() => props.live.groups);
const emit = defineEmits<{ consumed: []; saved: [] }>();
const start = props.start;
const query = ref("");
const status = ref("enabled");
const enabledCount = computed(() => groups.value.filter((g) => g.enabled).length);
const expanded = ref("");
const saved = ref("");
const created = ref(false);
const draft = shallowRef<GroupDraft>();
const confirmOnly = ref(false);
const staleGroup = ref(false);
const removing = ref(false);
const directory = computed(() => props.live.directory);
const routes = computed(() => makerRoutes(directory.value));
const recommended = computed(() => props.live.recommended);
const cards = computed(() => {
  const term = query.value.trim().toLowerCase();
  return groups.value
    .flatMap((g) => {
      if (status.value && (status.value === "enabled") !== g.enabled) return [];
      const pairs = grants(g, directory.value).map(
        ({ channel: id, models, scope, multiplier, stopped }) => ({
          stopped,
          id,
          multiplier,
          models,
          channel: directory.value.apiProviders[id]?.displayName || id,
          scope,
          stale: models.some(
            (m) => !modelIds(directory.value.apiProviders[id]).includes(m)
          )
        })
      );
      const makers = [
        ...new Set(
          pairs.flatMap((p) =>
            p.models
              .map((m) => directory.value.actualModels[m]?.modelProvider)
              .filter((m): m is string => !!m)
          )
        )
      ];
      if (
        term &&
        ![
          g.name,
          g.description,
          g.id,
          ...makers,
          ...pairs.flatMap((p) => [p.id, p.channel, ...p.models])
        ].some((t) => t.toLowerCase().includes(term))
      )
        return [];
      const count = new Set(pairs.flatMap((p) => p.models)).size;
      return [
        {
          g,
          pairs,
          count,
          makers: makers.length,
          members: props.live.counts[g.id] ?? 0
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
  action: "edit" | "copy" | "toggle" | "delete" = "edit",
  seed?: GroupStart
) {
  staleGroup.value = false;
  const targets = targetRoutes(directory.value, seed?.goal);
  const service = seed?.service ?? (targets.length === 1 ? targets[0] : undefined);
  const grants = { ...g?.channels };
  if (service) {
    const prior = grants[service.channel];
    if (prior?.scope !== "all")
      grants[service.channel] = {
        scope: "selected",
        models: [...new Set([...(prior?.models ?? []), ...service.models])],
        videoEnabled: prior?.videoEnabled,
        multiplier: prior?.multiplier ?? standardMultiplier
      };
  }
  const create = !g || action === "copy";
  removing.value = action === "delete";
  confirmOnly.value = action === "toggle" || removing.value;
  draft.value = {
    id: create ? "group-" + crypto.randomUUID() : g!.id,
    revision: create ? 0 : g!.revision,
    name:
      service && create
        ? (directory.value.apiProviders[service.channel]?.displayName ??
            service.channel) + (seed?.returnKey ? " · 自用" : " 分组")
        : action === "copy"
          ? g!.name + " 副本"
          : (g?.name ?? ""),
    description: g?.description ?? "",
    enabled: action === "toggle" ? !g!.enabled : create || !!g?.enabled,
    chargeCredits: !create && !!g?.chargeCredits,
    userConcurrency: g?.userConcurrency ?? 4,
    recommended: !create && g?.id === recommended.value && action !== "toggle",
    channels: grants,
    defaults: g?.defaults ?? {}
  };
}
function applied(next: ModelGroup, joinSelf: boolean) {
  draft.value = undefined;
  saved.value = next.id;
  created.value = next.revision === 0;
  expanded.value = created.value ? next.id : "";
  query.value = "";
  status.value = next.enabled ? "enabled" : "disabled";
  emit("saved");
  if (joinSelf && next.enabled)
    journey.openGroups?.({
      ...start,
      user: llmIdentity.requireCurrent().userId,
      group: next.id,
      create: false,
      extend: false,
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
    service: service && Object.hasOwn(g.channels, service.channel) ? service : undefined
  });
}
onMounted(() => {
  if (start?.create) open(undefined, "edit", start);
  if (start?.extend) {
    const existing = groups.value.find((g) => g.id === start.group && g.enabled);
    if (existing) open(existing, "edit", start);
    else staleGroup.value = true;
  }
  emit("consumed");
});
</script>
<template>
  <section class="group-panel">
    <p v-if="staleGroup" role="alert" class="llm-warning">
      所选用户组已停用或移除。未更改授权，请重新选择用户组。
    </p>
    <header>
      <div>
        <h2>用户组</h2>
        <p>
          每位成员最多加入一个用户组。组内可以授权多个渠道，成员在每把 Key
          中为各厂商选择一个渠道。
        </p>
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
        <option value="enabled">已启用 ({{ enabledCount }})</option>
        <option value="disabled">已停用 ({{ groups.length - enabledCount }})</option>
        <option value="">全部状态 ({{ groups.length }})</option>
      </select>
    </div>
    <p v-if="saved" role="status" class="result">
      {{ groups.find((g) => g.id === saved)?.name }} 已保存。{{
        created ? "新分组暂未授权给任何用户。" : "已有 Key 的新请求按当前分组生效。"
      }}
    </p>
    <div class="cards">
      <article
        v-for="{ g, pairs, count, makers, members } in cards"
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
          <span v-for="p in pairs.slice(0, 6)" :key="p.id"
            >{{ p.channel }}{{ p.stopped ? " · 视频未开放" : "" }} ·
            {{ p.scope === "all" ? "全部" : "限定" }} {{ p.models.length }} ·
            {{ multiplierLabel(p.multiplier) }}</span
          ><span v-if="pairs.length > 6">+ {{ pairs.length - 6 }}</span>
        </div>
        <button
          class="coverage"
          :aria-expanded="expanded === g.id"
          :aria-label="g.name + ' 的模型与渠道'"
          @click="expanded = expanded === g.id ? '' : g.id"
        >
          {{ members }} 名成员 · {{ makers }} 个厂商 · {{ pairs.length }} 个渠道 ·
          {{ count }} 个型号 <ArrowDown v-if="expanded === g.id" /><ArrowRight v-else />
        </button>
        <small v-if="pairs.some((p) => p.stale)" class="issue"
          >存在失效映射，请编辑核对。</small
        >
        <div v-if="expanded === g.id" class="info">
          <div v-for="p in pairs" :key="p.id">
            <strong
              >{{ p.channel }}{{ p.stopped ? " · 视频未开放" : "" }} ·
              {{ multiplierLabel(p.multiplier) }}</strong
            >
            <small>{{ p.id }}</small>
            <small>{{
              p.models
                .map((m) => m + (directory.actualModels[m] ? "" : "（当前目录未见）"))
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
          <button
            type="button"
            class="llm-text remove"
            :disabled="members > 0"
            :title="members ? '请先移出组内全部成员' : '删除空组'"
            @click="open(g, 'delete')"
          >
            删除分组
          </button>
          <button
            v-if="g.enabled && journey.enrollFor"
            class="llm-text"
            @click="journey.enrollFor(g.id)"
          >
            开通新成员
          </button>
          <button v-if="g.enabled" class="llm-button" @click="grant(g)">
            分配给用户
          </button>
        </footer>
      </article>
    </div>
    <p v-if="!cards.length" class="llm-panel llm-empty">未找到匹配的分组</p>
    <p v-if="groups.length" class="llm-muted">
      移出全部成员后即可删除分组。停用的分组可以从状态筛选中查看和恢复。
    </p>
    <GroupEditor
      v-if="draft"
      :initial="draft"
      :self="
        !!(
          draft.revision === 0 &&
          start?.returnKey &&
          start.user === llmIdentity.current.value?.userId
        )
      "
      :goal="start?.returnKey ? start.goal : undefined"
      :live="live"
      :confirm-only="confirmOnly"
      :removing="removing"
      :routes="routes"
      @close="draft = undefined"
      @removed="
        draft = undefined;
        saved = '';
        emit('saved');
      "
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
.remove:not(:disabled) {
  color: var(--el-color-danger);
}
.remove:disabled {
  opacity: 0.55;
  cursor: not-allowed;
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
