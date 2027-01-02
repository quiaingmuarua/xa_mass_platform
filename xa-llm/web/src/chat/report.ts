import type { Conversation, Turn } from "./session";
import type { Diagnostics } from "./source";
import { validModel } from "../shared/protocols";

export const failures = {
  admission: "请求准入被拒绝",
  binding: "等待 Worker 绑定超时",
  timeout: "请求超时",
  upstream: "上游请求失败",
  execution: "执行失败",
  stream: "响应流未完整结束",
  protocol_decode: "浏览器解析响应失败",
  tool: "浏览器工具执行失败",
  unknown: "失败阶段未确认"
};
export type FailureStage = keyof typeof failures;

export function delivery(step: Diagnostics) {
  if (step.verified != null) return step.verified ? "confirmed" : "failed";
  return step.lookup ?? (step.messageId ? "pending" : "unknown");
}

export function requests(turn: Turn) {
  return turn.steps.filter((s) => s.sent || s.status != null || s.messageId);
}

export function executions(turn: Turn) {
  return turn.tools.filter((tool) => tool.ms != null).length;
}

export function failureMessage(turn: Turn) {
  const stage = turn.steps.find((s) => s.failure)?.failure;
  if (stage && !["unknown", "admission", "stream"].includes(stage))
    return failures[stage];
  return turn.reason || (stage && failures[stage]) || "任务中断";
}

// Only public catalog identifiers and XA-generated correlation IDs may leave
// the page. Never copy raw SDK errors, headers, prompt, tool data or credentials.
function publicId(value?: string) {
  if (value && validModel(value) && !/(?:xak_|xllm_|sk-)/i.test(value)) return value;
}
export function diagnostics(c: Conversation, t: Turn) {
  const calls = requests(t);
  return JSON.stringify(
    {
      model: publicId(t.model),
      channel: publicId(c.channel),
      protocol: c.protocol,
      mode: (t.agent ?? c.agent) ? "agent" : "text",
      clientResult: t.status,
      modelCalls: calls.length,
      toolExecutions: executions(t),
      failureStage: t.steps.find((s) => s.failure)?.failure,
      elapsedMs: t.elapsedMs,
      steps: calls.map((s) => ({
        messageId:
          s.messageId && /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(s.messageId)
            ? s.messageId
            : undefined,
        http: s.status,
        platformDelivery: delivery(s),
        omittedInitialArguments: s.omittedArguments,
        elapsedMs: s.elapsedMs
      }))
    },
    null,
    2
  );
}
