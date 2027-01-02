<script setup lang="ts">
import { useRoute, useRouter } from "vue-router";
import {
  computed,
  inject,
  ref,
  shallowRef,
  watch,
  onBeforeUnmount,
  onMounted
} from "vue";
import { RefreshRight, Search, ArrowRight } from "@element-plus/icons-vue";
import { captureTaskCaller } from "../identity";
import { meteringReasons, settlementReasons } from "./diagnostics";
import { accessReasons, useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import TraceSummary from "./TraceSummary.vue";
import CallDetail from "./CallDetail.vue";
import { cacheInput } from "../shared/tokens";
import { outputSpeed, speedLabel, recentMetrics, readRecent } from "./metrics";
import {
  type Call,
  type UsageResult,
  fetchUsage,
  InvalidPage,
  choices,
  entryNames,
  providerIdentity,
  deliveredChannel,
  unassigned,
  results,
  tokenNames,
  number,
  duration,
  percent,
  stamp
} from "./usage";
import { keyId } from "./selection";
const emit = defineEmits<{
  apply: [filters: Record<string, string>, dates?: Record<string, string>];
}>();
const props = defineProps<{
  selection: Record<string, string>;
  base: string;
  admin: boolean;
  observe: boolean;
  tracing: boolean;
  preview: boolean;
  models: string[];
  consumption?: boolean;
}>();
const { transport } = useWorkspaceApi();
const isPreview = inject(previewModeKey, false);
const route = useRoute(),
  router = useRouter();
const trace = computed(() => props.tracing && props.observe);
const hostFilter = ref("");
const instanceFilter = ref("");
const target = computed(() =>
  typeof route.query.messageId === "string" &&
  /^[a-zA-Z0-9_.:-]{1,128}$/.test(route.query.messageId)
    ? route.query.messageId
    : ""
);
const initial = props.selection;
const scope = ref("me"),
  model = ref(
    trace.value && typeof route.query.model === "string"
      ? route.query.model
      : (initial.model ?? "")
  ),
  view = ref("recent"),
  outcome = ref(initial.outcome ?? ""),
  entrypoint = ref(initial.entrypoint ?? ""),
  search = ref(target.value),
  personal = ref(initial.key ?? ""),
  provider = ref(initial.requestedChannel ?? ""),
  keyFilter = ref(personal.value),
  providerFilter = ref(provider.value),
  messageId = ref(target.value);
function close() {
  focused.value = undefined;
  if (target.value)
    void router.replace({
      path: route.path,
      query: { ...route.query, messageId: undefined }
    });
}
const global = computed(() => scope.value === "global");
const snapshot = shallowRef<UsageResult>();
const page = computed(() => (snapshot.value?.enabled ? snapshot.value : null));
const stats = computed(() => page.value?.summary);
const focused = shallowRef<Call>();
const previous = ref<string[]>([]);
const index = ref(0);
const size = ref(12);
const table = ref<HTMLElement>();
onMounted(() => {
  if (document.scrollingElement) document.scrollingElement.scrollTop = 0;
});
function turnPage(by: number) {
  index.value += by;
  table.value?.scrollIntoView?.({ block: "start" });
}
const hosts = computed(() => {
  const values = new Set<string>();
  if (hostFilter.value) values.add(hostFilter.value);
  for (const row of page.value?.recent ?? []) {
    const id = providerIdentity(row.provider);
    if (id) values.add(id[0]);
  }
  return [...values].sort();
});
const forHost = computed(() => {
  const rows = page.value?.recent ?? [];
  return trace.value && hostFilter.value
    ? rows.filter((r) => providerIdentity(r.provider)?.[0] === hostFilter.value)
    : rows;
});
const providers = computed(() => {
  const values = new Set<string>();
  if (instanceFilter.value && instanceFilter.value !== unassigned)
    values.add(instanceFilter.value);
  for (const row of forHost.value)
    if (row.provider && providerIdentity(row.provider)) values.add(row.provider);
  return [...values].sort();
});
const matched = computed(() => {
  if (!trace.value || !instanceFilter.value) return forHost.value;
  return forHost.value.filter((r) =>
    instanceFilter.value === unassigned
      ? !providerIdentity(r.provider)
      : r.provider === instanceFilter.value
  );
});
const metrics = computed(() => recentMetrics(matched.value));
const recent = computed(() =>
  matched.value.slice(index.value * size.value, (index.value + 1) * size.value)
);
const pages = computed(() => Math.ceil(matched.value.length / size.value));
watch([size, hostFilter, instanceFilter], () => {
  index.value = 0;
});
const busy = ref(false),
  error = ref("");
let active: AbortController | undefined;
async function read(stack: string[] = []) {
  active?.abort();
  const controller = (active = new AbortController());
  const { signal } = controller;
  busy.value = true;
  error.value = "";
  focused.value = undefined;
  const query = new URLSearchParams({ scope: scope.value, view: view.value });
  if (model.value) query.set("model", model.value);
  if (view.value === "recent") {
    if (entrypoint.value) query.set("entrypoint", entrypoint.value);
    if (personal.value) query.set("consumptionKeyId", personal.value);
    if (provider.value) query.set("apiProvider", provider.value);
    if (outcome.value) query.set("outcome", outcome.value);
    if (messageId.value) query.set("messageId", messageId.value);
  }
  if (stack.length) query.set("cursor", stack[stack.length - 1]);
  try {
    const caller = captureTaskCaller();
    const load = (params: URLSearchParams) =>
      fetchUsage(props.base, caller, params, signal, transport);
    const value =
      view.value === "recent"
        ? await readRecent(query, signal, load)
        : await load(query);
    if (signal.aborted) return;
    snapshot.value = value;
    index.value = 0;
    if (
      value.enabled &&
      target.value &&
      target.value === messageId.value &&
      !global.value
    )
      focused.value = value.recent.find((r) => r.messageId === target.value);
    previous.value = stack;
  } catch (e) {
    if (signal.aborted) return;
    if (e instanceof InvalidPage && stack.length) {
      await read();
      return;
    }
    snapshot.value = undefined;
    error.value = trace.value
      ? "暂时无法读取调用记录，请刷新或检查权限。"
      : "暂时无法读取使用情况，请刷新或检查权限。";
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
function switchScope(value: string) {
  if (scope.value === value) return;
  scope.value = value;
  hostFilter.value = instanceFilter.value = "";
  view.value = "recent";
  personal.value = provider.value = keyFilter.value = providerFilter.value = "";
  model.value = search.value = messageId.value = outcome.value = entrypoint.value = "";
}
function submit() {
  if (keyFilter.value.trim() && !keyId.test(keyFilter.value.trim())) {
    error.value = "请输入有效的个人 Key ID，请勿填写密钥。";
    return;
  }
  if (
    keyFilter.value.trim() === personal.value &&
    providerFilter.value.trim() === provider.value &&
    search.value.trim() === messageId.value
  )
    void read();
  personal.value = keyFilter.value.trim();
  provider.value = providerFilter.value.trim();
  messageId.value = search.value.trim();
}
watch(
  [scope, model, view, outcome, messageId, personal, provider, entrypoint],
  (_, prior) => {
    snapshot.value = undefined;
    if (prior?.length && !trace.value) {
      emit(
        "apply",
        global.value
          ? {}
          : {
              key: personal.value,
              model: model.value,
              entrypoint: entrypoint.value,
              outcome: outcome.value,
              messageId: messageId.value,
              requestedChannel: provider.value
            },
        global.value ? {} : undefined
      );
    }
    void read();
  },
  { immediate: true }
);
onBeforeUnmount(() => active?.abort());
</script>
<template>
  <div class="usage" :aria-busy="busy">
    <div class="llm-heading">
      <div v-if="admin" class="switch">
        <button :aria-pressed="!global" @click="switchScope('me')">
          {{ trace ? "我的调用" : "我的使用" }}
        </button>
        <button :aria-pressed="global" @click="switchScope('global')">
          {{ trace ? "全局调用" : "全局使用" }}
        </button>
      </div>
      <h2 v-else>{{ trace ? "我的调用" : "我的使用" }}</h2>
      <select v-if="snapshot?.enabled !== false" v-model="model" aria-label="实际模型">
        <option value="">全部模型</option>
        <option v-if="model && !models.includes(model)" :value="model">
          {{ model }}
        </option>
        <option v-for="id in models" :key="id" :value="id">{{ id }}</option>
      </select>
      <small v-if="isPreview" class="sample-label">模拟调用 · 仅用于本地演示</small>
      <button class="llm-button refresh" :disabled="busy" @click="read()">
        <RefreshRight />刷新
      </button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-else-if="!snapshot" class="llm-panel llm-notice" role="status">
      {{ trace ? "正在读取调用记录…" : "正在读取使用情况…" }}
    </div>
    <div v-else-if="!snapshot.enabled" class="llm-panel llm-notice" role="status">
      当前 Runtime 未启用用量观测。
    </div>
    <template v-else-if="page">
      <div
        v-if="
          page.coverage.missingUser ||
          page.coverage.modelLimit ||
          page.coverage.missedUsers ||
          page.coverage.missedPairs ||
          stats?.tokenOverflows
        "
        class="llm-warning"
        role="status"
      >
        统计覆盖不完整。{{ page.coverage.missingUser ? "个人统计容量已满。" : ""
        }}{{ page.coverage.modelLimit ? "部分模型未归组。" : ""
        }}<template v-if="global"
          >缺少用户归属 {{ number(page.coverage.missedUsers) }} 次，缺少用户模型归属
          {{ number(page.coverage.missedPairs) }} 次。</template
        ><template v-if="stats?.tokenOverflows"
          >已跳过 {{ number(stats.tokenOverflows) }} 个超限用量值。</template
        >
      </div>
      <details v-if="stats" :key="personal" class="llm-panel totals">
        <summary>
          <strong>{{
            personal && !global
              ? "账号运行累计（全部 Key）"
              : trace
                ? "Runtime 执行累计"
                : "Runtime 累计"
          }}</strong>
          <span
            >{{ model || "全部模型" }} · 已结束 {{ number(stats.finished) }} 次</span
          >
          <span
            >在途 {{ number(page.active) }} · 峰值
            {{ number(page.peak) }}（全模型）</span
          >
          <small>统计自 {{ stamp(page.startedAt, true) }}</small>
        </summary>
        <p class="scope-note">
          累计值只按使用范围和实际模型统计，不随下方调用筛选变化。
        </p>
        <div v-if="!trace" class="metrics">
          <div>
            <span>{{ model ? "已结束请求" : "请求次数" }}</span
            ><b>{{ number(stats.started ?? stats.finished) }}</b
            ><small
              >完成 {{ number(stats.outcomes.completed) }} · 拒绝
              {{ number(stats.outcomes.rejected) }}</small
            >
          </div>
          <div>
            <span>请求成功率</span><b>{{ percent(stats.successRate) }}</b
            ><small>已结束 {{ number(stats.finished) }} 次</small>
          </div>
          <div>
            <span>当前在途 · 全模型</span><b>{{ number(page.active) }}</b
            ><small>峰值 {{ number(page.peak) }}</small>
          </div>
          <div>
            <span>成功平均耗时</span><b>{{ duration(stats.averageMs) }}</b
            ><small :title="number(stats.firstTextSamples) + ' 个正文样本'"
              >首段正文 {{ duration(stats.averageFirstTextMs) }}</small
            >
          </div>
        </div>
        <div v-if="!trace" class="metrics tokens">
          <div v-for="(name, k) in tokenNames" :key="k">
            <span
              >{{ name }}
              <template v-if="k === 'input' || k === 'output'">Tokens</template></span
            >
            <b>{{ stats.tokens[k].samples ? number(stats.tokens[k].total) : "—" }}</b>
            <small
              >覆盖 {{ number(stats.tokens[k].samples) }} /
              {{ number(stats.outcomes.completed) }} 次成功</small
            >
          </div>
        </div>
        <div v-if="trace" class="selection">
          <strong>资源选择</strong
          ><span v-for="(name, k) in choices" :key="k" :class="k"
            ><i />{{ name }} <b>{{ number(stats[k]) }}</b></span
          >
          <details>
            <summary>执行统计</summary>
            <div class="evidence">
              <span
                >已准入 {{ number(stats.admitted) }} ·
                {{ percent(stats.admissionRate) }}</span
              >
              <span>确认提交 {{ number(stats.submitted) }}</span
              ><span>绑定 {{ number(stats.bound) }}</span>
              <span>上游响应 {{ number(stats.upstream) }}</span
              ><span>回执核验 {{ number(stats.verified) }}</span>
              <span>终态写出 {{ number(stats.terminal) }}</span>
              <span>提交后完成率 {{ percent(stats.submittedCompletionRate) }}</span>
              <span v-if="!model">未归属模型 {{ number(stats.unattributed) }}</span>
              <span v-for="(label, k) in results" :key="k"
                >{{ label }} {{ number(stats.outcomes[k]) }}</span
              >
              <span v-for="(label, k) in tokenNames" :key="k"
                >未完成请求 {{ label }}
                {{
                  stats.partialTokens[k].samples
                    ? number(stats.partialTokens[k].total)
                    : "—"
                }}（{{ stats.partialTokens[k].samples }} 次）</span
              >
            </div>
          </details>
        </div>
      </details>
      <section class="llm-panel log">
        <div class="controls">
          <strong v-if="trace">调用记录</strong>
          <div v-else class="tabs">
            <button :aria-pressed="view === 'recent'" @click="view = 'recent'">
              最近调用</button
            ><button
              v-if="global"
              :aria-pressed="view === 'users'"
              @click="view = 'users'"
            >
              用户汇总
            </button>
          </div>
          <form v-if="view === 'recent'" @submit.prevent="submit">
            <template v-if="trace">
              <select
                v-model="hostFilter"
                aria-label="筛选 Host"
                @change="instanceFilter = ''"
              >
                <option value="">全部 Host</option>
                <option v-for="name in hosts" :key="name" :value="name">
                  {{ name }}
                </option>
              </select>
              <select v-model="instanceFilter" aria-label="筛选 Provider 实例">
                <option value="">全部 Provider</option>
                <option v-if="!hostFilter" :value="unassigned">未归属实例</option>
                <option v-for="id in providers" :key="id" :value="id">
                  {{ hostFilter ? providerIdentity(id)?.[1] : id }}
                </option>
              </select>
            </template>
            <template v-else-if="consumption || preview">
              <input
                v-model="keyFilter"
                placeholder="个人 Key ID"
                aria-label="个人 Key ID"
                maxlength="36"
                pattern="[0-9a-f\-]{36}"
              />
              <input
                v-model="providerFilter"
                placeholder="指定全局渠道 ID"
                aria-label="指定全局渠道 ID"
                maxlength="64"
              />
            </template>
            <select v-model="entrypoint" aria-label="筛选接入入口">
              <option value="">全部入口</option>
              <option v-for="(label, key) in entryNames" :key="key" :value="key">
                {{ label }}
              </option>
            </select>
            <select v-model="outcome" aria-label="筛选结果">
              <option value="">全部结果</option>
              <option v-for="(v, k) in results" :key="k" :value="k">{{ v }}</option>
            </select>
            <label
              ><button aria-label="搜索"><Search /></button
              ><input
                v-model="search"
                type="search"
                placeholder="输入 Message ID，按回车搜索"
                aria-label="Message ID"
                maxlength="128"
                pattern="[a-zA-Z0-9_.:\-]{1,128}"
                @search="!search && messageId && submit()"
            /></label>
          </form>
        </div>
        <TraceSummary v-if="trace" :rows="matched" @inspect="instanceFilter = $event" />
        <section
          v-else-if="view === 'recent'"
          class="performance"
          aria-label="近期调用指标"
        >
          <div class="window-head">
            <b>近期表现</b>
            <span>筛选后 {{ number(metrics.total) }} 次 · 跨页统计</span>
            <span v-if="page.recent.length" class="period"
              >{{ stamp(page.recent[page.recent.length - 1].finishedAt, true) }} 至
              {{ stamp(page.recent[0].finishedAt, true) }}</span
            >
          </div>
          <div class="metrics">
            <div>
              <span>请求成功率</span><b>{{ percent(metrics.success) }}</b>
              <small>成功 {{ metrics.completed }} / {{ metrics.total }} 次</small>
            </div>
            <div>
              <span>首字延迟 <em>P90</em></span
              ><b>{{ duration(metrics.p90) }}</b>
              <small>{{ metrics.textSamples }} 次流式正文</small>
            </div>
            <div>
              <span>输出速度 <em>P50</em></span>
              <b
                >{{ speedLabel(metrics.median)
                }}<small v-if="metrics.median != null"> tok/s</small></b
              >
              <small>端到端 · {{ metrics.speedSamples }} 次成功</small>
            </div>
            <div>
              <span>缓存读取率</span><b>{{ percent(metrics.cacheRatio) }}</b>
              <small
                >输入 Token · 覆盖 {{ metrics.cacheSamples }} /
                {{ metrics.completed }} 次成功</small
              >
            </div>
          </div>
          <details class="explain">
            <summary>统计口径与样本</summary>
            <p>
              成功率按筛选后的全部保留记录计算。以下指标只统计成功请求。缺少数据用 —
              表示，不计作零。
            </p>
            <p>
              首字延迟从请求开始到网关首次写出非空文本，P90 取升序第 ⌈90% × 样本数⌉
              项。无正文的工具调用不计入。
            </p>
            <p>
              输出速度为每次输出 Token 数除以完整耗时（含排队、首字等待及交付），P50
              取中位数。它反映单次请求的端到端速度。
            </p>
            <p>
              缓存读取率按 Token
              加权。仅统计普通输入、缓存读取和缓存写入均已报告且总输入大于零的请求。<template
                v-if="metrics.cacheSamples"
                >读取 {{ number(metrics.read) }} / 总输入
                {{ number(metrics.input) }} Token。</template
              ><template v-else>暂无完整样本。</template>
            </p>
            <p>
              按请求看，{{ metrics.readSamples }} 次成功调用报告了缓存读取量，{{
                metrics.hits
              }}
              次读取量大于零。资源复用不能证明命中缓存。
            </p>
          </details>
        </section>
        <div ref="table" class="scroll">
          <table
            v-if="view === 'recent' && recent.length"
            class="recent"
            :class="{ 'route-table': trace }"
            :aria-label="trace ? '调用追踪明细' : '使用明细'"
          >
            <thead>
              <tr>
                <th>结束时间</th>
                <template v-if="trace">
                  <th>实际模型 / Message ID</th>
                  <th>Provider 实例 / Host</th>
                  <th>本地渠道 / 上游请求模型</th>
                  <th>资源选择</th>
                  <th>交付证据</th></template
                ><template v-else>
                  <th>实际模型</th>
                  <th class="num" title="普通输入不含缓存读取与写入">
                    普通输入 / 输出
                  </th>
                  <th class="num">缓存读 / 写</th>
                  <th class="num">读取率</th>
                  <th class="num">首字延迟</th>
                  <th class="num">速度 <small>tok/s</small></th></template
                >
                <th class="num">耗时</th>
                <th>结果</th>
                <th />
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in recent"
                :key="row.sequence"
                tabindex="0"
                @click="focused = row"
                @keydown.enter="focused = row"
                @keydown.space.prevent="focused = row"
              >
                <td data-title="结束时间" :title="stamp(row.finishedAt, true)">
                  {{ stamp(row.finishedAt)
                  }}<small v-if="global" class="sub user" :title="row.userId">{{
                    row.userId
                  }}</small>
                </td>
                <template v-if="trace">
                  <td class="model" :title="row.model">
                    {{ row.model ?? "未确认模型"
                    }}<small class="sub" :title="row.messageId">{{
                      row.messageId && row.messageId.length > 20
                        ? row.messageId.slice(0, 8) + "…" + row.messageId.slice(-8)
                        : (row.messageId ?? "无 Message ID")
                    }}</small>
                  </td>
                  <td
                    class="route-id"
                    data-title="Provider / Host"
                    :title="row.provider"
                  >
                    {{ providerIdentity(row.provider)?.[1] ?? "未归属"
                    }}<small class="sub">{{
                      providerIdentity(row.provider)?.[0]
                    }}</small>
                  </td>
                  <td
                    class="route-id"
                    data-title="本地渠道 / 上游请求"
                    :title="
                      [row.apiProvider, row.upstreamRequestModel]
                        .filter(Boolean)
                        .join(' · ')
                    "
                  >
                    {{ deliveredChannel(row) || row.apiProvider || "—"
                    }}<small class="sub">{{ row.upstreamRequestModel ?? "—" }}</small>
                  </td>
                  <td data-title="资源选择" :class="row.selection">
                    <i v-if="row.selection" />{{
                      row.selection ? choices[row.selection] : "—"
                    }}
                  </td>
                  <td data-title="回执 / 终态">
                    {{ row.receiptVerified ? "回执已核验" : "回执未确认"
                    }}<small class="sub">{{
                      row.writeFailed
                        ? "写出失败"
                        : row.terminalWritten
                          ? "终态已写出"
                          : "终态未确认"
                    }}</small>
                  </td>
                </template>
                <template v-else>
                  <td class="model" :title="row.model">
                    {{ row.model ?? "—" }}
                    <small class="sub" :title="row.consumptionKeyName">{{
                      [
                        row.consumptionKeyName,
                        deliveredChannel(row) ||
                          (row.requestedApiProvider
                            ? "指定 " +
                              (row.requestedApiProviderName || row.requestedApiProvider)
                            : ""),
                        row.entrypoint && entryNames[row.entrypoint],
                        row.streaming == null ? "" : row.streaming ? "流式" : "非流式"
                      ]
                        .filter(Boolean)
                        .join(" · ") || "—"
                    }}</small>
                  </td>
                  <td class="num" data-title="普通输入 / 输出">
                    {{ number(row.tokens.input) }} <span>/</span>
                    {{ number(row.tokens.output) }}
                  </td>
                  <td class="num" data-title="缓存读 / 写">
                    {{ number(row.tokens.cacheRead) }} <span>/</span>
                    {{ number(row.tokens.cacheCreation) }}
                  </td>
                  <td class="num" data-title="读取率">
                    {{
                      row.outcome === "completed"
                        ? percent(cacheInput(row)?.ratio)
                        : "—"
                    }}
                  </td>
                  <td class="num" data-title="首字延迟">
                    {{ duration(row.firstTextMs) }}
                  </td>
                  <td class="num" data-title="速度 tok/s">
                    {{ speedLabel(outputSpeed(row)) }}
                  </td>
                </template>
                <td class="num" data-title="耗时">{{ duration(row.durationMs) }}</td>
                <td>
                  <span
                    class="label"
                    :class="row.outcome"
                    :title="
                      row.reason
                        ? (meteringReasons[row.reason] ??
                          settlementReasons[row.reason] ??
                          accessReasons[row.reason] ??
                          row.reason)
                        : undefined
                    "
                    >{{ results[row.outcome] }}</span
                  >
                </td>
                <td><ArrowRight /></td>
              </tr>
            </tbody>
          </table>

          <table v-else-if="view === 'users' && page.users.length">
            <thead>
              <tr>
                <th>用户</th>
                <th>{{ model ? "已结束请求" : "请求次数" }}</th>
                <th>成功率</th>
                <th>输入</th>
                <th>输出</th>
                <th>缓存读取</th>
                <th>成功平均耗时</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="{ userId, summary: s } in page.users" :key="userId">
                <td>{{ userId }}</td>
                <td>{{ number(s.started ?? s.finished) }}</td>
                <td>{{ percent(s.successRate) }}</td>
                <td
                  v-for="(t, fieldIndex) in [
                    s.tokens.input,
                    s.tokens.output,
                    s.tokens.cacheRead
                  ]"
                  :key="fieldIndex"
                  :title="'覆盖 ' + t.samples + ' 次成功'"
                >
                  {{ t.samples ? number(t.total) : "—" }}
                </td>
                <td>{{ duration(s.averageMs) }}</td>
              </tr>
            </tbody>
          </table>
          <div v-else class="empty">
            {{
              view === "users"
                ? "暂无用户统计"
                : messageId ||
                    outcome ||
                    model ||
                    personal ||
                    provider ||
                    entrypoint ||
                    hostFilter ||
                    instanceFilter
                  ? "保留的明细中未找到匹配调用。请确认查询范围，或在请求完成后刷新。"
                  : "暂无调用记录"
            }}
          </div>
        </div>
        <footer>
          <div v-if="view === 'recent'">
            本范围保留 {{ number(page.retention.retained) }} 条 · 已淘汰
            {{ number(page.retention.evicted) }} 条<small v-if="page.retention.retained"
              >{{ stamp(page.retention.oldestAt, true) }} 至
              {{ stamp(page.retention.latestAt, true) }}</small
            >
          </div>
          <span v-else>按用户 ID 排序 · Token 仅统计完整成功请求</span>
          <div v-if="view === 'recent' && matched.length > 12" class="pagination">
            <select v-model.number="size" aria-label="每页条数">
              <option v-for="n in [12, 25, 50, 100]" :key="n" :value="n">
                {{ n }} 条 / 页
              </option>
            </select>
            <button :disabled="busy || !index" @click="turnPage(-1)">上一页</button>
            <span>{{ index + 1 }} / {{ pages }}</span>
            <button :disabled="busy || index + 1 >= pages" @click="turnPage(1)">
              下一页
            </button>
          </div>
          <div v-else-if="page.nextCursor || previous.length" class="pagination">
            <button
              :disabled="busy || !previous.length"
              @click="read(previous.slice(0, -1))"
            >
              上一页</button
            ><span>{{ previous.length + 1 }}</span
            ><button
              :disabled="busy || !page.nextCursor"
              @click="page.nextCursor && read([...previous, page.nextCursor])"
            >
              下一页
            </button>
          </div>
        </footer>
      </section>
      <CallDetail
        v-if="focused"
        :call="focused"
        :admin="admin"
        :global="global"
        :trace="trace"
        :preview="isPreview"
        @close="close"
      />
    </template>
  </div>
</template>
<style scoped src="./usage.css"></style>
