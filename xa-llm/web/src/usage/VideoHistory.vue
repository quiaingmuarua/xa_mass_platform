<script setup lang="ts">
import { inject, computed, onBeforeUnmount, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { z } from "zod";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { ElDialog } from "element-plus";
import { billing, statuses, video } from "../shared/video";
import { consumptionGroupsKey } from "../shared/context";
import { useJourney } from "../shared/journey";
import CopyValue from "../shared/CopyValue.vue";
import { usageSelection } from "./selection";

const groups = inject(consumptionGroupsKey, false);
const journey = useJourney();
const props = defineProps<{
  base: string;
  keys: readonly { keyId: string; name: string }[];
  models: string[];
  admin: boolean;
  personal: boolean;
}>();
const explanations: Record<string, string> = {
  video_submission_unknown: "上游受理结果待核对，请保留任务 ID，避免重复提交。",
  video_content_rejected: "上游未通过内容检查。",
  video_parameter_rejected: "上游未接受生成参数。",
  video_generation_failed: "上游生成失败。",
  video_lookup_missing: "暂时未找到上游任务，保留最后确认状态。",
  video_lookup_unavailable: "原账号查询连续失败，保留最后确认状态。",
  video_rate_limited: "上游请求过于频繁。",
  video_model_unavailable: "上游账号未开通该型号，或型号已下线。请联系管理员核对。",
  video_supply_forbidden: "上游账号没有生成权限，请联系管理员核对。",
  video_supply_auth: "上游账号认证失败，请联系管理员。",
  video_supply_balance: "上游账号额度不足，请联系管理员。",
  video_upstream_rejected: "上游未接受创建请求。",
  video_not_dispatched: "未能交付至供给账号。"
};
const page = z.strictObject({
  total: z.number().int().nonnegative(),
  items: z.array(video),
  canWaive: z.boolean()
});
type Video = z.infer<typeof video>;
const issues: Record<string, string> = {
  submission_unknown: "提交结果未知，请勿重新生成",
  missing_usage: "最终计量缺失或与原报价不符",
  lookup_missing: "无法确认原上游任务",
  lookup_unavailable: "原账号暂时无法核实执行结果"
};
const inspected = ref<Video>(),
  acting = ref(false),
  detailError = ref(""),
  reason = ref("");
let detail: AbortController | undefined;
let waiver: { id: string; requestId: string; reason: string } | undefined;
function close() {
  detail?.abort();
  inspected.value = undefined;
  acting.value = false;
  detailError.value = "";
  reason.value = "";
  waiver = undefined;
}
async function inspect(row: Video | string, action: "" | "recheck" | "waive" = "") {
  if (acting.value) return;
  if (!action) {
    close();
    if (typeof row !== "string") inspected.value = row;
  }
  const id = typeof row === "string" ? row : row.id;
  if (action === "waive") {
    if (
      typeof row === "string" ||
      !reason.value.trim() ||
      !result.value?.canWaive ||
      !row.checkedAt
    )
      return;
    if (!window.confirm("确认免收本任务并释放预留？后续收到用量也不会自动扣款。"))
      return;
    if (waiver?.id !== id || waiver.reason !== reason.value.trim())
      waiver = { id, requestId: crypto.randomUUID(), reason: reason.value.trim() };
  }
  const request = (detail = new AbortController());
  acting.value = true;
  detailError.value = "";
  try {
    const response = video.parse(
      await api.request(
        props.base,
        request.signal,
        "/usage/videos/" +
          id +
          (action ? "/" + action : "?scope=" + (global.value ? "global" : "me")),
        !action
          ? undefined
          : action === "waive"
            ? { requestId: waiver!.requestId, reason: waiver!.reason }
            : {}
      )
    );
    if (request.signal.aborted) return;
    if (
      response.id !== id ||
      (selected.value.key && response.keyId !== selected.value.key)
    )
      throw new Error();
    inspected.value = response;
    if (action) await load(true);
  } catch (e) {
    if (!request.signal.aborted)
      detailError.value =
        e instanceof WorkspaceApiError ? e.message : "结果未确认，请刷新任务后核对。";
  } finally {
    if (!request.signal.aborted) acting.value = false;
  }
}
function timestamp(ms: number) {
  return new Date(ms).toLocaleString();
}
const url = z
  .string()
  .url()
  .refine((v) => {
    const uri = new URL(v);
    return uri.protocol === "https:" && !uri.username && !uri.password;
  });
const links = z.strictObject({
  video_url: url.optional(),
  last_frame_url: url.optional(),
  file_url: url.optional()
});
const route = useRoute(),
  router = useRouter(),
  api = useWorkspaceApi();
const target = ref(journey?.takeVideo?.());
const global = ref(props.admin && (!!target.value || !props.personal));
const selected = computed(() => usageSelection(route.query));
const index = ref(1);
const result = ref<z.infer<typeof page>>(),
  error = ref(""),
  pending = ref(false);
const opened = ref(""),
  media = ref<z.infer<typeof links>>(),
  mediaError = ref("");
const state = computed(() =>
  typeof route.query.status === "string" ? route.query.status : ""
);
let active: AbortController | undefined;
let download: AbortController | undefined;
function clearLinks() {
  download?.abort();
  opened.value = "";
  media.value = undefined;
  mediaError.value = "";
}
function resetScope() {
  target.value = undefined;
  global.value = !global.value;
}
const bill = computed(() =>
  typeof route.query.billing === "string" ? route.query.billing : ""
);
async function load(retainDetail = false) {
  if (!retainDetail) close();
  active?.abort();
  clearLinks();
  const session = (active = new AbortController());
  result.value = undefined;
  error.value = "";
  pending.value = false;
  if (
    (route.query.key !== undefined && !selected.value.key) ||
    (route.query.model !== undefined && !selected.value.model) ||
    (route.query.billing !== undefined && !Object.hasOwn(billing, bill.value)) ||
    (route.query.status !== undefined && !Object.hasOwn(statuses, state.value))
  ) {
    error.value = "视频筛选条件无效，请清除后重新查询。";
    return;
  }
  if (!retainDetail && !global.value && route.query.videoTask !== undefined) {
    const task = video.shape.id.safeParse(route.query.videoTask);
    if (!task.success) {
      error.value = "视频任务 ID 无效。";
      return;
    }
    void inspect(task.data);
  }
  const params = new URLSearchParams({
    scope: global.value ? "global" : "me",
    page: String(index.value)
  });
  if (selected.value.key) params.set("key", selected.value.key);
  if (selected.value.model) params.set("model", selected.value.model);
  if (bill.value) params.set("billing", bill.value);
  if (state.value) params.set("status", state.value);
  if (global.value && target.value) {
    params.set("host", target.value.host);
    params.set("instance", target.value.instance);
  }
  pending.value = true;
  try {
    const data = page.parse(
      await api.request(
        props.base,
        session.signal,
        "/usage/videos?" + params.toString()
      )
    );
    if (!session.signal.aborted) result.value = data;
  } catch {
    if (!session.signal.aborted)
      error.value = "暂时无法读取视频任务，请核对访问权限或稍后刷新。";
  } finally {
    if (!session.signal.aborted) pending.value = false;
  }
}
function change(name: string, event: Event) {
  const value = (event.target as HTMLSelectElement).value;
  void router.push({
    query: { ...route.query, videoTask: undefined, [name]: value || undefined }
  });
}
async function downloadLinks(id: string) {
  clearLinks();
  const session = (download = new AbortController());
  opened.value = id;
  try {
    const data = links.parse(
      await api.request(props.base, session.signal, "/usage/videos/" + id + "/media")
    );
    if (!session.signal.aborted) {
      media.value = data;
      if (!data.video_url && !data.file_url)
        mediaError.value = "暂无有效下载地址，请稍后核对上游有效期。";
    }
  } catch {
    if (!session.signal.aborted)
      mediaError.value =
        "视频已完成，下载链接暂不可用。请稍后用原任务 ID 查询，避免重复生成。";
  }
}
watch(
  [() => route.fullPath, global],
  () => {
    index.value = 1;
    void load();
  },
  { immediate: true }
);
function turn(next: number) {
  index.value = next;
  void load();
}
onBeforeUnmount(() => {
  close();
  active?.abort();
  clearLinks();
});
function label(id: string) {
  return props.keys.find((k) => k.keyId === id)?.name ?? id;
}
function date(seconds: number) {
  return new Date(seconds * 1000).toLocaleString();
}
</script>
<template>
  <section class="video-history">
    <header>
      <div>
        <h2>{{ global ? "应用视频任务" : "我的视频任务" }}</h2>
        <p>按任务查看实际用量和积分。预留仅占用可用余额，最终结算后计入消费。</p>
      </div>
      <div class="llm-inline">
        <button
          v-if="admin && personal"
          type="button"
          class="llm-text"
          @click="resetScope"
        >
          {{ global ? "返回本人" : "查看全部" }}
        </button>
        <button type="button" :disabled="pending" class="llm-button" @click="load()">
          刷新任务
        </button>
      </div>
    </header>
    <div v-if="target" class="llm-inline">
      {{ target.host }} / {{ target.instance }}
      <button
        class="llm-text"
        @click="
          target = undefined;
          turn(1);
        "
      >
        全部账号
      </button>
    </div>
    <div class="llm-tools filters">
      <label v-if="!global || selected.key"
        >个人 Key
        <select :value="selected.key || ''" @change="change('key', $event)">
          <option value="">全部 Key</option>
          <option
            v-if="selected.key && !keys.some((k) => k.keyId === selected.key)"
            :value="selected.key"
          >
            {{ selected.key }}
          </option>
          <option v-for="key in keys" :key="key.keyId" :value="key.keyId">
            {{ key.name }}
          </option>
        </select></label
      >
      <label
        >视频模型<select
          :value="selected.model || ''"
          @change="change('model', $event)"
        >
          <option value="">全部模型</option>
          <option
            v-if="selected.model && !models.includes(selected.model)"
            :value="selected.model"
          >
            {{ selected.model }}
          </option>
          <option v-for="model in models" :key="model" :value="model">
            {{ model }}
          </option>
        </select></label
      >
      <label
        >任务状态<select :value="state" @change="change('status', $event)">
          <option value="">全部状态</option>
          <option v-for="(text, value) in statuses" :key="value" :value="value">
            {{ text }}
          </option>
        </select></label
      >
      <label
        >结算状态<select :value="bill" @change="change('billing', $event)">
          <option value="">全部结算状态</option>
          <option v-for="(caption, key) in billing" :key="key" :value="key">
            {{ caption }}
          </option>
        </select></label
      >
      <router-link :to="{ path: '/llm/usage', query: { kind: 'video' } }"
        >清除筛选</router-link
      >
    </div>
    <p v-if="!inspected && detailError" role="alert">{{ detailError }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="pending">正在核对任务…</p>
    <p v-else-if="!result?.items.length" class="llm-empty">当前范围没有视频任务。</p>
    <template v-else>
      <div class="table">
        <table>
          <thead>
            <tr>
              <th>视频模型与时间</th>
              <th>{{ global ? "用户与供给账号" : "个人 Key 与渠道" }}</th>
              <th>状态</th>
              <th>规格</th>
              <th>生成 Token</th>
              <th>积分与凭证</th>
              <th>结果</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in result.items" :key="row.id">
              <td>
                <strong>{{ row.model }}</strong
                ><small>创建 {{ date(row.createdAt) }}</small
                ><small>更新 {{ date(row.updatedAt) }}</small>
                <small
                  >{{ row.id }} <CopyValue :value="row.id" label="视频任务 ID"
                /></small>
              </td>
              <td>
                <template v-if="global"
                  >{{ row.userId
                  }}<small
                    >{{ row.host || "—" }} / {{ row.instance || "—" }}</small
                  ></template
                ><template v-else
                  >{{ label(row.keyId) }}<small>{{ row.channel }}</small></template
                >
              </td>
              <td>
                <span
                  class="llm-badge"
                  :class="{ primary: row.status === 'succeeded' }"
                  >{{ statuses[row.status] }}</span
                >
                <small v-if="row.error">{{
                  explanations[row.error] || "请联系管理员核对。"
                }}</small>
              </td>
              <td>
                <strong v-if="row.details.draft === true">样片 · </strong>
                {{ row.details.resolution || "—" }} · {{ row.details.ratio || "—"
                }}<small
                  >{{ row.details.duration ? row.details.duration + " 秒" : "—"
                  }}<template v-if="typeof row.details.generate_audio === 'boolean'">
                    ·
                    {{ row.details.generate_audio ? "开启声音" : "关闭声音" }}</template
                  ></small
                >
              </td>
              <td>
                {{ row.completionTokens?.toLocaleString() ?? "—"
                }}<small v-if="row.totalTokens != null"
                  >总计 {{ row.totalTokens.toLocaleString() }}</small
                >
              </td>
              <td>
                <button type="button" class="llm-text" @click="inspect(row)">
                  {{ billing[row.billing] }}
                </button>
                <small v-if="row.receipt"
                  >实扣 {{ row.receipt.debitedPoints }} 积分</small
                >
                <small v-else-if="row.quote?.mode === 'paid'"
                  >预留 {{ row.quote.reservedPoints }} 积分</small
                >
                <small v-if="row.lateEvidence" class="llm-warning"
                  >回执有变化，请核对</small
                >
              </td>
              <td>
                <span v-if="row.deleted">已删除 · 保留凭证</span>
                <button
                  v-else-if="!global && groups && groups.video"
                  type="button"
                  class="llm-text"
                  @click="
                    journey.play({
                      video: true,
                      videoTask: row.id,
                      model: row.model,
                      keyId: row.keyId
                    })
                  "
                >
                  在 Playground 查看
                </button>
                <template v-else-if="!global && row.status === 'succeeded'">
                  <button type="button" class="llm-text" @click="downloadLinks(row.id)">
                    获取下载链接
                  </button>
                  <template v-if="opened === row.id"
                    ><small v-if="mediaError" role="alert">{{ mediaError }}</small>
                    <a
                      v-else-if="media?.video_url || media?.file_url"
                      :href="media.video_url || media.file_url"
                      target="_blank"
                      rel="noreferrer"
                      >下载视频 ↗</a
                    >
                    <a
                      v-if="media?.last_frame_url"
                      :href="media.last_frame_url"
                      target="_blank"
                      rel="noreferrer"
                      >下载尾帧 ↗</a
                    ></template
                  > </template
                ><span v-else>—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <footer>
        共 {{ result.total }} 条 · 第 {{ index }} 页
        <button class="llm-text" :disabled="index <= 1" @click="turn(index - 1)">
          上一页
        </button>
        <button
          class="llm-text"
          :disabled="index * 25 >= result.total"
          @click="turn(index + 1)"
        >
          下一页
        </button>
      </footer>
    </template>
    <ElDialog
      v-if="inspected"
      :model-value="true"
      width="min(580px,95vw)"
      title="视频任务凭证"
      @close="
        close();
        if (route.query.videoTask)
          router.replace({ query: { ...route.query, videoTask: undefined } });
      "
    >
      <div class="receipt">
        <strong
          >{{ inspected.model }} · {{ statuses[inspected.status] }} ·
          {{ billing[inspected.billing] }}</strong
        >
        <small
          >{{ inspected.id }} · 提交于 {{ timestamp(inspected.submittedAt) }}</small
        >
        <p v-if="inspected.quote?.mode === 'paid' && !inspected.receipt">
          当前预留 {{ inspected.quote.reservedPoints }} 积分 · 已等待约
          {{ Math.max(0, Math.floor((Date.now() - inspected.submittedAt) / 60000)) }}
          分钟
        </p>
        <p v-if="inspected.finishedAt">
          任务完成于 {{ timestamp(inspected.finishedAt) }}
        </p>
        <template v-if="inspected.quote">
          <p>
            {{ inspected.quote.groupName }} · {{ inspected.channel }} ·
            {{
              inspected.quote.mode === "paid"
                ? "钱包扣款"
                : inspected.quote.mode === "free"
                  ? "免费"
                  : "仅统计"
            }}
            · 倍率 {{ inspected.quote.multiplier }}
          </p>
          <p>
            {{ inspected.quote.draft ? "样片" : "视频" }} ·
            {{ inspected.quote.resolution }} · {{ inspected.quote.ratio }} ·
            {{
              inspected.quote.automaticDuration
                ? "智能时长"
                : inspected.quote.outputSecondsLimit
                  ? inspected.quote.outputSecondsLimit + " 秒"
                  : "时长未核实"
            }}
            {{ inspected.quote.videoInput ? " · 含参考视频" : "" }}
          </p>
          <p>
            {{ inspected.quote.version }} ·
            {{ inspected.quote.upstreamModel ?? inspected.model }} ·
            {{
              inspected.quote.unitPricePoints == null
                ? "缺少标准价"
                : inspected.quote.unitPricePoints + " 积分 / 百万 Token"
            }}
          </p>
          <p v-if="inspected.quote.inputSecondsLimit">
            参考视频预估按合计 {{ inspected.quote.inputSecondsLimit }} 秒上限
          </p>
          <p>
            预估 {{ inspected.quote.estimatedTokens?.toLocaleString() ?? "未知" }} Token
            · 创建时预留 {{ inspected.quote.reservedPoints }} 积分
          </p>
        </template>
        <p v-else>内测任务仅保留历史用量，不补扣。</p>
        <p>
          实际生成 {{ inspected.completionTokens?.toLocaleString() ?? "未确认" }} Token
        </p>
        <template v-if="inspected.receipt">
          <p>
            标准价值 {{ inspected.receipt.valuePoints ?? "—" }} · 消费计价
            {{ inspected.receipt.consumptionPoints ?? "—" }}
          </p>
          <strong>钱包实扣 {{ inspected.receipt.debitedPoints }} 积分</strong>
          <p>
            结算处理 {{ timestamp(inspected.receipt.recordedAt) }}
            <template v-if="inspected.receipt.postingDay">
              · 记账日 {{ inspected.receipt.postingDay }}</template
            >
          </p>
          <p v-if="inspected.receipt.actor">
            免收操作人 {{ inspected.receipt.actor }} · {{ inspected.receipt.reason }}
          </p>
        </template>
        <p v-if="inspected.review && !inspected.receipt" class="llm-warning">
          {{ issues[inspected.review] ?? "等待原账号核实"
          }}<template v-if="inspected.checkedAt">
            · 上次复查 {{ timestamp(inspected.checkedAt) }}，仍缺可靠回执</template
          >
        </p>
        <p v-if="inspected.lateEvidence" role="alert">
          后续回执与已确认结果有差异，原结算保持不变。
        </p>
        <template
          v-if="
            global &&
            (inspected.billing === 'review' ||
              (inspected.billing === 'waived' && inspected.status !== 'uncertain'))
          "
        >
          <small v-if="inspected.review === 'submission_unknown'"
            >未取得上游任务号，无法自动匹配。请核对原账号的提交记录，避免重复生成。</small
          >
          <button
            type="button"
            class="llm-text"
            :disabled="acting"
            @click="inspect(inspected, 'recheck')"
          >
            {{
              inspected.review === "submission_unknown"
                ? "核对提交凭证"
                : "用原账号复查"
            }}
          </button>
          <template
            v-if="
              result?.canWaive && inspected.billing === 'review' && inspected.checkedAt
            "
          >
            <label
              >免收原因<input v-model="reason" maxlength="256" :disabled="acting"
            /></label>
            <button
              type="button"
              class="llm-button"
              :disabled="acting || !reason.trim()"
              @click="inspect(inspected, 'waive')"
            >
              免收并释放预留
            </button>
          </template>
        </template>
        <p v-if="detailError" role="alert">{{ detailError }}</p>
      </div>
    </ElDialog>
  </section>
</template>
<style scoped>
.receipt {
  display: grid;
  gap: 12px;
  overflow-wrap: anywhere;
}
.receipt p {
  margin: 0;
}
.receipt small {
  max-width: none;
}
.receipt input {
  margin-left: 8px;
  width: min(320px, 75%);
}
.receipt button {
  justify-self: start;
}

header,
footer,
.filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
header {
  justify-content: space-between;
}
h2 {
  font-size: 20px;
  margin: 0;
}
p,
small {
  color: var(--rv-text-secondary);
}
.filters {
  padding: 12px 0 20px;
}
select {
  margin-left: 6px;
  padding: 7px 10px;
  border: 1px solid var(--rv-border);
  border-radius: 7px;
  color: inherit;
  background: var(--rv-surface);
  max-width: min(60vw, 260px);
}
.table {
  overflow-x: auto;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 12px;
}
table {
  border-collapse: collapse;
  width: 100%;
  text-align: left;
  font-size: 13px;
  line-height: 1.6;
}
th,
td {
  padding: 12px 14px;
  border-bottom: 1px solid var(--rv-border);
}
th {
  background: var(--rv-bg);
  font-weight: 500;
  white-space: nowrap;
}
td {
  min-width: 100px;
}
small,
td a {
  display: block;
  overflow-wrap: anywhere;
  max-width: 300px;
}
footer {
  justify-content: flex-end;
  padding: 12px;
}
</style>
