<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { llmIdentity } from "../identity";
import { useJourney } from "../shared/journey";
import type { Directory } from "../supply/definitions";
import { serviceGoal, coversService, type ModelGroup } from "./groups";
import { groupOptions } from "./policy";
import { canExtend, supports } from "./access";
import { eligible, useKeys, type KeySeed } from "./keys";

const props = defineProps<{ base: string; directory: Directory; service: KeySeed }>();
const emit = defineEmits<{ close: [] }>();
const journey = useJourney();
const { busy, error, keys, choices, fixed, visible, forKey, request, load, run } =
  useKeys(props.base);
const groups = ref<ModelGroup[]>([]);
const team = ref(false);
const group = ref("");
const model = ref("");
const available = computed(() =>
  props.service.models.filter((id) =>
    fixed
      ? visible.value.some((g) =>
          Object.hasOwn(g.channels[props.service.channel]?.models ?? {}, id)
        )
      : Object.hasOwn(choices.value[props.service.channel]?.models ?? {}, id)
  )
);
const matches = computed(() =>
  keys.value.filter(
    (k) => eligible(k, forKey(k), model.value) === props.service.channel
  )
);
const target = computed(() => model.value || props.service.models[0]);
const mayExpand = computed(() =>
  keys.value.some((k) =>
    canExtend(
      k,
      choices.value[props.service.channel]?.models[target.value],
      choices.value
    )
  )
);
const intent = () => serviceGoal(props.directory, props.service, target.value);
function issue() {
  journey.createFor(intent());
  emit("close");
}
const selfScope = computed(() => ({
  channel: props.service.channel,
  models: [target.value]
}));
const suitable = computed(() =>
  groups.value.filter((g) =>
    coversService(g, team.value ? props.service : selfScope.value, props.directory)
  )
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
    model.value = available.value[0] ?? props.service.models[0] ?? "";
    optionsLoaded = false;
    group.value = "";
    if (team.value || available.value.length < props.service.models.length)
      await loadOptions();
  });
}
onMounted(refresh);
function open(action: "self" | "create" | "extend" | "grant", id?: string) {
  const mine = action === "self";
  journey.openGroups?.({
    service: mine ? selfScope.value : props.service,
    goal: mine && target.value ? intent() : undefined,
    group: id,
    user: mine ? llmIdentity.requireCurrent().userId : undefined,
    returnKey: mine,
    create: !id,
    extend: action === "extend"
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
    <template v-else>
      <label v-if="journey.openGroups || available.length">
        使用型号
        <select v-model="model" @change="group = ''">
          <option
            v-for="id in journey.openGroups ? service.models : available"
            :key="id"
            :value="id"
          >
            {{ directory.actualModels[id]?.displayName || id
            }}{{ available.includes(id) ? "" : " · 待授权" }}
          </option>
        </select>
      </label>
      <template v-if="available.includes(model)">
        <div v-for="k in matches" :key="k.keyId" class="detail-actions">
          <b>{{ k.groupName ? k.groupName + " · " : "" }}{{ k.name }}</b>
          <button
            v-if="
              directory.actualModels[model]?.kind !== 'video' &&
              supports(forKey(k)[service.channel], model)
            "
            class="solid-action"
            @click="journey.play({ model, keyId: k.keyId, channel: service.channel })"
          >
            开始对话
          </button>
          <router-link
            v-if="supports(forKey(k)[service.channel], model, 'openai_responses')"
            :to="{
              path: '/llm/guide',
              query: {
                client: 'codex',
                model,
                keyId: k.keyId,
                channel: service.channel
              }
            }"
            >配置 Codex</router-link
          >
          <router-link
            v-if="
              supports(forKey(k)[service.channel], model) ||
              directory.actualModels[model]?.kind === 'video'
            "
            :to="{
              path: '/llm/guide',
              query: { model, keyId: k.keyId, channel: service.channel }
            }"
          >
            接入应用
          </router-link>
        </div>
        <button :class="matches.length ? 'llm-text' : 'solid-action'" @click="issue">
          {{
            !matches.length && mayExpand
              ? "扩展已有 Key 或新建"
              : "为此服务创建个人 API Key"
          }}
        </button>
      </template>
      <template v-else-if="journey.openGroups">
        <p v-if="fixed">
          加入提供此服务的消费组即可签发 Key。已有消费组和 Key 保持不变。
        </p>
        <p v-else>
          你还没有此服务的使用权限。加入新分组会替换原分组，保存前可核对已有 Key
          的变化。
        </p>
        <label v-if="suitable.length"
          >使用已有授权
          <select v-model="group">
            <option value="">选择已有分组</option>
            <option v-for="g in suitable" :key="g.id" :value="g.id">
              {{ g.name }}
            </option>
          </select>
        </label>
        <button class="solid-action" @click="open('self', covered ? group : undefined)">
          {{ covered ? "核对本人入组" : "创建自用分组" }}
        </button>
        <small>自用分组初始不含其他成员。本人入组和个人 Key 签发分别确认。</small>
      </template>
      <p v-else>请联系管理员开通模型使用权限。</p>
    </template>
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
