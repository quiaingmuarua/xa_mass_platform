<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { ElButton, ElTag } from "element-plus";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/tag/style/css";
import {
  createWorkerGroupBindingsLoader,
  createWorkerGroupBindingsState
} from "@/runtime-viewer/worker-group-bindings";
import type { RuntimeViewerConfig } from "@/runtime-viewer/types";
const props = defineProps<{
  workerGroupId: string;
  config: RuntimeViewerConfig;
  compact?: boolean;
  eventCode?: string;
}>();
const opened = ref(!props.compact);
const bindings = createWorkerGroupBindingsState(
  createWorkerGroupBindingsLoader(props.config)
);
const state = computed(() => bindings.entry(props.workerGroupId));
const snapshot = computed(() => state.value.snapshot);
const selectedFeedback = computed(
  () =>
    snapshot.value?.fixedWindowPools.filter((pool) =>
      pool.feedback.messageEvents.includes(props.eventCode ?? "")
    ) ?? []
);
const selectedProjections = computed(
  () =>
    snapshot.value?.feedbackProjections.filter(
      (proj) =>
        proj.messageEvents.includes("*") ||
        proj.messageEvents.includes(props.eventCode ?? "")
    ) ?? []
);
watch(
  () => [props.workerGroupId, opened.value] as const,
  ([group, open]) => {
    if (group && open) void bindings.refresh(group);
  },
  { immediate: true }
);
onBeforeUnmount(bindings.dispose);
</script>
<template>
  <details
    v-if="compact"
    class="group-bindings"
    data-testid="group-bindings"
    :open="false"
    @toggle="opened = ($event.target as HTMLDetailsElement).open"
  >
    <summary>
      当前事件反馈与资源关系
      <span>{{ config.mode === "mock" ? "Mock 演示" : "当前进程启动配置" }}</span>
    </summary>
    <div class="group-bindings__toolbar">
      <code>{{ workerGroupId }}</code
      ><span v-if="snapshot"
        >读取于 {{ new Date(snapshot.readAt).toLocaleString() }}</span
      >
      <el-button
        size="small"
        :loading="state.loading"
        @click="bindings.refresh(workerGroupId)"
        >刷新绑定</el-button
      >
    </div>
    <p v-if="state.error" role="alert" class="group-bindings__error">
      {{ state.error }}
    </p>
    <p v-if="state.stale && snapshot">当前显示上次成功读取的快照，已过期。</p>
    <p v-if="state.loading && !snapshot">正在读取资源绑定…</p>
    <template v-if="snapshot">
      <p v-if="snapshot.workerGroup === null">
        Group 注册描述不可用；以下仅为当前进程配置。
      </p>
      <p v-if="eventCode === undefined">
        完整 Item JSONL 的反馈按每项消息事件匹配；请在 Group 关系中核对事件列表。
      </p>
      <p v-else-if="!eventCode">选择消息事件后可核对匹配反馈。</p>
      <p v-else-if="selectedFeedback.length === 0 && selectedProjections.length === 0">
        当前事件没有匹配的窗口或 Tracepoint 反馈。
      </p>
      <p v-for="pool in selectedFeedback" :key="pool.poolName">
        {{ pool.feedback.observationEventName }} · {{ eventCode }} →
        {{ pool.timestampProperty }}、{{ pool.countProperty }} （{{
          pool.windowMillis
        }}
        ms，配套窗口 {{ pool.poolName }}）
      </p>
      <p
        v-for="(proj, idx) in selectedProjections.filter(
          (p) => p.kind !== 'assignment_window' || selectedFeedback.length === 0
        )"
        :key="`${proj.kind}-${idx}`"
      >
        {{ proj.observationEvents.join(" / ") }} ·
        {{ proj.messageEvents.includes("*") ? "*(全部事件)" : eventCode }} →
        {{ proj.targetProperties.join("、") }}（{{ proj.kind }}）
      </p>
      <router-link
        :to="{
          path: '/runtime/workers',
          query: { view: 'groups', bindings: workerGroupId }
        }"
        >查看当前 Group 策略与绑定</router-link
      >
    </template>
    <p class="group-bindings__hint">
      绑定不证明 Worker 在线、Handler 已安装或已入池。反馈按消息事件匹配，不是 Pool
      消费计数、成功执行数或严格额度。配置重启生效；修改窗口长度须使用新 Redis scope。
    </p>
  </details>

  <section v-else class="gb-panel" data-testid="group-bindings">
    <header class="gb-card gb-head">
      <div class="gb-head__title">
        <code class="gb-code-lg">{{ workerGroupId }}</code>
        <el-tag
          v-if="snapshot"
          size="small"
          effect="light"
          :type="snapshot.workerGroup ? 'success' : 'warning'"
        >
          {{ snapshot.workerGroup ? "已注册" : "未注册" }}
        </el-tag>
        <span class="gb-muted">
          {{ config.mode === "mock" ? "Mock 演示" : "当前进程启动配置" }}
        </span>
      </div>
      <div class="gb-head__actions">
        <span v-if="snapshot" class="gb-muted">
          读取于 {{ new Date(snapshot.readAt).toLocaleString() }}
        </span>
        <el-button
          size="small"
          :loading="state.loading"
          @click="bindings.refresh(workerGroupId)"
        >
          刷新绑定
        </el-button>
      </div>
    </header>

    <p v-if="state.error" role="alert" class="group-bindings__error">
      {{ state.error }}
    </p>
    <p v-if="state.stale && snapshot" class="gb-warn">
      当前显示上次成功读取的快照，已过期。
    </p>
    <p v-if="state.loading && !snapshot" class="gb-muted">正在读取资源绑定…</p>

    <template v-if="snapshot">
      <p v-if="snapshot.workerGroup === null" class="gb-warn">
        Group 注册描述不可用；以下仅为当前进程配置。
      </p>

      <section class="gb-card">
        <h3>Project 使用范围</h3>
        <div v-if="snapshot.projects.length" class="gb-tags">
          <router-link
            v-for="project in snapshot.projects"
            :key="project.projectId"
            class="gb-project-chip"
            to="/runtime/projects"
          >
            <code>{{ project.projectId }}</code>
          </router-link>
        </div>
        <p v-else class="gb-muted">当前没有 Project 声明可使用此 Group。</p>
        <p class="group-bindings__hint">
          使用范围独立于 Pool 启用关系；这里不代表当前调用方的访问权限。
        </p>
      </section>

      <section class="gb-card">
        <h3>已声明事件</h3>
        <div v-if="snapshot.workerGroup?.eventCodes.length" class="gb-tags">
          <code v-for="ev in snapshot.workerGroup.eventCodes" :key="ev" class="gb-pill">
            {{ ev }}
          </code>
        </div>
        <p v-else class="gb-muted">未提供</p>
      </section>

      <section class="gb-card">
        <h3>Pool 与查询</h3>
        <div class="gb-tags">
          <span class="gb-muted">已启用 Pool：</span>
          <template v-if="snapshot.matching.pools.length">
            <el-tag
              v-for="pool in snapshot.matching.pools"
              :key="pool"
              size="small"
              type="info"
              effect="plain"
            >
              {{ pool }}
            </el-tag>
          </template>
          <span v-else class="gb-muted">无</span>
        </div>
        <table v-if="snapshot.matching.functions.length" class="gb-table">
          <thead>
            <tr>
              <th>查询函数（executorName）</th>
              <th>消费资源</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="fn in snapshot.matching.functions" :key="fn.name">
              <td>
                <code>{{ fn.name }}</code>
              </td>
              <td>
                <el-tag v-if="fn.poolName" size="small" type="primary" effect="light">
                  Pool · {{ fn.poolName }}
                </el-tag>
                <span v-else class="gb-muted">独立身份查询，不消费 Pool</span>
              </td>
            </tr>
          </tbody>
        </table>
      </section>

      <section
        v-for="pool in snapshot.targetPools"
        :key="`target-${pool.poolName}`"
        class="gb-card"
        data-testid="group-bindings-target-pool"
      >
        <div class="gb-card__title">
          <strong>{{ pool.poolName }}</strong>
          <el-tag size="small" type="warning" effect="light"
            >目标维度池（只读策略）</el-tag
          >
        </div>
        <dl class="gb-dl">
          <dt>消费查询</dt>
          <dd>
            <code>{{ pool.functionName }}</code>
          </dd>
          <dt>过滤维度</dt>
          <dd>
            {{
              pool.dimensions
                .map(
                  (d) =>
                    `${d.name} (${d.source}.${d.propertyKey}${d.multiValue ? ",集合" : ""}${d.required ? ", 必填" : ", 可选"})`
                )
                .join(" × ") || "无维度"
            }}
          </dd>
          <template v-if="pool.fixedWindow">
            <dt>窗口限流</dt>
            <dd>
              {{ pool.fixedWindow.windowMillis }} ms / 阈值
              {{ pool.fixedWindow.maxCount }}（读取
              {{ pool.fixedWindow.timestampProperty }}、{{
                pool.fixedWindow.countProperty
              }}）
            </dd>
          </template>
          <template v-if="pool.cooldownUntilProperty">
            <dt>冷却读取属性</dt>
            <dd>
              <code>{{ pool.cooldownUntilProperty }}</code>
            </dd>
          </template>
        </dl>
      </section>

      <section
        v-for="pool in snapshot.fixedWindowPools"
        :key="pool.poolName"
        class="gb-card"
      >
        <div class="gb-card__title">
          <strong>{{ pool.poolName }}</strong>
          <el-tag size="small" type="info" effect="light">窗口资格与配套反馈</el-tag>
        </div>
        <dl class="gb-dl">
          <dt>资格参数</dt>
          <dd>{{ pool.windowMillis }} ms / 每 Worker 观察阈值 {{ pool.maxCount }}</dd>
          <dt>消费查询</dt>
          <dd>
            <code>{{ pool.functionName }}</code>
          </dd>
          <dt>补给读取属性</dt>
          <dd>{{ pool.timestampProperty }}、{{ pool.countProperty }}</dd>
          <dt>反馈观察点</dt>
          <dd>{{ pool.feedback.observationEventName }}</dd>
          <dt>匹配消息事件</dt>
          <dd>{{ pool.feedback.messageEvents.join("、") }}</dd>
          <dt>反馈写入属性</dt>
          <dd>
            {{ pool.timestampProperty }}、{{ pool.countProperty }}；使用同一窗口长度
          </dd>
        </dl>
      </section>

      <section
        v-if="snapshot.feedbackProjections.length"
        class="gb-card"
        data-testid="group-bindings-feedback-projections"
      >
        <h3>Tracepoint 反馈写侧投影（platformProperties 写入）</h3>
        <table class="gb-table">
          <thead>
            <tr>
              <th>投影类型</th>
              <th>观察点 / 消息事件</th>
              <th>写入属性与参数</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="(proj, idx) in snapshot.feedbackProjections"
              :key="`${proj.kind}-${idx}`"
            >
              <td>
                <code>{{ proj.kind }}</code>
              </td>
              <td>
                <div>{{ proj.observationEvents.join("、") }}</div>
                <div class="gb-muted">{{ proj.messageEvents.join("、") }}</div>
              </td>
              <td>
                <div>{{ proj.targetProperties.join("、") }}</div>
                <div v-if="Object.keys(proj.parameters).length" class="gb-muted">
                  {{
                    Object.entries(proj.parameters)
                      .map(([k, v]) => `${k}=${v}`)
                      .join("，")
                  }}
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </section>

      <p
        v-if="!snapshot.fixedWindowPools.length && !snapshot.targetPools.length"
        class="gb-muted"
      >
        未绑定宿主窗口或目标维度策略。
      </p>
      <p
        v-if="
          snapshot.matching.pools.some(
            (name) =>
              !snapshot!.fixedWindowPools.some((pool) => pool.poolName === name) &&
              !snapshot!.targetPools.some((pool) => pool.poolName === name)
          )
        "
        class="gb-muted"
      >
        其他 Pool 的详细规则当前接口未提供。
      </p>
    </template>

    <p class="group-bindings__hint">
      绑定不证明 Worker 在线、Handler 已安装或已入池。反馈按消息事件匹配，不是 Pool
      消费计数、成功执行数或严格额度。配置重启生效；修改窗口长度须使用新 Redis scope。
    </p>
  </section>
</template>
<style scoped>
.group-bindings {
  margin: 0;
  border: 1px solid var(--rv-border, var(--el-border-color));
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--rv-surface, var(--el-bg-color));
}
summary {
  cursor: pointer;
  font-weight: 600;
  font-size: 13px;
}
summary span,
.group-bindings__hint,
.gb-muted {
  color: var(--rv-text-secondary, var(--el-text-color-secondary));
  font-size: 12px;
  margin: 0;
}
.group-bindings__toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin: 10px 0;
}
.group-bindings__error {
  margin: 0;
  color: var(--el-color-danger);
  font-size: 12px;
}
.gb-panel {
  display: grid;
  gap: 12px;
  min-width: 0;
}
.gb-card {
  display: grid;
  gap: 10px;
  padding: 12px 14px;
  background: var(--rv-surface, var(--el-bg-color));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 10px;
}
.gb-card h3 {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
}
.gb-head,
.gb-head__title,
.gb-head__actions,
.gb-card__title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.gb-head__title,
.gb-card__title {
  justify-content: flex-start;
}
.gb-code-lg {
  font-size: 14px;
  font-weight: 700;
}
.gb-warn {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-warning-dark-2, var(--el-color-warning));
}
.gb-tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.gb-pill,
.gb-project-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  font-size: 12px;
  background: var(--rv-bg, var(--el-fill-color-lighter));
  border: 1px solid var(--rv-border, var(--el-border-color));
  border-radius: 6px;
  color: var(--rv-text, var(--el-text-color-primary));
  text-decoration: none;
}
.gb-project-chip:hover {
  color: var(--rv-primary, var(--el-color-primary));
  border-color: var(--rv-primary, var(--el-color-primary));
}
.gb-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.gb-table th,
.gb-table td {
  padding: 7px 8px;
  text-align: left;
  border-bottom: 1px solid var(--rv-border, var(--el-border-color-lighter));
  vertical-align: top;
}
.gb-table th {
  font-weight: 600;
  font-size: 11px;
  color: var(--rv-text-muted, var(--el-text-color-secondary));
  background: var(--rv-bg, var(--el-fill-color-lighter));
}
.gb-dl {
  display: grid;
  grid-template-columns: 112px minmax(0, 1fr);
  gap: 6px 12px;
  margin: 0;
  font-size: 12px;
}
.gb-dl dt {
  color: var(--rv-text-muted, var(--el-text-color-secondary));
  font-weight: 600;
}
.gb-dl dd {
  margin: 0;
  overflow-wrap: anywhere;
}
</style>
