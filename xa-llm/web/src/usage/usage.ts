import { expireLogin } from "../identity";
import { workspaceRequest, type WorkspaceTransport } from "../shared/api";
import { callerHeaders, type TaskCaller } from "@/task-caller";

export const results = {
  completed: "成功",
  rejected: "拒绝",
  timeout: "超时",
  upstream_error: "上游错误",
  execution_error: "执行错误",
  interrupted: "中断",
  unknown: "未知"
};
export const choices = {
  independent: "独立",
  initial: "首次",
  reused: "复用",
  borrowed: "借用"
};
export const entryNames = {
  native: "原生 API",
  responses: "OpenAI Responses",
  desktop: "客户端兼容",
  playground: "Playground"
} as const;
// Actual identities are always a Host/instance pair.
export const unassigned = "unassigned";
export function deliveredChannel(call: Call) {
  return call.actualApiProvider && call.actualApiProvider === call.requestedApiProvider
    ? call.requestedApiProviderName || call.actualApiProvider
    : call.actualApiProvider;
}
export function providerIdentity(provider?: string) {
  const pair = provider?.split("/");
  return pair?.length === 2 && pair[0] && pair[1] ? pair : undefined;
}
export const tokenNames = {
  input: "普通输入",
  output: "输出",
  cacheRead: "缓存读取",
  cacheCreation: "缓存写入"
};
export type Outcome = keyof typeof results;
export type Choice = keyof typeof choices;
type TokenField = keyof typeof tokenNames;
type Counts = Record<TokenField, { total: number; samples: number }>;
export interface Call {
  sequence: number;
  userId: string;
  startedAt: number;
  finishedAt: number;
  durationMs: number;
  firstTextMs?: number | null;
  requestedModel?: string;
  model?: string;
  streaming?: boolean | null;
  inputBytes?: number;
  messageId?: string;
  taskId?: string;
  submitted: boolean;
  workerId?: string;
  selection?: Choice;
  provider?: string;
  preferredProvider?: string;
  upstreamStatus?: number;
  upstreamModel?: string;
  upstreamRequestModel?: string;
  entrypoint?: "native" | "desktop" | "playground" | "responses";
  desktopModelProvider?: string;
  consumptionKeyId?: string;
  consumptionKeyName?: string;
  modelProvider?: string;
  requestedApiProvider?: string;
  requestedApiProviderName?: string;
  actualApiProvider?: string;
  appliedDefinitionRevision?: number;
  apiProvider?: string;
  usageType?: string;
  stopReason?: string;
  gatewayStatus: number;
  nativeStop?: boolean;
  receiptVerified: boolean;
  terminalWritten: boolean;
  writeFailed: boolean;
  outcome: Outcome;
  reason?: string;
  tokens: Record<TokenField, number | null>;
}
export interface Summary extends Record<Choice, number> {
  started: number | null;
  finished: number;
  admitted: number;
  submitted: number;
  bound: number;
  upstream: number;
  verified: number;
  terminal: number;
  outcomes: Record<Outcome, number>;
  unattributed: number;
  tokenOverflows: number;
  successRate: number | null;
  admissionRate: number | null;
  submittedCompletionRate: number | null;
  averageMs: number | null;
  averageFirstTextMs: number | null;
  firstTextSamples: number;
  tokens: Counts;
  partialTokens: Counts;
}
export interface UsagePage {
  enabled: true;
  startedAt: number;
  snapshotAt: number;
  scope: "global" | "me";
  view: "recent" | "users";
  model?: string;
  summary: Summary | null;
  active: number | null;
  peak: number | null;
  coverage: {
    missingUser: boolean;
    modelLimit: boolean;
    missedUsers: number;
    missedPairs: number;
  };
  retention: {
    retained: number;
    evicted: number;
    oldestAt?: number;
    latestAt?: number;
  };
  recent: Call[];
  users: { userId: string; summary: Summary }[];
  nextCursor?: string;
}
export type UsageResult = UsagePage | { enabled: false };
export class InvalidPage extends Error {}
export async function fetchUsage(
  base: string,
  caller: TaskCaller,
  query: URLSearchParams,
  signal: AbortSignal,
  transport: WorkspaceTransport = workspaceRequest
): Promise<UsageResult> {
  if (transport !== workspaceRequest) {
    return (await transport(
      base,
      signal,
      "/usage?" + query,
      undefined,
      caller
    )) as UsageResult;
  }
  const response = await fetch(base + "/usage?" + query, {
    headers: callerHeaders(caller),
    cache: "no-store",
    redirect: "error",
    signal
  });
  if (response.status === 401 && !signal.aborted)
    expireLogin(caller.browser ?? caller.accessKey);
  if (response.status === 400 && query.has("cursor")) throw new InvalidPage();
  if (!response.ok) throw new Error("HTTP " + response.status);
  return response.json();
}

export const number = (v?: number | null) =>
  v == null ? "—" : v.toLocaleString("en-US");
export const duration = (ms?: number | null) =>
  ms == null
    ? "—"
    : ms < 1000
      ? number(Math.round(ms)) + " ms"
      : (ms / 1000).toFixed(2) + " s";
export const percent = (v?: number | null) =>
  v == null ? "—" : (100 * v).toFixed(2) + "%";
export function stamp(at?: number, full = false) {
  if (at == null) return "—";
  const d = new Date(at);
  return (
    (full ? d.toLocaleDateString("zh-CN") + " " : "") +
    d.toLocaleTimeString("zh-CN", { hour12: false })
  );
}
