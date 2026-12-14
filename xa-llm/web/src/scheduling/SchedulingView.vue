<script setup lang="ts">
import { computed } from "vue";
import { useRouter, useRoute } from "vue-router";
import { Clock, VideoPause, CircleCheck } from "@element-plus/icons-vue";
import {
  clock,
  modelBuckets,
  targetText,
  workerRoute,
  type Configuration,
  type Observation
} from "../shared/observations";
import WorkerState from "../shared/WorkerState.vue";

const props = defineProps<{ config: Configuration; data: Observation }>();
const route = useRoute(),
  router = useRouter();
const model = computed(
  () =>
    props.config.models.find((m) => m.modelId === route.query.model) ??
    props.config.models[0]!
);
const pool = computed(() => props.data.pool);
const buckets = computed(() =>
  pool.value ? modelBuckets(pool.value, model.value) : []
);
const stock = computed(() =>
  buckets.value.length
    ? buckets.value.reduce(
        (sum, b) => ({
          readyEntries: sum.readyEntries + b.readyEntries,
          deferredEntries: sum.deferredEntries + b.deferredEntries,
          expiredPendingEntries: sum.expiredPendingEntries + b.expiredPendingEntries
        }),
        { readyEntries: 0, deferredEntries: 0, expiredPendingEntries: 0 }
      )
    : undefined
);
const candidates = computed(() => {
  const keys = new Set(buckets.value.map((b) => b.bucketKey));
  return pool.value?.samples.filter((row) => keys.has(row.bucketKey));
});
function choose(event: Event) {
  void router.push({
    path: "/llm",
    query: { view: "scheduling", model: (event.target as HTMLSelectElement).value }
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
      <div>
        <dt>目标 Bucket</dt>
        <dd>
          <code v-for="bucket in buckets" :key="bucket.bucketKey"
            >{{ bucket.bucketKey }} </code
          ><span v-if="!buckets.length">未观测</span>
        </dd>
      </div>
      <div>
        <dt>Refill Target</dt>
        <dd>{{ model.refillCount }}</dd>
      </div>
    </dl>
  </section>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>Matching 候选</h2>
      <router-link
        :to="{
          path: '/runtime/workers',
          query: { view: 'pools', group: config.workerGroupId, pool: config.poolName }
        }"
        >Pool 观测 ↗</router-link
      >
    </header>
    <p v-if="pool" class="llm-foot">
      匹配到 {{ buckets.length }} 个已观测 Bucket，库存可由多个模型共享。<span
        v-if="pool.bucketsTruncated || pool.samplesTruncated"
        >观测已截断，仅汇总返回的 Bucket 和样本。</span
      >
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
      {{
        !pool
          ? data.loading
            ? "正在读取候选池…"
            : "候选池未观测"
          : !stock
            ? "本次未观测到该模型对应的 Bucket"
            : "本次采样未返回该模型的候选条目"
      }}
    </div>
    <div v-else class="llm-scroll">
      <table class="llm-table">
        <thead>
          <tr>
            <th>Worker ID / Bucket</th>
            <th>候选状态</th>
            <th>准入时间</th>
            <th>剩余 TTL</th>
            <th>Network</th>
            <th>Scheduling</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in candidates" :key="index">
            <td>
              <router-link
                class="llm-id"
                :to="workerRoute(config.workerGroupId, row.workerId)"
                >{{ row.workerId }}</router-link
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
              <WorkerState :worker-id="row.workerId" :data="data" axis="network" />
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
