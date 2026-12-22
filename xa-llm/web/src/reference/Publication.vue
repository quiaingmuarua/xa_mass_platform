<script setup lang="ts">
import { computed, ref } from "vue";
const props = defineProps<{ ids: string[]; maker?: string; coding?: boolean }>();
const coding = ref(props.coding ?? true);
const snippet = computed(() =>
  props.ids
    .map(
      (id) =>
        "- id: " +
        JSON.stringify(id) +
        (props.maker ? "\n  model-provider: " + JSON.stringify(props.maker) : "") +
        "\n  coding-only: " +
        coding.value +
        "\n  allowed-user-ids: []"
    )
    .join("\n")
);
</script>
<template>
  <details v-if="ids.length" class="publication">
    <summary>查看上架条件 · {{ ids.length }} 个型号</summary>
    <p>
      将所需条目合并到启动配置
      xa.mass.scenarios.llm.models。保留已有型号、别名及权限，核对资源用途后再部署。
    </p>
    <label
      ><input
        v-model="coding"
        type="checkbox"
        :disabled="props.coding === true"
      />仅编码</label
    >
    <pre>{{ snippet }}</pre>
    <small
      >空名单拒绝所有用户，请部署者明确填写获准的用户
      ID。个人消费还需要有效分组及渠道。</small
    >
  </details>
</template>
<style scoped>
.publication {
  margin: 8px 0;
  color: var(--rv-text-secondary);
  font-size: 13px;
  line-height: 1.7;
  overflow-wrap: anywhere;
}
.publication summary {
  cursor: pointer;
  color: var(--rv-primary);
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px;
  background: var(--rv-bg);
}
</style>
