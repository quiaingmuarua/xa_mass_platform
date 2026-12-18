<script setup lang="ts">
import { computed } from "vue";
import { useRouter } from "vue-router";
import { ElDrawer } from "element-plus";
import { ArrowRight, Plus } from "@element-plus/icons-vue";
import { resourceLink, resourceTabs, type Tab } from "../pages";
import { sourceLabel, type Group, type Supply, type Inventory } from "./inventory";
import type { Edit } from "../preview/edit";
import {
  usageTypeLabel,
  deliverySource,
  type Observation,
  type ProviderView
} from "../shared/observations";
import WorkerState from "../shared/WorkerState.vue";
import CopyValue from "./CopyValue.vue";
const props = defineProps<{
  selected: ProviderView | Group | Supply;
  tab: Tab;
  inventory: Inventory;
  data: Observation;
  manager: boolean;
}>();
defineEmits<{ edit: [Edit] }>();
const router = useRouter();
const link = computed(() => {
  const item = props.selected;
  const target = resourceLink(
    props.tab,
    "host" in item ? item.host : undefined,
    item.id
  );
  return new URL(router.resolve(target).href, location.origin).href;
});
const p = computed(() => ("workers" in props.selected ? props.selected : undefined));
const instance = computed(() =>
  p.value ? props.inventory.declarations.get(p.value.key) : undefined
);
const group = computed(() =>
  "sources" in props.selected ? props.selected : undefined
);
const supply = computed(() =>
  !("models" in props.selected) ? props.selected : undefined
);
const model = computed(() => supply.value?.catalog);
const related = computed(() =>
  p.value ? [p.value] : (group.value?.instances ?? supply.value?.instances ?? [])
);
const conflicts = computed(() =>
  related.value.some(
    (r) => r.inconsistent || r.conflict || r.routeConflict || r.source === "来源冲突"
  )
);
const supported = computed(() => p.value?.models ?? group.value?.models);
</script>
<template>
  <ElDrawer
    :model-value="true"
    :title="resourceTabs[tab] + '详情'"
    size="min(610px,100%)"
    class="xa-detail"
    @close="router.replace(resourceLink(tab))"
  >
    <div class="llm">
      <div class="detail-title">
        <h2>{{ selected.id }}</h2>
        <CopyValue label="资源链接" :value="link" />
      </div>
      <div v-if="manager" class="detail-actions">
        <button
          v-if="p"
          class="llm-button"
          @click="$emit('edit', { type: 'instances', host: p.host, id: p.id })"
        >
          编辑实例
        </button>
        <button
          v-if="supply"
          class="llm-button"
          @click="$emit('edit', { type: 'models', id: supply.id })"
        >
          {{ model ? "编辑目录与下架" : "上架模型" }}
        </button>
        <button
          v-if="tab === 'channels' && group"
          class="llm-button"
          @click="$emit('edit', { type: 'channels', host: group.host, id: group.id })"
        >
          编辑渠道
        </button>
        <button
          v-if="tab === 'hosts' && group"
          class="llm-button"
          @click="$emit('edit', { type: 'channels', host: group.host })"
        >
          <Plus />新增渠道
        </button>
        <button
          v-if="group"
          class="llm-button"
          @click="
            $emit('edit', {
              type: 'instances',
              host: group.host,
              channel: tab === 'channels' ? group.id : undefined
            })
          "
        >
          <Plus />新增实例
        </button>
      </div>
      <p v-if="conflicts" class="llm-warning">
        副本声明不一致，请对照下方 Worker 核对配置。
      </p>
      <dl v-if="supply" class="detail-facts">
        <dt>目录状态</dt>
        <dd>{{ model ? "已上架" : "未上架" }}</dd>
        <template v-if="model">
          <dt>模型厂商</dt>
          <dd>{{ model.modelProvider ?? "—" }}</dd>
          <dt>客户端别名</dt>
          <dd>{{ model.aliases?.join("、") || "—" }}</dd>
          <dt>用途</dt>
          <dd>{{ model.codingOnly ? "仅编码" : "通用 Messages" }}</dd>
          <dt>本人权限</dt>
          <dd>{{ model.allowed ? "已授权" : "未授权" }}</dd>
          <dt>关联页面</dt>
          <dd class="detail-actions">
            <router-link :to="{ path: '/llm/scheduling', query: { model: supply.id } }"
              >调度观测</router-link
            >
            <router-link
              v-if="model.allowed"
              :to="{ path: '/llm/usage', query: { model: supply.id } }"
              >本人调用</router-link
            >
            <router-link
              v-if="model.allowed"
              :to="{ path: '/llm/', query: { model: supply.id } }"
              >模型详情</router-link
            >
          </dd>
        </template>
        <dt>Worker 样本</dt>
        <dd>{{ !data.sample ? "未观测" : supply.samples || "未观测到供给" }}</dd>
      </dl>
      <dl v-if="p" class="detail-facts">
        <dt>Host</dt>
        <dd>
          <router-link :to="resourceLink('hosts', p.host)">{{ p.host }}</router-link>
        </dd>
        <dt>API 渠道</dt>
        <dd>
          <router-link
            v-if="p.apiProvider"
            :to="resourceLink('channels', p.host, p.apiProvider)"
            >{{ p.apiProvider }}</router-link
          ><span v-else>{{ p.routeConflict ? "声明冲突" : "内联配置或渠道未知" }}</span>
        </dd>
        <dt>使用类型</dt>
        <dd>{{ usageTypeLabel(p.usageType) }}</dd>
        <dt>执行来源</dt>
        <dd>{{ p.source }}</dd>
        <template v-if="instance"
          ><dt>配置并发</dt>
          <dd>{{ instance.count }} · 全部模型共享</dd>
          <dt>演示凭据</dt>
          <dd>{{ instance.credential }}</dd></template
        >
        <dt>Worker 样本</dt>
        <dd>{{ p.channels }}</dd>
        <dt>远程已连接</dt>
        <dd>{{ p.source === "内置" ? "不适用" : (p.connected ?? "未观测") }}</dd>
        <dt>已暂停 / 恢复中</dt>
        <dd>{{ p.paused ?? "—" }} / {{ p.recovering ?? "—" }}</dd>
      </dl>
      <dl v-if="group" class="detail-facts">
        <template v-if="tab === 'channels'">
          <dt>所属 Host</dt>
          <dd>
            <router-link :to="resourceLink('hosts', group.host)">{{
              group.host
            }}</router-link>
          </dd>
          <dt>协议</dt>
          <dd>Anthropic Messages</dd>
          <dt>数据来源</dt>
          <dd>{{ group.declaration ? "演示配置" : "Worker 样本" }}</dd>
          <template v-if="group.declaration"
            ><dt>Endpoint</dt>
            <dd>{{ group.declaration.endpoint }}</dd>
            <dt>认证方式</dt>
            <dd>{{ group.declaration.auth }}</dd></template
          >
        </template>
        <dt>执行来源</dt>
        <dd>{{ sourceLabel(group) }}</dd>
        <dt>Worker 样本</dt>
        <dd>{{ group.samples }}</dd>
        <template v-if="tab === 'hosts'"
          ><dt>API 渠道</dt>
          <dd class="detail-actions">
            <router-link
              v-for="name in group.channels"
              :key="name"
              :to="resourceLink('channels', group.host, name)"
              >{{ name }}</router-link
            ><span v-if="!group.channels.size">未观测</span>
          </dd></template
        >
      </dl>
      <section v-if="group?.declaration">
        <h3>模型映射 · 演示配置</h3>
        <div v-for="(name, id) in group.declaration.mapping" :key="id" class="link-row">
          <router-link
            v-if="inventory.models.has(String(id))"
            :to="resourceLink('models', undefined, String(id))"
            >{{ id }}</router-link
          ><span v-else>{{ id }}</span> <ArrowRight /><code>{{ name }}</code
          ><small
            >{{ related.filter((i) => i.models.has(String(id))).length }} 个实例</small
          >
        </div>
      </section>
      <section v-else-if="supported">
        <h3>已观测模型</h3>
        <div class="detail-actions">
          <router-link
            v-for="id in supported"
            :key="id"
            :to="resourceLink('models', undefined, id)"
            >{{ id }}</router-link
          >
        </div>
      </section>
      <section v-if="!p">
        <h3>关联实例 · {{ related.length }}</h3>
        <div v-for="item in related" :key="item.key" class="link-row">
          <router-link :to="resourceLink('instances', item.host, item.id)"
            >{{ item.host }} / {{ item.id }}</router-link
          >
          <router-link
            v-if="item.apiProvider"
            :to="resourceLink('channels', item.host, item.apiProvider)"
            >{{ item.apiProvider }}</router-link
          >
          <small>{{ item.channels }} 个样本</small>
        </div>
        <p v-if="!related.length" class="llm-muted">当前范围没有关联实例</p>
      </section>
      <section v-if="p || tab === 'hosts' || conflicts">
        <h3>Worker 明细</h3>
        <template v-for="item in related" :key="item.key">
          <div v-for="w in item.workers" :key="w.workerId" class="worker-row">
            <div>
              <small
                >{{ item.id }} · 副本
                {{ w.workerProperties["llm.replica"] ?? "—" }}</small
              ><code>{{ w.workerId }}</code>
              <small v-if="conflicts"
                >{{ w.workerProperties["llm.apiProvider"] ?? "—" }} ·
                {{ w.workerProperties["llm.usageType"] ?? "—" }} ·
                {{ w.workerProperties["chat.models"] }}</small
              >
            </div>
            <WorkerState :data="data" :worker-id="w.workerId" axis="scheduling" />
            <WorkerState
              v-if="deliverySource(w) === '远程'"
              :data="data"
              :worker-id="w.workerId"
              axis="network"
            /><small v-else>{{
              deliverySource(w) === "内置" ? "本地执行" : "来源未知"
            }}</small>
          </div>
        </template>
      </section>
    </div>
  </ElDrawer>
</template>
