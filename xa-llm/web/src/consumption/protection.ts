import { units } from "../shared/pricing";
import type { PersonalKey } from "./keys";
export function protection(key?: PersonalKey) {
  return {
    daily: key?.dailyLimitPoints ?? "",
    total: key?.totalLimitPoints ?? "",
    concurrency: String(key?.maxConcurrency ?? ""),
    expiry: key?.expiresAt ? "keep" : "never",
    custom: ""
  };
}

export function protectionChange(
  form: ReturnType<typeof protection>,
  now = Date.now()
) {
  const valid = /^(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?$/;
  if (
    (form.daily && !valid.test(form.daily)) ||
    (form.total && !valid.test(form.total))
  )
    throw new Error("请输入非负积分数，整数最多 18 位，小数最多 6 位。");
  if (
    form.concurrency &&
    (!/^[1-9][0-9]{0,3}$/.test(form.concurrency) || Number(form.concurrency) > 1024)
  )
    throw new Error("并发上限应为 1 到 1024 之间的整数。");
  const until =
    form.expiry === "custom"
      ? Date.parse(form.custom)
      : now + Number(form.expiry) * 86400000;
  if (form.expiry === "custom" && !(until > now))
    throw new Error("请选择未来的截止时间。");
  return {
    dailyLimitPoints: form.daily || null,
    totalLimitPoints: form.total || null,
    maxConcurrency: form.concurrency ? Number(form.concurrency) : null,
    ...(form.expiry === "keep"
      ? {}
      : { expiresAt: form.expiry === "never" ? null : new Date(until).toISOString() })
  };
}

export function statuses(key: PersonalKey, usable: boolean) {
  const { spend } = key;
  const labels = [];
  if (key.enabled === false) labels.push("已暂停");
  if (key.expired) labels.push("已过期");
  if (key.groupState === "removed") labels.push("已移出消费组");
  else if (key.groupState === "disabled") labels.push("消费组已停用");
  else if (key.groupState === "restore") labels.push("待本人恢复");
  else if (!usable) labels.push(key.groupIdentity ? "待确认去向" : "待配置");
  if (!spend?.available) labels.push("待核对");
  if (key.maxConcurrency && spend && spend.activeCalls >= key.maxConcurrency)
    labels.push("并发已满");
  if (
    key.dailyLimitPoints &&
    spend?.dailyPoints &&
    units(spend.dailyPoints) >= units(key.dailyLimitPoints)
  )
    labels.push("今日达限");
  if (
    key.totalLimitPoints &&
    spend?.totalPoints &&
    units(spend.totalPoints) >= units(key.totalLimitPoints)
  )
    labels.push("累计达限");
  return labels.join(" · ") || "使用中";
}

export function amount(value?: string | null) {
  return value == null ? "—" : value + " 积分";
}
export function date(value?: string | null) {
  return value ? new Date(value).toLocaleString() : "—";
}
