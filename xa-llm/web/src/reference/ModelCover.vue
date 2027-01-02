<script lang="ts">
import { computed } from "vue";
import type { RouteLocationRaw } from "vue-router";
import CopyValue from "../shared/CopyValue.vue";
import MakerMark from "./MakerMark.vue";

// Four ribbons, each drawn in one path. Only the selected shape goes into each cover.
const art = [
  (a: number) => `M0 ${72 + a} C70 ${127 - a} 91 ${-24 + a} 204 ${48 - a}`,
  (a: number) => `M0 ${118 - a} C90 ${130 - a * 2.1} 75 ${-85 + a * 2.5} 201 ${28 + a}`,
  (a: number) => `M0 ${62 + a} C79 ${164 - a} 93 ${-65 + a * 1.85} 204 ${14 + a * 1.4}`,
  (a: number) => `M0 ${104 + a} Q75 ${-26 + a * 1.9} 120 ${42 + a} T211 ${12 - a}`
].map((line) => Array.from({ length: 32 }, (_, i) => line(2 * (i + 1))).join(" "));
</script>
<script setup lang="ts">
const props = defineProps<{
  id: string;
  maker?: string | null;
  makerName?: string | null;
  name?: string | null;
  to?: RouteLocationRaw;
  preferred?: boolean;
  compact?: boolean;
}>();
// Same linework throughout the workspace, with a different contour per model.
const variant = computed(() => {
  let n = 0;
  for (const ch of props.id) n = (31 * n + ch.charCodeAt(0)) >>> 0;
  return n % art.length;
});
</script>

<template>
  <header
    class="model-cover"
    :class="{ dense: compact }"
    :data-maker="maker?.toLowerCase()"
  >
    <svg
      v-if="!compact"
      class="contours"
      viewBox="0 0 200 136"
      preserveAspectRatio="none"
      aria-hidden="true"
    >
      <path :d="art[variant]" />
    </svg>
    <div class="byline">
      <MakerMark :maker="maker" />
      <span class="maker">{{ makerName || maker || "厂商未知" }}</span>
      <span v-if="preferred" class="preferred">默认</span>
    </div>
    <h3 class="model-name">
      <router-link v-if="to" :to="to">{{ name || id }}</router-link>
      <template v-else>{{ name || id }}</template>
    </h3>
    <div class="model-id">
      <code v-if="name && name !== id">{{ id }}</code>
      <CopyValue :value="id" label="模型 ID" :caption="!name || name === id" />
    </div>
  </header>
</template>
<style scoped>
.model-cover {
  --ink: #6277de;
  --mark-size: 30px;
  isolation: isolate;
  position: relative;
  overflow-wrap: anywhere;
  min-width: 0;
  overflow: clip;
  padding: 16px 20px 14px;
  background: linear-gradient(
    116deg,
    color-mix(in srgb, var(--ink) 4%, var(--rv-surface)) 22%,
    color-mix(in srgb, var(--ink) 14%, var(--rv-surface))
  );
}
[data-maker="openai"] {
  --ink: #169e89;
}
[data-maker="deepseek"] {
  --ink: #3478ee;
}
[data-maker="anthropic"] {
  --ink: #db704a;
}
[data-maker="qwen"],
[data-maker="zhipu"] {
  --ink: #8861e8;
}
[data-maker="google"] {
  --ink: #338ecd;
}
[data-maker="bytedance"] {
  --ink: #129ca4;
}
[data-maker="mistral"] {
  --ink: #d88023;
}
.contours {
  position: absolute;
  right: 0;
  top: 0;
  width: 55%;
  height: 100%;
  z-index: -1;
  fill: none;
  stroke: var(--ink);
  stroke-width: 1;
  opacity: 0.74;
  mask-image: linear-gradient(90deg, transparent 1%, #0002 30%, black 85%);
  pointer-events: none;
}
.byline,
.model-id {
  display: flex;
  min-width: 0;
  align-items: center;
  color: var(--rv-text-secondary);
  gap: 7px;
  font-size: 13px;
  font-weight: 500;
}
.maker {
  color: color-mix(in srgb, var(--rv-text) 72%, var(--rv-text-secondary));
}
.preferred {
  font-size: 11px;
  color: color-mix(in srgb, var(--rv-primary) 85%, var(--rv-text));
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--rv-primary-soft);
}
.model-cover .model-name {
  font-size: 20px;
  line-height: 1.35;
  letter-spacing: -0.035em;
  margin: 9px 0 1px;
  font-weight: 650;
}
.model-name a {
  color: inherit;
  font-weight: inherit;
  text-decoration: none;
}
.model-name a:after {
  content: "";
  position: absolute;
  inset: 0;
}
.model-id {
  gap: 3px;
  font-size: 12px;
  font-weight: 400;
}
.model-id code {
  font-size: inherit;
  color: color-mix(in srgb, var(--rv-text-secondary) 78%, var(--rv-text));
}
.model-cover:not(.dense) .model-id {
  min-height: 26px;
}
.model-id :deep(button) {
  position: relative;
}
.dense {
  --mark-size: 36px;
  background: none;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  column-gap: 12px;
  padding: 0;
}
.dense .byline {
  display: contents;
}
.dense .maker-mark {
  grid-column: 1;
  grid-row: 1/3;
  align-self: center;
}
.dense .maker,
.dense .preferred {
  display: none;
}
.dense .model-name {
  font-size: 15px;
  margin: 0;
}
.dense .model-name,
.dense .model-id {
  grid-column: 2;
}
</style>
