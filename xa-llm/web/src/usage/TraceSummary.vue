<script setup lang="ts">
import { computed, ref } from "vue";
import {
  type Call,
  duration,
  percent,
  providerIdentity,
  unassigned as missingProvider
} from "./usage";
import { recentMetrics, speedLabel } from "./metrics";

const props = defineProps<{ rows: Call[] }>();
defineEmits<{ inspect: [id: string] }>();
const expanded = ref(false);
const sample = computed(() => {
  const groups = new Map<string, Call[]>();
  let bound = 0,
    verified = 0,
    written = 0;
  for (const row of props.rows) {
    if (row.workerId) bound++;
    if (row.receiptVerified) verified++;
    if (row.terminalWritten) written++;
    const id = row.provider && providerIdentity(row.provider) ? row.provider : "";
    const group = groups.get(id);
    if (group) group.push(row);
    else groups.set(id, [row]);
  }
  const unassigned = groups.get("")?.length ?? 0;
  return {
    bound,
    verified,
    written,
    groups,
    unassigned,
    count: groups.size - (unassigned ? 1 : 0)
  };
});
const comparison = computed(() =>
  [...sample.value.groups]
    .map(([id, rows]) => ({
      id,
      ...recentMetrics(rows)
    }))
    .sort((a, b) => Number(!a.id) - Number(!b.id) || b.total - a.total)
);
</script>
<template>
  <section class="trace-summary" aria-label="调用追踪统计">
    <div class="summary-row">
      <strong>匹配 {{ rows.length }} 次</strong>
      <span
        >绑定 Worker <b>{{ sample.bound }}</b></span
      >
      <span
        >回执已核验 <b>{{ sample.verified }}</b></span
      >
      <span
        >终态已写出 <b>{{ sample.written }}</b></span
      >
      <span v-if="sample.unassigned"
        >未归属实例 <b>{{ sample.unassigned }}</b></span
      >
      <button
        v-if="sample.count"
        :aria-expanded="expanded"
        @click="expanded = !expanded"
      >
        {{ expanded ? "收起对比" : "按 Provider 对比" }} · {{ sample.count }} 个实例
      </button>
    </div>
    <template v-if="expanded && rows.length">
      <p>
        按实际 Host
        与实例分组，点实例查看对应调用。首字延迟取成功流式正文，速度含等待，缓存按完整输入
        Token 加权。括号内为有效样本数。
      </p>
      <div class="comparison">
        <table aria-label="Provider 对比">
          <thead>
            <tr>
              <th>Host / Provider</th>
              <th>成功 / 调用</th>
              <th>成功率</th>
              <th>首字 P90</th>
              <th>速度 P50 · tok/s</th>
              <th>缓存读取率</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in comparison" :key="item.id">
              <td>
                <button @click="$emit('inspect', item.id || missingProvider)">
                  {{ item.id || "未归属实例" }}
                </button>
              </td>
              <td>{{ item.completed }} / {{ item.total }}</td>
              <td>{{ percent(item.success) }}</td>
              <td>
                {{ duration(item.p90) }} <small>({{ item.textSamples }})</small>
              </td>
              <td>
                {{ speedLabel(item.median) }} <small>({{ item.speedSamples }})</small>
              </td>
              <td>
                {{ percent(item.cacheRatio) }} <small>({{ item.cacheSamples }})</small>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>
<style scoped>
.trace-summary {
  font-size: 13px;
  color: var(--rv-text-secondary);
  font-variant-numeric: tabular-nums;
  padding: 14px var(--gutter);
  border-top: 1px solid var(--rv-border);
}
.summary-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 20px;
  align-items: center;
}
strong,
b,
td {
  color: var(--rv-text);
}
b {
  margin-left: 4px;
}
button {
  border: none;
  background: none;
  padding: 0;
  color: var(--rv-primary);
  font: inherit;
  cursor: pointer;
}
button:hover {
  text-decoration: underline;
}
.summary-row button {
  margin-left: auto;
}
.comparison {
  max-height: 290px;
  overflow: auto;
}
table {
  width: 100%;
  border-spacing: 0;
  text-align: right;
  white-space: nowrap;
}
th,
td {
  padding: 10px 8px;
  border-bottom: 1px solid var(--rv-border);
}
th {
  text-align: right;
  font-weight: 500;
  position: sticky;
  top: 0;
  background: var(--rv-surface-raised);
}
td:first-child,
th:first-child {
  text-align: left;
  padding-left: 0;
}
small {
  color: var(--rv-text-secondary);
}
p {
  font-size: 12px;
  line-height: 1.6;
}
</style>
