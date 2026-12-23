<script setup lang="ts">
import { computed } from "vue";
import { resourceLink } from "../pages";
import type { Inventory } from "./inventory";
import type { Directory } from "../supply/definitions";
import { coordinate } from "./inventory";
const props = defineProps<{ inventory: Inventory; directory: Directory }>();
const groups = computed(() => {
  const inv = props.inventory;
  const index = new Map<
    string,
    {
      host: string;
      id: string;
      models: string[];
      count?: number;
      samples: number;
      conflict: boolean;
      declared: boolean;
    }[]
  >();
  for (const p of inv.instances) {
    const d = inv.declarations.get(p.key);
    const channel = d?.apiProvider ?? p.apiProvider;
    const ref = channel
      ? inv.channels.get(coordinate(p.host, channel))?.declaration?.definitionId
      : undefined;
    const seen = new Set(
      p.workers
        .map((w) => w.workerProperties["llm.qualifiedApiProvider"])
        .filter((v): v is string => typeof v === "string" && !!v)
    );
    const conflict =
      p.routeConflict || seen.size > 1 || (!!ref && seen.size > 0 && !seen.has(ref));
    const id = conflict ? "" : (ref ?? [...seen][0] ?? "");
    if (!index.has(id)) index.set(id, []);
    index.get(id)!.push({
      host: p.host,
      id: p.id,
      models: d?.models ?? [...p.models],
      count: d?.maxParallel,
      samples: p.workers.filter(
        (w) => id && w.workerProperties["llm.qualifiedApiProvider"] === id
      ).length,
      declared: !!ref,
      conflict
    });
  }
  return [...index].map(([id, rows]) => ({
    id,
    rows,
    name: id ? (props.directory.apiProviders[id]?.displayName ?? id) : "尚未核对归属",
    hosts: new Set(rows.map((p) => p.host)).size,
    budget: rows.reduce((n, r) => n + (r.declared ? (r.count ?? 0) : 0), 0)
  }));
});
</script>
<template>
  <details class="channel-inventory">
    <summary>按全局 API 渠道核对 · 跨 Host</summary>
    <p>
      仅覆盖已取得的配置与 Worker
      样本。样本中的核验属性可能滞后，实际交付时会再次检查。未取得配置的账号不计入声明并发。
    </p>
    <section v-for="g in groups" :key="g.id">
      <header>
        <b>{{ g.name }}</b
        ><small
          >{{ g.hosts }} 台 Host · {{ g.rows.length }} 个账号<span v-if="g.id">
            · 声明并发 {{ g.budget }}</span
          ></small
        >
      </header>
      <div
        v-for="item in g.rows"
        :key="coordinate(item.host, item.id)"
        class="instance-row"
      >
        <router-link :to="resourceLink('instances', item.host, item.id)"
          >{{ item.host }} / {{ item.id }}</router-link
        >
        <span
          >{{ item.models.join("、") }} ·
          {{ item.count == null ? "容量未知" : item.count + " 并发" }}</span
        >
        <span>{{
          item.conflict
            ? "归属冲突"
            : item.samples
              ? "已观察核验属性 · " + item.samples + " 份"
              : "未观察到核验属性"
        }}</span>
      </div>
    </section>
  </details>
</template>
<style scoped>
.channel-inventory {
  margin: 12px 0;
  overflow-wrap: anywhere;
  font-size: 14px;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
section {
  padding-block: 12px;
  border-bottom: 1px solid var(--el-border-color);
}
header {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
}
.instance-row {
  display: grid;
  grid-template-columns: 1fr 1.35fr 1fr;
  gap: 8px;
  padding-top: 9px;
}
small,
p {
  color: var(--el-text-color-secondary);
}
@media (max-width: 700px) {
  .instance-row {
    grid-template-columns: 1fr;
    gap: 4px;
  }
}
</style>
