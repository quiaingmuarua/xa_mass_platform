<script setup lang="ts">
import { ElPopover } from "element-plus";
import "element-plus/es/components/popover/style/css";
import { ArrowDown } from "@element-plus/icons-vue";
const revision = __FRONTEND_REVISION__;
const mock = import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock";
const local = import.meta.env.DEV;
</script>

<template>
  <ElPopover trigger="click" placement="bottom-end" :width="240">
    <template #reference>
      <button type="button" class="build-trigger" title="查看前端版本及数据来源">
        <slot /><ArrowDown aria-hidden="true" />
      </button>
    </template>
    <dl class="build-facts">
      <dt>前端版本</dt>
      <dd>{{ local ? "开发预览" : mock ? "演示构建" : "Runtime 构建" }}</dd>
      <dt>Git 提交</dt>
      <dd>
        <code>{{ revision }}</code>
      </dd>
      <dt>数据来源</dt>
      <dd>{{ mock ? "模拟数据" : "Runtime API" }}</dd>
      <slot name="details" />
    </dl>
    <small v-if="local">开发预览可能包含未提交修改。</small>
  </ElPopover>
</template>

<style scoped>
button.build-trigger,
.gateway-bar button.build-trigger {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: inherit;
  font: inherit;
  border: 0;
  width: auto;
  background: transparent;
  padding: 0;
  cursor: pointer;
}
.build-trigger > svg,
.gateway-bar .build-trigger > svg {
  width: 12px;
  height: 12px;
}
.build-facts {
  display: grid;
  grid-template-columns: 1fr auto;
  margin: 0;
  gap: 8px;
  font-size: 13px;
}
.build-facts dd {
  margin: 0;
  text-align: right;
  color: var(--rv-text);
}
.build-facts + small {
  display: block;
  margin-top: 10px;
  color: var(--rv-text-secondary);
}
</style>
