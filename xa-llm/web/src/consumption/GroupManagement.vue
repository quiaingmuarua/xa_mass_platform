<script setup lang="ts">
import { computed, inject, ref, shallowRef, onBeforeUnmount, onMounted } from "vue";
import { demoKey } from "../preview/key";
import type { ChatCatalog } from "../chat/source";
import type { KeySeed } from "./keys";
import { makerRoutes, type GroupStart } from "./groups";
import { resourceLink } from "../pages";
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
const needsChannel = computed(
  () =>
    live.value && !live.value.groups.length && !makerRoutes(live.value.directory).size
);
let abort = new AbortController();
async function reload() {
  if (demo || busy.value) return;
  abort.abort();
  abort = new AbortController();
  busy.value = true;
  error.value = "";
  try {
    live.value = await loadPolicy(props.base, abort.signal);
    if (needsChannel.value) emit("consumed");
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
  <section v-else-if="!busy && needsChannel" class="llm-panel llm-empty">
    <p>当前还没有可加入分组的型号。请先配置 API 渠道并确认模型归属。</p>
    <router-link class="llm-button" :to="resourceLink('api-providers')"
      >配置 API 渠道</router-link
    >
  </section>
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
