<script setup lang="ts">
import { mappings, nativeName } from "../supply/summary";
import { inject, computed, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { ElDrawer } from "element-plus";
import { Refresh, Monitor, ArrowDown, ArrowRight } from "@element-plus/icons-vue";
import { SupplyFailure } from "../supply/managed";
import {
  discover,
  describe,
  remoteOperation,
  remoteIssue,
  states,
  type RemoteManager,
  type RemoteView
} from "../supply/remote";
import { qualifiedChannelsKey } from "../shared/context";
import { authenticationLabel } from "../supply/summary";
const strict = inject(
  qualifiedChannelsKey,
  computed(() => false)
);
const props = defineProps<{ base: string }>();
const emit = defineEmits<{ available: [value: boolean] }>();
const controller = new AbortController();
const directory = shallowRef<Awaited<ReturnType<typeof discover>>>();
const target = shallowRef<RemoteManager>();
const view = ref<RemoteView>();
const search = ref("");
const exact = ref("");
const busy = ref(false);
const error = ref("");
const message = ref("");
const selected = ref("");
const open = ref(false);
const editing = ref(false);
const models = ref<string[]>([]);
const capacity = ref(1);
const row = computed(() => view.value?.providers[selected.value]);
const route = computed(() =>
  row.value?.apiProvider ? view.value?.apiProviders[row.value.apiProvider] : undefined
);
const remaining = computed(
  () =>
    15000 -
    Object.entries(view.value?.providers ?? {}).reduce(
      (sum, [id, p]) => sum + (selected.value === id ? 0 : p.maxParallel),
      0
    )
);
const list = computed(
  () =>
    directory.value?.managers.filter((m) =>
      [m.hostKey, m.providerUserId, m.workerId]
        .join(" ")
        .toLowerCase()
        .includes(search.value.trim().toLowerCase())
    ) ?? []
);
const count = computed(() =>
  Object.values(view.value?.providers ?? {}).reduce((n, p) => n + p.maxParallel, 0)
);
const readiness: Record<string, string> = {
  HOT_SCORE_OVERDUE: "可尝试调度",
  HELD_HOT: "等待调度资格",
  PAUSED: "管理已暂停",
  RECOVERY: "恢复中",
  COLD: "暂无就绪证据",
  MISSING: "未取得状态"
};
const localTime = (t: string) => new Date(t).toLocaleTimeString();
let timer: number | undefined;
let polls = 0;
function resetPoll() {
  window.clearTimeout(timer);
  timer = undefined;
}
function diagnose(e: unknown) {
  error.value = remoteIssue(e instanceof SupplyFailure ? e.code : undefined);
}
async function refresh() {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  message.value = "";
  resetPoll();
  try {
    const result = await discover(props.base, controller.signal, exact.value.trim());
    if (controller.signal.aborted) return;
    if (!result)
      error.value = "当前 Runtime 未提供远程管理接口，请核对部署版本和入口配置。";
    directory.value = result;
    emit("available", !!result?.enabled);
    target.value = undefined;
    view.value = undefined;
  } catch (e) {
    if (controller.signal.aborted) return;
    directory.value = undefined;
    target.value = undefined;
    view.value = undefined;
    emit("available", false);
    if (e instanceof SupplyFailure && e.status === 403)
      error.value = e.permissionDenied
        ? "远程管理需要平台管理员账号、运行观察和 XA LLM 访问权限。"
        : e.message;
    else error.value = "暂时无法读取管理组，请检查连接后刷新。";
  } finally {
    busy.value = false;
  }
}
async function load(m: RemoteManager, force = false) {
  if (busy.value) return;
  resetPoll();
  message.value = "";
  error.value = "";
  if (!force && m.workerId === target.value?.workerId) {
    target.value = undefined;
    view.value = undefined;
    return;
  }
  if (target.value?.workerId !== m.workerId) view.value = undefined;
  target.value = m;
  busy.value = true;
  try {
    view.value = await describe(props.base, controller.signal, m);
    if (open.value) {
      if (!row.value) close();
      else {
        // A full read replaces the revision and the fields edited against it together.
        show(selected.value, editing.value);
        message.value = "已重新读取主机配置。请核对模型和并发后再操作。";
      }
    }
  } catch (e) {
    diagnose(e);
  } finally {
    busy.value = false;
  }
}
function show(id: string, edit: boolean) {
  selected.value = id;
  editing.value = edit;
  message.value = "";
  polls = 0;
  models.value = [...(row.value?.models ?? [])];
  capacity.value = row.value?.maxParallel ?? 1;
  open.value = true;
  poll();
}
function poll() {
  resetPoll();
  if (
    open.value &&
    ["draining", "enabling"].includes(row.value?.state ?? "") &&
    polls++ < 20
  )
    timer = window.setTimeout(() => void act("OBSERVE"), 1500);
}
async function act(op: "OBSERVE" | "ENABLE" | "DISABLE" | "CONFIGURE") {
  const v = view.value,
    m = target.value,
    id = selected.value;
  if (!v || !m || !row.value || busy.value || error.value) return;
  resetPoll();
  busy.value = true;
  try {
    const page = await remoteOperation(
      props.base,
      controller.signal,
      m,
      v,
      id,
      op === "CONFIGURE" && strict.value ? "RESIZE" : op,
      op === "CONFIGURE"
        ? {
            ...(strict.value ? {} : { models: models.value }),
            maxParallel: capacity.value
          }
        : undefined
    );
    v.providers[id] = page.providers[id];
    v.revision = page.revision;
    v.lastOperationId = page.lastOperationId;
    v.observedAt = page.observedAt;
    if (op !== "OBSERVE") {
      message.value =
        op === "CONFIGURE"
          ? "配置已保存到主机，账号保持停用。"
          : op === "ENABLE"
            ? "已保存启用设置，请核对连接与实际调用。"
            : "已停止接收新请求。";
      if (op === "CONFIGURE") editing.value = false;
      polls = 0;
    }
    poll();
  } catch (e) {
    diagnose(e);
  } finally {
    busy.value = false;
  }
}
function close() {
  resetPoll();
  open.value = false;
  message.value = "";
}
onMounted(refresh);
onBeforeUnmount(() => {
  resetPoll();
  controller.abort();
});
</script>
<template>
  <section v-if="directory || error || busy" class="live">
    <header class="bar">
      <div>
        <strong>远程管理</strong
        ><small v-if="directory?.enabled"
          >选择主机读取当前配置。登记记录不代表管理连接在线。</small
        >
      </div>
      <button class="llm-button" :disabled="busy" @click="refresh">
        <Refresh />刷新登记
      </button>
    </header>
    <div v-if="error && !open" class="llm-warning" role="alert">
      {{ error }}
      <button
        v-if="target"
        class="llm-button"
        :disabled="busy"
        @click="load(target, true)"
      >
        重新读取
      </button>
    </div>
    <div v-if="directory && !directory.enabled && !error" class="llm-panel empty">
      当前部署未开启远程管理。外部 Host 仍可提供推理，启停和并发由所在主机维护。
      <details>
        <summary>如何在工作台管理</summary>
        在部署配置中启用 applications.llm.remote-management，在目标 Host 启用
        management.enabled，并为供给账号授权 llm-host-managers 组。
      </details>
    </div>
    <template v-if="directory?.enabled">
      <div v-if="directory.truncated || exact" class="bar">
        <span>最多显示 1,000 个登记身份</span>
        <input
          v-model="exact"
          class="query"
          placeholder="输入完整 Manager Worker ID"
          @keydown.enter.prevent="refresh"
        />
        <button class="llm-button" :disabled="busy" @click="refresh">精确查询</button>
      </div>
      <small v-if="directory.unreadable"
        >{{ directory.unreadable }} 条登记缺少当前可核对的身份或属性。</small
      >
      <input
        v-if="directory.managers.length > 5"
        v-model="search"
        class="query"
        placeholder="查找主机、供给方或管理 Worker"
      />
      <div v-if="!list.length" class="llm-panel empty">
        {{
          search || exact
            ? "没有匹配的管理 Worker，请核对筛选条件。"
            : "当前未发现在线管理通道。文件部署的 Host 仍可提供推理。需要远程调容时，请核对 Manager Worker 和 llm-host-managers 授权。"
        }}
      </div>
      <article v-for="m in list" :key="m.workerId" class="llm-panel">
        <button
          class="headline"
          :disabled="busy"
          :aria-expanded="target?.workerId === m.workerId"
          @click="load(m)"
        >
          <span class="badge"><Monitor /></span>
          <span
            ><strong
              >{{ m.hostKey }} ·
              {{ readiness[directory.scheduling[m.workerId]] ?? "状态未知" }}</strong
            ><small>供给方 {{ m.providerUserId }} · {{ m.workerId }}</small></span
          >
          <span class="action"
            >{{
              target?.workerId === m.workerId
                ? busy
                  ? "读取中…"
                  : "收起"
                : "读取配置"
            }}<component :is="target?.workerId === m.workerId ? ArrowDown : ArrowRight"
          /></span>
        </button>
        <template v-if="target?.workerId === m.workerId && view">
          <div class="bar summary">
            <span
              >{{ Object.keys(view.providers).length }} 个账号 · 配置并发
              {{ count }}</span
            >
            <span
              >{{ error ? "上次回执" : "管理回执" }} {{ localTime(view.observedAt) }} ·
              修订 {{ view.revision }}</span
            >
            <button class="action" :disabled="busy" @click="load(m, true)">
              重新读取
            </button>
          </div>
          <div v-if="!Object.keys(view.providers).length" class="empty">
            管理连接可用，暂无推理实例。请在主机上声明账号。
          </div>
          <div v-for="(p, id) in view.providers" :key="id" class="inst">
            <span
              ><strong>{{ id }}</strong
              ><small>{{ p.apiProvider ?? "内联渠道" }}</small></span
            >
            <span class="models">{{ p.models.join(" · ") }}</span>
            <span
              ><b>{{ p.connected }} / {{ p.maxParallel }}</b
              ><small>连接 / 配置并发</small></span
            >
            <span :class="{ ok: p.state === 'enabled' }"
              >{{ states[p.state] }}<small>执行中 {{ p.active }}</small></span
            >
            <div class="actions">
              <button
                class="action"
                :disabled="busy || !!error"
                @click="show(String(id), false)"
              >
                详情
              </button>
              <button
                v-if="!p.readOnly"
                class="llm-button"
                :disabled="busy || !!error"
                @click="show(String(id), true)"
              >
                {{
                  strict
                    ? p.enabled
                      ? "停用并调容"
                      : "调整并发"
                    : p.enabled
                      ? "停用并编辑"
                      : "编辑"
                }}</button
              ><small v-else>只读</small>
            </div>
          </div>
          <details class="mapping">
            <summary>
              已采用的渠道映射 · {{ Object.keys(view.apiProviders).length }}
            </summary>
            <div v-for="(c, id) in view.apiProviders" :key="id">
              <b>{{ id }} · {{ authenticationLabel(c.authentication) }}</b>
              <span v-if="c.definitionId"
                >{{ c.definitionId }} v{{ c.definitionRevision }}</span
              >
              <div
                v-for="{ protocol, id: actual, upstream: out } in mappings(c)"
                :key="protocol + actual"
              >
                <span v-if="c.protocols">{{ nativeName(protocol) }} · </span
                >{{ actual }} → {{ out }}
              </div>
            </div>
          </details>
        </template>
      </article>
    </template>
    <small v-else-if="busy">正在读取管理组…</small>
    <ElDrawer
      v-model="open"
      title="管理远程实例"
      size="min(530px,100vw)"
      :show-close="!busy"
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      @closed="close"
    >
      <div v-if="row && target && view" class="remote-form">
        <div>
          <small>{{ target.hostKey }} / {{ row.apiProvider ?? "内联渠道" }}</small>
          <h2>{{ selected }}</h2>
        </div>
        <section class="stats">
          <strong>{{ states[row.state] }}</strong> · {{ row.active }} 个执行中 ·
          {{ row.connected }} / {{ row.maxParallel }} 已连接
          <small
            >连接数不代表空闲容量。刚重连的 Worker 可能仍在等待恢复，绑定窗口为 5
            秒。</small
          >
          修订
          {{ view.revision }} · {{ localTime(view.observedAt)
          }}<small
            >{{ row.credentialConfigured ? "凭据由主机保管" : "未配置上游凭据" }} ·
            {{
              authenticationLabel(route?.authentication ?? row.authentication)
            }}</small
          >
        </section>
        <p v-if="error" role="alert" class="llm-warning">
          {{ error }}<br />上次已确认修订
          {{ view.revision }}。重新读取会用主机配置替换未保存的修改。
        </p>
        <p v-else-if="row.readOnly" class="llm-warning">
          {{ remoteIssue(row.readOnly) }}
        </p>
        <p v-else-if="message" role="status">{{ message }}</p>
        <p v-if="row.state === 'draining'" role="status">
          等待在途执行和终态发送结束。关闭面板不会中断排空。
        </p>
        <p v-else-if="row.state === 'failed'" role="alert">
          未完成安装，请检查主机接入与上游健康设置。可停用后重试。
        </p>
        <p v-else-if="editing && row.enabled">
          仅停止此账号的新请求，已进入的请求继续完成。停用后关闭面板，账号仍保持停用。
        </p>
        <template v-if="editing && row.state === 'disabled' && route && !row.readOnly">
          <template v-if="route.protocols">
            <p v-for="(ids, name) in row.modelsByProtocol" :key="name">
              {{ nativeName(String(name)) }} · {{ ids?.join("、") }}
            </p>
            <small>各协议共用下方并发。调整型号范围请使用管理 API。</small>
          </template>
          <p v-else-if="strict">
            固定模型 ·
            {{
              row.models.join("、")
            }}。如需更换订阅或调整模型，请供给方在本机另建账号。
          </p>
          <fieldset v-else>
            <legend>供给模型 · 已选 {{ models.length }} 个</legend>
            <label v-for="(out, id) in route.modelMapping" :key="id">
              <input
                v-model="models"
                type="checkbox"
                :value="id"
                :disabled="busy || !!error"
              />
              <span
                >{{ id }} <small v-if="out !== id">上游 → {{ out }}</small></span
              ></label
            >
          </fieldset>
          <label
            >共享并发
            <input
              v-model.number="capacity"
              class="query"
              type="number"
              min="1"
              :max="remaining"
              :disabled="busy || !!error"
          /></label>
          <small
            >此账号的所有模型共享并发。保存将更新主机的
            worker.json，账号保持停用。</small
          >
        </template>
        <template v-else
          ><b>供给模型</b>
          <div v-for="id in row.models" :key="id">
            {{ id }} → {{ route?.modelMapping[id] ?? id }}
          </div></template
        >
      </div>
      <template #footer>
        <div v-if="row && target" class="actions">
          <button class="llm-button" :disabled="busy" @click="close">关闭</button>
          <button
            v-if="error"
            class="llm-button primary-action"
            :disabled="busy"
            @click="load(target, true)"
          >
            重新读取
          </button>
          <template v-else>
            <button class="llm-button" :disabled="busy" @click="act('OBSERVE')">
              更新状态
            </button>
            <template v-if="!row.readOnly && row.state !== 'draining'">
              <button
                v-if="row.enabled"
                class="llm-button primary-action"
                :disabled="busy"
                @click="act('DISABLE')"
              >
                {{ editing ? "确认停用并排空" : "停用实例" }}
              </button>
              <button
                v-else-if="editing"
                class="llm-button primary-action"
                :disabled="
                  busy ||
                  !models.length ||
                  !Number.isInteger(capacity) ||
                  capacity < 1 ||
                  capacity > remaining
                "
                @click="act('CONFIGURE')"
              >
                保存修改
              </button>
              <template v-else
                ><button
                  class="llm-button"
                  :disabled="busy"
                  @click="show(selected, true)"
                >
                  编辑</button
                ><button
                  class="llm-button primary-action"
                  :disabled="busy"
                  @click="act('ENABLE')"
                >
                  启用实例
                </button></template
              >
            </template></template
          >
        </div>
      </template>
    </ElDrawer>
  </section>
</template>
<style scoped>
.live,
.remote-form {
  display: grid;
  gap: 14px;
  overflow-wrap: anywhere;
  min-width: 0;
}
.live article {
  overflow: hidden;
  padding: 0;
}
.bar,
.actions,
.action,
.badge,
.remote-form label {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.actions {
  justify-content: flex-end;
}
.bar {
  justify-content: space-between;
}
.bar strong {
  font-size: 17px;
}
small {
  display: block;
  color: var(--rv-text-secondary);
  font-size: 12px;
  line-height: 1.65;
}
button {
  cursor: pointer;
}
button:disabled {
  opacity: 0.6;
  cursor: default;
}
.headline,
.action {
  color: inherit;
  border: 0;
  background: none;
}
.headline,
.inst {
  display: grid;
  width: 100%;
  gap: 14px;
  align-items: center;
  padding: 16px 18px;
  text-align: left;
  line-height: 1.6;
  font-size: 14px;
}
.headline {
  grid-template-columns: 36px 1fr auto;
}
.headline:hover,
.summary,
.stats {
  background: var(--rv-bg);
}
.inst {
  grid-template-columns: minmax(100px, 1fr) minmax(0, 2fr) auto 84px auto;
  border-top: 1px solid var(--rv-border);
}
.badge {
  background: var(--rv-primary-soft);
  width: 36px;
  height: 36px;
  border-radius: 10px;
  justify-content: center;
  color: var(--rv-primary);
}
svg {
  width: 16px;
  height: 16px;
}
.action {
  color: var(--rv-primary);
  padding: 0;
  gap: 4px;
}
.summary,
.mapping,
.stats {
  padding: 12px 18px;
  font-size: 13px;
}
.mapping {
  border-top: 1px solid var(--rv-border);
}
.mapping summary {
  cursor: pointer;
}
.mapping > div {
  margin: 12px 0;
  line-height: 1.75;
}
.remote-form {
  line-height: 1.65;
  gap: 12px;
}
.remote-form h2,
.remote-form p {
  margin: 0;
}
.stats,
fieldset,
.query {
  border-radius: 10px;
  border: 1px solid var(--rv-border);
}
fieldset {
  padding: 16px;
  min-width: 0;
}
.remote-form label {
  padding: 7px 0;
}
.query {
  padding: 9px 12px;
  min-width: 0;
  color: inherit;
  background: var(--rv-bg);
}
.ok {
  color: var(--rv-primary);
}
@media (max-width: 760px) {
  .inst {
    grid-template-columns: 1fr 1fr;
  }
  .models,
  .actions {
    grid-column: 1/-1;
  }
  .headline {
    grid-template-columns: 36px minmax(0, 1fr);
  }
  .headline .action {
    grid-column: 2;
  }
  .inst .actions {
    justify-content: flex-start;
  }
}
</style>
