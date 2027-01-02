<script setup lang="ts">
import { nativeName } from "../shared/protocols";
import { authenticationLabel } from "./summary";
import type { AccountTarget } from "./managed";
defineProps<{ targets: AccountTarget[]; compact?: boolean }>();
</script>
<template>
  <div class="account-targets">
    <section v-for="t in targets" :key="t.protocol">
      <div>
        <b>{{ nativeName(t.protocol) }}</b>
        <span
          >{{ authenticationLabel(t.authentication)
          }}{{ t.authentication === "none" ? "" : " 认证" }}</span
        >
      </div>
      <code>{{ t.endpoint || "待确认地址" }}</code>
      <small v-if="t.endpoint.startsWith('http://')" class="llm-warning">
        HTTP 会明文传输{{ t.authentication === "none" ? "" : "凭据和" }}模型输入。
      </small>
      <details v-if="!compact">
        <summary>型号映射 · {{ Object.keys(t.modelMapping).length }}</summary>
        <code v-for="(up, id) in t.modelMapping" :key="id">{{ id }} → {{ up }}</code>
      </details>
    </section>
  </div>
</template>
<style scoped>
.account-targets {
  display: grid;
  gap: 8px;
  min-width: 0;
  overflow-wrap: anywhere;
}
section {
  border-inline-start: 2px solid var(--rv-primary);
  padding: 3px 12px;
  display: grid;
  gap: 4px;
  min-width: 0;
}
section > div {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
code,
span,
summary {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
summary {
  cursor: pointer;
}
code {
  display: block;
  white-space: normal;
}
</style>
