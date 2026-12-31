<script setup lang="ts">
import ServiceBreakdown from "../shared/ServiceBreakdown.vue";
import { computed, ref, shallowRef, watch, onBeforeUnmount, onMounted } from "vue";
import { useRouter, useRoute, type LocationQueryRaw } from "vue-router";
import {
  Refresh,
  Download,
  ArrowLeft,
  ArrowRight,
  Filter
} from "@element-plus/icons-vue";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { agentDirectory, agentName, type Agent } from "../shared/agents";
import { pagePaths, customerTab, customerTabs } from "../pages";
import { periods, until, points } from "./history";
import { number, percent } from "./usage";
import {
  activities,
  orders,
  customerOutcomes,
  customerPrices,
  detailsSchema,
  pickerSchema,
  overviewSchema,
  rosterSchema,
  exportSchema,
  type Roster,
  type Overview,
  type Details
} from "./customers";
import { canUseConsole } from "@/access-policy";
import { llmIdentity } from "../identity";
import ManageInvitation from "./ManageInvitation.vue";
import ConfirmCustomer from "./ConfirmCustomer.vue";
import CustomerOverview from "./CustomerOverview.vue";

const props = defineProps<{ base: string; admin: boolean }>();
const { request } = useWorkspaceApi();
const route = useRoute(),
  router = useRouter();
const text = (key: string) =>
  typeof route.query[key] === "string" ? (route.query[key] as string) : "";
const choosing = computed(
  () => customerTab(route.query.tab) === "history" && !text("user")
);
const tab = computed(() => (choosing.value ? "list" : customerTab(route.query.tab)));
const analysis = computed(
  () => tab.value === "overview" && !!text("user") && text("view") === "analysis"
);
const ranges = computed(() =>
  analysis.value || tab.value === "history"
    ? { "15m": "近 15 分钟", ...periods }
    : periods
);
const options = () => {
  const period = text("from") && text("to") ? "custom" : text("period");
  const owner = props.admin
    ? text("agentId")
      ? "agent:" + text("agentId")
      : text("customerKind")
    : "";
  return {
    period: Object.hasOwn(ranges.value, period) ? period : "7d",
    from: text("from"),
    to: text("to"),
    owner,
    user: text("user"),
    model: text("model"),
    outcome: text("outcome"),
    consumptionPricing: text("consumptionPricing"),
    search: text("search"),
    activity: text("activity") || "all",
    sort: text("sort") || "consumption"
  };
};
const fields = ref(options()),
  agents = shallowRef<Agent[]>([]);
const overview = shallowRef<Overview>(),
  picker = shallowRef<ReturnType<typeof pickerSchema.parse>>(),
  roster = shallowRef<Roster>(),
  details = shallowRef<Details>();
const directory = computed(() => picker.value ?? roster.value);
function includesUsage(row: {
  userId: string;
  displayName: string;
}): row is Roster["rows"][number] {
  return "usage" in row && "grouped" in row;
}
const report = computed(() => overview.value ?? roster.value ?? details.value);
const active = ref(false),
  error = ref(""),
  directoryError = ref(""),
  exporting = ref(false),
  download = ref(""),
  exportingError = ref(""),
  page = ref(1),
  previous = ref<string[]>([]),
  expanded = ref(false);
let reading: AbortController | undefined;
const lifetime = new AbortController();
let snapshot: { filter: string; value: string } | undefined;
let compareNext = false;
const aligned = ref(false);
const agentById = computed(() => new Map(agents.value.map((a) => [a.userId, a])));
function ownerName(id?: unknown) {
  if (typeof id !== "string") return "直营";
  const account = agentById.value.get(id);
  return account ? agentName(account) : id;
}
async function lookup() {
  if (!props.admin) return;
  try {
    const data = agentDirectory.parse(
      await request(props.base, lifetime.signal, "/agents")
    );
    if (!lifetime.signal.aborted) agents.value = data;
  } catch {
    if (!lifetime.signal.aborted)
      directoryError.value = "代理商名称暂不可用，当前显示用户 ID。";
  }
}
const enrollmentOpen = ref(false);
onMounted(async () => {
  if (
    props.admin ||
    !canUseConsole(llmIdentity.current.value ?? null, "customers.create")
  )
    return;
  try {
    const value = await request(
      props.base,
      lifetime.signal,
      "/enrollments/availability"
    );
    enrollmentOpen.value =
      !!value &&
      typeof value === "object" &&
      "enabled" in value &&
      value.enabled === true;
  } catch {
    enrollmentOpen.value = false;
  }
});
onMounted(lookup);
function common() {
  const f = fields.value;
  const params: Record<string, string> = {};
  if (f.period === "custom") {
    if (
      !f.from ||
      !f.to ||
      f.from > f.to ||
      !Number.isFinite(Date.parse(f.to) - Date.parse(f.from)) ||
      Date.parse(f.to) - Date.parse(f.from) > 61 * 86400000
    )
      throw new RangeError();
    params.from = f.from;
    params.to = f.to;
  } else params.period = f.period;
  if (props.admin && f.owner) {
    if (f.owner.startsWith("agent:")) params.agentId = f.owner.slice(6);
    else params.customerKind = f.owner;
  }
  if (f.user.trim()) params.user = f.user.trim();
  if (tab.value === "history" || analysis.value)
    for (const k of ["model", "outcome", "consumptionPricing"] as const)
      if (f[k].trim()) params[k] = f[k].trim();
  return params;
}
function selected() {
  const params = common();
  const f = fields.value;
  if (tab.value === "list") {
    if (f.search.trim()) params.search = f.search.trim();
    if (f.activity !== "all") params.activity = f.activity;
    if (f.sort !== "consumption") params.sort = f.sort;
  }
  return params;
}
function filter() {
  const values = selected();
  if (values.to) values.to = until(values.to);
  return new URLSearchParams(values).toString();
}
const applied = ref("");
const dirty = computed(() => {
  try {
    return filter() !== applied.value;
  } catch {
    return true;
  }
});
const invalid = "请选择最近 62 个报告日内的有效日期。";
function visit(query: LocationQueryRaw) {
  if (router.resolve({ path: pagePaths.customers, query }).fullPath === route.fullPath)
    void load(true);
  else void router.push({ path: pagePaths.customers, query });
}
function apply() {
  try {
    const params = selected();
    if (choosing.value && params.user) return open("history");
    visit({
      tab: choosing.value ? "history" : tab.value,
      ...params,
      view: analysis.value ? "analysis" : undefined
    });
  } catch {
    error.value = invalid;
  }
}
function open(
  next: keyof typeof customerTabs,
  patch: Record<string, string | undefined> = {}
) {
  try {
    const args = common();
    if (next !== "history" && patch.view !== "analysis") {
      delete args.model;
      delete args.outcome;
      delete args.consumptionPricing;
      if (args.period === "15m") args.period = "7d";
    }
    visit({ tab: next, ...args, ...patch });
  } catch {
    error.value = invalid;
  }
}
function drill(key: "model" | "user", id: string) {
  open(key === "user" ? "overview" : "history", { [key]: id });
}
const shortAnalysis = computed(
  () => !analysis.value && (overview.value?.totals.requests ?? 0) > 50_000
);
function toggleAnalysis() {
  open("overview", {
    view: analysis.value ? undefined : "analysis",
    ...(shortAnalysis.value ? { period: "15m", from: undefined, to: undefined } : {})
  });
}
function reconcile() {
  compareNext = true;
  open("history");
}
function reset() {
  visit({ tab: choosing.value ? "history" : tab.value, period: "7d" });
}
function clear() {
  reading?.abort();
  overview.value = undefined;
  picker.value = undefined;
  roster.value = undefined;
  details.value = undefined;
  download.value = exportingError.value = error.value = "";
  exporting.value = false;
}
watch(dirty, (changed) => {
  if (!changed || !reading) return;
  // A customer name or filter must never label the previous result, even for a slow request.
  clear();
  active.value = false;
  applied.value = "";
});
async function load(fresh = false, at = 1, stack: string[] = []) {
  clear();
  if (fresh) {
    snapshot = undefined;
    aligned.value = false;
  }
  reading = new AbortController();
  const { signal } = reading;
  active.value = true;
  try {
    const query = filter();
    applied.value = query;
    const params = new URLSearchParams(query);
    if (stack.length) params.set("cursor", stack[stack.length - 1]);
    else if (snapshot?.filter === query) params.set("snapshot", snapshot.value);
    const current = tab.value;
    if (choosing.value) {
      const names = new URLSearchParams({ view: "directory", page: String(at) });
      for (const key of ["agentId", "customerKind", "search"]) {
        const value = params.get(key);
        if (value) names.set(key, value);
      }
      const data = await request(props.base, signal, "/customers?" + names);
      if (!signal.aborted) {
        picker.value = pickerSchema.parse(data);
        page.value = at;
      }
      return;
    }
    if (analysis.value) params.set("view", "analysis");
    if (current === "list") params.set("page", String(at));
    const path =
      current === "overview" ? "/statistics" : current === "list" ? "" : "/history";
    const result = await request(
      props.base,
      signal,
      "/customers" + path + "?" + params
    );
    if (signal.aborted) return;
    if (current === "list") roster.value = rosterSchema(props.admin).parse(result);
    else if (current === "overview") overview.value = overviewSchema.parse(result);
    else details.value = detailsSchema.parse(result);
    snapshot = { filter: query, value: report.value!.snapshot };
    page.value = at;
    previous.value = stack;
  } catch (e) {
    if (signal.aborted) return;
    error.value =
      e instanceof WorkspaceApiError
        ? e.message
        : e instanceof RangeError
          ? invalid
          : "客户消费数据暂不可用，请刷新后重试。";
    snapshot = undefined;
  } finally {
    if (!signal.aborted) active.value = false;
  }
}
function downloadRows() {
  if (!report.value || !reading || dirty.value || exporting.value) return;
  void exportCsv(report.value, reading.signal);
}
async function exportCsv(data: Overview | Roster | Details, signal: AbortSignal) {
  exporting.value = true;
  download.value = exportingError.value = "";
  const query = new URLSearchParams(applied.value);
  query.set("snapshot", data.snapshot);
  try {
    const result = exportSchema.parse(
      await request(props.base, signal, "/customers/export?" + query)
    );
    if (signal.aborted || dirty.value) return;
    if (
      ("total" in data && result.rows !== data.total) ||
      ("customers" in data && result.rows !== data.customers)
    )
      throw new WorkspaceApiError("incomplete_export");
    const url = URL.createObjectURL(result.csv);
    const link = document.createElement("a");
    link.href = url;
    link.download = "客户消费_" + date(data.from) + "_" + date(data.to - 1) + ".csv";
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    download.value =
      "已导出 " +
      number(result.rows) +
      " 位客户的汇总" +
      (result.gap ? "，统计可能不完整。" : "。");
  } catch (e) {
    if (!signal.aborted)
      exportingError.value =
        e instanceof WorkspaceApiError ? e.message : "导出失败，未保存文件。请重试。";
  } finally {
    if (!signal.aborted) exporting.value = false;
  }
}
function date(n: number) {
  return new Date(n).toLocaleDateString("sv-SE", { timeZone: report.value?.zone });
}
function stamp(n?: number | null) {
  if (n == null) return "—";
  return (
    date(n) +
    " " +
    new Date(n).toLocaleTimeString("zh-CN", {
      timeZone: report.value?.zone,
      hour12: false
    })
  );
}
watch(
  () => route.fullPath,
  () => {
    if (route.name !== "customers") return;
    fields.value = options();
    aligned.value =
      compareNext && tab.value === "history" && snapshot?.filter === filter();
    if (!aligned.value) snapshot = undefined;
    compareNext = false;
    expanded.value = !!(
      fields.value.model ||
      (props.admin && fields.value.user) ||
      fields.value.outcome ||
      fields.value.consumptionPricing
    );
    void load();
  },
  { immediate: true }
);
function leave() {
  lifetime.abort();
  clear();
  snapshot = undefined;
  agents.value = [];
}
window.addEventListener("pagehide", leave);
onBeforeUnmount(() => {
  window.removeEventListener("pagehide", leave);
  leave();
});
</script>
<template>
  <div class="customers">
    <div class="customer-head">
      <nav v-if="admin" class="resource-views" aria-label="客户视图">
        <button
          v-for="(label, key) in customerTabs"
          :key="key"
          :aria-pressed="customerTab(route.query.tab) === key"
          @click="open(key)"
        >
          {{ label }}
        </button>
      </nav>
      <div v-else-if="fields.user" class="customer-person">
        <button class="llm-text" @click="open('list', { user: undefined })">
          <ArrowLeft />客户列表
        </button>
        <strong
          >{{ overview?.users[0]?.name || details?.rows[0]?.displayName || "客户" }} ·
          {{ fields.user }}</strong
        >
      </div>
      <div v-else class="llm-muted">
        名下客户 ·
        {{
          report
            ? date(report.from) + " 至 " + date(report.to - 1) + " · " + report.zone
            : "按平台报告时区"
        }}
      </div>
      <div class="head-actions">
        <ManageInvitation
          v-if="
            admin ||
            canUseConsole(llmIdentity.current.value ?? null, 'customers.create')
          "
          :base="base"
          :direct="admin"
        />
        <ConfirmCustomer
          v-if="
            !admin &&
            enrollmentOpen &&
            canUseConsole(llmIdentity.current.value ?? null, 'customers.create')
          "
          :base="base"
        />
        <button
          class="llm-button"
          :disabled="active"
          @click="dirty ? apply() : load(true)"
        >
          <Refresh />刷新
        </button>
        <button
          v-if="tab !== 'history' && !analysis && !choosing"
          :disabled="!report || dirty || active || exporting"
          class="llm-button primary-action"
          @click="downloadRows"
        >
          <Download />{{ exporting ? "正在导出…" : "导出客户汇总" }}
        </button>
      </div>
    </div>
    <form class="filters" @submit.prevent="apply">
      <div class="filter-bar">
        <div class="periods" role="group" aria-label="统计周期">
          <button
            v-for="(label, id) in ranges"
            :key="id"
            type="button"
            :aria-pressed="fields.period === id"
            @click="
              fields.period = id;
              if (id !== 'custom') apply();
            "
          >
            {{ label }}
          </button>
        </div>
        <select
          v-if="admin"
          v-model="fields.owner"
          aria-label="客户归属"
          @change="apply"
        >
          <option value="">全部客户</option>
          <option value="direct">直营</option>
          <option value="managed">全部代理商客户</option>
          <option
            v-if="
              fields.owner.startsWith('agent:') && !agentById.has(fields.owner.slice(6))
            "
            :value="fields.owner"
          >
            {{ fields.owner.slice(6) }}
          </option>
          <option v-for="a in agents" :key="a.userId" :value="'agent:' + a.userId">
            {{ agentName(a) }}{{ a.enabled ? "" : "（已停用）" }}
          </option>
        </select>
        <button
          type="button"
          class="llm-button"
          :aria-expanded="expanded"
          @click="expanded = !expanded"
        >
          <Filter />筛选
        </button>
      </div>
      <div v-if="fields.period === 'custom'" class="filter-bar">
        <label>开始日期<input v-model="fields.from" type="date" required /></label>
        <label>结束日期<input v-model="fields.to" type="date" required /></label>
        <small>最近 62 个报告日内</small>
      </div>
      <div v-if="expanded" class="filter-bar">
        <label
          >客户 ID<input
            v-model.trim="fields.user"
            aria-label="客户 ID"
            placeholder="完整用户 ID"
            maxlength="9"
        /></label>
        <template v-if="tab === 'history' || analysis">
          <label
            >实际模型<input
              v-model.trim="fields.model"
              placeholder="模型 ID"
              aria-label="实际模型"
              maxlength="128"
          /></label>
          <label
            >结果<select v-model="fields.outcome" aria-label="结果">
              <option value="">全部结果</option>
              <option v-for="(label, key) in customerOutcomes" :key="key" :value="key">
                {{ label }}
              </option>
            </select></label
          >
          <label
            >计价状态<select v-model="fields.consumptionPricing" aria-label="计价状态">
              <option value="">全部状态</option>
              <option v-for="(label, key) in customerPrices" :key="key" :value="key">
                {{ label }}
              </option>
            </select></label
          >
        </template>
      </div>
      <div
        v-if="tab === 'list' || expanded || dirty || fields.period === 'custom'"
        class="filter-bar"
      >
        <template v-if="tab === 'list'">
          <input
            v-model="fields.search"
            type="search"
            placeholder="搜索客户名称或 ID"
            aria-label="搜索客户"
            maxlength="80"
          />
          <select
            v-if="!choosing"
            v-model="fields.activity"
            aria-label="客户状态"
            @change="apply"
          >
            <option v-for="(label, id) in activities" :key="id" :value="id">
              {{ label }}
            </option>
          </select>
          <select
            v-if="!choosing"
            v-model="fields.sort"
            aria-label="客户排序"
            @change="apply"
          >
            <option v-for="(label, id) in orders" :key="id" :value="id">
              {{ label }} ↓
            </option>
          </select>
        </template>
        <button class="llm-button primary-action" type="submit">查询</button>
        <button class="llm-text" type="button" @click="reset">重置</button>
        <small v-if="dirty && !active">条件已修改，请查询后查看结果</small>
      </div>
    </form>
    <p v-if="choosing" class="llm-notice" role="status">
      选择一位客户，点击「明细」查看最新已入库的消费。
    </p>
    <div
      v-if="(report && 'freshness' in report) || (tab === 'overview' && text('user'))"
      class="filter-bar"
    >
      <span v-if="report && 'freshness' in report" class="llm-muted updated">
        {{ analysis ? "分析时间" : "累计更新于" }}
        {{ stamp(report.freshness.updatedAt) }}
        {{ report.freshness.status === "delayed" ? " · 新调用可能尚未计入" : "" }}
      </span>
      <template v-if="tab === 'overview' && text('user')">
        <button class="llm-button" :disabled="dirty || active" @click="toggleAnalysis">
          {{
            analysis
              ? "返回基础累计"
              : shortAnalysis
                ? "按模型分析近 15 分钟"
                : "按模型分析"
          }}
        </button>
        <button
          v-if="overview"
          class="llm-text"
          :disabled="dirty || active"
          @click="reconcile"
        >
          核对本次累计
        </button>
        <button v-if="!overview" class="llm-text" @click="open('history')">
          查看最新明细
        </button>
        <small v-if="analysis">按需分析最多核对 5 万条候选调用</small>
      </template>
    </div>
    <p v-if="directoryError" role="status">{{ directoryError }}</p>
    <p v-if="active" class="llm-notice" role="status">正在读取客户消费…</p>
    <p v-if="error" class="llm-warning" role="alert">
      {{ error }}
      <button class="llm-text" @click="reset">返回默认范围</button>
    </p>
    <p v-if="exportingError" class="llm-warning" role="alert">{{ exportingError }}</p>
    <p v-if="download" class="llm-muted" role="status">{{ download }}</p>
    <p v-if="report?.gap" class="llm-warning" role="status">
      该时段可能存在统计缺口。以下结果和导出仅包含已保存的记录。
    </p>
    <CustomerOverview
      v-if="overview"
      :report="overview"
      :user="text('user')"
      @open="open"
      @drill="drill"
    />
    <section v-else-if="directory" class="llm-panel">
      <header class="result-head">
        <h2>{{ number(directory.total) }} 位客户</h2>
        <small v-if="roster"
          >消费合计含成功对话和已有结算凭证的成功视频。预留不计入消费。</small
        >
      </header>
      <div v-if="directory.rows.length" class="scroll">
        <table>
          <thead>
            <tr>
              <th>客户</th>
              <template v-if="roster">
                <th v-if="admin">归属</th>
                <th>分组状态</th>
                <th>对话成功 / 请求</th>
                <th>Token</th>
                <th>消费计价合计 · 积分</th>
                <th>对话计价覆盖率</th>
                <th>最近调用</th>
              </template>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in directory.rows" :key="r.userId">
              <td>
                <button
                  class="llm-text"
                  @click="
                    choosing
                      ? open('history', { user: r.userId })
                      : drill('user', r.userId)
                  "
                >
                  {{ r.displayName }}</button
                ><small>{{ r.userId }}</small>
              </td>
              <template v-if="includesUsage(r)">
                <td v-if="admin">{{ ownerName("agentId" in r ? r.agentId : null) }}</td>
                <td>
                  <span :class="{ unassigned: !r.grouped }">{{
                    r.grouped ? "已分组" : "未分组"
                  }}</span>
                </td>
                <td>
                  {{ number(r.usage.completed) }} / {{ number(r.usage.requests) }}
                </td>
                <td>
                  对话 {{ number(r.usage.tokens)
                  }}<small v-if="r.usage.services?.videoTasks"
                    >视频 {{ number(r.usage.services.videoTokens) }}</small
                  >
                </td>
                <td :title="points(r.usage.consumptionPoints, true)">
                  <b>{{ points(r.usage.consumptionPoints) }}</b>
                  <small v-if="r.usage.debitedPoints != null"
                    >扣款 {{ points(r.usage.debitedPoints, true) }}</small
                  >
                  <ServiceBreakdown :value="r.usage.services" />
                  <small v-if="!r.usage.requests && !r.usage.services?.videoTasks"
                    >无调用</small
                  >
                  <small
                    v-else-if="
                      !r.usage.services?.videoTasks &&
                      r.usage.free &&
                      r.usage.free === r.usage.completed
                    "
                    >免费</small
                  >
                  <small v-else-if="r.usage.valued < r.usage.completed"
                    >{{ r.usage.completed - r.usage.valued }} 次未计入</small
                  >
                </td>
                <td>
                  {{
                    percent(
                      r.usage.completed ? r.usage.valued / r.usage.completed : undefined
                    )
                  }}
                </td>
                <td>{{ stamp(r.usage.lastCall) }}</td>
              </template>
              <td>
                <button class="llm-text" @click="open('history', { user: r.userId })">
                  明细
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="llm-empty">没有匹配的客户</p>
      <footer v-if="directory.total > 50" class="pager">
        <button
          class="llm-button"
          :disabled="page === 1 || dirty"
          @click="load(false, page - 1)"
        >
          <ArrowLeft />上一页
        </button>
        {{ page }} / {{ Math.ceil(directory.total / 50) }}
        <button
          class="llm-button"
          :disabled="page * 50 >= directory.total || dirty"
          @click="load(false, page + 1)"
        >
          下一页<ArrowRight />
        </button>
      </footer>
    </section>
    <section v-else-if="details" class="llm-panel">
      <header class="result-head">
        <h2>逐次消费 · {{ aligned ? "核对本次累计" : "最新已入库" }}</h2>
        <button v-if="aligned" class="llm-text" @click="load(true)">
          查看最新明细
        </button>
        <small>时间按 {{ details.zone }} 显示。失败及中断只列已观察金额。</small>
      </header>
      <div v-if="details.rows.length" class="scroll">
        <table>
          <thead>
            <tr>
              <th>完成时间</th>
              <th>客户</th>
              <th>实际模型</th>
              <th>普通输入</th>
              <th>缓存读取</th>
              <th>缓存写入</th>
              <th>模型输出</th>
              <th>消费价值 / 扣款 · 积分</th>
              <th>计价</th>
              <th>结果</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(r, i) in details.rows" :key="i">
              <td>{{ stamp(r.finishedAt) }}</td>
              <td>
                <button class="llm-text" @click="drill('user', r.userId)">
                  {{ r.displayName }}</button
                ><small>{{ r.userId }}</small>
              </td>
              <td>
                {{ r.model || "—"
                }}<small>{{ r.service === "video" ? "视频" : "对话" }}</small>
              </td>
              <td v-if="r.service === 'video'" colspan="4">
                视频生成 {{ number(r.videoTokens) }} Token
              </td>
              <template v-else>
                <td>{{ number(r.input) }}</td>
                <td>{{ number(r.cacheRead) }}</td>
                <td>{{ number(r.cacheWrite) }}</td>
                <td>{{ number(r.output) }}</td>
              </template>
              <td>
                {{ points(r.consumptionPoints, true)
                }}<small>扣款 {{ points(r.debitedPoints, true) }}</small>
              </td>
              <td>{{ customerPrices[r.consumptionPricing] }}</td>
              <td :class="{ unassigned: r.outcome !== 'completed' }">
                {{ customerOutcomes[r.outcome] }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="llm-empty">当前范围没有调用记录</p>
      <footer v-if="previous.length || details.nextCursor" class="pager">
        <button
          class="llm-button"
          :disabled="!previous.length || dirty"
          @click="load(false, page - 1, previous.slice(0, -1))"
        >
          <ArrowLeft />上一页
        </button>
        第 {{ page }} 页
        <button
          class="llm-button"
          :disabled="!details.nextCursor || dirty"
          @click="
            details.nextCursor &&
            load(false, page + 1, [...previous, details.nextCursor])
          "
        >
          下一页<ArrowRight />
        </button>
      </footer>
    </section>
    <p v-if="report" class="llm-muted">
      {{ date(report.from) }} 至 {{ date(report.to - 1) }} · {{ report.zone }} ·
      消费计价按服务受理时的价格计算，实扣按结算凭证统计，单位均为积分。—
      表示缺少可确认的数据。
    </p>
  </div>
</template>
<style scoped>
.updated {
  margin-right: auto;
}
.customers,
.filters {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
}
.filters {
  gap: 12px;
}
.customer-head,
.head-actions,
.filter-bar,
.periods,
.customer-person,
.result-head,
.pager,
.resource-views {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.customer-head,
.result-head {
  justify-content: space-between;
}
.resource-views,
.periods {
  gap: 3px;
  padding: 3px;
  background: var(--rv-bg);
  border-radius: 8px;
}
.periods button,
.resource-views button {
  padding: 7px 11px;
  cursor: pointer;
  border: none;
  background: transparent;
  font-size: 13px;
  color: var(--rv-text-secondary);
  border-radius: 6px;
}
.periods button[aria-pressed="true"],
.resource-views button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-surface);
  font-weight: 600;
  box-shadow: 0 1px 3px #273a5914;
}
.filter-bar label {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.filter-bar :is(input, select) {
  box-sizing: border-box;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  color: inherit;
  max-width: min(240px, 100%);
  padding: 8px 10px;
  font: inherit;
}
.customer-person svg {
  width: 14px;
}
.customer-person button,
.pager button {
  display: inline-flex;
  gap: 4px;
  align-items: center;
}
.customers p {
  margin: 0;
  line-height: 1.6;
}
.customers small,
.customers :deep(td small),
.pager {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.result-head,
.pager {
  padding: 16px 20px;
}
.pager {
  justify-content: flex-end;
}
.scroll {
  overflow: auto;
}
.customers :deep(table) {
  width: 100%;
  white-space: nowrap;
  border-collapse: collapse;
  text-align: right;
  font-size: 13px;
}
.customers :deep(td),
.customers :deep(th) {
  padding: 13px 15px;
  border-bottom: 1px solid var(--rv-border);
}
.customers :deep(th) {
  background: var(--rv-bg);
  color: var(--rv-text-secondary);
  font-weight: 500;
}
.customers :deep(tr:last-child td) {
  border-bottom: 0;
}
.customers :deep(tr:hover td) {
  background: var(--rv-bg);
}
.customers :deep(td small) {
  display: block;
  margin-top: 4px;
}
.customers :deep(td:first-child),
.customers :deep(th:first-child) {
  text-align: left;
}
.customers :deep(td button.llm-text) {
  max-width: 220px;
  white-space: normal;
  overflow-wrap: anywhere;
  text-align: left;
}
.unassigned {
  color: var(--el-color-warning-dark-2);
}
@media (max-width: 680px) {
  .periods button {
    padding: 7px;
  }
  .filter-bar label {
    max-width: 100%;
  }
  .customer-head {
    gap: 12px;
  }
  .head-actions {
    width: 100%;
    justify-content: flex-end;
  }
}
</style>
