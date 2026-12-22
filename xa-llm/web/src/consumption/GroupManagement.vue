<script setup lang="ts">
import { inject, ref, shallowRef, onBeforeUnmount, onMounted } from "vue";
import { demoKey } from "../preview/key";
import type { ChatCatalog } from "../chat/source";
import type { KeySeed } from "./keys";
import type { GroupStart } from "./groups";
import { loadPolicy, policyError, type LivePolicy } from "./policy";
import GroupPanel from "./GroupPanel.vue";
import GroupMembers from "./GroupMembers.vue";
const props = defineProps<{
  base: string;
  catalog: ChatCatalog;
  start?: GroupStart;
  members: boolean;
}>();
const emit = defineEmits<{
  saved: [member?: string, start?: GroupStart];
  consumed: [];
  issue: [seed: KeySeed];
}>();
const demo = inject(demoKey, null);
const membershipStart = shallowRef(props.start);
const live = shallowRef<LivePolicy>(),
  busy = ref(false),
  error = ref(""),
  notice = ref("");
let abort = new AbortController();
async function reload() {
  if (demo || busy.value) return;
  abort.abort();
  abort = new AbortController();
  busy.value = true;
  error.value = "";
  try {
    live.value = await loadPolicy(props.base, abort.signal);
  } catch (e) {
    error.value = policyError(e);
  } finally {
    busy.value = false;
  }
}
function saved(member?: string, usable = true) {
  const origin = membershipStart.value;
  if (member)
    membershipStart.value = { user: member, service: membershipStart.value?.service };
  emit("saved", member, usable ? origin : undefined);
  if (!demo) {
    notice.value = "保存成功。后续请求使用最新分组。";
    void reload();
  }
}
onMounted(reload);
onBeforeUnmount(() => abort.abort());
</script>
<template>
  <div v-if="!demo" class="group-status">
    <span role="status">{{ busy ? "正在读取分组和成员…" : notice }}</span>
    <button
      class="llm-button"
      :disabled="busy"
      @click="
        notice = '';
        reload();
      "
    >
      重新读取
    </button>
  </div>
  <p v-if="error" class="llm-warning" role="alert">{{ error }}</p>
  <template v-else-if="!busy && (demo || live)">
    <GroupMembers
      v-if="members"
      :live="live"
      :start="membershipStart"
      :catalog="catalog"
      @consumed="emit('consumed')"
      @saved="saved"
      @issue="emit('issue', $event)"
    />
    <GroupPanel
      v-else
      :live="live"
      :catalog="catalog"
      :start="membershipStart"
      @consumed="
        if (membershipStart?.create)
          membershipStart = { ...membershipStart, create: false };
        emit('consumed');
      "
      @saved="saved"
    />
  </template>
</template>
<style scoped>
.group-status {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
  color: var(--rv-text-secondary);
}
</style>
