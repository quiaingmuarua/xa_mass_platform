<script setup lang="ts">
import { onBeforeUnmount, ref } from "vue";
import { useWorkspaceApi } from "../shared/api";
import {
  consumptionLabels,
  debitLabels,
  historySchema,
  points,
  type Line
} from "../usage/history";
import { results, entryNames } from "../usage/usage";
const props = defineProps<{
  base: string;
  keyId: string;
  model: string;
  entry: "responses" | "native" | "desktop";
  channel: string;
}>();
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
async function check() {
  if (busy.value) return;
  busy.value = true;
  rows.value = [];
  notice.value = "";
  try {
    const params = new URLSearchParams({ ...query, scope: "me", limit: "5" });
    const page = historySchema.parse(
      await request(props.base, reader.signal, "/usage/history?" + params)
    );
    if (reader.signal.aborted) return;
    rows.value = page.rows
      .filter(
        ({ call: c }) =>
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
  } catch {
    if (!reader.signal.aborted)
      notice.value = "暂时无法核实，请检查用量存储和权限后重试。";
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="recent" aria-label="核对平台交付">
    <div class="actions">
      <button class="llm-button" :disabled="busy" @click="check">
        {{ busy ? "读取中…" : "核对最近调用" }}
      </button>
      <router-link :to="{ path: '/llm/usage', query }">查看完整使用情况 →</router-link>
    </div>
    <small
      >近 15 分钟 · {{ entryNames[entry] }} · 仅核对该 Key、模型和渠道。共用 Key
      时，客户端任务结果请在终端确认。</small
    >
    <div role="status" aria-live="polite">
      <p v-if="notice">{{ notice }}</p>
      <article v-for="line in rows" :key="line.callId">
        <b>{{ status(line) }}</b>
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
