<script setup lang="ts">
import { Refresh } from "@element-plus/icons-vue";
import { seedTypeLabel } from "./model";
import type { CheckMappingView } from "./mapping";
import { formatConfigurationDocument } from "./settings";
import { quantity, timestamp } from "./workbench";

defineProps<{
  mapping: CheckMappingView;
  canReadRuntime: boolean;
  bindingsLoading: boolean;
}>();

const emit = defineEmits<{
  refreshBindings: [workerGroupId: string];
}>();

const diffLabels: Record<CheckMappingView["diffStatus"], string> = {
  effective: "已生效",
  added: "新增 · 待重启",
  modified: "已修改 · 待重启"
};

const parameterSourceLabels: Record<CheckMappingView["parameterSource"], string> = {
  check: "项级覆盖（checks.<id>.parameters）",
  typeDefault: "继承类型默认（common.typeDefaults）",
  missing: "缺少参数定义"
};
</script>

<template>
  <section
    class="checks-surface checks-mapping-panel"
    data-testid="app-check-mapping-panel"
    :aria-label="'检查能力映射详情：' + mapping.checkId"
  >
    <header class="checks-mapping-panel__head">
      <div class="checks-mapping-panel__title">
        <h2>{{ mapping.label }}</h2>
        <code class="checks-task-id">{{ mapping.checkId }}</code>
        <span class="checks-diff-pill" :class="'is-' + mapping.diffStatus">
          {{ diffLabels[mapping.diffStatus] }}
        </span>
        <span v-if="mapping.diagnostics.length" class="checks-diag-pill is-warning">
          {{ mapping.diagnostics.length }} 项体检告警
        </span>
        <span
          v-else-if="mapping.bindingsStatus === 'ready'"
          class="checks-diag-pill is-ok"
        >
          宿主绑定已对齐
        </span>
        <span
          v-else-if="mapping.bindingsStatus === 'loading'"
          class="checks-diag-pill is-muted"
        >
          正在读取宿主绑定…
        </span>
        <span
          v-else-if="mapping.bindingsStatus === 'unavailable'"
          class="checks-diag-pill is-muted"
        >
          未接入宿主绑定视图
        </span>
      </div>
      <div class="checks-actions">
        <el-button
          v-if="mapping.bindingsStatus !== 'unavailable'"
          size="small"
          :icon="Refresh"
          :loading="bindingsLoading"
          @click="emit('refreshBindings', mapping.workerGroupId)"
        >
          刷新宿主绑定
        </el-button>
        <router-link
          v-if="canReadRuntime"
          :to="{
            path: '/runtime/workers',
            query: { view: 'bindings', group: mapping.workerGroupId }
          }"
          class="checks-platform-history-link"
        >
          Group 绑定详情 ↗
        </router-link>
      </div>
    </header>

    <p v-if="mapping.bindingsError" class="checks-error" role="alert">
      {{ mapping.bindingsError }}
    </p>

    <ul
      v-if="mapping.diagnostics.length"
      class="checks-mapping-alerts"
      role="status"
      aria-label="配置一致性体检告警"
    >
      <li v-for="(item, index) in mapping.diagnostics" :key="item.code + '-' + index">
        <strong>{{ item.title }}</strong>
        <span>{{ item.detail }}</span>
      </li>
    </ul>

    <div class="checks-mapping-grid">
      <article class="checks-mapping-card">
        <header class="checks-mapping-card__head">
          <h3>1. 业务入口与计费</h3>
          <span class="checks-tier-tag is-tier-a">A · 业务配置</span>
        </header>
        <dl class="checks-mapping-dl">
          <dt>种子格式</dt>
          <dd>{{ seedTypeLabel(mapping.seedType) }}</dd>
          <dt>积分单价</dt>
          <dd>{{ quantity(mapping.unitPrice) }} 积分／种子（启动时预扣）</dd>
          <dt>打包粒度</dt>
          <dd>
            每执行项 {{ quantity(mapping.seedsPerItem) }} 种子
            <template v-if="mapping.maxSeedsPerItem">
              （契约上限 {{ quantity(mapping.maxSeedsPerItem) }}）
            </template>
          </dd>
          <dt>生效状态</dt>
          <dd>{{ diffLabels[mapping.diffStatus] }}</dd>
        </dl>
      </article>

      <article class="checks-mapping-card">
        <header class="checks-mapping-card__head">
          <h3>2. 参数与协议映射</h3>
          <span class="checks-tier-tag is-tier-a">A · 契约映射</span>
        </header>
        <dl class="checks-mapping-dl">
          <dt>契约协议</dt>
          <dd>
            <code>{{ mapping.checkType }}</code>
            <p v-if="mapping.contract?.description" class="checks-hint">
              {{ mapping.contract.description }}
            </p>
          </dd>
          <dt>参数来源</dt>
          <dd>{{ parameterSourceLabels[mapping.parameterSource] }}</dd>
          <dt>生效参数</dt>
          <dd>
            <pre class="checks-json checks-json--compact">{{
              mapping.effectiveParameters !== undefined
                ? formatConfigurationDocument(mapping.effectiveParameters)
                : "未提供"
            }}</pre>
          </dd>
        </dl>
        <details v-if="mapping.contract" class="checks-mapping-examples">
          <summary>协议输入 / 输出映射示例</summary>
          <div class="checks-mapping-examples__grid">
            <div>
              <small class="checks-hint-inline"
                >Seed + parameters → Worker Payload</small
              >
              <pre class="checks-json checks-json--compact">{{
                JSON.stringify(mapping.contract.inputExample, null, 2)
              }}</pre>
            </div>
            <div>
              <small class="checks-hint-inline">Worker Result → 判定 & CSV</small>
              <pre class="checks-json checks-json--compact">{{
                JSON.stringify(mapping.contract.resultExample, null, 2)
              }}</pre>
            </div>
          </div>
        </details>
      </article>

      <article class="checks-mapping-card">
        <header class="checks-mapping-card__head">
          <h3>3. 执行目标绑定</h3>
          <span class="checks-tier-tag is-tier-b">B · 宿主能力</span>
        </header>
        <dl class="checks-mapping-dl">
          <dt>WorkerGroup</dt>
          <dd class="checks-mapping-inline">
            <code>{{ mapping.workerGroupId }}</code>
            <span
              v-if="mapping.groupRegistered === true"
              class="checks-check-flag is-ok"
            >
              已注册
            </span>
            <span
              v-else-if="mapping.groupRegistered === false"
              class="checks-check-flag is-warn"
            >
              未注册
            </span>
          </dd>
          <dt>执行事件</dt>
          <dd class="checks-mapping-inline">
            <code>{{ mapping.eventCode }}</code>
            <span v-if="mapping.eventDeclared === true" class="checks-check-flag is-ok">
              Group 已声明
            </span>
            <span
              v-else-if="mapping.eventDeclared === false"
              class="checks-check-flag is-warn"
            >
              Group 未声明
            </span>
          </dd>
          <dt>宿主快照</dt>
          <dd>
            <template v-if="mapping.bindingsReadAt">
              读取于 {{ timestamp(Date.parse(mapping.bindingsReadAt)) }}
              <template v-if="mapping.groupEventCount !== null">
                · Group 共声明 {{ quantity(mapping.groupEventCount) }} 个事件
              </template>
              <template v-if="mapping.bindingsStale"> · 快照已过期</template>
            </template>
            <template v-else-if="mapping.bindingsStatus === 'loading'">
              正在读取当前进程宿主绑定…
            </template>
            <template v-else>当前视图未加载宿主绑定快照。</template>
          </dd>
        </dl>
      </article>

      <article class="checks-mapping-card">
        <header class="checks-mapping-card__head">
          <h3>4. 调度 Pool 与频控约束</h3>
          <span class="checks-tier-tag is-tier-b">B · 调度筛选</span>
          <span v-if="mapping.fixedWindows.length" class="checks-tier-tag is-tier-c">
            C · 宿主窗口（只读）
          </span>
        </header>
        <dl class="checks-mapping-dl">
          <dt>查询函数</dt>
          <dd class="checks-mapping-inline">
            <code>{{ mapping.selector.summary }}</code>
            <span
              v-if="mapping.selector.enabled === true"
              class="checks-check-flag is-ok"
            >
              {{
                mapping.selector.consumedPool
                  ? "消费 Pool · " + mapping.selector.consumedPool
                  : "独立身份查询"
              }}
            </span>
            <span
              v-else-if="mapping.selector.enabled === false"
              class="checks-check-flag is-warn"
            >
              未在 Group 启用
            </span>
          </dd>
          <dt>补给声明</dt>
          <dd>
            <ul v-if="mapping.refills.length" class="checks-refill-list">
              <li
                v-for="(item, idx) in mapping.refills"
                :key="item.poolName + '-' + idx"
              >
                <code>{{ item.poolName }}</code>
                <span>水位 {{ quantity(item.count) }}</span>
                <span class="checks-hint-inline">{{ item.targetSummary }}</span>
                <span v-if="item.enabled === true" class="checks-check-flag is-ok">
                  已启用
                </span>
                <span
                  v-else-if="item.enabled === false"
                  class="checks-check-flag is-warn"
                >
                  未启用
                </span>
              </li>
            </ul>
            <span v-else class="checks-hint-inline">空供给（[]）</span>
          </dd>
        </dl>

        <div
          v-for="win in mapping.fixedWindows"
          :key="win.poolName"
          class="checks-window-box"
        >
          <div class="checks-window-box__title">
            <strong>固定窗口约束 · {{ win.poolName }}</strong>
            <span
              class="checks-check-flag"
              :class="win.feedbackCoversEvent ? 'is-ok' : 'is-warn'"
            >
              {{
                win.feedbackCoversEvent
                  ? "Feedback 已覆盖当前事件"
                  : "Feedback 未覆盖当前事件"
              }}
            </span>
          </div>
          <dl class="checks-mapping-dl checks-mapping-dl--nested">
            <dt>窗口限频</dt>
            <dd>{{ win.windowSummary }}</dd>
            <dt>Platform Properties</dt>
            <dd>
              <code>{{ win.timestampProperty }}</code
              >、<code>{{ win.countProperty }}</code>
            </dd>
            <dt>反馈监听</dt>
            <dd>
              <code>{{ win.observationEventName }}</code> ·
              {{ win.feedbackEvents.join("、") }}
            </dd>
          </dl>
          <p class="checks-hint">
            窗口参数与反馈归宿主启动 YAML（C
            类只读约束），不在此页面修改；更改窗口长度须使用新 Redis scope。
          </p>
        </div>
        <p
          v-if="!mapping.fixedWindows.length && mapping.bindingsStatus === 'ready'"
          class="checks-hint"
        >
          未绑定固定窗口频控（无 Platform Properties 窗口限频约束）。
        </p>
      </article>
    </div>
  </section>
</template>
