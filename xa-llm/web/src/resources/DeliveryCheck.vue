<script setup lang="ts">
import { consumptionGroupsKey } from "../shared/context";
import { inject, onBeforeUnmount, ref } from "vue";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import {
  consumptionLabels,
  debitLabels,
  historySchema,
  points,
  type Line
} from "../usage/history";
import { results, entryNames } from "../usage/usage";
const fixed = inject(consumptionGroupsKey, false);
const props = defineProps<{
  base: string;
  keyId: string;
  groupIdentity?: string;
  model: string;
  entry: "responses" | "native" | "desktop";
  channel: string;
}>();
const emit = defineEmits<{ recorded: [] }>();
const outcome = ref("complete");
const { request } = useWorkspaceApi();
const query = {
  key: props.keyId,
  model: props.model,
  requestedChannel: props.channel,
  entrypoint: props.entry,
  period: "15m"
};
const rows = ref<Line[]>([]);
const notice = ref("");
const busy = ref(false);
const reader = new AbortController();
onBeforeUnmount(() => reader.abort());
function status({ call }: Line) {
  if (call.outcome !== "completed")
    return results[call.outcome] + (call.reason ? " · " + call.reason : "");
  if (call.actualApiProvider !== props.channel) return "实际渠道未核对";
  return call.receiptVerified &&
    call.terminalWritten &&
    !call.writeFailed &&
    call.nativeStop
    ? "已确认平台交付"
    : "未完整交付";
}
async function check(simulate = false) {
  if (busy.value) return;
  busy.value = true;
  rows.value = [];
  notice.value = "";
  try {
    if (simulate && fixed && props.groupIdentity) {
      await request(props.base, reader.signal, fixed.simulate, {
        requestId: crypto.randomUUID(),
        outcome: outcome.value,
        entry: props.entry,
        keyId: props.keyId,
        groupIdentity: props.groupIdentity,
        channel: props.channel,
        model: props.model
      });
      if (reader.signal.aborted) return;
      emit("recorded");
    }
    const params = new URLSearchParams({ ...query, scope: "me", limit: "5" });
    const page = historySchema.parse(
      await request(props.base, reader.signal, "/usage/history?" + params)
    );
    if (reader.signal.aborted) return;
    rows.value = page.rows
      .filter(
        ({ call: c, groupIdentity }) =>
          (!props.groupIdentity || groupIdentity === props.groupIdentity) &&
          c.model === props.model &&
          c.consumptionKeyId === props.keyId &&
          c.entrypoint === props.entry &&
          c.requestedApiProvider === props.channel
      )
      .slice(0, 5);
    if (page.gap || page.scanLimited)
      notice.value = "记录可能不完整，请在使用情况中核对。";
    else if (!rows.value.length)
      notice.value =
        "近 15 分钟暂未观察到匹配请求。记录可能稍后写入，请核对配置后再查。";
  } catch (e) {
    if (!reader.signal.aborted)
      notice.value =
        e instanceof WorkspaceApiError
          ? e.message
          : "暂时无法核实，请检查用量存储和权限后重试。";
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="recent" aria-label="核对平台交付">
    <div v-if="groupIdentity" class="actions">
      <select v-model="outcome" aria-label="模拟调用结果" :disabled="busy">
        <option value="complete">成功交付</option>
        <option value="rejected">请求拒绝</option>
        <option value="timeout">等待超时</option>
        <option value="disconnect">中途断流</option>
        <option value="unmetered">计量不完整</option>
      </select>
      <button class="solid-action" :disabled="busy" @click="check(true)">
        模拟调用
      </button>
      <small>仅更新本页模拟账单，不连接上游或运行本机命令。</small>
    </div>
    <div class="actions">
      <button class="llm-button" :disabled="busy" @click="check()">
        {{ busy ? "读取中…" : "核对最近调用" }}
      </button>
      <router-link :to="{ path: '/llm/usage', query }">查看完整使用情况 →</router-link>
    </div>
    <small
      >近 15 分钟 · {{ entryNames[entry] }} · 仅核对该 Key、{{
        groupIdentity ? "消费组、" : ""
      }}模型和渠道。共用 Key 时，客户端任务结果请在终端确认。</small
    >
    <div role="status" aria-live="polite">
      <p v-if="notice">{{ notice }}</p>
      <article v-for="line in rows" :key="line.callId">
        <b>{{ status(line) }}</b
        ><small v-if="groupIdentity"
          >{{ line.groupName }} · {{ line.call.consumptionKeyName }} ·
          {{ line.call.actualApiProvider || "未执行" }}</small
        >
        <router-link :to="{ path: '/llm/usage', query: { callId: line.callId } }"
          >{{ new Date(line.call.finishedAt).toLocaleString() }} ↗</router-link
        >
        <small
          >输入 {{ line.call.tokens.input ?? "—" }} · 输出
          {{ line.call.tokens.output ?? "—" }} Token
          <template v-if="line.call.tokens.cacheRead">
            · 缓存读取 {{ line.call.tokens.cacheRead }}</template
          >
          · {{ consumptionLabels[line.consumptionPricing] }}
          {{ points(line.consumptionPoints, true) }}
        </small>
        <small v-if="line.debitStatus && line.debitStatus !== 'free'">
          {{ debitLabels[line.debitStatus] }}
          {{
            line.debitedPoints != null ? points(line.debitedPoints, true) : ""
          }}</small
        >
      </article>
    </div>
  </section>
</template>
<style scoped>
select {
  color: var(--rv-text);
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  border-radius: 8px;
  padding: 8px 10px;
}
.recent {
  display: grid;
  gap: 8px;
  border-top: 1px solid var(--rv-border);
  padding-top: 14px;
  overflow-wrap: anywhere;
}
.actions,
article {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 14px;
}
article {
  padding: 10px 0;
  font-size: 13px;
}
small {
  flex-basis: 100%;
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
a {
  color: var(--rv-primary);
  text-decoration: none;
}
</style>
