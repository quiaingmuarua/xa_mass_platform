<script setup lang="ts">
import { computed } from "vue";
import TaskLifecycle from "./TaskLifecycle.vue";
import { Lock } from "@element-plus/icons-vue";
import type { ChatCatalog } from "../chat/source";
import {
  alignment,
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
function inputSize(bytes: number) {
  return bytes % 1048576 === 0
    ? `${bytes / 1048576} MiB`
    : `${bytes.toLocaleString()} 字节`;
}
</script>
<template>
  <TaskLifecycle :snapshot="config.lifecycle" />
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
        <dd>模型精确匹配 · Messages</dd>
      </div>
      <div>
        <dt>默认模型</dt>
        <dd>{{ config.defaultModel }}</dd>
      </div>
    </dl>
    <p class="llm-foot">
      调度按实际模型 ID 匹配，同一 ID
      下的实例可能互相借用。请确认用途、数据处理和授权条件兼容，条件不同时应分别声明实际模型
      ID。
    </p>
    <div class="llm-scroll">
      <table class="llm-table">
        <thead>
          <tr>
            <th>模型 ID</th>
            <th>模型厂商</th>
            <th>入口别名</th>
            <th>查询函数</th>
            <th>目标条件</th>
            <th>本账号访问</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="m in config.models" :key="m.modelId">
            <td>{{ m.modelId }}</td>
            <td>{{ m.modelProvider ?? "—" }}</td>
            <td>{{ m.aliases?.join("、") || "—" }}</td>
            <td>{{ m.queryFunction }}</td>
            <td>{{ targetText(m) }}</td>
            <td>
              {{
                !m.allowed
                  ? "无权限"
                  : m.codingOnly
                    ? "仅编码客户端"
                    : m.restricted
                      ? "已授权"
                      : "项目授权"
              }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <footer class="llm-foot">
      Provider 亲和{{ config.providerAffinity ? "已启用" : "未启用" }} · 单次输入上限
      {{ inputSize(config.maxRequestBytes) }} · 在途输入预算
      {{ inputSize(config.maxInflightInputBytes) }} · 实例会话上限
      {{ config.maxActiveSessions }}（JSON 与 SSE 共享） · 全池共享补给目标
      {{ config.candidateCount }} · 执行租约
      {{ config.executionLeaseMillis / 1000 }} 秒。候选数量不代表空闲执行容量。
    </footer>
  </section>
  <section class="llm-panel">
    <header class="llm-section">
      <h2>平台绑定核对</h2>
      <a
        :href="
          '/runtime/workers?view=bindings&group=' +
          encodeURIComponent(config.workerGroupId)
        "
        >查看资源绑定 ↗</a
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
