<script setup lang="ts">
import { computed, ref, inject, watch, defineAsyncComponent, shallowRef } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  Box,
  Collection,
  Connection,
  Monitor,
  ArrowRight,
  Plus,
  Search
} from "@element-plus/icons-vue";
import { resourceTab, resourceLink, type Tab } from "../pages";
import { demoKey } from "../preview/key";
import { inventory, sourceLabel, coordinate } from "./inventory";
import type { Observation } from "../shared/observations";
import Instances from "./ModelResources.vue";
import ResourceDetail from "./ResourceDetail.vue";
import type { Edit } from "../preview/edit";
import "./resources.css";
const Editor =
  import.meta.env.DEV && import.meta.env.MODE === "llm-preview"
    ? defineAsyncComponent(() => import("../preview/Editor.vue"))
    : undefined;
const props = defineProps<{ data: Observation; manager: boolean }>();
const demo = inject(demoKey, null);
const route = useRoute(),
  router = useRouter();
const edit = shallowRef<Edit>();
const tab = computed(() => resourceTab(route.query.tab));
const inv = computed(() => inventory(props.data, demo?.data.value));
const host = computed(() => String(route.query.host ?? ""));
const id = computed(() =>
  String(
    route.query[
      tab.value === "channels"
        ? "channel"
        : tab.value === "instances"
          ? "instance"
          : tab.value === "hosts"
            ? "host"
            : "model"
    ] ?? ""
  )
);
const focus = computed(() => {
  const { hosts, models, channels, instances } = inv.value;
  if (!id.value) return undefined;
  switch (tab.value) {
    default:
      return undefined;
    case "hosts":
      return hosts.get(host.value);
    case "channels":
      return channels.get(coordinate(host.value, id.value));
    case "models":
      return models.get(id.value);
    case "instances":
      return instances.find((p) => p.id === id.value && p.host === host.value);
  }
});
const title = computed(() =>
  tab.value === "models"
    ? "上架模型"
    : tab.value === "channels"
      ? "新增渠道"
      : "新增实例"
);
function create() {
  if (tab.value === "models" || tab.value === "instances" || tab.value === "channels")
    edit.value = { type: tab.value };
}
const notice = ref("");
watch(
  () => route.fullPath,
  () => {
    notice.value = "";
    edit.value = undefined;
  }
);
watch(
  [focus, () => props.data.loading, () => props.data.sample, id],
  () => {
    if (
      !props.data.loading &&
      props.data.sample &&
      id.value &&
      !focus.value &&
      tab.value !== "overview"
    ) {
      const message = "本次样本没有找到该对象，请核对标识或刷新观测。";
      void router.replace(resourceLink(tab.value)).then(() => {
        notice.value = message;
      });
    }
  },
  { immediate: true }
);
const search = ref(""),
  filter = ref("全部"),
  hostFilter = ref("");
watch(tab, () => {
  search.value = "";
  filter.value = "全部";
  hostFilter.value = "";
});
function match(values: string[]) {
  return values.some((v) =>
    v.toLowerCase().includes(search.value.trim().toLowerCase())
  );
}
const groups = computed(() =>
  [...(tab.value === "hosts" ? inv.value.hosts : inv.value.channels).values()].filter(
    (g) =>
      (!hostFilter.value || hostFilter.value === g.host) &&
      match([g.id, g.host, ...g.models])
  )
);
const rows = computed(() =>
  [...inv.value.models.values()].filter(
    (m) =>
      match([m.id, m.catalog?.modelProvider ?? "", ...(m.catalog?.aliases ?? [])]) &&
      (filter.value === "全部" ||
        (filter.value === "已上架" && m.catalog) ||
        (filter.value === "未上架" && !m.catalog) ||
        (filter.value === "未观测到供给" && inv.value.observed && !m.samples))
  )
);
const stats = computed<{ tab: Tab; label: string; value?: number; icon: typeof Box }[]>(
  () => [
    {
      tab: "models",
      label: "已上架模型",
      value: props.data.config?.models.length,
      icon: Collection
    },
    { tab: "hosts", label: "Host", value: inv.value.hosts.size, icon: Monitor },
    {
      tab: "channels",
      label: "API 渠道",
      value: inv.value.channels.size,
      icon: Connection
    },
    {
      tab: "instances",
      label: "Provider 实例",
      value: inv.value.instances.length,
      icon: Box
    }
  ]
);
const coverage = computed(() =>
  rows.value.filter((m) => m.catalog).sort((a, b) => b.samples - a.samples)
);
const issues = computed(() => {
  const missing = coverage.value.filter((m) => !m.samples);
  const conflict = inv.value.instances.filter(
    (p) => p.conflict || p.inconsistent || p.routeConflict || p.source === "来源冲突"
  );
  return [
    ...missing.slice(0, 4).map((m) => ({
      to: resourceLink("models", undefined, m.id),
      text: m.id + " · 未观测到供给"
    })),
    ...conflict.slice(0, 4).map((p) => ({
      to: resourceLink("instances", p.host, p.id),
      text: p.host + " / " + p.id + " · 副本声明冲突"
    }))
  ];
});
</script>
<template>
  <div v-if="notice" role="status" class="llm-warning">{{ notice }}</div>
  <div
    v-if="!data.sample && tab !== 'models' && tab !== 'instances'"
    class="llm-panel llm-empty"
  >
    {{ data.loading ? "正在读取资源…" : "Worker 样本暂时不可用" }}
  </div>
  <template v-else>
    <section v-if="tab === 'overview'" class="resource-overview">
      <div class="resource-counts">
        <router-link
          v-for="metric in stats"
          :key="metric.tab"
          class="llm-panel"
          :to="resourceLink(metric.tab)"
        >
          <i><component :is="metric.icon" /></i><span>{{ metric.label }}</span
          ><strong>{{ metric.value ?? "—" }}</strong
          ><ArrowRight />
        </router-link>
      </div>
      <div class="overview-columns">
        <div class="llm-panel">
          <header class="llm-section">
            <h2>模型供给覆盖</h2>
            <router-link :to="resourceLink('models')">查看全部</router-link>
          </header>
          <div class="cover-row labels">
            <span>已上架模型</span><span>渠道</span><span>实例</span
            ><span>Worker 样本</span>
          </div>
          <router-link
            v-for="m in coverage.slice(0, 12)"
            :key="m.id"
            class="cover-row"
            :to="resourceLink('models', undefined, m.id)"
          >
            <span>{{ m.id }}</span
            ><span>{{ m.channels.size || "—" }}</span
            ><span>{{ m.instances.length || "—" }}</span>
            <span
              ><i class="coverage-bar"
                ><i
                  :style="{
                    width:
                      (100 * m.samples) / Math.max(1, data.sample?.returnedCount ?? 0) +
                      '%'
                  }" /></i
              >{{ m.samples || "—" }}</span
            >
          </router-link>
        </div>
        <div class="overview-side">
          <section class="llm-panel">
            <header class="llm-section">
              <h2>Host 分布</h2>
              <router-link :to="resourceLink('hosts')">全部 Host</router-link>
            </header>
            <router-link
              v-for="g in [...inv.hosts.values()].slice(0, 6)"
              :key="g.id"
              class="host-row"
              :to="resourceLink('hosts', g.id)"
            >
              <Monitor /><span
                ><b>{{ g.id }}</b
                ><small
                  >{{ sourceLabel(g) }} · {{ g.instances.length }} 个实例</small
                ></span
              ><strong>{{ g.samples }} <small>样本</small></strong>
            </router-link>
            <div v-if="!inv.hosts.size" class="llm-empty">未观测到 Host</div>
          </section>
          <section class="llm-panel">
            <header class="llm-section"><h2>需要关注</h2></header>
            <router-link
              v-for="issue in issues"
              :key="issue.text"
              :to="issue.to"
              class="issue-row"
              >{{ issue.text }}<ArrowRight
            /></router-link>
            <div v-if="!issues.length" class="llm-empty">当前样本未发现缺口或冲突</div>
          </section>
        </div>
      </div>
    </section>
    <template v-else>
      <div v-if="manager && tab !== 'hosts'" class="preview-actions">
        <span>演示修改仅保留在本页，刷新后重置。</span>
        <button class="solid-action" @click="create"><Plus />{{ title }}</button>
      </div>
      <Instances v-if="tab === 'instances'" :data="data" :inventory="inv" />
      <section v-else class="llm-panel resource-list">
        <header class="llm-section">
          <div v-if="tab === 'models'" class="gateway-tabs">
            <button
              v-for="name in ['全部', '已上架', '未上架', '未观测到供给']"
              :key="name"
              :aria-pressed="filter === name"
              @click="filter = name"
            >
              {{ name }}
            </button>
          </div>
          <select
            v-else-if="tab === 'channels'"
            v-model="hostFilter"
            aria-label="筛选 Host"
          >
            <option value="">全部 Host</option>
            <option v-for="h in inv.hosts.keys()" :key="h">{{ h }}</option>
          </select>
          <span v-else>已观测 {{ inv.hosts.size }} 台 Host</span>
          <label class="gateway-search"
            ><Search /><input
              v-model="search"
              type="search"
              aria-label="搜索资源"
              placeholder="搜索名称或模型"
          /></label>
        </header>
        <table v-if="tab === 'models'" class="resource-table">
          <thead>
            <tr>
              <th>实际模型</th>
              <th>厂商</th>
              <th>目录状态</th>
              <th>渠道</th>
              <th>实例</th>
              <th>Worker 样本</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="m in rows"
              :key="m.id"
              class="clickable"
              @click="router.push(resourceLink('models', undefined, m.id))"
            >
              <td>
                <router-link
                  :to="resourceLink('models', undefined, m.id)"
                  @click.stop
                  >{{ m.id }}</router-link
                >
              </td>
              <td data-label="厂商">{{ m.catalog?.modelProvider ?? "—" }}</td>
              <td data-label="目录状态">
                <span class="llm-badge" :class="{ primary: m.catalog }">{{
                  m.catalog ? "已上架" : "未上架"
                }}</span>
              </td>
              <td data-label="渠道">{{ m.channels.size || "—" }}</td>
              <td data-label="实例">{{ m.instances.length || "—" }}</td>
              <td data-label="样本">{{ m.samples || "—" }}</td>
            </tr>
          </tbody>
        </table>
        <table v-else class="resource-table">
          <thead>
            <tr>
              <th>{{ tab === "hosts" ? "Host" : "API 渠道" }}</th>
              <th v-if="tab === 'channels'">Host</th>
              <th>执行来源</th>
              <th v-if="tab === 'hosts'">API 渠道</th>
              <th>关联模型</th>
              <th>实例</th>
              <th>Worker 样本</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="g in groups"
              :key="coordinate(g.host, g.id)"
              class="clickable"
              @click="router.push(resourceLink(tab, g.host, g.id))"
            >
              <td>
                <router-link :to="resourceLink(tab, g.host, g.id)" @click.stop>{{
                  g.id
                }}</router-link>
              </td>
              <td v-if="tab === 'channels'" data-label="Host">{{ g.host }}</td>
              <td data-label="来源">{{ sourceLabel(g) }}</td>
              <td v-if="tab === 'hosts'" data-label="渠道">{{ g.channels.size }}</td>
              <td data-label="关联模型">{{ g.models.size }}</td>
              <td data-label="实例">{{ g.instances.length }}</td>
              <td data-label="样本">{{ g.samples }}</td>
            </tr>
          </tbody>
        </table>
        <p v-if="!(tab === 'models' ? rows : groups).length" class="llm-empty">
          当前范围没有匹配的资源
        </p>
      </section>
    </template>
    <footer v-if="data.sample && tab !== 'instances'" class="sample-note">
      {{ demo ? "演示数据" : "资源数量按当前样本统计" }} · Worker 样本
      {{ data.sample.returnedCount }} / {{ data.sample.sampleLimit }}
      <span v-if="data.sample.sampledCount >= data.sample.sampleLimit">
        · 已达采样上限</span
      >
      <span v-if="data.sample.unreadableCount">
        · {{ data.sample.unreadableCount }} 条不可读</span
      >
      <span v-if="inv.unassigned"> · {{ inv.unassigned }} 条缺少实例身份</span>
      · 样本不代表配置容量或上游健康
    </footer>
    <ResourceDetail
      v-if="focus && !edit"
      :key="route.fullPath"
      :selected="focus"
      :tab="tab"
      :data="data"
      :inventory="inv"
      :manager="manager"
      @edit="edit = $event"
    />
    <component
      :is="Editor"
      v-if="manager && edit && Editor"
      :edit="edit"
      @close="edit = undefined"
    />
  </template>
</template>
