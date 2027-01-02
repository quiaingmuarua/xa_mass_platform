export const meteringReasons: Record<string, string> = {
  missing_input_tokens: "上游未报告输入 Token",
  missing_output_tokens: "上游未报告输出 Token",
  missing_final_usage: "流式响应缺少最终输出用量",
  missing_cache_read_price: "平台缺少缓存读取价格",
  missing_cache_write_price: "平台缺少缓存写入价格",
  invalid_usage: "上游报告的 Token 数量不一致",
  unsupported_cache_tariff: "当前价卡无法区分缓存写入时长",
  amount_overflow: "金额超出计价范围"
};
export const settlementReasons: Record<string, string> = {
  runtime_not_admitting: "Runtime 运行权未确认，请核对数据库连接和独占运行权。",
  writer_unavailable: "用量写入暂不可用，请核对数据库和 Writer 状态。",
  settlement_capacity: "收费在途和待确认调用已达上限，请等待已有调用完成。",
  writer_queue_capacity: "Writer 队列空间不足，请检查积压和写入速度。",
  settlement_overdue: "已完成的收费调用等待过久，请检查数据库确认延迟。",
  settlement_unconfirmed: "有结算结果尚未确认，请核对提交记录和恢复点。"
};
export function meteringAdvice(reason: string) {
  if (reason === "amount_overflow") return "核对用量数量级和单价。";
  if (reason.endsWith("_price")) return "核对已安装的缓存价格。暂停到期不会补齐报价。";
  return "核对上游用量字段和终态回执。";
}
