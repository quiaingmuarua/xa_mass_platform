<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { localIndex, useReference, type Standard } from "./catalog";
import type { Directory } from "../supply/definitions";
import type { Model } from "../shared/observations";
import { resourceLink } from "../pages";
import { validModel } from "../supply/summary";
import license from "./LICENSE.models.dev?raw";

const props = defineProps<{
  directory: Directory;
  catalog: Model[];
  pending: boolean;
}>();
const emit = defineEmits<{ batch: [maker: string, items: [string, string][]] }>();
const { snapshot, failed } = useReference();
const local = computed(() => localIndex(props.directory, props.catalog));
const term = ref(""),
  filter = ref(""),
  detail = ref(""),
  expanded = ref(new Set(["Anthropic"]));
const picked = ref(new Map<string, Map<string, string>>());
watch(
  () => props.directory.revision,
  () => picked.value.clear()
);
const search = computed(() => term.value.toLowerCase().trim());
function describe(m: Standard) {
  const ix = local.value,
    ids = ix.identities(m);
  const id = ids.length === 1 ? ids[0] : m.id;
  const registered = props.directory.actualModels[id]?.modelProvider;
  const published = ix.published.get(id);
  const multiple = ids.length > 1;
  const conflict = multiple
    ? "多个本地 ID"
    : !validModel(id) || Object.hasOwn(Object.prototype, id)
      ? "请指定合法 ID"
      : ix.aliases.has(id)
        ? "与别名冲突"
        : (registered && registered !== m.maker) ||
            (published?.modelProvider && published.modelProvider !== m.maker)
          ? "厂商不同"
          : "";
  const complete = !multiple && !!registered && !conflict;
  return {
    m,
    ids,
    id,
    conflict,
    complete,
    published,
    pending: !!conflict || (!complete && !!ids.length),
    status: conflict || (complete ? "已登记" : ids.length ? "待确认归属" : "可登记")
  };
}
const groups = computed(() => {
  const db = snapshot.value;
  if (!db) return [];
  const result = [];
  for (const maker of [...new Set([...db.order, ...db.byMaker.keys()])]) {
    if (filter.value && maker !== filter.value) continue;
    const list = db.byMaker.get(maker) ?? [];
    const rows = list
      .filter((m) => !search.value || m.search.includes(search.value))
      .map(describe)
      .filter((r) => !props.pending || r.pending);
    if (!rows.length) continue;
    const available = rows.filter((r) => !r.complete && !r.conflict);
    result.push({
      maker,
      name: rows[0].m.makerName,
      rows,
      available,
      all:
        !!available.length && available.every((r) => picked.value.get(maker)?.has(r.id))
    });
  }
  return result;
});
function choose(maker: string, items: ReturnType<typeof describe>[], on: boolean) {
  if (!picked.value.has(maker)) picked.value.set(maker, new Map());
  const selected = picked.value.get(maker)!;
  for (const row of items)
    if (on) selected.set(row.id, row.m.name);
    else selected.delete(row.id);
}
const capability = (v?: boolean) => (v == null ? "未知" : v ? "支持" : "不支持");
function toggle(id: string) {
  if (expanded.value.has(id)) expanded.value.delete(id);
  else expanded.value.add(id);
}
const isOpen = (id: string) =>
  search.value || filter.value || props.pending || expanded.value.has(id);
</script>
<template>
  <section class="library" aria-label="标准模型目录">
    <p v-if="failed" role="alert">参考数据读取失败，仍可通过「添加模型」手工登记。</p>
    <p v-else-if="!snapshot" role="status">读取随版本发布的模型资料…</p>
    <template v-else>
      <div class="tools">
        <input
          v-model="term"
          type="search"
          aria-label="搜索标准模型"
          placeholder="搜索厂商、型号或 ID"
        />
        <select v-model="filter" aria-label="筛选标准厂商">
          <option value="">全部厂商</option>
          <option
            v-for="id in new Set([...snapshot.order, ...snapshot.byMaker.keys()])"
            :key="id"
            :value="id"
          >
            {{ snapshot.byMaker.get(id)?.[0]?.makerName ?? id }}
          </option>
        </select>
      </div>
      <div class="source">
        <span
          >{{ groups.reduce((n, g) => n + g.rows.length, 0) }} 个参考型号 · models.dev ·
          {{ snapshot.date }}</span
        ><span>按需登记，登记后仍需单独配置供给与授权。</span>
      </div>
      <p v-if="pending && !groups.length" class="llm-empty">
        没有匹配的标准型号待核对，下方可查看其他目录 ID。
      </p>
      <p v-else-if="!groups.length" class="llm-empty">
        没有匹配的标准型号，可添加自定义模型。
      </p>
      <article v-for="g in groups" :key="g.maker" class="llm-panel">
        <header>
          <button
            type="button"
            class="fold"
            :aria-expanded="!!isOpen(g.maker)"
            :disabled="!!search || !!filter || pending"
            @click="toggle(g.maker)"
          >
            <span aria-hidden="true">{{ isOpen(g.maker) ? "▾" : "▸" }}</span
            >{{ g.name }} <small>{{ g.rows.length }} 个</small>
          </button>
          <button
            v-if="isOpen(g.maker) && g.available.length"
            class="llm-text"
            @click="choose(g.maker, g.available, !g.all)"
          >
            {{ g.all ? "取消选择" : "选择当前结果" }}
          </button>
          <button
            v-if="picked.get(g.maker)?.size"
            class="solid-action"
            @click="emit('batch', g.maker, [...picked.get(g.maker)!])"
          >
            核对登记 {{ picked.get(g.maker)?.size }} 个
          </button>
        </header>
        <div v-if="isOpen(g.maker)" class="list">
          <div
            v-for="r in g.rows"
            :key="r.m.canonical"
            class="item"
            :class="{ chosen: picked.get(g.maker)?.has(r.id) }"
          >
            <label
              ><input
                v-if="!r.complete && !r.conflict"
                type="checkbox"
                :aria-label="'选择 ' + r.m.name"
                :checked="picked.get(g.maker)?.has(r.id)"
                @change="
                  choose(g.maker, [r], ($event.target as HTMLInputElement).checked)
                "
              />
              <span
                ><b>{{ r.m.name }}</b
                ><small>{{ r.id }}</small></span
              ></label
            >
            <div class="state">
              <span>{{ r.status }}</span
              ><small>{{
                r.ids.length > 1
                  ? "分别核对"
                  : r.published
                    ? r.published.codingOnly
                      ? "已上架 · 仅编码"
                      : "已上架"
                    : "未上架"
              }}</small>
            </div>
            <button
              class="llm-text"
              :aria-expanded="detail === r.m.canonical"
              @click="detail = detail === r.m.canonical ? '' : r.m.canonical"
            >
              {{ detail === r.m.canonical ? "收起" : "详情" }}
            </button>
            <section v-if="detail === r.m.canonical" class="facts">
              <b>{{ r.m.canonical }}</b>
              <span
                >上下文 {{ r.m.context?.toLocaleString() ?? "未知" }} · 最大输出
                {{ r.m.output?.toLocaleString() ?? "未知" }}</span
              >
              <span
                >工具 {{ capability(r.m.tools) }} · 推理
                {{ capability(r.m.reasoning) }} · 图片输入
                {{ capability(r.m.images) }}</span
              >
              <span
                >发布 {{ r.m.released ?? "未知" }} · 资料更新
                {{ r.m.updated ?? "未知" }}</span
              >
              <span v-for="k in r.ids" :key="k"
                >本地身份 ·
                <router-link
                  v-if="directory.actualModels[k]"
                  :to="resourceLink('actual-models', undefined, k)"
                  >{{ k }}</router-link
                ><template v-else>{{ k }}</template> ·
                {{
                  local.published.has(k)
                    ? local.published.get(k)?.codingOnly
                      ? "仅编码"
                      : "通用"
                    : "未上架"
                }}
                · {{ directory.actualModels[k]?.modelProvider ?? "待确认厂商" }}</span
              >
              <small v-if="r.conflict"
                >请核对本地定义，或在「添加模型」中指定独立 ID。</small
              >
            </section>
          </div>
        </div>
      </article>
      <details class="source-license">
        <summary>models.dev · 来源与许可</summary>
        <pre>{{ license }}</pre>
      </details>
    </template>
  </section>
</template>
<style scoped>
.library,
.facts,
.item label span,
.state {
  display: grid;
  gap: 6px;
  min-width: 0;
}
.library {
  gap: 10px;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.tools,
header,
.fold,
.item label,
.source {
  display: flex;
  align-items: center;
  gap: 12px;
}
.tools input,
.fold {
  flex: 1;
  min-width: 0;
}
.tools select {
  max-width: 40%;
}
.tools input {
  height: 38px;
  padding: 0 12px;
  font: inherit;
  color: var(--rv-text);
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 9px;
}
.tools input:focus-visible {
  outline: 2px solid var(--rv-primary);
  outline-offset: 1px;
}
.source-license {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.source-license pre {
  white-space: pre-wrap;
}
.source {
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 4px;
}
small,
.source {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
article.llm-panel {
  padding: 0;
  overflow: hidden;
}
header {
  padding: 12px 16px;
  flex-wrap: wrap;
  background: var(--rv-surface-raised);
}
.fold {
  font: inherit;
  font-weight: 650;
  border: none;
  background: none;
  color: inherit;
  cursor: pointer;
  padding: 0;
  text-align: left;
  min-width: 120px;
}
.fold:disabled {
  cursor: auto;
  opacity: 1;
}
.list {
  max-height: min(460px, 56vh);
  overflow: auto;
}
.item {
  padding: 12px 18px;
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(115px, 22%) auto;
  align-items: center;
  gap: 12px;
  border-top: 1px solid var(--rv-border);
}
.item label:has(input) {
  cursor: pointer;
}
.item input {
  accent-color: var(--rv-primary);
  width: 16px;
  height: 16px;
  flex: none;
}
.chosen,
.facts {
  background: color-mix(in srgb, var(--rv-primary) 6%, transparent);
}
.facts {
  grid-column: 1/-1;
  padding: 14px;
  line-height: 1.6;
}
.state {
  font-size: 13px;
}
@media (max-width: 600px) {
  header,
  .item {
    padding: 10px;
  }
  .item {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .state {
    grid-area: 2/1/3/-1;
    padding-left: 34px;
    display: flex;
    flex-wrap: wrap;
  }
  .fold {
    flex-basis: 100%;
  }
  .tools {
    gap: 8px;
  }
}
</style>
