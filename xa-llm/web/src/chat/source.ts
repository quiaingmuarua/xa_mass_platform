import { catalogProtocols } from "../shared/protocols";
import type { NativeProtocol } from "../consumption/access";
import { profileSchema, fitsKind, type Profile } from "../shared/modelProfile";
import { accessReasons } from "../shared/api";
import { expireLogin, recheckLogin } from "../identity";
import {
  callerHeaders,
  HttpOriginError,
  TaskApiError,
  type TaskCaller
} from "@/task-caller";

export interface Message {
  role: "user" | "assistant";
  content: string;
}
export interface ChatCatalog {
  consumptionEnabled?: boolean;
  requireQualifiedChannels?: boolean;
  canCreateMembers?: boolean;
  aliases?: Record<string, string[]>;
  desktopAliases?: Record<string, string[]>;
  modelProfiles?: Record<string, Profile>;
  modelProviders?: Record<string, string>;
  modelDisplayNames?: Record<string, string>;
  providerDisplayNames?: Record<string, string>;
  models: string[];
  playgroundModels: string[];
  modelsByProtocol?: Partial<Record<NativeProtocol, string[]>>;
  videoModels?: string[];
  videoEnabled?: boolean;
  defaultModel: string;
}
export interface Diagnostics {
  settlement?: string;
  workerId?: string;
  provider?: string;
  preferredProvider?: string;
  selection?: string;
  cacheRead?: number;
  cacheWrite?: number;
  messageId?: string;
  requestId?: string;
  responseModel?: string;
  inputTokens?: number;
  outputTokens?: number;
  stopReason?: string;
  firstDataMs?: number;
  elapsedMs?: number;
  status?: number;
}
export interface ChatSource {
  catalog(signal: AbortSignal): Promise<ChatCatalog | null>;
  stream(
    model: string,
    messages: Message[],
    signal: AbortSignal,
    trace: Diagnostics,
    text: (chunk: string) => void,
    sessionId?: string,
    keyId?: string,
    expectedChannel?: string
  ): Promise<void>;
}
export const utf8Bytes = (s: string) => new TextEncoder().encode(s).length;

function providerHeader(value: string | null) {
  if (!value) return undefined;
  try {
    return decodeURIComponent(value);
  } catch {
    return undefined;
  }
}

// A text Playground only. Native structured blocks stay on the Messages path.
export async function readReply(
  response: Response,
  trace: Diagnostics,
  text: (chunk: string) => void
) {
  trace.status = response.status;
  trace.messageId = response.headers.get("x-xa-message-id") ?? undefined;
  trace.provider = providerHeader(response.headers.get("x-xa-provider"));
  trace.preferredProvider = providerHeader(
    response.headers.get("x-xa-preferred-provider")
  );
  trace.selection = response.headers.get("x-xa-selection") ?? undefined;
  trace.workerId = response.headers.get("x-xa-worker-id") ?? undefined;
  trace.requestId = response.headers.get("request-id") ?? undefined;
  if (response.status === 413)
    throw new Error("HTTP 413 · 请求过大，请缩短输入或新建会话以减少历史内容。");
  if (response.status === 401)
    throw new Error("HTTP 401 · 请核对登录状态，必要时重新登录。");
  if (response.status === 403) {
    await HttpOriginError.checkDenied(response);
    const code = response.headers.get("X-XA-Access-Reason");
    const hint =
      code && Object.hasOwn(accessReasons, code)
        ? accessReasons[code]
        : "请求被拒绝，请核对模型资格和个人 Key 的渠道分配。";
    throw new Error("HTTP 403 · " + hint);
  }
  if (!response.ok) {
    const reason = response.headers.get("X-XA-Access-Reason");
    const hint =
      reason && Object.hasOwn(accessReasons, reason)
        ? " · " + accessReasons[reason]
        : response.status === 404
          ? " · 未找到请求的资源。请核对调用记录中的渠道和上游请求名，再联系管理员检查地址与型号。"
          : response.status === 503
            ? " · 暂时无法提供服务，请先核对本次调用记录。"
            : "";
    const seconds = Number(response.headers.get("X-XA-Metering-Retry-After"));
    const wait =
      reason === "metering_unavailable" &&
      Number.isInteger(seconds) &&
      seconds > 0 &&
      seconds <= 60
        ? "预计 " + seconds + " 秒后恢复准入。"
        : "";
    throw new Error("HTTP " + response.status + hint + wait);
  }
  if (
    !response.body ||
    response.headers.get("content-type")?.split(";")[0]?.trim() !== "text/event-stream"
  )
    throw new Error("响应类型错误");
  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let buffer = "",
    started = false;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) throw new Error("缺少 message_stop");
      buffer += decoder.decode(value, { stream: true });
      // The Gateway normalizes SSE line endings to LF.
      buffer = buffer.replaceAll("\r\n", "\n");
      for (let end = buffer.indexOf("\n\n"); end >= 0; end = buffer.indexOf("\n\n")) {
        const raw = buffer.slice(0, end);
        buffer = buffer.slice(end + 2);
        const data = raw
          .split("\n")
          .filter((l) => l.startsWith("data:"))
          .map((l) => l.slice(5))
          .join("\n");
        if (!data) continue;
        const event = JSON.parse(data);
        if (event.type === "error") throw new Error(event.error?.type || "推理失败");
        if (event.type === "ping") continue;
        const usage = event.message?.usage ?? event.usage;
        if (usage?.cache_read_input_tokens !== undefined)
          trace.cacheRead = usage.cache_read_input_tokens;
        if (usage?.cache_creation_input_tokens !== undefined)
          trace.cacheWrite = usage.cache_creation_input_tokens;
        if (event.type === "message_start") {
          if (started) throw new Error("重复的 message_start");
          started = true;
          if (typeof event.message?.model === "string")
            trace.responseModel = event.message.model;
          trace.inputTokens = event.message?.usage?.input_tokens;
        } else if (!started) throw new Error("缺少 message_start");
        else if (
          event.type === "content_block_delta" &&
          event.delta?.type === "text_delta" &&
          typeof event.delta.text === "string"
        ) {
          if (event.delta.text) text(event.delta.text);
        } else if (event.type === "message_delta") {
          if (event.delta?.stop_reason) trace.stopReason = event.delta.stop_reason;
          if (event.usage?.input_tokens !== undefined)
            trace.inputTokens = event.usage.input_tokens;
          if (event.usage?.output_tokens !== undefined)
            trace.outputTokens = event.usage.output_tokens;
        } else if (event.type === "message_stop") {
          if (!trace.stopReason) throw new Error("缺少结束原因");
          return;
        }
      }
      if (buffer.length > 1024 * 1024) throw new Error("事件过大");
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function chatApi(caller: TaskCaller, base: string): ChatSource {
  const root = base.replace(/\/$/, "") + "/v1/llm";
  const headers = callerHeaders(caller);
  return {
    async catalog(signal) {
      const response = await fetch(root + "/catalog", {
        headers,
        signal,
        cache: "no-store",
        redirect: "error"
      });
      if (response.status === 404) return null;
      if (response.status === 403) {
        await HttpOriginError.checkDenied(response);
        if (!signal.aborted) await recheckLogin(caller.browser ?? caller.accessKey);
        throw new TaskApiError(403, "当前账号无权读取模型目录");
      }
      if (response.status === 401 && !signal.aborted)
        expireLogin(caller.browser ?? caller.accessKey);
      if (!response.ok) throw new TaskApiError(response.status, "无法读取模型目录");
      const {
        enabled,
        consumptionEnabled,
        requireQualifiedChannels,
        models,
        playgroundModels,
        modelsByProtocol,
        videoModels,
        videoEnabled,
        defaultModel,
        aliases,
        desktopAliases,
        modelProviders,
        modelDisplayNames,
        modelProfiles,
        providerDisplayNames,
        canCreateMembers
      } = await response.json();
      if (enabled !== true) return null;
      if (
        !Array.isArray(models) ||
        !models.every((m) => typeof m === "string" && m.length) ||
        (modelsByProtocol !== undefined &&
          (!catalogProtocols.safeParse(modelsByProtocol).success ||
            Object.values(modelsByProtocol as Record<string, string[]>).some((ids) =>
              ids.some((id) => !models.includes(id))
            ))) ||
        !Array.isArray(playgroundModels) ||
        !playgroundModels.every((m) => models.includes(m)) ||
        (videoEnabled !== undefined && typeof videoEnabled !== "boolean") ||
        (videoModels !== undefined &&
          (!Array.isArray(videoModels) ||
            !videoModels.every(
              (m) => models.includes(m) && !playgroundModels.includes(m)
            ))) ||
        (modelProviders !== undefined &&
          (!modelProviders ||
            typeof modelProviders !== "object" ||
            Array.isArray(modelProviders) ||
            !Object.entries(modelProviders).every(
              ([id, maker]) =>
                models.includes(id) &&
                typeof maker === "string" &&
                /^[a-zA-Z0-9_-]{1,64}$/.test(maker)
            ))) ||
        (modelProfiles !== undefined &&
          (!modelProfiles ||
            typeof modelProfiles !== "object" ||
            Array.isArray(modelProfiles) ||
            !Object.entries(modelProfiles).every(([id, value]) => {
              const parsed = profileSchema.safeParse(value);
              return (
                models.includes(id) &&
                parsed.success &&
                fitsKind(parsed.data, !!videoModels?.includes(id))
              );
            }))) ||
        [modelDisplayNames, providerDisplayNames].some(
          (values, i) =>
            values !== undefined &&
            (!values ||
              typeof values !== "object" ||
              Array.isArray(values) ||
              !Object.entries(values).every(
                ([key, v]) =>
                  typeof v === "string" &&
                  v.length <= 128 &&
                  (i === 0
                    ? models.includes(key)
                    : Object.values(modelProviders ?? {}).includes(key))
              ))
        ) ||
        [aliases, desktopAliases].some(
          (mapping) =>
            mapping !== undefined &&
            (!mapping ||
              typeof mapping !== "object" ||
              Array.isArray(mapping) ||
              !Object.entries(mapping).every(
                ([id, names]) =>
                  models.includes(id) &&
                  Array.isArray(names) &&
                  names.every((name) => typeof name === "string" && name.length)
              ))
        ) ||
        (models.some((id) => !videoModels?.includes(id))
          ? !models.includes(defaultModel) || !!videoModels?.includes(defaultModel)
          : defaultModel !== "")
      )
        throw new Error("模型目录无效");
      return {
        ...(requireQualifiedChannels === true
          ? { requireQualifiedChannels: true }
          : {}),
        ...(consumptionEnabled === true ? { consumptionEnabled: true } : {}),
        models,
        playgroundModels,
        ...(modelsByProtocol ? { modelsByProtocol } : {}),
        ...(videoModels?.length ? { videoModels } : {}),
        ...(videoEnabled ? { videoEnabled: true } : {}),
        defaultModel,
        aliases,
        desktopAliases,
        modelProviders,
        modelDisplayNames,
        modelProfiles,
        providerDisplayNames,
        ...(canCreateMembers === true
          ? {
              canCreateMembers: true
            }
          : {})
      };
    },
    async stream(
      model,
      messages,
      signal,
      trace,
      text,
      sessionId,
      keyId,
      expectedChannel
    ) {
      if (!keyId || !expectedChannel)
        throw new Error("请选择个人 API Key 并核对消费渠道");
      const response = await fetch(root + "/playground/messages", {
        method: "POST",
        headers: {
          ...headers,
          "X-XA-Consumption-Key-Id": keyId,
          "X-XA-Expected-Channel": expectedChannel,
          "Content-Type": "application/json",
          Accept: "text/event-stream",
          ...(sessionId ? { "X-XA-Session-Id": sessionId } : {}),
          "anthropic-version": "2023-06-01"
        },
        signal,
        redirect: "error",
        cache: "no-store",
        body: JSON.stringify({ model, messages, max_tokens: 1024, stream: true })
      });
      if (
        response.status === 401 &&
        response.headers.has("WWW-Authenticate") &&
        !signal.aborted
      )
        expireLogin(caller.browser ?? caller.accessKey);
      await readReply(response, trace, text);
    }
  };
}
