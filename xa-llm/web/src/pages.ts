export const pagePaths = {
  models: "/llm/",
  chat: "/llm/playground",
  usage: "/llm/usage",
  guide: "/llm/guide",
  keys: "/llm/keys",
  members: "/llm/members",
  providers: "/llm/providers",
  scheduling: "/llm/scheduling",
  configuration: "/llm/configuration",
  login: "/llm/login"
} as const;
export type Page = keyof typeof pagePaths;
export const oldPaths = ["/llm", "/chat", "/chat/"];
export const sitePaths = [...Object.values(pagePaths), ...oldPaths] as string[];
export const definitionTabs = {
  "model-providers": "模型厂商",
  "actual-models": "实际模型",
  "api-providers": "API 渠道"
} as const;
export type DefinitionTab = keyof typeof definitionTabs;
export const isDefinitionTab = (key: string): key is DefinitionTab =>
  Object.hasOwn(definitionTabs, key);
export const resourceTabs = {
  ...definitionTabs,
  "actual-models": "厂商与模型",
  desktop: "Desktop 兼容",
  "consumer-grants": "用户渠道授权",
  "remote-approvals": "远程渠道审批",
  overview: "资源总览",
  models: "模型供给",
  channels: "Host 渠道",
  instances: "Provider 实例",
  hosts: "Hosts"
} as const;
export type Tab = keyof typeof resourceTabs;
export function resourceTab(value: unknown): Tab {
  return typeof value === "string" && Object.hasOwn(resourceTabs, value)
    ? (value as Tab)
    : "instances";
}
export function resourceLink(tab: Tab, host?: string, id?: string) {
  const query: Record<string, string> = { tab };
  if (host) query.host = host;
  if (id)
    query[
      isDefinitionTab(tab)
        ? "definition"
        : tab === "models"
          ? "model"
          : tab === "channels"
            ? "channel"
            : "instance"
    ] = id;
  return { path: pagePaths.providers, query };
}
