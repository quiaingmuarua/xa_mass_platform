<script setup lang="ts">
import { useRoute, useRouter } from "vue-router";
import { demoKey } from "../preview/key";
import { computed, inject, ref, shallowRef, watch, onBeforeUnmount } from "vue";
import { RefreshRight, Search, ArrowRight } from "@element-plus/icons-vue";
import { captureTaskCaller } from "../identity";
import CallDetail from "./CallDetail.vue";
import { previewUsage } from "./preview";
import {
  type Call,
  type UsageResult,
  fetchUsage,
  InvalidPage,
  choices,
  results,
  tokenNames,
  number,
  duration,
  percent,
  stamp
} from "./usage";
const props = defineProps<{
  base: string;
  admin: boolean;
  observe: boolean;
  preview: boolean;
  models: string[];
  consumption?: boolean;
}>();
const demo = inject(demoKey, null);
const route = useRoute(),
  router = useRouter();
const target = computed(() =>
  typeof route.query.messageId === "string" &&
  /^[a-zA-Z0-9_.:-]{1,128}$/.test(route.query.messageId)
    ? route.query.messageId
    : ""
);
const scope = ref("me"),
  model = ref(""),
  view = ref("recent"),
  outcome = ref(""),
  entrypoint = ref(""),
  search = ref(""),
  personal = ref(""),
  provider = ref(""),
  keyFilter = ref(""),
  providerFilter = ref(""),
  messageId = ref("");
watch(
  () => route.fullPath,
  () => {
    scope.value = "me";
    view.value = "recent";
    outcome.value = entrypoint.value = "";
    personal.value = provider.value = keyFilter.value = providerFilter.value = "";
    search.value = messageId.value = target.value;
    model.value =
      !target.value &&
      typeof route.query.model === "string" &&
      props.models.includes(route.query.model)
        ? route.query.model
        : "";
  },
  { immediate: true }
);
function close() {
  focused.value = undefined;
  if (target.value) void router.replace("/llm/usage");
}
const global = computed(() => scope.value === "global");
const snapshot = shallowRef<UsageResult>();
const page = computed(() => (snapshot.value?.enabled ? snapshot.value : null));
const stats = computed(() => page.value?.summary);
const focused = shallowRef<Call>();
const previous = ref<string[]>([]);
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
    const value =
      import.meta.env.DEV && props.preview && demo
        ? previewUsage(
            query,
            props.admin,
            props.models,
            demo.records.value,
            captureTaskCaller().userId,
            props.observe
          )
        : await fetchUsage(props.base, captureTaskCaller(), query, signal);
    if (signal.aborted) return;
    snapshot.value = value;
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
    error.value = "暂时无法读取使用情况，请刷新或检查权限。";
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
function switchScope(value: string) {
  if (scope.value === value) return;
  scope.value = value;
  view.value = "recent";
  personal.value = provider.value = keyFilter.value = providerFilter.value = "";
  model.value = search.value = messageId.value = outcome.value = entrypoint.value = "";
}
function submit() {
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
  () => {
    snapshot.value = undefined;
    void read();
  },
  { immediate: true }
);
onBeforeUnmount(() => active?.abort());
</script>
<template>
  <div class="usage" :aria-busy="busy">
    <p v-if="demo" class="llm-muted">模拟调用 · 仅用于本地演示</p>
    <div class="llm-heading">
      <div v-if="admin" class="switch">
        <button :aria-pressed="!global" @click="switchScope('me')">我的使用</button>
        <button :aria-pressed="global" @click="switchScope('global')">全局使用</button>
      </div>
      <h2 v-else>我的使用</h2>
      <select v-if="snapshot?.enabled !== false" v-model="model" aria-label="实际模型">
        <option value="">全部模型</option>
        <option v-for="id in models" :key="id" :value="id">{{ id }}</option>
      </select>
      <button class="llm-button refresh" :disabled="busy" @click="read()">
        <RefreshRight />刷新
      </button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-else-if="!snapshot" class="llm-panel llm-notice" role="status">
      正在读取使用情况…
    </div>
    <div v-else-if="!snapshot.enabled" class="llm-panel llm-notice" role="status">
      当前 Runtime 未启用用量观测。
    </div>
    <template v-else-if="page">
      <div class="time">
        当前 Runtime · 统计自 {{ stamp(page.startedAt, true)
        }}<span>{{ stamp(page.snapshotAt) }} 更新</span>
      </div>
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
      <section v-if="stats" class="llm-panel totals">
        <div class="metrics">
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
        <div class="metrics tokens">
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
        <div class="selection">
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
      </section>
      <section class="llm-panel log">
        <div class="controls">
          <div class="tabs">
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
            <template v-if="consumption || preview">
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
              <option value="native">Native</option>
              <option value="desktop">Desktop 兼容</option>
              <option value="playground">Playground</option>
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
                placeholder="精确搜索 Message ID"
                aria-label="Message ID"
                maxlength="128"
                @search="submit"
            /></label>
          </form>
        </div>
        <div class="scroll">
          <table v-if="view === 'recent' && page.recent.length" class="recent">
            <thead>
              <tr>
                <th>结束时间</th>
                <th v-if="global">用户</th>
                <th>实际模型</th>
                <th>选择</th>
                <th>输入</th>
                <th>输出</th>
                <th>首段正文</th>
                <th>耗时</th>
                <th>结果</th>
                <th />
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in page.recent"
                :key="row.sequence"
                tabindex="0"
                @click="focused = row"
                @keydown.enter="focused = row"
                @keydown.space.prevent="focused = row"
              >
                <td :title="stamp(row.finishedAt, true)">
                  {{ stamp(row.finishedAt) }}
                </td>
                <td v-if="global">{{ row.userId }}</td>
                <td class="model" :title="row.model">{{ row.model ?? "—" }}</td>
                <td :class="row.selection">
                  <i v-if="row.selection" />{{
                    row.selection ? choices[row.selection] : "—"
                  }}
                </td>
                <td>{{ number(row.tokens.input) }}</td>
                <td>{{ number(row.tokens.output) }}</td>
                <td>{{ duration(row.firstTextMs) }}</td>
                <td>{{ duration(row.durationMs) }}</td>
                <td>
                  <span class="label" :class="row.outcome" :title="row.reason">{{
                    results[row.outcome]
                  }}</span>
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
                  v-for="(t, index) in [
                    s.tokens.input,
                    s.tokens.output,
                    s.tokens.cacheRead
                  ]"
                  :key="index"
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
                : messageId || outcome || model
                  ? "保留的明细中未找到匹配调用。请确认查询范围，或在请求完成后刷新。"
                  : "暂无调用记录"
            }}
          </div>
        </div>
        <footer>
          <div v-if="view === 'recent'">
            本范围保留 {{ number(page.retention.retained) }} 条 · 已覆盖
            {{ number(page.retention.evicted) }} 条<small v-if="page.retention.retained"
              >{{ stamp(page.retention.oldestAt, true) }} 至
              {{ stamp(page.retention.latestAt, true) }}</small
            >
          </div>
          <span v-else>按用户 ID 排序 · Token 仅统计完整成功请求</span>
          <div v-if="page.nextCursor || previous.length" class="pagination">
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
        :global="global"
        :observe="observe"
        :preview="!!demo"
        @close="close"
      />
    </template>
  </div>
</template>
<style scoped src="./usage.css"></style>
