<script setup lang="ts">
import { computed, ref, shallowRef, onBeforeUnmount, onMounted } from "vue";
import type { ChatCatalog } from "../chat/source";
import { makerRoutes, type GroupStart } from "./groups";
import { resourceLink } from "../pages";
import { useWorkspaceApi } from "../shared/api";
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
}>();
const { transport } = useWorkspaceApi();
const membershipStart = shallowRef(props.start);
// Consume only the handoff that mounted this page. A save can refresh the
// previous list while a new handoff to the member page is already in flight.
let consumed = false;
function consume() {
  if (consumed) return;
  consumed = true;
  if (membershipStart.value)
    membershipStart.value = { ...membershipStart.value, create: false, extend: false };
  emit("consumed");
}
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
  if (busy.value) return;
  abort.abort();
  abort = new AbortController();
  busy.value = true;
  error.value = "";
  try {
    live.value = await loadPolicy(props.base, abort.signal, transport, props.members);
    if (needsChannel.value) consume();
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
  notice.value = "保存成功。后续请求使用最新分组。";
  void reload();
}
onMounted(reload);
onBeforeUnmount(() => abort.abort());
</script>
<template>
  <div class="group-status">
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
  <template v-else-if="!busy && live">
    <p
      v-if="
        members &&
        membershipStart?.returnKey &&
        !live.members.some((u) => u.id === membershipStart?.user)
      "
      role="alert"
      class="llm-warning"
    >
      本人没有加入分组的资格，请核对消费权限及 Project 范围。
    </p>
    <GroupMembers
      v-else-if="members && live.members.length"
      :live="live"
      :start="membershipStart"
      :catalog="catalog"
      @consumed="consume"
      @saved="saved"
    />
    <p v-else-if="members">暂无符合条件的成员。</p>
    <GroupPanel
      v-else
      :live="live"
      :catalog="catalog"
      :start="membershipStart"
      @consumed="consume"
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
