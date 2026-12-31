<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from "vue";
import { useRoute } from "vue-router";
import { ElDialog } from "element-plus";
import "element-plus/es/components/dialog/style/css";
import { canAccessTask, canUseConsole } from "@/access-policy";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import {
  CheckStartUnconfirmed,
  type CheckCreditConfirmation,
  type CheckCredits
} from "./credits";
import {
  checkLabel,
  countryLabel,
  seedTypeLabel,
  type Catalog,
  type CheckTask
} from "./model";
import type { BatchCheckTaskSource } from "./task-source";
import { quantity } from "./workbench";

const props = defineProps<{
  source: BatchCheckTaskSource;
  catalog: Catalog;
  task?: CheckTask;
  action?: "approve" | "close";
}>();
const emit = defineEmits<{
  close: [];
  closed: [];
  busyChange: [busy: boolean];
  dismissNotice: [];
  completed: [taskId: string, notice: string];
  reconciled: [taskId: string];
}>();

const identity = consoleIdentity.requireCurrent();
const caller = captureTaskCaller();
const canDemonstrate = canUseConsole(identity, "demo.control");
const route = useRoute();

const displayAction = ref<"approve" | "close">("approve");
const busy = ref(false);
const error = ref("");
const creditQuote = shallowRef<CheckCredits>();
const quoteBusy = ref(false);
const startUncertain = ref(false);
const startRejected = ref(false);
const focusTarget = ref<HTMLElement>();

const startRequests = reactive(
  new Map<
    string,
    { itemCount: number; credits: CheckCreditConfirmation; uncertain: boolean }
  >()
);
let quoteGeneration = 0;
let disposed = false;

watch(
  () => props.action,
  (next) => {
    if (next) displayAction.value = next;
  },
  { flush: "sync" }
);

watch(busy, (value) => emit("busyChange", value));

const title = computed(() =>
  displayAction.value === "approve"
    ? "核对并启动任务"
    : props.task?.state === "pre_review"
      ? "取消这个任务？"
      : "中止这个任务？"
);

async function loadCreditQuote(reconcile = false) {
  const target = props.task;
  if (!target || disposed) return;
  const token = ++quoteGeneration;
  quoteBusy.value = true;
  error.value = "";
  const pending = startRequests.get(target.taskId);
  try {
    const value = await props.source.loadCredits(
      caller,
      target.taskId,
      reconcile ? pending?.credits.requestId : undefined
    );
    if (
      disposed ||
      token !== quoteGeneration ||
      props.task?.taskId !== target.taskId ||
      props.action !== "approve"
    )
      return;
    creditQuote.value = value;
    if (
      !pending &&
      value.requestId &&
      ["charged", "debit_unconfirmed"].includes(value.status)
    ) {
      startRequests.set(target.taskId, {
        itemCount: value.itemCount,
        credits: Object.freeze({
          requestId: value.requestId,
          expectedSeedCount: value.seedCount,
          expectedAmountPoints: value.amountPoints
        }),
        uncertain: true
      });
    }
    startUncertain.value =
      value.status === "debit_unconfirmed" ||
      (!!pending?.uncertain && value.requestStatus === "not_observed");
    startRejected.value = value.requestStatus === "rejected";
    if (value.status === "started" || value.status === "closed") {
      startRequests.delete(target.taskId);
      startUncertain.value = false;
      error.value =
        value.status === "started"
          ? "已核对：扣款及启动已完成，不会重复扣款。"
          : "已核对：任务已结束，扣款记录仍保留。";
      emit("reconciled", target.taskId);
    }
  } catch (cause) {
    if (!disposed && token === quoteGeneration)
      error.value = cause instanceof Error ? cause.message : "费用读取失败";
  } finally {
    if (!disposed && token === quoteGeneration) quoteBusy.value = false;
  }
}

function reconfirmCredits() {
  if (!props.task || startUncertain.value || busy.value) return;
  startRequests.delete(props.task.taskId);
  startRejected.value = false;
  const id = props.task.taskId;
  void loadCreditQuote().then(() => {
    if (!disposed && props.task?.taskId === id) startRejected.value = false;
  });
}

async function simulateStartLoss() {
  props.source.simulateStartResponseLoss?.(caller);
  await perform("approve");
}

async function perform(action: "approve" | "close") {
  const target = props.task;
  if (!target || disposed || !canAccessTask(identity, target) || busy.value) return;
  const method =
    action === "approve" ? props.source.approveTask : props.source.closeTask;
  if (!method) return;
  const origin = route.fullPath;
  busy.value = true;
  error.value = "";
  emit("dismissNotice");
  try {
    if (action === "approve") {
      const quote = creditQuote.value;
      if (
        !quote ||
        !quote.seedCount ||
        quoteBusy.value ||
        startRejected.value ||
        ["started", "closed"].includes(quote.status)
      )
        return;
      let pending = startRequests.get(target.taskId);
      if (!pending) {
        pending = {
          itemCount: quote.itemCount,
          credits: Object.freeze({
            requestId: crypto.randomUUID(),
            expectedSeedCount: quote.seedCount,
            expectedAmountPoints: quote.amountPoints
          }),
          uncertain: false
        };
        startRequests.set(target.taskId, pending);
      }
      await props.source.approveTask!(
        caller,
        target.taskId,
        pending.itemCount,
        pending.credits
      );
      if (!disposed) startRequests.delete(target.taskId);
    } else {
      await props.source.closeTask!(caller, target.taskId);
    }
    if (disposed) return;
    const noticeText =
      route.fullPath !== origin
        ? ""
        : props.source.mode === "api"
          ? "操作请求已处理，请以最新读取的任务状态为准。"
          : action === "approve"
            ? "任务已核对并启动。"
            : target.state === "pre_review"
              ? "任务已取消。"
              : "任务已中止，已有结果已保留。";
    emit("completed", target.taskId, noticeText);
  } catch (cause) {
    if (!disposed) {
      if (action === "approve" && cause instanceof CheckStartUnconfirmed) {
        const pending = startRequests.get(target.taskId);
        if (pending) pending.uncertain = true;
      }
      if (route.fullPath === origin) {
        if (action === "approve") {
          if (cause instanceof CheckStartUnconfirmed) {
            startUncertain.value = true;
          } else if (!startUncertain.value) {
            startRejected.value = true;
          }
        }
        error.value =
          cause instanceof Error ? cause.message : "操作失败，请刷新后核对。";
      }
    }
  } finally {
    busy.value = false;
  }
}

watch(
  () => [props.action, props.task?.taskId] as const,
  ([action, id]) => {
    quoteGeneration++;
    error.value = "";
    creditQuote.value = undefined;
    startRejected.value = false;
    startUncertain.value = id ? (startRequests.get(id)?.uncertain ?? false) : false;
    if (action === "approve" && id) void loadCreditQuote();
  }
);

watch(
  consoleIdentity.current,
  (next) => {
    if (next !== identity) {
      disposed = true;
      quoteGeneration++;
      startRequests.clear();
    }
  },
  { flush: "sync" }
);

onBeforeUnmount(() => {
  disposed = true;
  quoteGeneration++;
  startRequests.clear();
});
</script>

<template>
  <ElDialog
    :model-value="!!action"
    :title="title"
    width="min(520px, calc(100vw - 32px))"
    :close-on-click-modal="!busy"
    :close-on-press-escape="!busy"
    :show-close="!busy"
    @update:model-value="(value) => !value && emit('close')"
    @closed="emit('closed')"
    @opened="action && focusTarget?.focus()"
  >
    <template v-if="task">
      <p ref="focusTarget" class="checks-dialog-task" tabindex="-1">
        {{ task.name || task.taskId }}
      </p>
      <p class="checks-dialog-meta">
        {{ seedTypeLabel(task.seedType) }} ·
        {{ task.checkLabel ?? checkLabel(task.checkId, catalog) }}
        <template v-if="task.seedType === 'phonenumber'">
          · {{ countryLabel(task.country) }}
        </template>
        ·
        {{
          quantity(
            displayAction === "approve" && creditQuote
              ? creditQuote.itemCount
              : task.totalCount
          )
        }}
        个执行项
      </p>
      <p class="checks-hint">
        {{
          displayAction === "approve"
            ? "请核对种子格式、检查能力和执行项数量。确认启动后将开始检查。"
            : task.state === "pre_review"
              ? "取消后不能启动，已导入的种子不会开始检查。"
              : "停止后续检查，保留已有结果；已开始的执行仍可能返回结果。中止后不能重新启动。"
        }}
      </p>
      <template v-if="displayAction === 'approve'">
        <p v-if="quoteBusy" role="status">正在核对费用…</p>
        <dl v-if="creditQuote" class="checks-credit-quote">
          <dt>扣款账户</dt>
          <dd>{{ creditQuote.userId }}</dd>
          <dt>实际种子数</dt>
          <dd>{{ quantity(creditQuote.seedCount) }}</dd>
          <dt>固定单价</dt>
          <dd>{{ creditQuote.unitPricePoints }} 积分／种子</dd>
          <dt>本次总额</dt>
          <dd>{{ creditQuote.amountPoints }} 积分</dd>
          <dt>当前余额</dt>
          <dd>{{ creditQuote.balancePoints ?? "核对中" }} 积分</dd>
        </dl>
        <p v-if="creditQuote?.status === 'charged'" role="status">
          扣款已确认，继续原操作只会尝试启动，不会再次扣款。
        </p>
        <p v-if="startUncertain" role="status">
          原操作未确认，请核对结果或使用原请求继续。
        </p>
        <p v-if="startRequests.get(task.taskId)" class="checks-hint">
          启动请求：{{ startRequests.get(task.taskId)?.credits.requestId }}
        </p>
      </template>
      <p v-else class="checks-hint">当前阶段中止不会自动退款。</p>
      <p v-if="error" role="alert" class="checks-error">{{ error }}</p>
    </template>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">返回</el-button>
      <el-button
        v-if="displayAction === 'approve'"
        :disabled="busy || quoteBusy"
        @click="loadCreditQuote(true)"
      >
        核对结果
      </el-button>
      <el-button
        v-if="displayAction === 'approve' && startRejected && !startUncertain"
        :disabled="busy || quoteBusy"
        @click="reconfirmCredits"
      >
        重新确认费用
      </el-button>
      <el-button
        v-if="
          displayAction === 'approve' &&
          canDemonstrate &&
          source.simulateStartResponseLoss
        "
        :disabled="busy || quoteBusy || !creditQuote || startRejected"
        @click="simulateStartLoss"
      >
        模拟扣款后响应丢失
      </el-button>
      <el-button
        :disabled="
          displayAction === 'approve' &&
          (quoteBusy ||
            !creditQuote?.seedCount ||
            startRejected ||
            ['started', 'closed'].includes(creditQuote?.status ?? ''))
        "
        :type="displayAction === 'close' ? 'danger' : 'primary'"
        :loading="busy"
        @click="action && perform(action)"
      >
        {{
          displayAction === "approve"
            ? startUncertain || creditQuote?.status === "charged"
              ? "继续原操作"
              : "确认扣款并启动"
            : task?.state === "pre_review"
              ? "确认取消任务"
              : "确认中止任务"
        }}
      </el-button>
    </template>
  </ElDialog>
</template>
