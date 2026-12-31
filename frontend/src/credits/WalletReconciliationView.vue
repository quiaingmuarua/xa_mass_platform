<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ArrowLeft, ArrowRight, Refresh, Search } from "@element-plus/icons-vue";
import { captureTaskCaller, identityLabel } from "@/console-identity";
import { useRuntimeViewerConfig } from "@/runtime-context";
import { siteDay, siteTime } from "@/report-calendar";
import { TaskApiError } from "@/task-caller";
import {
  sourceNames,
  formatPoints as money,
  walletReports,
  type AccountStatement,
  type Overview,
  type Receipts,
  type Amounts
} from "./reconciliation";

const config = useRuntimeViewerConfig();
const caller = captureTaskCaller();
const reports = walletReports(config.apiBaseUrl, caller);
const router = useRouter(),
  route = useRoute();
const user = computed(() =>
  typeof route.query.userId === "string" ? route.query.userId : ""
);
const from = ref(""),
  to = ref(""),
  filter = ref("all"),
  search = ref("");
const overview = shallowRef<Overview>();
const statement = shallowRef<AccountStatement>();
const receipts = shallowRef<Receipts>();
const period = computed(() => statement.value?.period ?? overview.value?.period);
const totals = computed(
  () => statement.value?.account.amounts ?? overview.value?.totals
);
const pending = ref(false),
  error = ref(""),
  detailError = ref("");
const day = ref(""),
  source = ref("all");
const detail = ref<HTMLElement>();
const daily = computed(() => receipts.value?.dayAmounts);
const detailIncomplete = computed(
  () => receipts.value?.period.missingEvidence || receipts.value?.period.catchingUp
);
let request: AbortController | undefined;
const previous = ref<(string | undefined)[]>([]);
const receiptPrevious = ref<(string | undefined)[]>([]);
let cursor: string | undefined, receiptCursor: string | undefined;
let applied = { from: "", to: "", filter: "all", search: "" };
const incomplete = computed(
  () => period.value?.missingEvidence || period.value?.catchingUp
);
const datesChanged = computed(
  () =>
    period.value && (from.value !== period.value.from || to.value !== period.value.to)
);
const columns = [
  ["openingPoints", "期初"],
  ["incomingPoints", "流入"],
  ["outgoingPoints", "流出"],
  ["closingPoints", "实际期末"],
  ["balanceDifferencePoints", "余额差异"]
] as const;
const metrics = computed(() => {
  const a = totals.value;
  if (!a) return [];
  return [
    ["期初余额", a.openingPoints],
    ["累计流入", a.incomingPoints],
    ["累计流出", a.outgoingPoints],
    ["实际期末", a.closingPoints],
    ["凭证推算期末", a.expectedClosingPoints]
  ];
});
const differences = computed(() => {
  const a = totals.value;
  if (!a) return [];
  return [
    ["流入差异", a.incomingDifferencePoints],
    ["流出差异", a.outgoingDifferencePoints],
    ["余额差异", a.balanceDifferencePoints]
  ];
});
const positive = ["topup", "grant", "return", "correction_in", "transfer_in"];
const negative = ["llm", "video", "batch", "correction_out", "transfer_out"];
function nonzero(v?: string | null) {
  return v != null && v !== "0";
}
function stamp(value: number, calendar = period.value!) {
  return siteTime(value, calendar.zone, calendar.fixedSeconds);
}
function state(a: Amounts | null | undefined, unknown = false) {
  if (a && a.incomingPoints == null) return "余额证据不足";
  if (a?.discrepancyDays) return a.brokenContinuity ? "余额不连续" : "存在差异";
  if (unknown) return "待确认";
  if (!a || period.value?.missingEvidence) return "证据不足";
  if (period.value?.catchingUp) return "汇总追赶中";
  return "收支相符";
}
function failure(e: unknown) {
  if (e instanceof TaskApiError) {
    if (e.status === 400)
      return "请检查日期或用户 ID。每次可查截至今天的 1 至 62 个自然日。";
    if (e.status === 404) return "没有找到该用户的钱包。";
    if (e.status === 401 || e.status === 403) return e.message;
  }
  return "暂时无法取得对账证据，请稍后重新查询。";
}
function clearDetail() {
  receipts.value = undefined;
  detailError.value = "";
  day.value = "";
  source.value = "all";
  receiptPrevious.value = [];
  receiptCursor = undefined;
}
async function load(seek?: string, keep = false) {
  request?.abort();
  const controller = (request = new AbortController());
  clearDetail();
  pending.value = true;
  error.value = "";
  overview.value = undefined;
  statement.value = undefined;
  if (!keep) previous.value = [];
  cursor = seek;
  try {
    if (config.mode === "mock") {
      error.value = "对账需要已提交的数据库凭证，请连接实际服务。";
      return;
    }
    const range = { from: from.value, to: to.value };
    const signal = controller.signal;
    if (user.value) {
      const result = await reports.statement(user.value, range, signal);
      if (!signal.aborted) statement.value = result;
    } else {
      const result = await reports.overview(
        { ...range, filter: filter.value, userId: search.value.trim(), cursor: seek },
        signal
      );
      if (!signal.aborted) overview.value = result;
    }
    if (signal.aborted || !period.value) return;
    from.value = period.value.from;
    to.value = period.value.to;
    applied = {
      from: from.value,
      to: to.value,
      filter: filter.value,
      search: search.value
    };
  } catch (e) {
    if (!controller.signal.aborted) error.value = failure(e);
  } finally {
    if (!controller.signal.aborted) pending.value = false;
  }
}
function select(id?: string) {
  const query = {
    ...route.query,
    userId: id,
    from: period.value?.from,
    to: period.value?.to
  };
  void router.push({ path: "/", query });
}
function submit() {
  if (!from.value || !to.value || to.value < from.value) {
    error.value = "请选择有效的起止日期。";
    return;
  }
  void load();
}
function page(next: boolean) {
  from.value = applied.from;
  to.value = applied.to;
  filter.value = applied.filter;
  search.value = applied.search;
  if (next) previous.value.push(cursor);
  void load(
    next ? (overview.value?.nextCursor ?? undefined) : previous.value.pop(),
    true
  );
}
async function inspect(date: string, kind = "all", seek?: string, keep = false) {
  request?.abort();
  const controller = (request = new AbortController());
  pending.value = true;
  detailError.value = "";
  receipts.value = undefined;
  day.value = date;
  source.value = kind;
  if (!keep) receiptPrevious.value = [];
  receiptCursor = seek;
  try {
    const response = await reports.receipts(
      user.value,
      { day: date, source: kind, cursor: seek },
      controller.signal
    );
    if (!controller.signal.aborted) receipts.value = response;
  } catch (e) {
    if (!controller.signal.aborted) {
      if (e instanceof TaskApiError && [401, 403].includes(e.status)) {
        statement.value = undefined;
        clearDetail();
        error.value = failure(e);
      } else detailError.value = failure(e);
    }
  } finally {
    if (!controller.signal.aborted) {
      pending.value = false;
      detail.value?.scrollIntoView?.({ block: "nearest" });
    }
  }
}
function receiptPage(next: boolean) {
  if (next) receiptPrevious.value.push(receiptCursor);
  void inspect(
    day.value,
    source.value,
    next ? (receipts.value?.nextCursor ?? undefined) : receiptPrevious.value.pop(),
    true
  );
}
watch(
  user,
  () => {
    if (typeof route.query.from === "string" && typeof route.query.to === "string") {
      from.value = route.query.from;
      to.value = route.query.to;
    }
    void load();
  },
  { immediate: true }
);
onBeforeUnmount(() => request?.abort());
</script>

<template>
  <section class="reconciliation" aria-label="钱包对账" :aria-busy="pending">
    <header class="toolbar">
      <div>
        <button v-if="user" class="link back" type="button" @click="select()">
          <ArrowLeft />全平台
        </button>
        <h2>
          {{ user ? identityLabel(user) : "全平台收支" }}
          <small>{{ user || "积分" }}</small>
        </h2>
      </div>
      <form @submit.prevent="submit">
        <label>开始日期<input v-model="from" required type="date" /></label>
        <label>结束日期<input v-model="to" required type="date" /></label>
        <button type="submit" class="primary" :disabled="pending">
          <Refresh v-if="period && !datesChanged" /><Search v-else />{{
            period && !datesChanged ? "刷新" : "查询"
          }}
        </button>
      </form>
    </header>
    <p v-if="error" role="alert" class="error">
      {{ error }}
      <button v-if="!period && !pending && config.mode !== 'mock'" @click="load()">
        重新查询
      </button>
    </p>
    <p v-if="pending && !period" role="status">正在核对钱包与应用凭证…</p>
    <template v-if="period">
      <div class="metadata">
        <span>{{ period.from }} 至 {{ period.to }}</span>
        <span>{{ period.zone }}</span>
        <span>已提交数据截至 {{ stamp(period.asOf) }}</span>
      </div>
      <div
        v-if="
          period.partialHistory ||
          (totals && totals.incomingPoints == null) ||
          incomplete ||
          period.gapFrom != null ||
          statement?.live.reconciling
        "
        class="warnings"
        role="status"
      >
        <p v-if="period.partialHistory">
          历史证据不足。钱包从 {{ stamp(period.enabledAt) }} 开始独立记账。{{
            period.coveredFrom
              ? "下列金额仅覆盖启用后的部分。"
              : "所选期间尚未启用对账。"
          }}
        </p>
        <p v-if="totals && totals.incomingPoints == null">
          相邻记录不连续，无法确认的余额、收支和差额显示为“—”。
        </p>
        <p v-if="period.catchingUp">
          Messages 汇总追赶中。实扣和相关差额暂不下结论，请稍后刷新。
        </p>
        <p v-if="period.missingEvidence">缺少完整的记账证据，暂时无法确认全部实扣。</p>
        <p v-if="period.gapFrom != null">
          业务记录可能缺失，涉及 {{ stamp(period.gapFrom) }} 至
          {{
            period.gapTo == null ? "未知" : stamp(period.gapTo)
          }}。金额相符也无法证明调用记录完整。
        </p>
        <p v-if="statement?.live.reconciling">
          该账户有待确认的资金操作，当前可用余额暂时无法确定。
        </p>
      </div>
      <p v-if="datesChanged" role="status">
        日期已更改，请点击查询。当前仍显示上次查询结果。
      </p>

      <section v-if="totals" class="panel totals">
        <header>
          <h3>期间核对 <small>积分</small></h3>
          <span
            class="status"
            :class="{
              bad: totals.discrepancyDays,
              warn:
                !totals.discrepancyDays && (incomplete || statement?.live.reconciling)
            }"
          >
            {{ state(totals, statement?.live.reconciling)
            }}{{
              totals.discrepancyDays
                ? overview
                  ? " · " + overview.discrepancies + " 个账户"
                  : " · " + totals.discrepancyDays + " 天"
                : ""
            }}
          </span>
        </header>
        <div
          class="metrics"
          :class="{ precise: metrics.some(([, v]) => money(v).length > 12) }"
        >
          <div v-for="[label, value] of metrics" :key="label!">
            <span>{{ label }}</span
            ><strong>{{ money(value) }}</strong>
          </div>
        </div>
        <div class="diff">
          <span v-for="[label, value] of differences" :key="label!"
            >{{ label }}
            <b :class="{ bad: nonzero(value) }">{{ money(value) }}</b>
          </span>
          <small>差异按钱包金额减去凭证金额计算</small>
        </div>
        <div class="sources">
          <dl v-for="(kinds, i) of [positive, negative]" :key="i">
            <dt>{{ i ? "支出凭证" : "收入凭证" }}</dt>
            <dd v-for="kind of kinds" :key="kind">
              <span>{{ sourceNames[kind] }}</span
              ><b>{{
                kind === "llm" && incomplete
                  ? "—"
                  : money(totals.sourcesPoints[kind] ?? "0")
              }}</b>
            </dd>
          </dl>
          <dl>
            <dt>XA LLM 跨期实扣</dt>
            <dd>
              <span>期外完成 · 期内入账</span
              ><b>{{ money(totals.finishedOutsidePoints) }}</b>
            </dd>
            <dd>
              <span>期内完成 · 期外入账</span
              ><b>{{ money(totals.postedOutsidePoints) }}</b>
            </dd>
            <p>按钱包记账日计入支出。跨期金额仅用于解释时间差。</p>
          </dl>
        </div>
      </section>

      <section v-if="overview" class="panel">
        <div class="filters">
          <div>
            <h3>用户钱包</h3>
            <p>
              共 {{ overview.accounts }} 个账户 · {{ overview.discrepancies }} 个有差异
              · {{ overview.totals?.discrepancyDays ?? "—" }} 个异常日期 ·
              {{ overview.reconciling }} 个待确认
            </p>
          </div>
          <form @submit.prevent="submit">
            <label
              >核对状态<select v-model="filter" aria-label="核对状态" @change="submit">
                <option value="all">全部账户</option>
                <option value="difference">存在差异</option>
                <option value="incomplete">证据不足或待确认</option>
              </select></label
            >
            <label
              >用户 ID<input
                v-model.trim="search"
                placeholder="输入完整用户 ID"
                type="search"
                maxlength="9"
            /></label>
            <button :disabled="pending" type="submit">筛选</button>
          </form>
        </div>
        <div class="scroll">
          <table aria-label="按用户核对">
            <thead>
              <tr>
                <th>用户</th>
                <th v-for="[key, label] of columns" :key="key">{{ label }}</th>
                <th>状态</th>
                <th>明细</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row of overview.rows" :key="row.userId">
                <td>
                  <b>{{ row.userId }}</b>
                </td>
                <td
                  v-for="[key, label] of columns"
                  :key="key"
                  :data-label="label"
                  :class="{
                    bad:
                      key === 'balanceDifferencePoints' && nonzero(row.amounts?.[key])
                  }"
                >
                  {{ money(row.amounts?.[key]) }}
                </td>
                <td data-label="状态" :class="{ bad: row.amounts?.discrepancyDays }">
                  {{ state(row.amounts, row.reconciling) }}
                </td>
                <td>
                  <button class="link" @click="select(row.userId)">
                    按日查看<ArrowRight />
                  </button>
                </td>
              </tr>
              <tr v-if="!overview.rows.length">
                <td class="empty" colspan="8">没有符合条件的用户</td>
              </tr>
            </tbody>
          </table>
        </div>
        <footer>
          <span>符合条件 {{ overview.matches }} 个</span>
          <button v-if="previous.length" @click="page(false)">上一页</button>
          <button v-if="overview.nextCursor" @click="page(true)">下一页</button>
        </footer>
      </section>

      <template v-if="statement">
        <aside class="live">
          <b>当前钱包 · 积分</b>
          <span
            >已结算
            {{
              statement.live.reconciling
                ? "待确认"
                : money(statement.live.settledPoints)
            }}</span
          >
          <span>待结算 {{ money(statement.live.pendingPoints) }}</span>
          <span
            >预留 {{ money(statement.live.reservedPoints) }}
            <template
              v-if="statement.live.heldPoints && statement.live.heldPoints !== '0'"
            >
              · 含视频 {{ money(statement.live.heldPoints) }}</template
            >
          </span>
          <span>可用 {{ money(statement.live.availablePoints) }}</span>
        </aside>
        <section v-if="statement.days.length" class="panel">
          <header>
            <h3>每日收支</h3>
            <small>点击凭证查看分项和原始记录</small>
          </header>
          <div class="scroll">
            <table aria-label="按日核对">
              <thead>
                <tr>
                  <th>记账日</th>
                  <th v-for="[key, label] of columns" :key="key">{{ label }}</th>
                  <th>流入差异</th>
                  <th>流出差异</th>
                  <th>明细</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="row of statement.days"
                  :key="row.day"
                  :class="{ selected: row.day === day }"
                >
                  <td>
                    {{ row.day
                    }}<span v-if="row.amounts.brokenContinuity" class="bad">
                      · 余额不连续</span
                    >
                  </td>
                  <td
                    v-for="[key, label] of columns"
                    :key="key"
                    :data-label="label"
                    :class="{
                      bad:
                        key === 'balanceDifferencePoints' && nonzero(row.amounts[key])
                    }"
                  >
                    {{ money(row.amounts[key]) }}
                  </td>
                  <td
                    data-label="流入差异"
                    :class="{ bad: nonzero(row.amounts.incomingDifferencePoints) }"
                  >
                    {{ money(row.amounts.incomingDifferencePoints) }}
                  </td>
                  <td
                    data-label="流出差异"
                    :class="{ bad: nonzero(row.amounts.outgoingDifferencePoints) }"
                  >
                    {{ money(row.amounts.outgoingDifferencePoints) }}
                  </td>
                  <td>
                    <button class="link" @click="inspect(row.day)">
                      凭证<ArrowRight />
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </template>

      <section v-if="day" ref="detail" class="panel">
        <header>
          <h3>{{ day }} · 原始凭证</h3>
          <select v-model="source" aria-label="凭证来源" @change="inspect(day, source)">
            <option value="all">全部入账来源</option>
            <option v-for="(name, kind) of sourceNames" :key="kind" :value="kind">
              {{ name }}
            </option>
            <option value="finished">XA LLM · 按完成日查</option>
          </select>
        </header>
        <div v-if="daily" class="diff">
          <span>记账日汇总 · 积分</span>
          <button
            v-for="(value, key) in daily.sourcesPoints"
            :key="key"
            class="link"
            @click="inspect(day, String(key))"
          >
            {{ sourceNames[key] ?? key }} {{ money(value) }}
          </button>
          <span v-if="!Object.keys(daily.sourcesPoints).length">{{
            detailIncomplete ? "部分凭证尚未确认" : "当日汇总无分项"
          }}</span>
        </div>
        <p v-if="detailError" role="alert" class="error">{{ detailError }}</p>
        <p v-else-if="pending" role="status">正在读取原始凭证…</p>
        <template v-else-if="receipts">
          <p>
            本次读取截至 {{ stamp(receipts.period.asOf, receipts.period) }} ·
            {{
              source === "finished"
                ? "按完成日筛选，仅含已实扣的对话和视频"
                : "按记账日筛选"
            }}
          </p>
          <p
            v-if="receipts.rawDebitPoints != null"
            :class="{
              bad:
                receipts.projectedDebitPoints != null &&
                receipts.projectedDebitPoints !== receipts.rawDebitPoints
            }"
          >
            Messages 当日原始实扣 {{ money(receipts.rawDebitPoints) }} · 汇总实扣
            {{ money(receipts.projectedDebitPoints) }}
            <strong
              v-if="
                receipts.projectedDebitPoints != null &&
                receipts.projectedDebitPoints !== receipts.rawDebitPoints
              "
              >汇总与原始凭证不符</strong
            >
          </p>
          <div class="scroll">
            <table aria-label="原始凭证">
              <thead>
                <tr>
                  <th>来源</th>
                  <th>变动 · 积分</th>
                  <th>业务时间</th>
                  <th>记账日</th>
                  <th>关联用户或任务</th>
                  <th>凭证 ID</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row of receipts.rows" :key="row.source + row.id">
                  <td>{{ sourceNames[row.source] ?? row.source }}</td>
                  <td data-label="变动 · 积分">{{ money(row.amountPoints) }}</td>
                  <td data-label="业务时间">
                    {{ stamp(row.occurredAt, receipts.period) }}
                  </td>
                  <td data-label="记账日">
                    {{ row.postingDay ?? "证据不足" }}
                    <b
                      v-if="
                        (row.source === 'llm' || row.source === 'video') &&
                        row.postingDay &&
                        siteDay(
                          row.occurredAt,
                          receipts.period.zone,
                          receipts.period.fixedSeconds
                        ) !== row.postingDay
                      "
                      class="warn"
                      >跨日</b
                    >
                  </td>
                  <td data-label="关联用户或任务">{{ row.related || "—" }}</td>
                  <td data-label="凭证 ID">
                    <code>{{ row.id }}</code>
                  </td>
                </tr>
                <tr v-if="!receipts.rows.length">
                  <td class="empty" colspan="6">当天没有符合条件的已入账凭证</td>
                </tr>
              </tbody>
            </table>
          </div>
          <footer>
            <button v-if="receiptPrevious.length" @click="receiptPage(false)">
              上一页
            </button>
            <button v-if="receipts.nextCursor" @click="receiptPage(true)">
              下一页
            </button>
          </footer>
        </template>
      </section>
    </template>
  </section>
</template>

<style scoped>
.reconciliation {
  display: grid;
  gap: 16px;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
  font-size: 14px;
  font-variant-numeric: tabular-nums;
  color: var(--rv-text);
  padding-bottom: 24px;
}
header,
.toolbar,
form,
.live,
.metadata,
.diff,
footer,
.filters,
dd {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}
header,
.filters,
dd {
  justify-content: space-between;
}
h2,
h3,
p,
dl,
dd {
  margin: 0;
}
h2 {
  font-size: 22px;
  letter-spacing: -0.02em;
}
h3 {
  font-size: 16px;
}
h2 small,
h3 small {
  margin-left: 4px;
  font-weight: 500;
  font-size: 13px;
}
p,
small,
.metadata,
footer,
label,
.metrics span,
dt {
  color: var(--rv-muted);
  font-size: 13px;
  line-height: 1.6;
}
form {
  align-items: end;
  gap: 10px;
}
label {
  display: grid;
  gap: 4px;
}
button,
input,
select {
  font: inherit;
  color: inherit;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  padding: 7px 12px;
  min-height: 36px;
  background: var(--el-bg-color);
}
label input,
label select {
  color: var(--rv-text);
}
button {
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
button:hover:not(:disabled) {
  color: var(--el-color-primary);
  border-color: currentColor;
}
button.primary {
  background: var(--el-color-primary);
  color: #fff;
  border-color: transparent;
}
button.primary:hover:not(:disabled) {
  color: white;
  background: var(--el-color-primary-dark-2);
}
button.link {
  border: 0;
  padding: 0;
  min-height: 24px;
  color: var(--el-color-primary);
  background: none;
}
button.link:hover {
  text-decoration: underline;
}
button.back {
  margin-bottom: 5px;
}
button:disabled {
  cursor: wait;
  opacity: 0.65;
}
svg {
  width: 15px;
  height: 15px;
}
.panel {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
  min-width: 0;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 10px;
  padding: 20px;
}
.status {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-color-success);
}
.status::before {
  content: "";
  display: inline-block;
  width: 7px;
  height: 7px;
  background: currentColor;
  border-radius: 50%;
  margin-right: 7px;
}
.metrics {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 16px;
}
.metrics strong {
  display: block;
  font-size: clamp(18px, 1.7vw, 26px);
  font-weight: 600;
  letter-spacing: -0.02em;
  overflow-wrap: anywhere;
  margin-top: 4px;
}
.live,
.diff {
  padding: 12px 14px;
  background: var(--el-fill-color-light);
  border-radius: 7px;
  font-size: 13px;
  gap: 12px 24px;
}
.diff small {
  margin-left: auto;
}
.diff b {
  margin-left: 6px;
}
.sources {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 24px;
}
dt {
  margin-bottom: 6px;
}
dd {
  font-size: 13px;
  gap: 6px;
  line-height: 1.9;
}
dd b {
  font-weight: 500;
  overflow-wrap: anywhere;
}
dl p {
  margin-top: 8px;
}
.scroll {
  overflow: auto;
}
table {
  border-collapse: collapse;
  width: 100%;
  font-size: 13px;
  white-space: nowrap;
}
th,
td {
  text-align: right;
  padding: 11px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
th:first-child,
td:first-child {
  text-align: left;
}
th {
  background: var(--el-fill-color-light);
  font-weight: 500;
  color: var(--rv-muted);
}
tr.selected,
tr:hover {
  background: var(--el-color-primary-light-9);
}
td.empty {
  padding: 26px;
  text-align: center;
  color: var(--rv-muted);
}
footer {
  justify-content: flex-end;
}
footer span {
  margin-right: auto;
}
footer:empty {
  display: none;
}
.warn,
.warnings p {
  color: var(--el-color-warning-dark-2);
}
.warnings {
  padding: 10px 14px;
  background: var(--el-color-warning-light-9);
  border-left: 3px solid var(--el-color-warning);
}
.bad,
.error {
  color: var(--el-color-danger);
  font-weight: 600;
}
@media (max-width: 1100px) {
  .metrics {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .sources {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
.metrics.precise {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 210px), 1fr));
}
.metrics.precise strong {
  font-size: 17px;
}
@media (max-width: 820px) {
  table,
  tbody {
    display: block;
    white-space: normal;
  }
  thead {
    position: absolute;
    clip-path: inset(50%);
    width: 1px;
    height: 1px;
    overflow: hidden;
  }
  tbody tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    padding: 10px;
    border-top: 1px solid var(--el-border-color);
  }
  td {
    display: flex;
    justify-content: space-between;
    gap: 12px;
    padding: 5px 0;
    border: 0;
    overflow-wrap: anywhere;
  }
  td:first-child {
    font-weight: 600;
    padding-bottom: 8px;
  }
  td:last-child:not([data-label]) {
    justify-content: flex-end;
  }
  td[data-label]::before {
    content: attr(data-label);
    flex: none;
    color: var(--rv-muted);
    font-weight: 400;
  }
  td.empty {
    justify-content: center;
  }
  td code {
    font-size: 12px;
    word-break: break-all;
  }
}
@media (max-width: 650px) {
  .panel {
    padding: 13px;
  }
  .metrics,
  .metrics.precise {
    grid-template-columns: minmax(0, 1fr);
    gap: 8px;
  }
  .metrics > div {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
  }
  .metrics span {
    flex: none;
  }
  .metrics strong {
    font-size: 16px;
    text-align: right;
    margin: 0;
  }
  .sources {
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
  }
  .metadata {
    gap: 4px 12px;
  }
  form {
    width: 100%;
  }
  input,
  select {
    padding: 7px;
    max-width: 100%;
    min-width: 0;
  }
  label {
    flex: 1;
    min-width: 126px;
  }
  .diff small {
    margin: 0;
  }
}
</style>
