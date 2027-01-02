import { z } from "zod";
import { uniqueJson } from "../reference/library";
import { routeEntries, type Protocol } from "../shared/protocols";
import { protocolRoutes, type Definition, type Directory } from "./definitions";
import { validId } from "./summary";
import type { Preset } from "./references";
import type { Registration } from "./onboarding";

const schema = z.strictObject({
  id: z.string().refine(validId),
  displayName: z
    .string()
    .trim()
    .min(1)
    .max(128)
    .regex(/^[^\p{Cc}]+$/u),
  protocols: protocolRoutes.refine((r) => !!Object.keys(r).length)
});
export type ChannelDocument = z.infer<typeof schema>;
export type NativeRoute = NonNullable<ChannelDocument["protocols"][Protocol]>;
export function templateFor(id: string, c: Definition): ChannelDocument {
  return {
    id,
    displayName: c.displayName,
    protocols: Object.fromEntries(
      routeEntries(c).map(([p, r]) => [
        p,
        {
          addressMode: r.addressMode,
          ...(r.endpoint ? { endpoint: r.endpoint } : {}),
          authentication: r.authentication,
          modelMapping: { ...r.modelMapping }
        }
      ])
    )
  };
}
export function officialRoutes(service: Preset) {
  const fixed = (
    endpoint: string,
    authentication: NativeRoute["authentication"] = "bearer"
  ): NativeRoute => ({
    addressMode: "fixed",
    endpoint,
    authentication,
    modelMapping: {}
  });
  const routes: ChannelDocument["protocols"] = {
    anthropic_messages: fixed(service.endpoint, service.auth)
  };
  if ("responses" in service) routes.openai_responses = fixed(service.responses);
  if ("video" in service) routes.seedance = fixed(service.video);
  return routes;
}
function parse(value: unknown) {
  const result = schema.safeParse(value);
  if (!result.success) {
    const issue = result.error.issues[0];
    const where = issue.path.join(".") || "渠道";
    throw new Error(
      where +
        " · " +
        (issue.code === "unrecognized_keys"
          ? "请移除多余字段或凭据"
          : "请核对协议、地址、认证和型号映射")
    );
  }
  return result.data;
}
export function importTemplate(raw: string, required = false) {
  const value = uniqueJson(raw);
  if (
    !required &&
    (!value || typeof value !== "object" || !Object.hasOwn(value, "protocols"))
  )
    return;
  if (
    /(?:sk-|xak_|xllm_|Bearer\s)[^\s"]+|"(?:api[_-]?key(?:file)?|secret|token|authorization|password)"\s*:/i.test(
      JSON.stringify(value)
    )
  )
    throw new Error("请移除凭据。模板不包含账号密钥和文件路径。");
  return parse(value);
}
export function checkTemplate(
  input: ChannelDocument,
  directory: Directory,
  previous?: Definition
) {
  const models = new Map<string, Registration>(),
    makers = new Map<string, string>();
  let issue = "";
  try {
    const { id, protocols } = parse(input);
    if (!previous && Object.hasOwn(directory.apiProviders, id))
      throw new Error("渠道 ID 已存在，请打开已有渠道进行扩展");
    if (previous)
      for (const [name, old] of routeEntries(previous)) {
        const next = protocols[name];
        if (
          !next ||
          old.addressMode !== next.addressMode ||
          (old.endpoint ?? "") !== (next.endpoint ?? "") ||
          old.authentication !== next.authentication ||
          Object.entries(old.modelMapping).some(
            ([m, up]) => next.modelMapping[m] !== up
          )
        )
          throw new Error(
            name + " · 既有目标和映射不可修改或删除，请保留原路由或另建渠道。"
          );
      }
    for (const [name, route] of Object.entries(protocols)) {
      const kind = name === "seedance" ? "video" : "chat";
      for (const m of Object.keys(route.modelMapping)) {
        const known = Object.hasOwn(directory.actualModels, m)
          ? directory.actualModels[m]
          : undefined;
        if (
          (known && (known.kind ?? "chat") !== kind) ||
          (models.has(m) && models.get(m)?.kind !== kind)
        )
          throw new Error(name + " · " + m + " 的模型类型不匹配");
        if (!known) models.set(m, { id: m, kind, maker: "" });
      }
    }
  } catch (error) {
    issue = (error as Error).message;
  }
  return { issue, models, makers };
}
