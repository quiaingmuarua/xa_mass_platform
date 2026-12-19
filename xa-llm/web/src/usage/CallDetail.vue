<script setup lang="ts">
import { supplyKey, origin } from "../supply/summary";
import { computed, inject } from "vue";
import { resourceLink } from "../pages";
import { ElDrawer } from "element-plus";
import CopyValue from "../resources/CopyValue.vue";
import { usageTypeLabel } from "../shared/observations";
const names = {
  requestedModel: "请求模型",
  model: "实际模型",
  upstreamRequestModel: "上游请求模型",
  upstreamModel: "上游返回模型"
} as const;
import {
  type Call,
  choices,
  results,
  stamp,
  number,
  duration,
  tokenNames
} from "./usage";
const props = defineProps<{
  call: Call;
  global: boolean;
  observe: boolean;
  preview: boolean;
}>();
const identity = computed(() => {
  const pair = props.call.provider?.split("/");
  return props.observe && pair?.length === 2 ? pair : undefined;
});
const sources = inject(supplyKey, null);
const current = computed(() => {
  const pair = identity.value;
  const s = sources?.value.find((s) => s.hostKey === pair?.[0]);
  if (!s || !pair || !Object.hasOwn(s.providers, pair[1])) return;
  const p = s.providers[pair[1]];
  if (!props.call.model || !p.models.includes(props.call.model)) return;
  const name = p.apiProvider
    ? s.apiProviders[p.apiProvider].modelMapping[props.call.model]
    : props.call.model;
  return { name, source: origin(s) };
});
defineEmits<{ close: [] }>();
const reasons: Record<string, string> = {
  input: "输入格式或模型无效",
  model_access: "模型权限或用途限制",
  input_limit: "超过输入上限",
  input_budget: "输入预算不足",
  session_limit: "会话额度不足",
  execution: "执行",
  binding: "等待绑定截止，本次未取得执行资源",
  interrupted: "传输中断，已收到的内容可能不完整",
  delivery: "消费者写出",
  protocol: "响应协议",
  result: "终态未确认",
  submission: "提交未确认",
  receipt: "执行回执",
  upstream_http: "上游 HTTP 请求未成功，请核对上游响应状态",
  upstream_event: "上游错误事件",
  cancelled: "已取消，客户端停止接收",
  buffer_limit: "写出缓冲上限"
};
</script>
<template>
  <ElDrawer
    title="调用详情"
    :model-value="true"
    size="min(560px,100%)"
    @close="$emit('close')"
  >
    <div class="usage-detail">
      <header>
        <strong>{{ preview ? "模拟 · " : "" }}{{ results[call.outcome] }}</strong
        ><span v-if="call.reason">{{ reasons[call.reason] ?? call.reason }}</span
        ><span>HTTP {{ call.gatewayStatus }}</span>
      </header>
      <dl v-if="call.entrypoint">
        <dt>接入入口</dt>
        <dd>
          {{
            { native: "Native", desktop: "Desktop 兼容", playground: "Playground" }[
              call.entrypoint
            ]
          }}
        </dd>
        <template v-if="call.desktopModelProvider"
          ><dt>入口模型厂商</dt>
          <dd>{{ call.desktopModelProvider }}</dd></template
        >
      </dl>
      <template v-if="call.consumptionKeyId">
        <h3>消费路由</h3>
        <dl>
          <dt>个人 Key</dt>
          <dd>
            {{ call.consumptionKeyName }} · {{ call.consumptionKeyId }}
            <CopyValue label="Key ID" :value="call.consumptionKeyId" />
          </dd>
          <dt>模型厂商</dt>
          <dd>{{ call.modelProvider ?? "—" }}</dd>
          <dt>指定全局渠道</dt>
          <dd>{{ call.requestedApiProvider ?? "—" }}</dd>
          <dt>实际交付渠道</dt>
          <dd>
            {{ call.actualApiProvider ?? "未确认" }}
            <small v-if="call.appliedDefinitionRevision"
              >版本 {{ call.appliedDefinitionRevision }}</small
            >
          </dd>
        </dl></template
      >
      <h3>模型解析</h3>
      <dl>
        <template v-for="(title, key) in names" :key="key">
          <dt>{{ title }}</dt>
          <dd>
            <router-link
              v-if="key === 'model' && call.model"
              :to="
                observe
                  ? resourceLink('models', undefined, call.model)
                  : { path: '/llm/', query: { model: call.model } }
              "
              >{{ call.model }}</router-link
            ><template v-else>{{ call[key] ?? "—" }}</template>
            <CopyValue v-if="call[key]" :label="title" :value="call[key]!" />
          </dd>
        </template>
        <dt>输入大小</dt>
        <dd>{{ call.inputBytes == null ? "—" : number(call.inputBytes) + " B" }}</dd>
        <dt>响应方式</dt>
        <dd>
          {{ call.streaming == null ? "—" : call.streaming ? "Streaming" : "JSON" }}
        </dd>
      </dl>
      <h3>资源选择</h3>
      <dl>
        <dt>选择结果</dt>
        <dd>{{ call.selection ? choices[call.selection] : "—" }}</dd>
        <template
          v-if="observe && (call.apiProvider || call.usageType || call.provider)"
        >
          <dt>API 渠道</dt>
          <dd>
            <router-link
              v-if="identity && call.apiProvider"
              :to="resourceLink('channels', identity[0], call.apiProvider)"
              >{{ call.apiProvider }}</router-link
            ><template v-else>{{ call.apiProvider ?? "—" }}</template>
          </dd>
          <dt>使用类型</dt>
          <dd>{{ usageTypeLabel(call.usageType) }}</dd>
        </template>
        <template v-if="current"
          ><dt>{{ current.source }}</dt>
          <dd>
            {{ current.name }}
            <p
              v-if="
                call.upstreamRequestModel && call.upstreamRequestModel !== current.name
              "
            >
              当前声明与历史执行不同
            </p>
          </dd></template
        >
        <template v-if="observe && call.provider"
          ><dt>实际 Provider</dt>
          <dd>
            <router-link
              v-if="identity"
              :to="resourceLink('instances', identity[0], identity[1])"
              >{{ call.provider }}</router-link
            ><template v-else>{{ call.provider }}</template>
          </dd>
          <template v-if="identity"
            ><dt>Host</dt>
            <dd>
              <router-link :to="resourceLink('hosts', identity[0])">{{
                identity[0]
              }}</router-link>
            </dd></template
          >
          <dt>首选 Provider</dt>
          <dd>{{ call.preferredProvider ?? "—" }}</dd></template
        >
      </dl>
      <h3>执行与交付</h3>
      <dl>
        <dt>提交确认</dt>
        <dd>{{ call.submitted ? "已确认" : "—" }}</dd>
        <dt>Worker 绑定</dt>
        <dd>{{ call.workerId ? "已绑定" : "—" }}</dd>
        <dt>上游响应</dt>
        <dd>{{ call.upstreamStatus ? "HTTP " + call.upstreamStatus : "—" }}</dd>
        <dt>Runtime 回执</dt>
        <dd>{{ call.receiptVerified ? "已核验" : "—" }}</dd>
        <dt>服务端终态</dt>
        <dd>
          {{ call.writeFailed ? "写出失败" : call.terminalWritten ? "已写出" : "—" }}
        </dd>
        <dt>停止原因</dt>
        <dd>{{ call.stopReason ?? "—" }}</dd>
      </dl>
      <h3>
        耗时与用量
        <small v-if="call.outcome !== 'completed'">仅计已观察到的部分用量</small>
      </h3>
      <dl>
        <dt>首段正文</dt>
        <dd>{{ duration(call.firstTextMs) }}</dd>
        <dt>完整耗时</dt>
        <dd>{{ duration(call.durationMs) }}</dd>
        <template v-for="(label, key) in tokenNames" :key="key"
          ><dt>{{ label }}</dt>
          <dd>{{ number(call.tokens[key]) }}</dd></template
        >
      </dl>
      <h3>技术信息</h3>
      <dl>
        <template v-if="global"
          ><dt>用户</dt>
          <dd>{{ call.userId }}</dd></template
        >
        <dt>Message ID</dt>
        <dd>
          {{ call.messageId ?? "—" }}
          <CopyValue v-if="call.messageId" label="Message ID" :value="call.messageId" />
        </dd>
        <dt>开始时间</dt>
        <dd>{{ stamp(call.startedAt, true) }}</dd>
        <dt>结束时间</dt>
        <dd>{{ stamp(call.finishedAt, true) }}</dd>
        <template v-if="call.taskId">
          <dt>推理 Task</dt>
          <dd>
            {{ call.taskId }} <CopyValue label="Task ID" :value="call.taskId" />
            <small>调用时的任务，当前可能已回收。</small>
          </dd>
        </template>
        <dt>Worker ID</dt>
        <dd>
          {{ call.workerId ?? "—" }}
          <CopyValue v-if="call.workerId" label="Worker ID" :value="call.workerId" />
        </dd>
      </dl>
    </div>
  </ElDrawer>
</template>
<style scoped>
.usage-detail {
  font-size: 14px;
  color: var(--rv-text);
  font-variant-numeric: tabular-nums;
}
header {
  display: flex;
  align-items: center;
  gap: 14px;
  color: var(--rv-text-secondary);
}
strong {
  font-size: 16px;
  color: var(--rv-text);
}
h3 {
  font-size: 14px;
  margin: 20px 0 12px;
  padding-top: 16px;
  border-top: 1px solid var(--rv-border);
}
dl {
  margin: 0;
  display: grid;
  grid-template-columns: 112px 1fr;
  gap: 11px;
}
dt,
small {
  font-weight: 400;
  color: var(--rv-text-secondary);
}
dd {
  margin: 0;
  overflow-wrap: anywhere;
}
a {
  color: var(--rv-primary);
  text-decoration: none;
}
a:hover {
  text-decoration: underline;
}
</style>
