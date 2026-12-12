import { callerHeaders, TaskApiError, type TaskCaller } from "@/task-caller";

export interface Message {
  role: "user" | "assistant";
  content: string;
}

export interface ChatCatalog {
  models: string[];
  defaultModel: string;
}

export interface ChatReceipt {
  workerId: string;
  lastSeq: number;
  bytes: number;
  sha256: string;
}

export type ChatTrace = { atMs: number } & (
  | { stage: "admitted" }
  | { stage: "worker_bound"; workerId: string }
  | { stage: "upstream_started"; workerId: string; provider?: string }
  | { stage: "upstream_response"; workerId: string; provider?: string; status: number }
  | { stage: "worker_failure"; workerId: string; provider?: string; cause: string }
);

export type ChatObservation =
  | { type: "http"; status: number; messageId: string | null }
  | { type: "data"; seq: number; text: string }
  | { type: "trace"; frame: ChatTrace };

export class ChatStreamError extends Error {
  constructor(readonly reason: string) {
    super("回复不完整");
  }
}

export interface ChatSource {
  catalog(signal: AbortSignal): Promise<ChatCatalog | null>;
  stream(
    id: string,
    model: string,
    messages: Message[],
    signal: AbortSignal,
    observe: (event: ChatObservation) => void
  ): Promise<ChatReceipt>;
  cancel(id: string): Promise<void>;
}

const encoder = new TextEncoder();
export const utf8Bytes = (text: string) => encoder.encode(text).byteLength;

function readTrace(json: string): ChatTrace | undefined {
  if (json.length > 1024) return;
  let value: unknown;
  try {
    value = JSON.parse(json);
  } catch {
    return;
  }
  if (!value || typeof value !== "object") return;
  const { stage, atMs, workerId, provider, status, cause } = value as Record<
    string,
    unknown
  >;
  if (typeof atMs !== "number" || !Number.isSafeInteger(atMs) || atMs < 0) return;
  if (stage === "admitted") return { stage, atMs };
  if (typeof workerId !== "string" || !workerId || workerId.length > 128) return;
  if (stage === "worker_bound") return { stage, atMs, workerId };
  if (
    provider !== undefined &&
    (typeof provider !== "string" || !/^[a-z0-9-]{1,40}$/.test(provider))
  )
    return;
  if (stage === "upstream_started") return { stage, atMs, workerId, provider };
  if (
    stage === "upstream_response" &&
    typeof status === "number" &&
    Number.isInteger(status) &&
    status >= 100 &&
    status <= 599
  )
    return { stage, atMs, workerId, provider, status };
  if (
    stage === "worker_failure" &&
    typeof cause === "string" &&
    /^[a-z_]{1,40}$/.test(cause)
  )
    return { stage, atMs, workerId, provider, cause };
}

async function readReply(
  response: Response,
  observe: (event: ChatObservation) => void
): Promise<ChatReceipt> {
  if (
    !response.ok ||
    !response.body ||
    response.headers.get("content-type")?.split(";")[0]?.trim() !== "text/event-stream"
  )
    throw new TaskApiError(response.status, "未收到 Chat 数据流");

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let buffer = "";
  let seq = 0;
  let bytes = 0;
  // The Scenario emits one JSON data line per SSE event. Comments keep their ordinary SSE meaning.
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) throw new ChatStreamError("stream_eof");
      buffer += decoder.decode(value, { stream: true });
      let boundary: RegExpExecArray | null;
      while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
        const frame = buffer.slice(0, boundary.index);
        buffer = buffer.slice(boundary.index + boundary[0].length);
        const lines = frame.split(/\r?\n/);
        const fields = lines.filter((line) => line.startsWith("data:"));
        if (!fields.length) continue;
        const event = lines
          .find((line) => line.startsWith("event:"))
          ?.slice(6)
          .trim();
        const json = fields.map((line) => line.slice(5).trimStart()).join("\n");
        if (event === "trace") {
          const trace = readTrace(json);
          if (trace) observe({ type: "trace", frame: trace });
          continue;
        }
        const body = JSON.parse(json);
        if (!body || typeof body !== "object")
          throw new ChatStreamError("invalid_stream");
        if (event === "data" && body.seq === seq + 1 && typeof body.data === "string") {
          seq++;
          bytes += utf8Bytes(body.data);
          observe({ type: "data", seq, text: body.data });
        } else if (
          event === "complete" &&
          body.lastSeq === seq &&
          body.bytes === bytes &&
          typeof body.workerId === "string" &&
          body.workerId &&
          typeof body.sha256 === "string" &&
          /^[a-f0-9]{64}$/.test(body.sha256)
        ) {
          // The Server verifies the digest of all flushed data against the bound Worker's receipt.
          return {
            workerId: body.workerId,
            lastSeq: seq,
            bytes,
            sha256: body.sha256
          };
        } else if (event === "error" && typeof body.reason === "string") {
          throw new ChatStreamError(body.reason);
        } else {
          throw new ChatStreamError("invalid_stream");
        }
      }
      if (buffer.length > 256 * 1024) throw new ChatStreamError("invalid_stream");
    }
  } catch (error) {
    if (error instanceof SyntaxError) throw new ChatStreamError("invalid_stream");
    throw error;
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function chatApi(caller: TaskCaller, base: string): ChatSource {
  const root = base.replace(/\/$/, "") + "/v1/chat";
  const headers = callerHeaders(caller);
  const turn = (id: string) => root + "/turns/" + encodeURIComponent(id);
  return {
    async catalog(signal) {
      const response = await fetch(root + "/catalog", {
        headers,
        signal,
        cache: "no-store"
      });
      if (response.status === 404 || response.status === 403) return null;
      if (!response.ok) throw new TaskApiError(response.status, "无法读取 Chat 配置");
      const { enabled, models, defaultModel } = await response.json();
      if (enabled !== true) return null;
      if (
        !Array.isArray(models) ||
        !models.every((model) => typeof model === "string" && model.length > 0) ||
        typeof defaultModel !== "string" ||
        !models.includes(defaultModel)
      )
        throw new Error("Chat 模型配置无效");
      return { models, defaultModel };
    },
    async stream(id, model, messages, signal, observe) {
      const response = await fetch(turn(id), {
        method: "POST",
        headers: {
          ...headers,
          "Content-Type": "application/json",
          Accept: "text/event-stream"
        },
        signal,
        cache: "no-store",
        body: JSON.stringify({ model, messages })
      });
      observe({
        type: "http",
        status: response.status,
        messageId: response.headers.get("X-XA-Message-Id")
      });
      return readReply(response, observe);
    },
    async cancel(id) {
      const response = await fetch(turn(id), {
        method: "DELETE",
        headers,
        signal: AbortSignal.timeout(5000)
      });
      if (!response.ok) throw new TaskApiError(response.status, "停止请求未确认");
    }
  };
}
