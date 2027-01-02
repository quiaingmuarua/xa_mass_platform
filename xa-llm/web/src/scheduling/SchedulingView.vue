<script setup lang="ts">
import { textDimensions } from "../shared/protocols";
import { computed } from "vue";
import { useRouter, useRoute } from "vue-router";
import { Clock, VideoPause, CircleCheck } from "@element-plus/icons-vue";
import {
  clock,
  deliverySource,
  modelBuckets,
  parseModels,
  targetText,
  type Configuration,
  type Observation
} from "../shared/observations";
import WorkerState from "../shared/WorkerState.vue";

const props = defineProps<{
  config: Configuration;
  data: Observation;
  canViewDimensions: boolean;
}>();
const route = useRoute(),
  router = useRouter();
const model = computed(
  () =>
    props.config.models.find((m) => m.modelId === route.query.model) ??
    props.config.models[0]!
);
const sources = computed(
  () => new Map(props.data.sample?.workers.map((w) => [w.workerId, deliverySource(w)]))
);
const pool = computed(() => props.data.pool);
const buckets = computed(() =>
  props.canViewDimensions && pool.value ? modelBuckets(pool.value, model.value) : []
);
const stock = computed(() => {
  if (!props.canViewDimensions || pool.value?.summary.totalEntries === 0)
    return pool.value?.summary;
  return buckets.value.length
    ? buckets.value.reduce(
        (sum, b) => ({
          readyEntries: sum.readyEntries + b.readyEntries,
          deferredEntries: sum.deferredEntries + b.deferredEntries,
          expiredPendingEntries: sum.expiredPendingEntries + b.expiredPendingEntries
        }),
        { readyEntries: 0, deferredEntries: 0, expiredPendingEntries: 0 }
      )
    : undefined;
});
const protocolReady = computed(() =>
  textDimensions.flatMap(({ name, dimension }) => {
    const visible = buckets.value.filter((b) =>
      parseModels(b.dimensions[dimension]).includes(model.value.modelId)
    );
    return visible.length
      ? [name + " " + visible.reduce((n, b) => n + b.readyEntries, 0)]
      : [];
  })
);
const candidates = computed(() => {
  if (!props.canViewDimensions) return pool.value?.samples;
  const keys = new Set(buckets.value.map((b) => b.bucketKey));
  return pool.value?.samples.filter((row) => keys.has(row.bucketKey));
});
const emptyMessage = computed(() => {
  if (!pool.value) return props.data.loading ? "正在读取候选池…" : "候选池未观测";
  if (pool.value.summary.totalEntries === 0) return "当前候选池为空";
  if (!props.canViewDimensions) return "本次采样未返回候选条目";
  return stock.value
    ? "本次采样未返回该模型的候选条目"
    : "本次未观测到该模型对应的 Bucket";
});
function choose(event: Event) {
  void router.push({
    path: "/llm/scheduling",
    query: { model: (event.target as HTMLSelectElement).value }
  });
}
</script>
<template>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>资源需求</h2>
      <select aria-label="观测模型" :value="model.modelId" @change="choose">
        <option
          v-for="choice in config.models"
          :key="choice.modelId"
          :value="choice.modelId"
        >
          {{ choice.modelId }}
        </option>
      </select>
    </header>
    <dl class="llm-facts">
      <div>
        <dt>Worker Group</dt>
        <dd>{{ config.workerGroupId }}</dd>
      </div>
      <div>
        <dt>查询函数</dt>
        <dd>{{ model.queryFunction }}</dd>
      </div>
      <div>
        <dt>目标条件</dt>
        <dd>{{ targetText(model) }}</dd>
      </div>
      <div>
        <dt>候选池</dt>
        <dd>{{ config.poolName }}</dd>
      </div>
      <div v-if="canViewDimensions">
        <dt>目标 Bucket</dt>
        <dd>
          <code v-for="bucket in buckets" :key="bucket.bucketKey"
            >{{ bucket.bucketKey }} </code
          ><span v-if="!buckets.length">未观测</span>
        </dd>
      </div>
      <div>
        <dt>全池共享补给目标</dt>
        <dd>{{ config.candidateCount }}</dd>
      </div>
    </dl>
  </section>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>{{ canViewDimensions ? "Matching 候选" : "全池候选" }}</h2>
      <a
        :href="
          '/runtime/workers?view=pools&group=' +
          encodeURIComponent(config.workerGroupId) +
          '&pool=' +
          encodeURIComponent(config.poolName)
        "
        >Pool 观测 ↗</a
      >
    </header>
    <p v-if="pool" class="llm-foot">
      <template v-if="canViewDimensions"
        >匹配到 {{ buckets.length }} 个已观测 Bucket，库存可由多个模型共享。</template
      >
      <template v-else
        >当前权限无法按模型区分候选。下方显示全池库存和抽样结果。</template
      >
      <span v-if="pool.bucketsTruncated || pool.samplesTruncated">{{
        canViewDimensions
          ? "观测已截断，仅汇总返回的 Bucket 和样本。"
          : "明细已截断，库存取全池汇总。"
      }}</span>
    </p>
    <p v-if="protocolReady.length" class="llm-foot">
      已观测的协议维度覆盖 Ready 候选 ·
      {{ protocolReady.join(" · ") }}。同一候选可重复覆盖，实际执行还需匹配授权渠道。
    </p>
    <div class="llm-metrics compact">
      <div>
        <i class="mint"><CircleCheck /></i
        ><span
          >Ready<strong>{{ stock?.readyEntries ?? "—" }}</strong></span
        >
      </div>
      <div>
        <i><VideoPause /></i
        ><span
          >Deferred<strong>{{ stock?.deferredEntries ?? "—" }}</strong></span
        >
      </div>
      <div>
        <i class="amber"><Clock /></i
        ><span
          >Expired Pending<strong>{{
            stock?.expiredPendingEntries ?? "—"
          }}</strong></span
        >
      </div>
    </div>
    <div v-if="!candidates?.length" class="llm-empty">
      {{ emptyMessage }}
    </div>
    <div v-else class="llm-scroll">
      <table class="llm-table">
        <thead>
          <tr>
            <th>Worker ID / Bucket</th>
            <th>候选状态</th>
            <th>准入时间</th>
            <th>剩余 TTL</th>
            <th>来源 / 网络</th>
            <th>Scheduling</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in candidates" :key="index">
            <td>
              <code class="llm-id">{{ row.workerId }}</code
              ><small>{{ row.bucketKey }}</small>
            </td>
            <td>
              <span
                class="llm-badge"
                :class="
                  row.expiredPending ? 'warning' : row.ready ? 'success' : 'primary'
                "
                >{{
                  row.expiredPending
                    ? "Expired Pending"
                    : row.ready
                      ? "Ready"
                      : "Deferred"
                }}</span
              >
              <small v-if="!row.ready && row.availableAt"
                >可用 {{ clock(row.availableAt) }}</small
              >
            </td>
            <td :title="row.admittedAt">{{ clock(row.admittedAt) }}</td>
            <td>{{ row.ttlRemainingMillis.toLocaleString() }} ms</td>
            <td>
              <template v-if="sources.get(row.workerId) === '内置'">
                <span class="llm-badge primary">内置</span><small>网络不适用</small>
              </template>
              <template v-else>
                <small>{{ sources.get(row.workerId) ?? "来源未观测" }}</small>
                <WorkerState :worker-id="row.workerId" :data="data" axis="network" />
              </template>
            </td>
            <td>
              <WorkerState :worker-id="row.workerId" :data="data" axis="scheduling" />
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <footer v-if="pool" class="llm-foot">
      <span
        >{{ pool.processLocal ? "当前进程的候选池" : "候选池" }} ·
        {{ clock(pool.observedAt) }} · Bucket {{ pool.buckets.length }} 个{{
          pool.bucketsTruncated ? "（已截断）" : ""
        }}
        · 全池样本 {{ pool.samples.length }} 条{{
          pool.samplesTruncated ? "（已截断）" : ""
        }}</span
      >
      <span
        >候选可重复，不能据此判定执行资格或空闲容量。连接与调度取自独立的 Worker
        样本。</span
      >
    </footer>
  </section>
</template>
