<script setup lang="ts">
import { consumptionGroupsKey } from "../shared/context";
import { siteTime } from "@/report-calendar";
import { meteringReasons, settlementReasons } from "./diagnostics";
import { accessReasons } from "../shared/api";
import { supplyKey, origin } from "../supply/summary";
import { outputSpeed, speedLabel } from "./metrics";
import { cacheInput } from "../shared/tokens";
import { computed, inject } from "vue";
import { resourceLink } from "../pages";
import PriceTable from "../shared/PriceTable.vue";
import {
  type Line,
  agencyName,
  debitLabels,
  points,
  pricingLabels,
  consumptionLabels
} from "./history";
import { ElDrawer } from "element-plus";
import CopyValue from "../shared/CopyValue.vue";
import { usageTypeLabel } from "../shared/observations";
import {
  type Call,
  choices,
  providerIdentity,
  deliveredChannel,
  entryNames,
  results,
  stamp,
  number,
  duration,
  percent,
  tokenNames
} from "./usage";
const names = {
  requestedModel: "请求模型",
  model: "实际模型",
  upstreamRequestModel: "上游请求模型",
  upstreamModel: "上游返回模型"
} as const;
const fixed = inject(consumptionGroupsKey, false);
const props = defineProps<{
  call: Call;
  line?: Line;
  calendar?: { zone: string; fixedSeconds?: number | null };
  global: boolean;
  admin?: boolean;
  trace: boolean;
  preview: boolean;
}>();
const cache = computed(() => cacheInput(props.call));
const speed = computed(() => outputSpeed(props.call));
const identity = computed(() =>
  props.trace ? providerIdentity(props.call.provider) : undefined
);
const sources = inject(supplyKey, null);
const current = computed(() => {
  const pair = identity.value;
  const s = sources?.value.find((s) => s.hostKey === pair?.[0]);
  if (!s || !pair || !Object.hasOwn(s.providers, pair[1])) return;
  const p = s.providers[pair[1]];
  if (!props.call.model || !p.models.includes(props.call.model)) return;
  const channel = p.apiProvider && s.apiProviders[p.apiProvider];
  const protocol =
    props.call.entrypoint === "responses" ? "openai_responses" : "anthropic_messages";
  if (
    channel &&
    p.modelsByProtocol &&
    !p.modelsByProtocol[protocol]?.includes(props.call.model)
  )
    return;
  const name = channel
    ? (channel.protocols?.[protocol] ?? channel).modelMapping[props.call.model]
    : props.call.model;
  return { name, source: origin(s) };
});
defineEmits<{ close: [] }>();
const reasons: Record<string, string> = {
  input: "输入格式或模型无效",
  ...accessReasons,
  ...meteringReasons,
  ...settlementReasons,
  model_access: "个人 Key、模型授权或客户端用途受限，旧记录未细分原因",
  input_limit: "超过输入上限",
  execution: "执行未完成，未能取得正常结果",
  binding: "等待绑定截止，本次未取得执行资源",
  interrupted: "传输中断，已收到的内容可能不完整",
  delivery: "向客户端写出响应失败",
  protocol: "响应协议",
  metadata: "未取得有效的上游响应元数据",
  sse_parse: "流式事件数据无法解析",
  sse_type: "流式事件名称与数据类型不一致",
  sse_order: "流式事件次序异常",
  sse_limit: "流式事件超过单条大小限制",
  sse_incomplete: "响应缺少完整消息或有效的停止原因",
  sse_missing_stop: "响应结束前未收到原生结束事件",
  sse_after_stop: "原生结束事件后又收到异常数据",
  upstream_event: "上游返回流式错误事件",
  result: "终态未确认",
  submission: "提交未确认",
  receipt: "执行回执与已收响应不符",
  "invalid-worker-receipt": "Worker 返回的执行回执无效",
  "worker-disconnected": "执行期间 Worker 连接中断",
  "invalid-stream-frame": "执行流分块无效",
  "command-not-delivered": "执行指令未送达",
  upstream_failed: "Worker 未能完成上游请求，请核对执行账号及目标服务",
  result_unconfirmed: "执行结果尚未确认",
  sequence: "执行流分块顺序异常",
  shutdown: "服务关闭，执行中断",
  upstream_http: "上游 HTTP 请求未成功，请核对上游响应状态",
  cancelled: "已取消，客户端停止接收",
  buffer_limit: "写出缓冲上限"
};
</script>
<template>
  <ElDrawer
    :title="trace ? '调用追踪' : '调用详情'"
    :model-value="true"
    size="min(560px,100%)"
    @close="$emit('close')"
  >
    <div class="usage-detail" :class="{ trace }">
      <header>
        <strong>{{ preview ? "模拟 · " : "" }}{{ results[call.outcome] }}</strong
        ><span v-if="call.reason">{{
          call.reason === "execution" && call.outcome === "timeout"
            ? "执行超时"
            : (reasons[call.reason] ?? "失败原因未确认")
        }}</span
        ><span>网关 HTTP {{ call.gatewayStatus }}</span>
      </header>
      <router-link
        v-if="
          call.consumptionKeyId &&
          (call.reason === 'key_paused' || call.reason === 'key_expired') &&
          !global
        "
        to="/llm/keys"
        >前往个人 API Key 管理</router-link
      >
      <div v-if="call.outcome !== 'completed'" class="recovery">
        <template
          v-if="!call.submitted && !call.upstreamStatus && call.outcome === 'rejected'"
        >
          此请求在平台准入阶段被拒绝，未交给 Worker。
          <template v-if="call.gatewayStatus === 400">
            请核对请求格式和模型 ID。<router-link to="/llm/"
              >查看已授权模型</router-link
            >
            <router-link to="/llm/guide">重新生成客户端配置</router-link>
          </template>
          <router-link v-else-if="call.gatewayStatus === 403" to="/llm/keys"
            >核对个人 Key 与渠道</router-link
          >
        </template>
        <template v-else-if="call.upstreamStatus === 404">
          上游 HTTP
          404。请核对渠道的请求地址、上游请求名和账号可用型号。仅凭此状态无法判断是哪一项有误。重发前请先核对消耗。
        </template>
        <template v-else-if="call.upstreamStatus"
          >已收到上游响应（HTTP
          {{
            call.upstreamStatus
          }}），未确认完整交付。请先核对消耗，再决定是否重发。</template
        >
        <template v-else>未确认完整交付。上游执行和计费情况请以实际记录为准。</template>
      </div>
      <div class="delivery-facts">
        <strong>{{ call.model || "未确定实际模型" }}</strong>
        <span v-if="deliveredChannel(call)">{{ deliveredChannel(call) }}</span>
        <span>耗时 {{ duration(call.durationMs) }}</span>
      </div>
      <details
        v-if="!trace"
        class="recorded-models"
        :open="call.outcome !== 'completed' && !!call.upstreamStatus"
      >
        <summary>模型名称对照与停止原因</summary>
        <dl>
          <template v-for="(title, key) in names" :key="key">
            <dt>{{ title }}</dt>
            <dd>
              {{ call[key] ?? "—" }}
              <CopyValue v-if="call[key]" :label="title" :value="call[key]!" />
            </dd>
          </template>
          <dt>停止原因</dt>
          <dd>{{ call.stopReason ?? "—" }}</dd>
        </dl>
      </details>
      <div v-if="admin && (call.model || call.actualApiProvider)" class="current-links">
        <router-link
          v-if="call.model"
          :to="resourceLink('actual-models', undefined, call.model)"
        >
          查看当前模型定义
        </router-link>
        <router-link
          v-if="call.actualApiProvider"
          :to="resourceLink('api-providers', undefined, call.actualApiProvider)"
        >
          核对当前渠道映射
        </router-link>
      </div>
      <dl class="identifier">
        <template v-if="line">
          <dt>Call ID</dt>
          <dd>{{ line.callId }} <CopyValue label="Call ID" :value="line.callId" /></dd>
        </template>
        <dt>Message ID</dt>
        <dd>
          {{ call.messageId ?? "—" }}
          <CopyValue v-if="call.messageId" label="Message ID" :value="call.messageId" />
        </dd>
        <template v-if="global"
          ><dt>用户</dt>
          <dd>{{ call.userId }}</dd></template
        >
        <dt>结束时间</dt>
        <dd>
          {{
            calendar
              ? siteTime(call.finishedAt, calendar.zone, calendar.fixedSeconds) +
                " · " +
                calendar.zone
              : stamp(call.finishedAt, true)
          }}
        </dd>
      </dl>
      <section v-if="line">
        <h3>
          {{
            call.outcome === "completed" ? "实际消费价值" : "失败或中断已观察消费价值"
          }}
          · {{ points(line.consumptionPoints, true) }}
        </h3>
        <p>{{ consumptionLabels[line.consumptionPricing] }} · 按准入时的价格折算</p>
        <dl>
          <dt>实际扣款</dt>
          <dd>
            {{ debitLabels[line.debitStatus ?? "legacy"] }} ·
            {{ points(line.debitedPoints, true) }}
          </dd>
          <template v-if="line.agency">
            <dt>业务归属</dt>
            <dd>{{ agencyName(line.agency) }}</dd>
            <dt>实际实例</dt>
            <dd>{{ call.provider || "未归属" }}</dd>
            <dt v-if="line.debitStatus === 'charged'">钱包记账日</dt>
            <dd v-if="line.debitStatus === 'charged'">
              {{ line.postingDay || "历史记账日未知" }}
            </dd>
          </template>
          <dt>{{ fixed ? "渠道基价对应价值" : "官方标准参考价值" }}</dt>
          <dd>
            {{ points(line.valuePoints, true) }} · {{ pricingLabels[line.pricing] }}
            <small v-if="line.originalValue != null">
              官方原价 {{ line.originalValue }} {{ line.price.currency ?? "USD" }}
              <template v-if="line.valuePoints == null">
                · 切换前记录，保留原币种</template
              ><template v-else> · 价卡数值直接计积分</template>
            </small>
            <small v-if="line.price.conditional"
              >按基础费率计算，未包含阶梯和特殊条件。</small
            >
          </dd>
          <template v-if="call.streaming">
            <dt>最终输出计量</dt>
            <dd>
              {{
                line.finalOutput == null
                  ? "历史未验证"
                  : line.finalOutput
                    ? "已报告"
                    : "未取得最终用量"
              }}
            </dd>
          </template>
          <template v-if="line.pricingReason">
            <dt>计价缺口</dt>
            <dd>{{ meteringReasons[line.pricingReason] ?? line.pricingReason }}</dd>
          </template>
          <dt>{{ fixed ? "消费组" : "消费用户组" }}</dt>
          <dd>
            {{
              line.groupName ||
              (line.consumptionPricing === "legacy"
                ? "历史未记录分组"
                : !call.submitted && call.outcome === "rejected"
                  ? "本次未形成计价快照"
                  : "未确定分组")
            }}
            <small v-if="(global || fixed) && line.groupIdentity"
              >{{ line.groupId }} · {{ line.groupIdentity.slice(0, 8) }}</small
            >
          </dd>
          <dt>准入渠道</dt>
          <dd>
            {{
              line.multiplier != null
                ? call.requestedApiProviderName || call.requestedApiProvider || "—"
                : "—"
            }}
          </dd>
          <dt>消费倍率</dt>
          <dd>{{ line.multiplier == null ? "—" : line.multiplier + " ×" }}</dd>
        </dl>
        <PriceTable
          v-if="line.price.rates || line.multiplier != null"
          historical
          :rates="line.price.rates"
          :multiplier="line.multiplier"
          :revision="line.price.revision"
          :tokens="{
            input: call.tokens.input,
            output:
              call.streaming && line.finalOutput === false ? null : call.tokens.output,
            cacheRead: call.tokens.cacheRead,
            cacheWrite: call.tokens.cacheCreation
          }"
        />
        <small v-if="line.pricing === 'estimated'"
          >只按已报告字段估值。缺失的缓存信息保持未知。</small
        >
        <small v-if="line.debitStatus === 'unbillable'">
          {{
            call.reason && meteringReasons[call.reason]
              ? meteringReasons[call.reason] + "。已保留报告的用量，本次未扣款。"
              : "历史记录未提供详细计量原因。"
          }}
        </small>
        <small v-else-if="line.pricing === 'incomplete'"
          >用量不完整或缺少适用单价，请核对上游回执和当前价格。</small
        >
      </section>
      <section
        v-if="
          trace &&
          call.outcome === 'completed' &&
          call.streaming &&
          call.firstTextMs != null &&
          call.durationMs >= call.firstTextMs &&
          call.durationMs > 0
        "
      >
        <h3>首字前后耗时</h3>
        <div
          style="
            height: 8px;
            border-radius: 4px;
            background: var(--rv-primary-soft);
            overflow: hidden;
          "
        >
          <div
            :style="{
              height: '100%',
              width: (100 * call.firstTextMs) / call.durationMs + '%',
              background: 'var(--rv-primary)'
            }"
          ></div>
        </div>
        <p>
          首字前 {{ duration(call.firstTextMs) }} ·
          {{ percent(call.firstTextMs / call.durationMs) }} 首字后
          {{ duration(call.durationMs - call.firstTextMs) }}
        </p>
        <small>首字前包含等待、上游处理和交付，无法据此确定单个阶段耗时。</small>
      </section>
      <section>
        <h3>{{ trace ? "请求与模型解析" : "本次使用" }}</h3>
        <dl>
          <dt>实际模型</dt>
          <dd>
            <router-link
              v-if="trace && call.model"
              :to="resourceLink('models', undefined, call.model)"
              >{{ call.model }}</router-link
            ><template v-else>{{ call.model ?? "—" }}</template
            ><CopyValue v-if="call.model" label="实际模型" :value="call.model" />
          </dd>
          <template v-if="trace || call.requestedModel !== call.model">
            <dt>请求模型</dt>
            <dd>
              {{ call.requestedModel ?? "—" }}
              <CopyValue
                v-if="call.requestedModel"
                label="请求模型"
                :value="call.requestedModel"
              />
            </dd>
          </template>
          <dt>接入入口</dt>
          <dd>
            {{ call.entrypoint ? entryNames[call.entrypoint] : "—"
            }}{{ call.streaming == null ? "" : call.streaming ? " · 流式" : " · JSON" }}
          </dd>
          <template v-if="call.desktopModelProvider"
            ><dt>入口模型厂商</dt>
            <dd>{{ call.desktopModelProvider }}</dd></template
          >
          <template v-if="call.modelProvider"
            ><dt>模型厂商</dt>
            <dd>{{ call.modelProvider }}</dd></template
          >
          <template v-if="call.consumptionKeyId"
            ><dt>个人 Key</dt>
            <dd>
              {{ call.consumptionKeyName || call.consumptionKeyId }}
              <CopyValue label="Key ID" :value="call.consumptionKeyId" /><small
                v-if="call.consumptionKeyName"
                class="key-id"
                >{{ call.consumptionKeyId }}</small
              >
            </dd></template
          >
          <template
            v-if="
              call.consumptionKeyId ||
              call.requestedApiProvider ||
              call.actualApiProvider
            "
          >
            <dt>指定全局渠道</dt>
            <dd>
              {{ call.requestedApiProviderName || call.requestedApiProvider || "—" }}
              <small
                v-if="
                  trace &&
                  call.requestedApiProviderName &&
                  call.requestedApiProviderName !== call.requestedApiProvider
                "
                >{{ call.requestedApiProvider }}</small
              >
            </dd>
            <dt>实际交付渠道</dt>
            <dd>
              {{ deliveredChannel(call) ?? "未确认" }}
              <small
                v-if="
                  trace &&
                  call.actualApiProvider &&
                  deliveredChannel(call) !== call.actualApiProvider
                "
                >{{ call.actualApiProvider }}</small
              >
              <small v-if="trace && call.appliedDefinitionRevision"
                >版本 {{ call.appliedDefinitionRevision }}</small
              >
            </dd>
          </template>
          <dt>开始时间</dt>
          <dd>{{ stamp(call.startedAt, true) }}</dd>
          <dt>输入大小</dt>
          <dd>{{ call.inputBytes == null ? "—" : number(call.inputBytes) + " B" }}</dd>
        </dl>
      </section>
      <template v-if="trace">
        <section>
          <h3>任务提交与资源选择</h3>
          <dl>
            <dt>提交确认</dt>
            <dd>{{ call.submitted ? "已确认" : "未确认" }}</dd>
            <template v-if="call.taskId">
              <dt>推理 Task</dt>
              <dd>
                {{ call.taskId }} <CopyValue label="Task ID" :value="call.taskId" />
                <small>调用时的任务，当前可能已回收。</small>
              </dd>
            </template>
            <dt>资源选择</dt>
            <dd>{{ call.selection ? choices[call.selection] : "—" }}</dd>
            <dt>首选 Provider</dt>
            <dd>{{ call.preferredProvider ?? "—" }}</dd>
            <template v-if="call.provider"
              ><dt>实际 Provider</dt>
              <dd>
                <router-link
                  v-if="identity"
                  :to="resourceLink('instances', identity[0], identity[1])"
                  >定位执行账号 · {{ call.provider }}</router-link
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
            </template>
            <template v-else
              ><dt>实际 Provider</dt>
              <dd>未归属实例</dd></template
            >
            <dt>Host 本地渠道</dt>
            <dd>
              <router-link
                v-if="identity && call.apiProvider"
                :to="resourceLink('channels', identity[0], call.apiProvider)"
                >{{ call.apiProvider }}</router-link
              ><template v-else>{{ call.apiProvider ?? "—" }}</template>
            </dd>
            <dt>使用类型</dt>
            <dd>{{ usageTypeLabel(call.usageType) }}</dd>
            <dt v-if="call.workerId">Worker ID</dt>
            <dd v-if="call.workerId">
              {{ call.workerId ?? "—" }}
              <CopyValue
                v-if="call.workerId"
                label="Worker ID"
                :value="call.workerId"
              />
            </dd>
          </dl>
        </section>
        <section>
          <h3>上游请求与响应</h3>
          <dl>
            <dt>上游请求模型</dt>
            <dd>
              {{ call.upstreamRequestModel ?? "—" }}
              <CopyValue
                v-if="call.upstreamRequestModel"
                label="上游请求模型"
                :value="call.upstreamRequestModel"
              />
            </dd>
            <dt>上游响应</dt>
            <dd>{{ call.upstreamStatus ? "HTTP " + call.upstreamStatus : "—" }}</dd>
            <dt>上游返回模型</dt>
            <dd>
              {{ call.upstreamModel ?? "—" }}
              <CopyValue
                v-if="call.upstreamModel"
                label="上游返回模型"
                :value="call.upstreamModel"
              />
            </dd>
            <template v-if="current"
              ><dt>{{ current.source }}</dt>
              <dd>
                {{ current.name }}
                <p
                  v-if="
                    call.upstreamRequestModel &&
                    call.upstreamRequestModel !== current.name
                  "
                >
                  当前声明与历史执行不同
                </p>
              </dd></template
            >
          </dl>
        </section>
        <section>
          <h3>回执与响应交付</h3>
          <p v-if="call.upstreamStatus === 200 && !call.terminalWritten" class="note">
            已收到上游响应，交付未确认。本次可能已产生用量，系统没有自动重试。
          </p>
          <dl>
            <template v-if="call.streaming && call.upstreamStatus === 200">
              <dt>原生结束事件</dt>
              <dd>{{ call.nativeStop ? "已收到 message_stop" : "未确认" }}</dd>
            </template>
            <dt>Runtime 回执</dt>
            <dd>{{ call.receiptVerified ? "已核验" : "未确认" }}</dd>
            <dt>服务端终态</dt>
            <dd>
              {{
                call.writeFailed
                  ? "写出失败"
                  : call.terminalWritten
                    ? "已写出"
                    : "未确认"
              }}
            </dd>
            <dt>停止原因</dt>
            <dd>{{ call.stopReason ?? "—" }}</dd>
            <dt>首字延迟</dt>
            <dd>{{ duration(call.firstTextMs) }}</dd>
            <dt>完整耗时</dt>
            <dd>{{ duration(call.durationMs) }}</dd>
          </dl>
        </section>
        <p class="note">
          仅展示本次记录到的证据。—
          表示未记录或不适用。没有候选淘汰原因或各阶段独立耗时。资源链接展示当前状态。
        </p>
      </template>
      <template v-else>
        <h3>
          耗时与用量
          <small v-if="call.outcome !== 'completed'">仅计已观察到的部分用量</small>
        </h3>
        <dl>
          <dt>首字延迟</dt>
          <dd>{{ duration(call.firstTextMs) }}</dd>
          <dt>完整耗时</dt>
          <dd>{{ duration(call.durationMs) }}</dd>
          <dt>输出速度</dt>
          <dd>
            {{ speed == null ? "—" : speedLabel(speed) + " tok/s" }}
            <small v-if="speed != null">含首字等待和交付</small>
          </dd>
          <dt>总输入 Token</dt>
          <dd>{{ number(cache?.total) }}</dd>
          <dt>缓存读取率</dt>
          <dd>
            {{ call.outcome === "completed" ? percent(cache?.ratio) : "—" }}
            <small v-if="call.outcome === 'completed' && !cache"
              >缺少完整输入或缓存数据</small
            >
          </dd>
          <template v-for="(label, key) in tokenNames" :key="key"
            ><dt>{{ label }}</dt>
            <dd>{{ number(call.tokens[key]) }}</dd></template
          >
        </dl>
        <p class="note">
          总输入 = 普通输入 + 缓存读取 + 缓存写入。缓存读取率按读取 Token
          占总输入的比例计算。— 表示未报告或不适用。
        </p>
      </template>
    </div>
  </ElDrawer>
</template>
<style scoped>
.recovery {
  margin: 12px 0;
  padding: 12px 14px;
  background: var(--rv-warning-soft);
  border-radius: 9px;
  line-height: 1.75;
}
.recovery a {
  display: inline-block;
  margin-right: 12px;
}
.current-links,
.recorded-models {
  margin-top: 12px;
}
.current-links,
.delivery-facts {
  display: flex;
  align-items: baseline;
  gap: 8px 12px;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}
.delivery-facts span {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.usage-detail {
  font-size: 14px;
  color: var(--rv-text);
  font-variant-numeric: tabular-nums;
}
header {
  display: flex;
  flex-wrap: wrap;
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
  grid-template-columns: 112px minmax(0, 1fr);
  align-items: baseline;
  gap: 11px;
}
.identifier,
details dl {
  margin-top: 14px;
}
.key-id {
  display: block;
  margin-top: 4px;
}
summary {
  cursor: pointer;
  color: var(--rv-primary);
}
.trace {
  counter-reset: step;
}
.trace section {
  border-left: 1px solid var(--rv-border);
  padding: 0 0 18px 21px;
  margin-left: 12px;
}
.trace section:first-of-type {
  margin-top: 24px;
}
.trace section:last-of-type {
  border: 0;
}
.trace h3 {
  border: 0;
  padding: 0;
  margin: 0 0 16px;
  line-height: 24px;
  position: relative;
}
.trace h3::before {
  counter-increment: step;
  content: counter(step);
  position: absolute;
  left: -34px;
  top: 0;
  width: 24px;
  border-radius: 50%;
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  text-align: center;
}
@media (max-width: 540px) {
  .usage-detail dl {
    grid-template-columns: 90px minmax(0, 1fr);
    gap: 10px;
  }
}
.note {
  line-height: 1.6;
  font-size: 13px;
}
.note,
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
