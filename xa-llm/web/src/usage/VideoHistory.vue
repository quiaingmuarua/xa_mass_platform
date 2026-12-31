<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { z } from "zod";
import { useWorkspaceApi } from "../shared/api";
import { useJourney } from "../shared/journey";
import CopyValue from "../shared/CopyValue.vue";
import { usageSelection } from "./selection";

const props = defineProps<{
  base: string;
  keys: readonly { keyId: string; name: string }[];
  models: string[];
  admin: boolean;
  personal: boolean;
}>();
const statuses = {
  submitting: "提交中",
  uncertain: "待核对",
  rejected: "已拒绝",
  queued: "排队中",
  running: "生成中",
  succeeded: "已完成",
  expired: "已过期",
  failed: "失败",
  cancelled: "已取消"
};
const explanations: Record<string, string> = {
  video_submission_unknown: "上游受理结果待核对，请保留任务 ID，避免重复提交。",
  video_content_rejected: "上游未通过内容检查。",
  video_parameter_rejected: "上游未接受生成参数。",
  video_generation_failed: "上游生成失败。",
  video_lookup_missing: "暂时未找到上游任务，保留最后确认状态。",
  video_rate_limited: "上游请求过于频繁。",
  video_model_unavailable: "上游账号未开通该型号，或型号已下线。请联系管理员核对。",
  video_supply_forbidden: "上游账号没有生成权限，请联系管理员核对。",
  video_supply_auth: "上游账号认证失败，请联系管理员。",
  video_supply_balance: "上游账号额度不足，请联系管理员。",
  video_upstream_rejected: "上游未接受创建请求。",
  video_not_dispatched: "未能交付至供给账号。"
};
const count = z.number().int().nonnegative();
const video = z.strictObject({
  id: z.string().regex(/^cgt-[a-f0-9]{32}$/),
  keyId: z.string().uuid(),
  model: z.string(),
  channel: z.string(),
  status: z.enum(Object.keys(statuses) as (keyof typeof statuses)[]),
  createdAt: count,
  updatedAt: count,
  details: z.record(z.string(), z.union([z.string(), z.boolean(), z.number()])),
  completionTokens: count.nullish(),
  totalTokens: count.nullish(),
  error: z.string().nullish(),
  userId: z.string().nullish(),
  host: z.string().nullish(),
  instance: z.string().nullish()
});
const page = z.strictObject({ total: count, items: z.array(video) });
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
const target = ref(useJourney()?.takeVideo?.());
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
async function load() {
  active?.abort();
  clearLinks();
  const session = (active = new AbortController());
  result.value = undefined;
  error.value = "";
  pending.value = false;
  if (
    (route.query.key !== undefined && !selected.value.key) ||
    (route.query.model !== undefined && !selected.value.model) ||
    (route.query.status !== undefined && !Object.hasOwn(statuses, state.value))
  ) {
    error.value = "视频筛选条件无效，请清除后重新查询。";
    return;
  }
  const params = new URLSearchParams({
    scope: global.value ? "global" : "me",
    page: String(index.value)
  });
  if (selected.value.key) params.set("key", selected.value.key);
  if (selected.value.model) params.set("model", selected.value.model);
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
      error.value = "暂时无法读取视频任务，请核对内测资格或稍后刷新。";
  } finally {
    if (!session.signal.aborted) pending.value = false;
  }
}
function change(name: string, event: Event) {
  const value = (event.target as HTMLSelectElement).value;
  void router.push({ query: { ...route.query, [name]: value || undefined } });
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
        <p>
          内测仅记录生成 Token · XA Mass 钱包扣款 0 积分 · 任务进度约每 10 秒核对一次
        </p>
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
        <button type="button" :disabled="pending" class="llm-button" @click="load">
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
      <router-link :to="{ path: '/llm/usage', query: { kind: 'video' } }"
        >清除筛选</router-link
      >
    </div>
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
                <template v-if="!global && row.status === 'succeeded'">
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
  </section>
</template>
<style scoped>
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
