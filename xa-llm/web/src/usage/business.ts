import { z } from "zod";
import { count, consumptionAmount as amount } from "../shared/agents";
import { percent } from "./usage";
import { agencyName } from "./history";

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
  valuePoints: amount,
  exactPoints: amount,
  estimatedPoints: amount,
  consumptionPoints: amount,
  valued: count,
  free: count,
  legacy: count,
  observationOnly: count,
  unbillable: count,
  debitedPoints: amount,
  debitCount: count,
  legacyDebit: count,
  legacyMeter: count,
  legacyValueUsd: amount,
  priorValueUsd: amount,
  priorEstimatedUsd: amount,
  priorExactUsd: amount,
  priorFailedUsd: amount,
  conditionalCount: count,
  unattributed: count,
  anomalies: count,
  failedTokens: portion,
  failedPoints: amount,
  failedConsumptionPoints: amount,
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
      businessPoints: amount,
      completedPoints: amount,
      postedPoints: amount,
      calendarDifferencePoints: difference,
      postedFromOutsidePoints: amount,
      postedLaterPoints: amount,
      postingDifferencePoints: difference
    })
    .nullish()
});
export type BusinessReport = z.infer<typeof businessSchema>;
export type BusinessRow = z.infer<typeof row>;
export type Subject = z.infer<typeof subject>;
export type BusinessTotals = z.infer<typeof totals>;
export type Axis = BusinessReport["groupBy"];
export const views = { user: "用户", agent: "代理商", instance: "实际实例" };
export const differenceLabels: Record<string, string> = {
  requests: "请求数",
  completed: "成功数",
  failures: "失败数",
  interruptions: "中断数",
  refused: "提交前拒绝",
  tokens: "已知 Token",
  input: "普通输入",
  input_samples: "普通输入样本",
  output: "模型输出",
  output_samples: "输出样本",
  cache_read: "缓存读取",
  cache_read_samples: "缓存读取样本",
  cache_write: "缓存写入",
  cache_write_samples: "缓存写入样本",
  priced: "完整计价笔数",
  estimated: "估算笔数",
  unpriced: "缺价笔数",
  incomplete: "计价不完整笔数",
  missing_final: "缺最终用量笔数",
  dollars: "历史标准价值 USD",
  service_points: "标准价值积分",
  exact_value: "历史完整计价 USD",
  exact_points: "完整计价积分",
  estimates: "历史估算价值 USD",
  estimated_points: "估算价值积分",
  consumption: "消费计价 积分",
  valued: "已计价笔数",
  free: "零倍率免费笔数",
  legacy: "未启用消费计价笔数",
  observed_only: "仅统计笔数",
  unbillable: "无法计费笔数",
  debited: "实际扣款 积分",
  debit_count: "实扣笔数",
  legacy_debit: "未记录扣款笔数",
  legacy_meter: "历史计量未验证笔数",
  legacy_value: "未验证价值 USD",
  conditional_count: "条件价笔数",
  unattributed: "实例未知的成功笔数",
  anomalies: "异常或缺证笔数",
  failed_tokens: "失败及中断 Token",
  failed_samples: "失败及中断用量样本",
  failed_usd: "历史失败及中断标准价值 USD",
  failed_points: "失败及中断标准价值积分",
  failed_amount: "失败及中断消费计价 积分",
  failed_valued: "失败及中断标准价值笔数",
  failed_actual: "失败及中断消费计价笔数"
};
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
