<script setup lang="ts">
import { computed, ref } from "vue";
import {
  ArrowRight,
  Search,
  VideoPlay,
  Reading,
  Connection
} from "@element-plus/icons-vue";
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
  sample?: Observation["sample"];
}>();
defineEmits<{ use: [model: string] }>();
const sources = computed(() => modelSources(props.sample));
const query = ref("");
const filter = ref("全部模型");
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
const groups = computed(() => ({
  全部模型: models.value,
  可使用: models.value.filter((m) => m.allowed),
  仅编码: models.value.filter((m) => m.codingOnly)
}));
const visible = computed(() => {
  const search = query.value.trim().toLowerCase();
  return groups.value[filter.value as keyof typeof groups.value].filter((m) =>
    [m.id, m.maker ?? "", ...m.aliases].some((id) => id.toLowerCase().includes(search))
  );
});
</script>
<template>
  <section class="endpoint">
    <div>
      <strong><Connection />Anthropic Messages API</strong>
      <div class="url">
        <span>Base URL</span><code>{{ base }}</code
        ><CopyValue label="Base URL" :value="base" />
      </div>
    </div>
    <router-link to="/llm/guide">接入指南<ArrowRight /></router-link>
  </section>
  <section class="catalog" aria-label="模型目录">
    <div class="toolbar">
      <div class="gateway-tabs" role="group" aria-label="筛选模型">
        <button
          v-for="(list, name) in groups"
          :key="name"
          :aria-pressed="filter === name"
          @click="filter = name"
        >
          {{ name }} <span>{{ list.length }}</span>
        </button>
      </div>
      <label class="gateway-search"
        ><Search /><input
          v-model="query"
          aria-label="搜索模型或别名"
          placeholder="搜索模型或别名"
          type="search"
          autocomplete="off"
      /></label>
    </div>
    <div class="llm-panel">
      <table v-if="visible.length" class="resource-table">
        <thead>
          <tr>
            <th>模型 ID</th>
            <th>模型厂商</th>
            <th>客户端别名</th>
            <th v-if="config">访问范围</th>
            <th>客户端</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="model in visible" :key="model.id">
            <td>
              <div class="model-name">
                <strong>{{ model.id }}</strong
                ><CopyValue :label="'模型 ID ' + model.id" :value="model.id" /><span
                  v-if="model.id === catalog.defaultModel"
                  class="llm-badge primary"
                  >默认</span
                >
              </div>
              <div v-if="config && sample" class="supply">
                供给样本
                <template v-if="sources.has(model.id)">
                  <span
                    v-for="source in [...sources.get(model.id)!].sort()"
                    :key="source"
                    class="llm-badge"
                    :class="{ primary: source === '内置' }"
                    >{{ source }}</span
                  >
                </template>
                <span v-else>样本中未发现</span>
              </div>
            </td>
            <td class="maker" data-label="模型厂商">{{ model.maker ?? "—" }}</td>
            <td class="aliases" data-label="客户端别名">
              <span v-for="alias in model.aliases" :key="alias" class="model-name"
                ><code>{{ alias }}</code
                ><CopyValue :value="alias" :label="'别名 ' + alias"
              /></span>
              <span v-if="!model.aliases.length">—</span>
            </td>
            <td v-if="config" class="access" data-label="访问范围">
              {{
                model.restricted == null
                  ? "未知"
                  : model.restricted
                    ? "指定用户"
                    : "项目授权"
              }}
            </td>
            <td class="policy">
              <span :class="['llm-badge', model.codingOnly ? 'warning' : '']">{{
                model.codingOnly ? "仅编码客户端" : "标准 Messages"
              }}</span>
            </td>
            <td class="actions">
              <span v-if="!model.allowed" class="llm-muted">未授权</span>
              <template v-else>
                <button
                  v-if="model.playground"
                  class="primary-action"
                  @click="$emit('use', model.id)"
                >
                  <VideoPlay />使用
                </button>
                <router-link :to="{ path: '/llm/guide', query: { model: model.id } }"
                  ><Reading />接入</router-link
                >
              </template>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="llm-empty">
        {{ models.length ? "没有匹配的模型" : "暂无已授权模型" }}
      </div>
      <footer v-if="visible.some((m) => m.aliases.length)" class="llm-foot">
        客户端别名指向同一行的实际模型。访问权限和用量统计均按实际模型计算。
      </footer>
    </div>
  </section>
</template>
<style scoped>
.supply {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  margin-top: 6px;
  gap: 6px;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.endpoint,
.endpoint strong,
.endpoint a,
.url,
.model-name,
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
}
.endpoint {
  justify-content: space-between;
  border: 1px solid color-mix(in srgb, var(--rv-primary) 16%, var(--rv-border));
  background: linear-gradient(
    110deg,
    var(--rv-primary-soft),
    color-mix(in srgb, var(--rv-primary-soft) 30%, var(--rv-surface))
  );
  border-radius: 10px;
  padding: 19px 22px;
  gap: 15px;
}
.endpoint strong {
  font-size: 15px;
  letter-spacing: -0.2px;
}
.endpoint strong svg {
  width: 20px;
  color: var(--rv-primary);
}
.endpoint a {
  font-size: 13px;
  white-space: nowrap;
  gap: 5px;
  font-weight: 600;
}
.endpoint a svg {
  width: 14px;
}
.url {
  margin-top: 10px;
  font-size: 13px;
  flex-wrap: wrap;
}
.url span,
.aliases,
.access {
  color: var(--rv-text-secondary);
}
.url code {
  user-select: all;
  overflow-wrap: anywhere;
}
.toolbar {
  justify-content: space-between;
  margin-bottom: 10px;
  flex-wrap: wrap;
}
.gateway-tabs span {
  display: inline-block;
  min-width: 19px;
  line-height: 19px;
  margin-left: 3px;
  background: var(--rv-bg);
  font-size: 12px;
  border-radius: 5px;
}
.gateway-tabs [aria-pressed="true"] span {
  background: var(--rv-primary-soft);
}
.model-name {
  gap: 4px;
  flex-wrap: wrap;
}
.model-name strong,
.model-name code {
  user-select: all;
  word-break: break-word;
}
.resource-table .actions a {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  vertical-align: middle;
  color: var(--rv-text-secondary);
  margin-left: 16px;
}
.actions a:hover {
  color: var(--rv-primary);
}
.policy,
.access {
  white-space: nowrap;
}
.catalog .resource-table td {
  height: 52px;
}
.catalog .resource-table th {
  border: 0;
}
@media (min-width: 921px) and (max-width: 1100px) {
  .catalog .resource-table :is(th, td) {
    padding-inline: 9px;
  }
  .catalog .resource-table td {
    height: 48px;
  }
}
@media (max-width: 920px) {
  .catalog .resource-table td {
    height: auto;
  }
  .catalog tr {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .catalog tr:first-child {
    border-top: 0;
  }
  .catalog td:first-child,
  .maker,
  .aliases,
  .access {
    grid-column: 1/-1;
  }
  .aliases,
  .maker,
  .access {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }
  .aliases:not(:has(code)) {
    display: none;
  }
  td[data-label]::before {
    content: attr(data-label);
    font-size: 12px;
    color: var(--rv-text-secondary);
  }
  .policy,
  .actions {
    margin-top: 4px;
  }
}
@media (max-width: 600px) {
  .endpoint {
    align-items: start;
    flex-direction: column;
    padding: 16px;
    gap: 10px;
  }
  .url {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 3px;
  }
  .url span {
    grid-column: 1/-1;
    font-size: 12px;
  }
  .toolbar {
    margin-bottom: 14px;
  }
}
</style>
