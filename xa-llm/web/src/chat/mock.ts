import { ref } from "vue";
import type { ChatSource, Diagnostics, TextProtocol } from "./source";
const scenarios = [
  { id: "complete", label: "正常流式" },
  { id: "upstream", label: "上游 HTTP 503" },
  { id: "disconnect", label: "收到首段后断流" }
];
export interface ChatMockControls {
  readonly scenarios: typeof scenarios;
  readonly scenario: string;
  selectScenario(value: string): void;
}

// Simulate the remote model only. The same SDK parses each native event, runs
// the tools in the page and serializes the next provider request.
export function reply(
  body: Record<string, unknown>,
  protocol: TextProtocol,
  step: number
) {
  const responses = protocol === "openai_responses";
  const model = String(body.model);
  const id = crypto.randomUUID();
  const calls: { name: string; args: object; id: string }[] = [];
  const ask = (name: string, args: object) =>
    calls.push({ name, args, id: "call_" + crypto.randomUUID() });
  let chunks = ["已收到消息。", "当前模型为 " + model + "。"];
  if (Array.isArray(body.tools) && body.tools.length) {
    const input = (responses ? body.input : body.messages) as Record<string, unknown>[];
    if (step === 1) ask("describe_data", {});
    else {
      const outputs = responses
        ? input.filter((m) => m.type === "function_call_output").map((m) => m.output)
        : (input.at(-1)?.content as Record<string, unknown>[])
            .filter((m) => m.type === "tool_result")
            .map((m) => m.content);
      if (!outputs.length) throw new Error("未收到工具结果");
      const last = JSON.parse(String(outputs.at(-1)));
      if (step === 2) {
        const number = last.fields.find(
          (f: { type: string }) => f.type === "number"
        )?.name;
        const category = last.fields.find(
          (f: { name: string; type: string }) => f.type === "string" && f.name !== "id"
        )?.name;
        if (number)
          ask("aggregate_rows", {
            field: number,
            operation: "sum",
            groupBy: category ?? null,
            where: null
          });
        ask("query_rows", {
          where: null,
          sort: number ?? null,
          descending: true,
          offset: 0,
          limit: 1
        });
      } else {
        const result =
          outputs.length >= 2 ? JSON.parse(String(outputs.at(-2))) : undefined;
        const totals = Array.isArray(result)
          ? result.map((v) => (v.group ?? "合计") + " " + v.value).join("，")
          : "";
        const top = last.rows?.[0]?.id;
        chunks = [
          "模拟分析 · 已查询 " + last.total + " 条记录。",
          totals.slice(0, 512) +
            (top ? "。首条记录编号 " + String(top).slice(0, 64) : "")
        ];
      }
    }
  }
  const events: Record<string, unknown>[] = [];
  const send = (type: string, data: object = {}) => events.push({ type, ...data });
  const answer = calls.length ? "" : chunks.join("");
  if (responses) {
    send("response.created", {
      response: {
        id,
        model,
        status: "in_progress",
        created_at: Math.floor(Date.now() / 1000)
      }
    });
    const output: object[] = [];
    if (answer) {
      const item = { id: "msg_" + id, type: "message", role: "assistant" };
      const meta = { output_index: 0, content_index: 0, item_id: item.id };
      send("response.output_item.added", {
        output_index: 0,
        item: { ...item, content: [] }
      });
      send("response.content_part.added", {
        ...meta,
        part: { type: "output_text", text: "", annotations: [] }
      });
      for (const delta of chunks)
        send("response.output_text.delta", { ...meta, delta });
      send("response.output_text.done", { ...meta, text: answer });
      const part = { type: "output_text", text: answer, annotations: [] };
      send("response.content_part.done", { ...meta, part });
      output.push({ ...item, status: "completed", content: [part] });
      send("response.output_item.done", { output_index: 0, item: output[0] });
    }
    calls.forEach((c, i) => {
      const item = {
        id: "fc_" + c.id,
        type: "function_call",
        name: c.name,
        call_id: c.id
      };
      const args = JSON.stringify(c.args);
      send("response.output_item.added", {
        output_index: i,
        item: { ...item, arguments: "", status: "in_progress" }
      });
      send("response.function_call_arguments.delta", {
        output_index: i,
        item_id: item.id,
        delta: args
      });
      send("response.function_call_arguments.done", {
        output_index: i,
        item_id: item.id,
        arguments: args
      });
      output.push({ ...item, arguments: args, status: "completed" });
      send("response.output_item.done", { output_index: i, item: output[i] });
    });
    send("response.completed", {
      response: {
        id,
        model,
        status: "completed",
        output,
        usage: { input_tokens: 12, output_tokens: 10, total_tokens: 22 }
      }
    });
  } else {
    send("message_start", {
      message: {
        type: "message",
        id,
        role: "assistant",
        model,
        content: [],
        usage: { input_tokens: 12, output_tokens: 0 }
      }
    });
    if (answer) {
      send("content_block_start", {
        index: 0,
        content_block: { type: "text", text: "" }
      });
      for (const text of chunks)
        send("content_block_delta", { index: 0, delta: { type: "text_delta", text } });
      send("content_block_stop", { index: 0 });
    }
    calls.forEach((c, index) => {
      send("content_block_start", {
        index,
        content_block: { type: "tool_use", id: c.id, name: c.name, input: {} }
      });
      send("content_block_delta", {
        index,
        delta: { type: "input_json_delta", partial_json: JSON.stringify(c.args) }
      });
      send("content_block_stop", { index });
    });
    send("message_delta", {
      delta: { stop_reason: calls.length ? "tool_use" : "end_turn" },
      usage: { output_tokens: 10 }
    });
    send("message_stop");
  }
  return events.map(
    (event, sequence_number) =>
      "event: " +
      event.type +
      "\ndata: " +
      JSON.stringify(responses ? { ...event, sequence_number } : event) +
      "\n\n"
  );
}

export function mockResponse(
  body: Record<string, unknown>,
  protocol: TextProtocol,
  step: number,
  signal: AbortSignal,
  scenario: string,
  trace: Diagnostics,
  finish?: (success: boolean) => void
) {
  const events = reply(body, protocol, step);
  const mid = (trace.messageId = crypto.randomUUID());
  if (scenario === "upstream") {
    trace.status = 503;
    trace.failure = "upstream";
    finish?.(false);
    return new Response(null, { status: 503, headers: { "x-xa-message-id": mid } });
  }
  if (scenario === "disconnect") events.splice(-1);
  let done = false;
  function end(ok = false) {
    if (done) return;
    done = true;
    signal.removeEventListener("abort", aborted);
    finish?.(ok);
  }
  function aborted() {
    end();
  }
  signal.addEventListener("abort", aborted, { once: true });
  const bodyStream = new ReadableStream({
    async pull(c) {
      await new Promise((r) => setTimeout(r, 80));
      signal.throwIfAborted();
      const event = events.shift();
      if (event) c.enqueue(new TextEncoder().encode(event));
      if (!events.length) {
        end(scenario !== "disconnect");
        c.close();
      }
    },
    cancel: aborted
  });
  return new Response(bodyStream, {
    headers: {
      "content-type": "text/event-stream",
      "x-xa-message-id": mid,
      "x-xa-worker-id": trace.workerId ?? "mock-worker"
    }
  });
}

export function createChatMock() {
  const active = ref("complete");
  const controls: ChatMockControls = {
    scenarios,
    get scenario() {
      return active.value;
    },
    selectScenario(value) {
      active.value = value;
    }
  };
  const source: ChatSource = {
    async catalog() {
      return {
        models: ["qwen3-0.6b", "qwen3-1.7b"],
        playgroundModels: ["qwen3-0.6b", "qwen3-1.7b"],
        defaultModel: "qwen3-0.6b"
      };
    },
    async stream(
      model,
      messages,
      signal,
      trace,
      text,
      session,
      key,
      channel,
      task = { protocol: "anthropic_messages", steps: [trace], tools: [] }
    ) {
      const { execute } = await import("./gateway");
      return execute(
        "/api/v1/llm",
        model,
        messages,
        signal,
        trace,
        text,
        session,
        key,
        channel,
        task,
        async (body, step, s) =>
          mockResponse(body, task.protocol, task.steps.length, s, active.value, step)
      );
    }
  };
  return { source, controls };
}
