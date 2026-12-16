<script setup lang="ts">
import { computed, ref } from "vue";
import {
  ArrowDown,
  ArrowRight,
  Box,
  ChatLineRound,
  Connection,
  Link,
  Refresh,
  Warning
} from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import type { WorkerView } from "@/runtime-viewer/types";
import {
  bindingsRoute,
  declaredSources,
  resourceGroups,
  workerModels,
  workerRoute,
  type Observation
} from "../shared/observations";
import WorkerState from "../shared/WorkerState.vue";

const props = defineProps<{ catalog: ChatCatalog; data?: Observation }>();
defineEmits<{ use: [model: string] }>();
const open = ref<string | null>(props.catalog.defaultModel);
const base = window.location.origin + "/api/v1/llm";
const sample = computed(() => props.data?.sample);
const group = computed(() => props.data?.config?.workerGroupId);
const declared = computed(
  () => props.data?.config?.models.map((m) => m.modelId) ?? props.catalog.models
);
const cohort = computed(() =>
  props.data?.config && sample.value
    ? resourceGroups(
        declared.value,
        sample.value.workers,
        props.data.config.providerAffinity
      )
    : undefined
);
const count = (rows: WorkerView[] | undefined, axis: "network" | "scheduling") => {
  const source = props.data?.[axis];
  if (!rows || !source) return undefined;
  return rows.filter(
    (r) =>
      source.get(r.workerId)?.state === (axis === "network" ? "connected" : "recovery")
  ).length;
};
const bySource = ref(false);
const sources = computed(() => declaredSources(cohort.value?.unique ?? []));
const connected = computed(() => count(cohort.value?.unique, "network"));
const recovery = computed(() => count(cohort.value?.unique, "scheduling"));
const groups = computed(() => {
  const models = declared.value.map((id) => ({
    id,
    rows: cohort.value?.groups.get(id),
    other: false
  }));
  if (cohort.value?.other.length)
    models.push({ id: "", rows: cohort.value.other, other: true });
  return models;
});
function label(row: WorkerView, key: string) {
  const value = row.workerProperties[key];
  return typeof value === "string" && value ? value : "—";
}
</script>

<template>
  <section v-if="data" class="llm-metrics llm-panel" aria-label="模型资源概览">
    <div>
      <i><Box /></i
      ><span
        >已配置模型<strong>{{ declared.length }}</strong></span
      >
    </div>
    <div>
      <i class="mint"><Connection /></i
      ><span
        >样本已连接<strong
          >{{ connected ?? "—"
          }}<small v-if="sample"> / {{ cohort?.unique.length ?? "—" }}</small></strong
        ></span
      >
    </div>
    <div>
      <i class="amber"><Refresh /></i
      ><span
        >样本恢复中<strong>{{ recovery ?? "—" }}</strong></span
      >
    </div>
  </section>
  <div
    v-if="data && sample && (!sample.returnedCount || connected === 0)"
    class="llm-warning"
    role="status"
  >
    <Warning />
    <span
      >{{
        sample.returnedCount
          ? "本次样本中未观测到已连接的 Worker。"
          : "本次采样未返回可读的 Worker 记录。"
      }}模型目录仍可访问。</span
    >
    <router-link :to="{ path: '/llm', query: { view: 'scheduling' } }"
      >查看调度观测 →</router-link
    >
  </div>
  <section
    class="llm-panel llm-models"
    :class="{ consumer: !data }"
    aria-label="模型目录"
  >
    <div v-if="data" class="resource-toggle" role="group" aria-label="资源视角">
      <button type="button" :aria-pressed="!bySource" @click="bySource = false">
        按模型
      </button>
      <button type="button" :aria-pressed="bySource" @click="bySource = true">
        按 Host / Provider
      </button>
    </div>
    <template v-if="data && bySource">
      <p class="llm-foot">
        来源由 Worker 声明，同名分组不代表相同所有者。样本按 Worker ID
        去重，不能据此推算上游额度。<span
          v-if="sample && sample.sampledCount >= sample.sampleLimit"
          >已达采样上限。</span
        >
      </p>
      <div v-if="!sources.length" class="llm-empty">
        {{ data.loading ? "正在读取资源…" : "本次未观测到 Worker" }}
      </div>
      <details v-for="item in sources" :key="item.key" class="source-group">
        <summary>
          <span
            ><strong>{{ item.host }}</strong>
            <code v-if="item.provider">/ {{ item.provider }}</code>
            <span v-if="item.conflict" class="llm-badge warning">副本坐标冲突</span>
            <small>{{ [...item.models].join(" · ") || "模型声明未知" }}</small></span
          >
          <span
            >样本 <b>{{ item.rows.length }}</b></span
          >
          <span
            >已连接 <b>{{ count(item.rows, "network") ?? "—" }}</b></span
          >
          <span
            >恢复中 <b>{{ count(item.rows, "scheduling") ?? "—" }}</b></span
          >
        </summary>
        <div class="llm-scroll">
          <table class="llm-table">
            <thead>
              <tr>
                <th>副本</th>
                <th>Worker ID / 模型</th>
                <th>Adapter Network</th>
                <th>Kernel Scheduling</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in item.rows" :key="row.workerId">
                <td>
                  {{ item.provider ? label(row, "llm.replica") : "—" }}
                  <span
                    v-if="(item.replicas.get(label(row, 'llm.replica')) ?? 0) > 1"
                    class="llm-badge warning"
                    >冲突</span
                  >
                </td>
                <td>
                  <router-link
                    class="llm-id"
                    :to="workerRoute(row.workerGroupId, row.workerId)"
                    >{{ row.workerId }}</router-link
                  >
                  <small>{{
                    workerModels(row).join("、") || "声明缺失或格式无效"
                  }}</small>
                </td>
                <td>
                  <WorkerState :worker-id="row.workerId" :data="data" axis="network" />
                </td>
                <td>
                  <WorkerState
                    :worker-id="row.workerId"
                    :data="data"
                    axis="scheduling"
                  />
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>
    </template>
    <template v-else>
      <p v-if="data" class="llm-foot">
        同一 Worker 可支持多个模型，各组样本数不能相加。<span
          v-if="sample && sample.sampledCount >= sample.sampleLimit"
          >已达采样上限，仅显示部分观测。</span
        >
      </p>
      <div class="model-grid llm-columns">
        <span>模型</span>
        <template v-if="data"
          ><span>Worker 样本</span><span>已连接</span><span>恢复中</span></template
        >
        <span>操作</span>
      </div>
      <article v-for="item in groups" :key="item.id">
        <div class="model-grid model-row">
          <div class="model-name">
            <button
              v-if="data"
              class="llm-toggle"
              :aria-expanded="open === item.id"
              :aria-label="
                (open === item.id ? '收起' : '展开') + (item.id || '其他声明')
              "
              @click="open = open === item.id ? null : item.id"
            >
              <component :is="open === item.id ? ArrowDown : ArrowRight" />
            </button>
            <div>
              <strong>{{ item.id || "未准入或异常声明" }}</strong>
              <span
                v-if="!item.other"
                class="llm-badge"
                :class="catalog.models.includes(item.id) ? 'info' : 'warning'"
              >
                {{
                  !catalog.models.includes(item.id)
                    ? "未授权"
                    : catalog.playgroundModels.includes(item.id)
                      ? "可使用"
                      : "仅编码客户端"
                }}
              </span>
              <span v-if="item.id === catalog.defaultModel" class="llm-badge primary"
                >默认</span
              >
            </div>
          </div>
          <template v-if="data">
            <span class="model-stat" data-label="样本">{{
              item.rows?.length ?? "—"
            }}</span>
            <span class="model-stat" data-label="已连接">
              <b v-if="count(item.rows, 'network')" class="llm-dot"></b
              >{{ count(item.rows, "network") ?? "—" }}
            </span>
            <span class="model-stat" data-label="恢复中">{{
              count(item.rows, "scheduling") ?? "—"
            }}</span>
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
              v-if="catalog.playgroundModels.includes(item.id)"
              class="llm-button primary-action"
              @click="$emit('use', item.id)"
            >
              <ChatLineRound />使用
            </button>
          </div>
        </div>
        <details
          v-if="catalog.models.includes(item.id) && open === item.id"
          class="access"
        >
          <summary>接入示例 · Anthropic SDK / Claude Code</summary>
          <pre>
export ANTHROPIC_BASE_URL="{{ base }}"
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL="{{ item.id }}"
claude</pre
          >
          <pre v-if="catalog.playgroundModels.includes(item.id)">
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
          <div v-if="!item.rows?.length" class="llm-empty">
            {{
              !item.rows
                ? data.loading
                  ? "正在读取资源…"
                  : "资源未观测"
                : "本次样本中没有对应的 Worker"
            }}
          </div>
          <div v-else class="llm-scroll">
            <table class="llm-table">
              <thead>
                <tr>
                  <th>注册键 / Worker ID</th>
                  <th>Endpoint Manager</th>
                  <th>Adapter Network</th>
                  <th>Kernel Scheduling</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in item.rows" :key="row.workerId">
                  <td>
                    <code>{{ label(row, "clientWorkerKey") }}</code>
                    <router-link
                      class="llm-id"
                      :to="workerRoute(row.workerGroupId, row.workerId)"
                      >{{ row.workerId }}</router-link
                    >
                    <small
                      >支持模型 ·
                      {{ workerModels(row).join("、") || "声明缺失或格式无效" }}</small
                    >
                  </td>
                  <td>{{ row.endpointManagerId }}</td>
                  <td>
                    <WorkerState
                      :worker-id="row.workerId"
                      :data="data"
                      axis="network"
                    />
                  </td>
                  <td>
                    <WorkerState
                      :worker-id="row.workerId"
                      :data="data"
                      axis="scheduling"
                    />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <router-link
            v-if="item.id"
            class="llm-inline"
            :to="{ path: '/llm', query: { view: 'scheduling', model: item.id } }"
            >查看此模型的候选资源 <ArrowRight
          /></router-link>
        </div>
      </article>
    </template>
    <footer v-if="data" class="llm-foot">
      <span v-if="sample"
        >本次采样 {{ sample.sampledCount }} 条，返回
        {{ sample.returnedCount }} 条，不可读 {{ sample.unreadableCount }} 条。上限
        {{ sample.sampleLimit }}，按 Worker ID
        去重，模型分组可重叠，连接数不代表空闲槽位。</span
      >
      <div v-if="group" class="llm-tools">
        <router-link :to="workerRoute(group)"><Link />Worker Runtime</router-link>
        <router-link :to="bindingsRoute(group)">资源绑定 ↗</router-link>
      </div>
    </footer>
  </section>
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
.resource-toggle {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  margin: 14px 16px 0;
  background: var(--rv-bg);
  border-radius: 8px;
  border: 1px solid var(--rv-border);
}
.resource-toggle button {
  border: 0;
  color: var(--rv-text-secondary);
  background: transparent;
  border-radius: 5px;
  padding: 6px 12px;
  font: inherit;
  cursor: pointer;
}
.resource-toggle button[aria-pressed="true"] {
  background: var(--rv-surface);
  color: var(--rv-primary);
  font-weight: 600;
  box-shadow: 0 1px 3px #0001;
}
.source-group {
  border-top: 1px solid var(--rv-border);
}
.source-group summary {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) repeat(3, auto);
  align-items: center;
  gap: 16px;
  cursor: pointer;
  padding: 15px;
  font-size: 13px;
}
.source-group summary:before {
  content: "▸";
  color: var(--rv-text-secondary);
}
.source-group[open] summary:before {
  content: "▾";
}
.source-group summary:hover {
  background: var(--rv-bg);
}
.source-group summary span {
  overflow-wrap: anywhere;
}
.source-group small {
  display: block;
  margin-top: 5px;
  color: var(--rv-text-secondary);
  overflow-wrap: anywhere;
}
.source-group summary b {
  font-variant-numeric: tabular-nums;
}
@media (max-width: 800px) {
  .source-group summary {
    grid-template-columns: repeat(3, 1fr);
    gap: 8px;
  }
  .source-group summary span:first-child {
    grid-column: 2/-1;
  }
  .source-group summary:before {
    grid-column: 1;
    grid-row: 1;
  }
}
</style>
