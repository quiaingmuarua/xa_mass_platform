<script setup lang="ts">
import { computed, ref } from "vue";
import { useRouter } from "vue-router";
import {
  ArrowRight,
  Box,
  Collection,
  Connection,
  Monitor,
  Plus,
  Search
} from "@element-plus/icons-vue";
import { resourceLink, type Tab } from "../pages";
import type { Observation } from "../shared/observations";
import type { Directory } from "../supply/definitions";
import type { Management } from "../supply/managed";
import { capacity } from "../supply/summary";
import { needsReview, sourceLabel, type Inventory } from "./inventory";
import type { ManagedTotals } from "./useResourceData";

const props = defineProps<{
  tab: "overview" | "models";
  data: Observation;
  inventory: Inventory;
  directory?: Directory;
  managed?: Management;
  totals: ManagedTotals;
  canConfigure: boolean;
  manager: boolean;
}>();

const emit = defineEmits<{
  editModels: [];
}>();

const router = useRouter();
const search = ref("");
const filter = ref("全部");

function match(values: string[]) {
  return values.some((v) =>
    v.toLowerCase().includes(search.value.trim().toLowerCase())
  );
}

const rows = computed(() =>
  [...props.inventory.models.values()].filter(
    (m) =>
      match([m.id, m.catalog?.modelProvider ?? "", ...(m.catalog?.aliases ?? [])]) &&
      (filter.value === "全部" ||
        (filter.value === "已登记" && m.catalog) ||
        (filter.value === "未登记" && !m.catalog) ||
        (filter.value === "未观测到供给" && props.inventory.observed && !m.samples))
  )
);

const stats = computed<{ tab: Tab; label: string; value?: number; icon: typeof Box }[]>(
  () => [
    {
      tab: "models",
      label: "已登记模型",
      value: props.data.config?.models.length,
      icon: Collection
    },
    {
      tab: "hosts",
      label: "样本 Host",
      value: props.data.sample && props.inventory.sampleCounts.hosts,
      icon: Monitor
    },
    {
      tab: "channels",
      label: "样本 Host 渠道",
      value: props.data.sample && props.inventory.sampleCounts.channels,
      icon: Connection
    },
    {
      tab: "instances",
      label: "样本实例",
      value: props.data.sample && props.inventory.sampleCounts.instances,
      icon: Box
    }
  ]
);

const coverage = computed(() =>
  rows.value.filter((m) => m.catalog).sort((a, b) => b.samples - a.samples)
);

const issues = computed(() => {
  const missing = props.inventory.observed
    ? coverage.value.filter((m) => !m.samples)
    : [];
  const conflict = props.inventory.instances.filter((p) =>
    needsReview(props.inventory, p)
  );
  return [
    ...(props.totals.disabled || props.totals.failed
      ? [
          {
            to: resourceLink("instances"),
            text:
              props.managed!.hostKey +
              " · " +
              props.totals.disabled +
              " 个停用，" +
              props.totals.failed +
              " 个排空中或安装失败"
          }
        ]
      : []),
    ...missing.slice(0, 4).map((m) => ({
      to: resourceLink("models", undefined, m.id),
      text: m.id + " · 未观测到供给"
    })),
    ...conflict.slice(0, 4).map((p) => ({
      to: resourceLink("instances", p.host, p.id),
      text: p.host + " / " + p.id + " · 请核对副本和声明"
    }))
  ];
});
</script>
<template>
  <section v-if="tab === 'overview'" class="resource-overview">
    <router-link
      v-if="managed?.available && !totals.instances"
      class="first-supply"
      :to="resourceLink('instances')"
      >在内置 Host {{ managed.hostKey }} 接入第一个服务 →</router-link
    >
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
          <span>已登记模型</span><span>渠道</span><span>实例</span
          ><span>Worker 样本</span>
        </div>
        <router-link
          v-for="m in coverage.slice(0, 12)"
          :key="m.id"
          class="cover-row"
          :to="resourceLink('models', undefined, m.id)"
        >
          <span
            >{{ m.id }}
            <small
              v-if="m.protocolSamples?.has('Responses')"
              class="protocol-samples"
              >{{
                [...m.protocolSamples]
                  .map(([name, count]) => name + " " + count)
                  .join(" · ")
              }}</small
            > </span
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
        <p
          v-if="coverage.some((m) => m.protocolSamples?.has('Responses'))"
          class="llm-foot"
        >
          同一 Worker
          可覆盖多个协议。分项只统计明确声明该能力的样本，不能相加。<router-link
            to="/llm/scheduling"
            >查看 Ready 库存</router-link
          >
        </p>
      </div>
      <div class="overview-side">
        <section class="llm-panel">
          <header class="llm-section"><h2>需要关注</h2></header>
          <router-link
            v-for="issue in issues"
            :key="issue.text"
            :to="issue.to"
            class="issue-row"
            >{{ issue.text }}<ArrowRight
          /></router-link>
          <div v-if="!issues.length" class="issue-row llm-muted">
            {{
              inventory.observed && data.config
                ? "当前样本未发现缺口或冲突"
                : "观测不完整，暂时无法判断覆盖情况"
            }}
          </div>
        </section>

        <section class="llm-panel">
          <header class="llm-section">
            <h2>Host 分布</h2>
            <router-link :to="resourceLink('hosts')">管理服务</router-link>
          </header>
          <router-link
            v-for="g in [...inventory.hosts.values()].slice(0, 6)"
            :key="g.id"
            class="host-row"
            :to="resourceLink('hosts', g.id)"
          >
            <Monitor /><span
              ><b>{{ g.id }}</b
              ><small
                >{{ sourceLabel(g) }} · {{ g.instances.length }} 个实例<template
                  v-if="inventory.byHost.has(g.id)"
                >
                  ·
                  {{ capacity(inventory.byHost.get(g.id)!) }} 配置并发</template
                ></small
              ></span
            ><strong>{{ g.samples }} <small>样本</small></strong>
          </router-link>
          <div v-if="!inventory.hosts.size" class="llm-empty">未观测到 Host</div>
        </section>
      </div>
    </div>
    <div v-if="directory" class="llm-panel definition-totals">
      <b>全局定义</b
      ><router-link :to="resourceLink('actual-models')"
        >厂商 {{ Object.keys(directory.modelProviders).length }} · 实际模型
        {{ Object.keys(directory.actualModels).length }}</router-link
      >
      <router-link :to="resourceLink('api-providers')"
        >API 渠道 {{ Object.keys(directory.apiProviders).length }}</router-link
      >
    </div>
  </section>
  <template v-else>
    <div v-if="manager" class="preview-actions">
      <span>当前为模拟数据，重置演示后恢复初始配置。</span>
      <button class="solid-action" @click="emit('editModels')">
        <Plus />模拟登记模型
      </button>
    </div>
    <section class="llm-panel resource-list">
      <header class="llm-section">
        <div class="gateway-tabs">
          <button
            v-for="name in ['全部', '已登记', '未登记', '未观测到供给']"
            :key="name"
            :aria-pressed="filter === name"
            @click="filter = name"
          >
            {{ name }}
          </button>
        </div>
        <label class="gateway-search"
          ><Search /><input
            v-model="search"
            type="search"
            aria-label="搜索资源"
            placeholder="搜索名称或模型"
        /></label>
      </header>
      <table class="resource-table">
        <thead>
          <tr>
            <th>实际模型</th>
            <th>厂商</th>
            <th>目录状态</th>
            <th v-if="canConfigure">声明实例 / 共享容量</th>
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
              <router-link :to="resourceLink('models', undefined, m.id)" @click.stop>{{
                m.id
              }}</router-link>
            </td>
            <td data-label="厂商">{{ m.catalog?.modelProvider ?? "—" }}</td>
            <td data-label="目录状态">
              <span class="llm-badge" :class="{ primary: m.catalog }">{{
                m.catalog ? "已登记" : "未登记"
              }}</span>
            </td>
            <td v-if="canConfigure" data-label="声明实例 / 共享容量">
              {{ m.declared.size ? m.declared.size + " / " + m.budget : "—" }}
            </td>
            <td data-label="渠道">{{ m.channels.size || "—" }}</td>
            <td data-label="实例">{{ m.instances.length || "—" }}</td>
            <td data-label="样本">{{ m.samples || "—" }}</td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length" class="llm-empty">当前范围没有匹配的资源</p>
    </section>
  </template>
</template>
<style scoped>
.protocol-samples {
  display: block;
  font-weight: 400;
  color: var(--rv-text-secondary);
}
.definition-totals {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 12px 15px;
  color: var(--rv-text-secondary);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.first-supply {
  flex-basis: 100%;
  display: grid;
  gap: 10px;
  background: var(--rv-bg);
  padding: 18px;
  border-radius: 10px;
}
</style>
