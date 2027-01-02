<script setup lang="ts">
import { computed } from "vue";
import { nativeName, type ModelScope, type Protocol } from "../shared/protocols";
const props = defineProps<{ available: ModelScope; label?: (id: string) => string }>();
const selected = defineModel<ModelScope>({ required: true });
const mixed = computed(
  () => !!props.available.seedance && Object.keys(props.available).length > 1
);
const video = computed(() => !!selected.value.seedance);
const text = computed(
  () => !!(selected.value.anthropic_messages || selected.value.openai_responses)
);
function choose(isVideo: boolean) {
  selected.value = Object.fromEntries(
    Object.entries(props.available).filter(([key]) => (key === "seedance") === isVideo)
  );
}
function update(name: Protocol, model?: string) {
  const scope = { ...selected.value };
  const ids = scope[name] ?? [];
  const next = model
    ? ids.includes(model)
      ? ids.filter((id) => id !== model)
      : [...ids, model]
    : ids.length
      ? []
      : props.available[name];
  if (next?.length) scope[name] = next;
  else delete scope[name];
  selected.value = scope;
}
</script>
<template>
  <section class="protocol-models" aria-label="协议与型号">
    <div v-if="mixed" class="families" role="group" aria-label="账号用途">
      <button
        type="button"
        class="llm-button"
        :aria-pressed="text"
        @click="choose(false)"
      >
        文本服务
      </button>
      <button
        type="button"
        class="llm-button"
        :aria-pressed="video"
        @click="choose(true)"
      >
        视频服务
      </button>
      <small>文本与视频分别添加账号。</small>
    </div>
    <template v-for="(ids, p) in available" :key="p">
      <details
        v-if="!mixed || (p === 'seedance' ? video : !video && text)"
        :open="ids && ids.length <= 4"
      >
        <summary>
          {{ nativeName(p) }}
          <small>已选 {{ selected[p]?.length ?? 0 }} / {{ ids?.length }}</small>
        </summary>
        <div class="picks">
          <button type="button" class="llm-text" @click="update(p)">
            {{ selected[p]?.length ? "清空此协议" : "全选此协议" }}
          </button>
          <label v-for="id in ids" :key="id" class="choice">
            <input
              type="checkbox"
              :value="id"
              :checked="selected[p]?.includes(id)"
              :aria-label="nativeName(p) + ' ' + id"
              @change="update(p, id)"
            />
            {{ label?.(id) || id
            }}<small v-if="label && label(id) !== id">{{ id }}</small>
          </label>
        </div>
      </details>
    </template>
  </section>
</template>
<style scoped>
.protocol-models {
  display: grid;
  gap: 8px;
  min-width: 0;
}
.families,
.picks {
  display: flex;
  align-items: center;
  gap: 8px 14px;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}
button[aria-pressed="true"] {
  color: var(--rv-primary);
  border-color: var(--rv-primary);
}
details {
  padding: 10px 12px;
  border: 1px solid var(--rv-border);
  border-radius: 8px;
}
summary {
  cursor: pointer;
  font-weight: 550;
}
small {
  color: var(--rv-text-secondary);
  font-weight: 400;
}
summary small {
  float: right;
}
.picks {
  margin-top: 10px;
  font-size: 13px;
}
.picks button {
  font-size: 12px;
}
.picks label {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
</style>
