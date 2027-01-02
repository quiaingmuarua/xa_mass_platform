<script setup lang="ts">
import { consumptionGroupsKey } from "./context";
import { inject, onBeforeUnmount, shallowRef, watch } from "vue";
import { ElPopover } from "element-plus";
import "element-plus/es/components/popover/style/css";
import { z } from "zod";
import { accessReasons, useWorkspaceApi } from "./api";
const props = defineProps<{ base: string; epoch: number; page: string }>();
const fixed = inject(consumptionGroupsKey, false);
const amount = z.string().regex(/^-?\d+(\.\d{1,16})?$/);
const schema = z.object({
  balance: z.object({
    availablePoints: amount.nullish(),
    pendingPoints: amount,
    heldPoints: amount.optional(),
    settledPoints: amount,
    reconciling: z.boolean()
  }),
  chargeCredits: z.boolean(),
  maxConcurrentCalls: z.number(),
  activeCalls: z.number(),
  settlementStatus: z.string(),
  settlementReason: z.string().nullish()
});
const value = shallowRef<z.infer<typeof schema>>();
const { request } = useWorkspaceApi();
let controller: AbortController | undefined;
let timer: ReturnType<typeof setTimeout> | undefined;
async function load() {
  controller?.abort();
  const current = new AbortController();
  controller = current;
  try {
    const data = schema.parse(await request(props.base, current.signal, "/credits"));
    if (!current.signal.aborted) value.value = data;
  } catch {
    if (!current.signal.aborted) value.value = undefined;
  }
}
watch(
  () => props.epoch,
  () => {
    clearTimeout(timer);
    timer = setTimeout(load, 200);
  }
);
watch(
  () => props.page,
  () => {
    if (!value.value || props.page === "usage" || props.page === "keys") void load();
  },
  { immediate: true }
);
onBeforeUnmount(() => {
  clearTimeout(timer);
  controller?.abort();
});
function label(raw?: string | null) {
  if (!raw) return "核对中";
  const [whole, fraction = ""] = raw.split(".");
  if (
    whole.replace("-", "") === "0" &&
    /[1-9]/.test(fraction) &&
    /^0000/.test(fraction)
  )
    return raw.startsWith("-") ? "欠费" : "< 0.0001 积分";
  return whole + "." + fraction.padEnd(2, "0").slice(0, 4) + " 积分";
}
</script>
<template>
  <ElPopover v-if="value" trigger="click" width="300" placement="bottom-end">
    <template #reference
      ><button
        class="llm-text credit-badge"
        type="button"
        :title="value.balance.availablePoints ?? '核对中'"
      >
        <template v-if="!fixed && !value.chargeCredits"
          >仅统计<span> · 不扣积分</span></template
        >
        <template v-else
          ><span>可用余额</span> {{ label(value.balance.availablePoints) }}</template
        >
      </button></template
    >
    <div class="credits">
      <strong
        >平台钱包 · 可用余额 · 积分
        {{ value.balance.availablePoints ?? "核对中" }}</strong
      >
      <span v-if="!value.balance.reconciling"
        >已结算 {{ value.balance.settledPoints }} 积分</span
      >
      <span>待结算消费 {{ value.balance.pendingPoints }} 积分</span>
      <span v-if="value.balance.heldPoints && value.balance.heldPoints !== '0'"
        >视频预留 {{ value.balance.heldPoints }} 积分</span
      >
      <span v-if="fixed">全部消费组共用一个钱包。计费方式和并发按所属组生效。</span>
      <span v-else-if="value.chargeCredits"
        >已启用扣款 · 所有 Key 共享 {{ value.activeCalls }} /
        {{ value.maxConcurrentCalls }} 并发</span
      >
      <span v-else>当前用户组仅统计消费价值</span>
      <span
        v-if="
          value.chargeCredits &&
          (value.balance.reconciling || value.settlementStatus === 'paused')
        "
        >{{
          accessReasons[value.settlementReason ?? ""] ?? "结算核对中，付费调用暂停。"
        }}</span
      >
      <span
        v-else-if="
          value.chargeCredits &&
          (value.balance.availablePoints === '0' ||
            value.balance.availablePoints?.startsWith('-'))
        "
        >余额不足，请联系管理员为平台钱包补充积分。</span
      >
      <button type="button" class="llm-text" @click="load">刷新余额</button>
    </div>
  </ElPopover>
</template>
<style scoped>
.gateway-bar .credit-badge {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  font-size: 13px;
}
.credits {
  display: grid;
  gap: 8px;
  overflow-wrap: anywhere;
}
@media (max-width: 760px) {
  .credit-badge span {
    display: none;
  }
}
</style>
