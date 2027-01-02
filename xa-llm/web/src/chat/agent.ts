import {
  ToolLoopAgent,
  JSONParseError,
  TypeValidationError,
  asSchema,
  isStepCount,
  wrapLanguageModel,
  type ModelMessage,
  type ToolSet,
  type LanguageModelMiddleware,
  type LanguageModelUsage
} from "ai";
import type { FailureStage } from "./report";

export type AgentEvent =
  | { type: "step"; index: number }
  | { type: "omitted-arguments" }
  | { type: "text"; text: string }
  | { type: "tool"; id: string; name: string; input: unknown }
  | { type: "result"; id: string; output: unknown; ms: number }
  | { type: "end"; usage: LanguageModelUsage; reason: string; model: string };

export class RunFailure extends Error {
  constructor(
    message: string,
    readonly stage: FailureStage = "unknown"
  ) {
    super(message);
  }
}

// The provider parses the wire. Hold only its finish marker until EOF, so invalid
// batches or truncated streams cannot start even the first tool in a parallel set.
function guard(
  tools: ToolSet,
  calls: Set<string>,
  last: () => boolean,
  emit: (event: AgentEvent) => void
): LanguageModelMiddleware {
  return {
    async wrapStream({ doStream }) {
      const result = await doStream();
      type Part = typeof result.stream extends ReadableStream<infer P> ? P : never;
      let finish: Extract<Part, { type: "finish" }> | undefined;
      let count = 0;
      let started = false;
      let terminal: string | undefined;
      let ended = false;
      const pending = new Set<string>();
      return {
        ...result,
        stream: result.stream.pipeThrough(
          new TransformStream<Part, Part>({
            async transform(part, out) {
              if (
                part.type === "error" &&
                (TypeValidationError.isInstance(part.error) ||
                  JSONParseError.isInstance(part.error))
              )
                throw new RunFailure("浏览器无法解析模型响应事件", "protocol_decode");
              if (finish || part.type === "error")
                throw new RunFailure("模型响应未完整交付", "stream");
              // The SDK can normalize response.incomplete to "tool-calls" and
              // collapse duplicate terminals. Inspect its decoded events here;
              // never forward raw data into the application or model history.
              if (part.type === "raw") {
                const event = part.rawValue as {
                  type?: string;
                  response?: { status?: string };
                  item?: { type?: string; status?: string; arguments?: unknown };
                };
                const type = event?.type;
                if (
                  type === "response.output_item.added" &&
                  event.item?.type === "function_call" &&
                  event.item.arguments === undefined
                ) {
                  if (event.item.status !== "in_progress")
                    throw new RunFailure("工具开始事件不完整", "protocol_decode");
                  emit({ type: "omitted-arguments" });
                }
                if (
                  ended ||
                  type === "response.incomplete" ||
                  type === "response.failed" ||
                  type === "error"
                )
                  throw new RunFailure("模型响应未完整交付", "stream");
                if (type === "response.created") terminal = "response.completed";
                if (type === "message_start") terminal = "message_stop";
                if (type === "response.completed" || type === "message_stop") {
                  if (
                    terminal !== type ||
                    (event.response?.status && event.response.status !== "completed")
                  )
                    throw new RunFailure("模型终态不匹配", "protocol_decode");
                  ended = true;
                }
                return;
              }
              if (part.type === "response-metadata") started = true;
              if (!started && (part.type === "text-delta" || part.type === "tool-call"))
                throw new RunFailure("缺少模型响应起始事件", "protocol_decode");
              if (part.type === "tool-input-start") {
                if (pending.has(part.id))
                  throw new RunFailure("工具调用重复", "protocol_decode");
                pending.add(part.id);
              }
              if (part.type === "tool-call") {
                if (last() || calls.size >= 12) throw new RunFailure("已达到执行上限");
                const { toolCallId: id, toolName: name } = part;
                if (
                  !id ||
                  calls.has(id) ||
                  (terminal === "response.completed" && !pending.has(id)) ||
                  !Object.hasOwn(tools, name) ||
                  !tools[name]?.execute ||
                  part.providerExecuted
                )
                  throw new RunFailure("工具或调用标识不匹配", "protocol_decode");
                const schema = asSchema(tools[name].inputSchema);
                const valid = await schema.validate?.(JSON.parse(part.input));
                if (!valid?.success)
                  throw new RunFailure("工具参数无效", "protocol_decode");
                pending.delete(id);
                calls.add(id);
                count++;
              }
              if (part.type === "finish") finish = part;
              else out.enqueue(part);
            },
            flush(out) {
              if (
                !started ||
                (terminal && !ended) ||
                !finish ||
                pending.size ||
                finish.finishReason.unified !== (count ? "tool-calls" : "stop")
              )
                throw new RunFailure("响应中断、超限或工具参数不完整", "stream");
              out.enqueue(finish);
            }
          })
        )
      };
    }
  };
}

export async function runAgent(input: {
  model: Parameters<typeof wrapLanguageModel>[0]["model"];
  messages: ModelMessage[];
  tools?: ToolSet;
  maxOutputTokens?: number;
  instructions?: string;
  signal: AbortSignal;
  emit: (event: AgentEvent) => void;
}) {
  const { messages, emit, tools = {} } = input;
  const enabled = Object.keys(tools).length > 0;
  const steps = enabled ? 6 : 1;
  const controller = new AbortController();
  const signal = AbortSignal.any([
    input.signal,
    controller.signal,
    AbortSignal.timeout(120_000)
  ]);
  const calls = new Set<string>();
  let index = 0;
  let failure: RunFailure | undefined;
  const agent = new ToolLoopAgent({
    model: wrapLanguageModel({
      model: input.model,
      middleware: guard(tools, calls, () => index === steps, emit)
    }),
    instructions: input.instructions,
    tools,
    toolCallConcurrency: 3,
    maxOutputTokens: Math.min(input.maxOutputTokens ?? Infinity, enabled ? 4096 : 1024),
    maxRetries: 0,
    stopWhen: isStepCount(steps),
    providerOptions: { openai: { store: false, strictJsonSchema: false } },
    include: { requestBody: false, responseBody: false, rawChunks: true },
    onError: ({ error }) => {
      if (error instanceof RunFailure) failure = error;
    },
    onWarning: () => {},
    prepareStep({ stepNumber, messages }) {
      signal.throwIfAborted();
      if (failure) throw failure;
      if (stepNumber >= steps) throw new RunFailure("已达到执行上限");
      if (new TextEncoder().encode(JSON.stringify(messages)).length > 256 * 1024)
        throw new RunFailure("上下文超过 256 KiB，请新建会话");
      index = stepNumber + 1;
      emit({ type: "step", index });
      return index === steps || calls.size === 12 ? { activeTools: [] } : {};
    },
    onToolExecutionStart({ toolCall }) {
      signal.throwIfAborted();
      emit({
        type: "tool",
        id: toolCall.toolCallId,
        name: toolCall.toolName,
        input: toolCall.input
      });
    },
    onToolExecutionEnd({ toolOutput, toolCall, toolExecutionMs }) {
      if (toolOutput.type === "tool-error") {
        failure = new RunFailure("本地工具执行失败", "tool");
        controller.abort();
      } else if (toolOutput.type === "tool-result")
        emit({
          type: "result",
          id: toolCall.toolCallId,
          output: toolOutput.output,
          ms: Math.round(toolExecutionMs)
        });
    }
  });
  try {
    const result = await agent.stream({ messages, abortSignal: signal });
    let complete = false;
    let answer = "";
    for await (const part of result.fullStream) {
      signal.throwIfAborted();
      switch (part.type) {
        case "start-step":
          answer = "";
          break;
        case "text-delta":
          answer += part.text;
          emit({ type: "text", text: part.text });
          break;
        case "tool-call":
          if (part.invalid) throw new RunFailure("工具参数无效", "protocol_decode");
          break;
        case "tool-error":
          throw new RunFailure("本地工具执行失败", "tool");
        case "finish-step":
          emit({
            type: "end",
            usage: part.usage,
            model: part.response.modelId,
            reason: part.rawFinishReason ?? part.finishReason
          });
          break;
        case "finish":
          complete = part.finishReason === "stop" && !!answer.trim();
          break;
        case "error":
          throw part.error;
        case "abort":
          throw new RunFailure("执行已中断");
      }
    }
    if (!complete) throw new RunFailure("没有收到完整回答", "stream");
    // response.messages contains only the final step. Keep complete call/result pairs for follow-ups.
    return await result.responseMessages;
  } catch (error) {
    if (failure) throw failure;
    if (error instanceof SyntaxError)
      throw new RunFailure("浏览器无法解析工具参数", "protocol_decode");
    if (signal.aborted)
      throw new RunFailure(input.signal.aborted ? "已停止接收" : "已达到执行时间上限");
    throw error instanceof RunFailure ? error : new RunFailure("模型响应未完整交付");
  } finally {
    controller.abort();
  }
}
