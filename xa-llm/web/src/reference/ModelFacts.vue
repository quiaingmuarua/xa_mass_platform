<script setup lang="ts">
import { computed } from "vue";
import type { ModelProfile } from "./profile";
import { official } from "./pricing";
import { captions, trim } from "../shared/pricing";
import ModelCover from "./ModelCover.vue";
import ModelTags from "./ModelTags.vue";
const props = defineProps<{
  profile: ModelProfile;
  maker?: string | null;
  makerName?: string | null;
  name?: string | null;
}>();
function flag(value?: boolean | null) {
  return value == null ? "未收录" : value ? "支持" : "不支持";
}
const modes = { text: "文本", image: "图片", audio: "音频", video: "视频" };
const specs = computed(() => {
  const { facts: f, video } = props.profile;
  const { specifications: s, capabilities: c } = f;
  return [
    ...(video
      ? [
          ...props.profile.specs,
          ...(s?.aspectRatios ? [["宽高比", s.aspectRatios.join("、")]] : []),
          ["音频生成", flag(c?.audioGeneration)]
        ]
      : [
          ["上下文窗口", s?.contextWindow?.toLocaleString()],
          ...(s?.maxInputTokens
            ? [["最大输入", s.maxInputTokens.toLocaleString()]]
            : []),
          ["最大输出", s?.maxOutputTokens?.toLocaleString()],
          ["工具调用", flag(c?.toolCalling)],
          ["推理", flag(c?.reasoning)],
          ...(c?.structuredOutput != null
            ? [["结构化输出", flag(c.structuredOutput)]]
            : [])
        ]),
    ["输入类型", f.inputModalities?.map((v) => modes[v]).join("、")],
    [
      "输出类型",
      f.outputModalities?.map((v) => modes[v]).join("、") ?? (video ? "视频" : "文本")
    ],
    ...(f.family ? [["系列", f.family]] : []),
    ...(f.releasedAt ? [["发布日期", f.releasedAt]] : [])
  ];
});
</script>
<template>
  <section class="facts">
    <ModelCover :id="profile.id" :name="name" :maker="maker" :maker-name="makerName" />
    <ModelTags :tags="profile.tags" />
    <slot />
    <template v-if="Object.keys(profile.facts).length">
      <h3>模型规格 <small v-if="!profile.video">上下文与输出单位为 Token</small></h3>
      <dl>
        <div v-for="[label, value] in specs" :key="label">
          <dt>{{ label }}</dt>
          <dd>{{ value || "未收录" }}</dd>
        </div>
      </dl>
      <small v-if="profile.facts.source" class="source">
        <a :href="profile.facts.source.url" target="_blank" rel="noopener noreferrer"
          >规格来源 ↗</a
        >
        {{ profile.facts.source.asOf }}
      </small>
    </template>
    <h3>
      官方参考价
      <small v-if="!profile.video"
        >{{ profile.currency === "USD" ? "美元" : profile.currency }} / 百万
        Token</small
      >
    </h3>
    <dl v-if="profile.rates">
      <div v-for="(label, id) in captions" :key="id">
        <dt>{{ label }}</dt>
        <dd>
          {{
            profile.rates[id] == null
              ? "未收录"
              : (profile.currency === "USD" ? "$" : "") + trim(profile.rates[id])
          }}
        </dd>
      </div>
    </dl>
    <small v-else-if="profile.video"
      >未收录统一参考价。视频费用取决于输入素材、分辨率和生成时长。</small
    >
    <small v-else-if="profile.status === 'ambiguous'"
      >型号或报价存在冲突，请核对厂商和参考身份。当前保留未计价。</small
    >
    <small v-else>尚未收录该型号的官方参考价。</small>
    <small v-if="profile.conditional">阶梯或特殊条件可能影响实际单价。</small>
    <small v-if="profile.standard">
      models.dev · {{ profile.date }} · {{ profile.standard.canonical }}
      <a
        v-if="official[profile.standard.lab]"
        :href="official[profile.standard.lab]"
        target="_blank"
        rel="noopener noreferrer"
        >厂商定价 ↗</a
      >
    </small>
    <small v-else-if="profile.rates && profile.date">参考快照 {{ profile.date }}</small>
  </section>
</template>
<style scoped>
.facts {
  display: grid;
  gap: 12px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.facts .model-cover {
  border-radius: 12px;
}
.facts :deep(.detail-actions) {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
.facts h3 {
  margin: 9px 0 0;
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
}
.facts small {
  font-size: 12px;
  font-weight: 400;
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
.facts dl {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
  padding: 16px 18px;
  background: var(--rv-bg);
  border-radius: 10px;
}
.facts dl div {
  display: grid;
  gap: 4px;
}
.facts dd {
  font-weight: 550;
}
.facts a {
  margin-inline-start: 6px;
}
</style>
