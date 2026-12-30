import { z } from "zod";
import { count, consumptionAmount as amount } from "../shared/agents";
import { percent } from "./usage";

const quantity = z.string().regex(/^\d+$/).nullish();
const portion = z.object({ tokens: quantity, samples: count });
const nullable = z.string().nullish();
const date = z.iso.date();
const subject = z.object({
  kind: z.enum([
    "user",
    "agent",
    "direct",
    "unknown",
    "other",
    "instance",
    "unassigned"
  ]),
  userId: nullable,
  agentId: nullable,
  host: nullable,
  instance: nullable
});
const totals = z.object({
  requests: count,
  completed: count,
  failures: count,
  interruptions: count,
  refused: count,
  tokens: quantity,
  input: portion,
  output: portion,
  cacheRead: portion,
  cacheWrite: portion,
  priced: count,
  estimated: count,
  unpriced: count,
  incomplete: count,
  missingFinal: count,
  valueUsd: amount,
  exactUsd: amount,
  estimatedUsd: amount,
  consumptionUsd: amount,
  valued: count,
  free: count,
  legacy: count,
  observationOnly: count,
  unbillable: count,
  debitedUsd: amount,
  debitCount: count,
  legacyDebit: count,
  legacyMeter: count,
  legacyValueUsd: amount,
  conditionalCount: count,
  unattributed: count,
  anomalies: count,
  failedTokens: portion,
  failedUsd: amount,
  failedConsumptionUsd: amount,
  failedValued: count,
  failedConsumptionValued: count
});
const row = z.object({ subject, name: nullable, totals });
const difference = z
  .string()
  .regex(/^-?\d+(\.\d{1,16})?$/)
  .nullish();
export const businessSchema = z.object({
  period: z.object({
    from: date,
    to: date,
    zone: z.string(),
    fixedSeconds: z.number().int().nullish(),
    asOf: count,
    aggregatedAt: count.nullish(),
    createdAt: count.nullish(),
    coveredFrom: date.nullish(),
    partialHistory: z.boolean(),
    catchingUp: z.boolean(),
    gap: z.boolean(),
    gapFrom: count.nullish(),
    gapTo: count.nullish(),
    settlementPending: z.boolean()
  }),
  snapshot: z.string(),
  global: totals,
  users: totals,
  agents: totals,
  instances: totals,
  differences: z.array(
    z.object({
      day: date.nullish(),
      view: z.enum(["user", "agent", "instance"]),
      field: z.string(),
      expected: nullable,
      actual: nullable
    })
  ),
  groupBy: z.enum(["user", "agent", "instance"]),
  selected: row.nullish(),
  trend: z.array(z.object({ day: date, totals, example: nullable })).max(62),
  matches: count,
  rows: z.array(row).max(100),
  nextCursor: nullable,
  wallet: z
    .object({
      zone: z.string(),
      enabledAt: count,
      status: z.enum(["ready", "partial", "catching_up", "uncertain", "inconsistent"]),
      businessUsd: amount,
      completedUsd: amount,
      postedUsd: amount,
      calendarDifferenceUsd: difference,
      postedFromOutsideUsd: amount,
      postedLaterUsd: amount,
      postingDifferenceUsd: difference
    })
    .nullish()
});
export type BusinessReport = z.infer<typeof businessSchema>;
export type BusinessRow = z.infer<typeof row>;
export type Subject = z.infer<typeof subject>;
export type BusinessTotals = z.infer<typeof totals>;
export type Axis = BusinessReport["groupBy"];
export const views = { user: "用户", agent: "代理商", instance: "实际实例" };
export const issues = {
  all: "全部调用",
  anomaly: "异常或缺证",
  unpriced: "缺少标准价",
  incomplete: "计量或计价不完整",
  missing_final: "缺少最终用量",
  legacy: "历史证据不足",
  unattributed: "成功但实例未知",
  unbillable: "已交付未能扣款",
  observation: "仅统计",
  free: "零倍率免费",
  conditional: "条件价",
  failed: "失败或中断"
};
export const tokenLabels = {
  input: "普通输入",
  output: "模型输出",
  cacheRead: "缓存读取",
  cacheWrite: "缓存写入"
};
export const sortNames = {
  value: "标准价值",
  consumption: "消费计价",
  debited: "实际扣款",
  requests: "请求数",
  tokens: "Token 数"
};
export const walletStates = {
  partial: "期间含启用前或证据不全的记录，钱包金额只覆盖可追溯的入账，不计算期间差额。",
  catching_up: "钱包汇总正在追赶，稍后重新查询。",
  uncertain: "存在记录缺口或待确认的结算，暂不判断差额。",
  inconsistent: "完成日与入账凭证不一致，请进入钱包复核。"
};
export function agencyName(value: string) {
  if (value === "direct") return "直营客户";
  if (value === "other") return "其他账户";
  if (value === "unknown") return "历史归属未确认";
  return "代理商 " + value.replace(/^agent:/, "");
}
export function title(s: Subject) {
  if (s.userId || s.agentId) return s.userId || s.agentId!;
  if (s.kind === "instance") return s.host + " / " + s.instance;
  if (s.kind === "unassigned") return "未归属实例";
  return agencyName(s.kind);
}
export function criteria(subject?: Subject): Record<string, string> {
  if (!subject) return {};
  if (subject.userId) return { user: subject.userId };
  if (subject.agentId) return { agentId: subject.agentId };
  if (subject.kind === "unassigned") return { unassigned: "true" };
  if (subject.host && subject.instance)
    return { host: subject.host, instance: subject.instance };
  return { customerKind: subject.kind };
}
export function coverage(t: BusinessTotals) {
  return percent(t.completed ? (t.priced + t.estimated) / t.completed : null);
}
export function tokens(v?: string | null) {
  return v == null ? "—" : BigInt(v).toLocaleString("zh-CN");
}
export function inclusive(end: string) {
  const d = new Date(end + "T00:00:00Z");
  d.setUTCDate(d.getUTCDate() - 1);
  return d.toISOString().slice(0, 10);
}
