import { ref } from "vue";
import {
  ChatStreamError,
  utf8Bytes,
  type ChatObservation,
  type ChatSource
} from "./source";

const scenarios = [
  { id: "complete", label: "正常流式" },
  { id: "upstream", label: "上游 HTTP 503" },
  { id: "disconnect", label: "收到首段后断流" },
  { id: "deadline", label: "等待派发后截止" }
] as const;

export interface ChatMockControls {
  readonly scenarios: typeof scenarios;
  readonly scenario: (typeof scenarios)[number]["id"];
  selectScenario(value: string): void;
}

function wait(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    if (signal.aborted) {
      reject(signal.reason);
      return;
    }
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", abort);
      resolve();
    }, ms);
    function abort() {
      clearTimeout(timer);
      reject(signal.reason);
    }
    signal.addEventListener("abort", abort, { once: true });
  });
}

export function createChatMock() {
  const selected = ref<ChatMockControls["scenario"]>("complete");
  const controls: ChatMockControls = {
    scenarios,
    get scenario() {
      return selected.value;
    },
    selectScenario(value) {
      const scenario = scenarios.find((option) => option.id === value);
      if (scenario) selected.value = scenario.id;
    }
  };
  const models = ["qwen3-0.6b", "qwen3-1.7b"];
  const active = new Map<string, AbortController>();
  let nextSmallWorker = 0;

  async function play(
    id: string,
    model: string,
    signal: AbortSignal,
    observe: (event: ChatObservation) => void
  ) {
    const scenario = selected.value;
    const started = performance.now();
    const atMs = () => Math.round(performance.now() - started);
    await wait(95, signal);
    observe({ type: "http", status: 200, messageId: `mock-item-${id.slice(0, 8)}` });
    observe({ type: "trace", frame: { stage: "admitted", atMs: atMs() } });
    if (scenario === "deadline") {
      await wait(700, signal);
      throw new ChatStreamError("deadline");
    }

    const small = model === models[0];
    const workerId = small
      ? `mock-worker-${nextSmallWorker++ % 2 === 0 ? "alpha" : "beta"}`
      : "mock-worker-gamma";
    const provider = small ? "mock-provider-a" : "mock-provider-b";
    await wait(120, signal);
    observe({
      type: "trace",
      frame: { stage: "worker_bound", atMs: atMs(), workerId }
    });
    observe({
      type: "trace",
      frame: { stage: "upstream_started", atMs: atMs(), workerId, provider }
    });
    await wait(210, signal);
    observe({
      type: "trace",
      frame: {
        stage: "upstream_response",
        atMs: atMs(),
        workerId,
        provider,
        status: scenario === "upstream" ? 503 : 200
      }
    });
    if (scenario === "upstream") {
      observe({
        type: "trace",
        frame: {
          stage: "worker_failure",
          atMs: atMs(),
          workerId,
          provider,
          cause: "http_status"
        }
      });
      throw new ChatStreamError("upstream_failed");
    }

    const chunks = [
      "你好。",
      "这是一段",
      "模拟流式输出。\n",
      "可以在生成时",
      "点击停止，",
      "查看保留的输出。"
    ];
    let seq = 0;
    for (const text of chunks) {
      await wait(520, signal);
      observe({ type: "data", seq: ++seq, text });
      if (scenario === "disconnect" && seq === 2) {
        throw new ChatStreamError("stream_eof");
      }
    }
    const output = chunks.join("");
    const digest = await crypto.subtle.digest(
      "SHA-256",
      new TextEncoder().encode(output)
    );
    signal.throwIfAborted();
    return {
      workerId,
      lastSeq: seq,
      bytes: utf8Bytes(output),
      sha256: Array.from(new Uint8Array(digest), (byte) =>
        byte.toString(16).padStart(2, "0")
      ).join("")
    };
  }

  const source: ChatSource = {
    async catalog() {
      return { models, defaultModel: models[0]! };
    },
    async stream(id, model, _messages, signal, observe) {
      const stop = new AbortController();
      active.set(id, stop);
      try {
        return await play(id, model, AbortSignal.any([signal, stop.signal]), observe);
      } finally {
        active.delete(id);
      }
    },
    async cancel(id) {
      active.get(id)?.abort(new ChatStreamError("cancelled"));
    }
  };

  return { controls, source };
}
