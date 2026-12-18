import { ref } from "vue";
import { readReply, type ChatSource } from "./source";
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
    async stream(model, messages, signal, trace, text) {
      const scenario = active.value;
      const parts = [
        { type: "message_start", message: { usage: { input_tokens: 12 } } },
        ...["已收到消息。", "当前模型为 " + model + "。"].map((chunk) => ({
          type: "content_block_delta",
          delta: { type: "text_delta", text: chunk }
        })),
        {
          type: "message_delta",
          delta: { stop_reason: "end_turn" },
          usage: { output_tokens: 10 }
        },
        { type: "message_stop" }
      ];
      if (scenario === "disconnect") parts.splice(2);
      const stream = new ReadableStream({
        async pull(c) {
          await new Promise((resolve) => setTimeout(resolve, 300));
          signal.throwIfAborted();
          const part = parts.shift();
          if (part)
            c.enqueue(
              new TextEncoder().encode(
                "event: " + part.type + "\ndata: " + JSON.stringify(part) + "\n\n"
              )
            );
          else c.close();
        }
      });
      await readReply(
        new Response(stream, {
          status: scenario === "upstream" ? 503 : 200,
          headers: {
            "Content-Type": "text/event-stream",
            "X-XA-Worker-Id": trace.workerId ?? "mock-worker",
            "X-XA-Message-Id": crypto.randomUUID()
          }
        }),
        trace,
        text
      );
    }
  };
  return { controls, source };
}
