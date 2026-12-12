<script setup lang="ts">
import { computed } from "vue";
import { Lock } from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import {
  alignment,
  bindingsRoute,
  targetText,
  type Configuration,
  type Observation
} from "../shared/observations";

const props = defineProps<{
  config: Configuration;
  data: Observation;
  catalog: ChatCatalog;
}>();
const checks = computed(() =>
  alignment(props.config, props.catalog.models, props.data.bindings)
);
const dimensions = computed(
  () =>
    props.data.bindings?.targetPools.find((p) => p.poolName === props.config.poolName)
      ?.dimensions
);
</script>
<template>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>应用声明</h2>
      <span class="llm-inline llm-muted"><Lock />只读</span>
    </header>
    <dl class="llm-facts">
      <div>
        <dt>Project</dt>
        <dd>{{ config.projectId }}</dd>
      </div>
      <div>
        <dt>工作模式</dt>
        <dd>
          {{ config.mode === "reference" ? "模型精确匹配" : "单模型 · Any Pool" }}
        </dd>
      </div>
      <div>
        <dt>默认模型</dt>
        <dd>{{ catalog.defaultModel }}</dd>
      </div>
    </dl>
    <div class="llm-scroll">
      <table class="llm-table">
        <thead>
          <tr>
            <th>模型 ID</th>
            <th>查询函数</th>
            <th>目标条件</th>
            <th>Refill Target</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="m in config.models" :key="m.modelId">
            <td>{{ m.modelId }}</td>
            <td>{{ m.queryFunction }}</td>
            <td>{{ targetText(m) }}</td>
            <td>{{ m.refillCount }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <footer class="llm-foot">
      Refill Target 是应用声明的候选补充目标，不能用来推算模型并行容量。
    </footer>
  </section>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>平台绑定核对</h2>
      <router-link :to="bindingsRoute(config.workerGroupId)"
        >查看资源绑定 ↗</router-link
      >
    </header>
    <div v-for="check in checks" :key="check.label" class="llm-check">
      <span>{{ check.label }}</span
      ><code>{{ check.value }}</code>
      <span
        class="llm-badge"
        :class="check.ok === undefined ? 'info' : check.ok ? 'success' : 'warning'"
        >{{ check.ok === undefined ? "未观测" : check.ok ? "一致" : "不一致" }}</span
      >
    </div>
    <footer v-if="data.bindings" class="llm-foot">
      <span>已启用的 Pool · {{ data.bindings.matching.pools.join("、") || "无" }}</span>
      <span
        >查询函数 ·
        {{
          data.bindings.matching.functions.map((f) => f.name).join("、") || "无"
        }}</span
      >
      <span v-for="d in dimensions" :key="d.name"
        >{{ d.name }} ← {{ d.source }} · {{ d.propertyKey }} ·
        {{ d.required ? "必填" : "可选" }}</span
      >
    </footer>
  </section>
</template>
