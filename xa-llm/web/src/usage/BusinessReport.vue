<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { ArrowLeft, Refresh, Search } from "@element-plus/icons-vue";
import { siteTime } from "@/report-calendar";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { number } from "./usage";
import { historySchema, until, points, type Line, type Page } from "./history";
import {
  businessSchema,
  coverage,
  criteria,
  differenceLabels,
  inclusive,
  issues,
  sortNames,
  title,
  tokens,
  views,
  walletStates,
  type BusinessReport,
  type Axis,
  type Subject,
  type BusinessRow
} from "./business";
import BusinessMetrics from "./BusinessMetrics.vue";
import CallDetail from "./CallDetail.vue";
import CallTable from "./CallTable.vue";

const props = defineProps<{ base: string; canOpenWallet?: boolean }>();
const emit = defineEmits<{ wallet: [id: string, from: string, to: string] }>();
const { request } = useWorkspaceApi();
const report = shallowRef<BusinessReport>();
const summary = ref<HTMLElement>(),
  objects = ref<HTMLElement>();
const period = computed(() => report.value?.period);
const totals = computed(() => report.value?.selected?.totals ?? report.value?.global);
const wallet = computed(() => report.value?.wallet);
const from = ref(""),
  to = ref(""),
  search = ref(""),
  issue = ref<keyof typeof issues>("all"),
  sort = ref("value");
const message = ref(""),
  error = ref(""),
  loading = ref(false),
  precise = ref(false);
const day = ref(""),
  detailIssue = ref<keyof typeof issues>("all"),
  detailError = ref("");
const detail = shallowRef<Page>(),
  focus = shallowRef<Line>(),
  detailPanel = ref<HTMLElement>();
const stack = ref<(string | undefined)[]>([]),
  detailStack = ref<(string | undefined)[]>([]);
type Query = {
  axis: Axis;
  subject?: Subject;
  search: string;
  sort: string;
  issue: keyof typeof issues;
  cursor?: string;
};
let applied: Query = { axis: "user", search: "", sort: "value", issue: "all" };
const parents = ref<Query[]>([]);
let current: AbortController | undefined, detailCursor: string | undefined;
const axis = ref<Axis>("user");
const showingRoster = computed(
  () => axis.value === "agent" && !!report.value?.selected
);
const dirty = computed(
  () =>
    period.value &&
    (from.value !== period.value.from || to.value !== inclusive(period.value.to))
);
const money = (value?: string | null) =>
  value?.startsWith("-")
    ? "−" + points(value.slice(1), precise.value)
    : points(value, precise.value);
function label(row: BusinessRow) {
  const id = title(row.subject);
  return row.name && row.name !== id ? row.name + " · " + id : id;
}
function stamp(time?: number | null) {
  return time == null || !period.value
    ? "—"
    : siteTime(time, period.value.zone, period.value.fixedSeconds);
}
function resetDetail() {
  focus.value = undefined;
  day.value = "";
  detail.value = undefined;
  detailError.value = "";
  detailStack.value = [];
  detailCursor = undefined;
}
function failure(e: unknown) {
  if (e instanceof WorkspaceApiError) {
    if (e.status === 401 || e.status === 403) {
      report.value = undefined;
      resetDetail();
      return "当前登录已失效或不再具备项目对账权限。";
    }
    if (e.status === 400) return "请检查所选日期与筛选条件，或重新查询已失效的快照。";
    if (e.code === "usage_building")
      return "所选日期正在重建，暂时没有完整汇总。可先查询近期记录。";
    if (e.status === 429) return "报表资源繁忙，请稍后重新查询。";
    if (e.status === 422) return "本次查询超过读取预算，请缩小日期范围重查。";
    return e.message;
  }
  return "无法取得完整的对账结果，请稍后重新查询。";
}
async function read(query: Query, fresh = false, keep = false) {
  current?.abort();
  const controller = (current = new AbortController());
  const signal = controller.signal;
  resetDetail();
  const old = report.value;
  let start = old?.period.from,
    end = old?.period.to;
  if (fresh && (from.value || to.value)) {
    if (
      !from.value ||
      !to.value ||
      to.value < from.value ||
      Date.parse(to.value) - Date.parse(from.value) > 61 * 86400000
    ) {
      loading.value = false;
      error.value = "请选择连续 1 至 62 个自然日。";
      return;
    }
    start = from.value;
    end = until(to.value);
  }
  loading.value = true;
  error.value = message.value = "";
  const args = new URLSearchParams({
    groupBy: query.axis,
    sort: query.sort,
    issue: query.issue,
    ...criteria(query.subject)
  });
  if (start && end) {
    args.set("from", start);
    args.set("to", end);
  }
  if (query.search) args.set("search", query.search);
  if (query.cursor) args.set("cursor", query.cursor);
  else if (!fresh && old) args.set("snapshot", old.snapshot);
  const load = async () =>
    businessSchema.parse(
      await request(props.base, signal, "/usage/reconciliation?" + args)
    );
  try {
    let result: BusinessReport;
    try {
      result = await load();
    } catch (e) {
      if (signal.aborted || !(e instanceof WorkspaceApiError) || e.status !== 409)
        throw e;
      args.delete("cursor");
      args.delete("snapshot");
      query = { ...query, cursor: undefined };
      keep = false;
      result = await load();
      if (!signal.aborted)
        message.value = "期间内有新记录，已重新读取全部合计和第一页。";
    }
    if (signal.aborted) return;
    if (!keep) stack.value = [];
    const moved = query.subject !== applied.subject;
    applied = query;
    report.value = result;
    axis.value = query.axis;
    from.value = result.period.from;
    to.value = inclusive(result.period.to);
    search.value = query.search;
    sort.value = query.sort;
    issue.value = query.issue;
    if (moved) {
      await nextTick();
      if (!signal.aborted) summary.value?.scrollIntoView?.({ block: "start" });
    }
  } catch (e) {
    if (!signal.aborted) {
      error.value = failure(e);
      report.value = undefined;
      stack.value = [];
      parents.value = [];
    }
  } finally {
    if (!signal.aborted) loading.value = false;
  }
}
function refresh() {
  parents.value = [];
  void read(
    {
      ...applied,
      cursor: undefined,
      search: search.value.trim(),
      sort: sort.value,
      issue: issue.value
    },
    true
  );
}
function switchView(value: Axis) {
  parents.value = [];
  void read({ axis: value, issue: issue.value, search: "", sort: sort.value });
}
function open(row: BusinessRow) {
  if (applied.subject && !showingRoster.value) {
    if (title(row.subject) === title(applied.subject)) {
      void inspect("period", applied.issue);
      return;
    }
  } else parents.value.push({ ...applied, cursor: undefined });
  void read({
    axis: row.subject.userId ? "user" : axis.value,
    subject: row.subject,
    sort: sort.value,
    search: "",
    issue: applied.issue
  });
}
function back() {
  const target = parents.value.pop();
  void read(
    target ?? { axis: axis.value, sort: sort.value, search: "", issue: applied.issue }
  );
}
function filter() {
  void read({
    ...applied,
    cursor: undefined,
    search: search.value.trim(),
    sort: sort.value,
    issue: issue.value
  });
}
function page(next: boolean) {
  if (next) stack.value.push(applied.cursor);
  void read(
    {
      ...applied,
      cursor: next ? (report.value?.nextCursor ?? undefined) : stack.value.pop()
    },
    false,
    true
  );
}
async function inspect(
  date: string,
  kind: keyof typeof issues,
  example?: string | null,
  cursor?: string,
  keep = false
) {
  if (!report.value) return;
  current?.abort();
  const signal = (current = new AbortController()).signal;
  day.value = date;
  detailIssue.value = kind;
  detailCursor = cursor;
  if (!keep) detailStack.value = [];
  loading.value = true;
  detail.value = undefined;
  focus.value = undefined;
  detailError.value = "";
  const args = new URLSearchParams({
    reconciliation: report.value.snapshot,
    issue: kind,
    ...criteria(applied.subject)
  });
  if (date !== "period") args.set("day", date);
  if (example) args.set("example", example);
  if (cursor) args.set("cursor", cursor);
  try {
    const result = historySchema.parse(
      await request(props.base, signal, "/usage/history?" + args)
    );
    if (signal.aborted) return;
    detail.value = result;
    if (example) focus.value = result.rows[0];
  } catch (e) {
    if (!signal.aborted) {
      const text = failure(e);
      if (!report.value) error.value = text;
      else detailError.value = text;
    }
  } finally {
    if (!signal.aborted) {
      loading.value = false;
      await nextTick();
      detailPanel.value?.scrollIntoView?.({ block: "nearest" });
    }
  }
}
function more(next: boolean) {
  if (next) detailStack.value.push(detailCursor);
  void inspect(
    day.value,
    detailIssue.value,
    null,
    next ? (detail.value?.nextCursor ?? undefined) : detailStack.value.pop(),
    true
  );
}
const checks = computed(() =>
  report.value
    ? ([
        ["全局", report.value.global],
        ["全部用户", report.value.users],
        ["代理商及其他归属", report.value.agents],
        ["实例及未归属", report.value.instances]
      ] as const)
    : []
);
const metric = ref<"valuePoints" | "consumptionPoints" | "debitedPoints" | "requests">(
  "valuePoints"
);
const bars = computed(() => {
  const values = report.value?.trend.map((d) => d.totals[metric.value]) ?? [];
  // Only the height is approximate. Keep the original decimal string for all amounts.
  const max = Math.max(0, ...values.map((n) => Number(n)));
  return values.map((n) => ({
    label: typeof n === "number" ? number(n) : points(n, true),
    unknown: n == null,
    height: n == null || !max ? 0 : (100 * Number(n)) / max
  }));
});
onMounted(refresh);
onBeforeUnmount(() => current?.abort());
</script>
<template>
  <section class="business" aria-label="业务对账" :aria-busy="loading">
    <header class="line">
      <div>
        <h2>业务对账</h2>
        <small>Messages 和 Responses · 按服务完成日统计，视频任务单独记录</small>
      </div>
      <form @submit.prevent="refresh">
        <label>开始日期<input v-model="from" type="date" required /></label>
        <label>结束日期<input v-model="to" type="date" required /></label>
        <button class="llm-button primary-action" :disabled="loading">
          <Refresh />{{ dirty || !report ? "查询" : "刷新" }}
        </button>
      </form>
    </header>
    <p v-if="error" role="alert" class="notice">
      {{ error }}
      <button type="button" class="llm-text" @click="refresh">重新查询</button>
    </p>
    <p v-if="message" role="status" class="notice">{{ message }}</p>
    <p v-if="loading && !report" role="status">正在读取业务证据…</p>
    <template v-if="report && period && totals">
      <div class="line">
        <div class="switch" aria-label="业务视角">
          <button
            v-for="(name, key) in views"
            :key="key"
            :aria-pressed="axis === key"
            :disabled="loading"
            @click="switchView(key)"
          >
            {{ name }}
          </button>
        </div>
        <button class="llm-text" @click="objects?.scrollIntoView?.({ block: 'start' })">
          查看{{ showingRoster ? "客户" : views[axis] }}明细 ·
          {{ number(report.matches) }} 项
        </button>
      </div>
      <div class="line">
        <small
          >{{ period.from }} 至 {{ inclusive(period.to) }} · {{ period.zone }} ·
          读取时间 {{ stamp(period.asOf) }} · 汇总更新
          {{ stamp(period.aggregatedAt) }}</small
        >
        <label><input v-model="precise" type="checkbox" />完整金额精度</label>
      </div>
      <aside
        v-if="
          period.gap ||
          period.partialHistory ||
          period.catchingUp ||
          period.settlementPending ||
          dirty
        "
        class="notice"
        role="status"
      >
        <p v-if="dirty">日期已修改，点击查询后更新。当前显示上次结果。</p>
        <p v-if="period.gap">
          业务记录可能缺失。{{
            period.gapFrom != null
              ? stamp(period.gapFrom) + " 至 " + stamp(period.gapTo)
              : "存储状态异常。"
          }}
          金额一致也无法证明全部调用已被记录。
        </p>
        <p v-if="period.partialHistory">
          期间包含启用前的历史，以下仅统计已保存的调用。记录起点
          {{ stamp(period.createdAt) }}。
        </p>
        <p v-if="period.catchingUp">
          汇总追赶中，仅显示已处理的部分，暂不确认本期差异。
        </p>
        <p v-if="period.settlementPending">存在待确认的结算，实扣仅包含已提交金额。</p>
      </aside>
      <section ref="summary" class="llm-panel block summary">
        <div class="line">
          <h2>
            {{ report.selected ? label(report.selected) : "全局业务" }}
            <small>积分</small>
          </h2>
          <div class="line">
            <button
              v-if="report.selected"
              class="llm-text"
              :disabled="loading"
              @click="back"
            >
              <ArrowLeft />返回{{
                parents.length > 1 ? "客户列表" : "全部" + views[axis]
              }}
            </button>
            <button
              class="llm-text"
              :disabled="loading"
              @click="inspect('period', issue)"
            >
              查看原始调用{{ issue === "all" ? "" : " · " + issues[issue] }}
            </button>
          </div>
        </div>
        <BusinessMetrics :totals="totals" :precise="precise" />
        <details
          class="checks"
          :open="report.differences.length > 0 && !period.catchingUp"
        >
          <summary>
            全局三视角核对 ·
            <b :class="{ bad: report.differences.length && !period.catchingUp }">
              {{
                period.catchingUp
                  ? "汇总追赶中"
                  : report.differences.length
                    ? "存在差异"
                    : "已保存记录的合计一致"
              }}</b
            >
          </summary>
          <div class="scroll">
            <table aria-label="全局三视角合计">
              <thead>
                <tr>
                  <th>视角</th>
                  <th>请求</th>
                  <th>成功</th>
                  <th>已知 Token</th>
                  <th>标准价值</th>
                  <th>消费计价</th>
                  <th>实际扣款</th>
                  <th>异常或缺证</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="[kind, t] in checks" :key="kind">
                  <td>{{ kind }}</td>
                  <td data-label="请求">{{ number(t.requests) }}</td>
                  <td data-label="成功">{{ number(t.completed) }}</td>
                  <td data-label="已知 Token">{{ tokens(t.tokens) }}</td>
                  <td data-label="标准价值">
                    {{ money(t.valuePoints)
                    }}<small v-if="t.priorValueUsd != null"
                      >历史 {{ t.priorValueUsd }} USD</small
                    >
                  </td>
                  <td data-label="消费计价">{{ money(t.consumptionPoints) }}</td>
                  <td data-label="实际扣款">{{ money(t.debitedPoints) }}</td>
                  <td data-label="异常或缺证">{{ number(t.anomalies) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <ul
            v-if="!period.catchingUp && report.differences.length"
            class="bad differences"
          >
            <li
              v-for="d in report.differences"
              :key="[d.day, d.view, d.field].join('/')"
            >
              {{ d.day ?? "全期" }} · {{ views[d.view] }} ·
              {{ differenceLabels[d.field] ?? d.field }} · 全局
              {{ d.expected ?? "—" }}，该视角 {{ d.actual ?? "—" }}
            </li>
          </ul>
          <small
            >按天核对全部记录，列表筛选不影响合计。整条漏记或执行身份记录错误仍需核实原始证据。</small
          >
        </details>
      </section>
      <section
        v-if="wallet && props.canOpenWallet && report.selected?.subject.userId"
        class="llm-panel block"
      >
        <div class="line">
          <h2>
            实扣期间核对 <small>{{ wallet.zone }}</small>
          </h2>
          <button
            class="llm-text"
            @click="
              emit(
                'wallet',
                report.selected.subject.userId,
                period.from,
                inclusive(period.to)
              )
            "
          >
            进入钱包对账
          </button>
        </div>
        <p v-if="wallet.status !== 'ready'" class="notice">
          {{ walletStates[wallet.status] }}
        </p>
        <template v-if="wallet.status === 'ready' || wallet.completedPoints != null">
          <div class="line amounts">
            <span
              >业务完成日 <b>{{ money(wallet.businessPoints) }}</b></span
            >
            <span
              >钱包日历完成日 <b>{{ money(wallet.completedPoints) }}</b></span
            >
            <span
              >实际入账日 <b>{{ money(wallet.postedPoints) }}</b></span
            >
          </div>
          <small v-if="wallet.status === 'ready'"
            >日历差额 {{ money(wallet.calendarDifferencePoints) }} · 期外完成期内入账
            {{ money(wallet.postedFromOutsidePoints) }} · 期内完成期外入账
            {{ money(wallet.postedLaterPoints) }} · 入账差额
            {{ money(wallet.postingDifferencePoints) }}</small
          >
        </template>
      </section>
      <section class="llm-panel block">
        <div class="line">
          <h2>每日趋势</h2>
          <select v-model="metric" aria-label="趋势指标">
            <option value="valuePoints">标准价值</option>
            <option value="consumptionPoints">消费计价</option>
            <option value="debitedPoints">实际扣款</option>
            <option value="requests">请求数</option>
          </select>
        </div>
        <div class="plot">
          <button
            v-for="(d, i) in report.trend"
            :key="d.day"
            :title="d.day + ' · ' + bars[i]?.label"
            :aria-label="d.day + ' · ' + bars[i]?.label"
            :disabled="loading"
            :class="{ selected: day === d.day }"
            @click="inspect(d.day, 'all')"
          >
            <i v-if="!bars[i]?.unknown" :style="{ height: bars[i]?.height + '%' }"></i>
          </button>
        </div>
        <div class="line">
          <small>{{ period.from }}</small
          ><small>点击日期查看原始调用</small><small>{{ inclusive(period.to) }}</small>
        </div>
        <details>
          <summary>每日收支与异常 · {{ report.trend.length }} 天</summary>
          <div class="scroll">
            <table aria-label="每日业务明细">
              <thead>
                <tr>
                  <th>完成日</th>
                  <th>成功 / 请求</th>
                  <th>标准价值</th>
                  <th>消费计价</th>
                  <th>实际扣款</th>
                  <th>覆盖率</th>
                  <th>异常或缺证</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="d in report.trend" :key="d.day">
                  <td>
                    <button class="llm-text" @click="inspect(d.day, 'all')">
                      {{ d.day }}
                    </button>
                  </td>
                  <td data-label="成功 / 请求">
                    {{ number(d.totals.completed) }} / {{ number(d.totals.requests) }}
                  </td>
                  <td data-label="标准价值">
                    {{ money(d.totals.valuePoints)
                    }}<small v-if="d.totals.priorValueUsd != null"
                      >历史 {{ d.totals.priorValueUsd }} USD</small
                    >
                  </td>
                  <td data-label="消费计价">{{ money(d.totals.consumptionPoints) }}</td>
                  <td data-label="实际扣款">{{ money(d.totals.debitedPoints) }}</td>
                  <td data-label="覆盖率">{{ coverage(d.totals) }}</td>
                  <td data-label="异常或缺证">
                    <button
                      v-if="d.totals.anomalies"
                      class="llm-text"
                      @click="inspect(d.day, 'anomaly')"
                    >
                      {{ number(d.totals.anomalies) }} 次
                    </button>
                    <span v-else>0</span>
                    <button
                      v-if="d.example"
                      class="llm-text example"
                      @click="inspect(d.day, 'anomaly', d.example)"
                    >
                      示例
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>
      <section ref="objects" class="llm-panel block summary">
        <div class="line">
          <small
            >{{ showingRoster ? "名下客户" : "全部" + views[axis] }} · 匹配
            {{ number(report.matches) }} 项</small
          >
        </div>
        <form @submit.prevent="filter">
          <input
            v-model="search"
            type="search"
            aria-label="查找业务对象"
            :placeholder="axis === 'instance' ? 'Host 或 Provider' : '名称或用户 ID'"
            maxlength="128"
          />
          <select v-model="issue" aria-label="筛选业务对象" @change="filter">
            <option v-for="(name, key) in issues" :key="key" :value="key">
              {{ name }}
            </option>
          </select>
          <select v-model="sort" aria-label="业务排序" @change="filter">
            <option v-for="(name, key) in sortNames" :key="key" :value="key">
              {{ name }}从高到低
            </option>
          </select>
          <button class="llm-button" :disabled="loading"><Search />查找</button>
        </form>
        <small v-if="issue !== 'all'"
          >列表保留符合条件的对象，金额仍为对象全期合计。点击明细核查对应调用。</small
        >
        <div class="scroll">
          <table aria-label="业务贡献">
            <thead>
              <tr>
                <th>{{ showingRoster ? "客户" : views[axis] }}</th>
                <th>成功 / 请求</th>
                <th>Token</th>
                <th>标准价值</th>
                <th>消费计价</th>
                <th>实际扣款</th>
                <th>覆盖率</th>
                <th>异常或缺证</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in report.rows" :key="title(r.subject)">
                <td>
                  <button class="llm-text" :disabled="loading" @click="open(r)">
                    {{ label(r) }}
                  </button>
                </td>
                <td data-label="成功 / 请求">
                  {{ number(r.totals.completed) }} / {{ number(r.totals.requests) }}
                </td>
                <td data-label="Token">{{ tokens(r.totals.tokens) }}</td>
                <td data-label="标准价值">
                  {{ money(r.totals.valuePoints)
                  }}<small v-if="r.totals.priorValueUsd != null"
                    >历史 {{ r.totals.priorValueUsd }} USD</small
                  >
                </td>
                <td data-label="消费计价">{{ money(r.totals.consumptionPoints) }}</td>
                <td data-label="实际扣款">{{ money(r.totals.debitedPoints) }}</td>
                <td data-label="覆盖率">{{ coverage(r.totals) }}</td>
                <td data-label="异常或缺证" :class="{ bad: r.totals.anomalies }">
                  {{ number(r.totals.anomalies) }}
                </td>
              </tr>
              <tr v-if="!report.rows.length">
                <td colspan="8">当前范围内没有匹配的业务对象。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <footer>
          <button v-if="stack.length" class="llm-text" @click="page(false)">
            上一页
          </button>
          <button v-if="report.nextCursor" class="llm-text" @click="page(true)">
            下一页
          </button>
        </footer>
      </section>
      <section v-if="day" ref="detailPanel" class="llm-panel block">
        <div class="line">
          <h2>{{ day === "period" ? "全期" : day }} · 原始调用</h2>
          <select
            v-model="detailIssue"
            aria-label="筛选原始调用"
            @change="inspect(day, detailIssue)"
          >
            <option v-for="(name, key) in issues" :key="key" :value="key">
              {{ name }}
            </option>
          </select>
        </div>
        <small
          >与本次业务核对共用截止点 ·
          {{ report.selected ? label(report.selected) : "全局" }}</small
        >
        <p v-if="detailError" role="alert" class="notice">{{ detailError }}</p>
        <p v-else-if="loading" role="status">读取中…</p>
        <template v-if="detail">
          <p v-if="detail.gap" class="notice">
            存储记录可能缺失，无法证明本次列表完整。
          </p>
          <CallTable
            v-if="detail.rows.length"
            :rows="detail.rows"
            :calendar="period"
            global
            trace
            :expanded="false"
            @select="focus = $event"
          />
          <p v-if="detail.scanLimited" role="status" class="notice">
            本批扫描已达上限，仍有记录待核。继续查询可从当前进度向前查看。
          </p>
          <p v-else-if="!detail.rows.length">已查到本次范围末尾，没有更多匹配调用。</p>
          <footer>
            <button v-if="detailStack.length" class="llm-text" @click="more(false)">
              上一页
            </button>
            <button v-if="detail.nextCursor" class="llm-text" @click="more(true)">
              {{ detail.scanLimited ? "继续查询" : "下一页" }}
            </button>
          </footer>
        </template>
        <CallDetail
          v-if="focus"
          :call="focus.call"
          :calendar="period"
          :line="focus"
          admin
          global
          :trace="false"
          :preview="false"
          @close="focus = undefined"
        />
      </section>
    </template>
  </section>
</template>
<style scoped src="./usage.css"></style>
<style scoped>
.business,
.block {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 14px;
  font-size: 14px;
  line-height: 1.5;
}
.business {
  min-width: 0;
}
.block {
  padding: clamp(14px, 2vw, 23px);
}
.line,
form,
label,
footer {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 12px;
  align-items: center;
}
.line {
  justify-content: space-between;
}
.line h2 {
  overflow-wrap: anywhere;
}
footer {
  justify-content: flex-end;
}
footer:empty {
  display: none;
}
.business :is(input:not([type="checkbox"]), select) {
  color: var(--rv-text);
  font: inherit;
  border: 1px solid var(--rv-border-strong);
  background: var(--rv-surface-raised);
  border-radius: 8px;
  padding: 5px 10px;
  min-height: 34px;
  max-width: 100%;
  min-width: 0;
}
.business label {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.business .llm-text {
  display: inline-flex;
  align-items: center;
  text-align: left;
  gap: 4px;
}
.llm-text svg {
  width: 14px;
  height: 14px;
}
.switch {
  display: inline-flex;
  max-width: 100%;
}
.business .switch button {
  padding-inline: 13px;
}
.business p {
  margin: 0;
}
.notice {
  background: var(--rv-primary-soft);
  border-left: 3px solid var(--rv-primary);
  padding: 10px 14px;
  border-radius: 6px;
  font-size: 13px;
}
.bad {
  color: var(--rv-danger, #b34136);
}
.checks {
  border-top: 1px solid var(--rv-border);
  padding-top: 12px;
}
.business details {
  width: 100%;
  margin: 0;
}
.business input[type="checkbox"] {
  width: 16px;
  height: 16px;
  accent-color: var(--rv-primary);
}
.summary {
  scroll-margin-top: 76px;
}
summary {
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
}
summary b {
  color: var(--rv-primary);
}
.differences {
  max-height: 240px;
  overflow: auto;
  overflow-wrap: anywhere;
}
.scroll {
  overflow: auto;
  max-height: 470px;
  margin-top: 6px;
}
table {
  border-collapse: collapse;
  min-width: 100%;
  font-size: 13px;
  white-space: nowrap;
}
td,
th {
  text-align: right;
  padding: 11px 10px;
  border-bottom: 1px solid var(--rv-border);
}
th {
  position: sticky;
  top: 0;
  z-index: 1;
  font-weight: 500;
  background: var(--rv-surface-raised);
  color: var(--rv-text-secondary);
}
tbody tr:hover {
  background: var(--rv-primary-soft);
}
td:first-child,
th:first-child {
  text-align: left;
}
td:first-child {
  min-width: 128px;
  max-width: 230px;
  white-space: normal;
  overflow-wrap: anywhere;
}
td:first-child button {
  max-width: 100%;
}
.example {
  margin-left: 10px;
}
.amounts {
  overflow-wrap: anywhere;
}
.plot {
  height: 94px;
  display: flex;
  gap: clamp(1px, 0.35vw, 6px);
  position: relative;
  border-bottom: 1px solid var(--rv-border);
  background: repeating-linear-gradient(
    0deg,
    transparent 0,
    transparent 30px,
    var(--rv-border) 30px,
    var(--rv-border) 31px
  );
}
.plot button {
  display: flex;
  flex: 1;
  min-width: 0;
  align-items: flex-end;
  justify-content: center;
  height: 100%;
}
.plot i {
  width: 100%;
  max-width: 48px;
  min-height: 2px;
  background: var(--rv-primary);
  border-radius: 4px 4px 0 0;
  opacity: 0.75;
}
.plot button:is(:hover, .selected) i {
  opacity: 1;
}
.plot button:is(:hover, :focus-visible) {
  background: var(--rv-primary-soft);
}
@media (max-width: 640px) {
  .business form label {
    flex: 1;
    min-width: 132px;
  }
  .business input[type="date"] {
    width: 100%;
  }
  .business .switch button {
    padding-inline: 9px;
  }
  .business select {
    font-size: 13px;
  }
  .block {
    gap: 10px;
  }
  form input[type="search"] {
    width: 100%;
  }
  header form .llm-button {
    flex: 1 0 auto;
    padding-inline: 7px;
    white-space: nowrap;
    align-self: flex-end;
  }
  .block form {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .scroll table,
  .scroll tbody {
    display: block;
    width: 100%;
  }
  .scroll thead {
    position: absolute;
    width: 1px;
    height: 1px;
    clip-path: inset(50%);
    overflow: hidden;
  }
  .scroll tbody tr {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
    border-top: 1px solid var(--rv-border);
    padding-block: 12px;
  }
  .scroll tr td {
    padding: 0;
    border: 0;
    text-align: left;
    white-space: normal;
    overflow-wrap: anywhere;
    min-width: 0;
    max-width: none;
    font-variant-numeric: tabular-nums;
  }
  .scroll td:first-child {
    grid-column: 1 / -1;
  }
  .scroll td[data-label]::before {
    content: attr(data-label);
    display: block;
    margin-bottom: 3px;
    font-size: 12px;
    color: var(--rv-text-secondary);
  }
}
</style>
