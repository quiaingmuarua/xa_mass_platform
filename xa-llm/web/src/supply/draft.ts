import { protocolModels, type ModelScope, type Routes } from "../shared/protocols";
import { suggestId } from "./onboarding";
import { presets } from "./references";
import { capacity, validId, validMapping, type Declaration } from "./summary";

export type Mode = "built-in" | "remote";
export type ChannelDraft = {
  protocol?: "seedance" | "anthropic_messages" | "openai_responses";
  protocols?: Routes<{
    addressMode: "host" | "fixed";
    endpoint: string;
    authentication: "none" | "x-api-key" | "bearer";
    modelMapping: Record<string, string>;
  }>;
  customId?: boolean;
  id: string;
  endpoint: string;
  auth: "bearer" | "x-api-key" | "none";
  definitionId?: string;
  definitionRevision?: number;
  fixed?: boolean;
  pairs: string[][];
};
export type InstanceDraft = {
  customId?: boolean;
  confirmTarget?: boolean;
  id: string;
  channel: string;
  usage: string;
  count: number;
  models: string[];
  awaitHealth: boolean;
  modelsByProtocol?: ModelScope;
};
export type Draft = {
  deployment: Mode;
  host: string;
  runtime: string;
  channels: ChannelDraft[];
  instances: InstanceDraft[];
};
export type Existing = {
  id: string;
  sources?: Set<string>;
  channels: Set<string>;
  instances: { id: string }[];
  declaration?: Declaration;
};
export function newDraft(): Draft {
  return {
    deployment: "built-in",
    host: "",
    runtime: "",
    channels: [],
    instances: []
  };
}
export function address(value: string) {
  if (
    !/^https?:\/\/[^/?#@]+(?:\/[^?#]*)?$/.test(value) ||
    /[\s\\]/.test(value) ||
    !URL.canParse(value)
  )
    return;
  const url = new URL(value);
  if (url.port === "0" || url.username || url.password || !url.hostname) return;
  return url;
}
// Keep the final target visible. Never normalize a path through ".." to a different destination.
export function messagesAddress(input: string, complete = false, local = false) {
  const value = input.trim();
  const url = address(value);
  if (
    !url ||
    (!local &&
      (url.protocol !== "https:" ||
        url.port ||
        !/^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z][a-z0-9-]*$/i.test(url.hostname))) ||
    /\/(?:\.|%2e){1,2}(?:\/|$)/i.test(value)
  )
    return "";
  if (local) {
    // URL silently normalizes e.g. 127.1 to 127.0.0.1. Never show a different
    // target from the one typed or submit the normalized form on its behalf.
    const host = value.split("/")[2].replace(/:\d+$/, "").toLowerCase();
    if (!host.startsWith("[") && host !== url.hostname) return "";
    if (complete) return value.endsWith("/v1/messages") ? value : "";
  } else if (complete) return validEndpoint(value) ? value : "";
  const base = value.replace(/\/+$/, "");
  if (base.endsWith("/v1/messages")) return base;
  if (/\/(?:chat\/completions|responses|models|messages|completions)$/i.test(base))
    return "";
  return base + (base.endsWith("/v1") ? "/messages" : "/v1/messages");
}
const taskPath = "/api/v3/contents/generations/tasks";
const doubaoPath = "/doubao" + taskPath;
export function singleVideoLookup(endpoint?: string | null) {
  return !!endpoint?.endsWith(doubaoPath);
}
export function videoAddress(value: string) {
  const raw = value.trim().replace(/\/+$/, "");
  const url = address(raw);
  if (!url || !/^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z][a-z0-9-]*$/i.test(url.hostname))
    return "";
  const origin = raw.split("/").slice(0, 3).join("/");
  if (!/^https:\/\/[a-z0-9.-]+(?::443)?$/i.test(origin)) return "";
  const path = raw.slice(origin.length);
  if (!path) return origin + (url.hostname === "cheapi.cc" ? doubaoPath : taskPath);
  if (path === "/api/v3" || path === taskPath) return origin + taskPath;
  if (path === "/doubao/api/v3" || path === doubaoPath) return origin + doubaoPath;
  return "";
}
// Responses uses the exact reviewed URL, including any vendor prefix.
export function responsesAddress(value: string, local = false) {
  const url = address(value);
  if (
    !url ||
    (!local &&
      (url.protocol !== "https:" ||
        url.port ||
        !/^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z][a-z0-9-]*$/i.test(url.hostname))) ||
    !url.pathname.endsWith("/responses") ||
    url.pathname.includes("//") ||
    url.pathname.includes("%") ||
    !value.endsWith(url.pathname) ||
    /\/\.{1,2}(?:\/|$)/.test(value)
  )
    return "";
  const host = value.split("/")[2].replace(/:\d+$/, "").toLowerCase();
  return host.startsWith("[") || host === url.hostname ? value : "";
}
export function validEndpoint(value: string) {
  const url = address(value);
  return (
    !!url &&
    ((url.protocol === "https:" && value.endsWith("/v1/messages")) ||
      /^http:\/\/127\.0\.0\.1:\d+\/v1\/messages$/.test(value))
  );
}
type FileChannel = {
  models: string[];
  key: boolean;
  scope?: ModelScope;
  anonymous?: string[];
};
function fileChannel(
  routes:
    | NonNullable<ChannelDraft["protocols"]>
    | Declaration["apiProviders"][string]["protocols"]
): FileChannel {
  const entries = Object.entries(routes ?? {}).filter(([p]) => p !== "seedance");
  return {
    models: [...new Set(entries.flatMap(([, r]) => Object.keys(r.modelMapping)))],
    key: entries.some(([, r]) => r.authentication !== "none"),
    anonymous: entries.filter(([, r]) => r.authentication === "none").map(([p]) => p),
    scope: Object.fromEntries(entries.map(([p, r]) => [p, Object.keys(r.modelMapping)]))
  };
}
export function channelChoices(d: Draft, base?: Declaration) {
  const choices = new Map<string, FileChannel>();
  for (const [id, c] of Object.entries(base?.apiProviders ?? {})) {
    if (!c.definitionId) continue;
    choices.set(
      id,
      c.protocols
        ? fileChannel(c.protocols)
        : { models: Object.keys(c.modelMapping), key: c.authentication !== "none" }
    );
  }
  for (const c of d.channels)
    choices.set(
      c.id,
      c.protocols
        ? fileChannel(c.protocols)
        : {
            models: c.pairs.map(([name]) => name),
            key: c.auth !== "none"
          }
    );
  return choices;
}
export function keyRequired(c: FileChannel | undefined, p: InstanceDraft) {
  return p.modelsByProtocol
    ? Object.keys(p.modelsByProtocol).some((name) => !c?.anonymous?.includes(name))
    : !!c?.key;
}
export function selectCapabilities(p: InstanceDraft, scope: ModelScope) {
  p.modelsByProtocol = scope;
  p.models = [...new Set(Object.values(scope).flat())];
}
const unique = (names: string[]) => new Set(names).size === names.length;
export const pathFor = (id: string) => "credentials/upstream-" + id + ".key";

// A provider's file path follows its draft identity. Rebinding the destination
// invalidates all target-dependent settings, even for identical model names.
export function retarget(d: Draft, p: InstanceDraft, channel: string, base?: Existing) {
  const route = d.channels.find((c) => c.id === channel);
  const used = [...(base?.instances ?? []), ...d.instances.filter((row) => row !== p)];
  if (!p.customId)
    p.id = channel
      ? suggestId(channel, Object.fromEntries(used.map((r) => [r.id, true])))
      : "";
  p.confirmTarget = !!p.customId;
  p.channel = channel;
  const scope = channelChoices(d, base?.declaration).get(channel)?.scope;
  if (scope) selectCapabilities(p, scope);
  else {
    delete p.modelsByProtocol;
    p.models = [];
  }
  p.awaitHealth = false;
  p.usage =
    presets.find((s) => s.endpoint === route?.endpoint && s.auth === route.auth)
      ?.usage ?? "";
}
export function validate(d: Draft, step: number, known: Existing[], add: boolean) {
  const base = known.find((h) => h.id === d.host);
  if (!/^[^/\p{Cc}]{1,128}$/u.test(d.host) || !d.host.trim())
    return "请填写有效的部署标识（hostKey），最多 128 个字符";
  if (!add && base) return "已有同名 Host，请改用新增片段，保留原注册身份";
  if (add && !base) return "请选择当前的 Host";
  if (!add && d.deployment === "remote") {
    if (!address(d.runtime) || !/^https:\/\/[^/]+\/?$/.test(d.runtime))
      return "请填写 Provider 接入的 HTTPS 根地址";
  }
  if (step < 2) return "";
  const previous = base?.declaration;
  if (!d.channels.length && !Object.keys(previous?.apiProviders ?? {}).length)
    return "请先添加渠道。只有完整声明中的已有渠道可以复用";
  if (!unique(d.channels.map((c) => c.id))) return "渠道 ID 重复";
  for (const c of d.channels) {
    if (!c.definitionId) return "请为每个本机渠道选择已登记的全局 API 渠道";
    if (!validId(c.id) || base?.channels.has(c.id))
      return "请填写未占用的渠道 ID，限 1–64 位字母、数字、下划线或短横线";
    if (c.protocols) {
      if (
        !validId(c.definitionId) ||
        !c.definitionRevision ||
        !Object.keys(c.protocols).length ||
        c.protocols.seedance
      )
        return "文件 Host 仅支持已登记的文本协议";
      for (const [name, r] of Object.entries(c.protocols)) {
        const local = r.addressMode === "host";
        if (
          !validMapping(r.modelMapping) ||
          (!local && !r.endpoint.startsWith("https:")) ||
          (r.authentication === "none" && !local) ||
          (name === "openai_responses"
            ? r.authentication !== "bearer" || !responsesAddress(r.endpoint, local)
            : !validEndpoint(r.endpoint)) ||
          (r.endpoint.startsWith("http:") &&
            !/^http:\/\/127\.0\.0\.1:\d+\//.test(r.endpoint))
        )
          return "请核对 " + name + " 的完整服务地址、认证与型号";
      }
      continue;
    }
    if (
      !validId(c.definitionId) ||
      !c.definitionRevision ||
      (c.auth === "none" && !c.endpoint.startsWith("http:"))
    )
      return "免认证渠道只能使用本机回环地址，请核对引用和认证";
    if (c.protocol === "seedance") return "视频仅由在线管理的内置 Host 提供";
    if (
      c.protocol === "openai_responses"
        ? !responsesAddress(c.endpoint, c.fixed === false) || c.auth !== "bearer"
        : !validEndpoint(c.endpoint)
    )
      return "请填写 HTTPS 或 127.0.0.1 回环的 /v1/messages 地址，不能包含凭据或查询参数";
    if (
      !unique(c.pairs.map(([name]) => name)) ||
      !validMapping(Object.fromEntries(c.pairs))
    )
      return "请填写 1–100 组有效映射，实际模型不可重复，不允许链式映射";
  }
  const routes = channelChoices(d, previous);
  if (step < 3) return "";
  if (!d.instances.length && !(add && d.channels.length)) return "请至少添加一个实例";
  if (base?.declaration && base.declaration.deployment !== d.deployment)
    return "部署方式与已有声明不一致";
  const ids = [
    ...new Set((base?.instances.map((p) => p.id) ?? []).map((id) => id.toLowerCase()))
  ];
  if (!unique([...ids, ...d.instances.map((p) => p.id)].map((v) => v.toLowerCase())))
    return "实例 ID 或凭据文件名冲突，请检查大小写";
  for (const p of d.instances) {
    if (p.confirmTarget) return "请重新核对自定义账号的目标与凭据文件";
    if (!validId(p.id)) return "实例 ID 限 1–64 位字母、数字、下划线或短横线";
    const c = routes.get(p.channel);
    if (c?.scope) {
      const scope = protocolModels.safeParse(p.modelsByProtocol);
      if (
        !scope.success ||
        p.models.length > 100 ||
        scope.data.seedance ||
        p.awaitHealth ||
        Object.entries(scope.data).some(([name, ids]) =>
          ids.some((m) => !c.scope?.[name as keyof ModelScope]?.includes(m))
        ) ||
        new Set(Object.values(scope.data).flat()).size !== p.models.length ||
        !Object.values(scope.data)
          .flat()
          .every((m) => p.models.includes(m))
      )
        return "请为 " + p.id + " 选择有效的文本协议与型号";
    } else if (p.modelsByProtocol) return "请重新选择实例所属渠道";
    if (
      !c ||
      !p.models.length ||
      !unique(p.models) ||
      !p.models.every((m) => c.models.includes(m))
    )
      return "请核对 " + p.id + " 的渠道和模型子集，至少选择一个模型";
    if (!Number.isInteger(p.count) || p.count < 1) return "并发预算必须是正整数";
  }
  if (
    d.instances.reduce((a, p) => a + p.count, previous ? capacity(previous) : 0) > 15000
  )
    return "每台 Host 配置并发合计最多 15000";
  return "";
}

export function generate(d: Draft, known: Existing[], add: boolean) {
  const error = validate(d, 4, known, add);
  if (error) throw new Error(error);
  const remote = d.deployment === "remote";
  const routes = channelChoices(d, known.find((h) => h.id === d.host)?.declaration);
  const files: string[] = [];
  const runtime: Record<string, string> = {};
  if (!add && remote) {
    runtime.runtimeApiBaseUrl = d.runtime;
    runtime.statusFile = "worker-status.json";
    runtime.providerAccessKeyFile = "credentials/runtime.key";
    files.push(runtime.providerAccessKeyFile);
  }
  const apiProviders = Object.fromEntries(
    d.channels.map((c) => [
      c.id,
      c.protocols
        ? {
            definitionId: c.definitionId,
            definitionRevision: c.definitionRevision,
            protocols: c.protocols
          }
        : {
            endpoint: c.endpoint,
            authentication: c.auth,
            definitionId: c.definitionId,
            definitionRevision: c.definitionRevision,
            addressMode: c.fixed === false ? "host" : undefined,
            modelMapping: Object.fromEntries(c.pairs)
          }
    ])
  );
  const providers = Object.fromEntries(
    d.instances.map((p) => {
      const apiKeyFile = keyRequired(routes.get(p.channel), p)
        ? pathFor(p.id)
        : undefined;
      if (apiKeyFile) files.push(apiKeyFile);
      return [
        p.id,
        {
          apiProvider: p.channel,
          apiKeyFile,
          usageType: p.usage || undefined,
          ...(p.modelsByProtocol
            ? { modelsByProtocol: p.modelsByProtocol }
            : { models: p.models }),
          maxParallel: p.count,
          awaitHealth: remote && p.awaitHealth ? true : undefined
        }
      ];
    })
  );
  const config = {
    ...(!add
      ? {
          hostKey: d.host,
          ...runtime,
          requireQualifiedChannels: true
        }
      : {}),
    apiProviders: d.channels.length ? apiProviders : undefined,
    providers: d.instances.length ? providers : undefined
  };
  const prefix = remote ? "worker" : "builtin";
  return {
    files,
    json: JSON.stringify(config, null, 2) + "\n",
    file: prefix + (add ? ".additions.fragment" : "") + ".json",
    check:
      "java -jar llm-worker.jar --config " +
      prefix +
      ".json --check" +
      (remote ? "" : " --built-in")
  };
}
