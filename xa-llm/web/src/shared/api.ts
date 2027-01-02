import { bindingHeaders } from "@/access-session";
import { inject, type InjectionKey } from "vue";
import { callerHeaders, HttpOriginError, type TaskCaller } from "@/task-caller";
import { captureTaskCaller, expireLogin, llmIdentity, recheckLogin } from "../identity";

export const accessReasons: Record<string, string> = {
  insufficient_credits: "余额不足，请联系管理员补充积分。免费渠道仍可使用。",
  user_concurrency_exceeded: "已达到此账号的共享并发上限，请等其他请求完成。",
  settlement_unavailable: "消费结算暂时不可用，请稍后再试。",
  model_price_unavailable: "模型缺少标准单价，请联系管理员核对或使用其他模型。",
  metering_unavailable: "当前模型在所选渠道的这种输出方式暂时停止新付费调用。",
  wallet_reconciling: "平台钱包正在核对，请联系管理员确认上一笔操作。",
  key_spend_unavailable: "这把 Key 的累计扣款暂无法确认，请联系管理员核对。",
  input_budget: "输入处理容量已满，请稍后再试或缩短输入。",
  group_concurrency_limit: "本消费组的并发已满，请等本组其他调用完成。",
  missing_group_price: "此渠道尚未配置可用价格，请联系管理员。",
  preview_low_balance: "钱包可用余额不足，免费模型仍可使用。",
  group_bound: "请先移出成员并撤销仍绑定本组的 Key。",
  session_limit: "执行会话已满，请等待已有调用结束。",
  usage_disabled: "当前部署未启用持久化消费，请联系管理员核对配置。",
  key_paused: "个人 Key 已暂停，请在个人 API Key 中恢复使用。",
  key_expired: "个人 Key 已过期，请调整有效期。",
  key_total_limit_reached: "已达到这把 Key 的累计消费上限。",
  key_daily_limit_reached: "已达到这把 Key 的今日消费上限。",
  key_concurrency_exceeded: "这把 Key 的并发已满，请等待当前调用结束。",
  key_mismatch: "密钥与所选个人 Key 不匹配，请重新输入。",
  authorization_changed: "授权已变更，请刷新并重新确认。",
  invalid_expectation: "请刷新页面，重新核对消费授权。",
  key_required: "请选择有效的个人 API Key，客户端请通过 Bearer 认证。",
  unexpected_selector: "客户端使用个人 API Key 即可，请移除 Key 选择头。",
  group_required: "账号尚未加入用户组，请管理员分配可用分组。",
  group_disabled: "所在用户组已停用，请管理员核对分组状态。",
  channel_required: "请在个人 API Key 中为该厂商选择获准的渠道。",
  model_not_granted:
    "当前 Key 所选渠道不覆盖这个模型，请核对用户组的模型范围和 Key 的渠道选择。",
  channel_changed: "所选渠道已变化，请刷新个人 API Key 和模型列表。",
  channel_denied: "当前 Key 或渠道授权已变化，请核对最新分配。"
};

export const apiErrors: Record<string, string> = {
  video_price_unavailable: "该型号或规格缺少可核对的价卡，无法付费生成。",
  video_state_changed: "任务状态已变化，请刷新任务后确认。",
  video_recheck_required: "请使用原账号复查后再核实是否免收。",
  invalid_video_request: "请核对视频型号、参数与时长范围。",
  video_lookup_delayed: "该账号正在查询，请稍后再试。",
  invalid_invitation: "邀请链接已失效，请联系邀请人获取新链接。",
  invitation_disabled: "当前环境未开放邀请注册，请联系管理员。",
  invitation_changed: "邀请条件或授权已更新，请重新核对方案。",
  invitation_unavailable: "暂时无法核对邀请，请稍后刷新。",
  invalid_amount: "赠送金额和预算须为非负积分数，最多六位小数。",
  invalid_name: "请填写有效的显示名称。",
  invalid_limit: "开户人数上限须为正整数。",
  already_enrolled: "此身份已领取过注册赠送，请使用原账号登录或联系邀请人。",
  gift_unavailable: "当前无法完成注册赠送，请联系邀请人。",
  full: "邀请名额已用完，请联系邀请人。",
  paused: "当前邀请已暂停。",
  "18004": "当前无法完成注册赠送，请联系邀请人。",
  agent_unavailable: "代理商不存在或已停用，请刷新后重新选择。",
  customer_unavailable: "当前范围内没有该客户，请返回客户列表核对。",
  usage_disabled: "当前部署未启用持久化消费，请联系管理员核对配置。",
  usage_unavailable: "历史消费暂时无法读取，请稍后刷新或缩短时间范围。",
  video_unfinished:
    "仍有未结束或待核对的视频任务。停止接单并保留查询能力，完成后再删除账号。",
  video_account_immutable: "视频任务绑定原供给账号，请创建替代账号。",
  usage_busy: "其他查询正在进行，请稍后刷新。",
  usage_building: "正在准备累计数据，最新明细仍可查询。",
  usage_rollup_unavailable: "累计数据暂不可用，最新明细仍可查询。",
  usage_snapshot_changed: "累计数据已更新，请刷新后再翻页或导出。",
  usage_analysis_too_large: "分析范围超过 5 万条，请缩短时间范围或选择单个用户。",
  usage_history_too_sparse:
    "前 5 万条调用不足以确定这一页的结果。请缩短时间范围或减少筛选条件。",
  usage_query_timeout: "查询超时，已停止计算。请缩短时间范围后重试。",
  usage_date_range: "请选择今天及此前 61 个报告日内的日期。",
  customer_required: "请先从客户列表选择一名客户。",
  customer_export_too_large: "完整导出限 5,000 名客户、4 MiB。请先筛选客户。",
  customer_export_busy: "已有导出正在进行，请稍后再试。",
  usage_sum_overflow: "数据超出可统计范围，请缩短时间范围后重试。",
  invalid_usage_query: "查询条件或客户名单已变化，请刷新后重试。",
  incomplete_export: "导出内容不完整，未保存文件。请刷新后重新导出。",
  magpie_disabled: "部署未允许此网关读取额度。",
  magpie_confirmation: "额度或账号归属已变化，请刷新实例后重新确认窗口。",
  magpie_authentication: "Gateway Key 验证失败，请检查密钥。",
  magpie_denied: "此 Key 无权读取模型目录。",
  magpie_rate_limit: "网关限流，请稍后手动发现。",
  magpie_upstream: "网关拒绝了目录请求，请确认服务地址与版本。",
  magpie_unreachable:
    "当前 Host 无法连接 Magpie，请核对服务是否运行，以及主机名、端口和网络范围。",
  magpie_timeout: "目录请求超时，请检查网关连接。",
  magpie_invalid: "模型目录格式不兼容，请核对 Magpie 版本。",
  magpie_empty: "没有可接入的聊天模型，请核对 Key 范围与渠道设置。",
  magpie_limit: "模型目录超过 4 MiB 或 10,000 条，请缩小 Key 可见范围。",
  discovery_busy: "已有目录读取正在进行，请稍后重试。",
  invalid_desktop_mapping: "请核对兼容名和已登记的同厂商实际模型。",
  confirm_desktop_change: "请确认停用、删除或改指对已有客户端的影响。",
  model_provider_locked:
    "消费路由已锁定模型厂商。如需调整归属，请使用新的实际模型 ID。",
  channel_denied: "暂无所选渠道的使用资格，请检查最新授权与模型映射。",
  consumption_unavailable: "消费目录暂不可用，请联系管理员核对受保护存储。",
  invalid_group_mapping: "分组中有型号与厂商或渠道不符，请刷新核对。",
  group_unavailable: "分组已停用或不存在，请重新读取。",
  unknown_channel: "本机渠道已不存在，请刷新后核对。",
  channel_not_empty: "请先删除此 Host 渠道下的所有账号，包括已停用账号。",
  group_not_empty: "组内还有成员，请先在成员分组中移出所有成员。",
  model_in_channel: "此模型仍在 API 渠道中使用，无法删除。请重新核对模型库。",
  model_in_desktop: "请先移除指向该型号的 Desktop 兼容映射，包括已停用的映射。",
  "18024": "申请不存在、已过期或当前项目暂未开放开户。",
  "18025": "授权已变更或已领取，请核对申请状态。",
  "18027": "当前账号已有模型服务使用资格，请直接登录。",
  "18028": "当前账号已开通模型服务，请联系管理员恢复原有服务。",
  "18029": "已有模型使用记录，请联系管理员恢复原有服务。",
  "18030": "当前账号已有分组或个人 Key，请联系管理员核对。",
  "18026": "申请过于频繁，请稍后再试。",
  "18021": "该账号已存在。请用原平台账号申请，或联系管理员核对。",
  key_limit: "当前账号已达到 32 把个人 Key 的上限。",
  invalid_request: "请检查输入、供给账号资格和渠道映射。",
  unknown_user: "找不到该账号。",
  definitions_disabled: "尚未启用全局定义。",
  definitions_unavailable:
    "定义目录不可用，请恢复匹配的密钥和加密文件。已安装供给不受影响。",
  incompatible_channel: "当前映射不同或已有引用，无法直接关联。",
  fixed_target: "请核对固定地址与认证方式。更换目标需要新建定义。",
  alias_conflict: "该 ID 已用于客户端别名。",
  model_batch_too_large:
    "每批最多登记 100 个厂商和 100 个模型，合计 128 KiB，请拆分后保存。",
  invalid_model_library: "请核对模型资料格式、新增模型的显示名称和规格。",
  model_kind_locked: "已登记模型的类型不可更改，请使用新的模型 ID。",
  unknown_model_provider: "厂商尚未登记，请在同一文档中提供 modelProviders。",
  invalid_definition: "请检查名称、认证方式及模型引用。",
  host_address: "请在首次采用渠道时填写当前 Host 的服务地址。",
  endpoint_invalid: "请核对请求地址、端口和路径。不允许内嵌凭据、查询参数或片段。",
  private_disabled:
    "内置 Host 仅允许公网服务。公网 HTTPS 请选固定地址。访问本机或内网服务需要部署者配置 applications.llm.upstream-access，修改用户权限无效。",
  private_http_disabled:
    "内网请优先使用 HTTPS。仅在受信网络中，由部署者将 applications.llm.upstream-access 设为 private-http。",
  dns_unresolved: "当前 Host 无法解析域名。请检查 Host 的 DNS、容器网络和服务名。",
  dns_proxy:
    "目标使用了 198.18.0.0/15 保留地址。请核对服务地址和代理 Fake-IP 设置，为 Host 配置真实地址解析。",
  address_private:
    "固定公网地址解析到了本机或内网。请核对 DNS，内部服务请选择由 Host 指定地址。",
  address_mixed: "域名同时返回了不同网络范围的地址。请检查全部 IPv4 和 IPv6 解析记录。",
  address_restricted:
    "目标超出当前渠道的网络范围，或属于禁止访问的特殊地址。请核对访问方式与解析记录。",
  tls: "TLS 连接失败。请确认目标端口提供 HTTPS，并核对证书、主机名和当前 Host 的信任配置。",
  request_too_large: "本次修改超过 128 KiB，请缩小变更范围。",
  busy: "当前实例正在执行、排空或验证。原配置未变，可稍后再试。",
  revision_conflict: "配置已由其他操作更新，请关闭后刷新并重新确认。",
  management_busy: "其他管理操作尚未完成，请刷新状态后再试。",
  duplicate: "当前 Host 中的名称已存在。",
  address: "目标地址不可用或不符合公网 HTTPS 要求。",
  storage_unavailable: "管理存储不可用，请恢复匹配的主密钥和加密配置。",
  install_failed: "配置已保存，执行路由安装失败。请刷新并检查实例后重试。",
  save_failed: "配置未能保存，请刷新后核对当前状态。",
  official_disabled: "部署者尚未允许官方额度查询。",
  append_only: "已有映射不能修改或移除。变更出口时请创建独立的 API 渠道。",
  retired: "该账号 ID 已永久退役，请换用新 ID。",
  immutable_instance: "实例类型、渠道与模型范围已固定。请创建替代账号。",
  channel_unqualified: "请先核对渠道定义、接入版本及审批。",
  invalid_review: "接入核对信息与当前渠道不一致，请重新检查目标版本与映射。",
  invalid_supply: "请检查地址、凭据、模型范围和并发预算。",
  model_denied: "当前型号不在允许验证的模型目录中。",
  not_verifiable: "请停用并排空账号，核对所选协议和型号。本次未访问上游。",
  host_upgrade_required: "仍有旧版 Host 在线。请先升级受影响的 Host，再扩展协议。",
  [HttpOriginError.code]: HttpOriginError.hint
};

export class WorkspaceApiError extends Error {
  get permissionDenied() {
    return this.status === 403 && this.code !== String(HttpOriginError.code);
  }

  constructor(
    public readonly code: string,
    public readonly status?: number,
    public readonly path?: string
  ) {
    super(
      Object.hasOwn(apiErrors, code)
        ? apiErrors[code]
        : status === 403
          ? "当前账号无权执行此操作，请核对权限和资源范围。"
          : status === 401
            ? "登录已失效，请重新登录。"
            : "操作结果未确认，请刷新后核对。请勿自动重复提交。"
    );
  }
}

export async function workspaceRequest(
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller?: TaskCaller,
  keyId?: string
): Promise<unknown> {
  const invitation = suffix.startsWith("/invitations/");
  const enrollment =
    suffix.startsWith("/enrollments/") ||
    (invitation &&
      suffix !== "/invitations/enabled" &&
      suffix !== "/invitations/rotate");
  const url = enrollment
    ? base.replace(/\/llm$/, "/projects/chat") + suffix
    : base + suffix;
  const auth =
    caller ??
    (!enrollment || llmIdentity.current.value ? captureTaskCaller() : undefined);
  const response = await fetch(url, {
    method: body ? "POST" : "GET",
    signal: AbortSignal.any([signal, AbortSignal.timeout(35000)]),
    headers: {
      ...(auth
        ? callerHeaders(auth)
        : invitation && enrollment
          ? bindingHeaders()
          : {}),
      ...(keyId && suffix === "/usage/videos/quote"
        ? { "X-XA-Consumption-Key-Id": keyId }
        : {}),
      ...(body ? { "Content-Type": "application/json" } : {})
    },
    redirect: "error",
    cache: "no-store",
    body: body ? JSON.stringify(body) : undefined
  });
  if (signal.aborted) throw new WorkspaceApiError("expired");
  if (response.status === 401) expireLogin(auth?.browser ?? auth?.accessKey);
  if (response.ok && !body && suffix.startsWith("/customers/export?")) {
    const rows = response.headers.get("X-XA-Export-Rows");
    const gap = response.headers.get("X-XA-Usage-Gap");
    if (
      !response.headers.get("Content-Type")?.startsWith("text/csv") ||
      !rows ||
      !/^\d+$/.test(rows) ||
      (gap !== "false" && gap !== "true")
    )
      throw new WorkspaceApiError("incomplete_export");
    const bytes = new Uint8Array(await response.arrayBuffer());
    if (signal.aborted) throw new WorkspaceApiError("expired");
    return customerCsv(bytes, Number(rows), gap === "true");
  }
  if (
    response.status === 204 &&
    (suffix.endsWith("/revoke") || suffix === "/enrollments/confirm")
  )
    return;
  if (response.status === 404 && !body && suffix.startsWith("/supply")) return;
  const json = await response.json().catch(() => null);
  if (!signal.aborted && response.status === 403 && String(json?.code) === "12013")
    await recheckLogin(auth?.browser ?? auth?.accessKey);
  if (!response.ok)
    throw new WorkspaceApiError(
      String(json?.code ?? json?.error?.code ?? ""),
      response.status,
      typeof json?.path === "string" &&
      /^document\.(modelProviders|models)\[\d{1,2}\]$/.test(json.path)
        ? json.path
        : undefined
    );
  if (signal.aborted) throw new WorkspaceApiError("expired");
  return json;
}

// Do not publish a download if a streaming query or the connection ended mid-file.
// Quoted customer names may contain commas, escaped quotes and line breaks.
export function customerCsv(bytes: Uint8Array, rows: number, gap: boolean) {
  let quoted = false,
    lines = 0;
  for (const byte of bytes) {
    if (byte === 34) quoted = !quoted;
    else if (byte === 10 && !quoted) lines++;
  }
  if (
    bytes[0] !== 239 ||
    bytes[1] !== 187 ||
    bytes[2] !== 191 ||
    bytes.at(-1) !== 10 ||
    quoted ||
    lines !== rows + 1
  )
    throw new WorkspaceApiError("incomplete_export");
  return {
    csv: new Blob([bytes.slice()], { type: "text/csv;charset=utf-8" }),
    rows,
    gap
  };
}

export async function supplyRequest(
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller?: TaskCaller,
  transport?: WorkspaceTransport
): Promise<unknown> {
  if (transport && transport !== workspaceRequest) {
    return transport(base, signal, "/supply" + suffix, body, caller);
  }
  return workspaceRequest(base, signal, "/supply" + suffix, body, caller);
}

export type WorkspaceTransport = (
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller?: TaskCaller,
  keyId?: string
) => Promise<unknown>;

export const apiTransportKey: InjectionKey<WorkspaceTransport> =
  Symbol("llm-api-transport");

export function useWorkspaceApi() {
  const transport = inject(apiTransportKey, workspaceRequest);
  return {
    transport,
    request: (
      base: string,
      signal: AbortSignal,
      suffix: string,
      body?: Record<string, unknown>,
      caller?: TaskCaller,
      keyId?: string
    ) => transport(base, signal, suffix, body, caller, keyId),
    supply: (
      base: string,
      signal: AbortSignal,
      suffix: string,
      body?: Record<string, unknown>,
      caller?: TaskCaller
    ) => supplyRequest(base, signal, suffix, body, caller, transport)
  };
}
