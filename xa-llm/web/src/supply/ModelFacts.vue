<script setup lang="ts">
import { computed } from "vue";
import type { Standard } from "../reference/catalog";
import { official, suggested } from "../reference/pricing";
import { captions, trim } from "../shared/pricing";

const props = defineProps<{ model: Standard; date: string }>();
const rates = computed(() => suggested(props.model.prices ?? []));
function flag(value?: boolean) {
  return value == null ? "未收录" : value ? "支持" : "不支持";
}
</script>
<template>
  <section class="facts">
    <h3>模型规格</h3>
    <dl>
      <div>
        <dt>上下文窗口</dt>
        <dd>
          {{ model.context?.toLocaleString() ?? "未收录" }}
          <small v-if="model.context">Tokens</small>
        </dd>
      </div>
      <div>
        <dt>最大输出</dt>
        <dd>
          {{ model.output?.toLocaleString() ?? "未收录" }}
          <small v-if="model.output">Tokens</small>
        </dd>
      </div>
      <div>
        <dt>输入类型</dt>
        <dd>
          {{
            model.images == null
              ? "文本 · 图片能力未知"
              : model.images
                ? "文本、图片"
                : "文本"
          }}
        </dd>
      </div>
      <div>
        <dt>文本输出</dt>
        <dd>支持</dd>
      </div>
      <div>
        <dt>工具调用</dt>
        <dd>{{ flag(model.tools) }}</dd>
      </div>
      <div>
        <dt>推理</dt>
        <dd>{{ flag(model.reasoning) }}</dd>
      </div>
      <div v-if="model.family">
        <dt>系列</dt>
        <dd>{{ model.family }}</dd>
      </div>
      <div v-if="model.released">
        <dt>发布日期</dt>
        <dd>{{ model.released }}</dd>
      </div>
    </dl>
    <h3>厂商参考价 <small>美元 / 百万 Token</small></h3>
    <dl v-if="rates">
      <div v-for="(title, key) in captions" :key="key">
        <dt>{{ title }}</dt>
        <dd>{{ rates[key] == null ? "未收录" : "$" + trim(rates[key]) }}</dd>
      </div>
    </dl>
    <p v-else>
      {{
        model.prices?.length
          ? "有多份不同的基础报价，暂不估值。"
          : "暂无厂商基础报价，暂不估值。"
      }}
    </p>
    <small v-if="rates"
      >仅用于用量估值，实际费用以供应商账单为准。{{
        model.prices?.some((p) => p.conditional)
          ? "阶梯或特殊条件可能影响实际单价。"
          : ""
      }}</small
    >
    <small
      >models.dev · {{ date }} · {{ model.canonical
      }}<br />规格来自参考目录，具体能力取决于所选渠道。
      <a
        v-if="official[model.lab]"
        :href="official[model.lab]"
        target="_blank"
        rel="noopener noreferrer"
        >厂商定价 ↗</a
      >
    </small>
  </section>
</template>
<style scoped>
.facts {
  display: grid;
  gap: 12px;
}
h3,
dl,
dd,
p {
  margin: 0;
}
h3 {
  font-size: 15px;
}
dl {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr));
  gap: 16px;
  background: var(--rv-bg);
  padding: 16px;
  border-radius: 10px;
}
dt,
small,
p {
  color: var(--rv-text-secondary);
  font-size: 13px;
  font-weight: 400;
  line-height: 1.6;
}
dd {
  margin-top: 3px;
  font-size: 15px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
a {
  color: var(--rv-primary);
}
</style>
