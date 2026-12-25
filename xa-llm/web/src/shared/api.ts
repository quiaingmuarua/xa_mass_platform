import { inject, type InjectionKey } from "vue";
import { callerHeaders, type TaskCaller } from "@/task-caller";
import { captureTaskCaller, expireLogin } from "../identity";

export const accessReasons: Record<string, string> = {
  key_required: "请选择有效的个人 API Key，客户端请通过 Bearer 认证。",
  unexpected_selector: "客户端使用个人 API Key 即可，请移除 Playground 的 Key 选择头。",
  group_required: "账号尚未加入用户组，请管理员分配可用分组。",
  group_disabled: "所在用户组已停用，请管理员核对分组状态。",
  channel_required: "请在个人 API Key 中为该厂商选择获准的渠道。",
  model_not_granted:
    "当前 Key 所选渠道不覆盖这个模型，请核对用户组的模型范围和 Key 的渠道选择。",
  coding_only: "该模型仅限受支持的编码客户端，请在 Playground 选择通用模型。",
  channel_changed: "所选渠道已变化，请刷新个人 API Key 和模型列表。",
  channel_denied: "当前 Key 或渠道授权已变化，请核对最新分配。"
};

export const apiErrors: Record<string, string> = {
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
  key_limit: "当前账号已达到 32 把个人 Key 的上限。",
  invalid_request: "请检查输入、供给账号资格和渠道映射。",
  unknown_user: "找不到该账号。",
  definitions_disabled: "尚未启用全局定义。",
  definitions_unavailable:
    "定义目录不可用，请恢复匹配的密钥和加密文件。已安装供给不受影响。",
  incompatible_channel: "当前映射不同或已有引用，无法直接关联。",
  fixed_target: "请核对固定地址与认证方式。更换目标需要新建定义。",
  alias_conflict: "该 ID 已用于客户端别名。",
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
  model_denied: "仅可验证已授权的普通目录模型。",
  secure_origin_required: "请通过受信门户的 HTTPS 管理入口操作。"
};

export class WorkspaceApiError extends Error {
  constructor(
    public readonly code: string,
    public readonly status?: number
  ) {
    super(
      Object.hasOwn(apiErrors, code)
        ? apiErrors[code]
        : "操作结果未确认，请刷新后核对。请勿自动重复提交。"
    );
  }
}

export async function workspaceRequest(
  base: string,
  signal: AbortSignal,
  suffix: string,
  body?: Record<string, unknown>,
  caller = captureTaskCaller()
): Promise<unknown> {
  const response = await fetch(base + suffix, {
    method: body ? "POST" : "GET",
    signal: AbortSignal.any([signal, AbortSignal.timeout(35000)]),
    headers: {
      ...callerHeaders(caller),
      ...(body ? { "Content-Type": "application/json" } : {})
    },
    redirect: "error",
    cache: "no-store",
    body: body ? JSON.stringify(body) : undefined
  });
  if (signal.aborted) throw new WorkspaceApiError("expired");
  if (response.status === 401) expireLogin(caller.accessKey);
  if (response.status === 204 && suffix.endsWith("/revoke")) return;
  if (response.status === 404 && !body && suffix.startsWith("/supply")) return;
  const json = await response.json().catch(() => null);
  if (!response.ok) throw new WorkspaceApiError(json?.code ?? "", response.status);
  if (signal.aborted) throw new WorkspaceApiError("expired");
  return json;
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
  caller?: TaskCaller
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
      caller?: TaskCaller
    ) => transport(base, signal, suffix, body, caller),
    supply: (
      base: string,
      signal: AbortSignal,
      suffix: string,
      body?: Record<string, unknown>,
      caller?: TaskCaller
    ) => supplyRequest(base, signal, suffix, body, caller, transport)
  };
}
