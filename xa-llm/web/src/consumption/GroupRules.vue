<script setup lang="ts">
import { computed, ref } from "vue";
import { Plus, Delete } from "@element-plus/icons-vue";
import type { Directory } from "../supply/definitions";
import { mappings, nativeName } from "../shared/protocols";
import {
  consumptionRate,
  freePrice,
  multiplierSchema,
  type Price
} from "../shared/pricing";
import { makerRoutes, type GroupSettings } from "./groups";

const props = defineProps<{ directory: Directory; prices: Record<string, Price> }>();
const draft = defineModel<GroupSettings>({ required: true });
const add = ref("");
const index = computed(() => makerRoutes(props.directory));
const remaining = computed(() =>
  [...index.value.keys()].filter((m) => !Object.hasOwn(draft.value.routes, m))
);
function addMaker() {
  if (!remaining.value.includes(add.value)) return;
  const channels = [...index.value.get(add.value)!.keys()];
  draft.value.routes[add.value] = {
    channel: channels.length === 1 ? channels[0] : "",
    scope: "all",
    models: [],
    videoEnabled: false
  };
  add.value = "";
}
const available = (m: string) =>
  index.value.get(m)?.get(draft.value.routes[m].channel) ?? [];
const video = (m: string) => props.directory.actualModels[m]?.kind === "video";
function enabled(m: string) {
  const r = draft.value.routes[m];
  return available(m).filter(
    (id) =>
      (r.videoEnabled || !video(id)) && (r.scope === "all" || r.models.includes(id))
  );
}
function names(m: string) {
  const routes = mappings(props.directory.apiProviders[draft.value.routes[m].channel]);
  return [
    ...new Set(
      routes.filter((v) => enabled(m).includes(v.id)).map((v) => nativeName(v.protocol))
    )
  ].join(" · ");
}
const offered = computed(() =>
  Object.keys(draft.value.routes).flatMap((m) =>
    enabled(m).map((id) => ({ id, channel: draft.value.routes[m].channel }))
  )
);
function preview(channel: string, id: string) {
  const multiplier = draft.value.multiplier;
  if (!multiplierSchema.safeParse(multiplier).success) return "请核对倍率";
  const rates = props.prices[channel + "/" + id]?.rates;
  if (freePrice(rates, multiplier)) return "免费";
  if (video(id)) return "视频按规格分档 × " + multiplier;
  if (!rates) return "价格待确认";
  return (
    "入 " +
    consumptionRate(rates.input, multiplier) +
    " · 出 " +
    consumptionRate(rates.output, multiplier)
  );
}
</script>
<template>
  <section class="rules">
    <label
      >消费组名称<input
        v-model.trim="draft.name"
        maxlength="64"
        placeholder="例如 研发直连组"
        aria-label="消费组名称"
    /></label>
    <label
      >说明（可选）<input
        v-model="draft.description"
        maxlength="180"
        placeholder="使用场景或授权范围"
    /></label>
    <div class="heading">
      <h3>模型与渠道</h3>
      <small>{{ offered.length }} 个型号</small>
    </div>
    <div v-for="(r, maker) in draft.routes" :key="maker" class="route">
      <div class="row">
        <b>{{ maker }}</b>
        <select
          v-model="r.channel"
          :aria-label="maker + ' 渠道'"
          @change="
            r.models = [];
            r.videoEnabled = false;
          "
        >
          <option disabled value="">选择 API 渠道</option>
          <option v-for="[channel] in index.get(maker)" :key="channel" :value="channel">
            {{ directory.apiProviders[channel].displayName }} · {{ channel }}
          </option>
        </select>
        <select
          v-model="r.scope"
          :aria-label="maker + ' 型号范围'"
          @change="r.models = []"
        >
          <option value="all">全部型号</option>
          <option value="selected">指定型号</option>
        </select>
        <button
          type="button"
          :aria-label="'移除 ' + maker"
          @click="delete draft.routes[maker]"
        >
          <Delete />
        </button>
      </div>
      <label v-if="available(maker).some(video)" class="tick"
        ><input
          v-model="r.videoEnabled"
          type="checkbox"
          @change="r.models = r.models.filter((id) => r.videoEnabled || !video(id))"
        />允许视频生成</label
      >
      <div v-if="r.scope === 'selected'" class="checks">
        <label
          v-for="id in available(maker).filter((id) => r.videoEnabled || !video(id))"
          :key="id"
          class="tick"
        >
          <input v-model="r.models" type="checkbox" :value="id" />{{ id }}
        </label>
      </div>
      <small v-if="r.channel"
        >{{ enabled(maker).length }} 个型号 ·
        {{ names(maker) || "请授权至少一个型号" }}</small
      >
    </div>
    <div v-if="remaining.length" class="add">
      <select v-model="add" aria-label="添加模型厂商">
        <option value="">选择模型厂商</option>
        <option v-for="maker in remaining" :key="maker">{{ maker }}</option>
      </select>
      <button type="button" :disabled="!add" @click="addMaker"><Plus />添加厂商</button>
    </div>
    <small
      >每个厂商选一条渠道。全部型号会继承这条渠道下该厂商后续新增的型号，视频需单独授权。</small
    >
    <h3>消费规则</h3>
    <div class="settings">
      <label
        >统一倍率<input
          v-model.trim="draft.multiplier"
          inputmode="decimal"
          aria-label="消费倍率"
      /></label>
      <label
        >计费方式<select v-model="draft.chargeCredits" aria-label="计费方式">
          <option :value="true">平台钱包扣款</option>
          <option :value="false">仅统计消费价值</option>
        </select></label
      >
      <label
        >每用户并发<input
          v-model.number="draft.userConcurrency"
          type="number"
          min="1"
          max="1024"
          aria-label="每用户并发"
      /></label>
    </div>
    <details>
      <summary>预览成员适用价格 · 积分 / 百万 Token</summary>
      <p v-for="o in offered" :key="o.id" class="heading">
        <span>{{ o.id }}</span
        ><b>{{ preview(o.channel, o.id) }}</b>
      </p>
    </details>
    <label class="tick"
      ><input v-model="draft.enabled" type="checkbox" />启用此消费组</label
    >
  </section>
</template>
<style scoped>
.rules {
  display: grid;
  gap: 14px;
  min-width: 0;
}
.rules h3 {
  margin-top: 8px;
}
.row,
.settings {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr) minmax(0, 1.2fr) auto;
  align-items: center;
  gap: 8px;
}
.settings {
  grid-template-columns: 1fr 1.6fr 1fr;
}
.add,
.heading,
.checks,
.rules .tick {
  display: flex;
  align-items: center;
  gap: 9px;
  flex-wrap: wrap;
}
.rules .tick {
  flex: 0 1 auto;
  cursor: pointer;
  margin: 6px 0;
}
.add select {
  flex: 1;
}
.heading {
  justify-content: space-between;
}
.route {
  padding: 12px;
  border: 1px solid var(--rv-border);
  border-radius: 12px;
  min-width: 0;
}
.route small {
  display: block;
  margin-top: 6px;
}
summary {
  cursor: pointer;
  color: var(--rv-primary);
}
@media (max-width: 620px) {
  .settings {
    grid-template-columns: 1fr;
  }
  .row {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .row button {
    grid-area: 1/2;
  }
  .row select {
    grid-column: 1/-1;
  }
}
</style>
