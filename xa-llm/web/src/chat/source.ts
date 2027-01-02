import type { ModelMessage } from "ai";
import type { Rows } from "./data-tools";
import type { FailureStage } from "./report";
import { cacheInput } from "../shared/tokens";
import { catalogProtocols } from "../shared/protocols";
import type { NativeProtocol } from "../consumption/access";
import { profileSchema, fitsKind, type Profile } from "../shared/modelProfile";
import { expireLogin, recheckLogin } from "../identity";
import {
  callerHeaders,
  HttpOriginError,
  TaskApiError,
  type TaskCaller
} from "@/task-caller";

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
  sent?: boolean;
  failure?: FailureStage;
  omittedArguments?: boolean;
  ordinaryInput?: number;
  unpriced?: boolean;
  settlement?: string;
  verified?: boolean;
  lookup?: "pending" | "unavailable" | "mismatch";
  debited?: string;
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
export type TextProtocol = "anthropic_messages" | "openai_responses";
export interface LocalTool {
  id: string;
  name: string;
  input?: unknown;
  output?: unknown;
  ms?: number;
}
export interface TaskOptions {
  protocol: TextProtocol;
  maxOutputTokens?: number;
  secret?: string;
  authorization?: string;
  steps: Diagnostics[];
  tools: LocalTool[];
  data?: Rows;
  history?: (messages: ModelMessage[]) => void;
  forget?: () => void;
}
export interface ChatSource {
  personalBearer?: boolean;
  reconcile?: (
    step: Diagnostics,
    key: string,
    model: string,
    channel: string,
    protocol: TextProtocol,
    signal: AbortSignal
  ) => Promise<void>;
  catalog(signal: AbortSignal): Promise<ChatCatalog | null>;
  stream(
    model: string,
    messages: ModelMessage[],
    signal: AbortSignal,
    trace: Diagnostics,
    text: (chunk: string) => void,
    sessionId?: string,
    keyId?: string,
    expectedChannel?: string,
    task?: TaskOptions
  ): Promise<void>;
}
export const utf8Bytes = (s: string) => new TextEncoder().encode(s).length;

export function chatApi(caller: TaskCaller, base: string): ChatSource {
  const root = base.replace(/\/$/, "") + "/v1/llm";
  const headers = callerHeaders(caller);
  return {
    personalBearer: true,
    async reconcile(step, key, model, channel, protocol, signal) {
      if (!step.messageId) return;
      const { historySchema, debitLabels, matchesDelivery, confirmedDelivery } =
        await import("../usage/history");
      step.lookup = "pending";
      const url =
        root +
        "/usage/history?scope=me&messageId=" +
        encodeURIComponent(step.messageId);
      for (let i = 0; i < 2; i++) {
        if (i) await new Promise((resolve) => setTimeout(resolve, 350));
        signal.throwIfAborted();
        const response = await fetch(url, {
          headers,
          signal,
          cache: "no-store",
          redirect: "error"
        });
        if (!response.ok) {
          step.lookup = "unavailable";
          return;
        }
        const { rows } = historySchema.parse(await response.json());
        if (signal.aborted) return;
        if (!rows.length) continue;
        const line = rows[0]!;
        if (
          rows.length !== 1 ||
          !matchesDelivery(line, {
            messageId: step.messageId,
            keyId: key,
            model,
            channel,
            entry: protocol === "openai_responses" ? "responses" : "native"
          })
        ) {
          step.lookup = "mismatch";
          return;
        }
        step.lookup = undefined;
        step.verified = confirmedDelivery(line.call);
        const { tokens, outcome, reason } = line.call;
        step.ordinaryInput = tokens.input ?? undefined;
        step.inputTokens ??= cacheInput(line.call)?.total;
        step.outputTokens ??= tokens.output ?? undefined;
        step.cacheRead ??= tokens.cacheRead ?? undefined;
        step.cacheWrite ??= tokens.cacheCreation ?? undefined;
        step.unpriced = line.consumptionPricing === "unpriced";
        if (!step.verified) {
          if (outcome === "timeout")
            step.failure = reason === "binding" ? "binding" : "timeout";
          else if (outcome === "upstream_error") step.failure = "upstream";
          else if (outcome === "rejected") step.failure = "admission";
          else if (outcome === "execution_error") step.failure = "execution";
          else if (outcome === "interrupted") step.failure = "stream";
          else step.failure ??= "unknown";
        }
        if (line.debitStatus === "charged" && line.debitedPoints != null) {
          step.debited = line.debitedPoints;
          step.settlement = "已扣款 " + step.debited + " 积分";
        } else if (line.debitStatus) step.settlement = debitLabels[line.debitStatus];
        return;
      }
    },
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
      channel,
      task
    ) {
      if (!task?.secret) throw new Error("请输入所选个人 API Key");
      const { execute } = await import("./gateway");
      signal.throwIfAborted();
      await execute(
        root,
        model,
        messages,
        signal,
        trace,
        text,
        sessionId,
        keyId,
        channel,
        task
      );
    }
  };
}
