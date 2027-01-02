<script setup lang="ts">
import { mappings, nativeName } from "../supply/summary";
import AccountTargets from "../supply/AccountTargets.vue";
import OwnerSamples from "./OwnerSamples.vue";
import { authenticationLabel, capacity, origin } from "../supply/summary";
import type { Directory, Reference } from "../supply/definitions";
import { demoKey } from "../preview/key";
import {
  states,
  accountScope,
  accountTargets,
  canRemoveAccount,
  SupplyFailure,
  modeLabel,
  presetLabel,
  quotaPreset,
  type Management,
  type EditSupply
} from "../supply/managed";
import { computed, inject, onBeforeUnmount, ref } from "vue";
import { useWorkspaceApi } from "../shared/api";
import { historySchema } from "../usage/history";
import { useRouter } from "vue-router";
import { ElDrawer } from "element-plus";
import { ArrowRight } from "@element-plus/icons-vue";
import { resourceLink, resourceTabs, type Tab } from "../pages";
import { sourceLabel, type Group, type Supply, type Inventory } from "./inventory";
import type { Edit } from "../preview/edit";
import {
  usageTypeLabel,
  type Observation,
  type ProviderView
} from "../shared/observations";

import InstanceCooldown from "../supply/InstanceCooldown.vue";
import CopyValue from "../shared/CopyValue.vue";
const props = defineProps<{
  directory?: Directory;
  selected: ProviderView | Group | Supply;
  tab: Tab;
  inventory: Inventory;
  data: Observation;
  base: string;
  manager: boolean;
  returnTab: "models" | "instances" | "hosts";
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
// One explicit, bounded read of persisted receipts for this Host/instance.
const { request } = useWorkspaceApi();
const checkingReceipt = ref(false),
  receipt = ref("");
const controller = new AbortController();
onBeforeUnmount(() => controller.abort());
async function lastSuccess() {
  const account = p.value;
  if (!account || !props.configure || checkingReceipt.value) return;
  checkingReceipt.value = true;
  receipt.value = "";
  const args = new URLSearchParams({
    scope: "global",
    host: account.host,
    instance: account.id,
    outcome: "completed",
    period: "7d",
    limit: "1"
  });
  try {
    const page = historySchema.parse(
      await request(props.base, controller.signal, "/usage/history?" + args)
    );
    const call = page.rows[0]?.call;
    if (controller.signal.aborted || p.value?.key !== account.key) return;
    receipt.value =
      call?.provider === account.host + "/" + account.id &&
      call.outcome === "completed" &&
      call.receiptVerified &&
      call.terminalWritten &&
      !call.writeFailed
        ? [
            new Date(call.finishedAt).toLocaleString(),
            call.model,
            call.entrypoint,
            "回执通过"
          ].join(" · ")
        : "当前记录未观察到可核验的成功交付";
    if (page.gap || page.scanLimited) receipt.value += " · 仅覆盖已读取的记录";
  } catch {
    if (!controller.signal.aborted) receipt.value = "读取失败，请核对权限与用量存储。";
  } finally {
    checkingReceipt.value = false;
  }
}
const activeRoute = computed(
  () => live.value && local.value?.apiProviders[live.value.apiProvider]
);
const activeDefinition = computed(() => {
  const id = activeRoute.value?.definitionId;
  return id ? props.directory?.apiProviders[id] : undefined;
});
const instance = computed(() =>
  p.value ? props.inventory.declarations.get(p.value.key) : undefined
);
const group = computed(() =>
  "sources" in props.selected ? props.selected : undefined
);
const supply = computed(() =>
  !("models" in props.selected) ? props.selected : undefined
);
const channelPreset = computed(() =>
  props.tab === "channels" && group.value && local.value
    ? quotaPreset(local.value, local.value.apiProviders[group.value.id])
    : undefined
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
const ownerReview = computed(() =>
  p.value ? props.inventory.ownerReviews.get(p.value.key) : undefined
);
const snapshot = computed(() =>
  "host" in props.selected ? props.inventory.byHost.get(props.selected.host) : undefined
);
const mismatches = computed(() =>
  [
    ...new Set(
      related.value.flatMap((r) =>
        r.workers.flatMap((w) => props.inventory.differences.get(w.workerId) ?? [])
      )
    )
  ].map((reason) =>
    reason.startsWith("副本序号超出")
      ? "注册范围超过声明并发，可能存在历史注册"
      : reason
  )
);
const accountChannel = computed(() =>
  instance.value ? instance.value.apiProvider : p.value?.apiProvider
);
function declaredCount(model: string, protocol: string) {
  return related.value.filter((i) => {
    const declaration = props.inventory.declarations.get(i.key);
    if (!group.value?.declared.has(i.key) || !declaration) return false;
    if (!group.value.declaration?.protocols) return declaration.models.includes(model);
    return Object.entries(declaration.modelsByProtocol ?? {}).some(
      ([name, ids]) => name === protocol && ids.includes(model)
    );
  }).length;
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
    @close="router.replace(resourceLink(returnTab))"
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
      <p v-if="channelPreset">
        {{ presetLabel[channelPreset] }} ·
        {{
          channelPreset === "magpie" || local?.officialEnabled
            ? "可在实例中设置"
            : "部署未授权"
        }}
      </p>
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
            v-if="directory && (!group.declaration.protocols || local)"
            class="llm-button"
            @click="$emit('reference', { host: group.host, local: group.id })"
          >
            {{
              !local
                ? "生成渠道配置片段"
                : group.declaration.definitionId
                  ? "查看差异与采用"
                  : "关联全局渠道"
            }}
          </button>
          <button
            v-if="
              local &&
              Object.hasOwn(local.apiProviders, group.id) &&
              !Object.values(local.providers).some((p) => p.apiProvider === group?.id)
            "
            class="llm-button"
            @click="$emit('manage', { action: 'remove-channel', id: group.id })"
          >
            删除空渠道
          </button>
        </template>
        <button
          v-if="tab === 'hosts' && local"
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
      <InstanceCooldown
        v-if="
          p && !conflicts && (p.source === '内置' || p.source === '远程' || snapshot)
        "
        :id="p.id"
        :base="base"
        :host="p.host"
        :built-in="
          p.channels ? p.source === '内置' : snapshot?.deployment === 'built-in'
        "
        :manager="configure"
      />
      <section v-if="local && live && p" class="management">
        <h3>在线管理 · {{ states[live.state] }}</h3>
        <dl class="detail-facts">
          <dt>生效渠道</dt>
          <dd>
            <router-link :to="resourceLink('channels', p.host, live.apiProvider)">{{
              activeDefinition?.displayName || live.apiProvider
            }}</router-link>
            <template v-if="activeRoute?.definitionId">
              · 已采用 v{{ activeRoute.definitionRevision }}
              <span
                v-if="
                  activeDefinition &&
                  activeDefinition.definitionRevision !== activeRoute.definitionRevision
                "
                class="llm-warning"
              >
                · 当前全局 v{{
                  activeDefinition.definitionRevision
                }}，查看渠道差异</span
              >
            </template>
            <template v-else> · 仅本机</template>
          </dd>
          <dt>实际目标</dt>
          <dd v-if="activeRoute">
            <AccountTargets
              :targets="accountTargets(activeRoute, accountScope(activeRoute, live))"
              compact
            />
          </dd>
          <dd v-else>未取得本机配置</dd>
          <dt>在途请求</dt>
          <dd>{{ live.activeExecutions }}</dd>
          <template v-if="live.video">
            <dt>视频业务</dt>
            <dd>
              {{
                !live.enabled ? "已停用" : live.video.stopped ? "已停止接单" : "接单中"
              }}
              · 排队 {{ live.video.queued }} · 生成中 {{ live.video.running }} · 待核对
              {{ live.video.uncertain }}
              <small v-if="live.video.largestBatch"
                >本次运行单批最多确认 {{ live.video.largestBatch }} 个任务</small
              >
              <small v-if="live.video.ignoredResults" class="llm-warning">
                本次运行忽略
                {{ live.video.ignoredResults }}
                条无效、重复或未请求的结果，请核对上游任务查询。
              </small>
              <small v-if="live.video.checkedAt"
                >最近查询 {{ new Date(live.video.checkedAt).toLocaleString() }}</small
              >
            </dd>
          </template>
          <dt>模型映射</dt>
          <dd>
            <template v-if="live.modelsByProtocol && activeRoute?.protocols">
              <div v-for="(ids, name) in live.modelsByProtocol" :key="name">
                <b>{{ nativeName(String(name)) }}</b>
                <div v-for="m in ids" :key="m">
                  {{ m }} →
                  {{ activeRoute.protocols[name]?.modelMapping[m] }}
                </div>
              </div>
              <small>以上型号共享 {{ live.maxParallel }} 并发</small>
            </template>
            <div v-for="m in live.models" v-else :key="m">
              {{ m }} →
              {{ local.apiProviders[live.apiProvider].modelMapping[m] }}
            </div>
          </dd>
        </dl>
        <p
          v-if="!live.video && quotaPreset(local, local.apiProviders[live.apiProvider])"
        >
          {{ presetLabel[quotaPreset(local, local.apiProviders[live.apiProvider])!] }}
          ·
          {{
            quotaPreset(local, local.apiProviders[live.apiProvider]) === "magpie" ||
            local.officialEnabled
              ? modeLabel[live.quota?.mode ?? "off"]
              : "部署未授权"
          }}
        </p>
        <p v-if="live.restriction" class="llm-warning">
          {{ live.enabled ? "已保存启用设置，当前未接单。" : "已停用。"
          }}{{ new SupplyFailure(live.restriction).message }}
        </p>
        <p v-else-if="live.state === 'failed'" class="llm-warning">
          已保存，安装失败。请核对运行配置后重试或停用。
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
            v-if="
              !live.video &&
              ((local.officialEnabled &&
                quotaPreset(local, local.apiProviders[live.apiProvider])) ||
                quotaPreset(local, local.apiProviders[live.apiProvider]) === 'magpie' ||
                live.quota?.source === 'magpie')
            "
            class="llm-button"
            @click="
              $emit('manage', {
                action: 'configure',
                id: p.id,
                quotaOnly: true
              })
            "
          >
            额度设置
          </button>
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
            {{
              live.video
                ? "接单与并发"
                : local.requireQualifiedChannels
                  ? "调整并发"
                  : "编辑配置"
            }}
          </button>
          <button
            v-if="live.state !== 'failed' && live.credentialConfigured && !live.video"
            class="llm-button"
            @click="$emit('manage', { action: 'configure', id: p.id, replace: true })"
          >
            替换 Key
          </button>
          <button
            v-if="
              !live.enabled &&
              !live.video &&
              local.requireQualifiedChannels &&
              activeRoute?.protocols
            "
            class="llm-button"
            @click="$emit('manage', { action: 'configure', scopeOnly: true, id: p.id })"
          >
            调整协议与型号
          </button>
          <button
            v-if="local.requireQualifiedChannels"
            class="llm-button"
            @click="
              $emit('manage', {
                action: 'create',
                channel: live.apiProvider,
                predecessor: p.id
              })
            "
          >
            创建替代账号
          </button>
          <button
            v-if="local.requireQualifiedChannels && canRemoveAccount(live)"
            class="llm-button"
            @click="$emit('manage', { action: 'retire', id: p.id })"
          >
            删除账号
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
          添加账号
        </button>
        <template v-if="tab === 'channels' && group.declaration"
          ><code>{{ group.id }}</code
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
          v-if="tab === 'hosts' || (group.declaration && !group.declaration.protocols)"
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
      <button
        v-if="manager && supply"
        class="llm-button"
        @click="$emit('edit', { type: 'models', id: supply.id })"
      >
        {{ model ? "编辑目录" : "登记模型" }}
      </button>
      <p v-if="conflicts" class="llm-warning">
        实例属性不一致，请核对渠道、使用类型和模型范围。
      </p>
      <dl v-if="supply" class="detail-facts">
        <template v-if="directory?.actualModels[supply.id]?.displayName">
          <dt>模型名称</dt>
          <dd>{{ directory.actualModels[supply.id].displayName }}</dd>
        </template>
        <dt>目录状态</dt>
        <dd>{{ model ? "已登记" : "未登记" }}</dd>
        <template v-if="model">
          <dt>模型厂商</dt>
          <dd>{{ model.modelProvider ?? "—" }}</dd>
          <dt>客户端别名</dt>
          <dd>{{ model.aliases?.join("、") || "—" }}</dd>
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
              }}<template v-if="c.declaration?.protocols">
                <small
                  v-for="row in mappings(c.declaration).filter(
                    (r) => r.id === supply!.id
                  )"
                  :key="row.protocol"
                >
                  {{ nativeName(row.protocol) }} → {{ row.upstream }}
                </small> </template
              ><template v-else-if="c.declaration">
                → {{ c.declaration.modelMapping[supply.id] }}</template
              ></router-link
            >{{ supply.supported.length ? "" : "—" }}
          </dd></template
        >
        <dt>Worker 样本</dt>
        <dd>
          {{ !data.sample ? "未观测" : supply.samples || "未观测到供给" }}
        </dd>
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
      <p v-if="!supply && mismatches.length" class="llm-warning">
        声明与观察存在差异 · {{ mismatches.join("、") }}
      </p>
      <section v-if="ownerReview">
        <h3>
          {{ ownerReview.conflict ? "同名资源的供给归属冲突" : "部分样本归属未知" }}
        </h3>
        <p class="llm-muted">以下样本未与实例声明关联。</p>
        <OwnerSamples :workers="ownerReview.workers" :data="data" />
      </section>
      <OwnerSamples v-if="p?.workers.length" :workers="p.workers" :data="data" />
      <dl v-if="p" class="detail-facts">
        <template v-if="configure && !live?.video">
          <dt>最近成功</dt>
          <dd>
            <button
              type="button"
              class="llm-text"
              :disabled="checkingReceipt"
              @click="lastSuccess"
            >
              {{ checkingReceipt ? "正在读取…" : "核对近 7 天" }}
            </button>
            <small v-if="receipt" role="status">{{ receipt }}</small>
          </dd>
        </template>
        <dt>Host</dt>
        <dd>
          <router-link :to="resourceLink('hosts', p.host)">{{ p.host }}</router-link>
        </dd>
        <dt>API 渠道</dt>
        <dd>
          <router-link
            v-if="accountChannel"
            :to="resourceLink('channels', p.host, accountChannel)"
            >{{ accountChannel }}</router-link
          ><span v-else>{{
            instance
              ? "内联 · 同名映射 · " + authenticationLabel(instance.authentication)
              : p.routeConflict
                ? "声明冲突"
                : "内联配置或渠道未知"
          }}</span>
          <small
            v-if="
              instance &&
              p.channels &&
              (p.apiProvider ?? null) !== (instance.apiProvider ?? null)
            "
          >
            · 观测值 {{ p.apiProvider ?? "未知" }}</small
          >
        </dd>
        <dt>使用类型</dt>
        <dd>
          {{
            usageTypeLabel(instance ? (instance.usageType ?? undefined) : p.usageType)
          }}
          <small
            v-if="
              instance &&
              p.channels &&
              (p.usageType ?? null) !== (instance.usageType ?? null)
            "
          >
            · 观测值 {{ usageTypeLabel(p.usageType) }}</small
          >
        </dd>
        <dt>执行来源</dt>
        <dd>
          {{
            p.channels
              ? p.source
              : snapshot?.deployment === "remote"
                ? "远程声明"
                : "内置声明"
          }}
        </dd>
        <template v-if="instance"
          ><dt>配置并发</dt>
          <dd>{{ instance.maxParallel }} · 全部模型共享</dd>
          <dt>声明模型</dt>
          <dd class="detail-actions">
            <router-link
              v-for="modelId in instance.models"
              :key="modelId"
              :to="resourceLink('models', undefined, modelId)"
              >{{ modelId }}</router-link
            >
          </dd>
          <dt>凭据状态</dt>
          <dd>
            {{ instance.credentialConfigured ? "检查时已配置" : "未配置" }}
          </dd>
          <dt>核对结果</dt>
          <dd>
            {{
              ownerReview
                ? "未确认归属的样本已单独列出"
                : !p.channels
                  ? "仅有声明，当前未观测到实例"
                  : conflicts || mismatches.length
                    ? "需要核对"
                    : instance.maxParallel > p.channels
                      ? "已观测属性相符，覆盖不完整"
                      : "已观测的渠道、使用类型和模型相符"
            }}
          </dd>
        </template>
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
            {{ group.declaration && snapshot ? origin(snapshot) : "运行观察" }}
          </dd>
          <template v-if="group.declaration"
            ><dt>认证方式</dt>
            <dd>
              <template v-if="group.declaration.protocols">
                <small
                  v-for="[name, target] in Object.entries(group.declaration.protocols)"
                  :key="name"
                >
                  {{ nativeName(name) }} ·
                  {{ authenticationLabel(target.authentication) }}
                </small>
              </template>
              <template v-else>{{
                authenticationLabel(group.declaration.authentication)
              }}</template>
            </dd></template
          >
        </template>
        <dt>执行来源</dt>
        <dd>{{ sourceLabel(group) }}</dd>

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
          v-for="{ id, upstream: name, protocol } in mappings(group.declaration)"
          :key="protocol + id"
          class="link-row"
        >
          <router-link
            v-if="inventory.models.has(String(id))"
            :to="resourceLink('models', undefined, String(id))"
            >{{ id }}</router-link
          ><span v-else>{{ id }}</span
          ><small v-if="group.declaration.protocols">{{ nativeName(protocol) }}</small>
          <ArrowRight /><code>{{ name }}</code
          ><small
            >{{
              declaredCount(String(id), protocol)
                ? declaredCount(String(id), protocol) + " 个声明实例"
                : "渠道支持，暂无实例声明"
            }}
          </small>
        </div>
      </section>
      <section
        v-else-if="
          supported?.size &&
          (!p ||
            (p.channels && (!instance || conflicts || mismatches.includes('模型'))))
        "
      >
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
            inventory.declarations.has(item.key)
              ? "共享并发 " + inventory.declarations.get(item.key)!.maxParallel
              : "仅有观察"
          }}</small>
        </div>
        <p v-if="!related.length" class="llm-muted">当前范围没有关联实例</p>
      </section>
    </div>
  </ElDrawer>
</template>
