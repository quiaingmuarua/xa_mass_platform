<script setup lang="ts">
import { consumptionGroupsKey } from "../shared/context";
import {
  inject,
  computed,
  nextTick,
  onBeforeUnmount,
  onMounted,
  ref,
  shallowRef
} from "vue";
import { useRoute, useRouter } from "vue-router";
import { Refresh, Filter, ArrowLeft, ArrowRight } from "@element-plus/icons-vue";
import { useJourney } from "../shared/journey";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import {
  type Report,
  type Page,
  type Line,
  reportSchema,
  historySchema,
  healthSchema,
  totalTokens,
  pricingLabels,
  consumptionLabels,
  groupName,
  periods,
  points,
  until
} from "./history";
import { number, stamp, percent, duration, entryNames, results } from "./usage";
import { speedLabel } from "./metrics";
import CallTable from "./CallTable.vue";
import SettlementHealth from "./SettlementHealth.vue";
import CallDetail from "./CallDetail.vue";

import { keyId } from "./selection";
const emit = defineEmits<{
  apply: [filters: Record<string, string>, dates?: Record<string, string>];
}>();
const props = defineProps<{
  selection: Record<string, string>;
  base: string;
  admin: boolean;
  observe: boolean;
  runtimeView?: boolean;
  tracing: boolean;
  preview: boolean;
  models: string[];
  consumption?: boolean;
}>();
const route = useRoute(),
  router = useRouter();
const { request } = useWorkspaceApi();
const trace = props.tracing && props.observe;
const fixed = inject(consumptionGroupsKey, false) && !trace;
const account = trace && props.admin ? useJourney().takeTrace() : undefined;
const global = ref(!!account);
const expanded = ref(trace);
const tokenNames = {
  input: "普通输入",
  output: "输出",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入"
} as const;
const groupNames = {
  model: "模型",
  maker: "模型厂商",
  key: "个人 Key",
  channel: "实际渠道",
  user: "用户",
  group: "用户组",
  agent: "代理商"
};
const series = {
  consumption: "实际消费",
  value: "标准价值",
  tokens: "Token",
  requests: "请求数"
};
const { period, from: start, to: end, ...selection } = props.selection;
const range = ref(
    account && "streaming" in account
      ? "15m"
      : period || (selection.key ? "today" : "7d")
  ),
  from = ref(start ?? ""),
  to = ref(end ?? "");
const group = ref<keyof typeof groupNames>("model"),
  sort = ref("consumption"),
  metric = ref<keyof typeof series>("consumption");
const rankedGroups = shallowRef<Report["ranking"]>([]);
const target =
  trace && typeof route.query.messageId === "string"
    ? route.query.messageId
    : selection.messageId || "";
let firstLinkedRead = Boolean(target);
const filters = ref<Record<string, string>>({
  ...selection,
  messageId: target,
  model:
    trace && typeof route.query.model === "string"
      ? route.query.model
      : selection.model || "",
  ...account
});
const exact = computed(() => !!(filters.value.messageId || filters.value.callId));
const opened = ref(Object.keys(selection).length > 0 || trace),
  busy = ref(false),
  error = ref(""),
  focused = shallowRef<Line>();
const report = shallowRef<Report>(),
  health = shallowRef<ReturnType<typeof healthSchema.parse>>(),
  page = shallowRef<Page>();
const stats = computed(() => report.value?.totals);
// Historical identities come from authorized evidence, including on the report-free trace page.
// Keep equally named groups distinct and do not substitute the current group directory.
const groupOptions = computed(() => {
  const groups = new Map<
    string,
    { id: string; name?: string | null; groupId?: string | null }
  >();
  for (const g of rankedGroups.value) if (g.id) groups.set(g.id, { ...g, id: g.id });
  for (const row of page.value?.rows ?? []) {
    const id =
      row.groupIdentity ??
      (row.consumptionPricing === "legacy" ? "legacy" : "unassigned");
    if (!groups.has(id))
      groups.set(id, { id, name: row.groupName, groupId: row.groupId });
  }
  const id = filters.value.group;
  if (id && !groups.has(id)) groups.set(id, { id });
  return Array.from(groups.values());
});
const previous = ref<string[]>([]);
let controller: AbortController | undefined;
const storageError = ref(false);
const query = ref("");
const coverage = computed(() => {
  const t = stats.value;
  return t && t.completed ? t.consumptionValued / t.completed : null;
});
const gaps = computed(() => {
  const t = stats.value;
  return t
    ? [
        { id: "legacy", label: "历史未启用", count: t.legacy },
        { id: "unpriced", label: "缺少标准价", count: t.consumptionUnpriced },
        { id: "incomplete", label: "计价不完整", count: t.consumptionIncomplete }
      ].filter((g) => g.count > 0)
    : [];
});
function inspectGap(status: string) {
  filters.value.consumptionPricing = status;
  filters.value.outcome = "completed";
  opened.value = true;
  void load();
}
const bins = computed(() => {
  const r = report.value;
  if (!r) return [];
  const fmt = new Intl.DateTimeFormat("zh-CN", {
    timeZone: r.fixedSeconds == null ? r.zone : "UTC",
    ...(r.freshness.status === "exact" && r.to - r.from <= 25 * 3600000
      ? { hour: "2-digit", minute: "2-digit", hour12: false as const }
      : { month: "numeric", day: "numeric" })
  });
  return r.trend.map((row) => {
    const time = fmt.format(Number(row.id) + (r.fixedSeconds ?? 0) * 1000);
    const v = {
      consumption: row.consumptionPoints,
      value: row.valuePoints,
      tokens: row.tokens,
      requests: row.requests
    }[metric.value];
    return {
      time,
      amount: v == null ? null : Number(v),
      display: typeof v === "string" ? points(v, true) : number(v)
    };
  });
});
const peak = computed(() => Math.max(...bins.value.map((b) => b.amount ?? 0), 1e-16));
const hover = ref<number>();
const selected = computed(() =>
  hover.value != null ? bins.value[hover.value] : undefined
);
const day = (n: number) =>
  new Date(n + (report.value?.fixedSeconds ?? 0) * 1000).toLocaleDateString("zh-CN", {
    timeZone: report.value?.fixedSeconds == null ? report.value?.zone : "UTC"
  });
function filterString() {
  const params = new URLSearchParams({ scope: global.value ? "global" : "me" });
  if (!exact.value) {
    if (range.value === "custom") {
      if (
        !from.value ||
        !to.value ||
        from.value > to.value ||
        Date.parse(to.value) - Date.parse(from.value) > 61 * 86400000
      )
        throw new RangeError();
      params.set("from", from.value);
      params.set("to", until(to.value));
    } else params.set("period", range.value);
  }
  for (const [k, v] of Object.entries(filters.value))
    if (v?.trim()) params.set(k, v.trim());
  return params.toString();
}
const changed = computed(() => {
  try {
    return query.value !== filterString();
  } catch {
    return true;
  }
});
const analysis = ref(false);
const reportBusy = ref(false),
  reportError = ref("");
const aligned = ref(false);
let detailRead: AbortController | undefined;
let firstPage = "";
const detailed = computed(() =>
  Object.entries(filters.value).some(
    ([key, value]) =>
      !!value?.trim() && !["user", "agentId", "customerKind"].includes(key)
  )
);
function failure(e: unknown) {
  if (e instanceof WorkspaceApiError) return e.message;
  if (e instanceof RangeError) return "请选择最近 62 个报告日内的有效日期。";
  return "暂时无法读取，请刷新或缩短时间范围。";
}
async function readPage(stack: string[] = [], snapshot = "") {
  detailRead?.abort();
  detailRead = new AbortController();
  const { signal } = detailRead;
  busy.value = true;
  error.value = "";
  focused.value = undefined;
  page.value = undefined;
  const cursor = stack.at(-1);
  const token = cursor ? "&cursor=" + cursor : snapshot ? "&snapshot=" + snapshot : "";
  const linked =
    firstLinkedRead && !token && !global.value && filters.value.messageId === target;
  firstLinkedRead = false;
  const observe =
    !token && !trace && !exact.value && !props.preview && range.value !== "15m";
  const path =
    "/usage/history?" + query.value + token + (observe ? "&observe=true" : "");
  const read = async () => historySchema.parse(await request(props.base, signal, path));
  try {
    let data = await read();
    if (signal.aborted) return;
    // Playground can finish before its Usage batch commits. Never advance a pinned page.
    if (linked && !data.rows.length && !changed.value) {
      await new Promise((resolve) => setTimeout(resolve, 350));
      if (signal.aborted) return;
      if (!changed.value) data = await read();
      if (signal.aborted) return;
    }
    if (!stack.length) firstPage = data.snapshot;
    previous.value = stack;
    page.value = data;
    const only = data.rows.length === 1 ? data.rows[0] : undefined;
    if (
      only &&
      ((target &&
        filters.value.messageId === target &&
        only.call.messageId === target) ||
        (filters.value.callId && only.callId === filters.value.callId))
    )
      focused.value = only;
  } catch (e) {
    if (!signal.aborted) error.value = failure(e);
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
const detailSection = ref<HTMLElement>();
async function compare(current: boolean, reveal = false) {
  aligned.value = current;
  await readPage([], current ? report.value?.snapshot : "");
  if (current && !page.value) aligned.value = false;
  if (reveal && aligned.value === current) {
    await nextTick();
    detailSection.value?.scrollIntoView?.({ block: "start" });
  }
}
async function load(mode: "all" | "group" | "page" = "all", stack: string[] = []) {
  if (mode === "page") return readPage(stack, firstPage);
  controller?.abort();
  controller = new AbortController();
  const { signal } = controller;
  const get = (suffix: string) => request(props.base, signal, suffix);
  hover.value = undefined;
  reportBusy.value = false;
  reportError.value = "";
  if (mode === "all") {
    detailRead?.abort();
    focused.value = undefined;
    report.value = page.value = health.value = undefined;
    previous.value = [];
    firstPage = "";
    busy.value = storageError.value = false;
    if (filters.value.key && !keyId.test(filters.value.key)) {
      error.value = "请输入有效的个人 Key ID，请勿填写密钥。";
      return;
    }
    try {
      query.value = filterString();
    } catch (e) {
      error.value = failure(e);
      return;
    }
    if (initialized && !trace) {
      emit(
        "apply",
        global.value ? {} : filters.value,
        global.value ? {} : { period: range.value, from: from.value, to: to.value }
      );
    }
    compare(false);
    if (props.admin && !trace && (!fixed || global.value))
      void get("/usage/storage")
        .then((v) => {
          if (!signal.aborted) health.value = healthSchema.parse(v);
        })
        .catch(() => {
          if (!signal.aborted) storageError.value = true;
        });
  }
  if (
    trace ||
    (fixed && !global.value) ||
    exact.value ||
    (!analysis.value && detailed.value)
  )
    return;
  reportBusy.value = true;
  try {
    const args = new URLSearchParams(query.value);
    if (analysis.value) args.set("view", "analysis");
    if (global.value || analysis.value) {
      args.set("groupBy", group.value);
      args.set("sort", sort.value);
    }
    if (mode === "group" && report.value) args.set("snapshot", report.value.snapshot);
    const r = reportSchema.parse(await get("/usage/statistics?" + args));
    if (signal.aborted) return;
    report.value = r;
    if (group.value === "group" && !filters.value.group) rankedGroups.value = r.ranking;
  } catch (e) {
    if (signal.aborted) return;
    report.value = undefined;
    reportError.value = failure(e);
  } finally {
    if (!signal.aborted) reportBusy.value = false;
  }
}
let initialized = false;
let basicRange = "7d";
function toggleAnalysis() {
  analysis.value = !analysis.value;
  group.value = analysis.value || !global.value ? "model" : "user";
  if (analysis.value) {
    basicRange = range.value;
    if ((global.value && !filters.value.user) || (stats.value?.requests ?? 0) > 50_000)
      range.value = "15m";
  } else {
    if (!filters.value.key) range.value = basicRange;
  }
  void load();
}
function reset() {
  if (!analysis.value && !trace && range.value === "15m") range.value = "today";
  filters.value = {};
  void load();
}
function scope(all: boolean) {
  if (global.value === all) return;
  global.value = all;
  analysis.value = false;
  if (range.value === "15m") range.value = "7d";
  group.value = all ? "user" : "model";
  rankedGroups.value = [];
  sort.value = "consumption";
  reset();
}
function drill(id?: string | null) {
  if (!id) return;
  if (group.value === "agent") {
    filters.value.agentId = id.startsWith("agent:") ? id.slice(6) : "";
    filters.value.customerKind = filters.value.agentId ? "" : id;
  } else filters.value[group.value] = id;
  opened.value = true;
  void load();
}
function close() {
  focused.value = undefined;
  if (target)
    void router.replace({
      path: route.path,
      query: { ...route.query, messageId: undefined }
    });
}
onMounted(() => {
  void load();
  initialized = true;
});
function leave() {
  controller?.abort();
  detailRead?.abort();
  report.value = page.value = health.value = focused.value = undefined;
  rankedGroups.value = [];
  firstPage = "";
}
window.addEventListener("pagehide", leave);
onBeforeUnmount(() => {
  window.removeEventListener("pagehide", leave);
  leave();
});
</script>

<template>
  <div class="usage ledger" :aria-busy="busy">
    <p v-if="preview && !fixed" class="llm-muted">
      模拟记录 · 新调用按发起时的价格和倍率估算，仅供体验，不会扣款。
    </p>
    <header class="llm-heading">
      <div v-if="admin" class="switch">
        <button :aria-pressed="!global" @click="scope(false)">
          {{ trace ? "我的调用" : "我的使用" }}
        </button>
        <button :aria-pressed="global" @click="scope(true)">
          {{ trace ? "全局调用" : "全局使用" }}
        </button>
      </div>
      <div class="periods">
        <button
          v-if="analysis || trace || filters.key"
          :aria-pressed="range === '15m' && !exact"
          @click="
            range = '15m';
            filters.callId = '';
            filters.messageId = '';
            load();
          "
        >
          近 15 分钟
        </button>
        <button
          v-for="(title, id) in periods"
          :key="id"
          :aria-pressed="range === id && !exact"
          @click="
            range = id;
            filters.callId = '';
            filters.messageId = '';
            if (id !== 'custom') load();
          "
        >
          {{ title }}
        </button>
      </div>
      <button class="llm-button" @click="opened = !opened">
        <Filter />筛选 {{ Object.values(filters).filter(Boolean).length || "" }}
      </button>
      <button
        v-if="!trace && !exact && (!fixed || global)"
        class="llm-button"
        :aria-pressed="analysis"
        :title="
          global && !analysis
            ? '全局分析默认查看近 15 分钟，可再选择日期或用户'
            : undefined
        "
        @click="toggleAnalysis"
      >
        {{
          analysis ? (detailed ? "返回消费明细" : "返回基础累计") : "按模型或渠道分析"
        }}
      </button>
      <button class="llm-button refresh" :disabled="busy" @click="load()">
        <Refresh />刷新
      </button>
    </header>
    <form
      v-if="range === 'custom' || opened"
      class="llm-panel fieldset"
      @submit.prevent="load()"
    >
      <template v-if="range === 'custom'">
        <label>开始日期<input v-model="from" type="date" /></label
        ><label>结束日期<input v-model="to" type="date" /></label>
      </template>
      <template v-if="opened">
        <label v-if="global">用户 ID<input v-model.trim="filters.user" /></label>
        <label v-if="global"
          >客户归属<select
            v-model="filters.customerKind"
            aria-label="客户归属"
            @change="filters.agentId = ''"
          >
            <option value="">全部账号</option>
            <option value="managed">代理商客户</option>
            <option value="direct">直营</option>
            <option value="other">其他账号</option>
          </select></label
        >
        <label v-if="global"
          >代理商 ID<input
            v-model.trim="filters.agentId"
            maxlength="9"
            aria-label="代理商 ID"
            @input="filters.customerKind = ''"
        /></label>
        <label v-if="(global || fixed) && groupOptions.length"
          >{{ fixed ? "消费组" : "用户组"
          }}{{ trace || (fixed && !global) ? "（本页）" : "（本页及排行）" }}
          <select
            v-model="filters.group"
            :aria-label="fixed ? '历史消费组' : '历史用户组'"
          >
            <option value="">全部分组</option>
            <option v-for="g in groupOptions" :key="g.id ?? ''" :value="g.id">
              {{ groupName(g.id, g.name)
              }}{{ g.groupId ? " · " + g.groupId + " / " + g.id?.slice(0, 8) : "" }}
            </option>
          </select>
        </label>
        <label
          >实际模型<input
            v-model.trim="filters.model"
            list="history-models"
            placeholder="全部模型"
        /></label>
        <datalist id="history-models">
          <option v-for="id in models" :key="id" :value="id" />
        </datalist>
        <label
          >模型厂商<input v-model.trim="filters.maker" placeholder="厂商 ID"
        /></label>
        <label
          >个人 Key<input v-model.trim="filters.key" placeholder="Key ID，非密钥"
        /></label>
        <label
          >实际渠道<input v-model.trim="filters.channel" placeholder="渠道 ID"
        /></label>
        <label
          >请求渠道<input
            v-model.trim="filters.requestedChannel"
            placeholder="授权渠道 ID"
        /></label>
        <label
          >输出方式<select v-model="filters.streaming">
            <option value="">全部</option>
            <option value="true">流式 SSE</option>
            <option value="false">非流式 JSON</option>
          </select></label
        >
        <label
          >入口<select v-model="filters.entrypoint">
            <option value="">全部</option>
            <option v-for="(name, id) in entryNames" :key="id" :value="id">
              {{ name }}
            </option>
          </select></label
        >
        <label
          >结果<select v-model="filters.outcome">
            <option value="">全部</option>
            <option v-for="(name, id) in results" :key="id" :value="id">
              {{ name }}
            </option>
          </select></label
        >
        <label
          >消费计价<select v-model="filters.consumptionPricing">
            <option value="">全部</option>
            <option v-for="(name, id) in consumptionLabels" :key="id" :value="id">
              {{ name }}
            </option>
          </select></label
        >
        <label
          >标准计价<select v-model="filters.pricing">
            <option value="">全部</option>
            <option v-for="(name, id) in pricingLabels" :key="id" :value="id">
              {{ name }}
            </option>
          </select></label
        >
        <label
          >Message ID<input
            v-model.trim="filters.messageId"
            placeholder="精确查询全部历史"
            @input="filters.callId = ''"
        /></label>
        <label
          >Call ID<input
            v-model.trim="filters.callId"
            placeholder="精确查询全部历史"
            @input="filters.messageId = ''"
        /></label>
        <template v-if="trace">
          <label>Host<input v-model.trim="filters.host" /></label>
          <label>Provider 实例<input v-model.trim="filters.instance" /></label>
          <label v-if="runtimeView"
            >Worker ID<input v-model.trim="filters.worker"
          /></label>
        </template>
      </template>
      <button class="solid-action" type="submit" :disabled="busy">应用筛选</button>
      <button type="button" class="llm-text" @click="reset">清空筛选</button>
    </form>
    <p v-if="!trace && !exact && !changed && (analysis || detailed)" class="llm-muted">
      {{
        analysis
          ? "按时间和用户限定最多 5 万条调用，再按模型、渠道等条件筛选。超出时可选近 15 分钟或单个用户。"
          : "当前条件只查询明细。选择「按模型或渠道分析」可计算筛选后的金额和排行。"
      }}
    </p>
    <SettlementHealth v-if="health" :health="health" :traceable="admin && observe" />
    <p v-if="reportError" role="alert" class="llm-warning">{{ reportError }}</p>
    <p v-if="reportBusy" role="status" class="llm-muted">
      正在读取{{ analysis ? "分析结果" : "累计数据" }}…
    </p>
    <p
      v-if="report?.gap || page?.gap || storageError || health?.status === 'error'"
      role="alert"
      class="llm-warning"
    >
      统计存储曾中断或暂时不可用，查询结果可能不完整。
    </p>
    <p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
    <p v-if="busy" role="status">正在读取已提交的用量记录…</p>
    <p v-if="changed && (report || page)" role="status">
      筛选尚未应用，当前显示上次查询结果。
    </p>
    <template v-if="report && stats">
      <div class="stamp">
        <span
          >{{
            report.trend.length
              ? day(report.from) + " – " + day(report.to - 1)
              : "精确调用查询 · 全部历史"
          }}
          · {{ report.zone }}</span
        >
        <span
          >积分 · 消费价值与实际扣款分别统计 · 历史起始 {{ day(report.createdAt) }} ·
          {{ number(stats.requests) }} 次请求</span
        >
      </div>
      <div class="stamp">
        <span
          >{{
            analysis
              ? "精确分析"
              : "累计更新于 " + stamp(report.freshness.updatedAt, true)
          }}
          {{
            report.freshness.status === "delayed" ? " · 新调用可能尚未计入" : ""
          }}</span
        >
        <button
          v-if="!aligned"
          class="llm-text"
          :disabled="busy || changed"
          @click="compare(true, true)"
        >
          核对本次累计
        </button>
      </div>
      <template v-if="!trace">
        <section class="summary llm-panel">
          <div>
            <small>实际扣款 · {{ stats.debitCount ?? 0 }} 笔</small>
            <strong :title="stats.debitedPoints ?? ''">{{
              points(stats.debitedPoints)
            }}</strong>
            <small>实际消费价值</small>
            <strong :title="stats.consumptionPoints ?? ''">{{
              points(stats.consumptionPoints)
            }}</strong>
            <small
              >计价覆盖率 {{ percent(coverage)
              }}<span v-if="stats.free"> · 免费 {{ stats.free }} 次</span></small
            >
          </div>
          <div>
            <small>官方标准价值</small
            ><strong :title="stats.valuePoints ?? ''"
              >{{ points(stats.valuePoints)
              }}<small v-if="stats.priorValueUsd != null"
                >历史 {{ stats.priorValueUsd }} USD</small
              ></strong
            ><small
              >标准价覆盖率
              {{
                percent(
                  stats.completed
                    ? (stats.priced + stats.estimated) / stats.completed
                    : null
                )
              }}</small
            >
          </div>
          <div>
            <small>已报告 Token</small><strong>{{ number(totalTokens(stats)) }}</strong
            ><small>仅计完整成功请求</small>
          </div>
          <div v-if="global">
            <small>活跃用户</small><strong>{{ number(stats.activeUsers) }}</strong
            ><small>至少一次成功调用</small>
          </div>
          <div>
            <small>成功调用</small><strong>{{ number(stats.completed) }}</strong
            ><small v-if="stats.consumptionEstimated"
              >其中简化估值 {{ stats.consumptionEstimated }} 次 ·
              {{ points(stats.consumptionEstimatedPoints) }}</small
            >
            <small v-else>已计价 {{ number(stats.consumptionValued) }} 次</small>
          </div>
        </section>
        <div
          v-if="coverage != null && coverage < 1"
          role="status"
          class="coverage-note"
        >
          <span
            >{{
              number(stats.completed - stats.consumptionValued)
            }}
            次成功调用未计入实际消费</span
          >
          <button
            v-for="gap in gaps"
            :key="gap.id"
            class="llm-text"
            :disabled="busy || changed"
            @click="inspectGap(gap.id)"
          >
            {{ gap.label }} {{ number(gap.count) }} 次 <ArrowRight />
          </button>
        </div>
        <section v-if="bins.length && stats.requests" class="llm-panel chart">
          <div class="row">
            <h3>消费趋势</h3>
            <small>{{
              selected
                ? selected.time +
                  " · " +
                  (selected.amount === null ? "—" : selected.display)
                : "按完成时间 · 悬停查看明细"
            }}</small>
            <div class="switch">
              <button
                v-for="(name, id) of series"
                :key="id"
                :aria-pressed="metric === id"
                @click="metric = id"
              >
                {{ name }}
              </button>
            </div>
          </div>
          <p v-if="bins.every((b) => b.amount == null)" class="llm-muted">
            这段时间没有可用的金额记录，可切换到 Token 或请求数。
          </p>
          <div v-else class="plot" @mouseleave="hover = undefined">
            <button
              v-for="(bin, i) in bins"
              :key="i"
              type="button"
              :aria-label="bin.time + ' ' + (bin.amount === null ? '—' : bin.display)"
              @focus="hover = i"
              @mouseenter="hover = i"
              @click="hover = i"
            >
              <i
                :class="{ positive: bin.amount != null && bin.amount > 0 }"
                :style="{ height: ((bin.amount ?? 0) / peak) * 100 + '%' }"
              ></i>
            </button>
          </div>
          <footer>
            <small
              v-for="i of [
                ...new Set([0, Math.floor(bins.length / 2), bins.length - 1])
              ]"
              :key="i"
              >{{ bins[i].time }}</small
            >
          </footer>
        </section>
        <div class="distribution">
          <section class="llm-panel">
            <h3>Token 构成</h3>
            <table>
              <thead>
                <tr>
                  <th>成功调用</th>
                  <th>Token</th>
                  <th>标准价值</th>
                  <th>实际消费</th>
                  <th>样本</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(caption, k) in tokenNames" :key="k">
                  <td>{{ caption }}</td>
                  <td>{{ number(stats[k].tokens) }}</td>
                  <td>
                    {{ points(stats[k].valuePoints)
                    }}<small v-if="stats[k].priorValueUsd != null"
                      >历史 {{ stats[k].priorValueUsd }} USD</small
                    >
                  </td>
                  <td>{{ points(stats[k].consumptionPoints) }}</td>
                  <td>{{ stats[k].samples }}</td>
                </tr>
              </tbody>
            </table>
            <p>
              <small
                >标准计价 {{ stats.priced }} 次 ·
                {{ percent(stats.completed ? stats.priced / stats.completed : null) }}
                简化估值 {{ stats.estimated }} 次 ·
                {{
                  percent(stats.completed ? stats.estimated / stats.completed : null)
                }}</small
              >
            </p>
          </section>
          <section v-if="global || analysis" class="llm-panel">
            <div class="row">
              <h3>消费排行</h3>
              <select
                v-model="group"
                aria-label="排行维度"
                :disabled="reportBusy || changed"
                @change="load('group')"
              >
                <template v-for="(name, id) in groupNames" :key="id"
                  ><option
                    v-if="
                      analysis
                        ? global || !['user', 'group', 'agent'].includes(id)
                        : ['user', 'agent'].includes(id)
                    "
                    :value="id"
                  >
                    按{{ name }}
                  </option></template
                >
              </select>
              <select
                v-model="sort"
                aria-label="排行排序"
                :disabled="reportBusy || changed"
                @change="load('group')"
              >
                <option v-for="(name, id) of series" :key="id" :value="id">
                  {{ name }}
                </option>
              </select>
            </div>
            <div class="rank">
              <table>
                <thead>
                  <tr>
                    <th>{{ groupNames[group] }}</th>
                    <th v-if="group === 'agent'">活跃客户</th>
                    <th>成功 / 请求</th>
                    <th>Token</th>
                    <th>标准价值</th>
                    <th>实际消费</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="r in report.ranking" :key="r.id ?? ''">
                    <td>
                      <button :disabled="!r.id" class="llm-text" @click="drill(r.id)">
                        {{
                          group === "group"
                            ? groupName(r.id, r.name)
                            : group === "agent"
                              ? r.id === "direct"
                                ? "直营"
                                : r.id === "other"
                                  ? "其他账号"
                                  : r.name || r.id?.slice(6)
                              : r.name || r.id || "未归属"
                        }}</button
                      ><small v-if="group === 'group' && r.groupId" :title="r.id ?? ''"
                        >{{ r.groupId }} · {{ r.id?.slice(0, 8) }}</small
                      >
                      <small v-else-if="r.name && r.name !== r.id">{{
                        group === "agent" ? r.id?.slice(6) : r.id
                      }}</small>
                    </td>
                    <td v-if="group === 'agent'">{{ number(r.activeCustomers) }}</td>
                    <td>{{ number(r.completed) }} / {{ number(r.requests) }}</td>
                    <td>{{ number(r.tokens) }}</td>
                    <td>
                      {{ points(r.valuePoints)
                      }}<small v-if="r.priorValueUsd != null"
                        >历史 {{ r.priorValueUsd }} USD</small
                      >
                    </td>
                    <td>
                      <b>{{ points(r.consumptionPoints) }}</b>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p v-if="!report.ranking.length">所选范围没有记录</p>
            <small v-if="report.truncated">显示前 100 名</small>
          </section>
        </div>
      </template>
      <section class="metrics llm-panel">
        <div>
          <span>成功率</span
          ><b>{{ percent(stats.requests ? stats.completed / stats.requests : null) }}</b
          ><small
            >{{ number(stats.completed) }} / {{ number(stats.requests) }} 次</small
          >
        </div>
        <div v-if="analysis">
          <span>首字 P90</span><b>{{ duration(stats.firstP90) }}</b
          ><small>{{ stats.firstSamples }} 个流式正文样本</small>
        </div>
        <div v-if="analysis">
          <span>输出速度 P50</span
          ><b>{{ stats.speedP50 == null ? "—" : speedLabel(stats.speedP50) }}</b
          ><small>{{ stats.speedSamples }} 次 · 含等待和交付</small>
        </div>
        <div>
          <span>缓存读取占比</span><b>{{ percent(stats.cacheRatio) }}</b
          ><small>{{ stats.cacheSamples }} 个完整输入样本</small>
        </div>
      </section>
      <details v-if="stats.requests > stats.completed" class="llm-panel exceptions">
        <summary>
          失败 {{ stats.failures }} 次 · 中断 {{ stats.interruptions }} 次 · 已观察消费
          {{ points(stats.failedConsumptionPoints) }} · 标准价值
          {{ points(stats.failedPoints) }}（未计入成功金额）
        </summary>
        <p>
          已报告 {{ number(stats.failedTokens) }} Token ·
          {{ stats.failedSamples }} 次有用量，{{ stats.failedValued }} 次有标准价值，{{
            stats.failedConsumptionValued
          }}
          次有消费价值。未报告的消耗未知。
        </p>
      </details>
    </template>
    <section v-if="page" ref="detailSection" class="llm-panel call-page">
      <div class="row">
        <h3>{{ trace ? "历史调用追踪" : "调用明细" }}</h3>
        <small v-if="!trace">
          {{ fixed ? "模拟记录" : aligned ? "按本次累计范围核对" : "已入库明细" }}
          <template v-if="page.readAt">
            · 读取于 {{ stamp(page.readAt, true) }}</template
          >
          <template
            v-if="!aligned && !exact && !preview && range !== '15m' && !previous.length"
          >
            · 首屏缓存最多 5 秒</template
          >
        </small>
        <button
          v-if="aligned"
          class="llm-text"
          :disabled="busy || changed"
          @click="compare(false, true)"
        >
          查看最新明细
        </button>
        <button
          v-if="page.rows.length"
          class="llm-text"
          :aria-pressed="expanded"
          @click="expanded = !expanded"
        >
          {{ expanded ? "收起指标" : "展开 Token 与速度" }}
        </button>
        <small>第 {{ previous.length + 1 }} 页 · {{ page.rows.length }} 条</small>
      </div>
      <p v-if="!page.rows.length">
        {{
          exact
            ? "未找到匹配调用。新记录可能正在写入，请刷新核对。"
            : "当前范围没有调用记录。"
        }}
      </p>
      <CallTable
        v-else
        :rows="page.rows"
        :global="global"
        :trace="trace"
        :expanded="expanded"
        @select="focused = $event"
      />
      <footer>
        <button
          class="llm-button"
          :disabled="busy || !previous.length"
          @click="load('page', previous.slice(0, -1))"
        >
          <ArrowLeft />上一页
        </button>
        <button
          class="llm-button"
          :disabled="busy || !page.nextCursor"
          @click="load('page', [...previous, page.nextCursor!])"
        >
          下一页<ArrowRight />
        </button>
      </footer>
    </section>
    <CallDetail
      v-if="focused"
      :call="focused.call"
      :line="focused"
      :admin="admin"
      :global="global"
      :trace="trace"
      :preview="preview"
      @close="close"
    />
  </div>
</template>
<style scoped src="./usage.css"></style>
<style scoped>
.ledger {
  font-size: 14px;
  font-variant-numeric: tabular-nums;
}
.ledger .llm-panel {
  padding: 18px 22px;
  min-width: 0;
}
.ledger .llm-heading,
.row,
.stamp,
.periods,
.summary,
.ledger footer {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.ledger .llm-heading {
  gap: 12px;
}
.ledger .llm-button,
.ledger .solid-action {
  display: inline-flex;
  gap: 5px;
  align-items: center;
  padding: 7px 11px;
  border: 1px solid var(--rv-border);
  border-radius: 8px;
}
.ledger .solid-action {
  background: var(--rv-primary);
  color: white;
}
.ledger svg {
  width: 16px;
}
.ledger .llm-text,
.ledger a {
  color: var(--rv-primary);
}
.ledger h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}
.ledger .row h3 {
  margin-right: auto;
}
.ledger .stamp,
.ledger footer {
  justify-content: space-between;
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.periods {
  gap: 2px;
}
.periods button {
  padding: 7px 9px;
  border-radius: 6px;
  font-size: 13px;
}
.periods button[aria-pressed="true"],
.periods button:hover {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
}
.fieldset label {
  flex-direction: column;
  align-items: start;
  gap: 5px;
  font-size: 13px;
}
.ledger :is(input, select) {
  max-width: 100%;
  border: 1px solid var(--rv-border);
  border-radius: 7px;
  padding: 8px;
  font: inherit;
  color: inherit;
  background: var(--rv-surface-raised);
}
.fieldset :is(input, select) {
  width: 158px;
}
.summary > div {
  display: grid;
  align-self: stretch;
  align-content: start;
  gap: 8px;
  flex: 1;
  min-width: 146px;
}
.coverage-note {
  display: flex;
  align-items: center;
  gap: 8px 16px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--rv-text-secondary);
  padding: 0 4px;
}
.coverage-note .llm-text {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.coverage-note .llm-text svg {
  width: 12px;
}
.summary strong {
  font-size: clamp(20px, 2vw, 30px);
  letter-spacing: -0.03em;
  overflow-wrap: anywhere;
}
.summary > div:first-child strong {
  color: var(--rv-primary);
}
.plot {
  display: flex;
  align-items: end;
  height: 128px;
  margin: 18px 0 8px;
  gap: 3px;
  background: repeating-linear-gradient(
    to top,
    var(--rv-border) 0 1px,
    transparent 1px 25%
  );
}
.plot button {
  flex: 1;
  height: 100%;
  display: flex;
  align-items: end;
  justify-content: center;
  min-width: 0;
}
.plot button i {
  background: var(--rv-primary);
  opacity: 0.78;
  width: min(85%, 46px);
  border-radius: 4px 4px 0 0;
}
.call-page {
  scroll-margin-top: 1rem;
}
.plot button .positive {
  min-height: 4px;
}
.plot button:hover,
.plot button:focus-visible {
  background: var(--rv-primary-soft);
}
.distribution {
  display: grid;
  grid-template-columns: minmax(0, 4fr) minmax(0, 6fr);
  gap: 16px;
}
.distribution > :only-child {
  grid-column: 1 / -1;
}
.ledger .metrics:has(> :nth-child(2):last-child) {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}
.distribution > section,
.overflow {
  overflow: auto;
}
.ledger table {
  width: 100%;
  border-collapse: collapse;
  text-align: end;
  font-size: 13px;
  margin-top: 12px;
}
.ledger :is(td, th) {
  padding: 10px 7px;
  border-bottom: 1px solid var(--rv-border);
  text-align: right;
  vertical-align: middle;
  white-space: nowrap;
}
.ledger th {
  color: var(--rv-text-secondary);
  font-weight: 500;
}
.ledger :is(th, td):first-child {
  text-align: left;
}
.ledger td small {
  display: block;
  margin-top: 4px;
}
.rank {
  max-height: 234px;
  overflow: auto;
}
.ledger footer {
  margin-top: 12px;
}
.exceptions summary {
  cursor: pointer;
}
@media (max-width: 1024px) {
  .distribution {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 680px) {
  .ledger .llm-panel {
    padding: 14px;
  }
  .summary > div {
    min-width: 126px;
  }
  .plot {
    gap: 0;
  }
}
</style>
