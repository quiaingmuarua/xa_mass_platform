import { z } from "zod";
import { userId } from "@/current-user";
import { consumptionAmount, count, freshness, services } from "../shared/agents";
import { consumptionLabels } from "./history";

const amounts = {
  input: count.nullish(),
  output: count.nullish(),
  cacheRead: count.nullish(),
  cacheWrite: count.nullish(),
  consumptionPoints: consumptionAmount
};
const totals = {
  requests: count,
  completed: count,
  tokens: count.nullish(),
  services: services.nullish(),
  debitedPoints: consumptionAmount,
  consumptionPoints: consumptionAmount
};
const metrics = z.strictObject({
  ...totals,
  ...amounts,
  valued: count,
  free: count,
  estimated: count,
  estimatedPoints: consumptionAmount,
  unpriced: count,
  incomplete: count,
  legacy: count,
  failedPoints: consumptionAmount,
  failedTokens: count.nullish(),
  failedSamples: count,
  lastCall: count.nullish()
});
const point = z.strictObject({
  id: z.string().nullish(),
  name: z.string().nullish(),
  ...totals
});
const windowFields = {
  from: count,
  to: count,
  zone: z.string(),
  snapshot: z.string().min(1),
  gap: z.boolean()
};
const person = { userId, displayName: z.string() };
export const pickerSchema = z.strictObject({
  total: count,
  rows: z.array(z.strictObject(person)).max(100)
});
const customer = z.strictObject({ ...person, grouped: z.boolean(), usage: metrics });
export const rosterSchema = (admin: boolean) =>
  z.strictObject({
    ...windowFields,
    freshness,
    total: count,
    rows: z.array(admin ? customer.extend({ agentId: userId.nullish() }) : customer)
  });
export const overviewSchema = z.strictObject({
  ...windowFields,
  freshness,
  customers: count,
  activeCustomers: count,
  totals: metrics,
  trend: z.array(point),
  users: z.array(point),
  models: z.array(point)
});
export const customerOutcomes = {
  completed: "成功",
  failed: "失败",
  interrupted: "中断"
};
export const customerPrices = {
  ...consumptionLabels,
  unpriced: "未计价",
  legacy: "历史未计价"
};
export const detailsSchema = z.strictObject({
  ...windowFields,
  rows: z.array(
    z.strictObject({
      ...person,
      ...amounts,
      debitedPoints: consumptionAmount,
      debitStatus: z.string().optional(),
      service: z.enum(["messages", "video"]).optional(),
      videoTokens: count.nullish(),
      finishedAt: count,
      model: z.string().nullish(),
      consumptionPricing: z.enum(customerPricesKeys()),
      outcome: z.enum(["completed", "failed", "interrupted"])
    })
  ),
  nextCursor: z.string().nullish()
});
function customerPricesKeys() {
  return Object.keys(customerPrices) as (keyof typeof customerPrices)[];
}
export const exportSchema = z.strictObject({
  csv: z.instanceof(Blob),
  rows: count,
  gap: z.boolean()
});
export type Roster = z.infer<ReturnType<typeof rosterSchema>>;
export type Overview = z.infer<typeof overviewSchema>;
export type Details = z.infer<typeof detailsSchema>;
export type CustomerPoint = z.infer<typeof point>;
export const activities = {
  all: "全部客户",
  active: "有成功服务",
  unused: "无调用",
  unassigned: "未分组"
};
export const orders = {
  consumption: "消费计价合计",
  tokens: "对话 Token",
  completed: "成功对话",
  recent: "最近调用"
};
export const series = {
  consumptionPoints: "消费计价合计",
  debitedPoints: "实扣合计",
  tokens: "对话 Token",
  requests: "对话请求数"
};
