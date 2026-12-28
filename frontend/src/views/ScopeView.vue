<script setup lang="ts">
import { ref, computed, onBeforeUnmount } from "vue";
import { z } from "zod";
import { callerHeaders } from "@/task-caller";
import { activeSupplier, offerCapacity } from "@/demo-directory";
import { consoleIdentity } from "@/console-identity";
import { canUseConsole, projectEntrypoints } from "@/access-policy";

defineProps<{ supply: boolean }>();
const me = computed(() => consoleIdentity.requireCurrent());
const demo = __LLM_DEMO__;
const online = ref(demo && activeSupplier() === me.value.userId);
const loading = ref("");
const samples = ref<Record<string, Record<string, string>>>({});
const error = ref("");
const page = new AbortController();
onBeforeUnmount(() => page.abort());
const states: Record<string, string> = {
  HOT_SCORE_OVERDUE: "已到调度时间",
  HELD_HOT: "调度中",
  PAUSED: "已暂停",
  RECOVERY: "恢复中",
  COLD: "冷却中",
  MISSING: "未观察到"
};
async function inspect(group: string) {
  const caller = consoleIdentity.requireCaller();
  const epoch = consoleIdentity.generation.value;
  loading.value = group;
  error.value = "";
  try {
    let rows: Record<string, string> = {};
    if (demo) {
      if (online.value && group === "chat-workers")
        rows = {
          "模拟 Worker 1": "HOT_SCORE_OVERDUE",
          "模拟 Worker 2": "HOT_SCORE_OVERDUE"
        };
    } else {
      const res = await fetch("/api/v1/me/worker-groups/" + encodeURIComponent(group), {
        headers: callerHeaders(caller),
        cache: "no-store",
        redirect: "error",
        signal: AbortSignal.any([page.signal, AbortSignal.timeout(10000)])
      });
      if (res.status === 401 || res.status === 403) await consoleIdentity.load(true);
      if (!res.ok) throw new Error();
      rows = z.record(z.string(), z.string()).parse(await res.json());
    }
    if (!page.signal.aborted && epoch === consoleIdentity.generation.value)
      samples.value[group] = rows;
  } catch {
    if (!page.signal.aborted && epoch === consoleIdentity.generation.value) {
      delete samples.value[group];
      error.value = "无法读取供给状态，请刷新授权后重试。";
    }
  } finally {
    loading.value = "";
  }
}
function toggle() {
  offerCapacity(me.value.userId, !online.value);
  online.value = !online.value;
  samples.value = {};
}
const entries = computed(() =>
  projectEntrypoints.filter((item) => canUseConsole(me.value, item.permission))
);
</script>
<template>
  <section class="my-scope">
    <small>{{ me.displayName }} · {{ me.userId }}</small>
    <h1>{{ supply ? "我的供给" : "我的项目" }}</h1>
    <template v-if="supply">
      <p>在执行主机上使用本账号的登录 Key 注册 Worker。上游 Key 仅保存在主机上。</p>
      <p v-if="!me.workerGroupIds?.length">尚未分配 WorkerGroup，请联系平台管理员。</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <section v-for="id in me.workerGroupIds" :key="id">
        <article>
          <strong>{{ id }}</strong>
          <button
            type="button"
            class="el-button"
            :disabled="!!loading"
            @click="inspect(id)"
          >
            {{ loading === id ? "正在查询…" : "查看我的 Worker" }}
          </button>
        </article>
        <template v-if="samples[id]">
          <p v-if="!Object.keys(samples[id]).length">本次未观察到本账号的 Worker。</p>
          <article v-for="(state, worker) in samples[id]" :key="worker">
            <code>{{ worker }}</code
            ><span>{{ states[state] ?? state }}</span>
          </article>
        </template>
      </section>
      <button
        v-if="demo && me.workerGroupIds?.includes('chat-workers')"
        class="el-button"
        @click="toggle"
      >
        {{ online ? "停止模拟供给" : "接入模拟推理资源" }}
      </button>
      <p v-if="online" role="status">
        已接入模拟 Host · 2 份 DeepSeek 并发。请管理员在模型服务中核对。
      </p>
      <p>
        每次从组内最多抽取 100 个
        Worker，仅显示属于本账号的调度状态。抽样可能遗漏资源，无法据此判断是否在线或已核准渠道。
      </p>
    </template>
    <template v-else>
      <p>仅显示本账号获准管理的项目。付费模型需单独获得使用授权。</p>
      <p v-if="!me.projectIds.length">尚未分配 Project</p>
      <article v-for="project in me.projectIds" :key="project">
        <strong>{{ project }}</strong>
        <a v-if="project === 'chat' && canUseConsole(me, 'chat.use')" href="/llm/"
          >进入 XA LLM</a
        >
        <router-link
          v-else-if="entries.some((e) => e.projectId === project)"
          :to="entries.find((e) => e.projectId === project)!.path"
          >打开项目</router-link
        >
        <span v-else>已授权</span>
      </article>
    </template>
  </section>
</template>
<style scoped>
.my-scope {
  max-width: 880px;
  margin: clamp(16px, 5vw, 72px) auto;
  padding: 24px;
}
.my-scope article {
  display: flex;
  justify-content: space-between;
  gap: 20px;
  padding: 18px 0;
  border-top: 1px solid var(--el-border-color);
  overflow-wrap: anywhere;
}
.my-scope span,
.my-scope small,
.my-scope p {
  color: var(--el-text-color-regular);
  line-height: 1.8;
}
.my-scope a {
  color: var(--el-color-primary);
}
</style>
