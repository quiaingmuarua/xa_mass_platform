import { z } from "zod";
import { declaredChannel, provider, validId } from "./summary";
import { supplyRequest, SupplyFailure } from "./managed";

const uuid = z.uuid();
const manager = z.strictObject({
  workerId: uuid,
  providerUserId: z.string().min(1),
  hostKey: z.string().min(1).max(128)
});
const directory = z.strictObject({
  enabled: z.boolean(),
  truncated: z.boolean(),
  scheduling: z.record(uuid, z.string()),
  unreadable: z.number().int().nonnegative(),
  managers: z.array(manager).max(1000)
});
const id = z.string().refine(validId);
const instance = provider.extend({
  enabled: z.boolean(),
  state: z.enum(["enabled", "disabled", "enabling", "draining", "failed"]),
  connected: z.number().int().nonnegative(),
  active: z.number().int().nonnegative(),
  readOnly: z.string().nullish()
});
const reply = z.strictObject({
  schemaVersion: z.literal(1),
  hostKey: z.string(),
  bootId: uuid,
  revision: z.number().int().positive(),
  lastOperationId: uuid.nullish(),
  observedAt: z.iso.datetime({ offset: true }),
  apiProviders: z.record(id, declaredChannel),
  providers: z.record(id, instance),
  next: z.number().int().positive().nullish(),
  error: z.null().optional()
});
export type RemoteManager = z.infer<typeof manager>;
export type RemoteView = z.infer<typeof reply>;
export type RemoteInstance = z.infer<typeof instance>;
export const states = {
  enabled: "已启用",
  disabled: "已停用",
  draining: "排空中",
  enabling: "启动中",
  failed: "安装失败"
};
const issues: Record<string, string> = {
  identity_changed: "管理 Worker、供给用户或部署标识已变化，请重新读取。",
  revision_conflict: "配置已被修改，请重新读取并核对。",
  operation_conflict: "该操作标识已有不同的提交内容，请重新读取。",
  file_read_only: "主机配置只读，请在本机检查目录权限和原子替换支持。",
  inline_credentials: "原文件包含内联凭据，整份配置仅供查看。",
  custom_identity: "自定义副本身份仅支持本机维护。",
  inline_provider: "内联渠道仅支持本机维护。",
  implicit_auth: "该实例未显式配置认证方式，请在本机维护。",
  source_changed: "本机文件已变化。请在主机核对配置并重启。",
  draining: "仍有执行正在排空。",
  disable_first: "请先停用该账号，完成排空后再编辑。",
  invalid_configuration:
    "主机拒绝了配置，请核对并发和凭据文件。只调并发需要支持 RESIZE 的新版 Host。",
  save_failed: "未确认文件保存，请重新读取配置并检查主机存储。",
  unconfirmed: "暂未取得管理回执。操作结果未知，请重新读取后核对，勿重复提交。"
};
export function remoteIssue(code?: string | null) {
  return code && Object.hasOwn(issues, code) ? issues[code] : issues.unconfirmed;
}
export async function discover(base: string, signal: AbortSignal, workerId: string) {
  const value = await supplyRequest(
    base,
    signal,
    "/hosts" + (workerId ? "?workerId=" + encodeURIComponent(workerId) : "")
  );
  return value === undefined ? undefined : directory.parse(value);
}
export async function describe(
  base: string,
  signal: AbortSignal,
  target: RemoteManager
) {
  let offset = 0;
  let view: RemoteView | undefined;
  for (;;) {
    const page = reply.parse(
      await supplyRequest(base, signal, "/hosts/observe", {
        ...target,
        operation: "DESCRIBE",
        offset,
        ...(view ? { bootId: view.bootId, expectedRevision: view.revision } : {})
      })
    );
    if (
      page.hostKey !== target.hostKey ||
      (view && (view.revision !== page.revision || view.bootId !== page.bootId))
    )
      throw new SupplyFailure("revision_conflict");
    if (!view) view = page;
    else {
      for (const key of ["apiProviders", "providers"] as const) {
        for (const id in page[key])
          if (Object.hasOwn(view[key], id)) throw new SupplyFailure("unconfirmed");
        Object.assign(view[key], page[key]);
      }
      view.next = page.next;
    }
    if (page.next == null) break;
    if (page.next <= offset || page.next > 30000)
      throw new SupplyFailure("unconfirmed");
    offset = page.next;
  }
  for (const p of Object.values(view.providers)) {
    if (
      p.apiProvider &&
      (!Object.hasOwn(view.apiProviders, p.apiProvider) ||
        p.models.some(
          (m) => !Object.hasOwn(view!.apiProviders[p.apiProvider!].modelMapping, m)
        ))
    )
      throw new SupplyFailure("unconfirmed");
  }
  return view;
}
export async function remoteOperation(
  base: string,
  signal: AbortSignal,
  target: RemoteManager,
  view: RemoteView,
  providerId: string,
  operation: "OBSERVE" | "ENABLE" | "DISABLE" | "CONFIGURE" | "RESIZE",
  changes?: { models?: string[]; maxParallel: number }
) {
  const observe = operation === "OBSERVE";
  const operationId = observe ? undefined : crypto.randomUUID();
  const page = reply.parse(
    await supplyRequest(base, signal, observe ? "/hosts/observe" : "/hosts/instances", {
      ...target,
      bootId: view.bootId,
      expectedRevision: view.revision,
      providerId,
      operation,
      operationId,
      ...changes
    })
  );
  if (
    page.hostKey !== target.hostKey ||
    page.bootId !== view.bootId ||
    !Object.hasOwn(page.providers, providerId) ||
    (observe
      ? page.revision !== view.revision
      : page.lastOperationId !== operationId || page.revision !== view.revision + 1)
  )
    throw new SupplyFailure("unconfirmed");
  return page;
}
