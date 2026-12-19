<script setup lang="ts">
import { capacity, origin } from "../supply/summary";
import type { Directory, Reference } from "../supply/definitions";
import { demoKey } from "../preview/key";
import { states, type Management, type EditSupply } from "../supply/managed";
import { computed, inject } from "vue";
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
  directory?: Directory;
  selected: ProviderView | Group | Supply;
  tab: Tab;
  inventory: Inventory;
  data: Observation;
  manager: boolean;
  managed?: Management;
  configure: boolean;
}>();
const demo = inject(demoKey, null);
defineEmits<{
  reference: [Reference];
  manage: [EditSupply];
  supply: [string];
  edit: [Edit];
  configure: [string, string?];
  forget: [string];
}>();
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
const local = computed(() =>
  props.managed?.available &&
  "host" in props.selected &&
  props.selected.host === props.managed.hostKey
    ? props.managed
    : undefined
);
const live = computed(() =>
  p.value && local.value && Object.hasOwn(local.value.providers, p.value.id)
    ? local.value.providers[p.value.id]
    : undefined
);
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
const snapshot = computed(() =>
  "host" in props.selected ? props.inventory.byHost.get(props.selected.host) : undefined
);
const mismatches = computed(() =>
  related.value.flatMap((r) =>
    r.workers.filter((w) => props.inventory.differences.has(w.workerId))
  )
);
function declaredCount(model: string) {
  return related.value.filter(
    (i) =>
      group.value?.declared.has(i.key) &&
      props.inventory.declarations.get(i.key)?.models.includes(model)
  ).length;
}
const declaredModels = computed(
  () =>
    new Set(
      related.value.flatMap(
        (p) => props.inventory.declarations.get(p.key)?.models ?? []
      )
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
      <button
        v-if="tab === 'models' && managed?.available"
        class="solid-action"
        @click="$emit('supply', selected.id)"
      >
        添加供给
      </button>
      <div v-if="directory && group" class="detail-actions">
        <template v-if="tab === 'channels' && group.declaration">
          <router-link
            v-if="group.declaration.definitionId"
            :to="
              resourceLink('api-providers', undefined, group.declaration.definitionId)
            "
            >{{ group.declaration.definitionId }} · 已采用 v{{
              group.declaration.definitionRevision
            }}
            / 当前
            {{
              directory.apiProviders[group.declaration.definitionId]
                ?.definitionRevision ?? "未知"
            }}</router-link
          >
          <button
            class="llm-button"
            @click="$emit('reference', { host: group.host, local: group.id })"
          >
            {{ group.declaration.definitionId ? "查看差异与采用" : "关联全局渠道" }}
          </button>
        </template>
        <button
          v-if="tab === 'hosts' && (local || snapshot?.demo)"
          class="llm-button"
          @click="$emit('reference', { host: group.host })"
        >
          引用全局渠道
        </button>
      </div>
      <router-link
        v-if="directory && supply && Object.hasOwn(directory.actualModels, supply.id)"
        :to="resourceLink('actual-models', undefined, supply.id)"
        >查看实际模型定义</router-link
      >
      <section v-if="local && live && p" class="management">
        <h3>在线管理 · {{ states[live.state] }}</h3>
        <dl class="detail-facts">
          <dt>上游地址</dt>
          <dd>
            <code>{{ local.apiProviders[live.apiProvider].endpoint }}</code>
          </dd>
          <dt>执行路由 / 在途</dt>
          <dd>{{ live.installedWorkers }} / {{ live.activeExecutions }}</dd>
          <dt>模型映射</dt>
          <dd>
            <div v-for="m in live.models" :key="m">
              {{ m }} → {{ local.apiProviders[live.apiProvider].modelMapping[m] }}
            </div>
          </dd>
        </dl>
        <p v-if="live.state === 'failed'" class="llm-warning">
          已保存，安装失败。请核对 Worker 绑定及存储后重试或停用。
        </p>
        <p v-if="live.state === 'draining'">
          已停止接收，待在途执行和终态提交退出后可维护。
        </p>
        <div
          v-if="
            !live.verifying && live.state !== 'draining' && live.state !== 'enabling'
          "
          class="detail-actions"
        >
          <button
            v-if="!live.enabled"
            class="llm-button"
            @click="$emit('manage', { action: 'verify', id: p.id })"
          >
            验证上游
          </button>
          <button
            v-if="!live.enabled || live.state === 'failed'"
            class="solid-action"
            @click="$emit('manage', { action: 'enable', id: p.id })"
          >
            {{ live.enabled ? "重试安装" : "启用实例" }}
          </button>
          <button
            v-if="live.state !== 'failed'"
            class="llm-button"
            @click="$emit('manage', { action: 'configure', id: p.id })"
          >
            编辑配置
          </button>
          <button
            v-if="live.state !== 'failed'"
            class="llm-button"
            @click="$emit('manage', { action: 'configure', id: p.id, replace: true })"
          >
            替换 Key
          </button>
          <button
            v-if="live.enabled"
            class="llm-button"
            @click="$emit('manage', { action: 'disable', id: p.id })"
          >
            停用实例
          </button>
        </div>
        <button
          v-if="demo && (live.enabled || live.state === 'draining')"
          class="llm-text"
          @click="demo.simulate(p.id)"
        >
          {{ live.activeExecutions ? "模拟执行完成" : "模拟繁忙" }}
        </button>
      </section>
      <div v-if="local && group" class="detail-actions">
        <button
          v-if="tab === 'hosts'"
          class="llm-button"
          @click="$emit('manage', { action: 'create' })"
        >
          接入 Provider
        </button>
        <template v-if="tab === 'channels' && group.declaration"
          ><code>{{ local.apiProviders[group.id].endpoint }}</code
          ><button
            class="solid-action"
            @click="$emit('manage', { action: 'create', channel: group.id })"
          >
            添加账号
          </button></template
        >
      </div>
      <div v-if="configure && group && !local" class="detail-actions">
        <button
          v-if="tab === 'hosts' || group.declaration"
          class="solid-action"
          @click="
            $emit('configure', group.host, tab === 'channels' ? group.id : undefined)
          "
        >
          {{ tab === "channels" ? "生成新增实例片段" : "生成新增片段" }}
        </button>
        <button
          v-if="tab === 'hosts' && snapshot?.importedAt"
          class="llm-button"
          @click="$emit('forget', group.host)"
        >
          移除对照
        </button>
      </div>
      <template v-if="snapshot">
        <h3>
          {{ origin(snapshot) }} ·
          {{ snapshot.deployment === "remote" ? "独立 Host" : "内置 Host" }}
        </h3>
        <small v-if="!snapshot.demo" :title="snapshot.capturedAt"
          >采集于 {{ new Date(snapshot.capturedAt).toLocaleString() }}</small
        >
        <p v-if="snapshot.importedAt">
          导入于
          {{
            new Date(snapshot.importedAt).toLocaleString()
          }}。离线检查只代表当时的文件，无法确认当前部署、在线状态或凭据有效性。
        </p>
        <p v-if="tab === 'hosts'">声明模型 · {{ [...declaredModels].join("、") }}</p>
        <p v-if="tab === 'hosts'">
          {{ Object.keys(snapshot.apiProviders).length }} 个渠道 ·
          {{ Object.keys(snapshot.providers).length }} 个实例 · 配置并发
          {{ capacity(snapshot) }}
        </p>
      </template>
      <p v-if="configure && p && !instance">当前没有对应声明</p>
      <div v-if="manager && !snapshot?.importedAt && !local" class="detail-actions">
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
        <template v-if="directory?.actualModels[supply.id]?.displayName">
          <dt>模型名称</dt>
          <dd>{{ directory.actualModels[supply.id].displayName }}</dd>
        </template>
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
        <template v-if="configure"
          ><dt>配置供给</dt>
          <dd>
            {{
              supply.declared.size
                ? supply.declared.size + " 个实例 · 共享容量 " + supply.budget
                : "当前声明中未见实例"
            }}
          </dd>
          <dt>支持渠道</dt>
          <dd class="detail-actions">
            <router-link
              v-for="c in supply.supported"
              :key="JSON.stringify([c.host, c.id])"
              :to="resourceLink('channels', c.host, c.id)"
              >{{ c.host }} / {{ c.id
              }}<template v-if="c.declaration">
                → {{ c.declaration.modelMapping[supply.id] }}</template
              ></router-link
            >{{ supply.supported.length ? "" : "—" }}
          </dd></template
        >
        <dt>Worker 样本</dt>
        <dd>{{ !data.sample ? "未观测" : supply.samples || "未观测到供给" }}</dd>
      </dl>
      <section v-if="supply && configure">
        <h3>配置供给 · 实例共享预算</h3>
        <p class="llm-muted">
          同一实际模型的供给可能共同参与调度。使用条件不同的资源应分开登记。
        </p>
        <template v-for="r in related" :key="r.key"
          ><div v-if="supply.declared.has(r.key)" class="link-row">
            <router-link :to="resourceLink('instances', r.host, r.id)"
              >{{ r.host }} / {{ r.id }}</router-link
            >
            <small
              >{{ origin(inventory.byHost.get(r.host)!) }} ·
              {{ inventory.declarations.get(r.key)?.maxParallel }} 份</small
            >
          </div></template
        >
        <p class="llm-muted">
          配置和连接无法证明候选库存覆盖。绑定超时请先检查调度观测，再按 Message ID
          核对实际调用与上游响应。
        </p>
      </section>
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
          <dd>{{ instance.maxParallel }} · 全部模型共享</dd>
          <dt>声明渠道</dt>
          <dd>
            <router-link
              v-if="instance.apiProvider"
              :to="resourceLink('channels', p.host, instance.apiProvider)"
              >{{ instance.apiProvider }}</router-link
            ><template v-else>内联 · 同名映射 · {{ instance.authentication }}</template>
          </dd>
          <dt>声明使用类型</dt>
          <dd>{{ usageTypeLabel(instance.usageType ?? undefined) }}</dd>
          <dt>声明模型</dt>
          <dd>{{ instance.models.join("、") }}</dd>
          <dt>凭据状态</dt>
          <dd>{{ instance.credentialConfigured ? "检查时已配置" : "未配置" }}</dd>
          <dt>核对结果</dt>
          <dd>
            {{
              !p.channels
                ? "未观测到对应身份"
                : mismatches.length
                  ? "观察到差异，请核对下方 Worker"
                  : "已采样渠道、使用类型和模型一致"
            }}{{
              p.channels && instance.maxParallel > p.channels
                ? " · 样本未覆盖全部声明副本"
                : ""
            }}
          </dd></template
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
          <dd>
            {{ group.declaration && snapshot ? origin(snapshot) : "Worker 样本" }}
          </dd>
          <template v-if="group.declaration"
            ><dt>认证方式</dt>
            <dd>{{ group.declaration.authentication }}</dd></template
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
        <h3>完整模型映射</h3>
        <div
          v-for="(name, id) in group.declaration.modelMapping"
          :key="id"
          class="link-row"
        >
          <router-link
            v-if="inventory.models.has(String(id))"
            :to="resourceLink('models', undefined, String(id))"
            >{{ id }}</router-link
          ><span v-else>{{ id }}</span> <ArrowRight /><code>{{ name }}</code
          ><small
            >{{
              declaredCount(String(id))
                ? declaredCount(String(id)) + " 个声明实例"
                : "渠道支持，暂无实例声明"
            }}
          </small>
        </div>
      </section>
      <section v-else-if="supported?.size && (!p || p.channels)">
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
          <small>{{
            item.channels ? item.channels + " 个实例样本" : "未观测到对应身份"
          }}</small>
        </div>
        <p v-if="!related.length" class="llm-muted">当前范围没有关联实例</p>
      </section>
      <section v-if="p || tab === 'hosts' || conflicts || mismatches.length">
        <h3>Worker 明细</h3>
        <template v-for="item in related" :key="item.key">
          <div v-for="w in item.workers" :key="w.workerId" class="worker-row">
            <div>
              <small
                >{{ item.id }} · 副本
                {{ w.workerProperties["llm.replica"] ?? "—" }}</small
              ><code>{{ w.workerId }}</code>
              <small v-if="inventory.differences.has(w.workerId)" class="llm-warning"
                >{{
                  inventory.differences.get(w.workerId)?.join("、")
                }}
                与声明不同</small
              >
              <small v-if="conflicts || inventory.differences.has(w.workerId)"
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
