import { callerHeaders, TaskApiError, type TaskCaller } from "@/task-caller";

export interface Message {
  role: "user" | "assistant";
  content: string;
}

export interface ChatSource {
  available(signal: AbortSignal): Promise<boolean>;
  stream(
    id: string,
    messages: Message[],
    signal: AbortSignal,
    append: (text: string) => void
  ): Promise<void>;
  cancel(id: string): Promise<void>;
}

const encoder = new TextEncoder();
export const utf8Bytes = (text: string) => encoder.encode(text).byteLength;

async function readReply(response: Response, append: (text: string) => void) {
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
      if (done) throw new Error("回复在完成前中断");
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
        const body = JSON.parse(
          fields.map((line) => line.slice(5).trimStart()).join("\n")
        );
        if (event === "data" && body.seq === seq + 1 && typeof body.data === "string") {
          seq++;
          bytes += utf8Bytes(body.data);
          append(body.data);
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
          return;
        } else {
          throw new Error("回复不完整");
        }
      }
      if (buffer.length > 256 * 1024) throw new Error("回复事件过长");
    }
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
    async available(signal) {
      const response = await fetch(root + "/catalog", {
        headers,
        signal,
        cache: "no-store"
      });
      if (response.status === 404 || response.status === 403) return false;
      if (!response.ok) throw new TaskApiError(response.status, "无法读取 Chat 配置");
      return (await response.json()).enabled === true;
    },
    async stream(id, messages, signal, append) {
      const response = await fetch(turn(id), {
        method: "POST",
        headers: {
          ...headers,
          "Content-Type": "application/json",
          Accept: "text/event-stream"
        },
        signal,
        cache: "no-store",
        body: JSON.stringify({ messages })
      });
      await readReply(response, append);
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
