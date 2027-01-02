<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { llmIdentity } from "../identity";
import { useJourney } from "../shared/journey";
import type { Directory } from "../supply/definitions";
import { coversService, type ModelGroup } from "./groups";
import { groupOptions } from "./policy";
import { supports } from "./access";
import { eligible, useKeys, type KeySeed } from "./keys";

const props = defineProps<{ base: string; directory: Directory; service: KeySeed }>();
const emit = defineEmits<{ issue: [KeySeed]; close: [] }>();
const journey = useJourney();
const { busy, error, keys, choices, request, load, run } = useKeys(props.base);
const groups = ref<ModelGroup[]>([]);
const team = ref(false);
const group = ref("");
const model = ref("");
const available = computed(() =>
  props.service.models.filter((id) =>
    Object.hasOwn(choices.value[props.service.channel]?.models ?? {}, id)
  )
);
const matches = computed(() =>
  keys.value.filter(
    (k) => eligible(k, choices.value, model.value) === props.service.channel
  )
);
const suitable = computed(() =>
  groups.value.filter((g) => coversService(g, props.service, props.directory))
);
const chosen = computed(() => groups.value.find((g) => g.id === group.value));
const covered = computed(() => chosen.value && suitable.value.includes(chosen.value));
let optionsLoaded = false;
async function loadOptions() {
  if (!journey.openGroups || optionsLoaded) return;
  groups.value = groupOptions.parse(
    await request("/consumption/groups/options")
  ).groups;
  optionsLoaded = true;
}
function share() {
  team.value = true;
  group.value = "";
  if (!optionsLoaded) void run(loadOptions);
}
function refresh() {
  void run(async () => {
    await load();
    model.value = available.value[0] ?? "";
    optionsLoaded = false;
    group.value = "";
    if (team.value || !available.value.length) await loadOptions();
  });
}
onMounted(refresh);
function open(target: "self" | "create" | "extend" | "grant", id?: string) {
  const mine = target === "self";
  journey.openGroups?.({
    service: props.service,
    group: id,
    user: mine ? llmIdentity.requireCurrent().userId : undefined,
    returnKey: mine,
    create: !id,
    extend: target === "extend"
  });
  emit("close");
}
</script>
<template>
  <section class="service-access">
    <h3>谁可以使用</h3>
    <div v-if="journey.openGroups" class="gateway-tabs">
      <button
        :aria-pressed="!team"
        @click="
          team = false;
          group = '';
        "
      >
        我自己
      </button>
      <button :aria-pressed="team" :disabled="busy" @click="share">开放给团队</button>
    </div>
    <p v-if="error" role="alert" class="llm-warning">
      {{ error }} <button class="llm-text" @click="refresh">刷新核对</button>
    </p>
    <small v-else-if="busy">正在核对授权…</small>
    <template v-else-if="team">
      <label
        >用户组
        <select v-model="group">
          <option value="">新建分组</option>
          <option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}</option>
        </select>
      </label>
      <small v-if="covered">此组已覆盖所选模型，可继续分配成员。</small>
      <small v-else
        >将带入
        {{ service.models.length }}
        个型号。保存前核对授权范围、价格和受影响的成员。</small
      >
      <div class="detail-actions">
        <button
          class="solid-action"
          @click="
            open(!group ? 'create' : covered ? 'grant' : 'extend', group || undefined)
          "
        >
          {{ !group ? "创建团队分组" : covered ? "分配已有成员" : "核对分组授权" }}
        </button>
        <button
          v-if="covered && journey.enrollFor"
          class="llm-button"
          @click="journey.enrollFor(group)"
        >
          开通新成员
        </button>
      </div>
    </template>
    <template v-else-if="available.length">
      <label
        >已授权模型
        <select v-model="model">
          <option v-for="id in available" :key="id" :value="id">
            {{ directory.actualModels[id]?.displayName || id }}
          </option>
        </select>
      </label>
      <div v-for="k in matches" :key="k.keyId" class="detail-actions">
        <b>{{ k.name }}</b>
        <button
          v-if="
            directory.actualModels[model]?.kind !== 'video' &&
            supports(choices[service.channel], model)
          "
          class="solid-action"
          @click="journey.play({ model, keyId: k.keyId, channel: service.channel })"
        >
          开始对话
        </button>
        <router-link
          v-if="supports(choices[service.channel], model, 'openai_responses')"
          :to="{ path: '/llm/', query: { model, keyId: k.keyId } }"
          >OpenAI Responses</router-link
        >
        <router-link
          v-else
          :to="{
            path: '/llm/guide',
            query: { model, keyId: k.keyId }
          }"
        >
          接入应用
        </router-link>
      </div>
      <button
        :class="matches.length ? 'llm-text' : 'solid-action'"
        @click="emit('issue', { channel: service.channel, models: [model] })"
      >
        为此服务创建个人 API Key
      </button>
      <small v-if="available.length < service.models.length"
        >仅列出当前分组在本渠道开放的型号。</small
      >
    </template>
    <template v-else-if="journey.openGroups">
      <p>
        你还没有此服务的使用权限。加入新分组会替换原分组，保存前可核对已有 Key 的变化。
      </p>
      <label v-if="suitable.length"
        >使用已有授权
        <select v-model="group">
          <option value="">选择已有分组</option>
          <option v-for="g in suitable" :key="g.id" :value="g.id">{{ g.name }}</option>
        </select>
      </label>
      <button class="solid-action" @click="open('self', covered ? group : undefined)">
        {{ covered ? "核对本人入组" : "创建自用分组" }}
      </button>
      <small>自用分组初始不含其他成员。本人入组和个人 Key 签发分别确认。</small>
    </template>
    <p v-else>请联系管理员开通模型使用权限。</p>
  </section>
</template>
<style scoped>
.service-access {
  padding: 14px 0;
  display: grid;
  gap: 14px;
  justify-items: start;
  min-width: 0;
}
h3,
p {
  margin: 0;
}
p,
small {
  line-height: 1.65;
}
label {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  max-width: 100%;
}
select {
  min-width: 0;
  max-width: 100%;
}
</style>
