<script setup lang="ts">
import { ref, onBeforeUnmount } from "vue";
import { ElDialog } from "element-plus";
import { z } from "zod";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
const props = defineProps<{ base: string }>();
const { request } = useWorkspaceApi();
const schema = z.array(
  z.strictObject({
    id: z.string(),
    name: z.string(),
    models: z.number(),
    revision: z.string()
  })
);
const offers = ref<z.infer<typeof schema>>([]);
const open = ref(false),
  code = ref(""),
  selection = ref(""),
  busy = ref(false),
  done = ref(false),
  error = ref(""),
  uncertain = ref(false);
let life: AbortController | undefined;
onBeforeUnmount(() => life?.abort());
async function begin() {
  life?.abort();
  const { signal } = (life = new AbortController());
  open.value = busy.value = true;
  done.value = uncertain.value = false;
  code.value = selection.value = error.value = "";
  offers.value = [];
  try {
    const result = schema.parse(
      await request(props.base, signal, "/enrollments/offers")
    );
    if (!signal.aborted) offers.value = result;
  } catch {
    if (!signal.aborted) error.value = "读取授权失败，请关闭后重试。";
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
async function submit() {
  const offer = offers.value.find((o) => o.revision === selection.value);
  if (!offer || !life || busy.value || uncertain.value) return;
  const { signal } = life;
  busy.value = true;
  error.value = "";
  try {
    await request(props.base, signal, "/enrollments/confirm", {
      code: code.value,
      offer: offer.id,
      revision: offer.revision
    });
    if (!signal.aborted) done.value = true;
  } catch (e) {
    if (signal.aborted) return;
    uncertain.value = !(e instanceof WorkspaceApiError && e.status && e.status < 500);
    error.value = uncertain.value
      ? "确认结果未知。请先让客户查询申请状态，不要重复提交。"
      : (e as Error).message;
  } finally {
    if (!signal.aborted) busy.value = false;
  }
}
</script>
<template>
  <button class="llm-button primary-action" @click="begin">开通客户</button>
  <ElDialog
    v-model="open"
    title="开通客户"
    width="min(440px,92vw)"
    :close-on-click-modal="false"
    @close="life?.abort()"
  >
    <p v-if="done" role="status">
      已确认。请客户回到申请窗口完成激活，登录 Key 仅由客户本人领取。
    </p>
    <form v-else class="approve" @submit.prevent="submit">
      <p>
        请客户在 XA LLM
        登录页申请开通，将编号发给你。核对申请人后确认，客户将归属你的账号。
      </p>
      <label
        >申请编号<input
          v-model.trim="code"
          required
          autocomplete="off"
          spellcheck="false"
          pattern="[A-Za-z0-9_\-]{12}"
      /></label>
      <label
        >服务方案<select v-model="selection" required>
          <option disabled value="">选择授权范围</option>
          <option v-for="o in offers" :key="o.id" :value="o.revision">
            {{ o.name }} · {{ o.models }} 个型号
          </option>
        </select></label
      >
      <p v-if="error" role="alert">{{ error }}</p>
      <button
        class="llm-button primary-action"
        :disabled="busy || uncertain || !selection || !code"
      >
        确认开通
      </button>
    </form>
  </ElDialog>
</template>
<style scoped>
.approve,
.approve label {
  display: grid;
  gap: 12px;
}
.approve input,
.approve select {
  padding: 10px;
  border: 1px solid var(--rv-border);
  background: var(--rv-bg);
  color: inherit;
  border-radius: 7px;
}
[role="alert"] {
  color: var(--el-color-danger);
}
</style>
