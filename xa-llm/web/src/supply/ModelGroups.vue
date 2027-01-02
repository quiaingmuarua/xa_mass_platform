<script setup lang="ts">
import { computed, ref, watch } from "vue";

import { ArrowDown, ArrowRight, Plus } from "@element-plus/icons-vue";
import { useModelProfile } from "../reference/profile";
import MakerMark from "../reference/MakerMark.vue";
import ModelStats from "../reference/ModelStats.vue";
import ModelTags from "../reference/ModelTags.vue";
import { resourceLink } from "../pages";
import type { Directory } from "./definitions";
const profile = useModelProfile(true);
const props = defineProps<{
  directory: Directory;
  kindFilter: string;
  byMaker: Map<string, string[]>;
  search: string;
  filter: string;
  defaultId?: string;
  priceFilter?: string;
}>();
defineEmits<{ add: [maker: string] }>();
const folded = ref(new Set<string>());
watch(
  () => [props.search, props.filter, props.priceFilter, props.kindFilter],
  () => folded.value.clear()
);
function toggle(id: string) {
  if (folded.value.has(id)) folded.value.delete(id);
  else folded.value.add(id);
}
const groups = computed(() => {
  const q = props.search.toLowerCase();
  return Array.from(props.byMaker).flatMap(([id, all]) => {
    if (props.filter && props.filter !== (id || "@none")) return [];
    const title = id ? props.directory.modelProviders[id].displayName : "未归属厂商";
    const groupMatch = [id, title].some((v) => v.toLowerCase().includes(q));
    const models = all.flatMap((key) => {
      const model = props.directory.actualModels[key];
      const video = model.kind === "video";
      const card = profile(key, model.modelProvider, video, undefined, model.profile);
      if (
        props.priceFilter &&
        (video || props.priceFilter !== (card.status ?? "missing"))
      )
        return [];
      switch (props.kindFilter) {
        case "chat":
          if (video) return [];
          break;
        case "video":
          if (!video) return [];
          break;
        case "incomplete":
          if (card.specs.every(([, value]) => value)) return [];
          break;
      }
      if (
        !groupMatch &&
        ![
          key,
          model.displayName,
          ...card.tags,
          card.facts.family,
          ...(model.aliases ?? [])
        ].some((v) => v?.toLowerCase().includes(q))
      )
        return [];
      return [{ key, model, card }];
    });
    if (
      !models.length &&
      (all.length || !groupMatch || props.priceFilter || props.kindFilter)
    )
      return [];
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
          <MakerMark :maker="group.id" />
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
        <div v-for="{ key, model, card } in group.models" :key="key" class="model-row">
          <router-link
            class="model"
            :to="resourceLink('actual-models', undefined, key)"
          >
            <div class="model-title">
              <b>{{ model.displayName || key }}</b>
              <small v-if="key === defaultId">默认</small>
              <code v-if="model.displayName && model.displayName !== key">{{
                key
              }}</code>
            </div>
            <div class="kind">
              <ModelTags :tags="card.tags" brief />
            </div>
            <ModelStats :profile="card" library />
            <ArrowRight />
          </router-link>
        </div>
      </template>
    </section>
  </div>
  <p v-else class="llm-empty">没有匹配的厂商或模型</p>
</template>
<style scoped>
.maker-list {
  container-type: inline-size;
}
.maker-section + .maker-section {
  border-top: 1px solid var(--rv-border-strong);
}
.maker-section header,
.toggle,
.maker-section .add,
.kind {
  display: flex;
  align-items: center;
  gap: 10px;
}
.maker-section header {
  padding: 10px 18px;
  background: color-mix(in srgb, var(--rv-bg) 80%, var(--rv-surface));
  gap: 18px;
  flex-wrap: wrap;
}
.toggle {
  --mark-size: 30px;
  background: none;
  border: 0;
  color: inherit;
  cursor: pointer;
  padding: 0;
  flex: 1;
  min-width: 0;
  text-align: left;
  font: inherit;
}
.toggle b {
  font-weight: 620;
}
.toggle > span:last-child,
.toggle code,
.model-title code,
.none {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.toggle > span:last-child {
  flex: none;
}
.maker-section svg {
  width: 14px;
  flex: none;
  color: var(--rv-text-secondary);
}
.toggle[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
.maker-section .add {
  gap: 4px;
}
.add svg {
  color: inherit;
}
.maker-section .model {
  display: grid;
  align-items: center;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.15fr) minmax(300px, 1.6fr) 16px;
  padding: 14px 20px 14px 44px;
  gap: 18px;
  border-top: 1px solid var(--rv-border);
  color: var(--rv-text);
  font-weight: normal;
}
.maker-section .model:hover {
  text-decoration: none;
  background: color-mix(in srgb, var(--rv-primary-soft) 42%, var(--rv-surface));
}
.maker-section .model:hover b,
.maker-section .model:hover svg {
  color: var(--rv-primary);
}
.model-title b {
  font-size: 15px;
  font-weight: 610;
  letter-spacing: -0.02em;
}
.model-title small {
  color: var(--rv-primary);
  font-size: 12px;
  margin-left: 6px;
}
.model-title code {
  display: block;
  margin-top: 5px;
}
.kind {
  flex-wrap: wrap;
  gap: 6px;
}
.none {
  padding-left: 44px;
}
@container (max-width:920px) {
  .maker-section .model {
    grid-template-columns: minmax(0, 1fr) minmax(280px, 1fr) 14px;
    gap: 8px 18px;
    padding-left: 20px;
  }
  .kind {
    grid-column: 1;
  }
  .model-stats {
    grid-column: 2;
    grid-row: 1/3;
  }
  .model > svg {
    grid-column: 3;
    grid-row: 1/3;
  }
}
@container (max-width:610px) {
  .maker-section header {
    gap: 8px;
    padding: 10px 12px;
  }
  .toggle {
    gap: 6px;
  }
  .toggle code,
  .maker-section header a {
    display: none;
  }
  .toggle b {
    font-size: 13px;
  }
  .maker-section .model {
    grid-template-columns: minmax(0, 1fr) 14px;
    padding: 14px;
    gap: 10px;
  }
  .model > svg {
    grid-column: 2;
    grid-row: 1;
  }
  .kind {
    grid-column: 1/-1;
  }
  .model-stats {
    grid-column: 1/-1;
    grid-row: auto;
  }
}
</style>
