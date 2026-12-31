<script setup lang="ts">
import { inject, onMounted, onUnmounted, ref, shallowRef, watch } from "vue";
import type { z } from "zod";
import { captureTaskCaller, identityLabel } from "@/console-identity";
import { can, canReconcileWallets } from "@/access-policy";
import {
  pointsSource,
  balanceSchema,
  adjustmentsSchema,
  categories,
  receiptSchema,
  type Adjustment
} from "./points";
const props = defineProps<{ userId: string }>();
const emit = defineEmits<{ unsettled: [value: boolean] }>();
const caller = captureTaskCaller();
let disposed = false;
onUnmounted(() => {
  disposed = true;
});
const manage = can(caller, "credits.manage") && can(caller, "platform.manage");
const send = inject(pointsSource)!;
const balance = shallowRef<z.infer<typeof balanceSchema>>();
const history = shallowRef<z.infer<typeof adjustmentsSchema>>();
const busy = ref(false);
const pending = shallowRef<Adjustment>();
const notice = ref("");
const error = ref("");
const kind = ref<Adjustment["kind"]>("topup");
const amount = ref(""),
  reason = ref(""),
  reference = ref("");
watch([busy, pending], () => emit("unsettled", busy.value || !!pending.value));
async function read(cursor?: string) {
  const page =
    "/adjustments?limit=20" + (cursor ? "&cursor=" + encodeURIComponent(cursor) : "");
  const [value, rows] = await Promise.all([
    send(caller, props.userId, ""),
    send(caller, props.userId, page)
  ]);
  if (disposed) return;
  balance.value = balanceSchema.parse(value);
  history.value = adjustmentsSchema.parse(rows);
}
async function load(cursor?: string) {
  busy.value = true;
  error.value = "";
  try {
    await read(cursor);
  } catch {
    error.value = "暂时无法读取平台钱包。";
  } finally {
    busy.value = false;
  }
}
function prepare() {
  if (busy.value || pending.value || balance.value?.reconciling) return;
  const value = amount.value.trim();
  if (
    !/^-?(0|[1-9]\d{0,17})(\.\d{1,6})?$/.test(value) ||
    !/[1-9]/.test(value) ||
    (kind.value !== "correction" && value.startsWith("-")) ||
    !reason.value.trim()
  ) {
    error.value = "请填写非零金额和原因。最多 6 位小数，仅纠错允许负数。";
    return;
  }
  error.value = "";
  notice.value = "";
  pending.value = {
    requestId: crypto.randomUUID(),
    amountPoints: value,
    kind: kind.value,
    reason: reason.value.trim(),
    reference: reference.value.trim()
  };
}
const submitted = ref(false);
async function submit(check = false) {
  const input = pending.value;
  if (!input || busy.value || (!check && balance.value?.reconciling)) return;
  submitted.value = true;
  busy.value = true;
  error.value = "";
  try {
    const receipt = receiptSchema.parse(
      await send(
        caller,
        props.userId,
        check ? "/adjustments/" + input.requestId : "/adjustments",
        check ? undefined : input
      )
    );
    if (disposed) return;
    if (
      receipt.requestId !== input.requestId ||
      receipt.userId !== props.userId ||
      receipt.actor !== caller.userId ||
      receipt.kind !== input.kind ||
      receipt.reason !== input.reason ||
      receipt.reference !== input.reference ||
      receipt.amountPoints.replace(/(\.\d*?)0+$/, "$1").replace(/\.$/, "") !==
        input.amountPoints.replace(/(\.\d*?)0+$/, "$1").replace(/\.$/, "")
    )
      throw new Error();
    pending.value = undefined;
    submitted.value = false;
    notice.value = receipt.applied
      ? "调整已入账 · " + receipt.amountPoints + " 积分"
      : "本次纠错未执行，可用余额不足。";
    amount.value = reason.value = reference.value = "";
    await read();
  } catch (e) {
    const denied = e instanceof Error && /^HTTP (400|403|409)$/.test(e.message);
    if (denied && !check) submitted.value = false;
    error.value = !pending.value
      ? "入账结果已确认，请刷新余额。"
      : denied
        ? "请求被拒绝，请核对权限、金额及请求编号。"
        : "结果待核对，请保留原请求编号。可以查询或重试原操作。";
  } finally {
    busy.value = false;
  }
}
onMounted(() => load());
</script>
<template>
  <section aria-label="平台钱包" class="points-account">
    <header>
      <h2>{{ identityLabel(userId) }} · Credits</h2>
      <router-link
        v-if="canReconcileWallets(caller) && !busy && !pending"
        :to="{ path: '/', query: { view: 'reconciliation', userId } }"
        >期间对账</router-link
      >
      <el-button :disabled="busy" @click="load()">刷新余额</el-button>
    </header>
    <div v-if="balance" class="balances">
      <div>
        可用余额 · 积分<strong>{{ balance.availablePoints ?? "核对中" }}</strong>
      </div>
      <div>
        已结算余额<b>{{ balance.reconciling ? "核对中" : balance.settledPoints }}</b>
      </div>
      <div>
        待结算消费<b>{{ balance.pendingPoints }}</b>
      </div>
      <div v-if="balance.reservedPoints !== '0'">
        预留合计<b>{{ balance.reservedPoints }}</b>
        <small v-if="balance.heldPoints && balance.heldPoints !== '0'"
          >含视频预留 {{ balance.heldPoints }}</small
        >
      </div>
    </div>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="balance?.reconciling" role="status">
      钱包余额正在核对，调整和付费调用已暂停。请保留原请求编号，联系管理员核对记录。
    </p>
    <form v-if="manage && !pending && !balance?.reconciling" @submit.prevent="prepare">
      <label
        >调整类型<select v-model="kind">
          <option v-for="(title, key) in categories" :key="key" :value="key">
            {{ title }}
          </option>
        </select></label
      >
      <label
        >金额 · 积分<input v-model="amount" placeholder="10.00" required maxlength="26"
      /></label>
      <label>调整原因<input v-model="reason" required maxlength="200" /></label>
      <label>关联编号（可选）<input v-model="reference" maxlength="128" /></label>
      <el-button type="primary" native-type="submit" :disabled="busy || !balance"
        >核对调整</el-button
      >
    </form>
    <div v-if="pending">
      <p>
        {{ userId }} · {{ categories[pending.kind] }} {{ pending.amountPoints }} 积分 ·
        {{ pending.reason }}
      </p>
      <p>请求编号 {{ pending.requestId }}</p>
      <el-button
        type="primary"
        :disabled="busy || balance?.reconciling"
        @click="submit()"
        >{{ submitted ? "重试原操作" : "确认调整" }}</el-button
      >
      <el-button v-if="submitted" :disabled="busy" @click="submit(true)"
        >查询原结果</el-button
      >
      <el-button v-else :disabled="busy" @click="pending = undefined">取消</el-button>
    </div>
    <strong>人工调整记录</strong>
    <p>
      各应用共享钱包中的 Credits。模型扣款请在 XA LLM
      使用情况中核对，批量检查费用请查看任务启动回执。
    </p>
    <p v-if="!history?.rows.length">暂无调整记录。</p>
    <div v-for="row in history?.rows" :key="row.requestId" class="entry">
      <span
        >{{ new Date(row.createdAt).toLocaleString() }} · {{ categories[row.kind] }} ·
        {{ row.actor }}</span
      >
      <b>{{ row.applied ? row.amountPoints + " 积分" : "已拒绝" }}</b
      ><span>{{ row.reason }} {{ row.reference }}</span>
      <small>{{ row.requestId }}</small>
    </div>
    <el-button
      v-if="history?.nextCursor"
      :disabled="busy"
      @click="load(history.nextCursor)"
      >下一页调整</el-button
    >
  </section>
</template>
<style scoped>
.points-account {
  display: grid;
  gap: 16px;
  margin-bottom: 24px;
  color: var(--rv-text);
  font-variant-numeric: tabular-nums;
}
header,
.balances,
form,
.entry {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  align-items: center;
}
header,
.balances {
  justify-content: space-between;
}
h2,
p {
  margin: 0;
}
.balances {
  background: var(--el-fill-color-light);
  padding: 18px;
  border-radius: 12px;
}
.balances b,
.balances strong,
label {
  display: grid;
  gap: 6px;
}
.balances strong {
  font-size: 24px;
  color: var(--el-color-primary);
  overflow-wrap: anywhere;
}
form {
  align-items: end;
}
label {
  flex: 1 1 135px;
}
input,
select {
  font: inherit;
  border: 1px solid var(--el-border-color);
  background: var(--el-bg-color);
  color: inherit;
  min-width: 0;
  padding: 8px;
  border-radius: 6px;
}
.entry {
  border-top: 1px solid var(--el-border-color);
  padding-top: 12px;
  overflow-wrap: anywhere;
}
.entry small {
  color: var(--rv-muted);
}
[role="alert"] {
  color: var(--el-color-danger);
}
</style>
