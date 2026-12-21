<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { Listing } from "../preview/data";
import { ArrowDown, ArrowRight, Plus } from "@element-plus/icons-vue";
import { resourceLink } from "../pages";
import type { Inventory } from "../resources/inventory";
import type { Directory } from "./definitions";
const props = defineProps<{
  directory: Directory;
  inventory: Inventory;
  byMaker: Map<string, string[]>;
  search: string;
  filter: string;
  status: string;
  previewModels?: ReadonlyMap<string, Listing>;
  defaultId?: string;
}>();
defineEmits<{ add: [maker: string]; enable: [model: string, enabled: boolean] }>();
function enabled(id: string) {
  return props.previewModels
    ? !!props.previewModels.get(id)?.listed
    : !!props.inventory.models.get(id)?.catalog;
}
const folded = ref(new Set<string>());
watch(
  () => [props.search, props.filter, props.status],
  () => folded.value.clear()
);
function toggle(id: string) {
  if (folded.value.has(id)) folded.value.delete(id);
  else folded.value.add(id);
}
const groups = computed(() => {
  const q = props.search.toLowerCase();
  const matches = (id: string, name?: string | null) =>
    id.toLowerCase().includes(q) || name?.toLowerCase().includes(q);
  const ids = Object.keys(props.directory.modelProviders);
  if (props.byMaker.has("")) ids.push("");
  return ids.flatMap((id) => {
    if (props.filter && props.filter !== (id || "@none")) return [];
    const title = id ? props.directory.modelProviders[id].displayName : "未归属厂商";
    const groupMatch = matches(id, title);
    const all = props.byMaker.get(id) ?? [];
    const models = all.filter((key) => {
      if (!groupMatch && !matches(key, props.directory.actualModels[key].displayName))
        return false;
      return !props.status || enabled(key) === (props.status === "yes");
    });
    if (!models.length && (all.length || !groupMatch || props.status)) return [];
    return [{ id, title, models, total: all.length }];
  });
});
</script>
<template>
  <div v-if="groups.length" class="llm-panel maker-list">
    <section
      v-for="group in groups"
      :key="group.id"
      class="maker-section"
      :aria-label="group.title"
    >
      <header>
        <button
          type="button"
          class="toggle"
          :aria-expanded="!folded.has(group.id)"
          @click="toggle(group.id)"
        >
          <ArrowDown />
          <b>{{ group.title }}</b>
          <code v-if="group.id && group.id !== group.title">{{ group.id }}</code>
          <span
            >{{ group.models.length
            }}{{
              group.models.length !== group.total ? " / " + group.total : ""
            }}
            个模型</span
          >
        </button>
        <template v-if="group.id">
          <router-link
            class="llm-text"
            :to="resourceLink('model-providers', undefined, group.id)"
            >厂商详情</router-link
          >
          <button
            class="llm-text add"
            type="button"
            :aria-label="'为 ' + group.title + ' 新增模型'"
            @click="$emit('add', group.id)"
          >
            <Plus />添加模型
          </button>
        </template>
      </header>
      <template v-if="!folded.has(group.id)">
        <p v-if="!group.total" class="none">尚未登记模型</p>
        <div v-for="key in group.models" :key="key" class="model-row">
          <router-link
            class="model"
            :to="resourceLink('actual-models', undefined, key)"
          >
            <div>
              <b>{{ directory.actualModels[key].displayName || key }}</b>
              <code
                v-if="
                  directory.actualModels[key].displayName &&
                  directory.actualModels[key].displayName !== key
                "
                >{{ key }}</code
              >
            </div>
            <span v-if="!previewModels">{{ enabled(key) ? "已上架" : "未上架" }}</span>
            <span v-else-if="!enabled(key)">已禁用</span>
            <span v-else-if="key === defaultId">默认模型</span>
            <ArrowRight />
          </router-link>
          <button
            v-if="previewModels"
            type="button"
            class="model-switch"
            role="switch"
            :aria-checked="enabled(key)"
            :disabled="key === defaultId"
            :aria-label="'启用 ' + key"
            :title="
              key === defaultId
                ? '请先在其他模型的供给详情中更换默认模型'
                : enabled(key)
                  ? '禁用模型'
                  : '启用模型'
            "
            @click="$emit('enable', key, !enabled(key))"
          ></button>
        </div>
      </template>
    </section>
  </div>
  <p v-else class="llm-empty">没有匹配的厂商或模型</p>
</template>
<style scoped>
.maker-list {
  overflow: hidden;
  min-width: 0;
}
.maker-section + .maker-section,
.model-row {
  border-top: 1px solid var(--rv-border);
}
header,
.toggle,
.add {
  display: flex;
  align-items: center;
  gap: 10px;
}
header {
  background: var(--rv-bg);
  padding: 0 18px;
  gap: 20px;
}
header .llm-text {
  flex: none;
  font-size: 13px;
  text-decoration: none;
}
.add {
  gap: 4px;
}
.toggle {
  min-width: 0;
  flex: 1;
  cursor: pointer;
  border: 0;
  background: none;
  color: var(--rv-text);
  font: inherit;
  text-align: left;
  min-height: 50px;
  padding: 10px 0;
  overflow-wrap: anywhere;
}
.toggle[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
svg {
  width: 15px;
  flex: none;
}
.toggle span {
  white-space: nowrap;
}
.model-row {
  display: flex;
  align-items: center;
  padding-right: 18px;
}
.model-switch {
  flex: none;
  position: relative;
  width: 40px;
  height: 36px;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  cursor: pointer;
}
.model-switch::before,
.model-switch::after {
  content: "";
  position: absolute;
  border-radius: 12px;
}
.model-switch::before {
  inset: 8px 2px;
  background: var(--rv-text-secondary);
}
.model-switch::after {
  inset: 11px auto 11px 5px;
  width: 14px;
  background: white;
}
.model-switch[aria-checked="true"]::before {
  background: var(--rv-primary);
}
.model-switch[aria-checked="true"]::after {
  transform: translateX(16px);
}
.model-switch:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.model {
  min-width: 0;
  flex: 1;
  display: flex;
  gap: 12px;
  align-items: center;
  min-height: 48px;
  padding: 10px 18px 10px 43px;
  color: var(--rv-text);
  text-decoration: none;
  overflow-wrap: anywhere;
}
span,
code,
.none,
.model svg {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
code {
  display: block;
  font-size: 12px;
}
.model > div {
  flex: 1;
  min-width: 0;
}
.model span {
  white-space: nowrap;
}
.model b {
  font-weight: 500;
}
.model-row:hover,
.model-row:focus-within {
  background: var(--rv-primary-soft);
}
.model:hover b,
.toggle:hover b {
  color: var(--rv-primary);
}
.none {
  padding: 12px 43px;
  margin: 0;
}
@media (max-width: 760px) {
  header {
    padding: 0 12px 10px;
    gap: 12px;
    flex-wrap: wrap;
    justify-content: flex-end;
    row-gap: 0;
  }
  .toggle {
    flex-basis: 100%;
    flex-wrap: wrap;
    gap: 6px;
  }
  .toggle span {
    margin-left: auto;
  }
  .model-row {
    padding-right: 12px;
  }
  .model {
    padding: 10px 12px;
    gap: 6px;
  }
}
</style>
