<script setup lang="ts">
import { computed } from "vue";
import { ArrowDown, ArrowRight, ChatLineRound } from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import {
  observedCount,
  type Observation,
  type ResourceGroups,
  type ProviderView
} from "../shared/observations";
import WorkerSamples from "./WorkerSamples.vue";

const props = defineProps<{
  catalog: ChatCatalog;
  data?: Observation;
  cohort?: ResourceGroups;
  declared: string[];
  filter: string;
}>();
const open = defineModel<string | null>("open", { required: true });
defineEmits<{ use: [model: string]; provider: [provider: ProviderView] }>();
const base = window.location.origin + "/api/v1/llm";
const allowed = computed(() => new Set(props.catalog.models));
const playground = computed(() => new Set(props.catalog.playgroundModels));
const summaries = computed(() => {
  const groups = props.cohort;
  const ids = [...props.declared, ...(groups?.unknownModels ?? [])];
  return ids.map((id) => {
    const supply = groups?.byModel.get(id);
    const rows = groups ? (supply?.workers ?? []) : undefined;
    return {
      id,
      supply,
      rows,
      other: groups?.unknownModels.has(id),
      connected: props.data && rows && observedCount(props.data, rows, "network"),
      recovery: props.data && rows && observedCount(props.data, rows, "scheduling")
    };
  });
});
const models = computed(() =>
  summaries.value.filter(
    (item) =>
      !props.filter ||
      item.id.toLowerCase().includes(props.filter) ||
      [...(item.supply?.providers.keys() ?? [])].some((p) =>
        [p.hostKey, p.providerId].some((v) => v.toLowerCase().includes(props.filter))
      )
  )
);
</script>
<template>
  <div class="model-grid llm-columns">
    <span>模型</span>
    <template v-if="data"
      ><span>Worker 样本</span><span>已连接</span><span>恢复中</span></template
    >
    <span>操作</span>
  </div>
  <article v-for="item in models" :key="item.id">
    <div class="model-grid model-row">
      <div class="model-name">
        <button
          v-if="data"
          class="llm-toggle"
          :aria-expanded="open === item.id"
          :aria-label="(open === item.id ? '收起' : '展开') + item.id"
          @click="open = open === item.id ? null : item.id"
        >
          <component :is="open === item.id ? ArrowDown : ArrowRight" />
        </button>
        <div>
          <strong>{{ item.id }}</strong>
          <span v-if="item.other" class="llm-badge warning">未准入</span>
          <span
            v-else
            class="llm-badge"
            :class="allowed.has(item.id) ? 'info' : 'warning'"
          >
            {{
              !allowed.has(item.id)
                ? "未授权"
                : playground.has(item.id)
                  ? "已授权"
                  : "仅编码客户端"
            }}
          </span>
          <span v-if="item.id === catalog.defaultModel" class="llm-badge primary"
            >默认</span
          >
          <span v-if="item.rows?.length === 0" class="llm-badge warning"
            >未观测到供给</span
          >
        </div>
      </div>
      <template v-if="data">
        <span class="model-stat" data-label="样本">{{ item.rows?.length ?? "—" }}</span>
        <span class="model-stat" data-label="已连接">
          <b v-if="item.connected" class="llm-dot"></b>{{ item.connected ?? "—" }}
        </span>
        <span class="model-stat" data-label="恢复中">{{ item.recovery ?? "—" }}</span>
      </template>
      <div class="llm-tools">
        <button
          class="llm-text"
          :aria-expanded="open === item.id"
          @click="open = open === item.id ? null : item.id"
        >
          {{ open === item.id ? "收起" : "详情" }}
        </button>
        <button
          v-if="playground.has(item.id)"
          class="llm-button primary-action"
          @click="$emit('use', item.id)"
        >
          <ChatLineRound />使用
        </button>
      </div>
    </div>
    <details v-if="allowed.has(item.id) && open === item.id" class="access">
      <summary>接入示例 · Anthropic SDK / Claude Code</summary>
      <pre>
export ANTHROPIC_BASE_URL="{{ base }}"
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL="{{ item.id }}"
claude</pre
      >
      <pre v-if="playground.has(item.id)">
import anthropic, os
client = anthropic.Anthropic(base_url=os.environ["ANTHROPIC_BASE_URL"],
    auth_token=os.environ["ANTHROPIC_AUTH_TOKEN"])
reply = client.messages.create(model="{{ item.id }}", max_tokens=128,
    messages=[{"role": "user", "content": "你好"}])
print(reply.content)</pre
      >
      <small
        >仅使用获授权的消费密钥。Claude Code
        需要上游支持工具调用并允许该客户端使用。</small
      >
    </details>
    <div v-if="data && open === item.id" class="model-detail">
      <div v-if="!item.supply || !cohort" class="llm-empty">
        {{
          cohort
            ? "本次样本中没有对应的 Worker"
            : data.loading
              ? "正在读取资源…"
              : "资源未观测"
        }}
      </div>
      <template v-else>
        <div class="supply-summary">
          <span>{{ item.supply.providers.size }} 个观测 Provider</span>
          <span v-if="item.supply.shared"
            >{{ item.supply.shared }} 个 Worker 还支持其他模型，容量共享</span
          >
        </div>
        <div v-if="item.supply.providers.size" class="llm-scroll">
          <table class="llm-table supply">
            <thead>
              <tr>
                <th>Host</th>
                <th>Provider</th>
                <th>Worker 样本</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="[provider, n] in item.supply.providers"
                :key="JSON.stringify([provider.hostKey, provider.providerId])"
              >
                <td>{{ provider.hostKey }}</td>
                <td>
                  <button class="llm-text" @click="$emit('provider', provider)">
                    {{ provider.providerId }} <ArrowRight />
                  </button>
                </td>
                <td>{{ n }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <template v-if="item.supply.unassigned.length">
          <p class="llm-muted">
            缺少 Host 或 Provider 声明{{
              data.config?.providerAffinity ? "，不满足亲和部署的必要维度" : ""
            }}
          </p>
          <WorkerSamples
            :data="data"
            :workers="item.supply.unassigned"
            :groups="cohort"
          />
        </template>
      </template>
      <router-link
        v-if="!item.other"
        class="llm-inline"
        :to="{ path: '/llm', query: { view: 'scheduling', model: item.id } }"
        >查看此模型的候选资源 <ArrowRight
      /></router-link>
    </div>
  </article>
  <div v-if="!models.length" class="llm-empty">没有匹配的模型</div>
</template>
<style scoped>
.access {
  margin: 0 16px 12px;
  font-size: 13px;
}
.access summary {
  cursor: pointer;
  color: var(--rv-primary);
}
.access pre {
  overflow: auto;
  padding: 12px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 6px;
}

.supply-summary {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.supply-summary,
.model-detail p {
  padding: 12px 16px;
  font-size: 13px;
  margin: 0;
}
.supply td {
  width: 40%;
  overflow-wrap: anywhere;
}
.supply td:first-child {
  min-width: 85px;
}
.supply :is(td, th):last-child {
  width: 20%;
  text-align: right;
}
.supply button {
  overflow-wrap: anywhere;
  text-align: left;
}
.supply svg {
  width: 12px;
  vertical-align: middle;
}
.model-name strong {
  user-select: all;
}

@media (max-width: 500px) {
  .consumer .model-row .llm-text {
    display: inline;
  }
  .consumer .model-name {
    padding-right: 102px;
  }
}
</style>
