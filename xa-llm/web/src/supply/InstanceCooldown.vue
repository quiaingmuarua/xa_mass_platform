<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref } from "vue";
import { z } from "zod";
import { demoKey } from "../preview/key";
import { magpieReading, supplyRequest, SupplyFailure } from "../supply/managed";

const props = defineProps<{
  base: string;
  host: string;
  id: string;
  builtIn: boolean;
  manager: boolean;
}>();
const demo = inject(demoKey, null);
const signal = new AbortController();
const identity = { hostKey: props.host, providerId: props.id, builtIn: props.builtIn };
const count = z.number().int().nonnegative();
const protection = z.object({
  source: z.string().optional(),
  magpie: magpieReading.nullish(),
  mode: z.enum(["observe", "protect"]).optional(),
  queryStatus: z.string().optional(),
  currency: z.string().nullish(),
  referenceBalance: z.number().nullish(),
  unconfirmed: count.optional(),
  status: z.string(),
  checkedAt: count.nullish(),
  targetCapacity: count.nullish(),
  capacityPercent: count.nullish(),
  reason: z.string().nullish(),
  demoSelection: z.string().optional(),
  quota: z
    .object({
      available: z.boolean().nullish(),
      limited: z.array(z.string()).optional(),
      balances: z
        .array(
          z.object({
            currency: z.string(),
            total: z.number(),
            granted: z.number(),
            toppedUp: z.number()
          })
        )
        .optional(),
      observedAt: z.string(),
      windows: z.array(
        z.object({
          id: z.string(),
          remaining: z.number(),
          limit: z.number(),
          resetAt: z.string().nullish()
        })
      ),
      balance: z
        .object({ remaining: z.number(), reference: z.number().nullish() })
        .nullish()
    })
    .nullish()
});
const statusText: Record<string, string> = {
  normal: "正常",
  observing: "仅观察",
  protecting: "保护中",
  exhausted: "额度耗尽",
  recovering: "等待冷却到期",
  pending: "等待调节",
  stale: "数据过期",
  partial: "部分生效",
  unknown: "状态未知"
};
const queryText: Record<string, string> = {
  ok: "查询正常",
  pending: "等待首次查询",
  authentication: "凭据验证失败",
  access: "无查询权限或订阅不可用",
  rate_limit: "查询受限",
  upstream: "上游读取失败",
  account_ambiguous: "账号归属不明确，无法确认唯一额度",
  account_changed: "账号已变化，请重新确认保护范围",
  model_scope: "账号未覆盖全部模型",
  display_only: "仅展示，无可用整账号窗口",
  missing_time: "无可靠采样时间",
  incomplete_windows: "保护窗口不完整，等待实际刷新",
  timeout: "查询超时",
  network: "连接失败",
  invalid_response: "额度响应异常",
  oversize: "响应过大",
  stale: "额度已过期",
  unknown: "查询结果未知",
  disabled: "已关闭"
};
function label(id: string) {
  if (id === "unavailable") return "官方余额不可用";
  if (id === "daily") return "每日";
  if (id === "monthly") return "每月";

  return id === "5h"
    ? "5 小时"
    : id === "weekly"
      ? "每周"
      : id === "balance"
        ? "账户余额"
        : id;
}
const viewSchema = z.object({
  matched: count,
  cooling: count,
  earliest: count.nullish(),
  latest: count.nullish(),
  observedAt: count,
  complete: z.boolean(),
  protection: protection.nullish(),
  selection: z.string()
});
const receipt = z.object({
  matched: count,
  applied: count,
  unchanged: count,
  failed: count,
  unconfirmed: count,
  complete: z.boolean()
});
const view = ref<z.infer<typeof viewSchema>>();
const policy = computed(() => (props.manager ? view.value?.protection : undefined));
function exercise(step: string) {
  demo?.quotaDemo(props.host, props.id, step);
  void refresh();
}
const mode = ref<"set" | "clear">();
const hours = ref(5);
const custom = ref("");
const pending = ref(false);
const notice = ref("");
const error = ref("");
const stamp = (ms: number) => new Date(ms).toLocaleString();
const deadline = computed(() =>
  hours.value ? now.value + hours.value * 3600000 : Date.parse(custom.value)
);
const now = ref(Date.now());
const description = computed(() => {
  const v = view.value;
  if (!v) return "";
  if (!v.complete) return "副本信息不完整，暂时无法操作";
  if (!v.matched) return "暂无可确认的在线副本";
  if (!v.cooling || !v.latest) return "未设置有效冷却";
  if (v.latest <= now.value) return "截止时间已过，请刷新确认";
  return v.earliest === v.latest
    ? "至 " +
        stamp(v.latest) +
        " · 约 " +
        Math.ceil((v.latest - now.value) / 60000) +
        " 分钟"
    : "各副本截止时间不同，最晚至 " + stamp(v.latest);
});
function simulate(until?: number | null) {
  const row = demo!.data.value.instances.find(
    (p) => p.host === props.host && p.id === props.id
  );
  const n = row && !row.disabled ? row.count : 0;
  if (until !== undefined && row && n) {
    row.cooldownUntil = until ?? undefined;
    if (row.quota) row.quota.automatic = 0;
    return {
      matched: n,
      applied: n,
      unchanged: 0,
      failed: 0,
      unconfirmed: 0,
      complete: true
    };
  }
  const active =
    row?.cooldownUntil && row.cooldownUntil > Date.now() ? row.cooldownUntil : null;
  const summary = props.manager ? demo!.quotaDemo(props.host, props.id) : undefined;
  const automatic = row?.quota?.automatic ?? 0;
  const deadline =
    active ??
    (automatic && row?.quota ? Date.now() + row.quota.until - row.quota.now : null);
  return {
    matched: n,
    protection: summary,
    cooling: active ? n : automatic,
    earliest: deadline,
    latest: deadline,
    observedAt: Date.now(),
    complete: true,
    selection: "demo"
  };
}
async function refresh(keep = false) {
  pending.value = true;
  if (!keep) notice.value = "";
  error.value = "";
  mode.value = undefined;
  try {
    const data = demo
      ? simulate()
      : await supplyRequest(props.base, signal.signal, "/cooldowns/observe", identity);
    view.value = viewSchema.parse(data);
    now.value = view.value.observedAt;
  } catch (e) {
    view.value = undefined;
    error.value =
      e instanceof SupplyFailure && e.code === "cooldown_not_enabled"
        ? "当前部署未启用调度冷却。"
        : "无法确认副本及冷却状态，请刷新。";
  } finally {
    pending.value = false;
  }
}
function open(action: "set" | "clear") {
  now.value = Date.now();
  mode.value = action;
  error.value = notice.value = "";
}
async function save() {
  const v = view.value;
  if (!v?.complete || !v.matched || !mode.value || pending.value || !props.manager)
    return;
  const until = mode.value === "clear" ? null : deadline.value;
  if (until !== null && (!Number.isFinite(until) || until <= Date.now())) {
    error.value = "请选择未来时间。";
    return;
  }
  pending.value = true;
  error.value = "";
  try {
    const data = demo
      ? simulate(until)
      : await supplyRequest(props.base, signal.signal, "/cooldowns", {
          ...identity,
          selection: v.selection,
          cooldownUntil: until
        });
    const result = receipt.parse(data);
    notice.value =
      (result.complete ? "属性已确认" : "部分结果待核对") +
      " · " +
      (result.applied + result.unchanged) +
      "/" +
      result.matched +
      " 份写入已确认" +
      (result.failed ? " · 未确认 " + result.failed : "") +
      (result.unconfirmed ? " · 候选失效待确认 " + result.unconfirmed : "");
    await refresh(true);
  } catch (e) {
    view.value = undefined;
    mode.value = undefined;
    error.value =
      e instanceof SupplyFailure && e.code === "selection_changed"
        ? "副本集合已变化，请刷新后重新确认。"
        : "设置结果未确认，请刷新核对，勿重复提交。";
  } finally {
    pending.value = false;
  }
}
let timer: ReturnType<typeof setInterval>;
onMounted(() => {
  timer = setInterval(() => {
    if (!mode.value) now.value = Date.now();
  }, 30000);
});
onBeforeUnmount(() => {
  signal.abort();
  clearInterval(timer);
});
</script>
<template>
  <section class="cooldown" aria-label="调度冷却">
    <header>
      <h3>调度冷却</h3>
      <button type="button" class="llm-text" :disabled="pending" @click="refresh()">
        {{ view || error ? "刷新冷却" : "查看冷却" }}
      </button>
    </header>
    <section v-if="policy" class="protection" aria-label="动态供给">
      <header>
        <strong>动态供给</strong>
        <span :class="{ warn: policy.status !== 'normal' }">{{
          statusText[policy.status] ?? "状态未知"
        }}</span>
      </header>
      <p v-if="policy.source && policy.source !== 'file'">
        {{
          policy.source === "magpie"
            ? "Magpie 订阅"
            : policy.source === "deepseek"
              ? "DeepSeek 官方余额"
              : "OpenCode Go 订阅"
        }}
        · {{ policy.mode === "observe" ? "仅观察" : "自动保护" }} ·
        {{ queryText[policy.queryStatus ?? "unknown"] }}
      </p>
      <template v-if="policy.magpie">
        <p>{{ policy.magpie.provider }} · 已确认唯一账号</p>
        <p v-if="policy.magpie.balance != null">
          余额 {{ policy.magpie.balance }} · 仅供观察
        </p>
        <p v-for="(extra, i) in policy.magpie.other" :key="i">
          {{
            extra.reason === "pending"
              ? "等待窗口实际刷新"
              : extra.reason === "unlimited"
                ? "无限制"
                : "非整账号额度"
          }}
          {{ extra.remaining == null ? "" : " · 剩余 " + extra.remaining + "%" }} ·
          不参与保护
        </p>
        <small v-if="!policy.quota && policy.magpie.readAt"
          >采集于 {{ stamp(Date.parse(policy.magpie.readAt)) }}</small
        >
      </template>
      <p
        v-if="policy.queryStatus && policy.queryStatus !== 'ok' && policy.quota"
        class="warn"
      >
        以下为历史读数，当前不续期。
      </p>
      <template v-if="policy.source === 'deepseek' && policy.quota">
        <strong>{{ policy.quota.available ? "余额可用" : "官方余额不可用" }}</strong>
        <div v-for="item in policy.quota.balances" :key="item.currency" class="money">
          <b>{{ item.currency }} {{ item.total }}</b>
          <small>充值 {{ item.toppedUp }} · 赠送 {{ item.granted }}</small>
        </div>
        <p
          v-if="
            policy.currency &&
            !policy.quota.balances?.some((m) => m.currency === policy?.currency)
          "
          class="warn"
        >
          未返回 {{ policy.currency }} 余额，暂停比例保护。
        </p>
        <small v-else-if="policy.referenceBalance"
          >参考金额 {{ policy.currency }} {{ policy.referenceBalance }}</small
        >
      </template>
      <p v-if="policy.unconfirmed" role="alert">
        上轮有 {{ policy.unconfirmed }} 个副本写入或候选失效未确认，请刷新核对。
      </p>
      <div
        v-for="w in policy.magpie?.candidates ?? policy.quota?.windows"
        :key="w.id"
        class="window"
      >
        <span>{{ label(w.id) }}</span>
        <progress
          :value="w.remaining"
          :max="w.limit"
          :aria-label="label(w.id) + '剩余额度'"
        />
        <span v-if="policy.source === 'opencode-go'"
          >已用 {{ 100 - w.remaining }}%{{
            policy.quota?.limited?.includes(w.id) ? " · 已耗尽" : ""
          }}</span
        >
        <span v-else-if="policy.magpie"
          >剩余 {{ w.remaining }}%{{
            policy.mode === "protect" &&
            !policy.quota?.windows.some((item) => item.id === w.id)
              ? " · 未保护"
              : ""
          }}</span
        >
        <span v-else>余 {{ w.remaining }} / {{ w.limit }}</span>
        <small
          v-if="
            policy.source === 'opencode-go' &&
            (policy.quota?.limited?.includes(w.id)
              ? w.remaining > 0
              : w.remaining === 0)
          "
          class="warn"
          >状态与百分比不一致，按官方状态判断是否耗尽。</small
        >
        <small v-if="w.resetAt">{{ stamp(Date.parse(w.resetAt)) }} 刷新</small>
      </div>
      <p v-if="policy.quota?.balance && !policy.quota.balances?.length">
        账户余额 {{ policy.quota.balance.remaining
        }}<template v-if="policy.quota.balance.reference">
          · 参考额度 {{ policy.quota.balance.reference }}</template
        >
      </p>
      <p v-if="policy.targetCapacity != null">
        {{ policy.mode === "observe" ? "建议容量" : "目标参与调度" }}
        {{ policy.targetCapacity }} / {{ view?.matched }} ·
        {{ policy.capacityPercent }}%<template v-if="policy.reason">
          · 受{{ label(policy.reason) }}限制</template
        >
      </p>
      <p v-else>本轮未调节，已有冷却按原期限到期。</p>
      <p v-if="policy.source === 'opencode-go'" class="warn">
        订阅耗尽后仍可能产生额外费用，请核对 Use balance 设置。
      </p>
      <small v-if="policy.checkedAt"
        >最近检查 {{ stamp(policy.checkedAt)
        }}<template v-if="policy.quota">
          · 采集于 {{ stamp(Date.parse(policy.quota.observedAt)) }}</template
        ></small
      >
      <details v-if="demo && policy.demoSelection">
        <summary>模拟额度变化</summary>
        <div class="actions">
          <button
            v-for="k in policy.source === 'magpie'
              ? ['5h', 'weekly']
              : policy.source === 'opencode-go'
                ? ['5h', 'weekly', 'monthly']
                : policy.source === 'deepseek'
                  ? ['balance']
                  : ['5h', 'weekly', 'balance']"
            :key="k"
            class="llm-button"
            type="button"
            @click="exercise(k)"
          >
            消耗{{ label(k) }}
          </button>
          <button
            v-if="policy.source"
            type="button"
            class="llm-text"
            @click="exercise('failure')"
          >
            模拟查询异常
          </button>
          <button type="button" class="llm-text" @click="exercise('expire')">
            模拟过期
          </button>
          <button type="button" class="llm-text" @click="exercise('reset')">
            刷新额度并充值
          </button>
          <button type="button" class="llm-text" @click="exercise('advance')">
            推进 3 分钟
          </button>
        </div>
        <p>同一会话示例 · {{ policy.demoSelection }}</p>
      </details>
    </section>
    <p v-else-if="view && manager">未启用自动供给策略</p>
    <p v-if="view" aria-live="polite">
      <strong
        v-if="view.complete && view.matched && (!view.latest || now < view.latest)"
        >{{ view.cooling }} / {{ view.matched }} 个当前副本冷却中</strong
      >
      {{ description }}
    </p>
    <p v-else-if="pending">核对当前副本…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="manager && view?.complete && view.matched">
      <div v-if="!mode" class="actions">
        <button
          class="llm-button"
          type="button"
          :disabled="pending"
          @click="open('set')"
        >
          {{ view.cooling ? "调整冷却" : "临时冷却" }}
        </button>
        <button
          v-if="view.cooling"
          class="llm-text"
          type="button"
          :disabled="pending"
          @click="open('clear')"
        >
          提前解除
        </button>
      </div>
      <form v-else @submit.prevent="save">
        <fieldset v-if="mode === 'set'" :disabled="pending">
          <legend>冷却时长</legend>
          <label v-for="h in [1, 5, 24, 0]" :key="h"
            ><input v-model="hours" type="radio" :value="h" />{{
              h ? h + " 小时" : "自定义"
            }}</label
          >
          <input
            v-if="hours === 0"
            v-model="custom"
            aria-label="冷却至本地时间"
            type="datetime-local"
            required
          />
          <p v-if="Number.isFinite(deadline)">
            冷却至 {{ stamp(deadline) }}（本地时间）
          </p>
        </fieldset>
        <p v-else>解除这批副本的冷却。已暂停的 Worker 和停用的实例保持原状。</p>
        <p>
          <template v-if="policy">后续检查仍可能再次保护额度。</template>
          仅影响当前核对的 {{ view.matched }} 个副本。Worker
          保持在线，已领取的执行继续。到期后按正常条件重新匹配。
        </p>
        <div class="actions">
          <button
            type="button"
            class="llm-text"
            :disabled="pending"
            @click="mode = undefined"
          >
            取消
          </button>
          <button type="submit" class="solid-action" :disabled="pending">
            {{ pending ? "正在提交…" : mode === "set" ? "确认冷却" : "确认解除" }}
          </button>
        </div>
      </form>
    </template>
  </section>
</template>
<style scoped>
.cooldown {
  border-block: 1px solid var(--el-border-color-lighter);
  padding: 16px 0;
  margin: 16px 0;
  font-size: 14px;
  line-height: 1.65;
}
header,
.actions,
fieldset,
label {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
header {
  justify-content: space-between;
}
h3,
p {
  margin: 0;
}
p {
  margin: 8px 0;
  color: var(--el-text-color-regular);
}
strong {
  margin-right: 8px;
  color: var(--el-text-color-primary);
}
fieldset {
  border: 0;
  padding: 0;
  margin: 0;
}
label {
  gap: 4px;
  cursor: pointer;
}
input[type="datetime-local"] {
  max-width: 100%;
  padding: 6px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  background: var(--el-bg-color);
  color: inherit;
}
[role="alert"] {
  color: var(--el-color-danger);
}
legend {
  font-weight: 600;
}
.actions {
  margin-top: 12px;
}
.protection {
  padding: 12px 0;
  margin: 8px 0;
  border-block: 1px solid var(--el-border-color-lighter);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.window {
  display: grid;
  grid-template-columns: auto minmax(36px, 1fr) auto;
  gap: 8px;
  align-items: center;
  margin: 10px 0;
}
.window progress {
  width: 100%;
  height: 10px;
  accent-color: var(--el-color-primary);
}
.window small {
  grid-column: 1/-1;
}
.protection small {
  color: var(--el-text-color-secondary);
}
.warn {
  color: var(--el-color-warning);
}
summary {
  cursor: pointer;
  color: var(--el-color-primary);
  margin-top: 10px;
}
.money {
  margin: 10px 0;
  display: flex;
  gap: 6px 14px;
  flex-wrap: wrap;
  align-items: baseline;
}
.money b {
  font-size: 20px;
}
</style>
