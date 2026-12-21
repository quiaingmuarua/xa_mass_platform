<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref } from "vue";
import { z } from "zod";
import { demoKey } from "../preview/key";
import { supplyRequest, SupplyFailure } from "../supply/managed";

const props = defineProps<{
  base: string;
  host: string;
  id: string;
  builtIn: boolean;
  manager: boolean;
}>();
const demo = inject(demoKey, null);
const signal = new AbortController();
const identity = { hostKey: props.host, providerId: props.id, builtIn: props.builtIn };
const count = z.number().int().nonnegative();
const viewSchema = z.object({
  matched: count,
  cooling: count,
  earliest: count.nullish(),
  latest: count.nullish(),
  observedAt: count,
  complete: z.boolean(),
  selection: z.string()
});
const receipt = z.object({
  matched: count,
  applied: count,
  unchanged: count,
  failed: count,
  unconfirmed: count,
  complete: z.boolean()
});
const view = ref<z.infer<typeof viewSchema>>();
const mode = ref<"set" | "clear">();
const hours = ref(5);
const custom = ref("");
const pending = ref(false);
const notice = ref("");
const error = ref("");
const stamp = (ms: number) => new Date(ms).toLocaleString();
const deadline = computed(() =>
  hours.value ? now.value + hours.value * 3600000 : Date.parse(custom.value)
);
const now = ref(Date.now());
const description = computed(() => {
  const v = view.value;
  if (!v) return "";
  if (!v.complete) return "副本信息不完整，暂时无法操作";
  if (!v.matched) return "暂无可确认的在线副本";
  if (!v.cooling || !v.latest) return "未设置有效冷却";
  if (v.latest <= now.value) return "截止时间已过，请刷新确认";
  return v.earliest === v.latest
    ? "至 " +
        stamp(v.latest) +
        " · 约 " +
        Math.ceil((v.latest - now.value) / 60000) +
        " 分钟"
    : "各副本截止时间不同，最晚至 " + stamp(v.latest);
});
function simulate(until?: number | null) {
  const row = demo!.data.value.instances.find(
    (p) => p.host === props.host && p.id === props.id
  );
  const n = row && !row.disabled ? row.count : 0;
  if (until !== undefined && row && n) {
    row.cooldownUntil = until ?? undefined;
    return {
      matched: n,
      applied: n,
      unchanged: 0,
      failed: 0,
      unconfirmed: 0,
      complete: true
    };
  }
  const active =
    row?.cooldownUntil && row.cooldownUntil > Date.now() ? row.cooldownUntil : null;
  return {
    matched: n,
    cooling: active ? n : 0,
    earliest: active,
    latest: active,
    observedAt: Date.now(),
    complete: true,
    selection: "demo"
  };
}
async function refresh(keep = false) {
  pending.value = true;
  if (!keep) notice.value = "";
  error.value = "";
  mode.value = undefined;
  try {
    const data = demo
      ? simulate()
      : await supplyRequest(props.base, signal.signal, "/cooldowns/observe", identity);
    view.value = viewSchema.parse(data);
    now.value = view.value.observedAt;
  } catch (e) {
    view.value = undefined;
    error.value =
      e instanceof SupplyFailure && e.code === "cooldown_not_enabled"
        ? "当前部署未启用调度冷却。"
        : "无法确认副本及冷却状态，请刷新。";
  } finally {
    pending.value = false;
  }
}
function open(action: "set" | "clear") {
  now.value = Date.now();
  mode.value = action;
  error.value = notice.value = "";
}
async function save() {
  const v = view.value;
  if (!v?.complete || !v.matched || !mode.value || pending.value || !props.manager)
    return;
  const until = mode.value === "clear" ? null : deadline.value;
  if (until !== null && (!Number.isFinite(until) || until <= Date.now())) {
    error.value = "请选择未来时间。";
    return;
  }
  pending.value = true;
  error.value = "";
  try {
    const data = demo
      ? simulate(until)
      : await supplyRequest(props.base, signal.signal, "/cooldowns", {
          ...identity,
          selection: v.selection,
          cooldownUntil: until
        });
    const result = receipt.parse(data);
    notice.value =
      (result.complete ? "属性已确认" : "部分结果待核对") +
      " · " +
      (result.applied + result.unchanged) +
      "/" +
      result.matched +
      " 份写入已确认" +
      (result.failed ? " · 未确认 " + result.failed : "") +
      (result.unconfirmed ? " · 候选失效待确认 " + result.unconfirmed : "");
    await refresh(true);
  } catch (e) {
    view.value = undefined;
    mode.value = undefined;
    error.value =
      e instanceof SupplyFailure && e.code === "selection_changed"
        ? "副本集合已变化，请刷新后重新确认。"
        : "设置结果未确认，请刷新核对，勿重复提交。";
  } finally {
    pending.value = false;
  }
}
let timer: ReturnType<typeof setInterval>;
onMounted(() => {
  timer = setInterval(() => {
    if (!mode.value) now.value = Date.now();
  }, 30000);
});
onBeforeUnmount(() => {
  signal.abort();
  clearInterval(timer);
});
</script>
<template>
  <section class="cooldown" aria-label="调度冷却">
    <header>
      <h3>调度冷却</h3>
      <button type="button" class="llm-text" :disabled="pending" @click="refresh()">
        {{ view || error ? "刷新冷却" : "查看冷却" }}
      </button>
    </header>
    <p v-if="view" aria-live="polite">
      <strong
        v-if="view.complete && view.matched && (!view.latest || now < view.latest)"
        >{{ view.cooling }} / {{ view.matched }} 个当前副本冷却中</strong
      >
      {{ description }}
    </p>
    <p v-else-if="pending">核对当前副本…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="manager && view?.complete && view.matched">
      <div v-if="!mode" class="actions">
        <button
          class="llm-button"
          type="button"
          :disabled="pending"
          @click="open('set')"
        >
          {{ view.cooling ? "调整冷却" : "临时冷却" }}
        </button>
        <button
          v-if="view.cooling"
          class="llm-text"
          type="button"
          :disabled="pending"
          @click="open('clear')"
        >
          提前解除
        </button>
      </div>
      <form v-else @submit.prevent="save">
        <fieldset v-if="mode === 'set'" :disabled="pending">
          <legend>冷却时长</legend>
          <label v-for="h in [1, 5, 24, 0]" :key="h"
            ><input type="radio" v-model="hours" :value="h" />{{
              h ? h + " 小时" : "自定义"
            }}</label
          >
          <input
            v-if="hours === 0"
            aria-label="冷却至本地时间"
            type="datetime-local"
            v-model="custom"
            required
          />
          <p v-if="Number.isFinite(deadline)">
            冷却至 {{ stamp(deadline) }}（本地时间）
          </p>
        </fieldset>
        <p v-else>解除这批副本的冷却。已暂停的 Worker 和停用的实例保持原状。</p>
        <p>
          仅影响当前核对的 {{ view.matched }} 个副本。Worker
          保持在线，已领取的执行继续。到期后按正常条件重新匹配。
        </p>
        <div class="actions">
          <button
            type="button"
            class="llm-text"
            :disabled="pending"
            @click="mode = undefined"
          >
            取消
          </button>
          <button type="submit" class="solid-action" :disabled="pending">
            {{ pending ? "正在提交…" : mode === "set" ? "确认冷却" : "确认解除" }}
          </button>
        </div>
      </form>
    </template>
  </section>
</template>
<style scoped>
.cooldown {
  border-block: 1px solid var(--el-border-color-lighter);
  padding: 16px 0;
  margin: 16px 0;
  font-size: 14px;
  line-height: 1.65;
}
header,
.actions,
fieldset,
label {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
header {
  justify-content: space-between;
}
h3,
p {
  margin: 0;
}
p {
  margin: 8px 0;
  color: var(--el-text-color-regular);
}
strong {
  margin-right: 8px;
  color: var(--el-text-color-primary);
}
fieldset {
  border: 0;
  padding: 0;
  margin: 0;
}
label {
  gap: 4px;
  cursor: pointer;
}
input[type="datetime-local"] {
  max-width: 100%;
  padding: 6px;
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  background: var(--el-bg-color);
  color: inherit;
}
[role="alert"] {
  color: var(--el-color-danger);
}
legend {
  font-weight: 600;
}
.actions {
  margin-top: 12px;
}
</style>
